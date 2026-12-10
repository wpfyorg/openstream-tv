package tv.own.owntv.features.addons

import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.SessionCipherException
import tv.own.owntv.providers.SessionKeyLookup
import tv.own.owntv.providers.SessionKeyProvider

class EncryptedAddonStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FixedKeys(private val key: SecretKey) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(key)

        override fun keyForEncryption(): SecretKey = key
    }

    private fun store(file: File = File(temporaryFolder.newFolder(), "addons_v1.bin")) =
        EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))

    private fun entry(url: String = "https://addon.example/opaque/private-token/manifest.json"): AddonEntry =
        AddonEntry(
            url = url,
            manifest = AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")).readText(),
            ),
            addedAtEpochMillis = 42,
        )

    @Test fun `an absent store reads as empty`() {
        assertEquals(AddonStoreRead.Empty, store().read())
    }

    @Test fun `a written library reads back unchanged`() {
        val store = store()
        val entries = listOf(entry())
        assertEquals(AddonStoreWrite.Written, store.write(entries))
        val read = store.read()
        assertTrue(read is AddonStoreRead.Loaded)
        assertEquals(entries, (read as AddonStoreRead.Loaded).entries)
    }

    @Test fun `the manifest URL is encrypted on disk`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))
        assertEquals(AddonStoreWrite.Written, store.write(listOf(entry())))
        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("addon.example"))
        assertFalse(bytes.contains("private-token"))
        assertEquals("OSTA", bytes.take(4))
    }

    @Test fun `tampered ciphertext is rejected`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))
        assertEquals(AddonStoreWrite.Written, store.write(listOf(entry())))
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        assertEquals(AddonStoreRead.Unreadable, store.read())
    }

    @Test fun `header and AAD tampering is rejected`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))
        assertEquals(AddonStoreWrite.Written, store.write(listOf(entry())))
        val original = file.readBytes()
        listOf(0, 4, 5).forEach { index ->
            val bytes = original.copyOf()
            bytes[index] = (bytes[index].toInt() xor 0x01).toByte()
            file.writeBytes(bytes)
            assertEquals(AddonStoreRead.Unreadable, store.read())
        }
    }

    @Test fun `an oversized file is unreadable rather than loaded`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        file.writeBytes(ByteArray((AddonLimits.MAX_STORED_ENTRIES_BYTES + 1).toInt()))
        assertEquals(AddonStoreRead.Unreadable, store(file).read())
    }

    @Test fun `a path that is not a regular file is unreadable`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        assertTrue(file.mkdirs())
        assertEquals(AddonStoreRead.Unreadable, store(file).read())
    }

    @Test fun `a failed second write keeps the previous on-disk snapshot`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val real = AesGcmSessionCipher(FixedKeys(key))
        var writes = 0
        val flaky = object : tv.own.owntv.providers.SessionCipher {
            override fun encrypt(plaintext: ByteArray, authenticatedData: ByteArray) =
                if (++writes == 1) real.encrypt(plaintext, authenticatedData)
                else throw SessionCipherException(tv.own.owntv.providers.SessionCipherFailure.KEY_UNAVAILABLE)

            override fun decrypt(
                sealed: tv.own.owntv.providers.SealedSessionData,
                authenticatedData: ByteArray,
            ) = real.decrypt(sealed, authenticatedData)
        }
        val store = EncryptedAddonStore(file, flaky)
        val first = entry()
        assertEquals(AddonStoreWrite.Written, store.write(listOf(first)))
        val duplicate = first.copy(url = "https://addon.example/other/manifest.json")
        assertEquals(AddonStoreWrite.Failed, store.write(listOf(first, duplicate)))
        assertEquals(1, writes) // Serialization refusal must not reach encryption.
        val second = duplicate.copy(manifest = duplicate.manifest.copy(id = "fixture.second"))
        assertEquals(AddonStoreWrite.Failed, store.write(listOf(first, second)))
        assertEquals(2, writes) // A valid second snapshot still exercises cipher failure.
        val reread = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key))).read()
        assertTrue(reread is AddonStoreRead.Loaded)
        assertEquals(listOf(first), (reread as AddonStoreRead.Loaded).entries)
    }

    @Test fun `explicit recovery never replaces a readable or missing library`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))
        assertEquals(AddonStoreWrite.Failed, store.resetUnreadable())
        assertFalse(file.exists())
        val installed = listOf(entry())
        assertEquals(AddonStoreWrite.Written, store.write(installed))
        val bytes = file.readBytes().toList()
        assertEquals(AddonStoreWrite.Failed, store.resetUnreadable())
        assertEquals(bytes, file.readBytes().toList())
        assertEquals(AddonStoreRead.Loaded(installed), store.read())
    }

    @Test fun `explicit recovery replaces an unreadable library with a writable encrypted empty one`() {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin").apply { writeBytes(byteArrayOf(0, 1)) }
        val adjacent = File(file.parentFile, "unrelated.bin").apply { writeBytes(byteArrayOf(2, 3)) }
        val store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key)))
        assertEquals(AddonStoreRead.Unreadable, store.read())
        assertEquals(AddonStoreWrite.Written, store.resetUnreadable())
        assertEquals(AddonStoreRead.Loaded(emptyList()), store.read())
        assertEquals(listOf<Byte>(2, 3), adjacent.readBytes().toList())
        assertEquals(AddonStoreWrite.Written, store.write(listOf(entry())))
    }

    @Test fun `a failing cipher never reports a successful write`() {
        val store = EncryptedAddonStore(
            File(temporaryFolder.newFolder(), "addons_v1.bin"),
            object : tv.own.owntv.providers.SessionCipher {
                override fun encrypt(plaintext: ByteArray, authenticatedData: ByteArray) =
                    throw SessionCipherException(tv.own.owntv.providers.SessionCipherFailure.KEY_UNAVAILABLE)

                override fun decrypt(
                    sealed: tv.own.owntv.providers.SealedSessionData,
                    authenticatedData: ByteArray,
                ) = throw SessionCipherException(tv.own.owntv.providers.SessionCipherFailure.KEY_UNAVAILABLE)
            },
        )
        assertEquals(AddonStoreWrite.Failed, store.write(listOf(entry())))
    }
}
