package com.mtlive.mnotify

/**
 * Sorun raporundan kişisel veriyi ayıklar: telefon numaraları, e-posta,
 * Bluetooth adresleri, genel IP adresleri ve eşleşme anahtarı.
 *
 * Mesaj metinleri ve kişi adları zaten hiç günlüğe yazılmıyor; bu katman
 * logcat'ten ya da hata mesajlarından sızabilecek olanı yakalayan ikinci
 * emniyet. Numaranın son iki hanesi bırakılıyor ki aynı numarayla ilgili
 * satırlar raporda birbirine bağlanabilsin.
 *
 * Saf Kotlin; Android'siz test ediliyor.
 */
object Scrub {

    /**
     * logcat (threadtime) ve uygulama günlüğü satırlarının başı: zaman, PID,
     * TID, öncelik. Dokunulmaz; iki tane beş haneli PID yan yana bir telefon
     * numarası gibi görünüp siliniyordu.
     */
    private val header =
        Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}(?:\s+\d+\s+\d+\s+[VDIWEFA]\s)?""")

    /** Tek boşluk ya da tireyle bölünmüş rakam dizisi; hane sayısı ayrıca bakılıyor. */
    private val phone =
        Regex("""(?<![\p{L}\p{N}_.:/])\+?(?:\(\d{1,4}\)[ -]?)?\d(?:[ -]?\d){6,16}(?![\p{L}\p{N}_])""")
    private val mac = Regex("""(?i)(?<![0-9a-f:])(?:[0-9a-f]{2}:){5}([0-9a-f]{2})(?![0-9a-f:])""")
    private val email = Regex("""[\w.+-]+@[\w-]+(?:\.[\w-]+)+""")
    private val ipv4 = Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.])""")

    /**
     * "2026-12-11 08" de tireyle bölünmüş on rakam; raporun başındaki
     * zamanlar numara sanılıp maskeleniyordu.
     */
    private val date = Regex("""\d{4}-\d{2}-\d{2}(?: \d{2})?""")

    fun text(s: String, key: String = ""): String =
        s.lineSequence().joinToString("\n") { line(it, key) }

    fun line(l: String, key: String = ""): String {
        val h = header.find(l)?.value.orEmpty()
        return h + body(l.substring(h.length), key)
    }

    private fun body(s: String, key: String): String {
        var t = s
        if (key.length >= 8) t = t.replace(key, "[anahtar]", ignoreCase = true)
        t = email.replace(t, "[e-posta]")
        t = mac.replace(t) { "··:··:··:··:··:" + it.groupValues[1].uppercase() }
        t = ipv4.replace(t) { if (isPrivate(it)) it.value else "[ip]" }
        t = phone.replace(t) { m ->
            val digits = m.value.filter(Char::isDigit)
            if (digits.length in 9..15 && !date.matches(m.value)) "[tel …${digits.takeLast(2)}]" else m.value
        }
        return t
    }

    /** Yerel ağ, CGNAT ve döngü adresleri kişiyi göstermez, bağlantı hatasını gösterir. */
    private fun isPrivate(m: MatchResult): Boolean {
        val (a, b) = m.groupValues.drop(1).map { it.toIntOrNull() ?: 999 }
        return when (a) {
            0, 10, 127 -> true
            192 -> b == 168
            172 -> b in 16..31
            169 -> b == 254
            100 -> b in 64..127
            else -> false
        }
    }
}
