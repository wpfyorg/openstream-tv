package tv.own.owntv.providers

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the production AES-GCM cipher against a plain JVM key — the keystore stays a provider. */
class AesGcmSessionCipherTest {

    private val aad = byteArrayOf(0x4F, 0x53, 0x54, 0x56, 0x01)

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FixedKeys(private val key: SecretKey?) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup =
            key?.let { SessionKeyLookup.Usable(it) } ?: SessionKeyLookup.Absent

        override fun keyForEncryption(): SecretKey =
            key ?: throw SessionCipherException(SessionCipherFailure.KEY_MISSING)
    }

    private class LookupOnlyKeys(private val lookup: SessionKeyLookup) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = lookup

        override fun keyForEncryption(): SecretKey =
            throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE)
    }

    @Test
    fun `encryption round trips`() {
        val cipher = AesGcmSessionCipher(FixedKeys(newKey()))
        val plaintext = "provider sessions".toByteArray(Charsets.UTF_8)

        val sealed = cipher.encrypt(plaintext, aad)

        assertEquals(plaintext.size + 16, sealed.ciphertext.size)
        assertTrue(plaintext.contentEquals(cipher.decrypt(sealed, aad)))
    }

    @Test
    fun `each encryption uses a fresh IV`() {
        val cipher = AesGcmSessionCipher(FixedKeys(newKey()))
        val plaintext = "same input".toByteArray(Charsets.UTF_8)

        val first = cipher.encrypt(plaintext, aad)
        val second = cipher.encrypt(plaintext, aad)

        assertFalse(first.iv.contentEquals(second.iv))
        assertFalse(first.ciphertext.contentEquals(second.ciphertext))
        assertEquals(12, first.iv.size)
    }

    @Test
    fun `tampered ciphertext is refused`() {
        val cipher = AesGcmSessionCipher(FixedKeys(newKey()))
        val sealed = cipher.encrypt("payload".toByteArray(Charsets.UTF_8), aad)
        sealed.ciphertext[sealed.ciphertext.size - 1] =
            (sealed.ciphertext[sealed.ciphertext.size - 1].toInt() xor 0x01).toByte()

        assertFailure(SessionCipherFailure.DECRYPT_FAILED) { cipher.decrypt(sealed, aad) }
    }

    @Test
    fun `the header is bound to the ciphertext`() {
        val cipher = AesGcmSessionCipher(FixedKeys(newKey()))
        val sealed = cipher.encrypt("payload".toByteArray(Charsets.UTF_8), aad)
        val otherHeader = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x02)

        assertFailure(SessionCipherFailure.DECRYPT_FAILED) { cipher.decrypt(sealed, otherHeader) }
        assertTrue(plaintextOf(cipher, sealed, aad).contentEquals("payload".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `a malformed sealed value is refused before the keystore is asked`() {
        val cipher = AesGcmSessionCipher(FixedKeys(newKey()))
        assertFailure(SessionCipherFailure.DECRYPT_FAILED) {
            cipher.decrypt(SealedSessionData(ByteArray(4), byteArrayOf(1)), aad)
        }
        assertFailure(SessionCipherFailure.DECRYPT_FAILED) {
            cipher.decrypt(SealedSessionData(ByteArray(12), ByteArray(0)), aad)
        }
    }

    @Test
    fun `a missing key is reported, not fabricated`() {
        val cipher = AesGcmSessionCipher(FixedKeys(null))
        assertFailure(SessionCipherFailure.KEY_MISSING) { cipher.encrypt(byteArrayOf(1), aad) }
        assertFailure(SessionCipherFailure.KEY_MISSING) {
            cipher.decrypt(SealedSessionData(ByteArray(12), byteArrayOf(1)), aad)
        }
    }

    @Test
    fun `a permanently invalidated key is forgotten and the encryption retried with a fresh one`() {
        val keys = RekeyingKeys()
        val cipher = AesGcmSessionCipher(keys)
        val plaintext = "sessions".toByteArray(Charsets.UTF_8)

        val sealed = cipher.encrypt(plaintext, aad)

        assertEquals(1, keys.invalidated)
        assertTrue(plaintext.contentEquals(cipher.decrypt(sealed, aad)))
    }

    @Test
    fun `a generic key rejection keeps the alias and fails safely`() {
        val keys = TransientKeyFailureKeys()
        val cipher = AesGcmSessionCipher(keys)

        assertFailure(SessionCipherFailure.KEY_UNAVAILABLE) {
            cipher.encrypt("sessions".toByteArray(Charsets.UTF_8), aad)
        }
        // A transient-looking rejection must never discard the existing key.
        assertEquals(0, keys.invalidated)
    }

    @Test
    fun `a generic key rejection during decryption reports unavailable, not invalid`() {
        val cipher = AesGcmSessionCipher(FixedKeys(BrokenAesKey()))
        val sealed = SealedSessionData(ByteArray(12), ByteArray(32))

        assertFailure(SessionCipherFailure.KEY_UNAVAILABLE) { cipher.decrypt(sealed, aad) }
    }

    @Test
    fun `a key lookup failure is reported as unavailable, never as a missing key`() {
        val sealed = SealedSessionData(ByteArray(12), ByteArray(16))
        assertFailure(SessionCipherFailure.KEY_UNAVAILABLE) {
            AesGcmSessionCipher(LookupOnlyKeys(SessionKeyLookup.Unavailable)).decrypt(sealed, aad)
        }
        assertFailure(SessionCipherFailure.KEY_INVALID) {
            AesGcmSessionCipher(LookupOnlyKeys(SessionKeyLookup.PermanentlyUnusable))
                .decrypt(sealed, aad)
        }
        assertFailure(SessionCipherFailure.KEY_MISSING) {
            AesGcmSessionCipher(LookupOnlyKeys(SessionKeyLookup.Absent)).decrypt(sealed, aad)
        }
    }

    @Test
    fun `rekey policy replaces only an absent or permanently unusable key`() {
        val usable = newKey()
        val fresh = newKey()
        var generated = 0
        var discarded = 0
        val generate: () -> SecretKey = {
            generated++
            fresh
        }
        val discard: () -> Unit = { discarded++ }

        assertSame(usable, resolveEncryptionKey(SessionKeyLookup.Usable(usable), generate, discard))
        assertEquals(0, generated)
        assertEquals(0, discarded)

        assertSame(fresh, resolveEncryptionKey(SessionKeyLookup.Absent, generate, discard))
        assertEquals(1, generated)
        assertEquals(0, discarded)

        assertSame(fresh, resolveEncryptionKey(SessionKeyLookup.PermanentlyUnusable, generate, discard))
        assertEquals(2, generated)
        assertEquals(1, discarded)

        assertFailure(SessionCipherFailure.KEY_UNAVAILABLE) {
            resolveEncryptionKey(SessionKeyLookup.Unavailable, generate, discard)
        }
        // An unknown lookup must never issue a replacement key or discard the existing alias.
        assertEquals(2, generated)
        assertEquals(1, discarded)
    }

    private class RekeyingKeys : SessionKeyProvider {
        var invalidated = 0

        private val good: SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(good)

        override fun keyForEncryption(): SecretKey {
            if (invalidated == 0) throw KeyPermanentlyInvalidatedException()
            return good
        }

        override fun invalidateKey() {
            invalidated++
        }
    }

    /** Simulates the transient Android auth/service error that surfaces as a generic rejection. */
    private class TransientKeyFailureKeys : SessionKeyProvider {
        var invalidated = 0

        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(BrokenAesKey())

        override fun keyForEncryption(): SecretKey = BrokenAesKey()

        override fun invalidateKey() {
            invalidated++
        }
    }

    /** An AES key with an impossible length: the cipher init rejects it as an InvalidKeyException. */
    private class BrokenAesKey : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = ByteArray(4)
        override fun destroy() {}
    }

    private fun plaintextOf(cipher: SessionCipher, sealed: SealedSessionData, aad: ByteArray): ByteArray =
        cipher.decrypt(sealed, aad)

    private fun assertFailure(expected: SessionCipherFailure, block: () -> Unit) {
        try {
            block()
            org.junit.Assert.fail("expected $expected")
        } catch (actual: SessionCipherException) {
            assertEquals(expected, actual.failure)
        }
    }
}
