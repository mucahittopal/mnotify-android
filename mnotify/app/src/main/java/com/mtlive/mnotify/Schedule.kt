package com.mtlive.mnotify

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Zamanlanmış SMS: ikinci telefonda yazılır, SIM'li telefon zamanı gelince
 * gönderir. İkinci telefonun o an açık ya da bağlı olması gerekmiyor.
 *
 * Liste SIM'li telefonda bir dosyada; en yakın mesaj için alarm kuruluyor.
 * Alarmlar telefon yeniden başlayınca siliniyor; sunucu servisi açılırken
 * yeniden kuruyor, kapalıyken zamanı geçenleri hemen gönderiyor.
 */
object Scheduled {
    const val MAX = 50

    data class Item(val id: String, val to: String, val body: String, val at: Long, val sim: Int) {
        fun json(): JSONObject = JSONObject().put("id", id).put("to", to).put("body", body)
            .put("at", at).put("sim", sim)

        companion object {
            fun of(o: JSONObject): Item? {
                val id = o.optString("id").take(64)
                val to = o.optString("to").trim()
                val body = o.optString("body")
                if (id.isBlank() || to.isBlank() || body.isBlank()) return null
                return Item(id, to, body.take(2000), o.optLong("at"), o.optInt("sim", -1))
            }
        }
    }

    private fun file(c: Context) = File(c.filesDir, "scheduled.json")

    @Synchronized
    fun all(c: Context): List<Item> = runCatching {
        val a = JSONArray(file(c).readText())
        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Item::of) }
    }.getOrDefault(emptyList()).sortedBy { it.at }

    @Synchronized
    private fun write(c: Context, list: List<Item>) {
        val a = JSONArray()
        list.forEach { a.put(it.json()) }
        runCatching { file(c).writeText(a.toString()) }
    }

    /** Eklendi mi; liste doluysa ya da zaman geçmişse hayır. */
    @Synchronized
    fun add(c: Context, item: Item): String? {
        val list = all(c)
        val why = ScheduleRules.reject(item.at, System.currentTimeMillis(), list.size)
        if (why != null) return why
        write(c, list.filter { it.id != item.id } + item)
        Diag.log("zaman", "mesaj zamanlandı (${list.size + 1} bekliyor)")
        arm(c)
        return null
    }

    @Synchronized
    fun remove(c: Context, id: String): Boolean {
        val list = all(c)
        val next = list.filter { it.id != id }
        if (next.size == list.size) return false
        write(c, next)
        Diag.log("zaman", "zamanlanmış mesaj iptal")
        arm(c)
        return true
    }

    fun json(c: Context): JSONObject {
        val a = JSONArray()
        all(c).forEach { a.put(it.json().put("name", Contacts.name(c, it.to))) }
        return msg("scheduled", "items" to a)
    }

    private fun pi(c: Context) = PendingIntent.getBroadcast(
        c, 77, Intent(c, ScheduleReceiver::class.java).setAction(ScheduleReceiver.ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /**
     * En yakın mesaja alarm. Android 12+ tam zamanlı alarm ayrı izin; yoksa
     * Android'in seçtiği bir iki dakikalık pencerede çalar.
     */
    fun arm(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val next = ScheduleRules.next(all(c).map { it.at })
        if (next == null) {
            am.cancel(pi(c))
            return
        }
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi(c))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi(c))
        }.onFailure { Diag.err("zaman", "alarm kurulamadı", it) }
    }

    /** Zamanı gelenleri gönderir, listeden çıkarır, alarmı yeniden kurar. */
    fun fire(c: Context) {
        val now = System.currentTimeMillis()
        val due = synchronized(this) {
            val list = all(c)
            val (go, stay) = list.partition { ScheduleRules.isDue(it.at, now) }
            if (go.isNotEmpty()) write(c, stay)
            go
        }
        for (it in due) {
            runCatching {
                val late = (now - it.at) / 60_000
                Sms.send(c, it.to, it.body, it.sim, if (late > 2) "zamanlanmış mesaj ${late} dk geç gönderildi" else "zamanlanmış mesaj gönderildi")
            }.onFailure { e -> Diag.err("zaman", "gönderilemedi", e) }
        }
        if (due.isNotEmpty()) Bus.volatilePush(json(c))
        arm(c)
    }
}

/** Saf Kotlin kurallar; JVM testinde çalışsın diye ayrı. */
object ScheduleRules {
    /** Alarm biraz erken çalabiliyor; bu kadar erken olan da gönderilir. */
    const val EARLY_MS = 5_000L
    const val MAX_AHEAD_MS = 366L * 86_400_000L

    fun isDue(at: Long, now: Long) = at <= now + EARLY_MS

    fun next(ats: List<Long>): Long? = ats.minOrNull()

    fun reject(at: Long, now: Long, count: Int): String? = when {
        count >= Scheduled.MAX -> "En çok ${Scheduled.MAX} mesaj bekleyebilir"
        at < now - 60_000 -> "Zaman geçmiş"
        at > now + MAX_AHEAD_MS -> "En çok bir yıl sonrası"
        else -> null
    }
}

/** Zamanlanmış mesajın alarmı. Gönderim ağ değil ama veritabanı işi; ayrı thread. */
class ScheduleReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "com.mtlive.mnotify.SCHEDULED"
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != ACTION) return
        val r = goAsync()
        thread {
            try {
                Journal.ensure(c)
                Scheduled.fire(c)
            } finally {
                r.finish()
            }
        }
    }
}
