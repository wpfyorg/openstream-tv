package tv.own.owntv.features.catalog

import java.io.IOException
import java.time.LocalDate
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionRead
import tv.own.owntv.providers.ProviderSessionRepository
import tv.own.owntv.providers.ProviderSessionSnapshot
import tv.own.owntv.providers.ProviderSessionWrite
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * Delayed-result and generation tests for the catalogue owner. The sources here suspend through
 * `suspendCoroutineUninterceptedOrReturn`, which deliberately does not observe cancellation and
 * whose result is not dispatched: completing one after a switch/logout/supersession exercises the
 * view model's generation checks rather than the easy cancellation path, on the very thread that
 * completes it.
 */
class ProviderCatalogViewModelTest {

    private val today = LocalDate.of(2026, 12, 4)

    /**
     * A dispatcher that only runs queued work when the test drains it. The view model's state
     * collector is parked behind it, so a session switch can be committed in the manager while the
     * collector still shows the previous generation — the window a delayed result must not publish
     * into.
     */
    private class GatedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun drain() {
            while (true) {
                val task = tasks.removeFirstOrNull() ?: return
                task.run()
            }
        }
    }

    private class FakeRepository : ProviderSessionRepository {
        private var stored: ProviderSessionSnapshot? = null

        override fun read(): ProviderSessionRead =
            stored?.let { ProviderSessionRead.Loaded(it) } ?: ProviderSessionRead.Empty

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            stored = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private class GuideRequest(
        val continuation: Continuation<List<ProviderProgramme>?>,
        val channels: List<ProviderChannel>,
        val day: LocalDate,
    )

    private class ControlledSource(override val provider: ProviderId) : ProviderCatalogSource {
        val channelRequests = mutableListOf<Continuation<List<ProviderChannel>>>()
        val guideRequests = mutableListOf<GuideRequest>()
        var channelDispatcher: CoroutineDispatcher? = null
        var guideDispatcher: CoroutineDispatcher? = null

        override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
            channelDispatcher = coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher
            return suspendCoroutineUninterceptedOrReturn { continuation ->
                channelRequests += continuation
                COROUTINE_SUSPENDED
            }
        }

        override suspend fun guide(
            session: ProviderSession,
            channels: List<ProviderChannel>,
            day: LocalDate,
        ): List<ProviderProgramme>? {
            guideDispatcher = coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher
            return suspendCoroutineUninterceptedOrReturn { continuation ->
                guideRequests += GuideRequest(continuation, channels, day)
                COROUTINE_SUSPENDED
            }
        }

        fun completeChannels(index: Int, channels: List<ProviderChannel>) {
            channelRequests[index].resume(channels)
        }

        fun completeGuide(index: Int, programmes: List<ProviderProgramme>?) {
            guideRequests[index].continuation.resume(programmes)
        }

        fun failGuide(index: Int) {
            guideRequests[index].continuation.resumeWith(
                Result.failure(IOException("guide unavailable")),
            )
        }
    }

    /** A distinct dispatcher instance for asserting where provider reads are started. */
    private class RecordingDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean =
            delegate.isDispatchNeeded(context)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(context, block)
        }
    }

    private fun session(provider: ProviderId, issuedAt: Long = 1_000): ProviderSession =
        ProviderSession(
            provider = provider,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = issuedAt,
        )

    private fun manager(): ProviderSessionManager =
        ProviderSessionManager(FakeRepository(), Dispatchers.Unconfined)

    private fun channel(id: String, name: String = id) = ProviderChannel(id = id, name = name)

    private fun programme(channelId: String, title: String, start: Long) =
        ProviderProgramme(
            channelId = channelId,
            title = title,
            startMillis = start,
            endMillis = start + 60_000,
        )

    private suspend fun awaitUntil(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) fail(message)
            yield()
        }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun `delayed channels from the old provider are discarded after a switch`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val old = ControlledSource(ProviderId.JIOTV_PLUS)
        val next = ControlledSource(ProviderId.FASTWAY)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(old, next),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("initial channel read did not start") { old.channelRequests.size == 1 }

            manager.switchActive(ProviderId.FASTWAY)
            awaitUntil("replacement channel read did not start") { next.channelRequests.size == 1 }
            assertEquals(ProviderId.FASTWAY, viewModel.state.value.activeProvider)

            // The old source ignores cancellation and answers after the switch.
            old.completeChannels(0, listOf(channel("ex_old")))
            yield()
            assertTrue(viewModel.state.value.channels.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.channelsLoad)

            next.completeChannels(0, listOf(channel("fw_new")))
            awaitUntil("replacement channels were not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            assertEquals(listOf("fw_new"), viewModel.state.value.channels.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `delayed guide from the old provider is discarded after a switch`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val old = ControlledSource(ProviderId.JIOTV_PLUS)
        val next = ControlledSource(ProviderId.FASTWAY)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(old, next),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("old catalogue read did not start") { old.channelRequests.size == 1 }
            old.completeChannels(0, listOf(channel("ex_1")))
            awaitUntil("old catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            viewModel.loadGuide(listOf("ex_1"))
            awaitUntil("old guide read did not start") { old.guideRequests.size == 1 }

            manager.switchActive(ProviderId.FASTWAY)
            awaitUntil("new catalogue read did not start") { next.channelRequests.size == 1 }
            next.completeChannels(0, listOf(channel("fw_1")))
            awaitUntil("new catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            assertTrue(viewModel.state.value.guideCoveredIds.isEmpty())

            old.completeGuide(0, listOf(programme("ex_1", "stale", 1_000)))
            yield()
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertEquals(CatalogLoad.IDLE, viewModel.state.value.guideLoad)

            viewModel.loadGuide(listOf("fw_1"))
            awaitUntil("new provider guide did not start") { next.guideRequests.size == 1 }
            next.completeGuide(0, listOf(programme("fw_1", "current", 2_000)))
            awaitUntil("new provider guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals("current", viewModel.state.value.programmes.single().title)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `delayed channels are discarded after logout`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("initial channel read did not start") { source.channelRequests.size == 1 }
            val revision = viewModel.state.value.revision

            manager.logout(ProviderId.JIOTV_PLUS)
            awaitUntil("logout did not clear the active provider") {
                viewModel.state.value.activeProvider == null
            }

            source.completeChannels(0, listOf(channel("ex_old")))
            yield()
            assertTrue(viewModel.state.value.channels.isEmpty())
            assertEquals(CatalogLoad.IDLE, viewModel.state.value.channelsLoad)
            assertTrue(viewModel.state.value.revision > revision)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `same-provider reauthentication reloads channels for the new revision`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("initial channel read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_old")))
            awaitUntil("initial channels were not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            val revision = viewModel.state.value.revision

            manager.storeSession(session(ProviderId.JIOTV_PLUS, issuedAt = 2_000), makeActive = true)

            awaitUntil("reauthentication did not refresh the catalogue") {
                viewModel.state.value.revision > revision &&
                    viewModel.state.value.channelsLoad == CatalogLoad.LOADING
            }
            assertEquals(2, source.channelRequests.size)
            source.completeChannels(1, listOf(channel("ex_new")))
            awaitUntil("new revision channels were not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            assertEquals(listOf("ex_new"), viewModel.state.value.channels.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryCatalog discards the superseded channel result`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("initial channel read did not start") { source.channelRequests.size == 1 }

            viewModel.retryCatalog()
            awaitUntil("retry did not start a fresh channel read") {
                source.channelRequests.size == 2
            }

            source.completeChannels(0, listOf(channel("ex_stale")))
            yield()
            assertTrue(viewModel.state.value.channels.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.channelsLoad)

            source.completeChannels(1, listOf(channel("ex_fresh")))
            awaitUntil("retry result was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }
            assertEquals(listOf("ex_fresh"), viewModel.state.value.channels.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guide windows are bounded idempotent and old requests cannot publish`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1"), channel("ex_2")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            // Unknown ids are ignored; duplicates and order collapse to one bounded window.
            viewModel.loadGuide(listOf("missing"))
            assertEquals(CatalogLoad.IDLE, viewModel.state.value.guideLoad)
            assertEquals(0, source.guideRequests.size)

            viewModel.loadGuide(listOf("ex_2", "ex_1", "ex_2"))
            awaitUntil("first guide window did not start") { source.guideRequests.size == 1 }
            assertEquals(
                listOf("ex_1", "ex_2"),
                source.guideRequests[0].channels.map { it.id },
            )

            // The same revision, day and ids are idempotent while the first read is in flight.
            viewModel.loadGuide(listOf("ex_1", "ex_2"))
            yield()
            assertEquals(1, source.guideRequests.size)

            // A different window supersedes the first request even though the source ignores cancel.
            viewModel.loadGuide(listOf("ex_2"))
            awaitUntil("replacement guide window did not start") { source.guideRequests.size == 2 }

            source.completeGuide(0, listOf(programme("ex_1", "old", 1_000)))
            yield()
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertTrue(viewModel.state.value.programmes.isEmpty())
            // The superseded result covers nothing, even though it succeeded for its own window.
            assertTrue(viewModel.state.value.guideCoveredIds.isEmpty())

            source.completeGuide(1, listOf(programme("ex_2", "visible", 2_000)))
            awaitUntil("replacement guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(listOf("ex_2"), viewModel.state.value.programmes.map { it.channelId })
            assertEquals(setOf("ex_2"), viewModel.state.value.guideCoveredIds)

            viewModel.retryGuide()
            awaitUntil("retry did not start a fresh read") { source.guideRequests.size == 3 }
            source.completeGuide(2, listOf(programme("ex_2", "fresh", 3_000)))
            awaitUntil("retry result was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals("fresh", viewModel.state.value.programmes.single().title)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guide window caps at 32 unique current ids preserving caller priority`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, (0 until 40).map { channel("ex_$it") })
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide((39 downTo 0).map { "ex_$it" })
            awaitUntil("guide did not start") { source.guideRequests.size == 1 }

            val requested = source.guideRequests[0].channels.map { it.id }
            assertEquals(32, requested.size)
            assertEquals((8..39).map { "ex_$it" }.toSet(), requested.toSet())
            source.completeGuide(0, emptyList())
            yield()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `changing day discards the previous day's delayed guide`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1"))
            awaitUntil("guide did not start") { source.guideRequests.size == 1 }

            val tomorrow = today.plusDays(1)
            viewModel.selectDay(tomorrow)
            awaitUntil("new day did not re-issue the guide") { source.guideRequests.size == 2 }
            assertEquals(tomorrow, source.guideRequests[1].day)

            source.completeGuide(0, listOf(programme("ex_1", "yesterday", 1_000)))
            yield()
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)

            source.completeGuide(1, listOf(programme("ex_1", "tomorrow", 2_000)))
            awaitUntil("new day guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals("tomorrow", viewModel.state.value.programmes.single().title)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `unsupported guide and empty schedule stay distinct`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1"))
            awaitUntil("guide did not start") { source.guideRequests.size == 1 }
            source.completeGuide(0, null)
            awaitUntil("unsupported guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.UNAVAILABLE
            }
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertEquals(setOf("ex_1"), viewModel.state.value.guideCoveredIds)

            viewModel.retryGuide()
            awaitUntil("retry did not start") { source.guideRequests.size == 2 }
            source.completeGuide(1, emptyList())
            awaitUntil("empty guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertTrue(viewModel.state.value.programmes.isEmpty())
            // An empty schedule is a successful read: its ids stay covered even without programmes.
            assertEquals(setOf("ex_1"), viewModel.state.value.guideCoveredIds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `old channel result cannot publish before the collector sees the switch`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val old = ControlledSource(ProviderId.JIOTV_PLUS)
        val next = ControlledSource(ProviderId.FASTWAY)
        val gate = GatedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + gate)
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(old, next),
                today = { today },
                scope = scope,
                catalogDispatcher = gate,
            )
            gate.drain()
            assertEquals(1, old.channelRequests.size)

            // The switch commits in the manager, but the collector update is still parked behind
            // the gate: the view model still shows the old provider and revision.
            manager.switchActive(ProviderId.FASTWAY)
            assertEquals(ProviderId.JIOTV_PLUS, viewModel.state.value.activeProvider)

            // The old source answers on this thread, before any collector has run.
            old.completeChannels(0, listOf(channel("ex_old")))
            assertTrue(viewModel.state.value.channels.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.channelsLoad)

            gate.drain()
            assertEquals(ProviderId.FASTWAY, viewModel.state.value.activeProvider)
            assertEquals(1, next.channelRequests.size)
            assertTrue(viewModel.state.value.channels.isEmpty())

            next.completeChannels(0, listOf(channel("fw_new")))
            assertEquals(listOf("fw_new"), viewModel.state.value.channels.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `old guide result cannot publish before the collector sees the switch`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        val old = ControlledSource(ProviderId.JIOTV_PLUS)
        val next = ControlledSource(ProviderId.FASTWAY)
        val gate = GatedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + gate)
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(old, next),
                today = { today },
                scope = scope,
                catalogDispatcher = gate,
            )
            gate.drain()
            old.completeChannels(0, listOf(channel("ex_1")))
            assertEquals(CatalogLoad.READY, viewModel.state.value.channelsLoad)

            viewModel.loadGuide(listOf("ex_1"))
            gate.drain()
            assertEquals(1, old.guideRequests.size)

            manager.switchActive(ProviderId.FASTWAY)
            assertEquals(ProviderId.JIOTV_PLUS, viewModel.state.value.activeProvider)

            // The old guide answers on this thread, before any collector has run.
            old.completeGuide(0, listOf(programme("ex_1", "stale", 1_000)))
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)

            gate.drain()
            assertEquals(ProviderId.FASTWAY, viewModel.state.value.activeProvider)
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertEquals(CatalogLoad.IDLE, viewModel.state.value.guideLoad)
            assertEquals(1, next.channelRequests.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guide scrolling retains overlapping programmes until the window is replaced`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1"), channel("ex_2"), channel("ex_3")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1", "ex_2"))
            awaitUntil("first guide window did not start") { source.guideRequests.size == 1 }
            source.completeGuide(
                0,
                listOf(programme("ex_1", "one", 1_000), programme("ex_2", "two", 1_000)),
            )
            awaitUntil("first guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }

            // A scrolling window that overlaps keeps the overlapping programmes on screen while its
            // replacement read is pending; the channel that left the window is dropped.
            viewModel.loadGuide(listOf("ex_2", "ex_3"))
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })

            awaitUntil("replacement guide window did not start") { source.guideRequests.size == 2 }
            source.completeGuide(
                1,
                listOf(programme("ex_2", "two-fresh", 2_000), programme("ex_3", "three", 2_000)),
            )
            awaitUntil("replacement guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(listOf("two-fresh", "three"), viewModel.state.value.programmes.map { it.title })
            assertEquals(setOf("ex_2", "ex_3"), viewModel.state.value.guideCoveredIds)

            // A day change resets the guide to nothing instead of retaining it.
            viewModel.selectDay(today.plusDays(1))
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertTrue(viewModel.state.value.guideCoveredIds.isEmpty())
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(today.plusDays(1), source.guideRequests.last().day)

            source.completeGuide(2, listOf(programme("ex_2", "tomorrow", 3_000)))
            awaitUntil("new day guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(setOf("ex_2", "ex_3"), viewModel.state.value.guideCoveredIds)

            // A catalogue retry resets it too.
            viewModel.retryCatalog()
            assertTrue(viewModel.state.value.programmes.isEmpty())
            assertTrue(viewModel.state.value.guideCoveredIds.isEmpty())
            assertEquals(CatalogLoad.IDLE, viewModel.state.value.guideLoad)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed guide window keeps same-day overlap and is retryable`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1"), channel("ex_2"), channel("ex_3")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1", "ex_2"))
            awaitUntil("first guide window did not start") { source.guideRequests.size == 1 }
            source.completeGuide(
                0,
                listOf(programme("ex_1", "one", 1_000), programme("ex_2", "two", 1_000)),
            )
            awaitUntil("first guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }

            // Scrolling to a window that adds ex_3 fails: the overlapping same-day programme
            // survives, while ex_1 (which left the window) is dropped instead of going stale.
            viewModel.loadGuide(listOf("ex_2", "ex_3"))
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })
            awaitUntil("replacement guide window did not start") { source.guideRequests.size == 2 }
            source.failGuide(1)
            awaitUntil("failure was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.FAILED
            }
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })

            // The failed window is not cached: asking for it again starts a fresh read.
            viewModel.loadGuide(listOf("ex_2", "ex_3"))
            awaitUntil("failed guide window was not retried") { source.guideRequests.size == 3 }
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })
            source.completeGuide(
                2,
                listOf(programme("ex_2", "two-fresh", 2_000), programme("ex_3", "three", 2_000)),
            )
            awaitUntil("retried guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(listOf("two-fresh", "three"), viewModel.state.value.programmes.map { it.title })

            // A cold failure for another day keeps nothing from the previous day.
            viewModel.selectDay(today.plusDays(1))
            awaitUntil("new day guide did not start") { source.guideRequests.size == 4 }
            assertTrue(viewModel.state.value.programmes.isEmpty())
            source.failGuide(3)
            awaitUntil("new day failure was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.FAILED
            }
            assertTrue(viewModel.state.value.programmes.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed late window evicts coverage so scrolling back requests the channel again`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = Dispatchers.Unconfined,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            source.completeChannels(0, listOf(channel("ex_1"), channel("ex_2"), channel("ex_3")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1", "ex_2"))
            awaitUntil("first guide window did not start") { source.guideRequests.size == 1 }
            source.completeGuide(
                0,
                listOf(programme("ex_1", "one", 1_000), programme("ex_2", "two", 1_000)),
            )
            awaitUntil("first guide window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(setOf("ex_1", "ex_2"), viewModel.state.value.guideCoveredIds)

            // A late window replaces the data, so ex_1 leaves both the retained programmes and the
            // published coverage before its replacement read answers.
            viewModel.loadGuide(listOf("ex_2", "ex_3"))
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(setOf("ex_2"), viewModel.state.value.guideCoveredIds)
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })

            awaitUntil("late guide window did not start") { source.guideRequests.size == 2 }
            source.failGuide(1)
            awaitUntil("late window failure was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.FAILED
            }
            // The failure keeps the overlap it started with but never restores ex_1's coverage.
            assertEquals(setOf("ex_2"), viewModel.state.value.guideCoveredIds)
            assertEquals(listOf("two"), viewModel.state.value.programmes.map { it.title })

            // Scrolling back must request ex_1 again instead of trusting the earlier success.
            viewModel.loadGuide(listOf("ex_1", "ex_2"))
            awaitUntil("scrolling back did not request the evicted channel") {
                source.guideRequests.size == 3
            }
            assertEquals(CatalogLoad.LOADING, viewModel.state.value.guideLoad)
            assertEquals(setOf("ex_2"), viewModel.state.value.guideCoveredIds)
            assertEquals(
                listOf("ex_1", "ex_2"),
                source.guideRequests[2].channels.map { it.id },
            )

            source.completeGuide(
                2,
                listOf(programme("ex_1", "one-fresh", 3_000), programme("ex_2", "two-fresh", 3_000)),
            )
            awaitUntil("scrolled-back window was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(setOf("ex_1", "ex_2"), viewModel.state.value.guideCoveredIds)
            assertEquals(
                listOf("one-fresh", "two-fresh"),
                viewModel.state.value.programmes.map { it.title },
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `provider reads and guide preparation use the injected background dispatcher`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV_PLUS), makeActive = true)
        val source = ControlledSource(ProviderId.JIOTV_PLUS)
        val dispatcher = RecordingDispatcher(Dispatchers.Unconfined)
        val scope = newScope()
        try {
            val viewModel = ProviderCatalogViewModel(
                manager = manager,
                sources = listOf(source),
                today = { today },
                scope = scope,
                catalogDispatcher = dispatcher,
            )
            awaitUntil("catalogue read did not start") { source.channelRequests.size == 1 }
            assertSame(dispatcher, source.channelDispatcher)

            source.completeChannels(0, listOf(channel("ex_1"), channel("ex_2")))
            awaitUntil("catalogue was not published") {
                viewModel.state.value.channelsLoad == CatalogLoad.READY
            }

            viewModel.loadGuide(listOf("ex_1"))
            awaitUntil("guide did not start") { source.guideRequests.size == 1 }
            assertSame(dispatcher, source.guideDispatcher)

            // The guide result carries an out-of-window channel and an unsorted order; the view
            // model filters and sorts it on the background dispatcher before publishing.
            source.completeGuide(
                0,
                listOf(
                    programme("ex_1", "late", 3_000),
                    programme("ex_2", "outside-window", 2_000),
                    programme("ex_1", "early", 1_000),
                ),
            )
            awaitUntil("guide was not published") {
                viewModel.state.value.guideLoad == CatalogLoad.READY
            }
            assertEquals(listOf("early", "late"), viewModel.state.value.programmes.map { it.title })
        } finally {
            scope.cancel()
        }
    }
}
