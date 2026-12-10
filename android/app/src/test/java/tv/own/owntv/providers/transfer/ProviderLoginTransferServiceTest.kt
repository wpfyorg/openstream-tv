package tv.own.owntv.providers.transfer

import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderInstallationIds
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionMutation
import tv.own.owntv.providers.SessionReadFailure
import tv.own.owntv.providers.ProviderSessionCodec
import tv.own.owntv.providers.ProviderSessionRead
import tv.own.owntv.providers.ProviderSessionRepository
import tv.own.owntv.providers.ProviderSessionSnapshot
import tv.own.owntv.providers.ProviderSessionWrite
import tv.own.owntv.providers.SessionWriteFailure
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.jiotv.JioTvAdapter
import tv.own.owntv.providers.jiotv.JioTvPlaybackSource
import tv.own.owntv.providers.jiotvplus.JioTvPlusDevice
import tv.own.owntv.providers.jiotvplus.JioTvPlusPlaybackSource
import tv.own.owntv.providers.playback.NativePlaybackResolver
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackResolutionException

class ProviderLoginTransferServiceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val now = 1_700_000_000_000L
    private val passphrase = "correct horse battery staple 2026".toCharArray()

    private class FakeRepository : ProviderSessionRepository {
        var stored: ProviderSessionSnapshot? = null
        var failWrite: SessionWriteFailure? = null
        var failRead: SessionReadFailure? = null

        override fun read(): ProviderSessionRead =
            failRead?.let { ProviderSessionRead.Unreadable(it) }
                ?: stored?.let { ProviderSessionRead.Loaded(it) }
                ?: ProviderSessionRead.Empty

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            failWrite?.let { return ProviderSessionWrite.Failed(it) }
            stored = ProviderSessionCodec.decode(ProviderSessionCodec.encode(snapshot))
            return ProviderSessionWrite.Written
        }
    }

    private fun jiotvSession(deviceId: String = "source-device"): ProviderSession = ProviderSession(
        provider = ProviderId.JIOTV,
        credentials = ProviderCredentials.of(
            mapOf(
                "accessToken" to "synthetic-access-token",
                "refreshToken" to "synthetic-refresh-token",
                "ssoToken" to "synthetic-sso-token",
                "crm" to "1000000001",
                "uniqueId" to "synthetic-unique-id",
                "deviceId" to deviceId,
                "lastTokenRefreshTime" to "999999999",
            ),
        ),
        issuedAtEpochMillis = now - 60_000,
        expiresAtEpochMillis = now + 3_600_000,
    )

    private fun jiotvPlusSession(androidId: String = "source-plus-device"): ProviderSession = ProviderSession(
        provider = ProviderId.JIOTV_PLUS,
        credentials = ProviderCredentials.of(
            mapOf(
                "authToken" to "synthetic-plus-auth",
                "number" to "919000000000",
                "refreshToken" to "synthetic-plus-refresh",
                "ssoToken" to "synthetic-plus-sso",
                "subscriberId" to "synthetic-plus-sub",
                "unique" to "synthetic-plus-unique",
                "userId" to "synthetic-plus-user",
                "deviceAndroidId" to androidId,
                "deviceModel" to "AFTKA",
            ),
        ),
        issuedAtEpochMillis = now - 60_000,
        expiresAtEpochMillis = now + 3_600_000,
    )

    private fun manager(repository: FakeRepository = FakeRepository()): ProviderSessionManager =
        ProviderSessionManager(repository, Dispatchers.Unconfined)

    private fun installationIds(): ProviderInstallationIds =
        ProviderInstallationIds(File(temporaryFolder.newFolder(), "provider_installation_ids.txt"))

    private fun service(
        manager: ProviderSessionManager,
        ids: ProviderInstallationIds = installationIds(),
    ) = ProviderLoginTransferService(manager, ids, clock = { now })

    @Test
    fun `export strips installation identity and import binds the destination identity`() = runBlocking {
        val repository = FakeRepository()
        val source = manager(repository)
        source.storeSession(jiotvSession(), makeActive = true)
        source.storeSession(jiotvPlusSession())
        val exported = service(source).export(
            setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
            passphrase,
        )

        val decoded = ProviderLoginTransferCrypto.decrypt(exported, passphrase)
        for (session in decoded.sessions) {
            assertNull(session.value("deviceId"))
            assertNull(session.value("deviceAndroidId"))
            assertNull(session.value("deviceModel"))
            assertNull(session.value("lastTokenRefreshTime"))
        }

        val destinationRepository = FakeRepository()
        val destination = manager(destinationRepository)
        val ids = installationIds()
        val result = service(destination, ids).import(
            exported,
            passphrase,
            setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
        )
        assertTrue(result is ProviderSessionMutation.Applied)

        val imported = requireNotNull(destination.session(ProviderId.JIOTV))
        assertEquals(ids.jioTvDeviceId(), imported.credentials.value("deviceId"))
        assertFalse(imported.credentials.value("deviceId") == "source-device")
        assertEquals("synthetic-access-token", imported.credentials.value("accessToken"))
        assertEquals("1000000001", imported.account?.id)

        val importedPlus = requireNotNull(destination.session(ProviderId.JIOTV_PLUS))
        assertEquals(ids.jioTvPlusAndroidId(), importedPlus.credentials.value("deviceAndroidId"))
        assertFalse(importedPlus.credentials.value("deviceAndroidId") == "source-plus-device")
        assertEquals("AFTKA", importedPlus.credentials.value("deviceModel"))
        assertEquals("synthetic-plus-auth", importedPlus.credentials.value("authToken"))
    }

    @Test
    fun `a transfer with unavailable installation storage refuses the whole batch`() = runBlocking {
        val source = manager().apply {
            storeSession(jiotvSession(), makeActive = true)
            storeSession(jiotvPlusSession())
        }
        val exported = service(source).export(setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS), passphrase)
        val destination = manager()
        val ids = ProviderInstallationIds(
            File(temporaryFolder.newFolder(), "provider_installation_ids.txt"),
            writeFile = { _, _ -> throw IOException("temporary storage failure") },
        )

        try {
            service(destination, ids).import(
                exported,
                passphrase,
                setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
            )
            fail("transfer must not use process-only installation ids")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.INSTALLATION_ID_UNAVAILABLE, error.failure)
        }
        assertNull(destination.session(ProviderId.JIOTV))
        assertNull(destination.session(ProviderId.JIOTV_PLUS))
    }

    @Test
    fun `transfer store read failures are surfaced and retried instead of treated as empty`() = runBlocking {
        val repository = FakeRepository()
        val destination = manager(repository).apply { storeSession(jiotvSession(), makeActive = true) }
        val source = manager().apply { storeSession(jiotvSession(), makeActive = true) }
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)
        val transfer = service(destination)
        val revision = destination.activeProviderSession()!!.revision
        repository.failRead = SessionReadFailure.IO_ERROR

        for (operation in listOf("discovery", "export", "preview", "import")) {
            try {
                when (operation) {
                    "discovery" -> transfer.exportCandidates()
                    "export" -> transfer.export(setOf(ProviderId.JIOTV), passphrase)
                    "preview" -> transfer.preview(exported, passphrase)
                    else -> transfer.import(exported, passphrase, setOf(ProviderId.JIOTV))
                }
                fail("$operation must not treat an unreadable store as empty")
            } catch (error: TransferException) {
                assertEquals(TransferFailure.STORE_READ, error.failure)
            }
        }

        repository.failRead = null
        assertEquals(listOf(ProviderId.JIOTV), transfer.exportCandidates().candidates.map { it.provider })
        assertTrue(transfer.preview(exported, passphrase).candidates.single().replacesExisting)
        assertEquals(revision, destination.activeProviderSession()!!.revision)
        destination.logout(ProviderId.JIOTV)
        assertTrue(transfer.exportCandidates().candidates.isEmpty())
        assertFalse(transfer.preview(exported, passphrase).candidates.single().replacesExisting)
        assertTrue(transfer.import(exported, passphrase, setOf(ProviderId.JIOTV)) is ProviderSessionMutation.Applied)
    }

    @Test
    fun `playback recovery makes expired Plus exportable without masking incomplete JioTV`() = runBlocking {
        val sourceManager = manager()
        val incompleteJio = jiotvSession().let {
            it.copy(credentials = ProviderCredentials.of(it.credentials.asMap() - "ssoToken"))
        }
        sourceManager.storeSession(incompleteJio)
        val expiredPlus = jiotvPlusSession().let {
            it.copy(
                credentials = ProviderCredentials.of(it.credentials.asMap() + mapOf(
                    "deviceManufacturer" to "fixture-manufacturer",
                    "deviceOsVersion" to "11",
                )),
                expiresAtEpochMillis = now,
            )
        }
        sourceManager.storeSession(expiredPlus, makeActive = true)
        val transfer = service(sourceManager)
        val before = requireNotNull(sourceManager.activeProviderSession())
        assertEquals(setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS), sourceManager.authenticatedProviders().toSet())
        val initialDiscovery = transfer.exportCandidates()
        assertTrue(initialDiscovery.candidates.isEmpty())
        assertEquals(TransferExportUnavailable.INCOMPLETE, initialDiscovery.unavailable[ProviderId.JIOTV])
        assertEquals(TransferExportUnavailable.EXPIRED, initialDiscovery.unavailable[ProviderId.JIOTV_PLUS])

        val exp = (now + 3_600_000L) / 1_000L
        val bodySegment = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":$exp}""".toByteArray())
        val calls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (chain.request().url.encodedPath) {
                "/tokenservice/apis/v1.1/refreshtoken" -> {
                    calls += "refresh"
                    """{"authToken":"fixture.$bodySegment.fixture","refreshToken":"fixture-renewed-refresh"}"""
                }
                "/playback/v2/101" -> {
                    calls += "playback"
                    """{"code":200,"data":{"m3u8":{"auto":"https://fixture.invalid/live.m3u8"},"mpd":{}}}"""
                }
                else -> error("unexpected synthetic request")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val playback = JioTvPlusPlaybackSource(CatalogHttp(client), clock = { now })
        val resolver = NativePlaybackResolver(sourceManager, listOf(playback), Dispatchers.Unconfined)
        // A media authorization failure triggers the normal bounded recovery path. Merely
        // opening Export above did not send a request or change either stored session.
        resolver.resolve(ProviderId.JIOTV_PLUS, before.revision, "ex_101", recoverAuth = true)

        assertEquals(listOf("refresh", "playback"), calls)
        assertEquals(listOf(ProviderId.JIOTV_PLUS), transfer.exportCandidates().candidates.map { it.provider })
        val result = ProviderLoginTransferCrypto.decrypt(transfer.export(setOf(ProviderId.JIOTV_PLUS), passphrase), passphrase)
        assertEquals(exp * 1_000L, result.sessions.single().expiresAtEpochMillis)
        assertEquals(before.revision + 1, sourceManager.activeProviderSession()!!.revision)
        assertTrue(sourceManager.authenticatedProviders().contains(ProviderId.JIOTV))
    }

    @Test
    fun `a complete replacement JioTV login is discovered and transfers on its own`() = runBlocking {
        val repository = FakeRepository()
        val writer = manager(repository)
        val transfer = service(manager(repository))
        val partial = jiotvSession().let {
            it.copy(credentials = ProviderCredentials.of(it.credentials.asMap() - "refreshToken"))
        }
        writer.storeSession(partial)
        assertEquals(TransferExportUnavailable.INCOMPLETE, transfer.exportCandidates().unavailable[ProviderId.JIOTV])

        // Exercise the actual Android producer, not a map already shaped for the transfer codec.
        // The application interceptor serves both steps locally; nothing reaches a provider.
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = when (chain.request().url.encodedPath.substringAfterLast('/')) {
                "send" -> "{}"
                "verify" -> """{"authToken":"fixture-access","refreshToken":"fixture-refresh","ssoToken":"fixture-sso","sessionAttributes":{"user":{"subscriberId":"1000000001","unique":"fixture-unique"}}}"""
                else -> error("unexpected synthetic login request")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val adapter = JioTvAdapter(http, deviceId = "source-device", clock = { now })
        val challenge = adapter.requestOtp("9000000000") as ProviderLoginResult.Continue
        val complete = (adapter.verifyOtp(challenge.continuation, "fixture-only") as ProviderLoginResult.Authenticated).session
        writer.storeSession(complete, makeActive = true)
        val found = transfer.exportCandidates()
        assertEquals(listOf(ProviderId.JIOTV), found.candidates.map { it.provider })
        assertEquals(mapOf(ProviderId.JIOTV_PLUS to TransferExportUnavailable.SIGNED_OUT), found.unavailable)
        val file = transfer.export(setOf(ProviderId.JIOTV), passphrase)
        val destination = manager()
        val ids = installationIds()
        val receiver = service(destination, ids)
        val preview = receiver.preview(file, passphrase).candidates.single()
        assertEquals(ProviderId.JIOTV, preview.provider)
        assertFalse(preview.expired)
        assertFalse(preview.replacesExisting)
        assertTrue(receiver.import(file, passphrase, setOf(ProviderId.JIOTV)) is ProviderSessionMutation.Applied)
        val imported = requireNotNull(destination.session(ProviderId.JIOTV))
        for (key in TransferProvider.JIOTV.requiredKeys) {
            assertEquals(complete.credentials.value(key), imported.credentials.value(key))
        }
        assertEquals(ids.jioTvDeviceId(), imported.credentials.value("deviceId"))
        assertNull(destination.session(ProviderId.JIOTV_PLUS))
        assertEquals(complete, writer.session(ProviderId.JIOTV))
    }

    @Test
    fun `discovery distinguishes incompatible saved data from incomplete and absent logins`() = runBlocking {
        val source = manager()
        val valid = jiotvSession()
        val unsafe = valid.copy(credentials = ProviderCredentials.of(
            valid.credentials.asMap() + ("ssoToken" to "invalid\"synthetic"),
        ))
        source.storeSession(unsafe)
        val transfer = service(source)
        val discovery = transfer.exportCandidates()
        assertTrue(discovery.candidates.isEmpty())
        assertEquals(TransferExportUnavailable.INVALID_DATA, discovery.unavailable[ProviderId.JIOTV])
        assertEquals(TransferExportUnavailable.SIGNED_OUT, discovery.unavailable[ProviderId.JIOTV_PLUS])
        try {
            transfer.export(setOf(ProviderId.JIOTV), passphrase)
            fail("an invalid portable value must remain ineligible at export")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.INVALID_SESSION, error.failure)
        }
        assertEquals(unsafe, source.session(ProviderId.JIOTV))
    }

    @Test
    fun `preview checks expiry after resolving destination occupancy`() = runBlocking {
        val source = manager().apply { storeSession(jiotvSession(), makeActive = true) }
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)
        var clockMillis = now
        val repository = object : ProviderSessionRepository {
            override fun read(): ProviderSessionRead {
                clockMillis = now + 3_600_000L
                return ProviderSessionRead.Empty
            }
            override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite =
                ProviderSessionWrite.Written
        }
        val destination = ProviderSessionManager(repository, Dispatchers.Unconfined)
        val preview = ProviderLoginTransferService(destination, installationIds()) { clockMillis }
            .preview(exported, passphrase)

        assertTrue(preview.candidates.single().expired)
    }

    @Test
    fun `export checks expiry after loading all selected sessions`() = runBlocking {
        val repository = FakeRepository()
        manager(repository).apply {
            storeSession(jiotvSession().copy(expiresAtEpochMillis = now))
            storeSession(jiotvPlusSession())
        }
        var clockMillis = now - 1L
        val delayed = object : ProviderSessionRepository by repository {
            override fun read(): ProviderSessionRead {
                clockMillis = now
                return repository.read()
            }
        }
        val source = ProviderSessionManager(delayed, Dispatchers.Unconfined)
        val service = ProviderLoginTransferService(source, installationIds()) { clockMillis }
        try {
            service.export(setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS), passphrase)
            fail("a session that expired while loading must not be exported")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.EXPIRED_SESSION, error.failure)
        }
    }

    @Test
    fun `export uses one nonnegative clock reading for expiry and exportedAt including zero`() = runBlocking {
        val source = manager()
        source.storeSession(jiotvSession().copy(issuedAtEpochMillis = 0L, expiresAtEpochMillis = 60_000L))
        var clockCalls = 0
        val exportService = ProviderLoginTransferService(source, installationIds()) {
            clockCalls += 1
            0L
        }

        val exported = exportService.export(setOf(ProviderId.JIOTV), passphrase)
        assertEquals(1, clockCalls)
        assertEquals(0L, ProviderLoginTransferCrypto.decrypt(exported, passphrase).exportedAtEpochSeconds)

        try {
            ProviderLoginTransferService(source, installationIds()) { -1L }
                .export(setOf(ProviderId.JIOTV), passphrase)
            fail("pre-epoch clock must be rejected on export")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.INVALID_CLOCK, error.failure)
        }
    }

    @Test
    fun `preview marks existing logins and import never overwrites or changes active`() = runBlocking {
        val source = manager()
        source.storeSession(jiotvSession(), makeActive = true)
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)

        val destination = manager()
        destination.storeSession(jiotvPlusSession(), makeActive = true)
        val destinationService = service(destination)

        val preview = destinationService.preview(exported.copyOf(), passphrase)
        assertEquals(1, preview.candidates.size)
        assertFalse(preview.candidates.single().replacesExisting)
        assertFalse(preview.candidates.single().expired)

        // With no JioTV session on the destination, the import succeeds and the active JioTV+
        // provider is unchanged.
        val first = destinationService.import(exported.copyOf(), passphrase, setOf(ProviderId.JIOTV))
        assertTrue(first is ProviderSessionMutation.Applied)
        assertEquals(ProviderId.JIOTV_PLUS, destination.activeProvider())
        assertEquals(ProviderId.JIOTV_PLUS, destination.state.value.activeProvider)
        val imported = requireNotNull(destination.session(ProviderId.JIOTV))
        assertEquals("synthetic-access-token", imported.credentials.value("accessToken"))

        // A second import is refused rather than overwriting the working session.
        try {
            destinationService.import(exported.copyOf(), passphrase, setOf(ProviderId.JIOTV))
            fail("expected an existing-session refusal")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.EXISTING_SESSION, e.failure)
        }
        assertEquals(imported, destination.session(ProviderId.JIOTV))
        assertTrue(destinationService.preview(exported.copyOf(), passphrase).candidates.single().replacesExisting)
    }

    @Test
    fun `expiry is rechecked under the manager lock immediately before the atomic write`() = runBlocking {
        val source = manager()
        source.storeSession(jiotvSession(), makeActive = true)
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)
        val destination = manager()
        var calls = 0
        val crossingExpiry = ProviderLoginTransferService(destination, installationIds()) {
            if (calls++ == 0) now else now + 3_600_000L
        }
        try {
            crossingExpiry.import(exported, passphrase, setOf(ProviderId.JIOTV))
            fail("expected expiry at the locked write boundary")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.EXPIRED_SESSION, error.failure)
        }
        assertNull(destination.session(ProviderId.JIOTV))

        try {
            ProviderLoginTransferService(manager(), installationIds()) { -1L }
                .import(exported, passphrase, setOf(ProviderId.JIOTV))
            fail("pre-epoch clock must be rejected")
        } catch (error: TransferException) {
            assertEquals(TransferFailure.INVALID_CLOCK, error.failure)
        }
    }

    @Test
    fun `a mixed bundle previews expired entries disabled and imports the valid sibling`() = runBlocking {
        val valid = TransferSession(
            TransferProvider.JIOTV,
            now - 60_000,
            now + 3_600_000,
            jiotvSession().credentials.asMap().filterKeys {
                it in TransferProvider.JIOTV.credentialKeys
            },
        )
        val expired = TransferSession(
            TransferProvider.JIOTV_PLUS,
            0,
            1,
            mapOf(
                "authToken" to "expired-auth",
                "number" to "919000000000",
                "refreshToken" to "expired-refresh",
                "ssoToken" to "expired-sso",
                "subscriberId" to "expired-sub",
                "unique" to "expired-unique",
                "userId" to "expired-user",
            ),
        )
        val document = TransferDocument(now / 1000, listOf(valid, expired))
        val file = ProviderLoginTransferCrypto.encrypt(document, passphrase)

        val destination = manager()
        val destinationService = service(destination)
        val preview = destinationService.preview(file, passphrase)
        val plus = preview.candidates.first { it.provider == ProviderId.JIOTV_PLUS }
        assertTrue(plus.expired)
        val tv = preview.candidates.first { it.provider == ProviderId.JIOTV }
        assertFalse(tv.expired)

        val applied = destinationService.import(file, passphrase, setOf(ProviderId.JIOTV))
        assertTrue(applied is ProviderSessionMutation.Applied)
        try {
            destinationService.import(file, passphrase, setOf(ProviderId.JIOTV_PLUS))
            fail("expected the expired entry to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.EXPIRED_SESSION, e.failure)
        }
    }

    @Test
    fun `an import write failure leaves the destination sessions untouched`() = runBlocking {
        val source = manager()
        source.storeSession(jiotvSession(), makeActive = true)
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)

        val repository = FakeRepository()
        val destination = manager(repository)
        destination.storeSession(jiotvPlusSession(), makeActive = true)
        val before = repository.stored
        repository.failWrite = SessionWriteFailure.IO_ERROR

        val result = service(destination).import(exported, passphrase, setOf(ProviderId.JIOTV))

        assertTrue(result is ProviderSessionMutation.Rejected)
        assertNull(destination.session(ProviderId.JIOTV))
        assertEquals(before, repository.stored)
    }

    @Test
    fun `a wrong passphrase and an incomplete provider are refused`() = runBlocking {
        val source = manager()
        val incomplete = jiotvSession().copy(
            credentials = ProviderCredentials.of(
                mapOf(
                    "accessToken" to "only",
                    "deviceId" to "source-device",
                ),
            ),
        )
        source.storeSession(incomplete, makeActive = true)
        try {
            service(source).export(setOf(ProviderId.JIOTV), passphrase)
            fail("expected a non-portable session")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.NON_PORTABLE_SESSION, e.failure)
        }

        val valid = manager()
        valid.storeSession(jiotvSession(), makeActive = true)
        val exported = service(valid).export(setOf(ProviderId.JIOTV), passphrase)
        try {
            service(manager()).preview(exported, "another long passphrase".toCharArray())
            fail("expected a wrong passphrase failure")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.DECRYPT_FAILED, e.failure)
        }
    }

    @Test
    fun `an imported session reaches playback and a provider rejection still requires sign in`() = runBlocking {
        val source = manager()
        source.storeSession(jiotvSession(), makeActive = true)
        val exported = service(source).export(setOf(ProviderId.JIOTV), passphrase)

        val destination = manager()
        service(destination).import(exported, passphrase, setOf(ProviderId.JIOTV))
        val imported = requireNotNull(destination.session(ProviderId.JIOTV))

        // The playback source reads the imported session exactly as the manager stored it. A
        // provider 401 is surfaced as UNAUTHORIZED; nothing in the import path turns that into a
        // working session.
        var request: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            request = chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("synthetic rejection")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val playback = JioTvPlaybackSource(CatalogHttp(client), clock = { now })
        try {
            playback.resolve(imported, "154")
            fail("expected the provider rejection to require sign-in")
        } catch (e: PlaybackResolutionException) {
            assertEquals(PlaybackFailure.UNAUTHORIZED, e.reason)
        }
        assertEquals("https", request?.url?.scheme)
        assertEquals("jiotvapi.media.jio.com", request?.url?.host)
        assertEquals("/playback/apis/v1.1/geturl", request?.url?.encodedPath)
    }

    @Test
    fun `an imported JioTV plus session restores with destination identity and reaches playback`() = runBlocking {
        val sourceManager = manager()
        sourceManager.storeSession(jiotvPlusSession(), makeActive = true)
        val encrypted = service(sourceManager).export(setOf(ProviderId.JIOTV_PLUS), passphrase)

        val destinationRepository = FakeRepository()
        val destinationManager = manager(destinationRepository)
        val ids = installationIds()
        val imported = service(destinationManager, ids).import(
            encrypted,
            passphrase,
            setOf(ProviderId.JIOTV_PLUS),
        )
        assertTrue(imported is ProviderSessionMutation.Applied)

        // Playback must consume the same destination-bound identity after the persisted snapshot
        // has been decoded into a fresh manager, not just the in-memory import result.
        val restoredManager = manager(destinationRepository)
        restoredManager.restore()
        val restored = requireNotNull(restoredManager.session(ProviderId.JIOTV_PLUS))
        val localDevice = JioTvPlusDevice(androidId = ids.jioTvPlusAndroidId())
        // This is the device profile a normal local JioTV+ sign-in persists alongside its verified
        // provider credentials; imported and locally signed-in sessions must present the same shape.
        val localSignedInFixture = jiotvPlusSession(localDevice.androidId).let { local ->
            local.copy(
                credentials = ProviderCredentials.of(
                    local.credentials.asMap() + mapOf(
                        "deviceModel" to localDevice.model,
                        "deviceManufacturer" to localDevice.manufacturer,
                        "deviceOsVersion" to localDevice.osVersion,
                    ),
                ),
            )
        }
        assertEquals(localDevice.androidId, restored.credentials.value("deviceAndroidId"))
        assertEquals(localDevice.model, restored.credentials.value("deviceModel"))
        assertEquals(localDevice.manufacturer, restored.credentials.value("deviceManufacturer"))
        assertEquals(localDevice.osVersion, restored.credentials.value("deviceOsVersion"))
        assertFalse(restored.credentials.value("deviceAndroidId") == "source-plus-device")
        for (key in listOf("deviceAndroidId", "deviceModel", "deviceManufacturer", "deviceOsVersion")) {
            assertEquals(localSignedInFixture.credentials.value(key), restored.credentials.value(key))
        }

        var request: Request? = null
        var requestBody = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            request = sent
            val buffer = okio.Buffer()
            sent.body?.writeTo(buffer)
            requestBody = buffer.readUtf8()
            Response.Builder()
                .request(sent)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("synthetic")
                .body(
                    """{"code":200,"data":{"m3u8":{"auto":"https://cdn.invalid/live.m3u8"},"mpd":{}}}"""
                        .toResponseBody("application/json".toMediaType()),
                )
                .build()
        }.build()
        val playback = JioTvPlusPlaybackSource(CatalogHttp(client), clock = { now })
        val resolved = playback.resolve(restored, "ex_101")

        assertEquals("https://api-jiotvplus.media.jio.com", request?.url?.scheme + "://" + request?.url?.host)
        assertEquals("/playback/v2/101", request?.url?.encodedPath)
        assertEquals(localDevice.androidId, request?.header("deviceId"))
        assertEquals(localDevice.androidId, org.json.JSONObject(requestBody).getString("serialNo"))
        assertEquals(localDevice.model, org.json.JSONObject(requestBody).getString("model"))
        assertEquals(localDevice.manufacturer, org.json.JSONObject(requestBody).getString("manufacturer"))
        assertEquals(localDevice.osVersion, org.json.JSONObject(requestBody).getString("osVersion"))
        assertEquals("https://cdn.invalid/live.m3u8", resolved.manifestUrl.toString())
    }
}
