package com.mtlive.relay

/**
 * Istemci tarafinda konusma bazli mesaj deposu. Bellekte durur; kalici kayit
 * sunucudaki journal ve SMS veritabani. Servis yeniden basladiginda resume +
 * sync ile yeniden doluyor.
 *
 * Iki kaynaktan besleniyor: canli olaylar (sms_in / sms_out) ve baglanti
 * kurulunca gelen backlog. Ayni mesaj iki kaynaktan da gelebildigi icin
 * [add] tekrari eler.
 */
object Chats {

    data class Line(val body: String, val out: Boolean, val ts: Long)

    class Chat(val addr: String) {
        var name: String = ""
        val lines = mutableListOf<Line>()

        val title: String get() = name.ifBlank { addr.ifBlank { "Bilinmeyen" } }
        val last: Line? get() = lines.lastOrNull()
    }

    private val map = LinkedHashMap<String, Chat>()

    /**
     * Ayni kisi bazen +905321234567, bazen 05321234567 olarak geliyor.
     * Son 9 haneye bakmak iki bicimi de ayni konusmaya toplar.
     */
    fun key(addr: String): String {
        val digits = addr.filter { it.isDigit() }
        return if (digits.length >= 9) digits.takeLast(9) else addr.trim().ifBlank { "?" }
    }

    /** Bildirimlerin konusma basina sabit kimligi. 1, 2 ve 50 servise ait. */
    fun notifId(k: String): Int = 1000 + (k.hashCode() % 1000 + 1000) % 1000

    @Synchronized
    fun add(addr: String, name: String, body: String, out: Boolean, ts: Long): Chat {
        val k = key(addr)
        val chat = map.getOrPut(k) { Chat(addr) }
        if (name.isNotBlank()) chat.name = name

        // Ayni metin, ayni yon ve yakin zaman -> iki kaynaktan gelen tek mesaj.
        val dup = chat.lines.any {
            it.out == out && it.body == body && kotlin.math.abs(it.ts - ts) < 60_000
        }
        if (!dup) {
            chat.lines.add(Line(body, out, ts))
            chat.lines.sortBy { it.ts }
        }
        return chat
    }

    /** En son mesaji en yeni olan konusma basta. */
    @Synchronized
    fun all(): List<Chat> = map.values.sortedByDescending { it.last?.ts ?: 0 }

    @Synchronized
    fun get(k: String): Chat? = map[k]

    @Synchronized
    fun clear() = map.clear()
}
