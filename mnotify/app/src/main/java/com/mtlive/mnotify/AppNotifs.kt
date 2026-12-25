package com.mtlive.mnotify

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * SIM'li telefondaki seçilmiş uygulamaların bildirimlerini ikinci telefona
 * taşır: yalnızca o telefonda kurulu banka ya da operatör uygulaması gibi.
 *
 * Android'in "bildirim erişimi" izni gerekiyor; kullanıcı SIM'li telefonun
 * ayarlarından verir (ya da shell kurulumu). Hangi uygulamanın iletileceğini
 * ikinci telefon seçer; liste, erişim verildikten sonra bildirim gönderen
 * uygulamalardan oluşuyor. Seçilmemiş uygulamanın bildirimine bakılmaz, hiçbir
 * bildirimin metni günlüğe yazılmaz.
 *
 * SMS uygulaması ve telefon uygulaması listeye girmez: mesaj ve çağrı zaten
 * kendi yollarından geliyor.
 */
object AppNotifs {
    private const val MAX_SEEN = 60
    private const val DEDUPE_MS = 10 * 60_000L

    private fun p(c: Context) = c.getSharedPreferences("mnotify_apps", Context.MODE_PRIVATE)

    /** Aynı metni yeniden gönderen (güncellenen) bildirim on dakikada bir. */
    private val recent = LinkedHashMap<String, Long>()

    fun access(c: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)

    fun component(c: Context) = ComponentName(c, NotifListener::class.java)

    /** Paket -> görünen ad; erişim verildikten sonra bildirim gönderenler. */
    @Synchronized
    fun seen(c: Context): Map<String, String> = runCatching {
        val o = JSONObject(p(c).getString("seen", "{}") ?: "{}")
        o.keys().asSequence().associateWith { o.optString(it) }
    }.getOrDefault(emptyMap())

    @Synchronized
    fun chosen(c: Context): Set<String> = p(c).getStringSet("on", emptySet()).orEmpty()

    fun chosenCount(c: Context): Int = chosen(c).size

    @Synchronized
    fun set(c: Context, pkg: String, on: Boolean) {
        val s = chosen(c).toMutableSet()
        if (on) s += pkg else s -= pkg
        p(c).edit().putStringSet("on", s).apply()
        Diag.log("bildirim", "iletilen uygulama sayısı ${s.size}")
    }

    @Synchronized
    private fun noteSeen(c: Context, pkg: String): Boolean {
        val m = seen(c)
        if (pkg in m) return false
        val next = LinkedHashMap(m)
        next[pkg] = label(c, pkg)
        // Liste büyümesin: seçilmemiş en eskiler düşer.
        val on = chosen(c)
        while (next.size > MAX_SEEN) {
            val drop = next.keys.firstOrNull { it !in on } ?: break
            next.remove(drop)
        }
        p(c).edit().putString("seen", JSONObject(next as Map<*, *>).toString()).apply()
        return true
    }

    private fun label(c: Context, pkg: String): String = runCatching {
        val pm = c.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg

    /** Zaten başka yoldan gelen ya da sistemin kendi bildirimleri. */
    private fun skip(c: Context, pkg: String): Boolean {
        if (pkg == c.packageName || pkg == "android" || pkg == "com.android.systemui") return true
        if (pkg == Telephony.Sms.getDefaultSmsPackage(c)) return true
        val dialer = runCatching { c.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()
        return pkg == dialer
    }

    fun posted(c: Context, sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (skip(c, pkg)) return
        val n = sbn.notification ?: return
        val ignore = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_GROUP_SUMMARY or
                Notification.FLAG_FOREGROUND_SERVICE
        if (n.flags and ignore != 0) return
        if (noteSeen(c, pkg)) Bus.volatilePush(json(c))
        if (pkg !in chosen(c)) return

        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().trim()
        if (title.isBlank() && text.isBlank()) return

        val now = System.currentTimeMillis()
        synchronized(recent) {
            val k = "$pkg|$title|$text"
            if ((recent[k] ?: 0L) > now - DEDUPE_MS) return
            recent[k] = now
            if (recent.size > 200) recent.keys.take(100).forEach { recent.remove(it) }
        }
        val app = seen(c)[pkg] ?: label(c, pkg)
        Diag.log("bildirim", "uygulama bildirimi iletildi")
        Bus.push(c, msg("app_notif", "p" to pkg, "app" to app, "title" to title, "text" to text))
        Forward.onApp(c, app, title, text)
    }

    /** İstemciye giden liste: görülen uygulamalar, seçili olanlar işaretli. */
    fun json(c: Context): JSONObject {
        val on = chosen(c)
        val a = JSONArray()
        seen(c).entries.sortedBy { it.value.lowercase() }.forEach { (pkg, name) ->
            a.put(JSONObject().put("p", pkg).put("l", name).put("on", pkg in on))
        }
        return msg("apps", "access" to access(c), "items" to a)
    }
}

/** Android'in bildirim dinleyicisi; işi [AppNotifs] yapıyor. */
class NotifListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        runCatching { AppNotifs.posted(this, sbn) }
            .onFailure { Diag.err("bildirim", "okunamadı", it, withMessage = false) }
    }

    override fun onListenerConnected() {
        Diag.log("bildirim", "bildirim erişimi açık")
        Bus.volatilePush(AppNotifs.json(this))
    }

    override fun onListenerDisconnected() {
        Diag.log("bildirim", "bildirim erişimi koptu")
    }
}
