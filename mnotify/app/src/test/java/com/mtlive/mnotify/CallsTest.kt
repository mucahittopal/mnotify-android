package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class CallsTest {

    @Before
    fun temizle() {
        Calls.clear()
        Directory.clear()
    }

    /** Sunucu her durumu iki kez yolluyor, biri numarasız. */
    private fun akis(vararg adimlar: Triple<String, String, Long>) =
        adimlar.mapNotNull { (state, num, ts) -> Calls.onState(state, num, "", ts) }

    @Test
    fun `cevaplanan gelen çağrı`() {
        val sonuc = akis(
            Triple("RINGING", "", 1000L),
            Triple("RINGING", "+905321234567", 1000L),
            Triple("OFFHOOK", "", 5000L),
            Triple("OFFHOOK", "+905321234567", 5000L),
            Triple("IDLE", "", 9000L),
            Triple("IDLE", "+905321234567", 9000L)
        )
        assertEquals(1, sonuc.size)
        assertEquals(Calls.Kind.GELEN, sonuc[0].kind)
        assertEquals("+905321234567", sonuc[0].number)
        // Zaman damgası çağrının başladığı an olmalı, bittiği an değil.
        assertEquals(1000L, sonuc[0].ts)
    }

    @Test
    fun `cevapsız çağrı OFFHOOK görmediği için ayrılıyor`() {
        val sonuc = akis(
            Triple("RINGING", "", 1000L),
            Triple("RINGING", "+905321234567", 1000L),
            Triple("IDLE", "", 8000L),
            Triple("IDLE", "+905321234567", 8000L)
        )
        assertEquals(1, sonuc.size)
        assertEquals(Calls.Kind.CEVAPSIZ, sonuc[0].kind)
    }

    @Test
    fun `giden çağrı cevaplansa bile giden kalıyor`() {
        // DIALING'den sonra OFFHOOK gelmesi karşı tarafın açması demek.
        val sonuc = akis(
            Triple("DIALING", "+905321234567", 1000L),
            Triple("OFFHOOK", "", 2000L),
            Triple("IDLE", "", 3000L)
        )
        assertEquals(1, sonuc.size)
        assertEquals(Calls.Kind.GIDEN, sonuc[0].kind)
    }

    @Test
    fun `numarasız kopya numaralıyı ezmiyor`() {
        // PHONE_STATE önce numarasız gelebiliyor; kayıtta numara kalmalı.
        val sonuc = akis(
            Triple("RINGING", "+905321234567", 1000L),
            Triple("RINGING", "", 1000L),
            Triple("IDLE", "", 4000L)
        )
        assertEquals("+905321234567", sonuc[0].number)
    }

    @Test
    fun `başlamamış çağrının IDLE'ı kayıt üretmiyor`() {
        // Kuyruk ortadan oynatılırsa IDLE tek başına gelebilir.
        assertNull(Calls.onState("IDLE", "+905321234567", "", 1000L))
        assertEquals(0, Calls.all().size)
    }

    @Test
    fun `çağrılar en yeniden eskiye sıralı`() {
        akis(Triple("RINGING", "+905321111111", 1000L), Triple("IDLE", "", 2000L))
        akis(Triple("RINGING", "+905322222222", 9000L), Triple("IDLE", "", 9500L))
        akis(Triple("RINGING", "+905323333333", 5000L), Triple("IDLE", "", 5500L))
        assertEquals(
            listOf(9000L, 5000L, 1000L),
            Calls.all().map { it.ts }
        )
    }

    @Test
    fun `cevapsız sayacı yalnızca cevapsızları sayıyor`() {
        akis(Triple("RINGING", "+905321111111", 1000L), Triple("IDLE", "", 2000L))
        akis(
            Triple("RINGING", "+905322222222", 3000L),
            Triple("OFFHOOK", "", 3500L),
            Triple("IDLE", "", 4000L)
        )
        assertEquals(1, Calls.missedCount())
    }

    @Test
    fun `rozet görüldükten sonra sıfırlanıyor`() {
        akis(Triple("RINGING", "+905321111111", 1000L), Triple("IDLE", "", 2000L))
        akis(Triple("RINGING", "+905322222222", 3000L), Triple("IDLE", "", 4000L))
        assertEquals(2, Calls.missedCount())

        Calls.markSeen()
        assertEquals(0, Calls.missedCount())

        // Görüldükten sonra gelen yeni cevapsız yine sayılmalı.
        akis(Triple("RINGING", "+905323333333", 9000L), Triple("IDLE", "", 9500L))
        assertEquals(1, Calls.missedCount())
    }

    @Test
    fun `görülmüş çağrı listeden silinmiyor`() {
        akis(Triple("RINGING", "+905321111111", 1000L), Triple("IDLE", "", 2000L))
        Calls.markSeen()
        assertEquals(1, Calls.all().size)
    }

    @Test
    fun `isim boşsa rehberden çözülüyor`() {
        Directory.replace(listOf(Directory.Entry("Ayşe", "+905321234567")))
        akis(Triple("RINGING", "+905321234567", 1000L), Triple("IDLE", "", 2000L))
        assertEquals("Ayşe", Calls.all().first().title)
    }

    @Test
    fun `nabız çağrı yok diyorsa süren çağrı sonuçlanır`() {
        akis(Triple("RINGING", "+905321234567", 1000L))
        assertEquals(true, Calls.isOpen())

        val e = Calls.settle(30_000L)
        assertEquals(Calls.Kind.CEVAPSIZ, e?.kind)
        assertEquals("+905321234567", e?.number)
        assertEquals(false, Calls.isOpen())
        assertEquals(1, Calls.all().size)
    }

    @Test
    fun `çağrının hemen ardındaki nabız çağrıyı kapatmaz`() {
        akis(Triple("RINGING", "+905321234567", 1000L))
        assertNull(Calls.settle(2500L))
        assertEquals(true, Calls.isOpen())
    }

    @Test
    fun `süren çağrı yokken nabız bir şey yapmaz`() {
        assertNull(Calls.settle(30_000L))
        assertEquals(0, Calls.all().size)
    }

    @Test
    fun `telefondan yapılan giden çağrı DIALING olmadan OFFHOOK ile başlar`() {
        val sonuc = akis(
            Triple("OFFHOOK", "", 1000L),
            Triple("OFFHOOK", "+905321234567", 1000L),
            Triple("IDLE", "", 9000L),
            Triple("IDLE", "+905321234567", 9000L)
        )
        assertEquals(1, sonuc.size)
        assertEquals(Calls.Kind.GIDEN, sonuc[0].kind)
        assertEquals("+905321234567", sonuc[0].number)
        assertEquals(1000L, sonuc[0].ts)
    }
}
