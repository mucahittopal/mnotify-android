package com.mtlive.relay

import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

class ClientService : Service() {

    companion object {
        @Volatile
        private var out: PrintWriter? = null

        @Volatile
        var connected = false

        /** Anahtar veya surum reddedildiyse sebebi. Arayuz bunu gosterir. */
        @Volatile
        var authError: String? = null

        /** Sunucu telefonunun son bildirdigi pil ve sinyal durumu. */
        @Volatile
        var serverStatus: JSONObject? = null

        /** "%72+ - sinyal 3/4" gibi kisa ozet, durum yoksa bos. */
        fun statusLine(): String {
            val s = serverStatus ?: return ""
            val parts = mutableListOf<String>()
            s.optInt("batt", -1).takeIf { it >= 0 }?.let {
                parts += "%" + it + if (s.optBoolean("charging")) "+" else ""
            }
            s.optInt("signal", -1).takeIf { it >= 0 }?.let { parts += "sinyal $it/4" }
            return parts.joinToString(" - ")
        }

        val log = Collections.synchronizedList(mutableListOf<JSONObject>())
        var onEvent: ((JSONObject) -> Unit)? = null

        /**
         * Yazma arka planda olur; donen deger yalnizca acik bir soket olup
         * olmadigini soyler. Cagiran taraf false gorurse kullaniciya haber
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
    private var lastHost = ""

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        Notif.init(this)
        startForeground(2, Notif.ongoing(this, "Relay client", "Baglaniyor"))
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relay:c")
            .apply { acquire() }
        thread { loop() }
    }

    private fun host(): String {
        Prefs.host(this).takeIf { it.isNotBlank() }?.let { return it }
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm.getLinkProperties(cm.activeNetwork)?.routes
                ?.firstOrNull { it.isDefaultRoute && it.gateway != null }
                ?.gateway?.hostAddress?.let { return it }
        } catch (ignored: Exception) {
        }
        return "192.168.43.1"
    }

    private fun loop() {
        while (running) {
            // Anahtar yanlissa saniyede bir denemenin anlami yok, uzun bekle.
            var wait = 3000L
            // Once hotspot uzerinden TCP, olmazsa eslesmis cihazlar uzerinden RFCOMM.
            val link = connectTcp() ?: connectBt()

            if (link != null) {
                try {
                    if (handshake(link)) session(link) else wait = 15000L
                } catch (e: Exception) {
                } finally {
                    link.close()
                }
            }

            connected = false
            out = null
            serverStatus = null
            Notif.update(this, 2, "Relay client", authError ?: "Baglanti yok")
            onEvent?.invoke(msg("_state", "ok" to false))
            Thread.sleep(wait)
        }
    }

    private fun connectTcp(): Link? = try {
        val h = host()
        val s = Socket().apply {
            connect(InetSocketAddress(h, Prefs.port(this@ClientService)), 6000)
            keepAlive = true
        }
        TcpLink(s, h)
    } catch (e: Exception) {
        null
    }

    /**
     * Hotspot kapaliyken yedek yol. Yalnizca eslesmis cihazlar denenir, tarama
     * yapilmaz - cihazlarin onceden eslestirilmis olmasi gerekiyor.
     *
     * Baglanamayan her cihaz icin RFCOMM yaklasik 10 saniye bekletiyor, bu
     * yuzden en son calisan adres basa aliniyor.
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
            adapter.bondedDevices.orEmpty().sortedByDescending { it.address == last }
        } catch (e: SecurityException) {
            return null
        }

        for (dev in devices) {
            if (!running) return null
            try {
                val s = dev.createRfcommSocketToServiceRecord(RELAY_UUID)
                adapter.cancelDiscovery()
                s.connect()
                Prefs.setBtDevice(this, dev.address)
                return BtLink(s, dev.name ?: dev.address)
            } catch (ignored: Exception) {
            }
        }
        return null
    }

    /** El sikisma bittikten sonraki asil oturum. Baglanti kopana kadar bloklar. */
    private fun session(link: Link) {
        out = link.writer
        connected = true
        authError = null
        lastHost = link.label
        refreshNotif()
        onEvent?.invoke(msg("_state", "ok" to true))

        // Once bagli olmadigimiz surede birikenler, sonra SMS gecmisi, sonra rehber.
        send(msg("resume", "since" to Prefs.seq(this)))
        send(
            msg(
                "sync",
                "since" to System.currentTimeMillis() -
                        Prefs.historyDays(this) * 86400000L
            )
        )
        send(msg("contacts_sync"))

        while (running) {
            val l = link.reader.readLine() ?: break
            if (l.isNotBlank()) dispatch(JSONObject(l))
        }
    }

    /** Sunucunun nonce'unu paylasilan anahtarla imzalar. Bkz. ServerService.handshake. */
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
                // Sunucuda birden fazla istemci olabilir, ayirt edilebilsinler.
                "name" to Build.MODEL,
                "mac" to Auth.mac(key, hello.optString("nonce"))
            ).toString()
        )
        w.flush()

        val reply = JSONObject(br.readLine() ?: return false)
        if (reply.optString("t") != "ready") {
            authError = when (reply.optString("reason")) {
                "anahtar" -> "Anahtar hatali"
                "surum" -> "Protokol surumu uyusmuyor"
                else -> "Sunucu reddetti"
            }
            return false
        }

        // Sunucu yeniden kurulduysa gunlugu sifirdan basliyor; biz ilerideysek geri sar.
        if (reply.optLong("seq") < Prefs.seq(this)) Prefs.setSeq(this, 0)

        link.timeout(0)
        return true
    }

    private fun refreshNotif() = Notif.update(
        this, 2, "Relay client",
        listOf("Bagli - $lastHost", statusLine()).filter { it.isNotBlank() }.joinToString(" - ")
    )

    private fun dispatch(o: JSONObject) {
        // Gunlukten gelen her olayin sira numarasi var; nerede kaldigimizi buradan biliyoruz.
        o.optLong("seq").takeIf { it > 0 }?.let { Prefs.setSeq(this, it) }

        when (o.optString("t")) {
            // ping eski surumlerden gelebilir; status onun yerini aldi.
            "ping" -> return

            "status" -> {
                serverStatus = o
                refreshNotif()
            }

            "sms_in" -> {
                val chat = Chats.add(
                    o.optString("from"), o.optString("name"),
                    o.optString("body"), false, o.optLong("ts")
                )
                Notif.chat(this, chat)
            }

            // Kendi gonderdigimizin sunucudan donen kopyasi. Bildirim acmayiz.
            "sms_out" -> Chats.add(
                o.optString("to"), "", o.optString("body"), true, o.optLong("ts")
            )

            // Baglanti kurulunca gelen SMS gecmisi. Bildirim acmaz, sadece doldurur.
            "backlog" -> o.optJSONArray("items")?.let { a ->
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    Chats.add(
                        e.optString("addr"), e.optString("name"),
                        e.optString("body"), e.optBoolean("out"), e.optLong("ts")
                    )
                }
            }

            // Rehber kopyasi. Bellekte durur, her baglantida tazelenir.
            "contacts" -> o.optJSONArray("items")?.let { a ->
                val list = ArrayList<Directory.Entry>(a.length())
                for (i in 0 until a.length()) {
                    val e = a.optJSONObject(i) ?: continue
                    list += Directory.Entry(e.optString("n"), e.optString("p"))
                }
                Directory.replace(list)
                // Rehber gecmisten sonra geliyor; adsiz kalmis konusmalari doldur.
                Chats.refreshNames()
            }

            "error" -> {
                log.add(o)
                Notif.alert(this, "Relay hatasi", o.optString("detail"))
            }
            "call" -> {
                val state = o.optString("state")
                if (state == "IDLE") Notif.clearCall(this)
                else Notif.call(
                    this,
                    o.optString("name")
                        .ifBlank { o.optString("number").ifBlank { "Bilinmeyen" } },
                    state
                )
            }
        }
        onEvent?.invoke(o)
    }

    override fun onDestroy() {
        running = false
        wake?.release()
        super.onDestroy()
    }
}
