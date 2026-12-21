package sk.polaris.addon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Rovnaký test je v oboch projektoch – pevné hodnoty strážia, že sa protokol na jednej strane nezmení. */
class PairCryptoTest {
    private val key = ByteArray(32) { it.toByte() }

    @Test fun bothSidesDeriveTheSameKey() {
        val radio = PairCrypto.newKeyPair()
        val phone = PairCrypto.newKeyPair()
        val r = PairCrypto.publicHex(radio)
        val p = PairCrypto.publicHex(phone)
        assertArrayEquals(PairCrypto.sharedKey(radio, p, r, p), PairCrypto.sharedKey(phone, r, r, p))
    }

    @Test fun wrongCodeGivesDifferentMac() = assertNotEquals(PairCrypto.radioMac("123456", "aa"), PairCrypto.radioMac("123457", "aa"))

    @Test fun signedRequest() {
        val t = "/notif?id=x&e=&s=0&n=1"
        val signed = PairCrypto.signTarget(key, t)
        assertEquals(t, PairCrypto.verifyTarget(key, signed))
        assertNull(PairCrypto.verifyTarget(key, signed.replace("s=0", "s=1")))
        assertNull(PairCrypto.verifyTarget(ByteArray(32), signed))
        assertNull(PairCrypto.verifyTarget(key, t))
    }

    @Test fun encryptedReplyIsBoundToRequest() {
        val data = PairCrypto.encrypt(key, "/a?n=1", "tajné".toByteArray())
        assertEquals("tajné", PairCrypto.decrypt(key, "/a?n=1", data)?.toString(Charsets.UTF_8))
        assertNull(PairCrypto.decrypt(key, "/a?n=2", data))
        assertNull(PairCrypto.decrypt(ByteArray(32), "/a?n=1", data))
        assertNull(PairCrypto.decrypt(key, "/a?n=1", ByteArray(5)))
    }

    @Test fun codeHasSixDigits() = repeat(200) { assertEquals(6, PairCrypto.newCode().length) }
}
