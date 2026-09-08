package com.mtlive.relay

import android.app.Service
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class ServerService : Service() {

    private var server: ServerSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    @Volatile
    private var running = true

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        Notif.init(this)
        startForeground(1, Notif.ongoing(this, "Relay server", "Port $PORT"))

        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "relay:w")
            .apply { setReferenceCounted(false); acquire() }

        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relay:p")
            .apply { acquire() }

        thread { accept() }
        thread {
            while (running) {
                Thread.sleep(20000)
                Bus.push(msg("ping"))
            }
        }
    }

    private fun accept() {
        while (running) {
            try {
                server = ServerSocket(PORT)
                while (running) {
                    val s = server!!.accept()
                    thread { handle(s) }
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

    private fun handle(sock: Socket) {
        sock.keepAlive = true
        val out = PrintWriter(OutputStreamWriter(sock.getOutputStream(), "UTF-8"))
        val br = BufferedReader(InputStreamReader(sock.getInputStream(), "UTF-8"))
        Bus.add(out)
        try {
            while (running) {
                val l = br.readLine() ?: break
                if (l.isNotBlank()) cmd(JSONObject(l))
            }
        } catch (e: Exception) {
        } finally {
            Bus.remove(out)
            try {
                sock.close()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun cmd(o: JSONObject) {
        try {
            when (o.optString("t")) {
                "send_sms" -> sendSms(o.getString("to"), o.getString("body"))
                "sync" -> Bus.push(
                    msg("backlog", "items" to backlog(o.optLong("since", 0)))
                )
            }
        } catch (e: Exception) {
            Bus.push(msg("error", "detail" to (e.message ?: "hata")))
        }
    }

    private fun sendSms(to: String, body: String) {
        val sm = Sms.manager(this)
        val parts = sm.divideMessage(body)
        if (parts.size > 1) sm.sendMultipartTextMessage(to, null, parts, null, null)
        else sm.sendTextMessage(to, null, body, null, null)
        Bus.push(msg("sms_out", "to" to to, "body" to body))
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
                "${Telephony.Sms.DATE} DESC LIMIT 100"
            )?.use {
                while (it.moveToNext()) {
                    arr.put(
                        JSONObject()
                            .put("addr", it.getString(0) ?: "")
                            .put("body", it.getString(1) ?: "")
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
        wifiLock?.release()
        wake?.release()
        super.onDestroy()
    }
}
