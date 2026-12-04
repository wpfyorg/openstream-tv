package tv.own.owntv.providers

import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedProviderSessionRepositoryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val key = newKey()

    private class FixedKeys(private val key: SecretKey?) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup =
            key?.let { SessionKeyLookup.Usable(it) } ?: SessionKeyLookup.Absent

        override fun keyForEncryption(): SecretKey =
            key ?: throw SessionCipherException(SessionCipherFailure.KEY_MISSING)
    }

    private class UnavailableKeys : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Unavailable

        override fun keyForEncryption(): SecretKey =
            throw SessionCipherException(SessionCipherFailure.KEY_UNAVAILABLE)
    }

    private class PermanentlyUnusableKeys : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.PermanentlyUnusable

        override fun keyForEncryption(): SecretKey =
            throw SessionCipherException(SessionCipherFailure.KEY_INVALID)
    }

    /** Records whether a write attempted to obtain or rotate a key at all. */
    private class RecordingKeys : SessionKeyProvider {
        var encryptions = 0
        var replacements = 0

        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.PermanentlyUnusable

        override fun keyForEncryption(): SecretKey {
            encryptions++
            throw SessionCipherException(SessionCipherFailure.KEY_INVALID)
        }

        override fun invalidateKey() {
            replacements++
        }
    }

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private fun repository(file: File, keys: SessionKeyProvider = FixedKeys(key)) =
        EncryptedProviderSessionRepository(file, AesGcmSessionCipher(keys))

    private fun newStore(): File = File(temporaryFolder.newFolder(), "provider_sessions.bin")

    private fun session(
        provider: ProviderId = ProviderId.JIOTV,
        token: String = "super-secret-token",
    ) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("accessToken" to token)),
        account = ProviderAccount("account-1", "Living room"),
        issuedAtEpochMillis = 1_000,
        expiresAtEpochMillis = 2_000,
    )

    private fun snapshot(active: ProviderId = ProviderId.JIOTV) = ProviderSessionSnapshot(
        activeProvider = active,
        sessions = mapOf(
            active to session(active),
            ProviderId.FASTWAY to session(ProviderId.FASTWAY, token = "fastway-secret"),
        ),
    )

    @Test
    fun `a written snapshot reads back unchanged`() {
        val file = newStore()
        val store = repository(file)
        val expected = snapshot()

        assertEquals(ProviderSessionWrite.Written, store.write(expected))
        assertEquals(ProviderSessionRead.Loaded(expected), store.read())
    }

    @Test
    fun `an absent store reads as empty`() {
        assertEquals(ProviderSessionRead.Empty, repository(newStore()).read())
    }

    @Test
    fun `a path that is not a regular file is unreadable, never a verified absence`() {
        val file = newStore()
        assertTrue(file.mkdirs())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.IO_ERROR),
            repository(file).read(),
        )
    }

    @Test
    fun `a path that stops being a regular file preserves already restored sessions`() = runBlocking {
        val file = newStore()
        val store = repository(file)
        val expected = snapshot()
        assertEquals(ProviderSessionWrite.Written, store.write(expected))
        val manager = ProviderSessionManager(store, Dispatchers.Unconfined)
        manager.restore()
        assertEquals(expected.sessions.keys, manager.authenticatedProviders().toSet())

        // The store path stops being the regular file it was. The next write fails, so the manager
        // reconciles against a fresh read: that read must report a failure, not the empty store a
        // bare `File.isFile` check used to claim, or the sessions already in memory would vanish
        // and the next successful write would persist that emptiness.
        assertTrue(file.delete())
        assertTrue(file.mkdirs())

        val result = manager.storeSession(session(ProviderId.TATA_PLAY), makeActive = true)

        assertTrue(result is ProviderSessionMutation.Rejected)
        assertEquals(SessionReadFailure.IO_ERROR, manager.state.value.restoreFailure)
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals(
            "super-secret-token",
            manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"),
        )
        assertNull(manager.session(ProviderId.TATA_PLAY))
    }

    @Test
    fun `stored bytes never contain a credential`() {
        val file = newStore()
        repository(file).write(snapshot())

        val raw = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(raw.contains("super-secret-token"))
        assertFalse(raw.contains("fastway-secret"))
        assertFalse(raw.contains("account-1"))
        assertTrue(raw.startsWith("OSTV"))
    }

    @Test
    fun `the active provider is part of the persisted snapshot`() {
        val file = newStore()
        repository(file).write(snapshot(active = ProviderId.FASTWAY))

        val read = repository(file).read()
        assertEquals(ProviderId.FASTWAY, (read as ProviderSessionRead.Loaded).snapshot.activeProvider)
    }

    @Test
    fun `tampered ciphertext reads as unreadable`() {
        val file = newStore()
        val store = repository(file)
        store.write(snapshot())
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(file).read(),
        )
    }

    @Test
    fun `a corrupted header reads as unreadable`() {
        val file = newStore()
        repository(file).write(snapshot())
        val bytes = file.readBytes()
        bytes[0] = 0x00
        file.writeBytes(bytes)

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(file).read(),
        )
    }

    @Test
    fun `a truncated store reads as unreadable`() {
        val file = newStore()
        repository(file).write(snapshot())
        file.writeBytes(file.readBytes().copyOf(5))

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(file).read(),
        )
    }

    @Test
    fun `an empty or oversized store reads as unreadable`() {
        val empty = newStore()
        empty.writeBytes(ByteArray(0))
        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(empty).read(),
        )

        val oversized = newStore()
        oversized.writeBytes(ByteArray(2 * 1024 * 1024))
        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(oversized).read(),
        )
    }

    @Test
    fun `a missing key reads as missing, never as data`() {
        val file = newStore()
        repository(file).write(snapshot())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.MISSING_KEY),
            repository(file, FixedKeys(null)).read(),
        )
    }

    @Test
    fun `a replaced key cannot read the old store`() {
        val file = newStore()
        repository(file).write(snapshot())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
            repository(file, FixedKeys(newKey())).read(),
        )
    }

    @Test
    fun `a key the cipher generically refuses reads as unavailable, never as data`() {
        val file = newStore()
        repository(file).write(snapshot())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.KEY_UNAVAILABLE),
            repository(file, FixedKeys(BrokenAesKey())).read(),
        )
    }

    @Test
    fun `a permanently unusable key reads as invalid`() {
        val file = newStore()
        repository(file).write(snapshot())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.INVALID_KEY),
            repository(file, PermanentlyUnusableKeys()).read(),
        )
    }

    @Test
    fun `a key lookup failure reads as unavailable and keeps the distinction from a missing key`() {
        val file = newStore()
        repository(file).write(snapshot())

        assertEquals(
            ProviderSessionRead.Unreadable(SessionReadFailure.KEY_UNAVAILABLE),
            repository(file, UnavailableKeys()).read(),
        )
    }

    @Test
    fun `a complete header with a truncated IV or tag reads as unreadable without throwing`() {
        val file = newStore()
        repository(file).write(snapshot())
        val recorded = file.readBytes()
        // Header is 6 bytes, the IV 12 and the tag 16. Each cut leaves the header complete but the
        // record unusable.
        listOf(6, 6 + 12, 6 + 12 + 8).forEach { length ->
            file.writeBytes(recorded.copyOf(length))
            assertEquals(
                ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA),
                repository(file).read(),
            )
        }
    }

    @Test
    fun `an oversized record is rejected before a key is obtained or rotated`() {
        val file = newStore()
        repository(file).write(snapshot())
        val before = file.readBytes()
        val oversized = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mapOf(
                ProviderId.JIOTV to session().copy(
                    credentials = ProviderCredentials.of(
                        mapOf("accessToken" to "x".repeat(2 * 1024 * 1024)),
                    ),
                ),
            ),
        )
        val keys = RecordingKeys()

        val result = repository(file, keys).write(oversized)

        assertEquals(ProviderSessionWrite.Failed(SessionWriteFailure.RECORD_TOO_LARGE), result)
        assertEquals(0, keys.encryptions)
        assertEquals(0, keys.replacements)
        assertTrue(before.contentEquals(file.readBytes()))
    }

    /** An AES key with an impossible length: the cipher init rejects it as an InvalidKeyException. */
    private class BrokenAesKey : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = ByteArray(4)
        override fun destroy() {}
    }

    @Test
    fun `a failed encryption leaves the previous store intact`() {
        val file = newStore()
        repository(file).write(snapshot())
        val before = file.readBytes()

        val result = repository(file, FixedKeys(null)).write(snapshot(active = ProviderId.FASTWAY))

        assertEquals(ProviderSessionWrite.Failed(SessionWriteFailure.KEY_UNAVAILABLE), result)
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(snapshot(), (repository(file).read() as ProviderSessionRead.Loaded).snapshot)
    }

    @Test
    fun `a failed filesystem write leaves the previous store intact`() {
        val directory = temporaryFolder.newFolder()
        val file = File(directory, "provider_sessions.bin")
        val before = repository(file).write(snapshot())
        assertEquals(ProviderSessionWrite.Written, before)
        val stored = file.readBytes()
        // A directory occupying the temp path makes the atomic write fail with an I/O error on
        // every JVM, including a privileged one where a read-only directory would still be
        // writable. The real store is untouched by the failure.
        assertTrue(File(directory, "${file.name}.tmp").mkdirs())

        val result = repository(file).write(snapshot(active = ProviderId.FASTWAY))

        assertEquals(ProviderSessionWrite.Failed(SessionWriteFailure.IO_ERROR), result)
        assertTrue(stored.contentEquals(file.readBytes()))
        assertEquals(snapshot(), (repository(file).read() as ProviderSessionRead.Loaded).snapshot)
        assertEquals(listOf(file), directory.listFiles()?.toList())
    }

    @Test
    fun `a failed write leaves no temporary file behind`() {
        val directory = temporaryFolder.newFolder()
        val file = File(directory, "provider_sessions.bin")
        repository(file, FixedKeys(null)).write(snapshot())

        assertEquals(0, directory.listFiles()?.size ?: 0)
    }

    @Test
    fun `concurrent writes leave one complete snapshot`() {
        val file = newStore()
        val store = repository(file)
        val first = snapshot(active = ProviderId.JIOTV)
        val second = snapshot(active = ProviderId.FASTWAY)
        val start = java.util.concurrent.CountDownLatch(1)
        val failures = java.util.concurrent.atomic.AtomicInteger()

        val threads = listOf(first, second).map { value ->
            Thread {
                start.await()
                if (store.write(value) != ProviderSessionWrite.Written) failures.incrementAndGet()
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join() }

        assertEquals(0, failures.get())
        val read = store.read()
        assertTrue(read is ProviderSessionRead.Loaded)
        val loaded = (read as ProviderSessionRead.Loaded).snapshot
        assertTrue(loaded == first || loaded == second)
        assertTrue(loaded.sessions.containsKey(loaded.activeProvider))
    }
}
