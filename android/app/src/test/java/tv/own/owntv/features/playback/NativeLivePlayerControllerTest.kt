package tv.own.owntv.features.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionState
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * The tune lifecycle is the part of the player that can go stale: a slow provider answer, a
 * provider switch, an allowed credential refresh, and the single media 401/403 recovery. These
 * tests drive it with an immediate fake engine and a controllable fake source, with no device,
 * network or Android player.
 */
class NativeLivePlayerControllerTest {

    private class FakeTuneSource(
        private val initialProvider: ProviderId = ProviderId.JIOTV,
        initialRevision: Long = 1,
        override val allowsAuthRefresh: Boolean = true,
    ) : NativeLiveTuneSource {
        override val sessions = MutableStateFlow(
            ProviderSessionState(activeProvider = initialProvider, revision = initialRevision),
        )

        var gate: CompletableDeferred<Unit>? = null
        var resultRevision: (() -> Long)? = null
        var revisionAfterResolve: Long? = null
        var authRefreshAttempted = false
        var makePlayback: (String) -> NativePlayback = { id ->
            playback(id).copy(renewMediaUrlOnDenial = initialProvider == ProviderId.JIOTV_PLUS)
        }
        var failure: (() -> PlaybackResolutionException?)? = null
        var sessionGate: CompletableDeferred<Unit>? = null
        var gateSessionFrom: Int = Int.MAX_VALUE
        /** Runs after a session read has snapshotted the live state, before its value is returned. */
        var afterSessionRead: ((call: Int) -> Unit)? = null
        var resolveHook: (suspend (String) -> Unit)? = null
        var committedGate: CompletableDeferred<Unit>? = null
        var committedEntered: CompletableDeferred<Unit>? = null
        private var sessionCalls = 0
        private val committedRefreshes = mutableMapOf<Long, Long>()
        val sessionCallCount: Int get() = sessionCalls
        val calls = mutableListOf<ResolveCall>()

        data class ResolveCall(
            val provider: ProviderId,
            val revision: Long,
            val channelId: String,
            val recoverAuth: Boolean,
            val renewMediaUrl: Boolean,
        )

        override fun supports(provider: ProviderId?): Boolean = provider == initialProvider

        override suspend fun currentSession(): NativeLiveSession? {
            sessionCalls++
            if (sessionCalls >= gateSessionFrom) sessionGate?.await()
            val state = sessions.value
            afterSessionRead?.invoke(sessionCalls)
            val provider = state.activeProvider ?: return null
            return NativeLiveSession(provider, state.revision)
        }

        override suspend fun resolve(
            provider: ProviderId,
            revision: Long,
            channelId: String,
            recoverAuth: Boolean,
            renewMediaUrl: Boolean,
        ): NativeLiveResolution {
            calls += ResolveCall(provider, revision, channelId, recoverAuth, renewMediaUrl)
            resolveHook?.invoke(channelId)
            if (channelId == "ch-1") gate?.await()
            revisionAfterResolve?.let { next ->
                sessions.value = sessions.value.copy(revision = next)
            }
            failure?.invoke()?.let { throw it }
            val produced = resultRevision?.invoke() ?: sessions.value.revision
            return NativeLiveResolution(makePlayback(channelId), produced, authRefreshAttempted)
        }

        /** Simulates the resolver committing its own credential refresh from [from] to [to]. */
        fun commitOwnRefresh(from: Long, to: Long) {
            committedRefreshes[from] = to
            sessions.value = sessions.value.copy(revision = to)
        }

        override suspend fun committedRefreshRevision(
            provider: ProviderId,
            failedRevision: Long,
        ): Long? {
            committedEntered?.complete(Unit)
            // Model a read that has already passed its cancellation checks and must still be
            // re-checked by the caller once it returns.
            committedGate?.let { withContext(NonCancellable) { it.await() } }
            if (sessions.value.activeProvider != provider) return null
            val committed = committedRefreshes[failedRevision] ?: return null
            return committed.takeIf { sessions.value.revision == it }
        }
    }

    private class FakeEngine : NativePlayerEngine {
        val events = mutableListOf<String>()
        var prepareCount = 0
        var releaseCount = 0
        var prepared: String? = null
        var failOnPrepare: NativePlayerEvent.Failed? = null
        var failEveryPrepare = false
        /** When set, prepare leaves Ready for an explicit [emit], modelling async readiness. */
        var deferReady = false
        /** Models the player's actual play/pause state, not just the panel's phase. */
        var playing = false
        var pauseCount = 0
        private var sink: ((NativePlayerEvent) -> Unit)? = null

        /** Delivers an asynchronous engine event, like a media/DRM failure after prepare. */
        fun emit(event: NativePlayerEvent) {
            sink?.invoke(event)
        }

        var renewManifest: (suspend () -> NativePlayback?)? = null
        override fun prepareRollingDash(playback: NativePlayback, renew: suspend () -> NativePlayback?, onEvent: (NativePlayerEvent) -> Unit) {
            renewManifest = renew
            prepare(playback, onEvent)
        }

        override fun prepare(playback: NativePlayback, onEvent: (NativePlayerEvent) -> Unit) {
            prepareCount++
            sink = onEvent
            prepared = playback.manifestUrl.toString()
            events += "prepare:${playback.manifestUrl.pathSegments.last()}"
            // prepare starts the player unconditionally, before the controller can correct it.
            playing = true
            // One-shot: consume the failure before emitting, so a recovery prepare that runs
            // synchronously from the event does not also see it.
            val failure = failOnPrepare
            failOnPrepare = null
            if (failure != null || failEveryPrepare) {
                onEvent(failure ?: NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 401))
            } else if (!deferReady) {
                onEvent(NativePlayerEvent.Ready)
            }
        }

        override fun clear() {
            events += "clear"
            prepared = null
            sink = null
            playing = false
        }

        override fun play() {
            playing = true
        }

        override fun pause() {
            pauseCount++
            playing = false
        }

        override fun release() {
            releaseCount++
            events += "release"
            prepared = null
            sink = null
            playing = false
        }
    }

    private companion object {
        /** Bounds a fake receipt-lookup handshake so a missing transition fails, not hangs. */
        const val RECEIPT_LOOKUP_TIMEOUT_MS = 5_000L

        fun playback(channelId: String) = NativePlayback(
            manifestUrl = "https://media.example.test/live/$channelId.m3u8".toHttpUrl(),
            protocol = PlaybackProtocol.HLS,
        )

        val channels = listOf(
            NativeLiveChannel("ch-1", "Channel One"),
            NativeLiveChannel("ch-2", "Channel Two"),
            NativeLiveChannel("ch-3", "Channel Three"),
        )
    }

    private fun controller(
        source: FakeTuneSource,
        engine: FakeEngine,
    ): NativeLivePlayerController = NativeLivePlayerController(
        tunes = source,
        engine = engine,
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    /** Fails with the transition it was waiting for instead of blocking the whole test run. */
    private suspend fun awaitReceiptLookup(reached: CompletableDeferred<Unit>, transition: String) {
        assertNotNull(
            "timed out waiting for $transition",
            withTimeoutOrNull(RECEIPT_LOOKUP_TIMEOUT_MS) { reached.await() },
        )
    }

    @Test
    fun `same authorized tune holds its prepare and a different channel reuses only the player`() {
        val source = FakeTuneSource()
        val engine = FakeEngine().apply { deferReady = true }
        val c = controller(source, engine)
        c.open(ProviderId.JIOTV, channels.take(1), "ch-1")
        assertTrue(c.tuneOnOpenPlayer(ProviderId.JIOTV, channels[0]))
        engine.emit(NativePlayerEvent.Ready)
        assertTrue(c.tuneOnOpenPlayer(ProviderId.JIOTV, channels[0]))
        assertEquals(1, engine.prepareCount)
        assertFalse(c.tuneOnOpenPlayer(ProviderId.JIOTV_PLUS, channels[1]))
        assertTrue(c.tuneOnOpenPlayer(ProviderId.JIOTV, channels[1]))
        assertEquals(listOf("ch-1", "ch-2"), source.calls.map { it.channelId })
        assertEquals(listOf("clear", "prepare:ch-1.m3u8", "clear", "prepare:ch-2.m3u8"), engine.events)
        c.close()
        assertFalse(c.tuneOnOpenPlayer(ProviderId.JIOTV, channels[0]))
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a foreign session revision cannot reuse the previous open player`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val c = controller(source, engine)
        c.open(ProviderId.JIOTV, channels.take(1), "ch-1")
        source.sessions.value = source.sessions.value.copy(revision = 2)
        assertFalse(c.tuneOnOpenPlayer(ProviderId.JIOTV, channels[1]))
        assertEquals(1, engine.prepareCount)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `opening a channel resolves it and a next move clears the old media first`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals("ch-1", controller.state.value?.channel?.id)
        assertEquals("open clears once before resolving/preparing", 1, engine.events.count { it == "clear" })
        val firstPrepare = engine.events.indexOf("prepare:ch-1.m3u8")
        assertTrue(firstPrepare >= 0)

        controller.next()

        val secondPrepare = engine.events.indexOf("prepare:ch-2.m3u8")
        assertTrue(secondPrepare > firstPrepare)
        // Every retune clears the old stream before the provider answer is applied.
        assertTrue(engine.events.subList(firstPrepare, secondPrepare).contains("clear"))
        assertEquals("ch-2", controller.state.value?.channel?.id)
    }

    @Test
    fun `previous wraps through the active channel list`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.previous()

        assertEquals("ch-3", controller.state.value?.channel?.id)
    }

    @Test
    fun `a cancelled slow resolution is never applied over the newer tune`() = runBlocking {
        val source = FakeTuneSource().apply { gate = CompletableDeferred() }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)
        assertEquals(0, engine.prepareCount)

        controller.next()
        assertEquals("ch-2", controller.state.value?.channel?.id)
        assertEquals(1, engine.prepareCount)

        source.gate?.complete(Unit)
        // The first coroutine was cancelled at the gate, so its late answer cannot prepare ch-1.
        assertEquals(1, engine.prepareCount)
        assertEquals("ch-2", controller.state.value?.channel?.id)
    }

    @Test
    fun `a tune cancelled after its own refresh continues on that exact revision`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                // The resolver committed R -> R+1 but its retry never returns.
                source.commitOwnRefresh(from = 1, to = 2)
                CompletableDeferred<Unit>().await()
            }
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)

        controller.next()

        assertFalse(controller.closed.value)
        assertEquals("ch-2", controller.state.value?.channel?.id)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(2L, source.calls.last().revision)
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `background keeps a tune whose own refresh commits after cancellation`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        val commit = CompletableDeferred<Unit>()
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                // Model the non-cancellable commit that lands after the tune was backgrounded.
                withContext(NonCancellable) {
                    commit.await()
                    source.commitOwnRefresh(from = 1, to = 2)
                }
            }
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.onBackground()
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)

        commit.complete(Unit)
        assertFalse(controller.closed.value)
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)

        source.resolveHook = null
        controller.onForeground()

        assertFalse(controller.closed.value)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals("ch-1", controller.state.value?.channel?.id)
        assertEquals(2L, source.calls.last().revision)
    }

    @Test
    fun `backgrounding after a skipped revision dismisses without another emission`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1).apply { gate = CompletableDeferred() }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)
        assertEquals(0, engine.prepareCount)

        // A same-provider reauthentication lands while the tune is still resolving. The observer
        // drops that emission while tuning is true, and StateFlow never repeats it.
        source.sessions.value = source.sessions.value.copy(revision = 2)

        // Backgrounding cancels the tune before its apply compares revisions. No further session
        // emission arrives, so only onBackground itself can notice the skipped generation.
        controller.onBackground()

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
        assertEquals(1, engine.releaseCount)

        source.gate?.complete(Unit)
        yield()

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `a duplicate background still dismisses a skipped revision`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1).apply { gate = CompletableDeferred() }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        val entered = CompletableDeferred<Unit>()
        val receiptGate = CompletableDeferred<Unit>()
        source.committedEntered = entered
        source.committedGate = receiptGate

        try {
            controller.open(ProviderId.JIOTV, channels, "ch-1")
            source.sessions.value = source.sessions.value.copy(revision = 2)

            // The first background reconciles the skipped revision, but its receipt lookup
            // suspends.
            controller.onBackground()
            awaitReceiptLookup(entered, "the first background's receipt lookup")
            assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)

            // A repeated background advances the tune id again while wasTuning is false, so it
            // schedules no second lookup; the in-flight one must still be the answer for this
            // screen.
            controller.onBackground()
            assertFalse(controller.closed.value)
            assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)

            receiptGate.complete(Unit)
            yield()

            assertTrue(controller.closed.value)
            assertNull(controller.state.value)
            assertEquals(0, engine.prepareCount)
        } finally {
            // Release the non-cancellable fake gate even if an assertion failed above.
            receiptGate.complete(Unit)
            source.gate?.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `backgrounding after a skipped committed refresh keeps that generation`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1).apply { gate = CompletableDeferred() }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)

        // The resolver committed its own refresh from the pinned generation while the tune was
        // still CONNECTING; the observer dropped that emission and the retry has not returned.
        source.commitOwnRefresh(from = 1, to = 2)
        controller.onBackground()

        // Backgrounding must adopt the screen's own refresh rather than mistake it for a login.
        assertFalse(controller.closed.value)
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertEquals(0, engine.prepareCount)

        source.gate?.complete(Unit)
        source.gate = null
        controller.onForeground()

        assertFalse(controller.closed.value)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(2L, source.calls.last().revision)
    }

    @Test
    fun `a slow committed-refresh read cannot reset the tune that superseded it`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                // The resolver has committed its own refresh but the retry never returns.
                source.commitOwnRefresh(from = 1, to = 2)
                CompletableDeferred<Unit>().await()
            }
        }

        val adoptionEntered = CompletableDeferred<Unit>()
        val adoptionGate = CompletableDeferred<Unit>()
        source.committedEntered = adoptionEntered
        source.committedGate = adoptionGate

        try {
            controller.open(ProviderId.JIOTV, channels, "ch-1")
            assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)

            controller.next()
            assertEquals("ch-2", controller.state.value?.channel?.id)
            awaitReceiptLookup(adoptionEntered, "the superseded tune's receipt lookup")

            // Supersede the tune whose committed-refresh read is still in flight.
            controller.next()
            assertEquals("ch-3", controller.state.value?.channel?.id)

            adoptionGate.complete(Unit)
            yield()

            assertFalse(controller.closed.value)
            assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
            assertEquals("ch-3", controller.state.value?.channel?.id)
            assertEquals(2L, source.calls.last().revision)
            assertEquals(1, engine.prepareCount)
        } finally {
            // Release the non-cancellable fake gate even if an assertion failed above.
            adoptionGate.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `a cancelled tune never adopts an external same-provider revision`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                // A foreign login advances the generation; no resolver receipt exists.
                source.sessions.value = source.sessions.value.copy(revision = 2)
                CompletableDeferred<Unit>().await()
            }
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.next()

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `repeated steps wait for the resolver operation instead of the cancelled waiter`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        val refreshCommit = CompletableDeferred<Unit>()
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                // Model the resolver's non-cancellable refresh commit: the cancellation from a
                // later D-pad press cannot stop the rotation already requested from the provider.
                withContext(NonCancellable) {
                    refreshCommit.await()
                    source.commitOwnRefresh(from = 1, to = 2)
                }
            }
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)

        // The first step cancels ch-1 and parks ch-2 waiting for its resolver call. The second
        // cancels that still-waiting ch-2; ch-3 must depend on ch-1's operation, not on the
        // cancelled waiter it replaced.
        controller.next()
        assertEquals("ch-2", controller.state.value?.channel?.id)
        controller.next()
        assertEquals("ch-3", controller.state.value?.channel?.id)
        assertEquals(listOf("ch-1"), source.calls.map { it.channelId })
        assertEquals(0, engine.prepareCount)

        refreshCommit.complete(Unit)
        yield()

        assertFalse(controller.closed.value)
        assertEquals("ch-3", controller.state.value?.channel?.id)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        // ch-3 resolved only after the ch-1 rotation committed, so it uses the refreshed generation
        // and no second provider refresh is started.
        assertEquals(listOf("ch-1", "ch-3"), source.calls.map { it.channelId })
        assertEquals(listOf(1L, 2L), source.calls.map { it.revision })
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `repeated steps never adopt a newer foreign session after cancelling a waiter`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        val externalLogin = CompletableDeferred<Unit>()
        source.resolveHook = { channel ->
            if (channel == "ch-1") {
                withContext(NonCancellable) {
                    externalLogin.await()
                    source.sessions.value = source.sessions.value.copy(revision = 2)
                }
            }
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.next()
        controller.next()
        assertEquals(0, engine.prepareCount)

        externalLogin.complete(Unit)
        yield()

        // Revision 2 has no resolver receipt, so it is an external login: ch-3 must close rather
        // than resolve on a session this screen does not own.
        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(listOf("ch-1"), source.calls.map { it.channelId })
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `an SSO-only revision advance leaves the later access recovery available`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.resolveHook = { channel ->
            if (channel == "ch-1") source.commitOwnRefresh(from = 1, to = 2)
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(1L, source.calls.single().revision)
        assertEquals(2L, source.sessions.value.revision)
        assertEquals(1, engine.prepareCount)

        // Revision advancement alone is not evidence that access credentials were refreshed:
        // this resolver result represents an SSO-only renewal. A later media 403 can still spend
        // the one real access-recovery attempt.
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))

        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(listOf(false, true), source.calls.map { it.recoverAuth })
        assertEquals(2, engine.prepareCount)
    }

    @Test
    fun `a proactive attempt that leaves the revision unchanged still consumes media auth recovery`() {
        val source = FakeTuneSource(initialRevision = 1).apply { authRefreshAttempted = true }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(1L, source.sessions.value.revision)
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))

        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        assertEquals(1, source.calls.size)
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `an allowed refresh advances the revision and continues the same tune`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            revisionAfterResolve = 2
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertEquals(2L, source.sessions.value.revision)
        assertEquals(1, engine.prepareCount)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
    }

    @Test
    fun `a resolution from a superseded revision is discarded`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            gate = CompletableDeferred()
            // The provider answers for the old generation after an external reauthentication.
            resultRevision = { 1L }
            revisionAfterResolve = 2
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        source.gate?.complete(Unit)

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `an external reauthentication while playing dismisses the tune and frees the player`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)

        source.sessions.value = source.sessions.value.copy(revision = 2)

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `only one media auth recovery is attempted per tune`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            resultRevision = { 1L }
        }
        val engine = FakeEngine().apply { failEveryPrepare = true }
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertEquals(2, source.calls.size)
        assertEquals(listOf(false, true), source.calls.map { it.recoverAuth })
        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        assertEquals(2, engine.prepareCount)
    }

    @Test
    fun `JioTV HLS replaces denied media without spending or blaming the login`() {
        val source = FakeTuneSource().apply {
            makePlayback = { playback(it).copy(renewMediaUrlOnDenial = true) }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")

        engine.emit(NativePlayerEvent.PlaylistRefused)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        engine.emit(NativePlayerEvent.SteadyPlayback)
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 401))
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))

        assertEquals(listOf(false, true, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.all { !it.recoverAuth && it.channelId == "ch-1" && it.revision == 1L })
        assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
        controller.close()
    }

    @Test
    fun `after playback a network failure gets one fresh URL until steady playback`() {
        val source = FakeTuneSource(ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")
        val timeout = NativePlayerEvent.Failed(NativePlaybackErrorReason.NETWORK, null)
        engine.emit(timeout)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        engine.emit(NativePlayerEvent.SteadyPlayback)
        engine.emit(timeout)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        engine.emit(timeout)
        assertEquals(listOf(false, true, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.all { !it.recoverAuth && it.channelId == "ch-2" })
        assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
        controller.close()
    }

    @Test
    fun `stalls and lost media share the denial budget but never retry DRM or a paused tune`() {
        val stall = NativePlayerEvent.Failed(NativePlaybackErrorReason.STALLED, null)
        val lostWindow = NativePlayerEvent.Failed(NativePlaybackErrorReason.LIVE_WINDOW, null)
        val missing = NativePlayerEvent.Failed(NativePlaybackErrorReason.HTTP, 404)
        val drm = NativePlayerEvent.Failed(NativePlaybackErrorReason.DRM, 403)
        for (event in listOf(stall, lostWindow, missing, drm)) {
            val source = FakeTuneSource(ProviderId.JIOTV_PLUS)
            val engine = FakeEngine()
            val controller = controller(source, engine)
            controller.open(ProviderId.JIOTV_PLUS, channels, "ch-1")
            engine.emit(event)
            if (event != drm) {
                assertEquals(listOf(false, true), source.calls.map { it.renewMediaUrl })
                engine.emit(NativePlayerEvent.PlaylistRefused)
            } else {
                assertEquals(1, source.calls.size)
            }
            assertTrue(source.calls.none { it.recoverAuth })
            assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
            controller.close()
        }

        val source = FakeTuneSource(ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-1")
        controller.togglePlayPause()
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.NETWORK, null))
        assertEquals(1, source.calls.size)
        assertFalse(engine.playing)
        controller.close()
    }

    @Test
    fun `JioTV DASH can replace successive refused media URLs but never loops on a fresh denial`() {
        val source = FakeTuneSource().apply {
            makePlayback = { NativePlayback("https://media.example.test/live.mpd".toHttpUrl(), PlaybackProtocol.DASH, renewMediaUrlOnDenial = true) }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")
        repeat(2) {
            engine.emit(NativePlayerEvent.SteadyPlayback)
            engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
            assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        }
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
        assertEquals(listOf(false, true, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.all { !it.recoverAuth && it.channelId == "ch-1" && it.revision == 1L })
        assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
    }

    @Test
    fun `rolling API unauthorized uses the single bounded auth recovery`() = runBlocking {
        val source = FakeTuneSource().apply {
            makePlayback = { NativePlayback("https://media.example.test/live.mpd".toHttpUrl(), PlaybackProtocol.DASH, renewMediaUrlOnDenial = true) }
            failure = {
                calls.lastOrNull()?.takeIf { it.renewMediaUrl }?.let {
                    PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = it.revision)
                }
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertNull(requireNotNull(engine.renewManifest)())
        assertEquals(listOf(false, true, false), source.calls.map { it.renewMediaUrl })
        assertEquals(listOf(false, false, true), source.calls.map { it.recoverAuth })
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(2, engine.prepareCount)
    }

    @Test
    fun `a failed rolling API access recovery keeps its attributed retry panel`() = runBlocking {
        val source = FakeTuneSource().apply {
            makePlayback = { NativePlayback("https://media.example.test/live.mpd".toHttpUrl(), PlaybackProtocol.DASH, renewMediaUrlOnDenial = true) }
            failure = {
                calls.lastOrNull()?.takeIf { it.renewMediaUrl || it.recoverAuth }?.let {
                    PlaybackResolutionException(
                        PlaybackFailure.UNAUTHORIZED,
                        producingRevision = it.revision,
                        authRefreshAttempted = it.recoverAuth,
                    )
                }
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertNull(requireNotNull(engine.renewManifest)())

        assertEquals(listOf(false, true, false), source.calls.map { it.renewMediaUrl })
        assertEquals(listOf(false, false, true), source.calls.map { it.recoverAuth })
        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        assertFalse(controller.closed.value)
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `JioTV plus rolls DASH without restarting and only a real interruption can cost a refresh`() = runBlocking {
        val source = FakeTuneSource(ProviderId.JIOTV_PLUS).apply {
            makePlayback = {
                NativePlayback("https://media.example.test/live.mpd".toHttpUrl(), PlaybackProtocol.DASH, renewMediaUrlOnDenial = true)
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-1")
        val renew = requireNotNull(engine.renewManifest)
        repeat(3) { assertNotNull(renew()) }
        source.failure = {
            source.calls.last().takeIf { it.renewMediaUrl }?.let {
                PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = it.revision)
            }
        }
        assertNull(renew())
        assertEquals(1, engine.prepareCount)
        assertTrue(source.calls.none { it.recoverAuth })
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)

        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
        assertEquals(1, source.calls.count { it.recoverAuth })
        assertEquals(2, engine.prepareCount)
        assertNull(renew()) // the replaced prepare cannot renew a second time
        controller.close()
    }

    @Test
    fun `manifest renewal preserves the player and cannot apply after a source change`() = runBlocking {
        val source = FakeTuneSource().apply {
            makePlayback = { NativePlayback("https://media.example.test/live.mpd".toHttpUrl(), PlaybackProtocol.DASH, renewMediaUrlOnDenial = true) }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")
        val renew = requireNotNull(engine.renewManifest)
        assertNotNull(renew())
        assertEquals(1, engine.prepareCount)
        assertEquals(listOf(false, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.none { it.recoverAuth })
        source.revisionAfterResolve = 2L
        assertNull(renew())
        assertNull(renew())
        assertEquals(3, source.calls.size)
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `a preview never refreshes a login after media denial`() {
        val source = FakeTuneSource(allowsAuthRefresh = false)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV, channels, "ch-1")

        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))

        assertFalse(source.calls.single().recoverAuth)
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        controller.close()
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a preview may renew media but cannot escalate a playback API denial to login refresh`() {
        val source = FakeTuneSource(ProviderId.JIOTV_PLUS, allowsAuthRefresh = false)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")
        source.failure = { PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = 1L) }

        engine.emit(NativePlayerEvent.PlaylistRefused)

        assertEquals(listOf(false, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.none { it.recoverAuth })
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        controller.close()
    }

    @Test
    fun `JioTV plus playlist denial renews the same channel without rotating the account`() {
        val source = FakeTuneSource(initialProvider = ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")

        engine.emit(NativePlayerEvent.PlaylistRefused)
        assertEquals(listOf(false, true), source.calls.map { it.renewMediaUrl })
        assertEquals(listOf("ch-2", "ch-2"), source.calls.map { it.channelId })
        assertTrue(source.calls.none { it.recoverAuth })
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)

        // Even a generic terminal HTTP error after Ready must not rotate the account or
        // open the renewal budget for a play-freeze-reload loop.
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
        assertEquals(2, source.calls.size)
        assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
    }

    @Test
    fun `steady playback re-arms media URL renewal without resetting the account budget`() {
        val source = FakeTuneSource(initialProvider = ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")
        source.failure = {
            source.calls.last().takeIf { it.renewMediaUrl }?.let {
                PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = it.revision)
            }
        }
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
        assertEquals(listOf(false, false, true), source.calls.map { it.recoverAuth })
        engine.emit(NativePlayerEvent.SteadyPlayback)
        engine.emit(NativePlayerEvent.PlaylistRefused)

        assertEquals(listOf(false, true, false, true), source.calls.map { it.renewMediaUrl })
        assertEquals(listOf(false, false, true, false), source.calls.map { it.recoverAuth })
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
    }

    @Test
    fun `a JioTV plus channel refusal during recovery never refreshes or rejects the login`() {
        val source = FakeTuneSource(ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")
        source.failure = { PlaybackResolutionException(PlaybackFailure.CHANNEL_DENIED, producingRevision = 1L) }
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 403))
        assertEquals(listOf(false, true), source.calls.map { it.renewMediaUrl })
        assertTrue(source.calls.none { it.recoverAuth })
        assertEquals(NativeLiveFailure.CHANNEL_DENIED, controller.state.value?.failure)
        controller.close()
    }

    @Test
    fun `only a denial of the media URL request can escalate playlist recovery to account refresh`() {
        val source = FakeTuneSource(initialProvider = ProviderId.JIOTV_PLUS)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        controller.open(ProviderId.JIOTV_PLUS, channels, "ch-2")
        controller.togglePlayPause()
        source.failure = {
            source.calls.last().takeIf { it.renewMediaUrl }?.let {
                PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = it.revision)
            }
        }

        engine.emit(NativePlayerEvent.PlaylistRefused)
        assertEquals(listOf(false, true, false), source.calls.map { it.renewMediaUrl })
        assertEquals(listOf(false, false, true), source.calls.map { it.recoverAuth })
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertFalse(engine.playing)
    }

    @Test
    fun `a manual retry resets the one-recovery budget for a fresh tune`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            resultRevision = { 1L }
        }
        val engine = FakeEngine().apply { failEveryPrepare = true }
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(2, source.calls.size)
        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)

        // The fresh tune's first prepare is denied as well. Only a retry that actually reset the
        // budget may spend its one recovery again; otherwise this denial lands on the panel.
        engine.failEveryPrepare = false
        engine.failOnPrepare = NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 401)
        controller.retry()

        assertEquals(4, source.calls.size)
        assertEquals(listOf(false, true, false, true), source.calls.map { it.recoverAuth })
        assertEquals(4, engine.prepareCount)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
    }

    @Test
    fun `background clears playback and foreground retunes the same channel`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.onBackground()
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertNull(engine.prepared)
        val preparesBefore = engine.prepareCount

        controller.onForeground()
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(preparesBefore + 1, engine.prepareCount)
    }

    @Test
    fun `a denied retry after an allowed refresh keeps the retryable panel at the refreshed revision`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            failure = {
                // The resolver committed its one permitted refresh (revision 2) and then the retry
                // was denied; the exception names the generation that produced the failure.
                sessions.value = sessions.value.copy(revision = 2)
                PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = 2)
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNAUTHORIZED, controller.state.value?.failure)
        assertFalse(controller.closed.value)
        assertEquals(0, engine.prepareCount)

        // A later external same-provider login no longer belongs to this failed screen.
        source.sessions.value = source.sessions.value.copy(revision = 3)

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
    }

    @Test
    fun `a retry after a refreshed failure tunes from the refreshed generation`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            failure = {
                sessions.value = sessions.value.copy(revision = 2)
                PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, producingRevision = 2)
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)

        source.failure = null
        controller.retry()

        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(2L, source.calls.last().revision)
        assertEquals(1, engine.prepareCount)
    }

    @Test
    fun `a failure without a confirmed producing revision dismisses when the session moved on`() {
        val source = FakeTuneSource(initialRevision = 1).apply {
            failure = {
                sessions.value = sessions.value.copy(revision = 2)
                PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            }
        }
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `a subsequent tune pinned to the screen revision rejects an external login before it snapshots`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        val preparesBefore = engine.prepareCount

        // Hold the next tune's session read so a same-provider reauthentication can land after the
        // user action but before that coroutine takes its snapshot.
        source.gateSessionFrom = source.sessionCallCount + 1
        source.sessionGate = CompletableDeferred()
        controller.next()
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)
        assertEquals(preparesBefore, engine.prepareCount)

        source.sessions.value = source.sessions.value.copy(revision = 2)
        source.sessionGate?.complete(Unit)

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(preparesBefore, engine.prepareCount)
    }

    @Test
    fun `closing releases exactly once and runs no further resolution`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        val callsBefore = source.calls.size
        controller.close()
        controller.close()

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(1, engine.releaseCount)
        assertEquals(callsBefore, source.calls.size)
        assertFalse(source.calls.isEmpty())
    }

    @Test
    fun `a revision published after the apply read dismisses instead of preparing the old one`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        // The tune's final apply read snapshots revision 1, then a same-provider reauthentication
        // publishes revision 2 before the controller can apply. The observer drops that emission
        // while tuning is true, and StateFlow never re-emits it.
        source.afterSessionRead = { call ->
            if (call == 2) source.sessions.value = source.sessions.value.copy(revision = 2)
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `a revision published after the failure read dismisses instead of showing a retry panel`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.failure = {
            PlaybackResolutionException(PlaybackFailure.UNAVAILABLE, producingRevision = 1)
        }
        // resolveFailed's confirming read still sees revision 1; revision 2 lands immediately after,
        // while the dropped observer emission can no longer report the failure as retryable.
        source.afterSessionRead = { call ->
            if (call == 2) source.sessions.value = source.sessions.value.copy(revision = 2)
        }

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(0, engine.prepareCount)
    }

    @Test
    fun `stepping a closed or unopened controller does not revive it`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.next()
        controller.previous()

        assertFalse(controller.closed.value)
        assertNull(controller.state.value)
        assertTrue(source.calls.isEmpty())
        assertEquals(0, engine.prepareCount)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        controller.close()
        val callsBefore = source.calls.size
        val preparesBefore = engine.prepareCount

        controller.next()
        controller.previous()

        assertTrue(controller.closed.value)
        assertNull(controller.state.value)
        assertEquals(callsBefore, source.calls.size)
        assertEquals(preparesBefore, engine.prepareCount)
        assertEquals(1, engine.releaseCount)
    }

    @Test
    fun `a duplicate background keeps the automatic foreground resume`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        controller.onBackground()
        controller.onBackground()
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        val preparesBefore = engine.prepareCount

        controller.onForeground()

        assertFalse(controller.closed.value)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals("ch-1", controller.state.value?.channel?.id)
        assertEquals(preparesBefore + 1, engine.prepareCount)
    }

    @Test
    fun `a live item that ends becomes a retryable failure`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)

        // The provider ended the live playlist; Media3 reports STATE_ENDED, not onPlayerError.
        engine.emit(NativePlayerEvent.Ended)

        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNAVAILABLE, controller.state.value?.failure)
        assertNull(engine.prepared)

        controller.retry()

        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        assertEquals(2, source.calls.size)
        assertEquals("ch-1", controller.state.value?.channel?.id)
    }

    @Test
    fun `a platform pause from a noisy route resumes on the first press`() {
        val source = FakeTuneSource()
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)

        // Media3 pauses itself when the audio route becomes noisy; the engine forwards that pause.
        engine.playing = false
        engine.emit(NativePlayerEvent.PausedExternally)

        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        val pausesBefore = engine.pauseCount

        controller.togglePlayPause()

        assertEquals("the first press must resume, not pause again", pausesBefore, engine.pauseCount)
        assertTrue(engine.playing)
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
    }

    @Test
    fun `a platform pause before Ready keeps the tune paused and silent`() {
        val source = FakeTuneSource()
        val engine = FakeEngine().apply { deferReady = true }
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        // The engine prepared the stream but has not reached READY yet.
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)
        assertEquals(1, engine.prepareCount)

        engine.playing = false
        engine.emit(NativePlayerEvent.PausedExternally)
        assertEquals(NativeLivePhase.CONNECTING, controller.state.value?.phase)

        engine.emit(NativePlayerEvent.Ready)

        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertFalse(engine.playing)
    }

    @Test
    fun `a platform pause survives the auth recovery and never starts playback`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        engine.playing = false
        engine.emit(NativePlayerEvent.PausedExternally)
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)

        // The paused tune's media pipeline denies the stream; the one recovery re-prepares it.
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 401))

        assertEquals(2, engine.prepareCount)
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertFalse(engine.playing)
    }

    @Test
    fun `an unsupported engine failure shows the unsupported panel`() {
        val source = FakeTuneSource()
        val engine = FakeEngine().apply {
            failOnPrepare = NativePlayerEvent.Failed(NativePlaybackErrorReason.UNSUPPORTED, null)
        }
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")

        assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)
        assertEquals(NativeLiveFailure.UNSUPPORTED, controller.state.value?.failure)
    }

    @Test
    fun `an auth recovery while the user paused never starts playback`() {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)

        controller.open(ProviderId.JIOTV, channels, "ch-1")
        assertEquals(NativeLivePhase.PLAYING, controller.state.value?.phase)
        controller.togglePlayPause()
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertFalse(engine.playing)

        // The paused tune's media pipeline reports a 401/403; the controller performs its one
        // recovery, and the recovered prepare starts playWhenReady until the controller pauses it.
        engine.emit(NativePlayerEvent.Failed(NativePlaybackErrorReason.AUTH, 401))

        assertEquals(2, source.calls.size)
        assertEquals(listOf(false, true), source.calls.map { it.recoverAuth })
        assertEquals(NativeLivePhase.PAUSED, controller.state.value?.phase)
        assertFalse(engine.playing)
        assertEquals(2, engine.prepareCount)
    }

    @Test
    fun `backgrounding during a refresh receipt check still dismisses a foreign revision`() = runBlocking {
        val source = FakeTuneSource(initialRevision = 1)
        val engine = FakeEngine()
        val controller = controller(source, engine)
        source.failure = {
            PlaybackResolutionException(PlaybackFailure.UNAVAILABLE, producingRevision = 1)
        }

        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        source.committedEntered = entered
        source.committedGate = gate

        try {
            controller.open(ProviderId.JIOTV, channels, "ch-1")
            assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)

            // An external same-provider reauthentication wakes the observer, which suspends while
            // checking whether the newer revision is this screen's own committed refresh.
            source.sessions.value = source.sessions.value.copy(revision = 2)
            awaitReceiptLookup(entered, "the observer's receipt lookup")

            // Backgrounding advances the tune id but keeps this same FAILED screen open.
            controller.onBackground()
            assertEquals(NativeLivePhase.FAILED, controller.state.value?.phase)

            gate.complete(Unit)
            yield()

            // The receipt is foreign, so the backgrounded screen must close on that live revision.
            assertTrue(controller.closed.value)
            assertNull(controller.state.value)
            assertEquals(0, engine.prepareCount)
        } finally {
            // Release the non-cancellable fake gate even if an assertion failed above.
            gate.complete(Unit)
            controller.close()
        }
    }
}
