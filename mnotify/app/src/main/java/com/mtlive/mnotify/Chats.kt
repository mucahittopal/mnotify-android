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
/**
 * Depolar değiştiğinde arayüzün haberi olması için tek sinyal.
 *
 * [Chats], [Calls] ve [Directory] düz singleton; kendiliğinden gözlemlenebilir
 * değiller. Arayüz eskiden servisten olay geldikçe kendini tazeliyordu, ama
 * bildirimden hızlı cevap yazma yolu ([ReplyReceiver]) doğrudan [Chats.add]
 * çağırıyor ve o yoldan hiç olay geçmiyor - gönderilen mesaj listede
 * görünmüyordu. Artık tazeleme kaynağı olayın kendisi değil, verinin değişmesi.
 */
object Stores {

    @Volatile
    private var listener: (() -> Unit)? = null

    /** Yalnızca görünürdeki ekran dinler; çıkarken null geçer. */
    fun observe(l: (() -> Unit)?) {
        listener = l
    }

    fun changed() {
        listener?.invoke()
    }
}

/**
 * İsim yoksa rehbere, o da yoksa numaraya, o da yoksa "Bilinmeyen"e düşer.
 *
 * Rehber iki telefonun birleşimi: numara SIM'li telefonda kayıtlı değilse olay
 * isimsiz geliyor, ama bu telefonun rehberinde olabilir. Bkz. [Directory].
 */
fun displayName(name: String, number: String): String =
    name.ifBlank { Directory.name(number) }.ifBlank { number.ifBlank { "Bilinmeyen" } }

object Chats {

    /** [sim]: mesajın geldiği ya da gittiği SIM yuvası; tek SIM'de ya da bilinmiyorsa -1. */
    data class Line(val body: String, val out: Boolean, val ts: Long, val sim: Int = -1)

    class Chat(val addr: String) {
        var name: String = ""
        val lines = mutableListOf<Line>()

        /** Bildirimi açılmış ama henüz bakılmamış gelen mesaj sayısı. */
        var unread = 0

        val title: String get() = displayName(name, addr)
        val last: Line? get() = lines.lastOrNull()

        /**
         * Konuşmanın en son kullandığı hat. Cevap varsayılan olarak buradan
         * gider: iş hattına gelen mesaja kişisel hattan cevap gitmesin.
         */
        val lastSim: Int get() = lines.lastOrNull { it.sim >= 0 }?.sim ?: -1

        /** En yeni gelen mesaj; bildirimdeki "Kodu kopyala" buna bakıyor. */
        val lastIn: Line? get() = lines.lastOrNull { !it.out }

        /**
         * SIM'li telefonda bundan eski mesaj olabilir mi. İlk cevaba kadar
         * bilinmiyor, var sayılıyor; sunucu "daha yok" deyince false.
         */
        var more = true

        /** Eski mesaj isteğinin gittiği an; cevap gelince 0. */
        var askedAt = 0L

        fun loading(now: Long): Boolean = askedAt != 0L && now - askedAt < ASK_MS
    }

    /** Eski mesaj isteği cevapsız kalırsa (bağlantı koptu) bu süreden sonra yeniden sorulur. */
    const val ASK_MS = 12_000L

    private val map = LinkedHashMap<String, Chat>()

    /**
     * Aynı kişi bazen +905321234567, bazen 05321234567 olarak geliyor.
     * Son 9 haneye bakmak iki biçimi de aynı konuşmaya toplar.
     */
    fun key(addr: String): String {
        val digits = addr.filter { it.isDigit() }
        return if (digits.length >= 9) digits.takeLast(9) else addr.trim().ifBlank { "?" }
    }

    /** Bildirimlerin konuşma başına sabit kimliği. 1, 2, 50 ve 51 servise ait. */
    fun notifId(k: String): Int = 1000 + slot(k)

    /** Cevapsız çağrı bildirimleri ayrı aralıkta; konuşmalarla çakışmasın. */
    fun missedNotifId(k: String): Int = 2000 + slot(k)

    private fun slot(k: String): Int = (k.hashCode() % 1000 + 1000) % 1000

    @Synchronized
    fun add(addr: String, name: String, body: String, out: Boolean, ts: Long, sim: Int = -1): Chat {
        val k = key(addr)
        val chat = map.getOrPut(k) { Chat(addr) }
        // Olaydaki isim en güncel kaynak. Rehber yalnızca boşluğu doldurur,
        // zaten bilinen bir ismi ezmez - giden mesajlarda isim hiç gelmiyor.
        if (name.isNotBlank()) chat.name = name
        else if (chat.name.isBlank()) {
            Directory.name(addr).takeIf { it.isNotBlank() }?.let { chat.name = it }
        }

        // Aynı metin, aynı yön ve yakın zaman -> iki kaynaktan gelen tek mesaj.
        val dup = chat.lines.indexOfFirst {
            it.out == out && it.body == body && kotlin.math.abs(it.ts - ts) < 60_000
        }
        if (dup < 0) {
            chat.lines.add(Line(body, out, ts, sim))
            chat.lines.sortBy { it.ts }
            Stores.changed()
        } else if (sim >= 0 && chat.lines[dup].sim < 0) {
            // Aynı mesajın hat bilgisi taşımayan kopyası önce gelmiş olabilir:
            // ekrandan anında eklenen giden mesaj ya da eski sunucudan geçmiş.
            chat.lines[dup] = chat.lines[dup].copy(sim = sim)
            Stores.changed()
        }
        return chat
    }

    /**
     * Konuşmanın başına gelindi. Sunucudan daha eskisi istenecekse en eski
     * satırın zamanı döner, istenmeyecekse null: sunucu "daha yok" demiş ya
     * da istek hâlâ yolda. Konuşma başına aynı anda tek istek.
     *
     * Geçmiş bağlanınca yalnızca birkaç günlük geliyor ([Prefs.historyDays]);
     * konuşmanın gerisi açıldıkça sayfa sayfa iniyor.
     */
    @Synchronized
    fun olderBefore(k: String, now: Long): Long? {
        val c = map[k] ?: return null
        if (!c.more || c.loading(now)) return null
        c.askedAt = now
        return c.lines.firstOrNull()?.ts ?: now
    }

    /** İstek gönderilemedi; bir sonraki bakışta yeniden denensin. */
    @Synchronized
    fun olderFailed(k: String) {
        map[k]?.askedAt = 0
    }

    /** Sunucunun cevabı geldi; satırlar [add] ile önceden eklenmiş olmalı. */
    @Synchronized
    fun olderDone(addr: String, more: Boolean) {
        val c = map[key(addr)] ?: return
        c.more = more
        c.askedAt = 0
        Stores.changed()
    }

    /** Bildirim açan gelen mesaj: konuşma okunmamış sayılır. */
    @Synchronized
    fun bump(addr: String) {
        map[key(addr)]?.let { it.unread++ }
        Stores.changed()
    }

    /** Konuşma açıldı, cevap yazıldı ya da bildirimde "Okundu" denildi. */
    @Synchronized
    fun markRead(k: String): Boolean {
        val c = map[k] ?: return false
        if (c.unread == 0) return false
        c.unread = 0
        Stores.changed()
        return true
    }

    @Synchronized
    fun unreadTotal(): Int = map.values.sumOf { it.unread }

    /** En son mesajı en yeni olan konuşma başta. */
    @Synchronized
    fun all(): List<Chat> = map.values.sortedByDescending { it.last?.ts ?: 0 }

    @Synchronized
    fun get(k: String): Chat? = map[k]

    /**
     * Konuşmanın satırlarının kopyası. Arayüz her tazelemede yeni liste
     * almalı: aynı [Chat] nesnesini geçmek Compose'un ekranı atlamasına yol
     * açıyordu (açık konuşmaya gelen mesaj görünmüyordu). Kilit altında, çünkü
     * soket thread'i aynı anda ekliyor olabilir.
     */
    @Synchronized
    fun lines(k: String): List<Line> = map[k]?.lines?.toList().orEmpty()

    /** Rehber sonradan geldiğinde adsız kalmış konuşmaları doldurur. */
    @Synchronized
    fun refreshNames() {
        map.values.forEach { c ->
            if (c.name.isBlank()) Directory.name(c.addr).takeIf { it.isNotBlank() }
                ?.let { c.name = it }
        }
        Stores.changed()
    }

    /** SIM'li telefonda silinen konuşma buradan da kalkar. */
    @Synchronized
    fun remove(k: String) {
        if (map.remove(k) != null) Stores.changed()
    }

    @Synchronized
    fun clear() {
        map.clear()
        Stores.changed()
    }
}

/**
 * İki telefonun rehberinin istemcideki birleşimi. Bellekte durur; SIM'li
 * telefonunki her bağlantıda yeniden çekilir, bu telefonunki servis açılırken
 * okunur.
 *
 * Önce yalnızca sunucunun rehberi vardı: numara SIM'li telefonda kayıtlı
 * değilse arayan "bilinmeyen" görünüyordu, oysa aynı kişi bu telefonun
 * rehberinde kayıtlıydı. İkisi numaraya göre birleştiriliyor; aynı numara iki
 * tarafta da varsa SIM'li telefondaki isim geçerli.
 *
 * İki işe yarıyor: isimsiz gelen olaylarda ve hiç yazışılmamış numaralarda
 * isim göstermek, bir de yeni mesaj ekranındaki kişi seçici.
 */
object Directory {

    /** [local]: kayıt yalnızca bu telefonun rehberinden geliyor. */
    data class Entry(val name: String, val number: String, val local: Boolean = false)

    private var remote: List<Entry> = emptyList()
    private var mine: List<Entry> = emptyList()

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

    /** SIM'li telefonun rehberi. */
    fun replace(list: List<Entry>) {
        synchronized(this) { remote = list }
        rebuild()
    }

    /** Bu telefonun kendi rehberi. */
    fun setLocal(list: List<Entry>) {
        synchronized(this) { mine = list.map { it.copy(local = true) } }
        rebuild()
    }

    private fun rebuild() {
        val (r, l) = synchronized(this) { remote to mine }
        // Sıralama ve ön hesap 1500 kayıtta yüzlerce ms sürebiliyor; kilit
        // altında yapılırsa arayüzdeki arama o süre boyunca donuyor. Yeni
        // tablo kilit dışında kurulup içeride yalnızca yerine takılıyor.
        val map = LinkedHashMap<String, Entry>()
        // Aynı kişinin birden fazla numarası ayrı kayıt; anahtar numaraya göre.
        // Önce bu telefon, sonra SIM'li telefon: çakışmada ikincisi kalır.
        l.forEach { map[Chats.key(it.number)] = it }
        r.forEach { map[Chats.key(it.number)] = it }
        val built = map.values
            .sortedWith { a, b -> tr.compare(a.name, b.name) }
            .map { Row(it, fold(it.name), it.number.filter(Char::isDigit), t9Words(it.name)) }

        synchronized(this) {
            byKey.clear()
            byKey.putAll(map)
            rows = built
        }
        Stores.changed()
    }

    @Synchronized
    fun name(num: String): String = byKey[Chats.key(num)]?.name.orEmpty()

    @Synchronized
    fun size(): Int = byKey.size

    /** Yalnızca bu telefonda kayıtlı olan numara sayısı. */
    @Synchronized
    fun localOnly(): Int = byKey.values.count { it.local }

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
        // Alan tuş takımı açtığı için sorgu çoğunlukla salt rakam; katlanmış
        // isimde rakam bulunmadığından o taramayı hiç yapmamak gerekiyor.
        val hasLetter = needle.any { !it.isDigit() }

        return rows.asSequence()
            .filter { r ->
                (digits.isNotEmpty() && (
                        r.digits.contains(digits) ||
                                // T9: kelimelerden biri girilen tuşlarla başlıyorsa.
                                r.t9.any { it.startsWith(digits) }
                        )) || (hasLetter && r.folded.contains(needle))
            }
            .take(50)
            .map { it.entry }
            .toList()
    }

    @Synchronized
    fun clear() {
        remote = emptyList()
        mine = emptyList()
        byKey.clear()
        rows = emptyList()
        Stores.changed()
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

    /**
     * REDDEDILDI cevapsız sayılmaz: kullanıcı çağrıyı görüp kapatmış, rozet ve
     * "Cevapsız çağrı" bildirimi onun için değil.
     */
    enum class Kind { GELEN, CEVAPSIZ, GIDEN, REDDEDILDI }

    data class Entry(
        val number: String,
        val name: String,
        val ts: Long,
        val kind: Kind,
        /** Görüşme süresi (saniye); -1: sunucunun çağrı kaydından henüz gelmedi. */
        val dur: Int = -1,
        /** SIM yuvası; tek SIM'de ya da bilinmiyorsa -1. */
        val sim: Int = -1,
        /** Kayıttan gelen ek bilgi: "Cevaplanmadı", "Engellendi", "Sesli mesaj". */
        val note: String = ""
    ) {
        val title: String get() = displayName(name, number)
    }

    /**
     * SIM'li telefonun çağrı kaydındaki bir satır. Durum olayları (RINGING,
     * OFFHOOK, IDLE) çağrının nasıl bittiğini söylemiyor; reddedilen ve
     * cevapsız kalan ikisi de "RINGING sonra IDLE". Kayıt söylüyor.
     *
     * [type] Android'in CallLog.Calls.TYPE değeri, [dur] saniye.
     */
    data class Result(
        val number: String,
        val name: String,
        val date: Long,
        val type: Int,
        val dur: Int,
        val sim: Int = -1
    )

    // CallLog.Calls.*_TYPE. Bu dosya saf Kotlin kalsın diye kopyalandı.
    const val T_INCOMING = 1
    const val T_OUTGOING = 2
    const val T_MISSED = 3
    const val T_VOICEMAIL = 4
    const val T_REJECTED = 5
    const val T_BLOCKED = 6
    const val T_ANSWERED_EXTERNALLY = 7

    /** Süren çağrı. Bitince (IDLE) sonuçlandırılıp listeye yazılıyor. */
    private class Open(val kind: Kind, val ts: Long) {
        var number = ""
        var name = ""
        var answered = false

        /** Bu telefondan Reddet'e basıldı; cevapsız değil reddedilmiş sayılır. */
        var rejected = false
        var sim = -1

        /** Çağrı kaydı çağrı kapanmadan geldiyse kapanışta uygulanır. */
        var result: Result? = null
    }

    private val list = mutableListOf<Entry>()
    private var open: Open? = null

    /** Bu zamandan eski cevapsızlar görülmüş sayılır; rozet onları saymaz. */
    private var seenUntil = 0L

    /**
     * Sunucudan gelen çağrı durumlarını yürütür. Sonuçlanan çağrıyı döner,
     * böylece çağıran taraf cevapsız çağrı için bildirim açabilir.
     */
    @Synchronized
    fun onState(state: String, number: String, name: String, ts: Long, sim: Int = -1): Entry? {
        val o = open
        when (state) {
            "RINGING", "DIALING" -> {
                val cur = o ?: Open(
                    if (state == "DIALING") Kind.GIDEN else Kind.GELEN, ts
                ).also { open = it }
                // Numarasız kopya önce gelebiliyor; dolusunu kaçırma.
                if (number.isNotBlank()) cur.number = number
                if (name.isNotBlank()) cur.name = name
                if (sim >= 0) cur.sim = sim
            }

            "OFFHOOK" -> {
                // RINGING ya da DIALING görmeden OFFHOOK: SIM'li telefonun
                // kendisinden yapılan giden çağrı. PHONE_STATE giden çağrı için
                // DIALING yayınlamıyor, doğrudan OFFHOOK geliyor; DIALING yalnızca
                // sunucu istemci adına aradığında var. Yok sayılınca bu çağrılar
                // listeye hiç girmiyordu.
                val cur = o ?: Open(Kind.GIDEN, ts).also { open = it }
                cur.answered = true
                if (number.isNotBlank()) cur.number = number
                if (name.isNotBlank()) cur.name = name
                if (sim >= 0) cur.sim = sim
            }

            "IDLE" -> {
                val cur = o ?: return null
                open = null

                // Cevaplanmamış gelen çağrı cevapsızdır, burada reddedilmişse
                // reddedilmiştir; gidende cevaplanma bunu değiştirmez.
                val kind = when {
                    cur.kind != Kind.GELEN || cur.answered -> cur.kind
                    cur.rejected -> Kind.REDDEDILDI
                    else -> Kind.CEVAPSIZ
                }
                var e = Entry(
                    cur.number,
                    cur.name.ifBlank { Directory.name(cur.number) },
                    cur.ts,
                    kind,
                    sim = cur.sim
                )
                cur.result?.let { e = refine(e, it) }
                insert(e)
                return e
            }
        }
        return null
    }

    /** Liste yeniden eskiye sıralı; yerini bulup araya ekler, 200'de keser. */
    private fun insert(e: Entry) {
        val at = list.indexOfFirst { it.ts <= e.ts }
        list.add(if (at < 0) list.size else at, e)
        if (list.size > 200) list.subList(200, list.size).clear()
        Stores.changed()
    }

    /**
     * Sunucunun çağrı kaydından gelen kesin sonuç. Eşleşen girişi günceller;
     * eşleşen yoksa (olaylar kaybolmuş ya da kuyruktan düşmüş) yeni giriş
     * açar. Çağrı hâlâ açıksa sonuç bekletilir, kapanışta uygulanır.
     *
     * Dönen çift (önceki, sonraki): çağıran taraf cevapsız sanılıp sonradan
     * reddedildiği anlaşılan çağrının bildirimini kaldırabilsin. Bekletildiyse null.
     * Aynı sonuç iki kez gelirse (kuyruk tekrarı) ikincisi aynı girişi bulur,
     * yani işlem tekrarlanabilir.
     */
    @Synchronized
    fun onResult(r: Result): Pair<Entry?, Entry>? {
        open?.let { o ->
            if (sameCall(o.number, o.ts, r)) {
                o.result = r
                return null
            }
        }
        val at = list.indices
            .filter { sameCall(list[it].number, list[it].ts, r) }
            .minByOrNull { kotlin.math.abs(list[it].ts - r.date) }
        if (at != null) {
            val before = list[at]
            val after = refine(before, r)
            if (after != before) {
                list[at] = after
                Stores.changed()
            }
            return before to after
        }
        val fresh = refine(
            Entry(r.number, r.name.ifBlank { Directory.name(r.number) }, r.date, Kind.GELEN),
            r
        )
        insert(fresh)
        return null to fresh
    }

    /**
     * Kayıttaki zaman çağrının açıldığı an, olaydaki zaman yayının geldiği an;
     * arada bir iki saniye olur. Numara gizliyse yalnızca zaman yakınlığına bakılır.
     */
    private fun sameCall(number: String, ts: Long, r: Result): Boolean {
        val gap = kotlin.math.abs(ts - r.date)
        if (gap > 60_000) return false
        if (number.isBlank() || r.number.isBlank()) return gap <= 15_000
        return Chats.key(number) == Chats.key(r.number)
    }

    private fun refine(e: Entry, r: Result): Entry {
        val kind = when (r.type) {
            T_INCOMING, T_VOICEMAIL, T_ANSWERED_EXTERNALLY -> Kind.GELEN
            T_OUTGOING -> Kind.GIDEN
            T_MISSED -> Kind.CEVAPSIZ
            T_REJECTED, T_BLOCKED -> Kind.REDDEDILDI
            // Üreticiye özel türler: olaylardan çıkarılan yön geçerli kalsın.
            else -> e.kind
        }
        val note = when (r.type) {
            // Meşgul, çalıp açılmadı ya da arayan vazgeçti: kayıt bunları ayırmıyor.
            T_OUTGOING -> if (r.dur <= 0) "Cevaplanmadı" else ""
            T_VOICEMAIL -> "Sesli mesaj"
            T_BLOCKED -> "Engellendi"
            T_ANSWERED_EXTERNALLY -> "Başka cihazda cevaplandı"
            else -> ""
        }
        return e.copy(
            number = e.number.ifBlank { r.number },
            name = e.name.ifBlank { r.name },
            kind = kind,
            dur = r.dur,
            sim = if (r.sim >= 0) r.sim else e.sim,
            note = note
        )
    }

    /** Bu telefondan Reddet'e basıldı. Çağrı kapanınca cevapsız değil reddedilmiş sayılır. */
    @Synchronized
    fun rejectOpen() {
        open?.let { if (it.kind == Kind.GELEN && !it.answered) it.rejected = true }
    }

    /** Çalan ya da süren çağrının SIM yuvası; bilinmiyorsa -1. */
    @Synchronized
    fun openSim(): Int = open?.sim ?: -1

    @Synchronized
    fun isOpen(): Boolean = open != null

    /** Çalan, henüz cevaplanmamış gelen çağrı var mı. Kilit ekranı bunu izliyor. */
    @Synchronized
    fun ringing(): Boolean = open?.let { it.kind == Kind.GELEN && !it.answered } == true

    /**
     * Sunucunun nabzı "çağrı yok" diyorsa ama bizde süren bir çağrı varsa onu
     * sonuçlandırır: IDLE olayı kaçmış demektir - bağlantı tam o anda kopmuş ya
     * da sunucu yeniden kurulmuş. Çağrının hemen ardından gelen, ondan önce
     * hesaplanmış bir nabız yanıltmasın diye yalnızca çağrı başlangıcından
     * belirgin biçimde sonraki nabız geçerli.
     */
    @Synchronized
    fun settle(statusTs: Long): Entry? {
        val cur = open ?: return null
        if (statusTs - cur.ts < 3000) return null
        return onState("IDLE", "", "", statusTs)
    }

    /**
     * Süren çağrının başlığı. OFFHOOK gibi durum olayları numarasız geldiği
     * için bildirimde "Bilinmeyen" görünmesin diye biriken kimlik kullanılıyor.
     */
    @Synchronized
    fun openTitle(): String = open?.let { displayName(it.name, it.number) }.orEmpty()

    @Synchronized
    fun all(): List<Entry> = list.toList()

    /** Rozet yalnızca görülmemiş cevapsızları sayar, yoksa sonsuza dek birikir. */
    @Synchronized
    fun missedCount(): Int = list.count { it.kind == Kind.CEVAPSIZ && it.ts > seenUntil }

    /** Çağrılar sekmesi açıldığında çağrılır. */
    @Synchronized
    fun markSeen() {
        val newest = list.firstOrNull()?.ts ?: return
        if (newest <= seenUntil) return
        seenUntil = newest
        Stores.changed()
    }

    @Synchronized
    fun clear() {
        list.clear()
        open = null
        seenUntil = 0
        Stores.changed()
    }
}
