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
import org.json.JSONArray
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

        /**
         * SIM'li telefondaki hatlar. İkiden azsa arayüz hat seçici göstermez
         * ve komutlara hat eklenmez. Bağlantı kopunca son bilinen kalıyor.
         */
        @Volatile
        var sims: List<SimInfo> = emptyList()

        /** SIM'li telefondaki uygulamanın SHA-256'sı; eski sürüm bildirmiyor. */
        @Volatile
        var peerApp = ""

        /**
         * Hızlı WiFi oturumu açılınca yapılacak iş ("apk": güncellemeyi
         * öner). Boşsa hızlı ağı sunucu istemiştir, teklifi o yapar.
         */
        @Volatile
        var fastThen = ""

        /** "SIM 2 · Turkcell"; tek SIM'de ya da yuva bilinmiyorsa boş. */
        fun simLabel(slot: Int): String {
            if (slot < 0 || sims.size < 2) return ""
            val s = sims.firstOrNull { it.slot == slot } ?: return "SIM ${slot + 1}"
            return if (s.label == "SIM ${slot + 1}") s.label else "SIM ${slot + 1} · ${s.label}"
        }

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

        /** Konuşma sayfası başına bir istekte gelen eski mesaj sayısı. */
        private const val PAGE = 50

        /**
         * Konuşmanın daha eski mesajlarını ister. İstek yoldaysa, sunucu "daha
         * yok" demişse ya da SIM'li telefondaki sürüm bunu bilmiyorsa bir şey
         * yapmaz. Eski sürüm kimlik bildirmiyor; [peerApp] boşsa istek
         * cevapsız kalırdı.
         */
        fun askOlder(chat: Chats.Chat) {
            if (!connected || peerApp.isBlank()) return
            val k = Chats.key(chat.addr)
            val before = Chats.olderBefore(k, System.currentTimeMillis()) ?: return
            if (!send(msg("history", "addr" to chat.addr, "before" to before, "limit" to PAGE))) {
                Chats.olderFailed(k)
            }
        }

        /**
         * Çağıranın thread'inde, sırayla yazar. [send] her mesaj için ayrı
         * thread açtığından sırayı korumuyor; APK parçaları gibi sıralı
         * akışlar için bu. Ağ işi: ana thread'de çağrılmamalı.
         */
        fun sendNow(o: JSONObject): Boolean {
            val w = out ?: return false
            return try {
                synchronized(w) {
                    w.println(o.toString())
                    w.flush()
                    !w.checkError()
                }
            } catch (e: Exception) {
                false
            }
        }
    }

    @Volatile
    private var running = true
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Bluetooth menzil dışındayken boşuna denememek için geri çekilme sayacı.
    private var btFails = 0
    private var btSkipUntil = 0L

    // BLE taraması da sınırlı: Android 30 saniyede beşten fazla taramayı
    // sessizce boş döndürüyor. Bulunamazsa bir süre hiç denenmiyor.
    private var bleFails = 0
    private var bleSkipUntil = 0L

    // WiFi oturumu sürerken Bluetooth tutarsa yeni bağlantı buradan alınır.
    private val upgrade = AtomicReference<Link?>()

    /** Açık oturumun bağlantısı; hızlı WiFi'a geçerken kapatılıyor. */
    @Volatile
    private var current: Link? = null


    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        Notif.init(this)
        startForeground(2, Notif.ongoing(this, "MNotify istemci", "Bağlanıyor"))
        Diag.log("istemci", "başladı, bt=${Prefs.bluetooth(this)} önceBt=${Prefs.btFirst(this)} ble=${Prefs.ble(this)}")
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
                val started = System.currentTimeMillis()
                var why = "kapandı"
                try {
                    if (handshake(link)) why = session(link) else {
                        wait = 15000L
                        Diag.throttled("auth:$authError", "istemci", "el sıkışma olmadı (${link.kind}): ${authError ?: "cevap yok"}", 60_000)
                    }
                } catch (e: Exception) {
                    why = e.javaClass.simpleName
                } finally {
                    link.close()
                    current = null
                }
                if (connected) Diag.log(
                    "istemci",
                    "koptu (${link.kind}), ${(System.currentTimeMillis() - started) / 1000} sn: $why"
                )
            } else {
                Diag.throttled("noconn", "istemci", "hiçbir yoldan bağlanılamadı", 15 * 60_000L)
            }

            connected = false
            transport = ""
            out = null
            CallAudioService.onDisconnected()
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
        // Deneysel BLE açıkken önce o: amaç onun gerçekten tutup tutmadığını görmek.
        if (Prefs.ble(this) && System.currentTimeMillis() >= bleSkipUntil) {
            Ble.connect(this) { running }?.let {
                bleFails = 0
                return it
            }
            if (++bleFails >= 2) {
                bleSkipUntil = System.currentTimeMillis() + 5 * 60_000L
                bleFails = 0
            }
        }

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

    /**
     * El sıkışma bittikten sonraki asıl oturum. Bağlantı kopana kadar bloklar;
     * kopma sebebini tanı günlüğü için döner.
     */
    private fun session(link: Link): String {
        syncWifiLock(link.kind == "wifi")
        out = link.writer
        current = link
        connected = true
        authError = null
        transport = link.kind
        peer = link.label
        refreshNotif()
        onEvent?.invoke(msg("_state", "ok" to true))
        Diag.log("istemci", "bağlandı (${link.kind}) ${link.label}, karşı sürüm ${peerApp.take(8).ifBlank { "eski" }}")
        ApkShare.peerConnected(this, peerApp)

        if (link.label == FastJoin.LABEL) {
            // Hızlı ağı biz istediysek teklifi de biz yapıyoruz.
            if (fastThen == "apk") {
                fastThen = ""
                thread { ApkShare.offer(this, link.kind) { sendNow(it) } }
            }
        } else if (Prefs.fastUsed(this) && !FastJoin.active) {
            // Hızlı ağ işi bitti (ya da süreç kurulumla yeniden başladı); sunucu ağı kapatsın.
            Prefs.setFastUsed(this, false)
            send(msg("fast_done"))
        }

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
        // Görüşme sırasında kopup bağlandıysa ses kaldığı yerden sürsün.
        CallAudioService.onConnected(link.kind)
        // Geçmiş penceresinden eski konuşmalar da listede görünsün; eski sunucu yok sayar.
        send(msg("threads", "limit" to 100))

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
                    return e.javaClass.simpleName
                } ?: return "karşı taraf kapattı"

                link.timeout(IDLE_MS)
                if (l.isBlank()) continue
                val o = try {
                    JSONObject(l)
                } catch (e: Exception) {
                    // İçeriği (belki bir SMS) yazmadan.
                    Diag.err("istemci", "çözülemeyen satır", e, withMessage = false)
                    continue
                }
                try {
                    dispatch(o, link.kind)
                } catch (e: Exception) {
                    Diag.err("istemci", "olay işlenemedi: ${o.optString("t")}", e, withMessage = false)
                }
            }
            return "servis durdu"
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
                // Görüşme sesi akarken bağlantı değiştirme.
                if (CallAudioService.active) continue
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
                "mac" to Auth.mac(key, hello.optString("nonce")),
                // Sürüm kimliği: sunucu ekranında ve güncelleme aktarımında.
                "app" to ApkShare.sha(this),
                // Bu istemcinin anladığı isteğe bağlı mesajlar; eski sunucu yok sayar.
                "caps" to JSONArray(listOf("fast"))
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
        peerApp = reply.optString("app")

        return true
    }

    private fun refreshNotif() = Notif.update(
        this, 2, "MNotify istemci",
        listOf("Bağlı - $peer", statusLine()).filter { it.isNotBlank() }.joinToString(" - ")
    )

    /** backlog, threads ve history aynı biçimde SMS taşıyor. */
    private fun addSms(a: JSONArray) {
        for (i in 0 until a.length()) {
            val e = a.optJSONObject(i) ?: continue
            Chats.add(
                e.optString("addr"), e.optString("name"),
                e.optString("body"), e.optBoolean("out"), e.optLong("ts"),
                e.optInt("sim", -1)
            )
        }
    }

    private fun dispatch(o: JSONObject, kind: String) {
        // Saniyede 25 paket; arayüze ve günlüğe uğramadan doğrudan hoparlöre.
        if (o.optString("t") == "af") return CallAudioService.onFrame(o)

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
                Remote.onStatus(o)
                refreshNotif()
                if (o.optInt("call", -1) == 0) settleCall(o.optLong("ts"))
            }

            // SIM'li telefon yeniden başladı, şarjdan çıktı, pili azaldı.
            "phone_event" -> if (notifiable) PhoneEvents.text(o.optString("kind"), o.optInt("batt", -1))?.let { (t, x) ->
                Remote.addEvent(Remote.Event(t, x, o.optLong("ts")))
                if (Prefs.phoneAlerts(this)) Notif.phone(this, t, x, ts = o.optLong("ts"))
            }

            "ussd_result" -> {
                val code = o.optString("code")
                val text = o.optString("text")
                Remote.addUssd(Remote.UssdReply(code, o.optBoolean("ok"), text, System.currentTimeMillis()))
                // Cevap ekranda zaten görünüyorsa bildirim gereksiz.
                if (!MainActivity.visible) Notif.phone(this, "USSD $code", text, Notif.ID_USSD)
            }

            "ring_state" -> Remote.setRinging(o.optBoolean("on"))
            "blocked" -> Remote.onBlocked(o)
            "scheduled" -> Remote.onScheduled(o)
            "apps" -> Remote.onApps(o)
            "fwd" -> Remote.onFwd(o)
            "fwd_result" -> {
                o.optString("chat").takeIf { it.isNotBlank() }?.let { Remote.fwdChat = it }
                Remote.fwdResult((if (o.optBoolean("ok")) "✓ " else "✗ ") + o.optString("detail"))
            }

            "shell_result" -> Remote.shellResult(o.optString("text"))

            // SIM'li telefondaki başka bir uygulamanın bildirimi.
            "app_notif" -> {
                val app = o.optString("app")
                Remote.addNote(Remote.AppNote(app, o.optString("title"), o.optString("text"), o.optLong("ts")))
                if (notifiable) Notif.app(this, o.optString("p"), app, o.optString("title"), o.optString("text"))
            }

            "sms_deleted" -> {
                val addr = o.optString("addr")
                if (o.optBoolean("ok")) {
                    val k = Chats.key(addr)
                    Chats.remove(k)
                    Notif.clearChat(this, k)
                } else Notif.alert(this, "Konuşma silinemedi", o.optString("why").ifBlank { "SIM'li telefon silemedi" })
            }

            // Hızlı aktarım ağı hazır: ona katıl, oturumu oraya taşı.
            "fast_ap" -> joinFast(o)
            "fast_err" -> {
                Diag.log("hızlı", "SIM'li telefon açamadı: ${o.optString("why")}")
                fastFallback("Hızlı WiFi olmadı (${o.optString("why")})")
            }

            "sms_in" -> {
                val chat = Chats.add(
                    o.optString("from"), o.optString("name"),
                    o.optString("body"), false, o.optLong("ts"), o.optInt("sim", -1)
                )
                if (notifiable) {
                    Chats.bump(chat.addr)
                    Notif.chat(this, chat)
                }
            }

            // Kendi gönderdiğimizin sunucudan dönen kopyası. Bildirim açmayız.
            "sms_out" -> Chats.add(
                o.optString("to"), "", o.optString("body"), true, o.optLong("ts"), o.optInt("sim", -1)
            )

            // Bağlantı kurulunca gelen SMS geçmişi ve her konuşmanın en yeni
            // mesajı. Bildirim açmaz, sadece doldurur.
            "backlog", "threads" -> o.optJSONArray("items")?.let { addSms(it) }

            // Açık konuşmanın istenen eski sayfası.
            "history" -> {
                o.optJSONArray("items")?.let { addSms(it) }
                Chats.olderDone(o.optString("addr"), o.optBoolean("more"))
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

            "sims" -> o.optJSONArray("items")?.let { a ->
                val list = ArrayList<SimInfo>(a.length())
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    list += SimInfo(e.optInt("slot"), -1, e.optString("label"))
                }
                sims = list
                Stores.changed()
            }

            "audio_state" -> CallAudioService.onState(o)

            "error" -> Notif.alert(this, "MNotify hatası", o.optString("detail"))
            "call" -> onCall(o, replay, notifiable)
            "call_result" -> onCallResult(o, notifiable)

            // Güncelleme aktarımı; iki yönde de aynı. Bkz. ApkShare.
            "apk_offer" -> ApkShare.onOffer(this, o, kind) { sendNow(it) }
            "apk_want" -> ApkShare.onWant(this, o) { sendNow(it) }
            "apk_chunk" -> ApkShare.onChunk(this, o)
            "apk_end" -> {
                ApkShare.onEnd(this, o)
                // Kurulum başarılıysa süreç zaten ölüyor; olmazsa hızlı ağ boşuna açık kalmasın.
                if (FastJoin.active) FastJoin.releaseSoon(this, "aktarım bitti", 90_000)
            }

            "apk_state" -> {
                ApkShare.onState(this, o)
                if (FastJoin.active && o.optString("stage") in setOf("done", "failed", "confirm")) {
                    FastJoin.releaseSoon(this, "aktarım bitti")
                }
            }

            // Sunucu bu telefonun raporunu istiyor; logcat okumak saniyeler sürebilir.
            "diag_req" -> thread { sendNow(msg("diag", "text" to Diag.report(this))) }
            "diag" -> Diag.received(o)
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

        val sim = o.optInt("sim", -1)
        val finished = Calls.onState(state, number, name, o.optLong("ts"), sim)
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
            CallAudioService.onCallEnded()
            Notif.clearCall(this)
            return
        }

        // Olayın kendisi numarasızsa süren çağrıda biriken kimliğe düş;
        // aksi halde çağrı cevaplandığında bildirim "Bilinmeyen"e dönüyordu.
        val who = if (name.isNotBlank() || number.isNotBlank()) displayName(name, number)
        else Calls.openTitle().ifBlank { "Bilinmeyen" }
        Notif.call(this, who, state, simLabel(if (sim >= 0) sim else Calls.openSim()))
    }

    /**
     * SIM'li telefonun çağrı kaydından gelen kesin sonuç. Cevapsız sanılıp
     * aslında reddedilen (ya da başka cihazda cevaplanan) çağrının bildirimi
     * kalkar; olayları hiç gelmemiş bir cevapsız çağrı varsa bildirimi açılır.
     */
    private fun onCallResult(o: JSONObject, notifiable: Boolean) {
        val r = Calls.Result(
            o.optString("number"), o.optString("name"), o.optLong("date"),
            o.optInt("type"), o.optInt("dur"), o.optInt("sim", -1)
        )
        val (before, after) = Calls.onResult(r) ?: return
        if (before?.kind == Calls.Kind.CEVAPSIZ && after.kind != Calls.Kind.CEVAPSIZ) {
            Notif.clearMissed(this, after.number)
        } else if (notifiable && after.kind == Calls.Kind.CEVAPSIZ && before?.kind != Calls.Kind.CEVAPSIZ) {
            Notif.missedCall(this, after)
        }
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

    /**
     * SIM'li telefonun açtığı yerel ağa katıl. Bağlantı tutunca açık oturum
     * kapatılıyor, ana döngü yeni bağlantıyla devam ediyor ([upgrade]).
     */
    private fun joinFast(o: JSONObject) {
        val serverWants = o.optString("then") == "apk"
        ApkShare.setStatus(this, "Hızlı WiFi'a bağlanılıyor (onay sorulursa kabul et)")
        FastJoin.join(
            this, o.optString("ssid"), o.optString("pass"), Prefs.port(this),
            onLink = { link ->
                upgrade.set(link)
                current?.close()
            },
            onFail = { why ->
                Diag.log("hızlı", "katılınamadı: $why")
                // Sunucu ağı kapatsın; teklif onundaysa eski yoldan göndersin.
                send(msg("fast_done", "failed" to true, "why" to why))
                if (serverWants) ApkShare.setStatus(this, "Hızlı WiFi olmadı ($why), Bluetooth'tan alınıyor")
                else fastFallback("Hızlı WiFi olmadı ($why)")
            }
        )
    }

    /** Hızlı ağ olmadı; güncellemeyi biz gönderecektiysek mevcut bağlantıdan. */
    private fun fastFallback(why: String) {
        if (fastThen != "apk") return
        fastThen = ""
        ApkShare.setStatus(this, "$why, Bluetooth'tan gönderiliyor")
        thread { ApkShare.offer(this, transport) { sendNow(it) } }
    }

    override fun onDestroy() {
        running = false
        FastJoin.release(this, "servis durdu")
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wake?.release()
        super.onDestroy()
    }
}
