package com.mtlive.mnotify

/**
 * SMS'teki tek kullanımlık kodu bulur; bildirimdeki "Kodu kopyala" düğmesi
 * bunu kullanıyor.
 *
 * Yanlış pozitif, yanlış negatiften pahalı: kodu olmayan bir mesaja kopyala
 * düğmesi koymak sipariş, kart ya da telefon numarasını "kod" diye önermek
 * demek. O yüzden yalnızca kod anlatan bir kelimenin yakınındaki 4-8 haneli
 * (ya da 123-456 biçimindeki) sayıya bakılıyor; öyle bir kelime yoksa sonuç yok.
 *
 * Saf Kotlin; Android'siz test ediliyor.
 */
object Otp {

    /** Kelime başında aranan, katlanmış ön ekler: "kodunuz", "şifreniz", "doğrulayın". */
    private val prefixes = listOf(
        "kod", "code", "sifre", "parola", "dogrula", "verif", "passcode", "password",
        "tek kullanim"
    )

    /** Kısa oldukları için tam kelime olarak aranan anahtarlar. */
    private val exact = listOf("otp", "pin")

    /**
     * Bu kelimeler sayının hemen önündeyse o sayı kod değil: sipariş, takip,
     * hesap numarası ya da kartın son haneleri.
     */
    private val notCode = listOf(
        "numara", "siparis", "takip", "referans", "iban", "hesap", "hane", "ile biten",
        "order", "tracking", "account"
    )

    private val money = Regex("""^\s?(tl\b|try\b|usd\b|eur\b|gbp\b|lira|₺|\$|€|£)""")
    private val candidate = Regex("""\d{3}[ -]\d{3}|\d{4,8}""")

    /** Kod ile anahtar kelime arasındaki en büyük uzaklık (karakter). */
    private const val MAX_GAP = 80

    fun find(body: String): String? {
        val text = fold(body)
        val keys = keywordSpans(text)
        if (keys.isEmpty()) return null

        var best: String? = null
        var bestScore = Int.MAX_VALUE
        for (m in candidate.findAll(body)) {
            val s = m.range.first
            val e = m.range.last + 1
            if (!standalone(body, s, e) || excluded(text, s, e)) continue
            // Kod çoğunlukla kelimeden sonra gelir ("kodunuz: 1234"); önce
            // gelen ("1234 is your code") yarım puan geride.
            val score = keys.minOf { (ks, ke) ->
                when {
                    s >= ke -> s - ke
                    e <= ks -> (ks - e) * 2
                    else -> 0
                }
            }
            if (score < bestScore) {
                bestScore = score
                best = m.value.filter(Char::isDigit)
            }
        }
        return best?.takeIf { bestScore <= MAX_GAP }
    }

    /** Anahtar kelimelerin [başlangıç, kelime sonu) aralıkları, katlanmış metinde. */
    private fun keywordSpans(t: String): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        fun wordEnd(from: Int): Int {
            var i = from
            while (i < t.length && t[i].isLetter()) i++
            return i
        }
        for (w in prefixes) {
            var i = t.indexOf(w)
            while (i >= 0) {
                if (i == 0 || !t[i - 1].isLetter()) out += i to wordEnd(i + w.length)
                i = t.indexOf(w, i + 1)
            }
        }
        for (w in exact) {
            var i = t.indexOf(w)
            while (i >= 0) {
                val end = i + w.length
                val startOk = i == 0 || !t[i - 1].isLetter()
                val endOk = end >= t.length || !t[end].isLetter()
                if (startOk && endOk) out += i to end
                i = t.indexOf(w, i + 1)
            }
        }
        return out
    }

    /**
     * Sayı kendi başına mı duruyor. Harfe ya da rakama yapışık olan bir
     * kelimenin parçası ("YAZ2024"); boşluk ya da tireyle süren olan bir
     * telefon veya kart numarasının parçası ("0850 222 0 222"); nokta, virgül,
     * iki nokta ya da bölüyle süren olan tutar, saat ya da tarih.
     */
    private fun standalone(b: String, s: Int, e: Int): Boolean {
        val before = b.getOrNull(s - 1)
        val after = b.getOrNull(e)
        if (before != null && (before.isLetterOrDigit() || before == '+')) return false
        if (after != null && after.isLetterOrDigit()) return false
        if ((before == ' ' || before == '-') && b.getOrNull(s - 2)?.isDigit() == true) return false
        if ((after == ' ' || after == '-') && b.getOrNull(e + 1)?.isDigit() == true) return false
        if (before != null && before in ".,:/" && b.getOrNull(s - 2)?.isDigit() == true) return false
        if (after != null && after in ".,:/" && b.getOrNull(e + 1)?.isDigit() == true) return false
        return true
    }

    private fun excluded(t: String, s: Int, e: Int): Boolean {
        val after = t.substring(e, minOf(t.length, e + 12))
        if (money.containsMatchIn(after)) return true
        if (after.trimStart().startsWith("ile biten")) return true
        val before = t.substring(maxOf(0, s - 24), s)
        return notCode.any { before.contains(it) }
    }

    /**
     * Büyük-küçük harf ve Türkçe karakter farkını yutar; uzunluğu korur, böylece
     * katlanmış metindeki konumlar asıl metinde de geçerli.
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
}
