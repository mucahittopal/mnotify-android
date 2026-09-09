package com.mtlive.mnotify

import java.text.Collator
import java.util.Locale

/**
 * İstemci tarafında konuşma bazlı mesaj deposu. Bellekte durur; kalıcı kayıt
 * sunucudaki journal ve SMS veritabanı. Servis yeniden başladığında resume +
 * sync ile yeniden doluyor.
 *
 * İki kaynaktan besleniyor: canlı olaylar (sms_in / sms_out) ve bağlantı
 * kurulunca gelen backlog. Aynı mesaj iki kaynaktan da gelebildiği için
 * [add] tekrarı eler.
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
     * Aynı kişi bazen +905321234567, bazen 05321234567 olarak geliyor.
     * Son 9 haneye bakmak iki biçimi de aynı konuşmaya toplar.
     */
    fun key(addr: String): String {
        val digits = addr.filter { it.isDigit() }
        return if (digits.length >= 9) digits.takeLast(9) else addr.trim().ifBlank { "?" }
    }

    /** Bildirimlerin konuşma başına sabit kimliği. 1, 2 ve 50 servise ait. */
    fun notifId(k: String): Int = 1000 + (k.hashCode() % 1000 + 1000) % 1000

    @Synchronized
    fun add(addr: String, name: String, body: String, out: Boolean, ts: Long): Chat {
        val k = key(addr)
        val chat = map.getOrPut(k) { Chat(addr) }
        // Olaydaki isim en güncel kaynak. Rehber yalnızca boşluğu doldurur,
        // zaten bilinen bir ismi ezmez - giden mesajlarda isim hiç gelmiyor.
        if (name.isNotBlank()) chat.name = name
        else if (chat.name.isBlank()) {
            Directory.name(addr).takeIf { it.isNotBlank() }?.let { chat.name = it }
        }

        // Aynı metin, aynı yön ve yakın zaman -> iki kaynaktan gelen tek mesaj.
        val dup = chat.lines.any {
            it.out == out && it.body == body && kotlin.math.abs(it.ts - ts) < 60_000
        }
        if (!dup) {
            chat.lines.add(Line(body, out, ts))
            chat.lines.sortBy { it.ts }
        }
        return chat
    }

    /** En son mesajı en yeni olan konuşma başta. */
    @Synchronized
    fun all(): List<Chat> = map.values.sortedByDescending { it.last?.ts ?: 0 }

    @Synchronized
    fun get(k: String): Chat? = map[k]

    /** Rehber sonradan geldiğinde adsız kalmış konuşmaları doldurur. */
    @Synchronized
    fun refreshNames() {
        map.values.forEach { c ->
            if (c.name.isBlank()) Directory.name(c.addr).takeIf { it.isNotBlank() }
                ?.let { c.name = it }
        }
    }

    @Synchronized
    fun clear() = map.clear()
}

/**
 * Sunucudan gelen rehberin istemcideki kopyası. Bellekte durur ve her
 * bağlantıda yeniden çekilir; kalıcı kayıt SIM'li telefonun kendi rehberi.
 *
 * İki işe yarıyor: giden mesajlarda ve rehberde olup hiç yazışmadığımız
 * numaralarda isim göstermek, bir de yeni mesaj ekranındaki kişi seçici.
 */
object Directory {

    data class Entry(val name: String, val number: String)

    /**
     * Aramada kullanılan hazır alanlar. Rehber 1500 kaydı aşabildiği için
     * sıralama ve tuş karşılıkları her tuş vuruşunda değil, rehber
     * yenilenirken bir kez hesaplanıyor.
     */
    private class Row(
        val entry: Entry,
        val folded: String,
        val digits: String,
        val t9: List<String>
    )

    private val byKey = LinkedHashMap<String, Entry>()
    private var rows: List<Row> = emptyList()

    // Türkçe sıralama: ç c'den, ş s'den, ı i'den sonra gelmeli.
    private val tr: Collator = Collator.getInstance(Locale("tr", "TR"))

    @Synchronized
    fun replace(list: List<Entry>) {
        byKey.clear()
        // Aynı kişinin birden fazla numarası ayrı kayıt; anahtar numaraya göre.
        list.forEach { byKey[Chats.key(it.number)] = it }

        rows = byKey.values
            .sortedWith { a, b -> tr.compare(a.name, b.name) }
            .map { Row(it, fold(it.name), it.number.filter(Char::isDigit), t9Words(it.name)) }
    }

    @Synchronized
    fun name(num: String): String = byKey[Chats.key(num)]?.name.orEmpty()

    @Synchronized
    fun size(): Int = byKey.size

    /**
     * Arama için katlama: harf büyüklüğü ve aksan farkını yutar, böylece
     * "ayse" yazınca "Ayşe" de bulunur.
     *
     * Java'nın ignoreCase karşılaştırması Türkçe'de doğru sonuç vermiyor:
     * İ/i ve I/ı çiftlerini eşleştiremiyor. O yüzden karşılaştırmadan önce
     * iki taraf da düzleniyor.
     */
    private fun fold(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(
            when (c) {
                'ç', 'Ç' -> 'c'
                'ğ', 'Ğ' -> 'g'
                'ı', 'I', 'İ', 'i' -> 'i'
                'ö', 'Ö' -> 'o'
                'ş', 'Ş' -> 's'
                'ü', 'Ü' -> 'u'
                else -> c.lowercaseChar()
            }
        )
        return sb.toString()
    }

    /**
     * Telefon tuş takımının Türkçe harf dağılımı (E.161'in Türkçe uyarlaması):
     * ç 2'de, ğ ve ı/i 4'te, ö 6'da, ş 7'de, ü 8'de.
     *
     * Numara alanında tuş takımı açık olduğu için isim yazılamıyor; T9 ile
     * aynı tuşlardan isim de aranabiliyor.
     */
    private fun t9(c: Char): Char? = when (c.lowercaseChar()) {
        'a', 'b', 'c', 'ç' -> '2'
        'd', 'e', 'f' -> '3'
        'g', 'ğ', 'h', 'ı', 'i' -> '4'
        'j', 'k', 'l' -> '5'
        'm', 'n', 'o', 'ö' -> '6'
        'p', 'q', 'r', 's', 'ş' -> '7'
        't', 'u', 'ü', 'v' -> '8'
        'w', 'x', 'y', 'z' -> '9'
        else -> null
    }

    /**
     * İsmin her kelimesinin tuş karşılığı. Kelime kelime tutuluyor ki
     * "Ahmet Yılmaz" kaydı soyadın baş harflerinden de bulunabilsin.
     */
    private fun t9Words(name: String): List<String> =
        name.split(' ', '	', '-', '.', ',').mapNotNull { w ->
            w.mapNotNull { t9(it) }.joinToString("").ifBlank { null }
        }

    /**
     * İsim, numara veya tuş karşılığı üzerinden arar.
     * Boş sorgu ilk 50 kaydı döner.
     */
    @Synchronized
    fun search(q: String): List<Entry> {
        val t = q.trim()
        if (t.isBlank()) return rows.take(50).map { it.entry }

        val needle = fold(t)
        val digits = t.filter(Char::isDigit)

        return rows.filter { r ->
            r.folded.contains(needle) ||
                    (digits.isNotEmpty() && (
                            r.digits.contains(digits) ||
                                    // T9: kelimelerden biri girilen tuşlarla başlıyorsa.
                                    r.t9.any { it.startsWith(digits) }
                            ))
        }.take(50).map { it.entry }
    }

    @Synchronized
    fun clear() {
        byKey.clear()
        rows = emptyList()
    }
}


/**
 * İstemcideki çağrı geçmişi.
 *
 * Çağrı bildirimi yalnızca çağrı sürerken duruyor; telefona o anda bakmayan
 * kullanıcı çağrının olduğunu hiç öğrenemiyordu. Burada kalıcı bir kayıt
 * tutuluyor ve arayüzde mesajların yanında ayrı bir bölüm olarak gösteriliyor.
 *
 * [Chats] gibi bellekte durur; kalıcı kaynak sunucudaki journal, bağlantı
 * kurulunca resume ile yeniden doluyor.
 */
object Calls {

    enum class Kind { GELEN, CEVAPSIZ, GIDEN }

    data class Entry(val number: String, val name: String, val ts: Long, val kind: Kind) {
        val title: String get() = name.ifBlank { number.ifBlank { "Bilinmeyen" } }
    }

    private val list = mutableListOf<Entry>()

    // Süren çağrının durumu: bitince (IDLE) sonuçlandırılıp listeye yazılıyor.
    private var openKind: Kind? = null
    private var openNumber = ""
    private var openName = ""
    private var openTs = 0L
    private var answered = false

    /**
     * Sunucudan gelen çağrı durumlarını yürütür. Sonuçlanan çağrıyı döner,
     * böylece çağıran taraf cevapsız çağrı için bildirim açabilir.
     */
    @Synchronized
    fun onState(state: String, number: String, name: String, ts: Long): Entry? {
        when (state) {
            "RINGING", "DIALING" -> {
                if (openKind == null) {
                    openKind = if (state == "DIALING") Kind.GIDEN else Kind.GELEN
                    openTs = ts
                    answered = false
                }
                // Numarasız kopya önce gelebiliyor; dolusunu kaçırma.
                if (number.isNotBlank()) openNumber = number
                if (name.isNotBlank()) openName = name
            }

            "OFFHOOK" -> {
                answered = true
                if (number.isNotBlank()) openNumber = number
                if (name.isNotBlank()) openName = name
            }

            "IDLE" -> {
                val k = openKind ?: return null
                val kind = when {
                    k == Kind.GIDEN -> Kind.GIDEN
                    answered -> Kind.GELEN
                    else -> Kind.CEVAPSIZ
                }
                val e = Entry(openNumber, openName.ifBlank { Directory.name(openNumber) }, openTs, kind)
                openKind = null
                openNumber = ""
                openName = ""
                answered = false

                // Aynı çağrı iki kez sonuçlanmasın (IDLE de çift geliyor).
                if (list.any { it.ts == e.ts && it.kind == e.kind }) return null
                list.add(e)
                list.sortByDescending { it.ts }
                if (list.size > 200) list.subList(200, list.size).clear()
                return e
            }
        }
        return null
    }

    @Synchronized
    fun all(): List<Entry> = list.toList()

    @Synchronized
    fun missedCount(): Int = list.count { it.kind == Kind.CEVAPSIZ }

    @Synchronized
    fun clear() {
        list.clear()
        openKind = null
        openNumber = ""
        openName = ""
        answered = false
    }
}
