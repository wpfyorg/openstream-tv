package tv.own.owntv.features.addons

import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.SealedSessionData
import tv.own.owntv.providers.SessionCipher
import tv.own.owntv.providers.SessionCipherException
import tv.own.owntv.providers.SessionKeyLookup
import tv.own.owntv.providers.SessionKeyProvider

class AddonLibraryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FixedKeys(private val key: SecretKey) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(key)

        override fun keyForEncryption(): SecretKey = key
    }

    private class FakeSource : AddonSource {
        var manifestCalls = 0
        var catalogCalls = 0
        var lastSearch: String? = null
        var lastSkip: Int? = null
        var failManifest: AddonFailure? = null
        var nextId: String? = null

        override suspend fun fetchManifest(url: HttpUrl): AddonManifest {
            manifestCalls++
            failManifest?.let { throw AddonException(it) }
            return AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
            ).copy(id = nextId ?: "org.openstream.synthetic.tv")
        }

        override suspend fun fetchCatalog(
            entry: AddonEntry,
            catalog: AddonCatalog,
            search: String?,
            skip: Int?,
            genre: String?,
        ): List<AddonMetaPreview> {
            catalogCalls++
            lastSearch = search
            lastSkip = skip
            return AddonJson.parseCatalog(
                checkNotNull(javaClass.getResource("/addons/catalog-tv.json")?.readText()),
                catalog.type,
            )
        }

        override suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta? = null

        override suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream> = emptyList()
    }

    private class ToggleCipher(private val delegate: SessionCipher) : SessionCipher {
        var failWrites = false
        override fun encrypt(plaintext: ByteArray, authenticatedData: ByteArray) =
            if (failWrites) throw SessionCipherException(tv.own.owntv.providers.SessionCipherFailure.KEY_UNAVAILABLE)
            else delegate.encrypt(plaintext, authenticatedData)
        override fun decrypt(sealed: SealedSessionData, authenticatedData: ByteArray) =
            delegate.decrypt(sealed, authenticatedData)
    }

    private fun library(source: AddonSource = FakeSource()): AddonLibrary {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        return AddonLibrary(
            store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key))),
            source = source,
            io = Dispatchers.Unconfined,
        )
    }

    @Test fun `install fetches the manifest and persists it`() = runBlocking {
        val source = FakeSource()
        val library = library(source)
        val entry = library.install("https://addon.example/opaque/token/manifest.json")
        assertEquals("org.openstream.synthetic.tv", entry.manifest.id)
        assertEquals(1, source.manifestCalls)
        assertEquals(listOf(entry), library.load())
    }

    @Test fun `re-adding the same add-on updates rather than duplicates`() = runBlocking {
        val library = library()
        library.install("https://addon.example/a/manifest.json")
        library.install("https://addon.example/b/manifest.json")
        assertEquals(1, library.load().size)
        assertEquals("https://addon.example/b/manifest.json", library.load().single().url)
    }

    @Test fun `remove deletes only the named add-on`() = runBlocking {
        val library = library()
        val entry = library.install("https://addon.example/a/manifest.json")
        library.remove(entry.manifest.id)
        assertEquals(emptyList<AddonEntry>(), library.load())
    }

    @Test fun `the add-on cap is enforced before a new entry is persisted`() = runBlocking {
        val manifest = AddonJson.parseManifest(
            checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
        )
        val library = library(
            object : AddonSource by FakeSource() {
                private var n = 0
                override suspend fun fetchManifest(url: HttpUrl): AddonManifest =
                    manifest.copy(id = "org.openstream.synthetic.${n++}")
            },
        )
        repeat(AddonLimits.MAX_ADDONS) { index ->
            library.install("https://addon.example/$index/manifest.json")
        }
        val failure = runCatching {
            library.install("https://addon.example/over-cap/manifest.json")
        }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.LIMIT, (failure as AddonException).failure)
        assertEquals(AddonLimits.MAX_ADDONS, library.load().size)
    }

    @Test fun `a failed update keeps the previous persisted library in memory`() = runBlocking {
        val source = object : AddonSource by FakeSource() {
            var manifest: AddonManifest = AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
            )
            override suspend fun fetchManifest(url: HttpUrl) = manifest
        }
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val toggle = ToggleCipher(AesGcmSessionCipher(FixedKeys(key)))
        val library = AddonLibrary(
            store = EncryptedAddonStore(file, toggle),
            source = source,
            io = Dispatchers.Unconfined,
        )
        val first = library.install("https://addon.example/a/manifest.json")
        val oldName = first.manifest.name
        source.manifest = source.manifest.copy(name = "Changed")
        toggle.failWrites = true
        val failure = runCatching { library.install("https://addon.example/a/manifest.json") }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.STORAGE, (failure as AddonException).failure)
        // The in-memory library still shows the version that is actually on disk.
        assertEquals(oldName, library.load().single().manifest.name)
    }

    @Test fun `re-adding a URL rejects an ID already owned by another install`() = runBlocking {
        val source = object : AddonSource by FakeSource() {
            var nextId = "org.openstream.synthetic.one"
            override suspend fun fetchManifest(url: HttpUrl) = AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
            ).copy(id = nextId)
        }
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        val library = AddonLibrary(
            store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key))),
            source = source,
            io = Dispatchers.Unconfined,
        )
        val first = library.install("https://addon.example/one/manifest.json")
        source.nextId = "org.openstream.synthetic.two"
        val second = library.install("https://addon.example/two/manifest.json")
        // A request to one URL must not silently remove a different installed add-on.
        val failure = runCatching { library.install(first.url) }.exceptionOrNull()
        assertEquals(AddonFailure.INVALID_DATA, (failure as? AddonException)?.failure)
        assertEquals(listOf(first, second), library.load())
        source.nextId = "org.openstream.synthetic.renamed"
        val renamed = library.install(first.url)
        assertEquals(listOf(renamed, second), library.load())
        // A fresh store read (as on the next app start) must also accept the file.
        val reread = AddonLibrary(
            store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key))),
            source = source,
            io = Dispatchers.Unconfined,
        )
        assertEquals(listOf(renamed, second), reread.load())
    }

    @Test fun `editing to a URL with a new manifest id replaces the edited row`() = runBlocking {
        val source = FakeSource()
        val library = library(source)
        val first = library.install("https://addon.example/one/manifest.json")
        source.nextId = "org.openstream.synthetic.edited"
        val edited = library.install("https://addon.example/edited/manifest.json", replaceId = first.manifest.id)
        assertEquals("org.openstream.synthetic.edited", edited.manifest.id)
        assertEquals(listOf(edited), library.load())
    }

    @Test fun `unchanged edits keep the same install and collisions do not replace another row`() = runBlocking {
        val source = FakeSource()
        val library = library(source)
        val first = library.install("https://addon.example/one/manifest.json")
        source.nextId = "org.openstream.synthetic.two"
        val second = library.install("https://addon.example/two/manifest.json")
        val collision = runCatching { library.install(first.url, replaceId = second.manifest.id) }.exceptionOrNull()
        assertEquals(AddonFailure.INVALID_DATA, (collision as? AddonException)?.failure)
        source.nextId = first.manifest.id
        assertTrue(library.install(first.url, replaceId = first.manifest.id) === first)
        assertEquals(listOf(first, second), library.load())
    }

    @Test fun `refresh rejects a manifest whose id changed`() = runBlocking {
        val source = FakeSource()
        val library = library(source)
        val installed = library.install("https://addon.example/one/manifest.json")
        source.nextId = "org.openstream.synthetic.changed"
        val failure = runCatching { library.refresh(installed.manifest.id) }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.INVALID_MANIFEST, (failure as AddonException).failure)
        assertEquals(installed.manifest.id, library.load().single().manifest.id)
    }

    @Test fun `refresh rejects a manifest fetched for a url replaced during the fetch`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val refreshResult = kotlinx.coroutines.CompletableDeferred<Result<AddonEntry>>()
        val manifest = AddonJson.parseManifest(
            checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
        )
        var gateOne = false
        val source = object : AddonSource by FakeSource() {
            override suspend fun fetchManifest(url: HttpUrl): AddonManifest {
                if (gateOne && url.toString().contains("/one/")) gate.await()
                return manifest
            }
        }
        val library = library(source)
        val installed = library.install("https://addon.example/one/manifest.json")
        gateOne = true
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
            refreshResult.complete(runCatching { library.refresh(installed.manifest.id) })
        }
        assertFalse(job.isCompleted)
        library.install("https://addon.example/two/manifest.json")
        gate.complete(Unit)
        job.join()
        val failure = refreshResult.await().exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.INVALID_DATA, (failure as AddonException).failure)
        assertEquals("https://addon.example/two/manifest.json", library.load().single().url)
    }

    @Test fun `an unreadable store is never overwritten as empty`() = runBlocking {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin")
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val library = AddonLibrary(
            store = EncryptedAddonStore(file, AesGcmSessionCipher(FixedKeys(key))),
            source = FakeSource(),
            io = Dispatchers.Unconfined,
        )
        val failure = runCatching { library.install("https://addon.example/a/manifest.json") }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.STORAGE, (failure as AddonException).failure)
        assertEquals(4, file.readBytes().size)
    }

    @Test fun `recovery preserves unreadable bytes if it cannot write the replacement`() = runBlocking {
        val file = File(temporaryFolder.newFolder(), "addons_v1.bin").apply { writeBytes(byteArrayOf(1, 2)) }
        val cipher = ToggleCipher(AesGcmSessionCipher(FixedKeys(key))).apply { failWrites = true }
        val library = AddonLibrary(EncryptedAddonStore(file, cipher), FakeSource(), Dispatchers.Unconfined)
        val failure = runCatching { library.resetUnreadable() }.exceptionOrNull()
        assertEquals(AddonFailure.STORAGE, (failure as? AddonException)?.failure)
        assertEquals(listOf<Byte>(1, 2), file.readBytes().toList())
        cipher.failWrites = false
        library.resetUnreadable()
        assertTrue(library.load().isEmpty())
    }
}
