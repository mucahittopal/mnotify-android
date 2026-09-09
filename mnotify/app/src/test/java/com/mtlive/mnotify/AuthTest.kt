package com.mtlive.mnotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthTest {

    @Test
    fun `normalize boşluk ve harf büyüklüğünü yutar`() {
        // Kullanıcı anahtarı elle yazıyor; iki tarafta aynı sonuca varmalı.
        assertEquals("ABCD2345", Auth.normalize(" abcd 2345 "))
        assertEquals("ABCD2345", Auth.normalize("AbCd2345"))
        assertEquals("", Auth.normalize("   "))
    }

    @Test
    fun `üretilen anahtar karıştırılan karakterleri içermez`() {
        // I/O/0/1 alfabede yok, kullanıcı yanlış okumasın.
        repeat(200) {
            val k = Auth.newKey()
            assertEquals(8, k.length)
            assertTrue(k, k.none { it == 'I' || it == 'O' || it == '0' || it == '1' })
        }
    }

    @Test
    fun `nonce her çağrıda farklı`() {
        val seen = (1..100).map { Auth.nonce() }.toSet()
        assertEquals(100, seen.size)
    }

    @Test
    fun `aynı anahtar ve nonce aynı imzayı verir`() {
        val n = Auth.nonce()
        assertEquals(Auth.mac("ABCD2345", n), Auth.mac("ABCD2345", n))
    }

    @Test
    fun `imza yazım farklılıklarına duyarsız`() {
        val n = Auth.nonce()
        // İstemci küçük harf veya boşluklu girse de sunucuyla aynı imza çıkmalı.
        assertEquals(Auth.mac("ABCD2345", n), Auth.mac(" abcd 2345 ", n))
    }

    @Test
    fun `farklı anahtar farklı imza üretir`() {
        val n = Auth.nonce()
        assertNotEquals(Auth.mac("ABCD2345", n), Auth.mac("ABCD2346", n))
    }

    @Test
    fun `farklı nonce farklı imza üretir`() {
        // Kaydedilmiş bir el sıkışmanın tekrar oynatılmasını bu engelliyor.
        assertNotEquals(Auth.mac("ABCD2345", Auth.nonce()), Auth.mac("ABCD2345", Auth.nonce()))
    }

    @Test
    fun `equal eşit ve farklı durumları ayırır`() {
        assertTrue(Auth.equal("abc", "abc"))
        assertFalse(Auth.equal("abc", "abd"))
        assertFalse(Auth.equal("abc", "abcd"))
        assertFalse(Auth.equal("", "a"))
        assertTrue(Auth.equal("", ""))
    }
}
