package com.mtlive.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatsTest {

    @Before
    fun temizle() {
        Chats.clear()
        Directory.clear()
    }

    @Test
    fun `ayni numaranin farkli yazimlari tek konusmaya duser`() {
        // Sunucu bazen +90 ile, bazen 0 ile gonderiyor.
        assertEquals(Chats.key("+905321234567"), Chats.key("05321234567"))
        assertEquals(Chats.key("+905321234567"), Chats.key("0532 123 45 67"))
    }

    @Test
    fun `kisa ve numarasiz adresler kendi anahtarini korur`() {
        // Kisa kod gondericiler (TURKCELL, 3399 gibi) numaraya benzemiyor.
        assertEquals("TURKCELL", Chats.key("TURKCELL"))
        assertEquals("3399", Chats.key("3399"))
    }

    @Test
    fun `iki yazim ayni konusmada birikir`() {
        Chats.add("+905321234567", "Ahmet", "ilk", false, 1000)
        Chats.add("05321234567", "", "ikinci", false, 2000)
        assertEquals(1, Chats.all().size)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `journal ve backlog ayni mesaji iki kez eklemiyor`() {
        // resume ve sync farkli kaynaklar, ayni SMS ikisinden de gelebiliyor.
        Chats.add("+905321234567", "Ahmet", "merhaba", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "merhaba", false, 130_000)
        assertEquals(1, Chats.all().first().lines.size)
    }

    @Test
    fun `zaman penceresi disindaki ayni metin ayri mesaj`() {
        // Ayni metni bir saat sonra tekrar yazmak mesru.
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000 + 3_600_000)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `giden ve gelen ayni metin ayri mesaj`() {
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "tamam", true, 100_000)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `mesajlar zamana gore siralaniyor`() {
        // backlog gecmisi tersten gonderebiliyor.
        Chats.add("+905321234567", "", "ucuncu", false, 3000)
        Chats.add("+905321234567", "", "birinci", false, 1000)
        Chats.add("+905321234567", "", "ikinci", false, 2000)
        assertEquals(
            listOf("birinci", "ikinci", "ucuncu"),
            Chats.all().first().lines.map { it.body }
        )
    }

    @Test
    fun `konusmalar en yeni mesaja gore siralaniyor`() {
        Chats.add("+905321111111", "", "eski", false, 1000)
        Chats.add("+905322222222", "", "yeni", false, 5000)
        Chats.add("+905323333333", "", "orta", false, 3000)
        assertEquals(
            listOf("yeni", "orta", "eski"),
            Chats.all().map { it.last!!.body }
        )
    }

    @Test
    fun `isim bostaysa rehberden cozuluyor`() {
        // Giden mesajlarda sunucu isim gondermiyor.
        Directory.replace(listOf(Directory.Entry("Ayse", "+905321234567")))
        val c = Chats.add("05321234567", "", "selam", true, 1000)
        assertEquals("Ayse", c.name)
    }

    @Test
    fun `rehber sonradan gelince adsiz konusmalar doluyor`() {
        // Rehber senkronu backlog'dan sonra tamamlaniyor.
        Chats.add("+905321234567", "", "selam", false, 1000)
        assertEquals("+905321234567", Chats.all().first().title)

        Directory.replace(listOf(Directory.Entry("Ayse", "+905321234567")))
        Chats.refreshNames()
        assertEquals("Ayse", Chats.all().first().title)
    }

    @Test
    fun `olaydaki isim rehberi ezmiyor ama bosluk ezilmiyor`() {
        Directory.replace(listOf(Directory.Entry("Rehberdeki", "+905321234567")))
        val c = Chats.add("+905321234567", "Olaydaki", "selam", false, 1000)
        assertEquals("Olaydaki", c.name)

        // Sonraki mesajda isim bos gelse bile eski isim korunmali.
        Chats.add("+905321234567", "", "ikinci", false, 2000)
        assertEquals("Olaydaki", Chats.all().first().name)
    }

    @Test
    fun `bildirim kimligi konusma basina sabit ve servis kimlikleriyle carpismiyor`() {
        val a = Chats.notifId(Chats.key("+905321234567"))
        val b = Chats.notifId(Chats.key("05321234567"))
        assertEquals(a, b)
        assertTrue(a >= 1000)
    }

    @Test
    fun `rehberde isim ve numarayla arama`() {
        Directory.replace(
            listOf(
                Directory.Entry("Ayse Kaya", "+905321234567"),
                Directory.Entry("Ahmet Yilmaz", "+905339876543")
            )
        )
        assertEquals(listOf("Ayse Kaya"), Directory.search("ayse").map { it.name })
        assertEquals(listOf("Ahmet Yilmaz"), Directory.search("9876").map { it.name })
        assertEquals(2, Directory.search("").size)
    }

    @Test
    fun `rehber yenilenince eski kayitlar siliniyor`() {
        Directory.replace(listOf(Directory.Entry("Ayse", "+905321234567")))
        Directory.replace(listOf(Directory.Entry("Ahmet", "+905339876543")))
        assertEquals(1, Directory.size())
        assertEquals("", Directory.name("+905321234567"))
        assertEquals("Ahmet", Directory.name("+905339876543"))
    }
}
