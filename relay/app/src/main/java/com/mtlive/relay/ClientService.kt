package com.mtlive.relay

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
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
        var out: PrintWriter? = null

        @Volatile
        var connected = false

        val log = Collections.synchronizedList(mutableListOf<JSONObject>())
        var onEvent: ((JSONObject) -> Unit)? = null

        fun send(o: JSONObject) {
            thread {
                try {
                    out?.apply { println(o.toString()); flush() }
                } catch (ignored: Exception) {
                }
            }
        }
    }

    @Volatile
    private var running = true
    private var n = 100
    private var wake: PowerManager.WakeLock? = null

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
            try {
                Socket().apply {
                    connect(InetSocketAddress(h, PORT), 6000)
                    keepAlive = true
                }.use { s ->
                    out = PrintWriter(OutputStreamWriter(s.getOutputStream(), "UTF-8"))
                    val br = BufferedReader(InputStreamReader(s.getInputStream(), "UTF-8"))
                    connected = true
                    Notif.update(this, 2, "Relay client", "Bagli - $h")
                    onEvent?.invoke(msg("_state", "ok" to true))
                    send(msg("sync", "since" to (System.currentTimeMillis() - 259200000L)))
                    while (running) {
                        val l = br.readLine() ?: break
                        if (l.isNotBlank()) dispatch(JSONObject(l))
                    }
                }
            } catch (e: Exception) {
            }
            connected = false
            out = null
            Notif.update(this, 2, "Relay client", "Baglanti yok")
            onEvent?.invoke(msg("_state", "ok" to false))
            Thread.sleep(3000)
        }
    }

    private fun dispatch(o: JSONObject) {
        when (o.optString("t")) {
            "ping" -> return
            "sms_in" -> {
                log.add(o)
                Notif.sms(
                    this, n++,
                    o.optString("name").ifBlank { o.optString("from") },
                    o.optString("body")
                )
            }

            "sms_out", "backlog", "error" -> log.add(o)
            "call" -> when (o.optString("state")) {
                "RINGING" -> Notif.call(
                    this,
                    o.optString("name")
                        .ifBlank { o.optString("number").ifBlank { "Bilinmeyen" } }
                )

                else -> Notif.clearCall(this)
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
