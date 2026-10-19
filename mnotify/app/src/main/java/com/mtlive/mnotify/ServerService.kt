package com.mtlive.mnotify

import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.provider.ContactsContract
import android.os.BatteryManager
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import kotlin.concurrent.thread

class ServerService : Service() {

    private var server: ServerSocket? = null
    private var btServer: BluetoothServerSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val ad by lazy { Advertiser(this) }
    private var wake: PowerManager.WakeLock? = null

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

        thread { accept() }
        thread { acceptBt() }
        // Soketi ayakta tutan nabız artık pil ve sinyal de taşıyor.
        thread {
            while (running) {
                Thread.sleep(20000)
                Bus.volatilePush(deviceStatus())
            }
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
                try {
                    btServer?.close()
                } catch (ignored: Exception) {
                }
                Thread.sleep(5000)
            }
        }
    }

    /** Taşıyıcıdan bağımsız oturum: el sıkış, sonra komutları işle. */
    private fun serve(link: Link) {
        val peer = Bus.Peer(link.writer, link.kind)
        try {
            if (!handshake(link, peer)) return
            Bus.add(peer)
            refreshNotif()
            syncWifiLock()
            // İstemci pil/sinyali beklemeden görsün.
            peer.write(deviceStatus().toString())
            while (running) {
                val l = link.reader.readLine() ?: break
                if (l.isNotBlank()) cmd(peer, JSONObject(l))
            }
        } catch (e: Exception) {
        } finally {
            Bus.remove(peer)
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
            peer.write(msg("denied", "reason" to "surum").toString())
            return false
        }
        if (!Auth.equal(o.optString("mac"), Auth.mac(Prefs.key(this), nonce))) {
            peer.write(msg("denied", "reason" to "anahtar").toString())
            return false
        }

        peer.authed = true
        peer.name = o.optString("name").ifBlank { "istemci" } + " (${link.kind})"
        peer.write(msg("ready", "seq" to Journal.current()).toString())
        link.timeout(0)
        return true
    }

    private fun cmd(peer: Bus.Peer, o: JSONObject) {
        try {
            when (o.optString("t")) {
                "send_sms" -> sendSms(o.getString("to"), o.getString("body"))

                "call_answer" -> answer()
                "call_hangup" -> hangup()
                "call_dial" -> dial(o.getString("number"))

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

                // Rehberin tamamı. Günlüğe yazılmaz, her bağlantıda tazeleniyor.
                "contacts_sync" -> peer.write(
                    msg("contacts", "items" to contacts()).toString()
                )
            }
        } catch (e: Exception) {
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
        return msg(
            "status",
            "batt" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            "charging" to bm.isCharging,
            "signal" to signal,
            "call" to call
        )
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
        // acceptRingingCall() da API 29'da deprecate; hangup() ile aynı gerekçe.
        telecom().acceptRingingCall()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun hangup() {
        // endCall() API 29'da deprecate edildi ama yerine gelen InCallService
        // varsayılan telefon uygulaması olmayı gerektiriyor. Bu proje için
        // ANSWER_PHONE_CALLS ile çalışan bu yol yeterli.
        telecom().endCall()
    }

    @SuppressLint("MissingPermission")
    private fun dial(number: String) {
        telecom().placeCall(Uri.fromParts("tel", number, null), null)
        Bus.push(this, msg("call", "number" to number, "name" to Contacts.name(this, number),
            "state" to "DIALING"))
    }

    private fun sendSms(to: String, body: String) {
        val sm = Sms.manager(this)
        val parts = sm.divideMessage(body)
        if (parts.size > 1) sm.sendMultipartTextMessage(to, null, parts, null, null)
        else sm.sendTextMessage(to, null, body, null, null)
        Bus.push(this, msg("sms_out", "to" to to, "body" to body))
    }

    /**
     * Rehberdeki isim/numara çiftleri. Aynı kişinin her numarası ayrı kayıt.
     * Tek mesajda gittiği için 2000 ile sınırlı - tipik rehber bunun altında.
     */
    private fun contacts(): JSONArray {
        val arr = JSONArray()
        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC LIMIT 2000"
            )?.use {
                while (it.moveToNext()) {
                    val n = it.getString(0) ?: continue
                    val p = it.getString(1) ?: continue
                    if (n.isBlank() || p.isBlank()) continue
                    arr.put(JSONObject().put("n", n).put("p", p))
                }
            }
        } catch (e: Exception) {
        }
        return arr
    }

    private fun backlog(since: Long): JSONArray {
        val arr = JSONArray()
        try {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                    Telephony.Sms.DATE, Telephony.Sms.TYPE
                ),
                "${Telephony.Sms.DATE} > ?",
                arrayOf(since.toString()),
                "${Telephony.Sms.DATE} DESC LIMIT 200"
            )?.use {
                while (it.moveToNext()) {
                    val addr = it.getString(0) ?: ""
                    arr.put(
                        JSONObject()
                            .put("addr", addr)
                            .put("name", Contacts.name(this, addr))
                            .put("body", it.getString(1) ?: "")
                            .put("ts", it.getLong(2))
                            .put("out", it.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT)
                    )
                }
            }
        } catch (e: Exception) {
        }
        return arr
    }

    override fun onDestroy() {
        running = false
        try {
            server?.close()
        } catch (ignored: Exception) {
        }
        try {
            btServer?.close()
        } catch (ignored: Exception) {
        }
        ad.stop()
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wake?.release()
        super.onDestroy()
    }
}
