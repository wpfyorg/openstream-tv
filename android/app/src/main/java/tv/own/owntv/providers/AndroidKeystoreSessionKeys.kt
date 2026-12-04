package tv.own.owntv.providers

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The device-backed key provider for session encryption. The key is generated inside
 * AndroidKeyStore and never leaves it — only ciphertext does. It is not user-authentication
 * gated: sessions must be readable the moment the TV app starts, without a prompt.
 *
 * The lookup distinguishes three states without conflating them: an absent alias (safe to
 * create), a key the keystore explicitly reports as permanently unusable (safe to replace), and
 * a lookup that failed for an unknown reason (fail safely — generating here could overwrite an
 * existing alias whose key is still needed).
 */
internal class AndroidKeystoreSessionKeys : SessionKeyProvider {

    override fun lookupKey(): SessionKeyLookup = try {
        val store = keyStore()
        if (!store.containsAlias(KEY_ALIAS)) {
            SessionKeyLookup.Absent
        } else {
            val key = store.getKey(KEY_ALIAS, null) as? SecretKey
            if (key == null) {
                // The alias exists but its entry could not be read as a secret key: the state is
                // unknown, so never treat this as an absent alias.
                SessionKeyLookup.Unavailable
            } else {
                keyState(key)
            }
        }
    } catch (e: UnrecoverableKeyException) {
        // The keystore explicitly says this key cannot be recovered: replacing it is safe.
        SessionKeyLookup.PermanentlyUnusable
    } catch (e: GeneralSecurityException) {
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
        deleteAlias()
    }

    /** A key can be listed yet permanently invalidated; only a cipher init reveals that. */
    private fun keyState(key: SecretKey): SessionKeyLookup = try {
        Cipher.getInstance(SessionCrypto.TRANSFORMATION).init(Cipher.ENCRYPT_MODE, key)
        SessionKeyLookup.Usable(key)
    } catch (e: InvalidKeyException) {
        SessionKeyLookup.PermanentlyUnusable
    } catch (e: GeneralSecurityException) {
        SessionKeyLookup.Unavailable
    } catch (e: ProviderException) {
        SessionKeyLookup.Unavailable
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun deleteAlias() {
        try {
            val store = keyStore()
            if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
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
                KEY_ALIAS,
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
