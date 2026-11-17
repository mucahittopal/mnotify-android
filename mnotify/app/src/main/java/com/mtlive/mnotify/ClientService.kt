package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Sunucu 20 saniyede bir nabız yolluyor. İki nabız üst üste kaçarsa bağlantı
 * ölü sayılıp yeniden kuruluyor; bu, sessizce ölmüş bir soketin fark edilmesi
 * için geçen en kötü süreyi de belirliyor.
 */
private const val IDLE_MS = 45_000

/**
 * Kuyruktan gelen bir olayın bildirim açması için en çok ne kadar eski
 * olabileceği.
 *
 * Kuyruktan gelen her olayı sessize almak yanlıştı: bağlantı sessizce ölüyor,
 * istemci bunu en kötü [IDLE_MS] sonra fark ediyor, Bluetooth da menzil
 * sınırında kopup bağlanıyor. O aralıkta gelen mesaj ve cevapsız çağrılar
 * kalıcı olarak sessize düşüyordu - kullanıcı açısından "bildirim hiç
 * gelmiyor" demek.
 *
 * Canlı olay her zaman bildirim açar. Kuyruktan gelen yalnızca bu pencere
 * içindeyse açar: kısa bir kopmada kaçan bildirim yerine ulaşır, bir haftalık
 * geçmişle yeniden eşleşince bildirim yağmuru olmaz. Eşik yalnızca bir üst
 * sınır olduğu için iki telefon arasındaki saat farkı belirleyici değil.
 */
private const val REPLAY_NOTIFY_MS = 30 * 60_000L

/**
 * WiFi üzerinden bağlıyken Bluetooth'un ne sıklıkla yeniden deneneceği.
 *
 * "Önce Bluetooth" yalnızca bağlanma anında geçerliydi: o anda menzil dışında
 * ya da kapalı olan sunucu sonradan yaklaşsa da istemci WiFi'da kalıyordu -
 * bağlantı kopana kadar, yani belki günlerce. Bir deneme menzil dışı cihaz
 * için on saniye kadar radyo demek; beş dakikada bir göze alınabilir.
 */
private const val BT_PROBE_MS = 5 * 60_000L

class ClientService : Service() {

    companion object {
        @Volatile
        private var out: PrintWriter? = null

        @Volatile
        var connected = false

        /** Açık oturumun taşıyıcısı ("wifi" / "bt") ve karşı cihazın adı; kopukken boş. */
        @Volatile
        var transport = ""

        @Volatile
        var peer = ""

        /** Anahtar veya sürüm reddedildiyse sebebi. Arayüz bunu gösterir. */
        @Volatile
        var authError: String? = null

        /** Sunucu telefonunun son bildirdiği pil ve sinyal durumu. */
        @Volatile
        var serverStatus: JSONObject? = null

        /** "%72+ - sinyal 3/4" gibi kısa ozet, durum yoksa boş. */
        fun statusLine(): String {
            val s = serverStatus ?: return ""
            val parts = mutableListOf<String>()
            s.optInt("batt", -1).takeIf { it >= 0 }?.let {
                parts += "%" + it + if (s.optBoolean("charging")) "+" else ""
            }
            s.optInt("signal", -1).takeIf { it >= 0 }?.let { parts += "sinyal $it/4" }
            return parts.joinToString(" - ")
        }

        var onEvent: ((JSONObject) -> Unit)? = null

        /**
         * Yanıtla: komut sunucuya gider, zil hemen susar. OFFHOOK'u beklemek
         * bir iki saniye daha zil demekti; sunucu reddederse IDLE ya da nabız
         * bildirimi zaten kaldırıyor.
         */
        /**
         * Konuşma okundu: sayaç sıfırlanır, bildirim kalkar ve SIM'li telefona
         * haber verilir. Komut yalnızca gerçekten okunmamış varken gider;
         * açık konuşma her tazelemede buradan geçiyor.
         */
        fun read(c: Context, key: String, keepNotif: Boolean = false) {
            if (Chats.markRead(key)) {
                Chats.get(key)?.let { send(msg("mark_read", "addr" to it.addr)) }
            }
            if (!keepNotif) Notif.clearChat(c, key)
        }

        fun answer(c: Context) {
            send(msg("call_answer"))
            Notif.call(c, Calls.openTitle().ifBlank { "Bilinmeyen" }, "ANSWERING")
        }

        /**
         * Yazma arka planda olur; dönen değer yalnızca açık bir soket olup
         * olmadığını söyler. Çağıran taraf false görürse kullanıcıya haber
         * vermeli, aksi halde mesaj sessizce kaybolur.
         */
        fun send(o: JSONObject): Boolean {
            val w = out ?: return false
            thread {
                try {
                    synchronized(w) { w.println(o.toString()); w.flush() }
                } catch (ignored: Exception) {
                }
            }
            return true
        }
    }

    @Volatile
    private var running = true
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Bluetooth menzil dışındayken boşuna denememek için geri çekilme sayacı.
    private var btFails = 0
    private var btSkipUntil = 0L

    // WiFi oturumu sürerken Bluetooth tutarsa yeni bağlantı buradan alınır.
    private val upgrade = AtomicReference<Link?>()


    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        Notif.init(this)
        startForeground(2, Notif.ongoing(this, "MNotify istemci", "Bağlanıyor"))
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mn:c")
            .apply { acquire() }

        // PARTIAL_WAKE_LOCK yalnızca CPU'yu ayakta tutuyor, WiFi radyosunu
        // tutmuyor. Ekran kapanınca güç tasarrufu devreye girip bağlantı
        // düşüyordu - istemcinin tek işi dinlemek olduğu için bu ölümcül.
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mn:cw")
            ?.apply { setReferenceCounted(false) }

        thread { loadLocalContacts() }
        thread { loop() }
    }

    /**
     * Bu telefonun kendi rehberi. Numara SIM'li telefonda kayıtlı değilse olay
     * isimsiz geliyor; burada kayıtlıysa isim yine gösterilebiliyor.
     */
    private fun loadLocalContacts() {
        Directory.setLocal(Contacts.all(this))
        Chats.refreshNames()
    }

    /** Hotspot'a bağlıyken sunucu ağ geçididir; başka ağda router'ı gösterir. */
    private fun gateway(): String? = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway != null }
            ?.gateway?.hostAddress
    } catch (e: Exception) {
        null
    }

    private fun loop() {
        while (running) {
            // Anahtar yanlışsa saniyede bir denemenin anlamı yok, uzun bekle.
            var wait = 3000L
            val link = upgrade.getAndSet(null) ?: connect()

            if (link != null) {
                try {
                    if (handshake(link)) session(link) else wait = 15000L
                } catch (e: Exception) {
                } finally {
                    link.close()
                }
            }

            connected = false
            transport = ""
            out = null
            serverStatus = null
            // Kopukken de radyo açık kalmalı, yoksa yeniden bağlanamıyor.
            syncWifiLock(true)
            Notif.update(this, 2, "MNotify istemci", authError ?: "Bağlantı yok")
            onEvent?.invoke(msg("_state", "ok" to false))
            Thread.sleep(wait)
        }
    }

    /**
     * Taşıyıcı sırası pil tüketimine göre: RFCOMM radyosu birkaç mW, aynı ağda
     * WiFi ondan pahalı, sunucunun hotspot'u açık tutması en pahalısı.
     *
     * Ama Bluetooth menzili kısa. İki telefon ayrı odadaysa her turda eşleşmiş
     * cihaz başına saniyeler harcamanın anlamı yok, o yüzden üst üste üç
     * başarısızlıktan sonra bir süre atlanıp WiFi'a geçiliyor.
     */
    private fun connect(): Link? {
        val btOn = Prefs.bluetooth(this)
        val btFirst = btOn && Prefs.btFirst(this) &&
                System.currentTimeMillis() >= btSkipUntil

        if (btFirst) {
            connectBt()?.let { btFails = 0; return it }
            noteBtFail()
        }

        connectTcp()?.let { return it }

        // Bluetooth sıraya girmediyse ya da atlandıysa yedek olarak şimdi dene.
        if (btOn && !btFirst) {
            connectBt()?.let { btFails = 0; return it }
            noteBtFail()
        }
        return null
    }

    private fun noteBtFail() {
        btFails++
        if (btFails >= 3) {
            btSkipUntil = System.currentTimeMillis() + 5 * 60_000L
            btFails = 0
        }
    }

    /**
     * Bilinen adresler: önce kullanıcının elle yazdığı, sonra en son öğrenilen.
     *
     * QR ve mDNS sonuçları [Prefs.found] alanına yazılıyor, [Prefs.host]
     * yalnızca elle girileni tutuyor. Önceden ikisi aynı yere yazılıyordu;
     * sunucunun IP'si DHCP ile değişince bayat adres listede kalıcı olarak
     * birinci sırada kalıyor ve istemci bir daha bağlanamıyordu.
     */
    private fun knownHosts(): List<String> {
        val list = LinkedHashSet<String>()
        Prefs.host(this).takeIf { it.isNotBlank() }?.let { list += it }
        Prefs.found(this).takeIf { it.isNotBlank() }?.let { list += it }
        return list.toList()
    }

    /** Ağ geçidi ve hotspot varsayılanı: bunlar bilgi değil tahmin. */
    private fun guessHosts(): List<String> {
        val list = LinkedHashSet<String>()
        gateway()?.let { list += it }
        list += "192.168.43.1"
        return list.toList()
    }

    // Yerel ağda el sıkışma milisaniyeler sürer; ölü adreste uzun beklemenin
    // anlamı yok, sıradakine geçmek daha hızlı.
    private fun dial(h: String, port: Int): Link? = try {
        TcpLink(
            Socket().apply {
                connect(InetSocketAddress(h, port), 1500)
                keepAlive = true
            },
            h
        )
    } catch (e: Exception) {
        null
    }

    /**
     * Sıra: bilinen adresler -> mDNS keşfi -> tahminler.
     *
     * Keşif tahminlerden önce geliyor çünkü ilan sunucunun kendisinden çıkıyor;
     * ağ geçidi ve 192.168.43.1 yalnızca hotspot senaryosu için son çare.
     */
    private fun connectTcp(): Link? {
        val port = Prefs.port(this)
        for (h in knownHosts()) dial(h, port)?.let { return it }

        // Bilinen adres tutmadı: sunucunun IP'si değişmiş olabilir.
        discover(this)?.let { (h, p) ->
            dial(h, p)?.let {
                Prefs.setFound(this, h)
                Prefs.setPort(this, p)
                return it
            }
        }

        for (h in guessHosts()) dial(h, port)?.let { return it }
        return null
    }

    /**
     * Hotspot kapalıyken yedek yol. Yalnızca eşleşmiş cihazlar denenir, tarama
     * yapılmaz - cihazların önceden eşleştirilmiş olması gerekiyor.
     *
     * Bağlanamayan her cihaz için RFCOMM on saniye kadar bekletiyor. Eşleşmiş
     * listede kulaklık, araç, bilgisayar da var ve hiçbiri sunucu olamaz; o
     * yüzden yalnızca en son çalışan adres, MNotify hizmetini ilan ettiği
     * bilinen cihazlar ve telefon sınıfındakiler deneniyor.
     *
     * Burada eskiden connect() öncesi cancelDiscovery() çağrısı vardı. API 31
     * ve sonrasında o çağrı BLUETOOTH_SCAN istiyor; uygulama tarama yapmadığı
     * için o izin yok ve çağrı SecurityException fırlatıyordu - her cihaz daha
     * bağlanmayı denemeden eleniyor, Bluetooth hiç tutmuyordu. Tarama zaten
     * başlatılmıyor, iptal edecek bir şey yok.
     */
    @SuppressLint("MissingPermission")
    private fun connectBt(): Link? {
        if (!Prefs.bluetooth(this)) return null
        val adapter = try {
            getSystemService(BluetoothManager::class.java)?.adapter
        } catch (e: Exception) {
            null
        } ?: return null
        if (!adapter.isEnabled) return null

        val last = Prefs.btDevice(this)
        val devices = try {
            adapter.bondedDevices.orEmpty()
                .filter { it.address == last || it.advertisesMnotify() || it.isPhone() }
                .sortedByDescending { it.address == last }
        } catch (e: SecurityException) {
            return null
        }

        for (dev in devices) {
            if (!running) return null
            try {
                val s = dev.createRfcommSocketToServiceRecord(MNOTIFY_UUID)
                s.connect()
                Prefs.setBtDevice(this, dev.address)
                return BtLink(s, dev.name ?: dev.address)
            } catch (ignored: Exception) {
            }
        }
        return null
    }

    /** Eşleşme sırasında önbelleğe alınan SDP kayıtlarında MNotify var mı. */
    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.advertisesMnotify() =
        uuids?.any { it.uuid == MNOTIFY_UUID } == true

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.isPhone() =
        bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE

    /** WiFi kilidi yalnızca TCP taşıyıcısı kullanılırken gerekli. */
    private fun syncWifiLock(need: Boolean) {
        val l = wifiLock ?: return
        runCatching {
            if (need && !l.isHeld) l.acquire() else if (!need && l.isHeld) l.release()
        }
    }

    /** El sıkışma bittikten sonraki asıl oturum. Bağlantı kopana kadar bloklar. */
    private fun session(link: Link) {
        syncWifiLock(link.kind == "wifi")
        out = link.writer
        connected = true
        authError = null
        transport = link.kind
        peer = link.label
        refreshNotif()
        onEvent?.invoke(msg("_state", "ok" to true))

        // Önce bağlı olmadığımız sürede birikenler, sonra SMS geçmişi, sonra rehber.
        send(msg("resume", "since" to Prefs.seq(this)))
        send(
            msg(
                "sync",
                "since" to System.currentTimeMillis() -
                        Prefs.historyDays(this) * 86400000L
            )
        )
        send(msg("contacts_sync"))

        // Okuma zaman aşımı olmadan yarı açık soket üzerinde readLine() sonsuza
        // kadar blokluyordu: WiFi uykuya dalıp bağlantı sessizce ölünce servis
        // kendini hâlâ bağlı sanıyor, olay gelmiyor, yeniden bağlanma da hiç
        // tetiklenmiyordu. TCP keepalive varsayılanı saatler sürdüğü için
        // kurtarmıyor. Sunucunun 20 saniyelik nabzı bu yüzden var.
        link.timeout(IDLE_MS)
        val probe = if (link.kind == "wifi") probeBt(link) else null
        try {
            while (running) {
                val l = try {
                    link.reader.readLine()
                } catch (e: Exception) {
                    // Zaman aşımı da dahil: bu bağlantı ölü, dışarıda yeniden kurulur.
                    null
                } ?: break

                link.timeout(IDLE_MS)
                if (l.isNotBlank()) dispatch(JSONObject(l))
            }
        } finally {
            probe?.interrupt()
        }
    }

    /**
     * WiFi oturumu boyunca [BT_PROBE_MS] aralıkla Bluetooth'u dener. Tutarsa
     * yeni bağlantıyı [upgrade] alanına koyup WiFi soketini kapatır; okuma
     * döngüsü düşer, ana döngü Bluetooth bağlantısıyla devam eder. Oturum
     * kendiliğinden bitince kesintiyle durdurulur.
     */
    private fun probeBt(current: Link): Thread = thread {
        try {
            while (running) {
                Thread.sleep(BT_PROBE_MS)
                if (!Prefs.btFirst(this)) continue
                val bt = connectBt() ?: continue
                // Biz bağlanırken oturum bittiyse ana döngü zaten yeniden kuruyor.
                if (Thread.currentThread().isInterrupted) {
                    bt.close()
                    return@thread
                }
                upgrade.set(bt)
                current.close()
                return@thread
            }
        } catch (ignored: InterruptedException) {
        }
    }

    /** Sunucunun nonce'unu paylaşılan anahtarla imzalar. Bkz. ServerService.handshake. */
    private fun handshake(link: Link): Boolean {
        val br = link.reader
        val w = link.writer
        link.timeout(10000)
        val hello = JSONObject(br.readLine() ?: return false)
        if (hello.optString("t") != "hello") return false

        val key = Prefs.key(this)
        if (key.isBlank()) {
            authError = "Anahtar girilmedi"
            return false
        }

        w.println(
            msg(
                "auth",
                "v" to PROTO,
                // Sunucuda birden fazla istemci olabilir, ayırt edilebilsinler.
                "name" to Build.MODEL,
                "mac" to Auth.mac(key, hello.optString("nonce"))
            ).toString()
        )
        w.flush()

        val reply = JSONObject(br.readLine() ?: return false)
        if (reply.optString("t") != "ready") {
            authError = when (reply.optString("reason")) {
                "anahtar" -> "Anahtar hatalı"
                "surum" -> "Protokol sürümü uyuşmuyor"
                else -> "Sunucu reddetti"
            }
            return false
        }

        // Sunucu yeniden kurulduysa günlüğü sıfırdan başlıyor; biz ilerideysek geri sar.
        if (reply.optLong("seq") < Prefs.seq(this)) Prefs.setSeq(this, 0)

        return true
    }

    private fun refreshNotif() = Notif.update(
        this, 2, "MNotify istemci",
        listOf("Bağlı - $peer", statusLine()).filter { it.isNotBlank() }.joinToString(" - ")
    )

    private fun dispatch(o: JSONObject) {
        // Günlükten gelen her olayın sıra numarası var; nerede kaldığımızı buradan biliyoruz.
        o.optLong("seq").takeIf { it > 0 }?.let { Prefs.setSeq(this, it) }

        // Sunucu kuyruk oynatmasında bunu işaretliyor. Önceden canlı/eski ayrımı
        // olayın zaman damgasıyla tahmin ediliyordu; iki telefon arasındaki bir
        // dakikalık saat farkı bile hayalet zil çaldırmaya ya da gerçek bildirimi
        // yutmaya yetiyordu.
        val replay = o.optBoolean("replay")

        // Kuyruktan gelen ama henüz kaçırılmış sayılacak kadar taze olaylar.
        val notifiable = !replay ||
                System.currentTimeMillis() - o.optLong("ts") < REPLAY_NOTIFY_MS

        when (o.optString("t")) {
            // ping eski sürümlerden gelebilir; status onun yerini aldı.
            "ping" -> return

            "status" -> {
                serverStatus = o
                refreshNotif()
                if (o.optInt("call", -1) == 0) settleCall(o.optLong("ts"))
            }

            "sms_in" -> {
                val chat = Chats.add(
                    o.optString("from"), o.optString("name"),
                    o.optString("body"), false, o.optLong("ts")
                )
                if (notifiable) {
                    Chats.bump(chat.addr)
                    Notif.chat(this, chat)
                }
            }

            // Kendi gönderdiğimizin sunucudan dönen kopyası. Bildirim açmayız.
            "sms_out" -> Chats.add(
                o.optString("to"), "", o.optString("body"), true, o.optLong("ts")
            )

            // Bağlantı kurulunca gelen SMS geçmişi. Bildirim açmaz, sadece doldurur.
            "backlog" -> o.optJSONArray("items")?.let { a ->
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    Chats.add(
                        e.optString("addr"), e.optString("name"),
                        e.optString("body"), e.optBoolean("out"), e.optLong("ts")
                    )
                }
            }

            // Rehber kopyası. Bellekte durur, her bağlantıda tazelenir.
            "contacts" -> o.optJSONArray("items")?.let { a ->
                val list = ArrayList<Directory.Entry>(a.length())
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    list += Directory.Entry(e.optString("n"), e.optString("p"))
                }
                Directory.replace(list)
                // Bu telefonun rehberi de arada değişmiş olabilir.
                Directory.setLocal(Contacts.all(this))
                // Rehber geçmişten sonra geliyor; adsız kalmış konuşmaları doldur.
                Chats.refreshNames()
            }

            "error" -> Notif.alert(this, "MNotify hatası", o.optString("detail"))
            "call" -> onCall(o, replay, notifiable)
        }
        onEvent?.invoke(o)
    }

    /**
     * Çağrı geçmişi her durumda işlenir - kuyruk oynatılırken de kayıt oluşsun.
     * Zil ve bildirim ise yalnızca canlı olaylarda: eski bir RINGING hayalet
     * zil çaldırır, ardından gelen IDLE de o an süren gerçek bir çağrının
     * bildirimini kapatırdı.
     */
    private fun onCall(o: JSONObject, replay: Boolean, notifiable: Boolean) {
        val state = o.optString("state")
        val number = o.optString("number")
        val name = o.optString("name")

        val finished = Calls.onState(state, number, name, o.optLong("ts"))
        // Cevapsız çağrı bildirimi kaçırılmış olanı da kapsar; zil ise yalnızca
        // canlı çağrıda çalar - bitmiş bir çağrı için zil çalmanın anlamı yok.
        if (notifiable && finished?.kind == Calls.Kind.CEVAPSIZ) Notif.missedCall(this, finished)

        if (replay) {
            // Kuyruk bildirim açmaz ama kapatabilir: kaçırılmış bir IDLE
            // yerine ulaştıysa asılı kalan çağrı bildirimi gitmeli.
            if (!Calls.isOpen()) Notif.clearCall(this)
            return
        }
        if (state == "IDLE") {
            Notif.clearCall(this)
            return
        }

        // Olayın kendisi numarasızsa süren çağrıda biriken kimliğe düş;
        // aksi halde çağrı cevaplandığında bildirim "Bilinmeyen"e dönüyordu.
        val who = if (name.isNotBlank() || number.isNotBlank()) displayName(name, number)
        else Calls.openTitle().ifBlank { "Bilinmeyen" }
        Notif.call(this, who, state)
    }

    /**
     * Sunucu nabızda "çağrı yok" diyor. Bizde süren görünen çağrı varsa
     * sonuçlandırılır (cevapsızsa bildirimi açılır) ve çağrı bildirimi
     * kaldırılır. Çağrı çok tazeyse [Calls.settle] dokunmaz; nabız çağrıdan
     * önce hesaplanmış olabilir.
     */
    private fun settleCall(statusTs: Long) {
        val finished = Calls.settle(statusTs)
        if (finished == null && Calls.isOpen()) return
        if (finished?.kind == Calls.Kind.CEVAPSIZ) Notif.missedCall(this, finished)
        Notif.clearCall(this)
        if (finished != null) onEvent?.invoke(msg("call", "state" to "IDLE"))
    }

    override fun onDestroy() {
        running = false
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wake?.release()
        super.onDestroy()
    }
}
