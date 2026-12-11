package tv.own.owntv.providers

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The device-backed key provider for session encryption. The key is generated inside
 * AndroidKeyStore and never leaves it — only ciphertext does. It is not user-authentication
 * gated: sessions must be readable the moment the TV app starts, without a prompt.
 *
 * Replacement is permitted in exactly two cases: a verified absent alias, or Android's explicit
 * [KeyPermanentlyInvalidatedException]. Every other error — including the generic
 * `UnrecoverableKeyException` and `InvalidKeyException` a transient auth or keystore service
 * failure produces — keeps the existing alias and reports the key unavailable, because a key
 * lookup that failed for an unknown reason must never cause a new key to overwrite it.
 */
internal class AndroidKeystoreSessionKeys(
    private val keyAlias: String = KEY_ALIAS,
) : SessionKeyProvider {

    override fun lookupKey(): SessionKeyLookup = try {
        val store = keyStore()
        if (!store.containsAlias(keyAlias)) {
            // Verified absence: the only "no key" outcome that safely permits creating one.
            SessionKeyLookup.Absent
        } else {
            val key = store.getKey(keyAlias, null) as? SecretKey
            if (key == null) {
                // The alias exists but its entry could not be read as a secret key: the state is
                // unknown, so never treat this as an absent alias.
                SessionKeyLookup.Unavailable
            } else {
                // No read-time cipher probe: whether the key still works is decided by the real
                // encrypt/decrypt operation, which alone can tell a permanent invalidation
                // (KeyPermanentlyInvalidatedException) from a transient failure.
                SessionKeyLookup.Usable(key)
            }
        }
    } catch (e: KeyPermanentlyInvalidatedException) {
        // The keystore's explicit permanent-invalidation signal, surfaced during the lookup.
        SessionKeyLookup.PermanentlyUnusable
    } catch (e: GeneralSecurityException) {
        // UnrecoverableKeyException and every other generic keystore error: unknown, not absent
        // and not proven permanent. Keep the alias; fail safely.
        SessionKeyLookup.Unavailable
    } catch (e: IOException) {
        SessionKeyLookup.Unavailable
    } catch (e: ProviderException) {
        SessionKeyLookup.Unavailable
    }

    override fun keyForEncryption(): SecretKey = try {
        resolveEncryptionKey(lookupKey(), ::generate, ::deleteAlias)
    } catch (e: SessionCipherException) {
        throw e
    } catch (e: GeneralSecurityException) {
        throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
    } catch (e: ProviderException) {
        throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE, e)
    }

    override fun invalidateKey() {
        // Only called with a proven-permanent context: the cipher saw
        // KeyPermanentlyInvalidatedException, or the lookup did.
        deleteAlias()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun deleteAlias() {
        try {
            val store = keyStore()
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        } catch (e: GeneralSecurityException) {
            // Nothing else to forget; a later key lookup reports the keystore failure.
        } catch (e: IOException) {
        } catch (e: ProviderException) {
        }
    }

    private fun generate(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "openstream.provider.sessions.v1"
        const val KEY_BITS = 256
    }
}
