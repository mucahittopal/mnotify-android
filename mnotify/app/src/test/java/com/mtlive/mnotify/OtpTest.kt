package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpTest {

    @Test
    fun `Türkçe doğrulama kodu`() {
        assertEquals("482913", Otp.find("Doğrulama kodunuz: 482913. Kimseyle paylaşmayınız."))
    }

    @Test
    fun `büyük harfli şifre kelimesi`() {
        // Locale.ROOT ile küçültmek İ'yi "i̇" yapıp eşleşmeyi bozuyordu.
        assertEquals("1234", Otp.find("TURKCELL: ŞİFRENİZ 1234"))
    }

    @Test
    fun `kod kelimeden önce geliyor`() {
        assertEquals("482913", Otp.find("482913 is your verification code."))
    }

    @Test
    fun `Google biçimi`() {
        assertEquals("123456", Otp.find("G-123456 is your Google verification code."))
    }

    @Test
    fun `tireyle bölünmüş kod birleşiyor`() {
        assertEquals("123456", Otp.find("Your WhatsApp code: 123-456"))
    }

    @Test
    fun `kart son haneleri değil şifre seçiliyor`() {
        assertEquals(
            "731904",
            Otp.find("XBank: 4589 ile biten kartınız için tek kullanımlık şifreniz 731904'tür.")
        )
    }

    @Test
    fun `anahtar kelime yoksa sonuç yok`() {
        assertNull(Otp.find("XBank: 4589 ile biten kartınızla 1.250,00 TL harcama yapıldı."))
        assertNull(Otp.find("Randevunuz 17.11.2026 saat 14:30'da. İptal için 0850 222 0 222"))
    }

    @Test
    fun `sipariş numarası kod sayılmıyor`() {
        assertNull(Otp.find("Sipariş numaranız 12345678, kargo kodu: ABC123"))
    }

    @Test
    fun `boşluklu telefon numarasının parçası kod sayılmıyor`() {
        assertNull(Otp.find("Şifre işlemleri için 0850 222 0 222'yi arayın"))
    }

    @Test
    fun `tutar kod sayılmıyor`() {
        assertEquals("9876", Otp.find("Hesabınıza 5000 TL yatırıldı. Onay kodu 9876"))
    }

    @Test
    fun `PIN tam kelime olarak`() {
        assertEquals("0000", Otp.find("PIN: 0000"))
        // "shopping" içindeki "pin" anahtar sayılmamalı.
        assertNull(Otp.find("Happy shopping! 4321 points added."))
    }

    @Test
    fun `harfe yapışık sayı kod sayılmıyor`() {
        assertNull(Otp.find("Kampanya kodu: YAZ2024"))
    }

    @Test
    fun `e-Devlet`() {
        assertEquals(
            "135790",
            Otp.find("e-Devlet Kapısı giriş için tek kullanımlık şifreniz: 135790")
        )
    }
}
