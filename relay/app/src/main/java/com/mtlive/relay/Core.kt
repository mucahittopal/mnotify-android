package com.mtlive.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.PrintWriter
import java.util.Collections

const val PORT = 8765

fun msg(t: String, vararg kv: Pair<String, Any?>): JSONObject {
    val o = JSONObject().put("t", t).put("ts", System.currentTimeMillis())
    kv.forEach { o.put(it.first, it.second) }
    return o
}

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("relay", Context.MODE_PRIVATE)
    fun role(c: Context): String = p(c).getString("role", "") ?: ""
    fun setRole(c: Context, r: String) = p(c).edit().putString("role", r).apply()
    fun host(c: Context): String = p(c).getString("host", "") ?: ""
    fun setHost(c: Context, h: String) = p(c).edit().putString("host", h).apply()
}

object Bus {
    private val peers = Collections.synchronizedList(mutableListOf<PrintWriter>())

    fun add(w: PrintWriter) {
        peers.add(w)
    }

    fun remove(w: PrintWriter) {
        peers.remove(w)
    }

    fun push(o: JSONObject) {
        val s = o.toString()
        synchronized(peers) {
            val it = peers.iterator()
            while (it.hasNext()) {
                try {
                    it.next().apply { println(s); flush() }
                } catch (e: Exception) {
                    it.remove()
                }
            }
        }
    }
}

object Sms {
    @Suppress("DEPRECATION")
    fun manager(c: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            c.getSystemService(SmsManager::class.java)
        else SmsManager.getDefault()
}

object Contacts {
    fun name(c: Context, num: String): String {
        if (num.isBlank()) return ""
        return try {
            val u = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num)
            )
            c.contentResolver.query(
                u, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) ?: "" else "" } ?: ""
        } catch (e: Exception) {
            ""
        }
    }
}

object Notif {
    const val BG = "relay_bg"
    const val SMS_CH = "relay_sms"
    const val CALL_CH = "relay_call"
    const val ID_CALL = 50

    fun init(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(BG, "Servis", NotificationManager.IMPORTANCE_MIN)
        )
        nm.createNotificationChannel(
            NotificationChannel(SMS_CH, "Mesaj", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CALL_CH, "Cagri", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 300, 500, 300, 500)
            }
        )
    }

    private fun pi(c: Context) = PendingIntent.getActivity(
        c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    fun ongoing(c: Context, t: String, s: String): Notification =
        NotificationCompat.Builder(c, BG)
            .setContentTitle(t)
            .setContentText(s)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi(c))
            .build()

    fun update(c: Context, id: Int, t: String, s: String) =
        c.getSystemService(NotificationManager::class.java).notify(id, ongoing(c, t, s))

    fun sms(c: Context, id: Int, who: String, body: String) =
        c.getSystemService(NotificationManager::class.java).notify(
            id,
            NotificationCompat.Builder(c, SMS_CH)
                .setContentTitle(who)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentIntent(pi(c))
                .setAutoCancel(true)
                .build()
        )

    fun call(c: Context, who: String) =
        c.getSystemService(NotificationManager::class.java).notify(
            ID_CALL,
            NotificationCompat.Builder(c, CALL_CH)
                .setContentTitle("Gelen cagri")
                .setContentText(who)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .setContentIntent(pi(c))
                .build()
        )

    fun clearCall(c: Context) =
        c.getSystemService(NotificationManager::class.java).cancel(ID_CALL)
}
