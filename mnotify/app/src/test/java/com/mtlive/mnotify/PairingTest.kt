package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingTest {

    @Test
    fun `kodlanan yük geri çözülüyor`() {
        val t = Pairing.encode("YEWA3ATA", "192.168.43.1", 8765)
        val info = Pairing.decode(t)!!
        assertEquals("YEWA3ATA", info.key)
        assertEquals("192.168.43.1", info.host)
        assertEquals(8765, info.port)
    }

    @Test
    fun `anahtar kodlanırken normalleştiriliyor`() {
        // Elle girilen anahtarla QR'dan geleni aynı biçime getirmek şart,
        // yoksa HMAC iki tarafta farklı çıkar.
        val info = Pairing.decode(Pairing.encode(" yewa 3ata ", "", 8765))!!
        assertEquals("YEWA3ATA", info.key)
    }

    @Test
    fun `adres boşsa yük onsuz üretiliyor`() {
        val t = Pairing.encode("YEWA3ATA", "", 9000)
        assertEquals("mnotify://pair?k=YEWA3ATA&p=9000", t)
        val info = Pairing.decode(t)!!
        assertEquals("", info.host)
        assertEquals(9000, info.port)
    }

    @Test
    fun `port yoksa varsayılana düşer`() {
        val info = Pairing.decode("mnotify://pair?k=YEWA3ATA")!!
        assertEquals(DEFAULT_PORT, info.port)
    }

    @Test
    fun `alan sırası önemli değil`() {
        val info = Pairing.decode("mnotify://pair?p=9000&h=10.0.0.5&k=YEWA3ATA")!!
        assertEquals("YEWA3ATA", info.key)
        assertEquals("10.0.0.5", info.host)
        assertEquals(9000, info.port)
    }

    @Test
    fun `yabancı kare kodlar reddediliyor`() {
        // Kullanıcı rastgele bir QR okutursa sessizce kabul edilmemeli.
        assertNull(Pairing.decode("https://example.com"))
        assertNull(Pairing.decode(""))
        assertNull(Pairing.decode("mnotify://pair?"))
    }

    @Test
    fun `kısa anahtar ve geçersiz port reddediliyor`() {
        assertNull(Pairing.decode("mnotify://pair?k=ABC&p=8765"))
        assertNull(Pairing.decode("mnotify://pair?k=YEWA3ATA&p=0"))
        assertNull(Pairing.decode("mnotify://pair?k=YEWA3ATA&p=70000"))
    }

    @Test
    fun `QR ile elle giriş aynı imzayı üretiyor`() {
        // Asıl mesele bu: iki yol da aynı anahtara varmalı.
        val nonce = Auth.nonce()
        val fromQr = Pairing.decode(Pairing.encode("YEWA3ATA", "192.168.43.1", 8765))!!.key
        assertEquals(Auth.mac("yewa3ata", nonce), Auth.mac(fromQr, nonce))
    }
}
