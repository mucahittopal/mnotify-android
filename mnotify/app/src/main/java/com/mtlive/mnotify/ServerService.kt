package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.CallLog
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Bu sürümün sunucu olarak tanıdığı komut grupları; istemci düğmeleri buna
 * göre açıyor. Yetkinin o an verilip verilmediği ayrı ("flags").
 */
private val CAPS = listOf("ussd", "ring", "block", "del", "sched", "apps", "fwd", "fast", "shell", "events") +
        if (Build.VERSION.SDK_INT >= 33) listOf("audio") else emptyList()

class ServerService : Service() {

    private var server: ServerSocket? = null
    private var btServer: BluetoothServerSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val ad by lazy { Advertiser(this) }
    private var wake: PowerManager.WakeLock? = null
    private var ble: BleServer? = null

    /** Çağrı kaydı taramaları sırayla, tek thread'de. */
    private val callLog = Executors.newSingleThreadExecutor()
    private var callObs: ContentObserver? = null
    private var subs: SubscriptionManager.OnSubscriptionsChangedListener? = null

    @Volatile
    private var running = true

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        Notif.init(this)
        Journal.ensure(this)
        Prefs.orCreateKey(this)
        startForeground(1, Notif.ongoing(this, "MNotify sunucu", "Port ${Prefs.port(this)}"))
        Diag.log("sunucu", "başladı, port ${Prefs.port(this)}, bt=${Prefs.bluetooth(this)}, ble=${Prefs.ble(this)}")

        // Kilit WiFi güç tasarrufunu kapatıyor, yani sürekli tutmak pahalı.
        // Yalnızca TCP üzerinden bağlı bir istemci varken alınıyor; Bluetooth
        // istemcisi veya hiç istemci yokken serbest bırakılıyor.
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mn:w")
            .apply { setReferenceCounted(false) }

        // Aynı ağdaki istemciler sunucuyu adres tahmin etmeden bulabilsin.
        ad.start(Prefs.port(this))

        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mn:p")
            .apply { acquire() }

        watchSims()
        watchCallLog()
        if (Prefs.keepTether(this)) Tether.start(this)
        PhoneWatch.start(this)
        // Çağrı geldiğinde shell bağlantısı hazır olsun.
        AudioHost.warm(this)
        Forward.start(this)
        // Kapalıyken zamanı geçen mesajlar şimdi gider; alarm yeniden kurulur
        // (yeniden başlatma alarmları siliyor).
        thread { Scheduled.fire(this) }

        thread { accept() }
        thread { acceptBt() }
        thread { bleLoop() }
        // Soketi ayakta tutan nabız artık pil ve sinyal de taşıyor.
        thread {
            while (running) {
                Thread.sleep(20000)
                Bus.volatilePush(deviceStatus())
            }
        }
    }

    /**
     * SIM takılıp çıkarıldığında ya da hat adı değiştiğinde istemcilere yeni
     * liste gider. Dinleyici kayıt anında bir kez de çalışıyor; hat başına
     * çağrı dinleyicileri ilk kez orada kuruluyor. Ana thread'de kurulmalı.
     */
    @Suppress("DEPRECATION")
    private fun watchSims() {
        val sm = getSystemService(SubscriptionManager::class.java) ?: return
        val l = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                Sims.watch(this@ServerService)
                thread { Bus.volatilePush(simsMsg()) }
            }
        }
        try {
            sm.addOnSubscriptionsChangedListener(l)
            subs = l
        } catch (e: Exception) {
            Diag.err("sim", "abonelik dinleyicisi kurulamadı", e)
        }
    }

    private fun simsMsg() = msg("sims", "items" to Sims.json(this))

    /**
     * Çağrı kaydı her değiştiğinde yeni satırlar "call_result" olarak gider.
     * Durum olayları çağrının nasıl bittiğini söylemiyor: reddedilen, cevapsız
     * kalan ve meşgule düşen giden çağrının hepsi aynı görünüyor. Kayıt türü
     * ve süreyi taşıyor.
     */
    private fun watchCallLog() {
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                callLog.execute { scanCallLog() }
            }
        }
        try {
            contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, obs)
            callObs = obs
        } catch (e: Exception) {
            Diag.err("çağrı", "kayıt izlenemiyor", e)
        }
        // Servis kapalıyken biten çağrılar da yetişsin.
        callLog.execute { scanCallLog() }
    }

    private fun callLogUri(limit: Int): Uri = CallLog.Calls.CONTENT_URI.buildUpon()
        .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, limit.toString()).build()

    private fun maxCallId(): Long = contentResolver.query(
        callLogUri(1), arrayOf(CallLog.Calls._ID), null, null, "${CallLog.Calls._ID} DESC"
    )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L

    private fun scanCallLog() {
        try {
            val last = Prefs.callLogId(this)
            val top = maxCallId()
            // İlk kez: eski kayıtlar geçmiş, istemciye yağdırılmaz. Kayıt
            // silindiyse numaralar geriye düşmüş olabilir; yeniden başla.
            if (last < 0 || top < last) {
                Prefs.setCallLogId(this, top)
                return
            }
            if (top == last) return
            val multi = Sims.multi(this)
            var max = last
            contentResolver.query(
                callLogUri(50),
                arrayOf(
                    CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.DURATION,
                    CallLog.Calls.PHONE_ACCOUNT_ID, CallLog.Calls.NUMBER_PRESENTATION
                ),
                "${CallLog.Calls._ID} > ?", arrayOf(last.toString()),
                "${CallLog.Calls._ID} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    // Gizli numarada NUMBER boş ya da "-1" gibi bir yer tutucu.
                    val hidden = c.getInt(7) != CallLog.Calls.PRESENTATION_ALLOWED
                    val number = if (hidden) "" else c.getString(1).orEmpty()
                    val name = c.getString(2).orEmpty().ifBlank { Contacts.name(this, number) }
                    val type = c.getInt(4)
                    val dur = c.getInt(5)
                    val slot = if (multi) Sims.slotOfAccountId(this, c.getString(6)) else -1
                    Diag.log("çağrı", "kayıt: tür $type, ${dur}s" + if (slot >= 0) ", SIM ${slot + 1}" else "")
                    if (type == CallLog.Calls.MISSED_TYPE) Forward.onMissed(this, number, name)
                    Bus.push(
                        this,
                        msg(
                            "call_result",
                            "number" to number, "name" to name, "date" to c.getLong(3),
                            "type" to type, "dur" to dur
                        ).sim(slot)
                    )
                    max = id
                }
            }
            if (max != last) Prefs.setCallLogId(this, max)
        } catch (e: Exception) {
            Diag.throttled("calllog", "çağrı", "kayıt okunamadı: ${e.javaClass.simpleName}")
        }
    }

    private fun accept() {
        while (running) {
            try {
                server = ServerSocket(Prefs.port(this))
                while (running) {
                    val s = server!!.accept()
                    s.keepAlive = true
                    thread { serve(TcpLink(s, s.inetAddress?.hostAddress ?: "wifi")) }
                }
            } catch (e: Exception) {
                if (running) Diag.throttled("tcp", "sunucu", "TCP dinleyici düştü: ${e.javaClass.simpleName}")
                try {
                    server?.close()
                } catch (ignored: Exception) {
                }
                Thread.sleep(2000)
            }
        }
    }

    /**
     * Hotspot kapalıyken istemcinin bağlanabilmesi için RFCOMM dinleyicisi.
     * TCP ile aynı protokolü konuşur, tek fark taşıyıcı.
     */
    @SuppressLint("MissingPermission")
    private fun acceptBt() {
        while (running) {
            try {
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter == null || !adapter.isEnabled || !Prefs.bluetooth(this)) {
                    Thread.sleep(10000)
                    continue
                }
                val srv = adapter.listenUsingRfcommWithServiceRecord("MNotify", MNOTIFY_UUID)
                btServer = srv
                while (running) {
                    val s = srv.accept()
                    thread { serve(BtLink(s, s.remoteDevice?.address ?: "bluetooth")) }
                }
            } catch (e: Exception) {
                if (running) Diag.throttled("rfcomm", "sunucu", "RFCOMM dinleyici düştü: ${e.javaClass.simpleName}")
                try {
                    btServer?.close()
                } catch (ignored: Exception) {
                }
                Thread.sleep(5000)
            }
        }
    }

    /**
     * Deneysel BLE sunucusu: ayar açıkken ve Bluetooth açıkken ilan yapar.
     * Bluetooth kapanıp açılınca GATT sunucusu ölüyor; döngü yeniden kuruyor.
     */
    @SuppressLint("MissingPermission")
    private fun bleLoop() {
        while (running) {
            val want = Prefs.ble(this) && runCatching {
                getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
            }.getOrDefault(false)
            val cur = ble
            if (want && (cur == null || !cur.alive)) {
                cur?.stop()
                ble = BleServer(this) { link -> thread { serve(link) } }.takeIf { it.start() }
            } else if (!want && cur != null) {
                cur.stop()
                ble = null
            }
            try {
                Thread.sleep(10000)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** Taşıyıcıdan bağımsız oturum: el sıkış, sonra komutları işle. */
    private fun serve(link: Link) {
        val peer = Bus.Peer(link.writer, link.kind)
        val started = System.currentTimeMillis()
        var authed = false
        try {
            if (!handshake(link, peer)) return
            authed = true
            Bus.add(peer)
            Bus.noteAuthed()
            Diag.log("sunucu", "istemci bağlandı: ${peer.name} [${peer.app.take(8).ifBlank { "eski sürüm" }}]")
            refreshNotif()
            syncWifiLock()
            // İstemci pil/sinyali ve hatları beklemeden görsün.
            peer.write(deviceStatus().toString())
            peer.write(simsMsg().toString())
            // SIM'li telefondaki listeler ve ayarlar; eski istemci tanımadığı için yok sayar.
            for (o in listOf(
                Blocked.json(this), Scheduled.json(this), AppNotifs.json(this), Forward.json(this),
                msg("ring_state", "on" to Ring.on)
            )) peer.write(o.toString())
            ApkShare.peerConnected(this, peer.app)
            // Güncelleme hızlı WiFi'ı beklemişti; o yoldan geldiyse şimdi gönder.
            if (link.kind == "wifi" && ApkShare.takeAuto(peer.device)) {
                thread { ApkShare.offer(this, link.kind) { peer.write(it.toString()) } }
            }
            while (running) {
                val l = link.reader.readLine() ?: break
                if (l.isBlank()) continue
                val o = try {
                    JSONObject(l)
                } catch (e: Exception) {
                    // Mesajı (yani belki bir SMS'i) günlüğe yazmamak için içeriksiz.
                    Diag.err("sunucu", "çözülemeyen satır", e, withMessage = false)
                    continue
                }
                cmd(peer, link.kind, o)
            }
        } catch (e: Exception) {
            if (authed) Diag.err("sunucu", "oturum hatası", e, withMessage = false)
        } finally {
            Bus.remove(peer)
            AudioHost.peerGone(peer)
            if (authed) {
                Diag.log("sunucu", "istemci koptu: ${peer.name}, ${(System.currentTimeMillis() - started) / 1000} sn")
            }
            refreshNotif()
            syncWifiLock()
            link.close()
        }
    }

    /**
     * Sunucu nonce yollar, istemci paylaşılan anahtarla imzalar.
     * Anahtar ağdan geçmez. Yanlış imza veya sürüm uyuşmazlığında bağlantı kapanır.
     */
    private fun handshake(link: Link, peer: Bus.Peer): Boolean {
        // El sıkışmanın takılıp soket sızdırmasını önlemek için kısa zaman aşımı.
        link.timeout(10000)
        val nonce = Auth.nonce()
        peer.write(msg("hello", "v" to PROTO, "nonce" to nonce).toString())

        val line = link.reader.readLine() ?: return false
        val o = try {
            JSONObject(line)
        } catch (e: Exception) {
            return false
        }

        if (o.optString("t") != "auth" || o.optInt("v") != PROTO) {
            Diag.throttled("deny-v", "sunucu", "reddedildi: protokol ${o.optInt("v")} (${link.kind})", 60_000)
            peer.write(msg("denied", "reason" to "surum").toString())
            return false
        }
        if (!Auth.equal(o.optString("mac"), Auth.mac(Prefs.key(this), nonce))) {
            Diag.throttled("deny-k", "sunucu", "reddedildi: anahtar hatalı (${link.kind})", 60_000)
            peer.write(msg("denied", "reason" to "anahtar").toString())
            return false
        }

        peer.authed = true
        peer.device = o.optString("name").ifBlank { "istemci" }
        peer.name = peer.device + " (${link.kind})"
        peer.app = o.optString("app")
        peer.caps = o.optJSONArray("caps")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }.orEmpty()
        // "app": karşı taraf hangi sürümle konuştuğunu görsün, güncelleme
        // gönderdiyse kurulduğunu buradan anlasın. Eski istemciler yok sayar.
        peer.write(
            msg(
                "ready", "seq" to Journal.current(),
                "app" to ApkShare.sha(this), "ver" to ApkShare.versionName(this)
            ).toString()
        )
        link.timeout(0)
        return true
    }

    private fun cmd(peer: Bus.Peer, kind: String, o: JSONObject) {
        try {
            when (o.optString("t")) {
                "send_sms" -> Sms.send(this, o.getString("to"), o.getString("body"), o.optInt("sim", -1))

                // İstemcide okundu denildi. Yazma izni yoksa (varsayılan SMS
                // uygulaması değil, WRITE_SMS de verilmemiş) Android yutar.
                "mark_read" -> Sms.markRead(this, o.optString("addr"))

                // Konuşmayı bu telefonun SMS veritabanından siler; izin yoksa 0 satır.
                "sms_delete" -> {
                    val addr = o.optString("addr")
                    val n = if (addr.isBlank()) 0 else Sms.deleteChat(this, addr)
                    Diag.log("sms", "konuşma silme: $n satır")
                    Bus.to(
                        peer, msg(
                            "sms_deleted", "addr" to addr, "n" to n, "ok" to (n > 0),
                            "why" to if (n > 0) "" else if (!Sms.canWrite(this)) "SIM'li telefonda SMS yazma izni yok" else "silinecek mesaj bulunamadı"
                        )
                    )
                }

                "ussd" -> Ussd.send(this, o.optString("code"), o.optInt("sim", -1)) { Bus.to(peer, it) }

                // Telefonu bul.
                "ring" -> if (o.optBoolean("on")) Ring.start(this) else Ring.stop(this)

                "block" -> {
                    Blocked.set(this, o.optString("number"), o.optBoolean("on"))
                    Bus.volatilePush(Blocked.json(this))
                }

                "sms_schedule" -> {
                    val item = Scheduled.Item.of(o)
                    val why = if (item == null) "eksik bilgi" else Scheduled.add(this, item)
                    if (why != null) Bus.to(peer, msg("error", "detail" to "Zamanlanamadı: $why"))
                    Bus.volatilePush(Scheduled.json(this))
                }

                "sms_unschedule" -> {
                    Scheduled.remove(this, o.optString("id"))
                    Bus.volatilePush(Scheduled.json(this))
                }

                "app_fwd" -> {
                    AppNotifs.set(this, o.optString("p"), o.optBoolean("on"))
                    Bus.volatilePush(AppNotifs.json(this))
                }

                "fwd_set" -> {
                    Forward.save(this, o)
                    Bus.volatilePush(Forward.json(this))
                }

                "fwd_test" -> thread {
                    val err = Forward.test(this)
                    Bus.to(peer, msg("fwd_result", "ok" to (err == null), "detail" to (err ?: "Gönderildi")))
                }

                "fwd_find_chat" -> thread {
                    Forward.findChat(this, o.optString("token")).fold(
                        { (id, name) ->
                            Bus.to(peer, msg("fwd_result", "ok" to true, "chat" to id, "detail" to "Sohbet bulundu: $name"))
                        },
                        { e -> Bus.to(peer, msg("fwd_result", "ok" to false, "detail" to (e.message ?: "bulunamadı"))) }
                    )
                }

                // Hızlı aktarım: geçici yerel WiFi. Bkz. FastLink.kt.
                "fast_req" -> FastAp.request(this) { Bus.to(peer, it) }
                "fast_done" -> {
                    // Sebep yeni sürümlerde geliyor; eskisinde boş.
                    val why = o.optString("why").take(120)
                    FastAp.stop(
                        if (!o.optBoolean("failed")) "istemci bitirdi"
                        else "istemci katılamadı" + if (why.isBlank()) "" else " ($why)"
                    )
                    if (o.optBoolean("failed")) ApkShare.fastFailed(this, peer.device, why) { peer.write(it.toString()) }
                }

                // Bu telefonun shell kurulumunu istemci tetikliyor; komutlar sabit (Adb.setup).
                "shell_setup" -> thread {
                    Bus.to(peer, msg("shell_result", "text" to Adb.remoteSetup(this)))
                }

                // Görüşme sesi. Bkz. CallAudio.kt.
                "af" -> AudioHost.onFrame(peer, o)
                "audio_start" -> AudioHost.start(this, peer, kind, o)
                "audio_stop" -> AudioHost.stop("ikinci telefon bıraktı", peer)

                "call_answer" -> answer()
                "call_hangup" -> hangup()
                "call_dial" -> dial(o.getString("number"), o.optInt("sim", -1))

                // İstemci bağlı değilken biriken olayları kaldığı yerden ister.
                // Olaylar "replay" ile işaretleniyor: istemci canlı bir çağrı
                // ile saatler öncesinin kaydını ancak böyle ayırt edebiliyor.
                // Journal.since her çağrıda taze nesne ürettiği için bu
                // işaret canlı yayını etkilemiyor.
                "resume" -> Journal.since(o.optLong("since", 0))
                    .forEach { peer.write(it.put("replay", true).toString()) }

                // SMS veritabanından geçmiş. Sadece isteyen istemciye döner.
                "sync" -> peer.write(
                    msg("backlog", "items" to backlog(o.optLong("since", 0))).toString()
                )

                // Bir konuşmanın daha eski mesajları; istemci konuşmanın başına
                // gelince sayfa sayfa ister.
                "history" -> peer.write(
                    history(
                        o.optString("addr"),
                        o.optLong("before", System.currentTimeMillis()),
                        o.optInt("limit", 50).coerceIn(1, 200)
                    ).toString()
                )

                // Geçmiş penceresinden eski konuşmalar da listede görünsün diye
                // her konuşmanın en yeni mesajı.
                "threads" -> peer.write(
                    msg("threads", "items" to threads(o.optInt("limit", 100).coerceIn(1, 300))).toString()
                )

                // Rehberin tamamı. Günlüğe yazılmaz, her bağlantıda tazeleniyor.
                "contacts_sync" -> peer.write(
                    msg("contacts", "items" to contacts()).toString()
                )

                // Güncelleme aktarımı; iki yönde de aynı. Bkz. ApkShare.
                "apk_offer" -> ApkShare.onOffer(this, o, kind) { peer.write(it.toString()) }
                "apk_want" -> ApkShare.onWant(this, o) { peer.write(it.toString()) }
                "apk_chunk" -> ApkShare.onChunk(this, o)
                "apk_end" -> ApkShare.onEnd(this, o)
                "apk_state" -> ApkShare.onState(this, o)

                // İstemci sorun raporu istiyor; rapor logcat okuyor, saniyeler sürebilir.
                "diag_req" -> thread {
                    peer.write(msg("diag", "text" to Diag.report(this)).toString())
                }

                "diag" -> Diag.received(o)
            }
        } catch (e: Exception) {
            Diag.err("sunucu", "komut ${o.optString("t")}", e)
            peer.write(msg("error", "detail" to (e.message ?: "hata")).toString())
        }
    }

    /** WiFi kilidi yalnızca TCP istemcisi varken gerekli. */
    private fun syncWifiLock() {
        val l = wifiLock ?: return
        val need = Bus.countOf("wifi") > 0
        runCatching {
            if (need && !l.isHeld) l.acquire() else if (!need && l.isHeld) l.release()
        }
    }

    private fun refreshNotif() {
        val who = Bus.names()
        Notif.update(
            this, 1, "MNotify sunucu",
            if (who.isEmpty()) "Port ${Prefs.port(this)} - istemci yok"
            else "Port ${Prefs.port(this)} - " + who.joinToString(", ")
        )
    }

    /**
     * Sunucu telefonunun anlık durumu. Günlüğe yazılmaz: eski bir pil seviyesini
     * sonradan tekrar oynatmanın anlamı yok, her zaman en tazesi geçerli.
     */
    private fun deviceStatus(): JSONObject {
        val bm = getSystemService(BatteryManager::class.java)
        val tm = getSystemService(TelephonyManager::class.java)
        val signal = try {
            // READ_PHONE_STATE yoksa veya SIM yoksa -1 döner, istemci gizler.
            tm.signalStrength?.level ?: -1
        } catch (e: Exception) {
            -1
        }
        // Nabız çağrı durumunu da taşıyor (0 boşta, 1 çalıyor, 2 görüşmede).
        // İstemci bir IDLE olayını kaçırdıysa - kopma, sunucunun yeniden
        // kurulması - süren çağrı sanmaya devam ediyor ve bildirim asılı
        // kalıyordu; nabız 20 saniyede bir gerçeğe çekiyor.
        @Suppress("DEPRECATION")
        val call = try {
            tm.callState
        } catch (e: Exception) {
            -1
        }
        val batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        PhoneWatch.onStatus(this, batt, charging)
        return msg(
            "status",
            "batt" to batt,
            "charging" to charging,
            "signal" to signal,
            "call" to call,
            // Yeni istemci bunlara bakıp düğmeleri gösteriyor; eski istemci yok sayar.
            "caps" to JSONArray(CAPS),
            "flags" to JSONArray(flags()),
            "boot" to PhoneWatch.bootAt()
        )
    }

    /** Yetkinin o anki durumu: izin verilmemişse istemci nasıl verileceğini söyler. */
    private fun flags(): List<String> = buildList {
        if (Sms.canWrite(this@ServerService)) add("smsw")
        if (Blocked.hasRole(this@ServerService)) add("screen")
        if (AppNotifs.access(this@ServerService)) add("nacc")
        if (Adb.connected) add("adb")
        if (FastAp.permitted(this@ServerService) && FastAp.locationOk(this@ServerService)) add("fastok")
        if (Ring.on) add("ring")
        if (AudioHost.enabled(this@ServerService)) add("audio")
    }

    private fun telecom() = getSystemService(TelecomManager::class.java)

    /**
     * Çağrı kontrolü ANSWER_PHONE_CALLS iznine dayanıyor. Üretici katmanları
     * (Xiaomi, Huawei) bu izni verse bile işlemi engelleyebiliyor; hata istemciye
     * döndürülür ki kullanıcı sessizce beklemesin.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun answer() {
        Diag.log("çağrı", "istemci cevapladı")
        // acceptRingingCall() da API 29'da deprecate; hangup() ile aynı gerekçe.
        telecom().acceptRingingCall()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun hangup() {
        Diag.log("çağrı", "istemci kapattı")
        // endCall() API 29'da deprecate edildi ama yerine gelen InCallService
        // varsayılan telefon uygulaması olmayı gerektiriyor. Bu proje için
        // ANSWER_PHONE_CALLS ile çalışan bu yol yeterli.
        telecom().endCall()
    }

    /**
     * [sim] istemcinin seçtiği yuva. Hesap bulunamazsa telefon kendi
     * varsayılanını kullanır (ya da hangi hattan aranacağını sorar).
     */
    @SuppressLint("MissingPermission")
    private fun dial(number: String, sim: Int) {
        val slot = if (sim >= 0 && Sims.multi(this)) sim else -1
        val extras = Bundle()
        if (slot >= 0) Sims.account(this, slot)?.let {
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it)
        }
        Diag.log("çağrı", "istemci adına arama" + if (slot >= 0) ", SIM ${slot + 1}" else "")
        telecom().placeCall(Uri.fromParts("tel", number, null), extras)
        Bus.push(
            this,
            msg("call", "number" to number, "name" to Contacts.name(this, number), "state" to "DIALING")
                .sim(slot)
        )
    }

    /** Rehber istemciye tek mesajda gidiyor. Bkz. [Contacts.all]. */
    private fun contacts(): JSONArray {
        val arr = JSONArray()
        Contacts.all(this).forEach { arr.put(JSONObject().put("n", it.name).put("p", it.number)) }
        return arr
    }

    private val smsCols = arrayOf(
        Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
        Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID,
        Telephony.Sms.THREAD_ID
    )

    /** İmleçteki satır, [smsCols] sırasıyla; backlog, history ve threads aynı biçimde. */
    private fun smsJson(c: android.database.Cursor, slotOf: Map<Int, Int>): JSONObject {
        val addr = c.getString(0) ?: ""
        return JSONObject()
            .put("addr", addr)
            .put("name", Contacts.name(this, addr))
            .put("body", c.getString(1) ?: "")
            .put("ts", c.getLong(2))
            // Gönderilemeyen ve kuyruktaki giden mesajlar da bizim yazdığımız.
            .put("out", c.getInt(3) != Telephony.Sms.MESSAGE_TYPE_INBOX)
            .sim(slotOf[c.getInt(4)] ?: -1)
    }

    /** Taslaklar mesaj değil; hiçbir sorguda gelmesin. */
    private val notDraft = "${Telephony.Sms.TYPE} != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}"

    /** Abonelik numarasından yuvaya; yalnızca çift SIM'de anlamlı. */
    private fun slotMap(): Map<Int, Int> =
        Sims.list(this).takeIf { it.size >= 2 }?.associate { it.subId to it.slot }.orEmpty()

    /** Engellenen numaraların anahtarları; geçmişte de görünmesinler. */
    private fun blockedKeys(): Set<String> = Blocked.all(this).keys

    private fun backlog(since: Long): JSONArray {
        val arr = JSONArray()
        val slotOf = slotMap()
        val blocked = blockedKeys()
        try {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI, smsCols,
                "${Telephony.Sms.DATE} > ? AND $notDraft",
                arrayOf(since.toString()),
                "${Telephony.Sms.DATE} DESC LIMIT 200"
            )?.use {
                while (it.moveToNext()) {
                    if (Chats.key(it.getString(0) ?: "") in blocked) continue
                    arr.put(smsJson(it, slotOf))
                }
            }
        } catch (e: Exception) {
            Diag.err("sms", "geçmiş okunamadı", e, withMessage = false)
        }
        return arr
    }

    /**
     * Bir konuşmanın [before]'dan eski mesajları, yeniden eskiye en çok [limit]
     * tane. Konuşma istemcideki gibi numaranın son 9 hanesiyle bulunuyor: aynı
     * kişi +90 ve 0 ile iki ayrı thread'e düşmüş olabilir, ikisi de gelir.
     * "more" daha eskisi kaldı mı.
     */
    private fun history(addr: String, before: Long, limit: Int): JSONObject {
        val arr = JSONArray()
        var more = false
        try {
            val k = Chats.key(addr)
            val threads = HashSet<Long>()
            contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.THREAD_ID), null, null, null
            )?.use {
                while (it.moveToNext()) {
                    if (Chats.key(it.getString(0) ?: "") == k) threads += it.getLong(1)
                }
            }
            if (threads.isNotEmpty()) {
                val slotOf = slotMap()
                contentResolver.query(
                    Telephony.Sms.CONTENT_URI, smsCols,
                    "${Telephony.Sms.THREAD_ID} IN (${threads.joinToString(",")}) " +
                            "AND ${Telephony.Sms.DATE} < ? AND $notDraft",
                    arrayOf(before.toString()),
                    "${Telephony.Sms.DATE} DESC LIMIT ${limit + 1}"
                )?.use {
                    while (it.moveToNext()) {
                        if (arr.length() == limit) {
                            more = true
                            break
                        }
                        arr.put(smsJson(it, slotOf))
                    }
                }
            }
        } catch (e: Exception) {
            Diag.err("sms", "konuşma geçmişi okunamadı", e, withMessage = false)
        }
        return msg("history", "addr" to addr, "items" to arr, "more" to more)
    }

    /**
     * Her konuşmanın en yeni mesajı, en yeni [limit] konuşma. Geçmiş penceresi
     * birkaç gün; bundan eski konuşmalar listede hiç görünmüyordu.
     */
    private fun threads(limit: Int): JSONArray {
        val arr = JSONArray()
        // Engellenenler hiç listeye girmesin: başta "görülmüş" sayılıyorlar.
        val seen = HashSet<String>(blockedKeys())
        val skipped = seen.size
        val slotOf = slotMap()
        try {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI, smsCols, notDraft, null,
                "${Telephony.Sms.DATE} DESC"
            )?.use {
                var scanned = 0
                while (seen.size - skipped < limit && scanned++ < 5000 && it.moveToNext()) {
                    if (seen.add(Chats.key(it.getString(0) ?: ""))) arr.put(smsJson(it, slotOf))
                }
            }
        } catch (e: Exception) {
            Diag.err("sms", "konuşma listesi okunamadı", e, withMessage = false)
        }
        return arr
    }

    @Suppress("DEPRECATION")
    override fun onDestroy() {
        running = false
        Diag.log("sunucu", "durdu")
        try {
            server?.close()
        } catch (ignored: Exception) {
        }
        try {
            btServer?.close()
        } catch (ignored: Exception) {
        }
        ble?.stop()
        ble = null
        callObs?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        callLog.shutdownNow()
        subs?.let { l ->
            runCatching { getSystemService(SubscriptionManager::class.java)?.removeOnSubscriptionsChangedListener(l) }
        }
        Sims.unwatch()
        Tether.stop()
        PhoneWatch.stop(this)
        Forward.stop()
        FastAp.stop("servis durdu")
        AudioHost.stop("servis durdu")
        Ring.stop(this)
        ad.stop()
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wake?.release()
        super.onDestroy()
    }
}
