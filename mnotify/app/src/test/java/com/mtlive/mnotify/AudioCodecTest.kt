package com.mtlive.mnotify

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class AudioCodecTest {
    private fun tone(n: Int, hz: Double, amp: Double = 8000.0) =
        ShortArray(n) { (amp * sin(2 * PI * hz * it / AudioFmt.RATE)).toInt().toShort() }

    private fun snr(a: ShortArray, b: ShortArray): Double {
        var s = 0.0
        var e = 0.0
        for (i in a.indices) {
            s += a[i].toDouble() * a[i]
            e += (a[i] - b[i]).toDouble() * (a[i] - b[i])
        }
        return 10 * log10(s / e)
    }

    @Test
    fun `pcm bayt cevrimi geri donuyor`() {
        val p = shortArrayOf(0, 1, -1, 32767, -32768, 255, 256, -256)
        assertArrayEquals(p, AudioFmt.shorts(AudioFmt.bytes(p)))
    }

    @Test
    fun `adpcm dorttebire iner ve sesi korur`() {
        val pcm = tone(AudioFmt.PACKET * 25, 440.0)
        val enc = Adpcm()
        val out = ShortArray(pcm.size)
        for (i in 0 until 25) {
            val part = pcm.copyOfRange(i * AudioFmt.PACKET, (i + 1) * AudioFmt.PACKET)
            val b = enc.encode(part)
            assertEquals(Adpcm.HEAD + AudioFmt.PACKET / 2, b.size)
            Adpcm.decode(b)!!.copyInto(out, i * AudioFmt.PACKET)
        }
        val db = snr(pcm.copyOfRange(AudioFmt.PACKET, pcm.size), out.copyOfRange(AudioFmt.PACKET, out.size))
        assertTrue("snr $db", db > 25)
    }

    @Test
    fun `dusen paket sonrakini bozmuyor`() {
        val pcm = tone(AudioFmt.PACKET * 6, 700.0)
        val enc = Adpcm()
        val packets = (0 until 6).map { enc.encode(pcm.copyOfRange(it * AudioFmt.PACKET, (it + 1) * AudioFmt.PACKET)) }
        val last = Adpcm.decode(packets[5])!!
        assertTrue(snr(pcm.copyOfRange(5 * AudioFmt.PACKET, 6 * AudioFmt.PACKET), last) > 20)
    }

    @Test
    fun `adpcm uc degerlerde tasmiyor`() {
        val sq = ShortArray(640) { if (it / 20 % 2 == 0) 32767 else -32768 }
        assertEquals(640, Adpcm.decode(Adpcm().encode(sq))!!.size)
        assertNull(Adpcm.decode(byteArrayOf(0, 0)))
        assertNull(Adpcm.decode(byteArrayOf(0, 0, 100, 1)))
        assertNull(Adpcm.decode(byteArrayOf(0, 0, -5, 1)))
    }

    @Test
    fun `sifreli paket yalnizca karsi tarafta ve bir kez aciliyor`() {
        val s = AudioSeal("ABCD2345", "c", "s", true)
        val c = AudioSeal("abcd 2345", "c", "s", false)
        val p = s.seal(byteArrayOf(1, 2, 3))
        assertNull("kendi paketi", s.open(p))
        assertArrayEquals(byteArrayOf(1, 2, 3), c.open(p))
        assertNull("tekrar", c.open(p))
        assertNotNull(c.open(s.seal(byteArrayOf(4))))
        assertNotNull(s.open(c.seal(byteArrayOf(5))))
    }

    @Test
    fun `yanlis anahtar tuz ya da bozuk paket acilmiyor`() {
        val s = AudioSeal("ABCD2345", "c", "s", true)
        val p = s.seal(byteArrayOf(1, 2, 3))
        assertNull(AudioSeal("ABCD2346", "c", "s", false).open(p))
        assertNull(AudioSeal("ABCD2345", "c2", "s", false).open(p))
        val c = AudioSeal("ABCD2345", "c", "s", false)
        assertNull(c.open(""))
        assertNull(c.open("%%%"))
        assertNull(c.open("AAAA"))
        assertNull(c.open(p.dropLast(6) + "AAAAAA"))
        // Bozuk paket sayacı ilerletmedi; asıl paket hâlâ açılıyor.
        assertNotNull(c.open(p))
    }

    @Test
    fun `tampon hedefe kadar bekler sonra calar`() {
        val j = JitterBuffer(6, 20)
        val out = ShortArray(2)
        j.offer(shortArrayOf(1, 2, 3, 4))
        assertFalse(j.poll(out))
        assertArrayEquals(shortArrayOf(0, 0), out)
        j.offer(shortArrayOf(5, 6))
        assertTrue(j.poll(out))
        assertArrayEquals(shortArrayOf(1, 2), out)
        repeat(2) { assertTrue(j.poll(out)) }
        assertFalse(j.poll(out))
        assertEquals(1, j.underruns)
        // Boşalınca yeniden biriktirir.
        j.offer(shortArrayOf(7, 8))
        assertFalse(j.poll(out))
    }

    @Test
    fun `tampon tasinca en yeniler kalir`() {
        val j = JitterBuffer(4, 10)
        j.offer(ShortArray(8) { it.toShort() })
        j.offer(ShortArray(4) { (8 + it).toShort() })
        assertEquals(4, j.queued)
        assertEquals(8, j.dropped)
        val out = ShortArray(4)
        assertTrue(j.poll(out))
        assertArrayEquals(shortArrayOf(8, 9, 10, 11), out)
    }

    @Test
    fun `boru araya giren metni atlar`() {
        val o = ByteArrayOutputStream()
        o.write("WARNING: linker\n".toByteArray())
        Pipe.write(o, Pipe.DOWN, byteArrayOf(9, 8, 7))
        o.write(0xA5)
        Pipe.write(o, Pipe.STATE, "{}".toByteArray())
        Pipe.write(o, Pipe.LOG, ByteArray(0))
        val i = ByteArrayInputStream(o.toByteArray())
        val a = Pipe.read(i)!!
        assertEquals(Pipe.DOWN, a.first)
        assertArrayEquals(byteArrayOf(9, 8, 7), a.second)
        assertEquals(Pipe.STATE, Pipe.read(i)!!.first)
        assertEquals(0, Pipe.read(i)!!.second.size)
        assertNull(Pipe.read(i))
    }

    @Test
    fun `yarim kalan boru null`() {
        val o = ByteArrayOutputStream()
        Pipe.write(o, Pipe.UP, ByteArray(100))
        val b = o.toByteArray()
        for (n in listOf(0, 1, 2, 3, 4, 5, 50)) assertNull(Pipe.read(ByteArrayInputStream(b, 0, n)))
    }

    @Test
    fun `yol secimi`() {
        assertEquals("telephony_tx", AudioRules.inject(samsung = true, qualcomm = true).first())
        assertEquals("intercept", AudioRules.inject(samsung = true, qualcomm = false).first())
        assertEquals("intercept", AudioRules.inject(samsung = false, qualcomm = true).first())
        val music = """<path name="incall_music_uplink multi">"""
        val proxy = """<path name="afe-proxy-playback afe-proxy">"""
        assertTrue(AudioRules.proxyMissing(listOf(music)))
        assertFalse(AudioRules.proxyMissing(listOf(music, proxy)))
        assertFalse(AudioRules.proxyMissing(emptyList()))
        assertEquals(listOf("telephony_tx"), AudioRules.inject(samsung = false, qualcomm = true, proxyMissing = true))
        assertTrue(AudioRules.routed("telephony_tx", 18))
        assertFalse("hoparlör", AudioRules.routed("telephony_tx", 2))
        assertFalse(AudioRules.routed("telephony_tx", -1))
        assertTrue(AudioRules.routed("intercept", -1))
        assertFalse(AudioRules.routed("intercept", 1))
        assertTrue(AudioRules.canMuteMic("telephony_tx", true))
        assertFalse(AudioRules.canMuteMic("intercept", true))
        assertFalse(AudioRules.canMuteMic("telephony_tx", false))
        assertTrue(AudioRules.inCall(2))
        assertFalse(AudioRules.inCall(0))
        assertFalse(AudioRules.inCall(1))
    }
}
