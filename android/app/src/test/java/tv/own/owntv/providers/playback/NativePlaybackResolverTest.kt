package tv.own.owntv.providers.playback

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.playback.ResolverNativeLiveTuneSource
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionRead
import tv.own.owntv.providers.ProviderSessionRepository
import tv.own.owntv.providers.ProviderSessionSnapshot
import tv.own.owntv.providers.ProviderSessionWrite
import tv.own.owntv.providers.SessionWriteFailure

class NativePlaybackResolverTest {

    private class FakeRepository : ProviderSessionRepository {
        var stored: ProviderSessionSnapshot? = null
        var failWrite: SessionWriteFailure? = null
        var writes = 0

        override fun read(): ProviderSessionRead =
            stored?.let { ProviderSessionRead.Loaded(it) } ?: ProviderSessionRead.Empty

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            writes++
            failWrite?.let { return ProviderSessionWrite.Failed(it) }
            stored = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private class FakeSource(
        override val provider: ProviderId,
        private val onResolve: suspend (ProviderSession, String) -> NativePlayback,
        private val onRefresh: suspend (ProviderSession) -> ProviderSession? = { null },
        private val onRefreshDue: (suspend (ProviderSession) -> ProviderSession?)? = null,
    ) : ProviderPlaybackSource {
        private val resolveCounter = AtomicInteger()
        private val refreshCounter = AtomicInteger()
        private val resolvedWith = CopyOnWriteArrayList<ProviderSession>()
        private val refreshedWith = CopyOnWriteArrayList<ProviderSession>()

        val resolveCount: Int get() = resolveCounter.get()
        val refreshCount: Int get() = refreshCounter.get()
        val resolveCalls: List<ProviderSession> get() = resolvedWith.toList()
        val refreshCalls: List<ProviderSession> get() = refreshedWith.toList()

        override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
            resolveCounter.incrementAndGet()
            resolvedWith += session
            return onResolve(session, channelId)
        }

        override suspend fun refresh(session: ProviderSession): ProviderSession? {
            refreshCounter.incrementAndGet()
            refreshedWith += session
            return onRefresh(session)
        }

        override suspend fun refreshDue(session: ProviderSession, nowMillis: Long): ProviderSession? {
            val due = onRefreshDue ?: return refresh(session)
            return due(session)
        }
    }

    private fun session(
        provider: ProviderId = ProviderId.JIOTV,
        token: String = "token-1",
        issuedAt: Long = 1_000,
    ) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("accessToken" to token)),
        issuedAtEpochMillis = issuedAt,
    )

    private fun playback(tag: String = "master") = NativePlayback(
        manifestUrl = "https://cdn.example.test/live/$tag.m3u8?token=synthetic-manifest".toHttpUrl(),
        protocol = PlaybackProtocol.HLS,
        headers = mapOf("Authorization" to "Bearer synthetic-header"),
    )

    private fun manager(repository: FakeRepository = FakeRepository()) =
        ProviderSessionManager(repository, Dispatchers.Unconfined)

    private suspend fun failureOf(block: suspend () -> ResolvedNativePlayback): PlaybackResolutionException {
        try {
            block()
        } catch (failure: PlaybackResolutionException) {
            return failure
        }
        throw AssertionError("expected PlaybackResolutionException")
    }

    @Test
    fun `renewal follows provider expiry and opaque-token fallbacks`() {
        val credentials = ProviderCredentials.of(
            mapOf(
                "refreshToken" to "synthetic",
                "deviceId" to "device",
                "lastTokenRefreshTime" to "1000",
                "ssoToken" to "opaque-sso",
                "lastSSOTokenRefreshTime" to "1000",
            ),
        )
        val active = session().copy(credentials = credentials, expiresAtEpochMillis = 4_000_000L)
        assertFalse(providerRenewalDue(active, 3_969_999L))
        assertTrue(providerRenewalDue(active, 3_970_000L))
        assertFalse(providerRenewalDue(active.copy(
            credentials = ProviderCredentials.of(credentials.asMap() - "deviceId"),
        ), 3_970_000L))
        assertFalse(providerRenewalDue(active.copy(expiresAtEpochMillis = null), 7_599_999L))
        assertTrue(providerRenewalDue(active.copy(expiresAtEpochMillis = null), 7_600_000L))
        val opaqueWithoutClock = active.copy(
            expiresAtEpochMillis = null,
            credentials = ProviderCredentials.of(mapOf("refreshToken" to "synthetic")),
        )
        assertFalse(providerRenewalDue(opaqueWithoutClock, 8_000_000L))
        assertFalse(providerRenewalDue(active.copy(provider = ProviderId.JIOTV_PLUS, expiresAtEpochMillis = null), 8_000_000L))
        val future = ProviderCredentials.of(mapOf("refreshToken" to "synthetic", "lastTokenRefreshTime" to "9000"))
        assertFalse(providerRenewalDue(opaqueWithoutClock.copy(credentials = future), 8_000_000L))
        // SSO fallback is independent of an access token that still has a full day left.
        val sso = active.copy(expiresAtEpochMillis = 172_800_000L,
            credentials = ProviderCredentials.of(credentials.asMap() + mapOf("deviceId" to "device", "uniqueId" to "unique")))
        assertFalse(providerRenewalDue(sso, 83_799_999L))
        assertTrue(providerRenewalDue(sso, 83_800_000L))
        val ssoJwt = "header." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            "{\"exp\":${(83_800_000L + 30L * 60L * 1000L) / 1000L}}".toByteArray(),
        ) + ".signature"
        val freshAccess = sso.copy(
            issuedAtEpochMillis = 83_800_000L,
            credentials = ProviderCredentials.of(sso.credentials.asMap() + ("ssoToken" to ssoJwt)),
        )
        assertTrue("SSO lead uses SSO expiry, not access issue time", jiotvSsoRenewalDue(freshAccess, 83_800_000L))
        assertFalse(providerRenewalDue(active.copy(provider = ProviderId.FASTWAY), 8_000_000L))
    }

    @Test
    fun `JioTV plus renews before resolve and a subsequent denial does not rotate twice`() = runBlocking {
        val manager = manager()
        val active = session(ProviderId.JIOTV_PLUS).copy(
            credentials = ProviderCredentials.of(mapOf("refreshToken" to "synthetic")),
            expiresAtEpochMillis = 10_000_000L,
        )
        val rotated = active.copy(issuedAtEpochMillis = 7_000_000L, expiresAtEpochMillis = 17_000_000L)
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(ProviderId.JIOTV_PLUS, onResolve = { _, _ ->
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }, onRefresh = { rotated })
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { 7_600_000L })
        val revision = manager.activeProviderSession()!!.revision
        val failure = failureOf { resolver.resolve(ProviderId.JIOTV_PLUS, revision, "channel") }
        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(listOf(active), source.refreshCalls)
        assertEquals(listOf(rotated), source.resolveCalls)
    }

    @Test
    fun `due preview or media refresh still cannot rotate the account token`() = runBlocking {
        val manager = manager()
        val now = 1_990_000L
        val active = session().copy(
            credentials = ProviderCredentials.of(mapOf("refreshToken" to "synthetic", "deviceId" to "device")),
            expiresAtEpochMillis = 2_000_000L,
        )
        assertTrue(providerAccessRenewalDue(active, now))
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() })
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { now })
        resolver.resolve(ProviderId.JIOTV, manager.activeProviderSession()!!.revision, "channel", allowAuthRefresh = false)
        assertEquals(0, source.refreshCount)
        assertEquals(listOf(active), source.resolveCalls)
    }

    @Test
    fun `a confirmed access denial after SSO renewal can recover access once`() = runBlocking {
        checkSsoOnlyAccessRecovery(accessAccepted = true)
    }

    @Test
    fun `an access denial after the SSO and access rotations does not refresh again`() = runBlocking {
        checkSsoOnlyAccessRecovery(accessAccepted = false)
    }

    private suspend fun checkSsoOnlyAccessRecovery(accessAccepted: Boolean) {
        val manager = manager()
        val now = 100_000_000L
        val active = session().copy(credentials = ProviderCredentials.of(mapOf(
            "accessToken" to "synthetic-old-access",
            "refreshToken" to "synthetic-refresh",
            "ssoToken" to "synthetic-old-sso",
            "uniqueId" to "unique",
            "deviceId" to "device",
            "lastTokenRefreshTime" to "99000",
            "lastSSOTokenRefreshTime" to "1000",
        )))
        assertFalse(providerAccessRenewalDue(active, now))
        assertTrue(jiotvSsoRenewalDue(active, now))
        val sso = active.copy(credentials = ProviderCredentials.of(active.credentials.asMap() + ("ssoToken" to "synthetic-new-sso")))
        val access = sso.copy(credentials = ProviderCredentials.of(sso.credentials.asMap() + ("accessToken" to "synthetic-new-access")))
        manager.storeSession(active, makeActive = true)
        val dueCalls = mutableListOf<ProviderSession>()
        var ssoRevision: Long? = null
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { session, _ ->
                if (session == access && accessAccepted) playback()
                else throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
            },
            onRefresh = { refreshedFrom ->
                if (refreshedFrom == sso) ssoRevision = manager.activeProviderSession()!!.revision
                access
            },
            onRefreshDue = { session -> dueCalls += session; sso },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { now })
        val revision = manager.activeProviderSession()!!.revision
        if (accessAccepted) {
            val result = resolver.resolve(ProviderId.JIOTV, revision, "channel")
            assertTrue(result.authRefreshAttempted)
            assertEquals(manager.activeProviderSession()!!.revision, result.revision)
        } else {
            val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel") }
            assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
            assertEquals(manager.activeProviderSession()!!.revision, failure.producingRevision)
            assertTrue(failure.authRefreshAttempted)
        }
        assertEquals(listOf(active), dueCalls)
        assertEquals(listOf(sso), source.refreshCalls)
        assertEquals(listOf(sso, access), source.resolveCalls)
        val finalRevision = manager.activeProviderSession()!!.revision
        assertNotNull(ssoRevision)
        assertEquals(finalRevision, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
        assertEquals(finalRevision, resolver.committedRefreshRevision(ProviderId.JIOTV, ssoRevision!!))

        // A foreign same-provider login breaks the exact ancestry, even if lookup starts at either
        // retained edge and the session still otherwise looks like a valid provider session.
        manager.storeSession(session(token = "foreign"), makeActive = true)
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, ssoRevision!!))
    }

    @Test
    fun `failed access refresh after SSO renewal is attributed to its committed revision`() = runBlocking {
        val manager = manager()
        val now = 100_000_000L
        val active = session().copy(credentials = ProviderCredentials.of(mapOf(
            "accessToken" to "synthetic-access",
            "refreshToken" to "synthetic-refresh",
            "ssoToken" to "synthetic-sso",
            "uniqueId" to "unique",
            "deviceId" to "device",
            "lastTokenRefreshTime" to "99000",
            "lastSSOTokenRefreshTime" to "1000",
        )))
        val sso = active.copy(credentials = ProviderCredentials.of(active.credentials.asMap() + ("ssoToken" to "synthetic-new-sso")))
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE) },
            onRefreshDue = { sso },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { now })
        val initialRevision = manager.activeProviderSession()!!.revision

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, initialRevision, "channel") }

        val committed = manager.activeProviderSession()!!
        assertEquals(sso, committed.session)
        assertTrue(committed.revision > initialRevision)
        assertEquals(committed.revision, failure.producingRevision)
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertTrue(failure.authRefreshAttempted)
        assertEquals(listOf(sso), source.refreshCalls)
        assertEquals(listOf(sso), source.resolveCalls)
    }

    @Test
    fun `a failed access refresh is not attributed after a foreign session replaces SSO`() = runBlocking {
        val manager = manager()
        val now = 100_000_000L
        val active = session().copy(credentials = ProviderCredentials.of(mapOf(
            "accessToken" to "synthetic-access",
            "refreshToken" to "synthetic-refresh",
            "ssoToken" to "synthetic-sso",
            "uniqueId" to "unique",
            "deviceId" to "device",
            "lastTokenRefreshTime" to "99000",
            "lastSSOTokenRefreshTime" to "1000",
        )))
        val sso = active.copy(credentials = ProviderCredentials.of(active.credentials.asMap() + ("ssoToken" to "synthetic-new-sso")))
        val foreign = session(token = "synthetic-foreign", issuedAt = now)
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = {
                manager.storeSession(foreign, makeActive = true)
                throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            },
            onRefreshDue = { sso },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { now })
        val initialRevision = manager.activeProviderSession()!!.revision

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, initialRevision, "channel") }

        assertEquals(foreign, manager.activeProviderSession()?.session)
        assertNull(failure.producingRevision)
        assertTrue(failure.authRefreshAttempted)
        assertEquals(1, source.resolveCount)
    }

    @Test
    fun `a rejected proactive refresh falls back to a still valid active session exactly once`() = runBlocking {
        val manager = manager()
        val now = 1_990_000L
        val active = session().copy(
            credentials = ProviderCredentials.of(mapOf("refreshToken" to "synthetic", "deviceId" to "device")),
            expiresAtEpochMillis = now + 10_000L,
        )
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() })
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { now })

        val result = resolver.resolve(ProviderId.JIOTV, manager.activeProviderSession()!!.revision, "channel")

        assertEquals(1, source.refreshCount)
        assertEquals(1, source.resolveCount)
        assertEquals(listOf(active), source.resolveCalls)
        assertEquals(active, manager.activeProviderSession()?.session)
        assertTrue(result.authRefreshAttempted)
    }

    @Test
    fun `a transient proactive failure can still use a valid token without retrying renewal`() = runBlocking {
        val manager = manager()
        val active = session().copy(
            credentials = ProviderCredentials.of(mapOf("refreshToken" to "synthetic", "deviceId" to "device")),
            expiresAtEpochMillis = 2_000_000L,
        )
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() }, onRefresh = { error("synthetic transport") })
        val resolver = NativePlaybackResolver(manager, listOf(source), nowMillis = { 1_990_000L })
        val revision = manager.activeProviderSession()!!.revision
        val result = resolver.resolve(ProviderId.JIOTV, revision, "channel")
        assertEquals(1, source.refreshCount)
        assertEquals(listOf(active), source.resolveCalls)
        assertEquals(revision, result.revision)
        assertTrue(result.authRefreshAttempted)
    }

    @Test
    fun `supports only providers with a compiled source`() {
        val resolver = NativePlaybackResolver(
            manager(),
            listOf(FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() })),
        )

        assertTrue(resolver.supports(ProviderId.JIOTV))
        assertFalse(resolver.supports(ProviderId.FASTWAY))
        assertFalse(resolver.supports(null))
    }

    @Test
    fun `an unsupported provider is rejected before touching the manager or source`() = runBlocking {
        val source = FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() })
        val resolver = NativePlaybackResolver(manager(), listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.FASTWAY, 0, "channel-1") }

        assertEquals(PlaybackFailure.UNSUPPORTED, failure.reason)
        assertEquals(0, source.resolveCount)
    }

    @Test
    fun `resolves from the exact active session and returns its result`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val active = session()
        manager.storeSession(active, makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { received, channelId ->
                assertEquals(active, received)
                assertEquals("channel-7", channelId)
                playback()
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val revision = manager.state.value.revision
        val result = resolver.resolve(ProviderId.JIOTV, revision, "channel-7")

        assertEquals(playback(), result.playback)
        assertEquals(revision, result.revision)
        assertEquals(listOf(active), source.resolveCalls)
        assertEquals(0, source.refreshCount)
    }

    @Test
    fun `a stale revision is rejected without provider work even after A to B to A`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY), makeActive = false)
        val jioRevision = manager.state.value.revision
        val source = FakeSource(ProviderId.JIOTV, onResolve = { _, _ -> playback() })
        val resolver = NativePlaybackResolver(manager, listOf(source))

        manager.switchActive(ProviderId.FASTWAY)
        manager.switchActive(ProviderId.JIOTV)
        assertNotEquals(jioRevision, manager.state.value.revision)

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, jioRevision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(0, source.resolveCount)
    }

    @Test
    fun `a result is discarded when the session changes while resolving`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ ->
                entered.complete(Unit)
                release.await()
                playback()
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val outcome = async(Dispatchers.Default) {
            failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }
        }
        entered.await()
        manager.storeSession(session(token = "reauthenticated", issuedAt = 2_000), makeActive = true)
        release.complete(Unit)

        val failure = outcome.await()
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(1, source.resolveCount)
    }

    @Test
    fun `a result is discarded when the provider switches while resolving`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val revision = manager.state.value.revision
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ ->
                entered.complete(Unit)
                release.await()
                playback()
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val outcome = async(Dispatchers.Default) {
            failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }
        }
        entered.await()
        manager.switchActive(ProviderId.FASTWAY)
        release.complete(Unit)

        val failure = outcome.await()
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(1, source.resolveCount)
    }

    @Test
    fun `an unavailable resolve is not retried`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE) },
            onRefresh = { session(token = "would-not-help", issuedAt = 2_000) },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(1, source.resolveCount)
        assertEquals(0, source.refreshCount)
    }

    @Test
    fun `one unauthorized result is retried with the refreshed session`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback("refreshed")
            },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val result = resolver.resolve(ProviderId.JIOTV, revision, "channel-1")

        assertEquals(playback("refreshed"), result.playback)
        assertTrue(result.authRefreshAttempted)
        assertTrue(result.revision > revision)
        assertEquals(manager.state.value.revision, result.revision)
        assertEquals(2, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(listOf(initial, refreshed), source.resolveCalls)
        assertEquals(listOf(initial), source.refreshCalls)
        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
        assertTrue(manager.state.value.revision > revision)
    }

    @Test
    fun `no refresh flow keeps the session present and returns sanitized unauthorized`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val writesAfterLogin = repository.writes
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(revision, manager.state.value.revision)
        assertEquals(writesAfterLogin, repository.writes)
    }

    @Test
    fun `a refresh that returns the same session does not replay the resolve`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { initial },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(revision, manager.state.value.revision)
    }

    @Test
    fun `a refresh that changes provider is rejected without replacing the session`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { session(ProviderId.FASTWAY, token = "wrong-provider") },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `a second denial after the refresh is not retried again`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(2, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `a denied retry after the allowed refresh reports the refreshed generation`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertNotNull(failure.producingRevision)
        assertTrue(failure.producingRevision!! > revision)
        assertEquals(manager.state.value.revision, failure.producingRevision)
        assertEquals(2, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals("playback resolution failed: UNAUTHORIZED", failure.message)
    }

    @Test
    fun `media URL renewal does not refresh login even if the provider denies the request`() = runBlocking {
        val manager = manager()
        val active = session(ProviderId.JIOTV_PLUS)
        manager.storeSession(active, makeActive = true)
        val revision = manager.state.value.revision
        val source = FakeSource(
            provider = ProviderId.JIOTV_PLUS,
            onResolve = { received, channelId ->
                assertEquals(active, received)
                assertEquals("channel-7", channelId)
                throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))
        val failure = failureOf {
            resolver.resolve(ProviderId.JIOTV_PLUS, revision, "channel-7", allowAuthRefresh = false)
        }
        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(revision, failure.producingRevision)
        assertEquals(1, source.resolveCount)
        assertEquals(0, source.refreshCount)
        assertEquals(revision, manager.state.value.revision)
    }

    @Test
    fun `a preview's first resolution cannot rotate the active session`() = runBlocking {
        val manager = manager()
        val active = session()
        manager.storeSession(active, makeActive = true)
        val revision = manager.state.value.revision
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
        )
        val preview = ResolverNativeLiveTuneSource(
            manager, NativePlaybackResolver(manager, listOf(source)), allowsAuthRefresh = false,
        )

        val failure = runCatching {
            preview.resolve(ProviderId.JIOTV, revision, "channel-1", recoverAuth = false)
        }.exceptionOrNull() as? PlaybackResolutionException

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure?.reason)
        assertEquals(1, source.resolveCount)
        assertEquals(0, source.refreshCount)
        assertEquals(revision, manager.state.value.revision)
    }

    @Test
    fun `a failed media recovery reports the refreshed generation`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf {
            resolver.resolve(
                provider = ProviderId.JIOTV,
                revision = revision,
                channelId = "channel-1",
                recoverAuth = true,
            )
        }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(manager.state.value.revision, failure.producingRevision)
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `a failure is not attributed to a generation that already moved on`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ ->
                // A new login commits while the provider request is in flight, then the request
                // fails. That failure belongs to the superseded screen, not the live generation.
                manager.storeSession(session(token = "reauthenticated", issuedAt = 2_000), makeActive = true)
                throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertNull(failure.producingRevision)
        assertEquals(1, source.resolveCount)
        assertEquals(0, source.refreshCount)
    }

    @Test
    fun `a media denial retries after refreshing before it resolves anything`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw AssertionError("recoverAuth must not replay denied credentials")
                playback("recovered")
            },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val result = resolver.resolve(
            provider = ProviderId.JIOTV,
            revision = manager.state.value.revision,
            channelId = "channel-1",
            recoverAuth = true,
        )

        assertEquals(playback("recovered"), result.playback)
        assertEquals(manager.state.value.revision, result.revision)
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(listOf(refreshed), source.resolveCalls)
    }

    @Test
    fun `a media denial without a refresh flow is unauthorized and keeps the session`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> playback() },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf {
            resolver.resolve(
                provider = ProviderId.JIOTV,
                revision = manager.state.value.revision,
                channelId = "channel-1",
                recoverAuth = true,
            )
        }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(0, source.resolveCount)
        assertEquals(1, source.refreshCount)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `concurrent denials rotate once and both reuse the refreshed session`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val arrivals = AtomicInteger()
        val bothFailed = CompletableDeferred<Unit>()
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) {
                    if (arrivals.incrementAndGet() == 2) bothFailed.complete(Unit)
                    bothFailed.await()
                    throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                }
                playback()
            },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val first = async(Dispatchers.Default) { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }
        val second = async(Dispatchers.Default) { resolver.resolve(ProviderId.JIOTV, revision, "channel-2") }

        val firstResult = first.await()
        val secondResult = second.await()
        assertEquals(playback(), firstResult.playback)
        assertEquals(playback(), secondResult.playback)
        assertEquals(manager.state.value.revision, firstResult.revision)
        assertEquals(manager.state.value.revision, secondResult.revision)
        assertEquals("one rotation must serve both replays", 1, source.refreshCount)
        assertEquals(4, source.resolveCount)
        assertEquals(listOf(initial, initial), source.resolveCalls.take(2))
        assertEquals(listOf(refreshed, refreshed), source.resolveCalls.drop(2))
        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `an external reauthentication during refresh is rejected instead of retuned`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val reauthenticated = session(token = "reauthenticated", issuedAt = 3_000)
        val staleRefresh = session(token = "stale-refresh", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback("reauthenticated")
            },
            onRefresh = {
                // Simulate a live login committing while the provider refresh is in flight.
                manager.storeSession(reauthenticated, makeActive = true)
                staleRefresh
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(reauthenticated, manager.session(ProviderId.JIOTV))
        assertNotEquals(staleRefresh, manager.session(ProviderId.JIOTV))
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `an A to B to A return during refresh is rejected instead of retuned`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val revision = manager.state.value.revision
        val refreshed = session(token = "refresh-that-must-not-land", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback()
            },
            onRefresh = {
                // A -> B -> A keeps the same credentials but a new active generation.
                manager.switchActive(ProviderId.FASTWAY)
                manager.switchActive(ProviderId.JIOTV)
                refreshed
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `a provider switch during refresh is superseded and the old session is untouched`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val revision = manager.state.value.revision
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback()
            },
            onRefresh = {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
                session(token = "refresh-that-must-not-land", issuedAt = 2_000)
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val outcome = async(Dispatchers.Default) {
            failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }
        }
        refreshEntered.await()
        manager.switchActive(ProviderId.FASTWAY)
        releaseRefresh.complete(Unit)

        val failure = outcome.await()
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(ProviderId.FASTWAY, manager.activeProvider())
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `provider cancellation is preserved`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw CancellationException("synthetic cancellation") },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        try {
            resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1")
            throw AssertionError("expected CancellationException")
        } catch (cancelled: CancellationException) {
            assertEquals("synthetic cancellation", cancelled.message)
        }
    }

    @Test
    fun `refresh cancellation is preserved`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { throw CancellationException("refresh cancelled") },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        try {
            resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1")
            throw AssertionError("expected CancellationException")
        } catch (cancelled: CancellationException) {
            assertEquals("refresh cancelled", cancelled.message)
        }
    }

    @Test
    fun `a cancelled retry still exposes the exact revision its refresh committed`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val retryEntered = CompletableDeferred<Unit>()
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == refreshed) {
                    retryEntered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
                throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
            },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val tune = launch(Dispatchers.Default) {
            resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        }
        retryEntered.await()
        val committed = manager.state.value.revision
        assertTrue(committed > revision)
        // The tune is cancelled after the compare-and-replace but before the retry returns.
        tune.cancelAndJoin()

        assertEquals(committed, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
        assertEquals(committed, manager.state.value.revision)
    }

    @Test
    fun `a later refused refresh keeps the previous committed receipt`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val rotated = session(token = "rotated", issuedAt = 2_000)
        val second = session(token = "rotated-again", issuedAt = 3_000)
        var denyRotated = false
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial || (denyRotated && received == rotated)) {
                    throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                }
                playback("refreshed")
            },
            onRefresh = { received -> if (received == initial) rotated else second },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        // First tune: R1 is denied, the resolver commits its one refresh, and the retry succeeds.
        val first = resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        val committed = first.revision
        assertTrue(committed > revision)
        assertEquals(committed, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))

        // A later tune at R2 is denied, but its replacement cannot be persisted.
        denyRotated = true
        repository.failWrite = SessionWriteFailure.IO_ERROR
        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, committed, "channel-1") }

        // The provider accepted the rotation but the local compare-and-replace persisted nothing:
        // that is a retryable availability failure, not a credential denial, and the unsaved
        // credentials are never replayed.
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(listOf(initial, rotated, rotated), source.resolveCalls)
        assertEquals(rotated, manager.session(ProviderId.JIOTV))
        assertEquals(committed, manager.state.value.revision)
        // The refused write must not erase the earlier receipt: a tune still pinned to R1 can still
        // recognise R2 as the refresh this resolver committed.
        assertEquals(committed, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
        // The refused refresh itself is not recorded as committed.
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, committed))
    }

    @Test
    fun `a committed refresh is published only after its compare-and-replace is recorded`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback("refreshed")
            },
            onRefresh = {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
                refreshed
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val tune = async(Dispatchers.Default) {
            resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        }
        refreshEntered.await()

        // Runs until it blocks on the provider's publication barrier, which the in-flight refresh
        // holds across its compare-and-replace and recording.
        val read = async(Dispatchers.Unconfined) {
            resolver.committedRefreshRevision(ProviderId.JIOTV, revision)
        }
        assertFalse("a provisional revision must never be readable", read.isCompleted)

        releaseRefresh.complete(Unit)
        val resolved = tune.await()
        assertEquals(resolved.revision, read.await())
        assertEquals(manager.state.value.revision, resolved.revision)
    }

    @Test
    fun `an external reauthentication to the same session is not exposed as a committed refresh`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback("refreshed")
            },
            onRefresh = {
                // An external same-provider reauthentication commits exactly the credentials this
                // refresh is also about to produce, while our compare-and-replace is pending.
                manager.storeSession(refreshed, makeActive = true)
                refreshed
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
        assertTrue(manager.state.value.revision > revision)
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
    }

    @Test
    fun `an external reauthentication after a committed refresh is rejected`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                playback("refreshed")
            },
            onRefresh = { refreshed },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val resolved = resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        assertEquals(resolved.revision, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))

        // A later login, even for the same provider, belongs to another screen generation.
        manager.storeSession(session(token = "reauthenticated", issuedAt = 3_000), makeActive = true)

        assertTrue(manager.state.value.revision > resolved.revision)
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
    }

    @Test
    fun `an external reauthentication is never exposed as a committed refresh`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val revision = manager.state.value.revision
        val reauthenticated = session(token = "reauthenticated", issuedAt = 3_000)
        val source = FakeSource(
            provider = ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = {
                // A live login commits while the provider refresh is in flight, so the resolver's
                // compare-and-replace must lose and leave no record behind.
                manager.storeSession(reauthenticated, makeActive = true)
                session(token = "refresh-that-must-not-land", issuedAt = 2_000)
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertTrue(manager.state.value.revision > revision)
        assertNull(resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
    }

    @Test
    fun `an unexpected provider exception is sanitized`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(), makeActive = true)
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ ->
                throw IllegalStateException("https://cdn.example.test/?token=must-not-leak")
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, manager.state.value.revision, "channel-1") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertFalse(failure.message.orEmpty().contains("must-not-leak"))
        assertFalse(failure.message.orEmpty().contains("cdn.example.test"))
        assertNull(failure.cause)
    }

    @Test
    fun `compare and replace persists only for the exact active session`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val writesAfterLogin = repository.writes
        val replacement = session(token = "rotated", issuedAt = 2_000)

        assertNull(
            manager.replaceActiveSessionIfCurrent(
                ProviderId.JIOTV,
                revision - 1,
                initial,
                replacement,
            ),
        )
        assertNull(
            manager.replaceActiveSessionIfCurrent(
                ProviderId.JIOTV,
                revision,
                session(token = "not-the-stored-session"),
                replacement,
            ),
        )
        assertEquals(writesAfterLogin, repository.writes)
        assertEquals(initial, manager.session(ProviderId.JIOTV))

        val state = manager.replaceActiveSessionIfCurrent(ProviderId.JIOTV, revision, initial, replacement)

        assertNotNull(state)
        assertTrue(state!!.revision > revision)
        assertEquals(replacement, manager.session(ProviderId.JIOTV))
        assertEquals(replacement, repository.stored?.sessions?.get(ProviderId.JIOTV))
    }

    @Test
    fun `a refused refresh write leaves the previous session and revision intact`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision

        repository.failWrite = SessionWriteFailure.IO_ERROR
        val state = manager.replaceActiveSessionIfCurrent(
            ProviderId.JIOTV,
            revision,
            initial,
            session(token = "rotated", issuedAt = 2_000),
        )

        assertNull(state)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(revision, manager.state.value.revision)
        assertEquals(initial, repository.stored?.sessions?.get(ProviderId.JIOTV))
    }

    @Test
    fun `a local refresh write refusal is unavailable and keeps the session`() = runBlocking {
        val repository = FakeRepository()
        val manager = manager(repository)
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        repository.failWrite = SessionWriteFailure.IO_ERROR
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { session(token = "rotated", issuedAt = 2_000) },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        // The provider accepted the rotation but the local compare-and-replace wrote nothing, so
        // the denied credentials were not the problem: this is a retryable availability failure.
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(revision, manager.state.value.revision)
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `an unexpected refresh exception is reported as unavailable`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = { throw IllegalStateException("synthetic refresh transport failure") },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val failure = failureOf { resolver.resolve(ProviderId.JIOTV, revision, "channel-1") }

        // A transport/parse failure is not a confirmed credential rejection.
        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertFalse(failure.message.orEmpty().contains("synthetic"))
        assertEquals(initial, manager.session(ProviderId.JIOTV))
        assertEquals(revision, manager.state.value.revision)
        assertEquals(1, source.resolveCount)
    }

    @Test
    fun `a cancelled tune still persists the refresh it already requested`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { _, _ -> throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED) },
            onRefresh = {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
                refreshed
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val tune = async(Dispatchers.Default) {
            resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        }
        refreshEntered.await()

        // The tune is superseded while the provider is rotating its single-use refresh token. The
        // response the provider has already issued must still be committed and recorded, or the
        // stored session keeps a token the server retired.
        tune.cancel()
        releaseRefresh.complete(Unit)
        tune.cancelAndJoin()

        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
        val committed = manager.state.value.revision
        assertTrue(committed > revision)
        assertEquals(committed, resolver.committedRefreshRevision(ProviderId.JIOTV, revision))
        assertEquals(1, source.resolveCount)
        assertEquals(1, source.refreshCount)
    }

    @Test
    fun `cancellation before a queued refresh starts leaves the provider untouched`() = runBlocking {
        val manager = manager()
        val initial = session()
        manager.storeSession(initial, makeActive = true)
        val revision = manager.state.value.revision
        val refreshed = session(token = "rotated", issuedAt = 2_000)
        val arrivals = AtomicInteger()
        val secondDenied = CompletableDeferred<Unit>()
        val firstRefreshEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val source = FakeSource(
            ProviderId.JIOTV,
            onResolve = { received, _ ->
                if (received == initial) {
                    if (arrivals.incrementAndGet() == 2) secondDenied.complete(Unit)
                    throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
                }
                playback("refreshed")
            },
            onRefresh = {
                firstRefreshEntered.complete(Unit)
                releaseFirst.await()
                refreshed
            },
        )
        val resolver = NativePlaybackResolver(manager, listOf(source))

        val first = async(Dispatchers.Default) {
            resolver.resolve(ProviderId.JIOTV, revision, "channel-1")
        }
        firstRefreshEntered.await()
        val second = async(Dispatchers.Default) {
            resolver.resolve(ProviderId.JIOTV, revision, "channel-2")
        }
        secondDenied.await()

        // The second tune is cancelled while it waits for the provider's rotation gate. It must be
        // dropped before starting a refresh of its own.
        second.cancelAndJoin()

        releaseFirst.complete(Unit)
        first.await()

        assertEquals(1, source.refreshCount)
        assertEquals(refreshed, manager.session(ProviderId.JIOTV))
    }
}
