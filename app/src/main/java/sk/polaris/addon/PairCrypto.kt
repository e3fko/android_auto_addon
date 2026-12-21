package sk.polaris.addon

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Párovanie a šifrovanie upozornení medzi rádiom a mobilom (od 3.0).
 *
 * TENTO SÚBOR JE V OBOCH PROJEKTOCH ROVNAKÝ (launcher `notif/PairCrypto.kt`, addon `PairCrypto.kt`) – líši sa iba
 * `package`. Pri zmene upraviť obe strany naraz.
 *
 * - Párovanie: mobil ukáže 6-miestny kód, človek ho opíše do rádia. Výmena kľúčov ECDH (P-256), verejné kľúče sú
 *   podpísané HMAC-om s kódom. Kód ani výsledný kľúč sa po sieti neposielajú, odpočúvanie Wi-Fi teda nestačí.
 * - Potom má každá požiadavka na upozornenia podpis (HMAC-SHA256) a odpoveď je zašifrovaná (AES-256-GCM); overovacie
 *   dáta GCM = celá požiadavka vrátane náhodného `n`, takže starú odpoveď nemožno podsunúť znova.
 */
object PairCrypto {
    private val random = SecureRandom()

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()

    fun publicHex(pair: KeyPair): String = hex(pair.public.encoded)

    /** Podpis verejného kľúča rádia kódom z mobilu. */
    fun radioMac(code: String, radioPub: String): String = hex(hmac(code.toByteArray(), "radio|$radioPub"))

    /** Podpis odpovede mobilu – rádio si overí, že odpovedal mobil, ktorý kód pozná. */
    fun phoneMac(code: String, radioPub: String, phonePub: String): String =
        hex(hmac(code.toByteArray(), "phone|$radioPub|$phonePub"))

    /** Spoločný 32-bajtový kľúč (na oboch stranách vyjde rovnaký). */
    fun sharedKey(own: KeyPair, otherPubHex: String, radioPub: String, phonePub: String): ByteArray {
        val other = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unhex(otherPubHex)))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(own.private)
            doPhase(other, true)
            generateSecret()
        }
        return hmac(secret, "polaris-notif|$radioPub|$phonePub")
    }

    /** Podpíše cieľ požiadavky („/notif?id=…&n=…“) → doplní `&m=<podpis>`. */
    fun signTarget(key: ByteArray, target: String): String = "$target&m=${hex(hmac(hmac(key, "mac"), target))}"

    /** Overí podpis; vracia cieľ bez `&m=…` (overovacie dáta odpovede) alebo null. */
    fun verifyTarget(key: ByteArray, signed: String): String? {
        val i = signed.lastIndexOf("&m=")
        if (i < 0) return null
        val target = signed.substring(0, i)
        return target.takeIf { sameText(hex(hmac(hmac(key, "mac"), target)), signed.substring(i + 3)) }
    }

    fun encrypt(key: ByteArray, target: String, plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hmac(key, "enc"), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(target.toByteArray())
        return iv + c.doFinal(plain)
    }

    /** null = zlý kľúč, poškodená alebo podsunutá odpoveď. */
    fun decrypt(key: ByteArray, target: String, data: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(hmac(key, "enc"), "AES"), GCMParameterSpec(128, data, 0, 12))
        c.updateAAD(target.toByteArray())
        c.doFinal(data, 12, data.size - 12)
    } catch (_: Exception) {
        null
    }

    fun newCode(): String = "%06d".format(random.nextInt(1_000_000))

    fun randomHex(bytes: Int): String = hex(ByteArray(bytes).also { random.nextBytes(it) })

    fun sha256Hex(s: String): String = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

    /** Porovnanie v konštantnom čase. */
    fun sameText(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray()) }

    fun hex(b: ByteArray): String {
        val d = "0123456789abcdef"
        return buildString(b.size * 2) { b.forEach { append(d[(it.toInt() shr 4) and 15]).append(d[it.toInt() and 15]) } }
    }

    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
