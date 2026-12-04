package tv.own.owntv.providers

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One sealed (encrypted) value: the random IV and the authenticated ciphertext. */
class SealedSessionData(val iv: ByteArray, val ciphertext: ByteArray)

/**
 * What a key provider found when asked for the current key. The distinction between [Absent],
 * [PermanentlyUnusable] and [Unavailable] is security-critical: only the first two may be
 * replaced, because a lookup that failed for an unknown reason must never cause a new key to
 * overwrite an existing alias.
 */
sealed interface SessionKeyLookup {
    data class Usable(val key: SecretKey) : SessionKeyLookup

    /** No key is stored under the alias; creating one cannot overwrite anything. */
    data object Absent : SessionKeyLookup

    /** The key is present but the keystore explicitly says it is permanently unusable. */
    data object PermanentlyUnusable : SessionKeyLookup

    /** The lookup itself failed and the state is unknown: fail safely, never replace. */
    data object Unavailable : SessionKeyLookup
}

/**
 * Where [AesGcmSessionCipher] gets its key. The production provider hands back the
 * AndroidKeyStore key (which never leaves the keystore); a JVM test provides its own key so the
 * same encryption code is exercised without faking anything that ships.
 */
interface SessionKeyProvider {
    /** The current key state. Never creates a key. */
    fun lookupKey(): SessionKeyLookup

    /** The key to encrypt with, creating one only where [SessionKeyLookup] says that is safe. */
    fun keyForEncryption(): SecretKey

    /**
     * Forgets a key the keystore reports as permanently unusable, so the next
     * [keyForEncryption] can create a fresh one. The previous ciphertext was keyed to the old key
     * and is unreadable either way; in-memory sessions are persisted again by the caller.
     */
    fun invalidateKey() = Unit
}

/**
 * The rekey decision, shared by the Android key provider and its JVM tests: use a usable key,
 * create only for an absent or explicitly permanently unusable one, and fail safely when the
 * lookup's outcome is unknown.
 */
internal fun resolveEncryptionKey(
    lookup: SessionKeyLookup,
    generate: () -> SecretKey,
    discard: () -> Unit,
): SecretKey = when (lookup) {
    is SessionKeyLookup.Usable -> lookup.key
    SessionKeyLookup.Absent -> generate()
    SessionKeyLookup.PermanentlyUnusable -> {
        discard()
        generate()
    }
    SessionKeyLookup.Unavailable -> throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE)
}

/** The one place the cipher parameters live, shared by the cipher, the store and the key provider. */
internal object SessionCrypto {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
    const val TAG_BITS = 128
    const val TAG_BYTES = TAG_BITS / 8
}

/** Why a cipher operation failed. The exception message is the failure name and nothing else. */
enum class SessionCipherFailure {
    KEY_MISSING,
    KEY_INVALID,
    KEY_UNAVAILABLE,
    ENCRYPT_FAILED,
    DECRYPT_FAILED,
}

class SessionCipherException(val failure: SessionCipherFailure, cause: Throwable? = null) :
    Exception(failure.name, cause)

/** Authenticated encryption for session data: no operation returns unverified plaintext. */
interface SessionCipher {
    fun encrypt(plaintext: ByteArray, authenticatedData: ByteArray): SealedSessionData

    fun decrypt(sealed: SealedSessionData, authenticatedData: ByteArray): ByteArray
}

/**
 * AES-GCM over a key supplied by [SessionKeyProvider]. The keystore stays behind
 * [SessionKeyProvider]: apart from the single [KeyPermanentlyInvalidatedException] identity check
 * — Android's only explicit "this key is permanently unusable" signal, and the only thing that
 * may ever replace an alias — this class is plain javax.crypto, so the identical code runs on the
 * JVM tests (against a generated AES key) and on the device (against the AndroidKeyStore key).
 */
class AesGcmSessionCipher(private val keys: SessionKeyProvider) : SessionCipher {

    override fun encrypt(plaintext: ByteArray, authenticatedData: ByteArray): SealedSessionData = try {
        encryptOnce(encryptionKey(), plaintext, authenticatedData)
    } catch (e: KeyPermanentlyInvalidatedException) {
        // The one Android signal that proves permanent invalidation. Forget the key, create a
        // fresh one and encrypt once more; the caller persists the in-memory sessions under it.
        keys.invalidateKey()
        try {
            encryptOnce(encryptionKey(), plaintext, authenticatedData)
        } catch (retry: GeneralSecurityException) {
            throw SessionCipherException(SessionCipherFailure.ENCRYPT_FAILED, retry)
        } catch (retry: ProviderException) {
            throw SessionCipherException(SessionCipherFailure.ENCRYPT_FAILED, retry)
        }
    } catch (e: InvalidKeyException) {
        // A generic key rejection says nothing about permanence — a transient Android auth or
        // keystore service error looks exactly like this. Keep the alias, fail safely.
        throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
    } catch (e: GeneralSecurityException) {
        throw SessionCipherException(SessionCipherFailure.ENCRYPT_FAILED, e)
    } catch (e: ProviderException) {
        throw SessionCipherException(SessionCipherFailure.ENCRYPT_FAILED, e)
    }

    override fun decrypt(sealed: SealedSessionData, authenticatedData: ByteArray): ByteArray {
        val key = when (val lookup = keys.lookupKey()) {
            is SessionKeyLookup.Usable -> lookup.key
            SessionKeyLookup.Absent -> throw SessionCipherException(SessionCipherFailure.KEY_MISSING)
            SessionKeyLookup.PermanentlyUnusable ->
                throw SessionCipherException(SessionCipherFailure.KEY_INVALID)
            SessionKeyLookup.Unavailable ->
                throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE)
        }
        if (sealed.iv.size != SessionCrypto.IV_BYTES || sealed.ciphertext.isEmpty()) {
            throw SessionCipherException(SessionCipherFailure.DECRYPT_FAILED)
        }
        return try {
            val cipher = Cipher.getInstance(SessionCrypto.TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(SessionCrypto.TAG_BITS, sealed.iv))
            cipher.updateAAD(authenticatedData)
            cipher.doFinal(sealed.ciphertext)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SessionCipherException(SessionCipherFailure.KEY_INVALID, e)
        } catch (e: InvalidKeyException) {
            // Generic rejection: the key's state is unknown, so report unavailable — the caller
            // keeps whatever it already holds instead of discarding it as permanently gone.
            throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
        } catch (e: GeneralSecurityException) {
            throw SessionCipherException(SessionCipherFailure.DECRYPT_FAILED, e)
        } catch (e: ProviderException) {
            throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
        }
    }

    private fun encryptOnce(
        key: SecretKey,
        plaintext: ByteArray,
        authenticatedData: ByteArray,
    ): SealedSessionData {
        val cipher = Cipher.getInstance(SessionCrypto.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(authenticatedData)
        return SealedSessionData(cipher.iv.clone(), cipher.doFinal(plaintext))
    }

    private fun encryptionKey(): SecretKey = try {
        keys.keyForEncryption()
    } catch (e: SessionCipherException) {
        throw e
    } catch (e: KeyPermanentlyInvalidatedException) {
        // Let the explicit permanent-invalidation signal reach the rekey path.
        throw e
    } catch (e: GeneralSecurityException) {
        throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
    } catch (e: ProviderException) {
        throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
    }
}
