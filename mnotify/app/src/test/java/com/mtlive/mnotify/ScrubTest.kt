package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrubTest {

    @Test
    fun `telefon numaraları son iki hane kalarak gizleniyor`() {
        assertEquals("ara [tel …67]", Scrub.line("ara +905371234567"))
        assertEquals("ara [tel …67]", Scrub.line("ara 0537 123 45 67"))
        assertEquals("ara [tel …67]", Scrub.line("ara (0537) 123-45-67"))
    }

    @Test
    fun `kısa sayılar ve kısa numaralar kalıyor`() {
        assertEquals("boyut 27603795 bayt", Scrub.line("boyut 27603795 bayt"))
        assertEquals("servis 3434", Scrub.line("servis 3434"))
    }

    @Test
    fun `logcat başlığındaki PID ve TID dokunulmadan kalıyor`() {
        val l = "11-17 12:55:07.387 12345 12350 W MNotify: [bt] connect 05371234567"
        assertEquals("11-17 12:55:07.387 12345 12350 W MNotify: [bt] connect [tel …67]", Scrub.line(l))
    }

    @Test
    fun `uygulama günlüğü başlığı da dokunulmadan kalıyor`() {
        val l = "11-17 12:55:07.387 [sms] alındı 42 karakter"
        assertEquals(l, Scrub.line(l))
    }

    @Test
    fun `Bluetooth adresinin yalnızca son baytı kalıyor`() {
        assertEquals("cihaz ··:··:··:··:··:3B", Scrub.line("cihaz 00:11:22:33:44:3B"))
    }

    @Test
    fun `yerel IP kalıyor, genel IP gidiyor`() {
        assertEquals("tcp 192.168.1.113:8765", Scrub.line("tcp 192.168.1.113:8765"))
        assertEquals("tcp 10.0.0.2", Scrub.line("tcp 10.0.0.2"))
        assertEquals("dns [ip]", Scrub.line("dns 8.8.8.8"))
    }

    @Test
    fun `anahtar ve e-posta gizleniyor`() {
        val out = Scrub.line("anahtar X9ZZ8N4S, posta biri@ornek.com", key = "X9ZZ8N4S")
        assertFalse(out.contains("X9ZZ8N4S"))
        assertFalse(out.contains("biri@ornek.com"))
        assertTrue(out.contains("[anahtar]"))
        assertTrue(out.contains("[e-posta]"))
    }

    @Test
    fun `saat ve tarih numara sanılmıyor`() {
        assertEquals("17.11.2026 14:30:05", Scrub.line("17.11.2026 14:30:05"))
    }

    @Test
    fun isoDateTimeIsNotAPhoneNumber() {
        assertEquals("Zaman: 2026-12-11 08:57:24", Scrub.line("Zaman: 2026-12-11 08:57:24"))
        assertEquals("Ara: [tel …67]", Scrub.line("Ara: 0532-123-45-67"))
    }
}
