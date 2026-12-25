package com.mtlive.mnotify

import org.json.JSONArray
import org.json.JSONObject

/**
 * İstemcide SIM'li telefonun durumunun kopyası: yetenekleri, engellenenler,
 * zamanlanmış mesajlar, bildirim iletilen uygulamalar, iletim ayarı, son
 * USSD cevapları. Bellekte; her bağlantıda sunucu yeniden yolluyor.
 * Değişince [Stores] arayüzü tazeliyor.
 */
object Remote {
    /**
     * Sunucunun nabızda bildirdiği yetenekler. Eski sunucu bildirmiyor; o
     * zaman yeni düğmeler "SIM'li telefonu güncelle" der, komut gönderilmez.
     */
    @Volatile
    var caps: Set<String> = emptySet()
        private set

    /** Nabızdaki durum bayrakları: SMS yazma, arama tarama rolü, bildirim erişimi, shell. */
    @Volatile
    var flags: Set<String> = emptySet()
        private set

    @Volatile
    var bootAt = 0L
        private set

    data class Blocked(val number: String, val name: String)
    data class Sched(val id: String, val to: String, val name: String, val body: String, val at: Long, val sim: Int)
    data class App(val pkg: String, val label: String, val on: Boolean)
    data class AppNote(val app: String, val title: String, val text: String, val ts: Long)
    data class UssdReply(val code: String, val ok: Boolean, val text: String, val ts: Long)
    data class Event(val title: String, val text: String, val ts: Long)

    @Volatile
    var blocked: List<Blocked> = emptyList()
        private set

    @Volatile
    var blockRole = false
        private set

    @Volatile
    var scheduled: List<Sched> = emptyList()
        private set

    @Volatile
    var apps: List<App> = emptyList()
        private set

    @Volatile
    var appsAccess = false
        private set

    private val notes = ArrayList<AppNote>()
    private val ussd = ArrayList<UssdReply>()
    private val events = ArrayList<Event>()

    @Volatile
    var fwd: JSONObject? = null
        private set

    @Volatile
    var fwdResult = ""
        private set

    /** "Sohbet kimliğini bul"un bulduğu; arayüz alana yazınca boşaltıyor. */
    @Volatile
    var fwdChat = ""

    @Volatile
    var ringing = false
        private set

    @Volatile
    var shellResult = ""
        private set

    fun has(cap: String) = cap in caps
    fun flag(f: String) = f in flags

    private fun strings(a: JSONArray?): Set<String> =
        a?.let { (0 until it.length()).map { i -> it.optString(i) }.toSet() }.orEmpty()

    fun onStatus(o: JSONObject) {
        val c = strings(o.optJSONArray("caps"))
        val f = strings(o.optJSONArray("flags"))
        val b = o.optLong("boot")
        if (c != caps || f != flags || b != bootAt) {
            caps = c
            flags = f
            bootAt = b
            Stores.changed()
        }
    }

    fun onBlocked(o: JSONObject) {
        val a = o.optJSONArray("items") ?: JSONArray()
        blocked = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .map { Blocked(it.optString("n"), it.optString("name")) }
        blockRole = o.optBoolean("role")
        Stores.changed()
    }

    fun isBlocked(number: String): Boolean =
        BlockRules.keyOf(number)?.let { k -> blocked.any { BlockRules.keyOf(it.number) == k } } == true

    fun onScheduled(o: JSONObject) {
        val a = o.optJSONArray("items") ?: JSONArray()
        scheduled = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Sched(it.optString("id"), it.optString("to"), it.optString("name"), it.optString("body"),
                it.optLong("at"), it.optInt("sim", -1))
        }.sortedBy { it.at }
        Stores.changed()
    }

    fun scheduledFor(addr: String): List<Sched> {
        val k = Chats.key(addr)
        return scheduled.filter { Chats.key(it.to) == k }
    }

    fun onApps(o: JSONObject) {
        val a = o.optJSONArray("items") ?: JSONArray()
        apps = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .map { App(it.optString("p"), it.optString("l"), it.optBoolean("on")) }
        appsAccess = o.optBoolean("access")
        Stores.changed()
    }

    @Synchronized
    fun addNote(n: AppNote) {
        notes.add(0, n)
        if (notes.size > 30) notes.subList(30, notes.size).clear()
        Stores.changed()
    }

    @Synchronized
    fun notes(): List<AppNote> = notes.toList()

    @Synchronized
    fun addUssd(r: UssdReply) {
        ussd.add(0, r)
        if (ussd.size > 10) ussd.subList(10, ussd.size).clear()
        Stores.changed()
    }

    @Synchronized
    fun ussd(): List<UssdReply> = ussd.toList()

    @Synchronized
    fun addEvent(e: Event) {
        events.add(0, e)
        if (events.size > 10) events.subList(10, events.size).clear()
        Stores.changed()
    }

    @Synchronized
    fun events(): List<Event> = events.toList()

    fun onFwd(o: JSONObject) {
        fwd = o
        Stores.changed()
    }

    fun fwdResult(s: String) {
        fwdResult = s
        Stores.changed()
    }

    fun setRinging(on: Boolean) {
        ringing = on
        Stores.changed()
    }

    fun shellResult(s: String) {
        shellResult = s
        Stores.changed()
    }

    @Synchronized
    fun clear() {
        caps = emptySet()
        flags = emptySet()
        blocked = emptyList()
        scheduled = emptyList()
        apps = emptyList()
        notes.clear()
        ussd.clear()
        events.clear()
        fwd = null
        fwdResult = ""
        shellResult = ""
        Stores.changed()
    }
}
