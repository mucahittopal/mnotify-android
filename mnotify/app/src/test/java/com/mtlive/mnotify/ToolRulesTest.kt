package com.mtlive.mnotify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Araçlar sekmesinin saf kuralları: USSD, iletim metni, zamanlama, engelleme, eşleşme kodu. */
class ToolRulesTest {

    @Test
    fun `USSD yalnızca yıldız ya da kareyle başlayıp kareyle biten kodları kabul eder`() {
        assertTrue(UssdRules.valid("*123#"))
        assertTrue(UssdRules.valid("*100*1#"))
        assertTrue(UssdRules.valid("#31#"))
        assertTrue(UssdRules.valid(" *123# "))
        assertFalse(UssdRules.valid("123"))
        assertFalse(UssdRules.valid("*123"))
        assertFalse(UssdRules.valid("*#"))
        assertFalse(UssdRules.valid("*12a#"))
        // Komut enjeksiyonu ya da uzun girdi değil; yalnızca rakam, * ve #.
        assertFalse(UssdRules.valid("*1;reboot#"))
        assertFalse(UssdRules.valid("*" + "1".repeat(60) + "#"))
    }

    @Test
    fun `USSD hata kodları okunur metne döner`() {
        assertEquals("Operatör kodu kabul etmedi", UssdRules.failText(-1))
        assertTrue(UssdRules.failText(-2).startsWith("USSD şu an"))
        assertEquals("Hata (7)", UssdRules.failText(7))
    }

    @Test
    fun `iletim metni gönderen ve gövdeyi taşır, gizli numarayı adlandırır`() {
        assertEquals("SMS · Ali (+905321234567)\nmerhaba", ForwardText.sms("+905321234567", "Ali", "merhaba"))
        assertEquals("SMS · 5555\nkod 1234", ForwardText.sms("5555", "", "kod 1234"))
        assertEquals("Cevapsız çağrı · Gizli numara", ForwardText.missed("", ""))
        assertEquals("Banka · Hesap\n100 TL", ForwardText.app("Banka", "Hesap", "100 TL"))
        assertEquals("Banka", ForwardText.app("Banka", "", ""))
    }

    @Test
    fun `anahtar maskesi yalnızca son dört karakteri gösterir`() {
        assertEquals("", ForwardText.mask(""))
        assertEquals("…wxyz", ForwardText.mask("123456:abcdefwxyz"))
    }

    @Test
    fun `zamanlama geçmişi, bir yıldan uzağı ve dolu listeyi reddeder`() {
        val now = 1_800_000_000_000L
        assertNull(ScheduleRules.reject(now + 60_000, now, 0))
        // Seçicide dakika seçiliyor; içinde bulunulan dakika geçmiş sayılmaz.
        assertNull(ScheduleRules.reject(now - 30_000, now, 0))
        assertNotNull(ScheduleRules.reject(now - 5 * 60_000, now, 0))
        assertNotNull(ScheduleRules.reject(now + 400L * 86_400_000L, now, 0))
        assertNotNull(ScheduleRules.reject(now + 60_000, now, Scheduled.MAX))
    }

    @Test
    fun `alarm biraz erken çalarsa mesaj yine gider, en yakını seçilir`() {
        val now = 1_800_000_000_000L
        assertTrue(ScheduleRules.isDue(now + 3_000, now))
        assertFalse(ScheduleRules.isDue(now + 60_000, now))
        assertEquals(5L, ScheduleRules.next(listOf(9L, 5L, 7L)))
        assertNull(ScheduleRules.next(emptyList()))
    }

    @Test
    fun `zamanlanmış mesaj JSON'dan geri okunur, eksik alan reddedilir`() {
        val item = Scheduled.Item("a1", "+905321234567", "selam", 1_800_000_000_000L, 1)
        assertEquals(item, Scheduled.Item.of(item.json()))
        assertNull(Scheduled.Item.of(JSONObject().put("id", "x").put("to", "").put("body", "b")))
        assertNull(Scheduled.Item.of(JSONObject().put("id", "x").put("to", "5").put("body", "")))
        // Gövde sınırı: dosya ve satır şişmesin.
        val long = Scheduled.Item.of(JSONObject().put("id", "x").put("to", "5").put("body", "a".repeat(5000)))
        assertEquals(2000, long!!.body.length)
        assertEquals(-1, Scheduled.Item.of(JSONObject().put("id", "x").put("to", "5").put("body", "b"))!!.sim)
    }

    @Test
    fun `engelleme iki numara biçimini aynı sayar, boş girişi reddeder`() {
        val keys = setOf(BlockRules.keyOf("+90 532 123 45 67")!!)
        assertTrue(BlockRules.matches(keys, "05321234567"))
        assertTrue(BlockRules.matches(keys, "+905321234567"))
        assertFalse(BlockRules.matches(keys, "05321234568"))
        assertNull(BlockRules.keyOf(""))
        assertNull(BlockRules.keyOf("   "))
        // Gizli numara engellenemez; "?" anahtarı her gizli aramayı yakalardı.
        assertFalse(BlockRules.matches(keys, ""))
        // Kısa numaralar (operatör, banka) olduğu gibi.
        assertEquals("4440000", BlockRules.keyOf("4440000"))
    }

    @Test
    fun `eşleşme kodu tek başına ya da portla yazılabilir`() {
        assertEquals("123456" to null, AdbRules.parsePairing("123456"))
        assertEquals("123456" to 37811, AdbRules.parsePairing(" 123456:37811 "))
        assertEquals("123456" to 37811, AdbRules.parsePairing("123456 37811"))
        assertNull(AdbRules.parsePairing("12345"))
        assertNull(AdbRules.parsePairing("1234567"))
        assertNull(AdbRules.parsePairing("123456:abc"))
        assertNull(AdbRules.parsePairing("123456:80"))
        assertNull(AdbRules.parsePairing(""))
    }

    @Test
    fun `pil uyarısı eşikte bir kez, şarj ya da yüzde 25 yeniden kurar`() {
        var sent = false
        fun step(b: Int, ch: Boolean = false): Boolean = PhoneEvents.lowStep(b, ch, sent).let { (fire, s) -> sent = s; fire }
        assertFalse(step(40))
        assertFalse(step(16))
        assertTrue(step(15))
        // Eşikte oynayan pil: 14, 16, 15 yeniden uyarmaz.
        assertFalse(step(14))
        assertFalse(step(16))
        assertFalse(step(15))
        // Okunamayan değer durumu değiştirmez.
        assertFalse(step(-1))
        assertTrue(sent)
        // Şarja takıldı, sonra yine düştü: yeniden uyarır.
        assertFalse(step(14, ch = true))
        assertTrue(step(13))
        assertFalse(step(25))
        assertTrue(step(10))
    }

    @Test
    fun `telefon uyarılarının metni, tanınmayan olay sessiz`() {
        val boot = PhoneEvents.text("boot", 80)!!
        assertEquals("SIM'li telefon yeniden başladı", boot.first)
        assertTrue(boot.second.contains("%80"))
        assertEquals("Pil %12 · şarja takılmalı", PhoneEvents.text("low", 12)!!.second)
        assertEquals("Şarj kablosu çıktı", PhoneEvents.text("unplug", -1)!!.second)
        assertNull(PhoneEvents.text("yeni-bir-olay", 50))
    }
}
