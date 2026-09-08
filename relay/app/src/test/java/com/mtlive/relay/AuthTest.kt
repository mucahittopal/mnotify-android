package com.mtlive.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthTest {

    @Test
    fun `normalize bosluk ve harf buyuklugunu yutar`() {
        // Kullanici anahtari elle yaziyor; iki tarafta ayni sonuca varmali.
        assertEquals("ABCD2345", Auth.normalize(" abcd 2345 "))
        assertEquals("ABCD2345", Auth.normalize("AbCd2345"))
        assertEquals("", Auth.normalize("   "))
    }

    @Test
    fun `uretilen anahtar karistirilan karakterleri icermez`() {
        // I/O/0/1 alfabede yok, kullanici yanlis okumasin.
        repeat(200) {
            val k = Auth.newKey()
            assertEquals(8, k.length)
            assertTrue(k, k.none { it == 'I' || it == 'O' || it == '0' || it == '1' })
        }
    }

    @Test
    fun `nonce her cagrida farkli`() {
        val seen = (1..100).map { Auth.nonce() }.toSet()
        assertEquals(100, seen.size)
    }

    @Test
    fun `ayni anahtar ve nonce ayni imzayi verir`() {
        val n = Auth.nonce()
        assertEquals(Auth.mac("ABCD2345", n), Auth.mac("ABCD2345", n))
    }

    @Test
    fun `imza yazim farkliliklarina duyarsiz`() {
        val n = Auth.nonce()
        // Istemci kucuk harf veya bosluklu girse de sunucuyla ayni imza cikmali.
        assertEquals(Auth.mac("ABCD2345", n), Auth.mac(" abcd 2345 ", n))
    }

    @Test
    fun `farkli anahtar farkli imza uretir`() {
        val n = Auth.nonce()
        assertNotEquals(Auth.mac("ABCD2345", n), Auth.mac("ABCD2346", n))
    }

    @Test
    fun `farkli nonce farkli imza uretir`() {
        // Kaydedilmis bir el sikismanin tekrar oynatilmasini bu engelliyor.
        assertNotEquals(Auth.mac("ABCD2345", Auth.nonce()), Auth.mac("ABCD2345", Auth.nonce()))
    }

    @Test
    fun `equal esit ve farkli durumlari ayirir`() {
        assertTrue(Auth.equal("abc", "abc"))
        assertFalse(Auth.equal("abc", "abd"))
        assertFalse(Auth.equal("abc", "abcd"))
        assertFalse(Auth.equal("", "a"))
        assertTrue(Auth.equal("", ""))
    }
}
