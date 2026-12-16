package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatsTest {

    @Before
    fun temizle() {
        Chats.clear()
        Calls.clear()
        Directory.clear()
    }

    @Test
    fun `aynı numaranın farklı yazımları tek konuşmaya düşer`() {
        // Sunucu bazen +90 ile, bazen 0 ile gönderiyor.
        assertEquals(Chats.key("+905321234567"), Chats.key("05321234567"))
        assertEquals(Chats.key("+905321234567"), Chats.key("0532 123 45 67"))
    }

    @Test
    fun `kısa ve numarasız adresler kendi anahtarını korur`() {
        // Kısa kod göndericiler (TURKCELL, 3399 gibi) numaraya benzemiyor.
        assertEquals("TURKCELL", Chats.key("TURKCELL"))
        assertEquals("3399", Chats.key("3399"))
    }

    @Test
    fun `iki yazım aynı konuşmada birikir`() {
        Chats.add("+905321234567", "Ahmet", "ilk", false, 1000)
        Chats.add("05321234567", "", "ikinci", false, 2000)
        assertEquals(1, Chats.all().size)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `journal ve backlog aynı mesajı iki kez eklemiyor`() {
        // resume ve sync farklı kaynaklar, aynı SMS ikisinden de gelebiliyor.
        Chats.add("+905321234567", "Ahmet", "merhaba", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "merhaba", false, 130_000)
        assertEquals(1, Chats.all().first().lines.size)
    }

    @Test
    fun `zaman penceresi dışındaki aynı metin ayrı mesaj`() {
        // Aynı metni bir saat sonra tekrar yazmak meşru.
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000 + 3_600_000)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `giden ve gelen aynı metin ayrı mesaj`() {
        Chats.add("+905321234567", "Ahmet", "tamam", false, 100_000)
        Chats.add("+905321234567", "Ahmet", "tamam", true, 100_000)
        assertEquals(2, Chats.all().first().lines.size)
    }

    @Test
    fun `mesajlar zamana göre sıralanıyor`() {
        // backlog geçmişi tersten gönderebiliyor.
        Chats.add("+905321234567", "", "üçüncü", false, 3000)
        Chats.add("+905321234567", "", "birinci", false, 1000)
        Chats.add("+905321234567", "", "ikinci", false, 2000)
        assertEquals(
            listOf("birinci", "ikinci", "üçüncü"),
            Chats.all().first().lines.map { it.body }
        )
    }

    @Test
    fun `konuşmalar en yeni mesaja göre sıralanıyor`() {
        Chats.add("+905321111111", "", "eski", false, 1000)
        Chats.add("+905322222222", "", "yeni", false, 5000)
        Chats.add("+905323333333", "", "orta", false, 3000)
        assertEquals(
            listOf("yeni", "orta", "eski"),
            Chats.all().map { it.last!!.body }
        )
    }

    @Test
    fun `isim boştaysa rehberden çözülüyor`() {
        // Giden mesajlarda sunucu isim göndermiyor.
        Directory.replace(listOf(Directory.Entry("Ayşe", "+905321234567")))
        val c = Chats.add("05321234567", "", "selam", true, 1000)
        assertEquals("Ayşe", c.name)
    }

    @Test
    fun `rehber sonradan gelince adsız konuşmalar doluyor`() {
        // Rehber senkronu backlog'dan sonra tamamlanıyor.
        Chats.add("+905321234567", "", "selam", false, 1000)
        assertEquals("+905321234567", Chats.all().first().title)

        Directory.replace(listOf(Directory.Entry("Ayşe", "+905321234567")))
        Chats.refreshNames()
        assertEquals("Ayşe", Chats.all().first().title)
    }

    @Test
    fun `olaydaki isim rehberi ezmiyor ama boşluk ezilmiyor`() {
        Directory.replace(listOf(Directory.Entry("Rehberdeki", "+905321234567")))
        val c = Chats.add("+905321234567", "Olaydaki", "selam", false, 1000)
        assertEquals("Olaydaki", c.name)

        // Sonraki mesajda isim boş gelse bile eski isim korunmalı.
        Chats.add("+905321234567", "", "ikinci", false, 2000)
        assertEquals("Olaydaki", Chats.all().first().name)
    }

    @Test
    fun `bildirim kimliği konuşma başına sabit ve servis kimlikleriyle çarpışmıyor`() {
        val a = Chats.notifId(Chats.key("+905321234567"))
        val b = Chats.notifId(Chats.key("05321234567"))
        assertEquals(a, b)
        assertTrue(a >= 1000)
    }

    @Test
    fun `rehberde isim ve numarayla arama`() {
        Directory.replace(
            listOf(
                Directory.Entry("Ayşe Kaya", "+905321234567"),
                Directory.Entry("Ahmet Yılmaz", "+905339876543")
            )
        )
        assertEquals(listOf("Ayşe Kaya"), Directory.search("ayşe").map { it.name })
        assertEquals(listOf("Ahmet Yılmaz"), Directory.search("9876").map { it.name })
        assertEquals(2, Directory.search("").size)
    }

    @Test
    fun `arama aksan ve harf büyüklüğü farkını yutuyor`() {
        Directory.replace(
            listOf(
                Directory.Entry("Ayşe Kaya", "+905321234567"),
                Directory.Entry("İsmail Çetin", "+905339876543"),
                Directory.Entry("Uğur Şahin", "+905351112233")
            )
        )
        // Kullanıcı Türkçe karakter yazmadan da bulabilmeli.
        assertEquals(listOf("Ayşe Kaya"), Directory.search("ayse").map { it.name })
        assertEquals(listOf("Uğur Şahin"), Directory.search("ugur").map { it.name })
        assertEquals(listOf("İsmail Çetin"), Directory.search("cetin").map { it.name })
        // Java'nın ignoreCase'inin kaçırdığı İ/i çifti.
        assertEquals(listOf("İsmail Çetin"), Directory.search("ismail").map { it.name })
        assertEquals(listOf("İsmail Çetin"), Directory.search("İSMAİL").map { it.name })
    }

    @Test
    fun `arama sonuçları Türkçe alfabeye göre sıralı`() {
        Directory.replace(
            listOf(
                Directory.Entry("Zeynep", "+905321111111"),
                Directory.Entry("Çiğdem", "+905322222222"),
                Directory.Entry("Cem", "+905323333333"),
                Directory.Entry("Şule", "+905324444444"),
                Directory.Entry("Sedat", "+905325555555")
            )
        )
        // Türkçe alfabede c < ç ve s < ş.
        assertEquals(
            listOf("Cem", "Çiğdem", "Sedat", "Şule", "Zeynep"),
            Directory.search("").map { it.name }
        )
    }

    @Test
    fun `T9 ile isimden arama`() {
        Directory.replace(
            listOf(
                Directory.Entry("Ahmet Yılmaz", "+905321234567"),
                Directory.Entry("Ayşe Kaya", "+905339876543"),
                Directory.Entry("Gökhan Şahin", "+905351112233")
            )
        )
        // 2=abcç, 4=gğhıi, 6=mnoö, 3=def, 8=tuüv  ->  "ahmet" = 24638
        assertEquals(listOf("Ahmet Yılmaz"), Directory.search("24638").map { it.name })
        // Soyadından da bulunmalı: "yilmaz" = 9451629
        assertEquals(listOf("Ahmet Yılmaz"), Directory.search("945").map { it.name })
        // Türkçe harfler kendi tuşlarında: "ayşe" = 2973
        assertEquals(listOf("Ayşe Kaya"), Directory.search("2973").map { it.name })
        // "gökhan" = 465426, ö 6'da
        assertEquals(listOf("Gökhan Şahin"), Directory.search("4654").map { it.name })
    }

    @Test
    fun `T9 araması numara aramasını bozmuyor`() {
        Directory.replace(
            listOf(
                Directory.Entry("Ahmet", "+905321234567"),
                Directory.Entry("Berk", "+905339876543")
            )
        )
        // Numaranın içinde geçen dizi hâlâ eşleşmeli.
        assertEquals(listOf("Ahmet"), Directory.search("1234").map { it.name })
        // 2 ile başlayan isim yok ama 2 rakamı numarada geçiyor; ikisi de dönebilir.
        assertTrue(Directory.search("987").any { it.name == "Berk" })
    }

    @Test
    fun `rehber yenilenince eski kayıtlar siliniyor`() {
        Directory.replace(listOf(Directory.Entry("Ayşe", "+905321234567")))
        Directory.replace(listOf(Directory.Entry("Ahmet", "+905339876543")))
        assertEquals(1, Directory.size())
        assertEquals("", Directory.name("+905321234567"))
        assertEquals("Ahmet", Directory.name("+905339876543"))
    }

    @Test
    fun `iki rehber birleşiyor, çakışmada SIM'li telefonun ismi kalıyor`() {
        Directory.setLocal(
            listOf(
                Directory.Entry("Yalnız Bende", "05351112233"),
                Directory.Entry("Bendeki Ad", "05321234567")
            )
        )
        Directory.replace(listOf(Directory.Entry("Sunucudaki Ad", "+905321234567")))

        assertEquals("Yalnız Bende", Directory.name("+905351112233"))
        assertEquals("Sunucudaki Ad", Directory.name("05321234567"))
        assertEquals(2, Directory.size())
        assertEquals(1, Directory.localOnly())
    }

    @Test
    fun `isimsiz gelen numara bu telefonun rehberinden adlandırılıyor`() {
        Directory.setLocal(listOf(Directory.Entry("Yalnız Bende", "05351112233")))
        assertEquals("Yalnız Bende", displayName("", "+905351112233"))
        assertEquals("+905550000000", displayName("", "+905550000000"))
    }

    @Test
    fun `okunmamış sayacı okundu denince sıfırlanıyor`() {
        Chats.add("+905321234567", "", "selam", false, 1000L)
        Chats.bump("+905321234567")
        Chats.bump("+905321234567")
        assertEquals(2, Chats.unreadTotal())

        Chats.markRead(Chats.key("05321234567"))
        assertEquals(0, Chats.unreadTotal())
    }

    @Test
    fun `konuşmanın son hattı cevap için hatırlanıyor`() {
        Chats.add("+905321234567", "", "selam", false, 1000L, sim = 1)
        Chats.add("+905321234567", "", "naber", false, 2000L)
        assertEquals(1, Chats.get(Chats.key("+905321234567"))!!.lastSim)
    }

    @Test
    fun `hatsız kopya sonradan gelen hat bilgisiyle tamamlanıyor`() {
        // Ekrandan gönderilen mesaj anında hatsız ekleniyor, sunucudan dönen
        // sms_out hattı taşıyor; ikinci satır açılmamalı, ilki hat almalı.
        Chats.add("+905321234567", "", "geliyorum", true, 1000L)
        Chats.add("+905321234567", "", "geliyorum", true, 1500L, sim = 0)
        val c = Chats.get(Chats.key("+905321234567"))!!
        assertEquals(1, c.lines.size)
        assertEquals(0, c.lines[0].sim)
    }

    @Test
    fun `eski mesaj isteği en eski satırdan geriye gidiyor`() {
        Chats.add("+905321234567", "", "yeni", false, 5000)
        Chats.add("+905321234567", "", "eski", true, 3000)
        val k = Chats.key("+905321234567")
        assertEquals(3000L, Chats.olderBefore(k, 100_000))
    }

    @Test
    fun `istek yoldayken ikincisi gitmiyor, süre dolunca yeniden soruluyor`() {
        Chats.add("05321234567", "", "a", false, 5000)
        val k = Chats.key("05321234567")
        assertEquals(5000L, Chats.olderBefore(k, 100_000))
        assertNull(Chats.olderBefore(k, 100_000 + Chats.ASK_MS - 1))
        assertEquals(5000L, Chats.olderBefore(k, 100_000 + Chats.ASK_MS))
    }

    @Test
    fun `gönderilemeyen istek hemen yeniden denenebiliyor`() {
        Chats.add("05321234567", "", "a", false, 5000)
        val k = Chats.key("05321234567")
        Chats.olderBefore(k, 100_000)
        Chats.olderFailed(k)
        assertEquals(5000L, Chats.olderBefore(k, 100_001))
    }

    @Test
    fun `sunucu daha yok deyince bir daha sorulmuyor`() {
        Chats.add("+905321234567", "", "a", false, 5000)
        val k = Chats.key("+905321234567")
        Chats.olderBefore(k, 100_000)
        // Cevap numaranın başka yazımıyla gelse de aynı konuşmaya işlenir.
        Chats.add("05321234567", "", "en eski", false, 1000)
        Chats.olderDone("05321234567", more = false)
        val c = Chats.get(k)!!
        assertEquals(listOf("en eski", "a"), c.lines.map { it.body })
        assertFalse(c.loading(100_001))
        assertNull(Chats.olderBefore(k, 200_000))
    }

    @Test
    fun `sayfa geldikçe bir sonraki istek yeni en eskiden başlıyor`() {
        Chats.add("TURKCELL", "", "son", false, 9000)
        Chats.olderBefore("TURKCELL", 100_000)
        Chats.add("TURKCELL", "", "orta", false, 4000)
        Chats.olderDone("TURKCELL", more = true)
        assertEquals(4000L, Chats.olderBefore("TURKCELL", 100_001))
    }
}
