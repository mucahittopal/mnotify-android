package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Android aynı çağrı durumunu iki kez yayınlıyor ve biri numarasız geliyor.
 * Eleme CallReceiver'da yapılıyor ama saf mantığı burada sınanıyor: sınıfın
 * kendisi BroadcastReceiver olduğu için testte örneklenemiyor.
 */
class CallDedupeTest {

    /** CallReceiver.onReceive içindeki eleme kuralının birebir kopyası. */
    private class Filter {
        private var lastState = ""
        private var lastNum = ""
        private var lastAt = 0L

        fun accept(state: String, num: String, now: Long): Boolean {
            val sameBurst = state == lastState && now - lastAt < 3000
            if (!sameBurst) lastNum = ""
            val dup = sameBurst && (num.isBlank() || num == lastNum)
            lastState = state
            lastAt = now
            if (num.isNotBlank()) lastNum = num
            return !dup
        }
    }

    @Test
    fun `numarasız kopya eleniyor, numaralı geçiyor`() {
        val f = Filter()
        assertEquals(true, f.accept("RINGING", "", 1000))
        assertEquals(true, f.accept("RINGING", "+905321234567", 1010))
        // Aynı numaranın tekrarı yeni bilgi getirmiyor.
        assertEquals(false, f.accept("RINGING", "+905321234567", 1020))
        assertEquals(false, f.accept("RINGING", "", 1030))
    }

    @Test
    fun `aynı kişi tekrar arayınca numara yine geçiyor`() {
        val f = Filter()
        // Birinci çağrı
        f.accept("RINGING", "", 1000)
        f.accept("RINGING", "+905327654321", 1010)
        f.accept("OFFHOOK", "", 5000)
        f.accept("IDLE", "", 9000)

        // Aynı kişi tekrar arıyor: numaralı olay önceki çağrının numarasıyla
        // karşılaştırılıp kopya sanılıyordu ve arayan "Bilinmeyen" görünüyordu.
        assertEquals(true, f.accept("RINGING", "", 20000))
        assertEquals(true, f.accept("RINGING", "+905327654321", 20010))
    }

    @Test
    fun `durum değişimi her zaman geçiyor`() {
        val f = Filter()
        f.accept("RINGING", "+905321234567", 1000)
        assertEquals(true, f.accept("OFFHOOK", "", 1100))
        assertEquals(true, f.accept("IDLE", "", 1200))
    }

    @Test
    fun `üç saniye sonrası yeni seri sayılıyor`() {
        val f = Filter()
        f.accept("RINGING", "+905321234567", 1000)
        // Uzun süre sonra aynı durum: yeni bir çağrının parçası.
        assertEquals(true, f.accept("RINGING", "+905321234567", 10000))
    }
}
