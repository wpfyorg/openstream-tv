package tv.own.owntv.providers.sync

import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginMethod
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
 * Regression coverage for the provider projection lifecycle: a sign-out must clear a stale default
 * without deleting retained rows, an unrelated pending-login edit must not restart the active
 * catalogue, and a switch during an in-flight channels() read must never publish the old provider.
 */
class ProviderRoomSyncTest {

    private val profileId = 7L

    private class FakeRepository(var snapshot: ProviderSessionSnapshot) : ProviderSessionRepository {
        override fun read(): ProviderSessionRead = ProviderSessionRead.Loaded(snapshot)

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            this.snapshot = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private class FakeCatalog(
        override val provider: ProviderId,
        private val channels: List<ProviderChannel>,
        private val gate: CompletableDeferred<Unit>? = null,
        private val guideGate: CompletableDeferred<Unit>? = null,
        private val programmes: List<ProviderProgramme> = emptyList(),
    ) : ProviderCatalogSource {
        val channelsStarted = AtomicBoolean(false)
        val guideStarted = AtomicBoolean(false)
        val channelCalls = AtomicInteger(0)
        val guideCalls = AtomicInteger(0)

        override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
            channelCalls.incrementAndGet()
            channelsStarted.set(true)
            gate?.await()
            return channels
        }

        override suspend fun guide(
            session: ProviderSession,
            channels: List<ProviderChannel>,
            day: LocalDate,
        ): List<ProviderProgramme>? {
            guideCalls.incrementAndGet()
            guideStarted.set(true)
            guideGate?.await()
            return programmes
        }
    }

    private class FakeStore {
        private val lock = Any()
        private val sources = mutableListOf<SourceEntity>()
        private val categories = mutableListOf<CategoryEntity>()
        private val channels = mutableListOf<ChannelEntity>()
        private val programmes = mutableListOf<EpgProgrammeEntity>()
        private val links = mutableMapOf<Long, MutableList<Long>>()
        private var nextSourceId = 1L
        private var nextCategoryId = 100L
        private var nextChannelId = 1_000L

        fun addSource(source: SourceEntity): SourceEntity = synchronized(lock) {
            val stored = source.copy(id = nextSourceId++)
            sources += stored
            stored
        }

        fun sourceSnapshot(): List<SourceEntity> = synchronized(lock) { sources.toList() }

        fun channelSnapshot(): List<ChannelEntity> = synchronized(lock) { channels.toList() }

        fun programmeSnapshot(): List<EpgProgrammeEntity> = synchronized(lock) { programmes.toList() }

        fun sourceDao(): SourceDao = proxy(SourceDao::class.java) { method, args ->
            synchronized(lock) {
                when (method.name) {
                    "getAllOnce" -> sources.toList()
                    "insert" -> {
                        val row = args[0] as SourceEntity
                        val stored = row.copy(id = nextSourceId++)
                        sources += stored
                        stored.id
                    }
                    "update" -> {
                        val row = args[0] as SourceEntity
                        val index = sources.indexOfFirst { it.id == row.id }
                        if (index >= 0) sources[index] = row
                        Unit
                    }
                    "sourceIdsForProfile" -> links[args[0] as Long]?.toList() ?: emptyList<Long>()
                    "link" -> {
                        val ref = args[0] as ProfileSourceCrossRef
                        val linked = links.getOrPut(ref.profileId) { mutableListOf() }
                        if (ref.sourceId !in linked) linked += ref.sourceId
                        Unit
                    }
                    else -> fallback(method)
                }
            }
        }

        fun categoryDao(): CategoryDao = proxy(CategoryDao::class.java) { method, args ->
            synchronized(lock) {
                when (method.name) {
                    "remoteIdsForSource" -> categories
                        .filter { it.sourceId == args[0] as Long && it.mediaType == args[1] as MediaType }
                        .mapNotNull { it.remoteId }
                    "insertAll" -> {
                        @Suppress("UNCHECKED_CAST")
                        val rows = args[0] as List<CategoryEntity>
                        rows.map { row ->
                            val stored = row.copy(id = nextCategoryId++)
                            categories += stored
                            stored.id
                        }
                    }
                    "updateAll" -> {
                        @Suppress("UNCHECKED_CAST")
                        val rows = args[0] as List<CategoryEntity>
                        rows.forEach { row ->
                            val index = categories.indexOfFirst { it.id == row.id }
                            if (index >= 0) categories[index] = row else categories += row
                        }
                        Unit
                    }
                    "findByRemoteIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        val ids = args[2] as List<String>
                        categories.filter {
                            it.sourceId == args[0] as Long && it.mediaType == args[1] as MediaType && it.remoteId in ids
                        }
                    }
                    "deleteByRemoteIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        val ids = args[2] as List<String>
                        categories.removeAll {
                            it.sourceId == args[0] as Long && it.mediaType == args[1] as MediaType && it.remoteId in ids
                        }
                        Unit
                    }
                    else -> fallback(method)
                }
            }
        }

        fun channelDao(): ChannelDao = proxy(ChannelDao::class.java) { method, args ->
            synchronized(lock) {
                when (method.name) {
                    "insertAll" -> {
                        @Suppress("UNCHECKED_CAST")
                        val rows = args[0] as List<ChannelEntity>
                        rows.forEach { row -> channels += row.copy(id = nextChannelId++) }
                        Unit
                    }
                    "updateAll" -> {
                        @Suppress("UNCHECKED_CAST")
                        val rows = args[0] as List<ChannelEntity>
                        rows.forEach { row ->
                            val index = channels.indexOfFirst { it.id == row.id }
                            if (index >= 0) channels[index] = row else channels += row
                        }
                        Unit
                    }
                    "snapshotAll" -> {
                        @Suppress("UNCHECKED_CAST")
                        val ids = (args[0] as List<Long>).toSet()
                        val limit = args[1] as Int
                        channels.filter { it.sourceId in ids }.take(limit)
                    }
                    "deleteByRemoteIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        val ids = (args[1] as List<String>).toSet()
                        channels.removeAll { it.sourceId == args[0] as Long && it.remoteId in ids }
                        Unit
                    }
                    else -> fallback(method)
                }
            }
        }

        fun epgDao(): EpgDao = proxy(EpgDao::class.java) { method, args ->
            synchronized(lock) {
                when (method.name) {
                    "upsertChannels" -> Unit
                    "upsertProgrammes" -> {
                        @Suppress("UNCHECKED_CAST")
                        programmes += args[0] as List<EpgProgrammeEntity>
                        Unit
                    }
                    else -> fallback(method)
                }
            }
        }
    }

    private fun session(provider: ProviderId) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("token" to "test")),
        issuedAtEpochMillis = 1_000,
    )

    private fun source(id: Long = 0, provider: ProviderId) = SourceEntity(
        id = id,
        name = provider.name,
        type = SourceType.M3U,
        url = providerSourceUrl(provider),
        syncLive = true,
        createdAt = 0,
    )

    private fun channel(id: String, name: String) = ProviderChannel(
        id = id,
        name = name,
        category = null,
        guideId = null,
    )

    private class Harness(
        val manager: ProviderSessionManager,
        val store: FakeStore,
        val defaultSource: MutableStateFlow<Long>,
        val scope: CoroutineScope,
        val sync: ProviderRoomSync,
    ) {
        fun close() = scope.cancel()
    }

    private fun harness(
        store: FakeStore,
        active: ProviderId,
        default: Long,
        catalogs: List<FakeCatalog>,
        extraSessions: List<ProviderId> = emptyList(),
        transactionGate: CompletableDeferred<Unit>? = null,
        transactionEntered: AtomicBoolean? = null,
    ): Harness {
        val providers = (listOf(active) + extraSessions).distinct()
        val manager = ProviderSessionManager(
            FakeRepository(
                ProviderSessionSnapshot(
                    activeProvider = active,
                    sessions = providers.associateWith(::session),
                ),
            ),
        )
        val defaultSource = MutableStateFlow(default)
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val sync = ProviderRoomSync(
            providerLabel = { it.name },
            manager = manager,
            catalogSources = catalogs,
            sourceDao = store.sourceDao(),
            channelDao = store.channelDao(),
            categoryDao = store.categoryDao(),
            epgDao = store.epgDao(),
            activeProfileId = MutableStateFlow(profileId),
            defaultSourceId = defaultSource,
            setDefaultSource = { defaultSource.value = it },
            transaction = { block ->
                transactionEntered?.set(true)
                transactionGate?.await()
                block()
            },
            scope = scope,
            io = Dispatchers.IO,
            today = { LocalDate.of(2026, 12, 5) },
        )
        sync.start()
        return Harness(manager, store, defaultSource, scope, sync)
    }

    private suspend fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(20)
        }
    }

    @Test
    fun `sign out clears the stale default but retains the provider rows`() = runBlocking {
        val store = FakeStore()
        val known = store.addSource(source(provider = ProviderId.JIOTV))
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val harness = harness(store, ProviderId.JIOTV, known.id, listOf(catalog))
        try {
            await { store.channelSnapshot().any { it.name == "A1" } }
            assertEquals(known.id, harness.defaultSource.value)

            harness.manager.logout(ProviderId.JIOTV)
            await { harness.defaultSource.value == -1L }

            assertTrue(store.sourceSnapshot().any { providerOfSourceUrl(it.url) == ProviderId.JIOTV })
            assertTrue(store.channelSnapshot().any { it.name == "A1" })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `signing out never clears an ordinary playlist default`() = runBlocking {
        val store = FakeStore()
        val ordinary = store.addSource(
            SourceEntity(
                name = "My library",
                type = SourceType.M3U,
                url = "https://playlist.example/library.m3u",
                syncLive = true,
                createdAt = 0,
            ),
        )
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val harness = harness(store, ProviderId.JIOTV, ordinary.id, listOf(catalog))
        try {
            await { store.channelSnapshot().any { it.name == "A1" } }
            // The user chose the ordinary playlist as the active filter after the provider projected.
            harness.defaultSource.value = ordinary.id
            harness.manager.logout(ProviderId.JIOTV)
            delay(250)
            assertEquals(ordinary.id, harness.defaultSource.value)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `an unrelated pending login edit does not restart the active projection`() = runBlocking {
        val store = FakeStore()
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val harness = harness(
            store,
            ProviderId.JIOTV,
            default = -1L,
            catalogs = listOf(catalog),
            extraSessions = listOf(ProviderId.FASTWAY),
        )
        try {
            await { catalog.channelCalls.get() == 1 }
            val pending = harness.manager.beginLogin(ProviderId.FASTWAY, ProviderLoginMethod.PASSWORD)
            harness.manager.setPendingAccounts(ProviderId.FASTWAY, pending.flowId, emptyList())
            harness.manager.cancelPendingLogin(ProviderId.FASTWAY)

            delay(300)
            assertEquals(1, catalog.channelCalls.get())
            assertTrue(store.channelSnapshot().any { it.name == "A1" })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `a repeated projection updates rows in place instead of replacing their local ids`() = runBlocking {
        val store = FakeStore()
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val harness = harness(store, ProviderId.JIOTV, default = -1L, catalogs = listOf(catalog))
        try {
            await { catalog.channelCalls.get() == 1 && store.channelSnapshot().isNotEmpty() }
            val first = store.channelSnapshot().single { it.remoteId == "a1" }
            val firstSource = store.sourceSnapshot().single { providerOfSourceUrl(it.url) == ProviderId.JIOTV }

            harness.sync.retry()
            await { catalog.channelCalls.get() == 2 && store.channelSnapshot().count { it.remoteId == "a1" } == 1 }

            val second = store.channelSnapshot().single { it.remoteId == "a1" }
            assertEquals(first.id, second.id)
            assertEquals(firstSource.id, second.sourceId)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `signing out during an in-flight catalogue read publishes no channels and clears the default`() = runBlocking {
        val store = FakeStore()
        val known = store.addSource(source(provider = ProviderId.JIOTV))
        val gate = CompletableDeferred<Unit>()
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")), gate)
        val harness = harness(store, ProviderId.JIOTV, known.id, listOf(catalog))
        try {
            await { catalog.channelsStarted.get() }
            harness.manager.logout(ProviderId.JIOTV)
            gate.complete(Unit)

            await { harness.defaultSource.value == -1L }
            delay(250)
            assertFalse(store.channelSnapshot().any { it.name == "A1" })
            // The source row is retained for a future re-login; only its visibility and default change.
            assertTrue(store.sourceSnapshot().any { providerOfSourceUrl(it.url) == ProviderId.JIOTV })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `switching during the guide fill does not commit the old provider guide`() = runBlocking {
        val store = FakeStore()
        val guideGate = CompletableDeferred<Unit>()
        val oldCatalog = FakeCatalog(
            ProviderId.JIOTV,
            listOf(ProviderChannel(id = "a1", name = "A1", guideId = "g1")),
            guideGate = guideGate,
            programmes = listOf(
                ProviderProgramme(
                    channelId = "a1",
                    title = "Old provider show",
                    startMillis = 1_000,
                    endMillis = 2_000,
                ),
            ),
        )
        val newCatalog = FakeCatalog(ProviderId.AIRTEL_XSTREAM, listOf(channel("b1", "B1")))
        val harness = harness(
            store,
            ProviderId.JIOTV,
            default = -1L,
            catalogs = listOf(oldCatalog, newCatalog),
            extraSessions = listOf(ProviderId.AIRTEL_XSTREAM),
        )
        try {
            await { oldCatalog.guideStarted.get() }
            val oldSource = store.sourceSnapshot().first { providerOfSourceUrl(it.url) == ProviderId.JIOTV }
            harness.defaultSource.value = oldSource.id
            harness.manager.switchActive(ProviderId.AIRTEL_XSTREAM)
            guideGate.complete(Unit)

            await { store.channelSnapshot().any { it.name == "B1" } }
            delay(250)
            assertTrue(store.programmeSnapshot().none { it.title == "Old provider show" })
            val newSource = store.sourceSnapshot().first {
                providerOfSourceUrl(it.url) == ProviderId.AIRTEL_XSTREAM
            }
            assertEquals(newSource.id, harness.defaultSource.value)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `a switch that lands while the Room transaction is committing leaves a coherent active provider`() = runBlocking {
        val store = FakeStore()
        val transactionGate = CompletableDeferred<Unit>()
        val transactionEntered = AtomicBoolean(false)
        val oldCatalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val newCatalog = FakeCatalog(ProviderId.AIRTEL_XSTREAM, listOf(channel("b1", "B1")))
        val harness = harness(
            store,
            ProviderId.JIOTV,
            default = -1L,
            catalogs = listOf(oldCatalog, newCatalog),
            extraSessions = listOf(ProviderId.AIRTEL_XSTREAM),
            transactionGate = transactionGate,
            transactionEntered = transactionEntered,
        )
        try {
            await { transactionEntered.get() }
            val oldSource = store.sourceSnapshot().first { providerOfSourceUrl(it.url) == ProviderId.JIOTV }
            harness.defaultSource.value = oldSource.id
            harness.manager.switchActive(ProviderId.AIRTEL_XSTREAM)
            transactionGate.complete(Unit)

            await { store.channelSnapshot().any { it.name == "B1" } }
            // The cancelled pass's write cannot be interrupted mid-transaction, so its retained row
            // may commit; consumers must see only the new active provider, and the default must follow.
            assertTrue(store.channelSnapshot().any { it.name == "A1" })
            val newSource = store.sourceSnapshot().first {
                providerOfSourceUrl(it.url) == ProviderId.AIRTEL_XSTREAM
            }
            await { harness.defaultSource.value == newSource.id }
            assertEquals(newSource.id, harness.defaultSource.value)
            val visible = providerVisibleSources(
                kotlinx.coroutines.flow.flowOf(
                    tv.own.owntv.core.repository.ActiveProfileSources(profileId, store.sourceSnapshot()),
                ),
                harness.manager,
            ).first()
            assertEquals(
                listOf(newSource.id),
                visible.sources.filter { providerOfSourceUrl(it.url) != null }.map { it.id },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `signing out an inactive provider leaves the active projection and default alone`() = runBlocking {
        val store = FakeStore()
        val catalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")))
        val harness = harness(
            store,
            ProviderId.JIOTV,
            default = -1L,
            catalogs = listOf(catalog),
            extraSessions = listOf(ProviderId.AIRTEL_XSTREAM),
        )
        try {
            await { catalog.channelCalls.get() == 1 && store.channelSnapshot().any { it.name == "A1" } }
            // The user's All-playlists choice is not replaced just because a provider projected.
            val activeDefault = harness.defaultSource.value
            assertEquals(-1L, activeDefault)
            harness.manager.logout(ProviderId.AIRTEL_XSTREAM)
            delay(300)
            assertEquals(1, catalog.channelCalls.get())
            assertEquals(activeDefault, harness.defaultSource.value)
            assertTrue(store.channelSnapshot().any { it.name == "A1" })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `switching during an in-flight projection discards the old provider rows`() = runBlocking {
        val store = FakeStore()
        val gate = CompletableDeferred<Unit>()
        val oldCatalog = FakeCatalog(ProviderId.JIOTV, listOf(channel("a1", "A1")), gate)
        val newCatalog = FakeCatalog(ProviderId.AIRTEL_XSTREAM, listOf(channel("b1", "B1")))
        val harness = harness(
            store,
            ProviderId.JIOTV,
            default = -1L,
            catalogs = listOf(oldCatalog, newCatalog),
            extraSessions = listOf(ProviderId.AIRTEL_XSTREAM),
        )
        try {
            await { oldCatalog.channelsStarted.get() }
            val oldSource = store.sourceSnapshot().first { providerOfSourceUrl(it.url) == ProviderId.JIOTV }
            harness.defaultSource.value = oldSource.id
            harness.manager.switchActive(ProviderId.AIRTEL_XSTREAM)
            gate.complete(Unit)

            await { store.channelSnapshot().any { it.name == "B1" } }
            assertFalse(store.channelSnapshot().any { it.name == "A1" })

            val newSource = store.sourceSnapshot().first {
                providerOfSourceUrl(it.url) == ProviderId.AIRTEL_XSTREAM
            }
            // Room commits channels before the provider-owned default is published.
            await { harness.defaultSource.value == newSource.id }
            assertEquals(newSource.id, harness.defaultSource.value)
        } finally {
            harness.close()
        }
    }
}

private fun <T : Any> proxy(type: Class<T>, handler: (Method, Array<out Any?>) -> Any?): T {
    @Suppress("UNCHECKED_CAST")
    return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, args ->
        when (method.name) {
            "toString" -> "Fake${type.simpleName}"
            "hashCode" -> System.identityHashCode(instance)
            "equals" -> instance === args?.firstOrNull()
            else -> handler(method, args ?: emptyArray())
        }
    } as T
}

private fun fallback(method: Method): Any? = when {
    method.returnType == Void.TYPE -> Unit
    method.returnType == Boolean::class.javaPrimitiveType -> false
    method.returnType == Int::class.javaPrimitiveType -> 0
    method.returnType == Long::class.javaPrimitiveType -> 0L
    method.returnType.name.startsWith("kotlinx.coroutines.flow.Flow") -> emptyFlow<Any?>()
    else -> null
}
