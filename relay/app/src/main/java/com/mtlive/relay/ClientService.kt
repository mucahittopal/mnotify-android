package com.mtlive.relay

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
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
            val h = host()
            // Anahtar yanlissa saniyede bir denemenin anlami yok, uzun bekle.
            var wait = 3000L
            try {
                Socket().apply {
                    connect(InetSocketAddress(h, Prefs.port(this@ClientService)), 6000)
                    keepAlive = true
                }.use { s ->
                    val w = PrintWriter(OutputStreamWriter(s.getOutputStream(), "UTF-8"))
                    val br = BufferedReader(InputStreamReader(s.getInputStream(), "UTF-8"))
                    if (!handshake(s, br, w)) {
                        wait = 15000L
                        return@use
                    }

                    out = w
                    connected = true
                    authError = null
                    lastHost = h
                    refreshNotif()
                    onEvent?.invoke(msg("_state", "ok" to true))

                    // Once bagli olmadigimiz surede birikenler, sonra SMS gecmisi.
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
                        val l = br.readLine() ?: break
                        if (l.isNotBlank()) dispatch(JSONObject(l))
                    }
                }
            } catch (e: Exception) {
            }
            connected = false
            out = null
            serverStatus = null
            Notif.update(this, 2, "Relay client", authError ?: "Baglanti yok")
            onEvent?.invoke(msg("_state", "ok" to false))
            Thread.sleep(wait)
        }
    }

    /** Sunucunun nonce'unu paylasilan anahtarla imzalar. Bkz. ServerService.handshake. */
    private fun handshake(s: Socket, br: BufferedReader, w: PrintWriter): Boolean {
        s.soTimeout = 10000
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

        s.soTimeout = 0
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
