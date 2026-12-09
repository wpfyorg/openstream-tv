package tv.own.owntv.providers.sync

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionRead
import tv.own.owntv.providers.ProviderSessionRepository
import tv.own.owntv.providers.ProviderSessionSnapshot
import tv.own.owntv.providers.ProviderSessionWrite

class ProviderSourceFilterTest {

    private class FakeRepository(var snapshot: ProviderSessionSnapshot) : ProviderSessionRepository {
        override fun read(): ProviderSessionRead = ProviderSessionRead.Loaded(snapshot)

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            this.snapshot = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private fun session(provider: ProviderId) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("token" to "test")),
        issuedAtEpochMillis = 1_000,
    )

    private fun source(id: Long, url: String) = SourceEntity(
        id = id,
        name = "source-$id",
        type = SourceType.M3U,
        url = url,
        syncLive = true,
        createdAt = 0,
    )

    @Test
    fun `new provider projection adopts the pending source selection only`() {
        assertTrue(shouldAdoptProviderDefault(SOURCE_SWITCH_PENDING_ID, 42L, emptySet()))
        assertTrue(shouldAdoptProviderDefault(7L, 42L, setOf(7L)))
        assertFalse(shouldAdoptProviderDefault(-1L, 42L, emptySet()))
        assertFalse(shouldAdoptProviderDefault(12L, 42L, emptySet()))
        assertFalse(shouldAdoptProviderDefault(42L, 42L, setOf(42L)))
    }

    @Test
    fun `only the active provider projection is visible while retained rows stay in Room`() = runBlocking {
        val manager = ProviderSessionManager(
            FakeRepository(
                ProviderSessionSnapshot(
                    activeProvider = ProviderId.JIOTV,
                    sessions = mapOf(
                        ProviderId.JIOTV to session(ProviderId.JIOTV),
                        ProviderId.AIRTEL_XSTREAM to session(ProviderId.AIRTEL_XSTREAM),
                    ),
                ),
            ),
        )
        manager.restore()

        val ordinary = source(1, "https://playlist.example/local.m3u")
        val jio = source(2, providerSourceUrl(ProviderId.JIOTV))
        val airtel = source(3, providerSourceUrl(ProviderId.AIRTEL_XSTREAM))
        val all = ActiveProfileSources(7, listOf(ordinary, jio, airtel))

        val visible = providerVisibleSources(flowOf(all), manager).first()
        assertEquals(listOf(1L, 2L), visible.sources.map { it.id })
        assertEquals(listOf(1L, 2L), visible.liveSourceIds)

        manager.switchActive(ProviderId.AIRTEL_XSTREAM)
        val switched = providerVisibleSources(flowOf(all), manager).first()
        assertEquals(listOf(1L, 3L), switched.sources.map { it.id })

        manager.logout(ProviderId.AIRTEL_XSTREAM)
        val signedOut = providerVisibleSources(flowOf(all), manager).first()
        assertEquals(listOf(1L), signedOut.sources.map { it.id })
    }

    @Test
    fun `independent local media and ordinary playlist rows survive provider filtering`() = runBlocking {
        val manager = ProviderSessionManager(
            FakeRepository(
                ProviderSessionSnapshot(
                    activeProvider = ProviderId.JIOTV,
                    sessions = mapOf(ProviderId.JIOTV to session(ProviderId.JIOTV)),
                ),
            ),
        )
        manager.restore()

        val localMovies = source(10, "local://movies").copy(
            name = "Local films",
            syncLive = false,
            syncMovies = true,
            syncSeries = false,
        )
        val localSeries = source(11, "local://series").copy(
            name = "Local shows",
            syncLive = false,
            syncMovies = false,
            syncSeries = true,
        )
        val playlist = source(12, "https://playlist.example/library.m3u").copy(
            syncMovies = false,
            syncSeries = false,
        )
        val jio = source(13, providerSourceUrl(ProviderId.JIOTV)).copy(
            syncMovies = false,
            syncSeries = false,
        )
        val airtel = source(14, providerSourceUrl(ProviderId.AIRTEL_XSTREAM)).copy(
            syncMovies = false,
            syncSeries = false,
        )
        val all = ActiveProfileSources(7, listOf(localMovies, localSeries, playlist, jio, airtel))

        val visible = providerVisibleSources(flowOf(all), manager).first()
        assertEquals(listOf(10L, 11L, 12L, 13L), visible.sources.map { it.id })
        assertEquals(listOf(10L, 11L, 12L, 13L), visible.sourceIds)
        // A signed-out provider still has no live rows, but every non-live row remains independent.
        assertEquals(listOf(10L), visible.movieSourceIds)
        assertEquals(listOf(11L), visible.seriesSourceIds)

        manager.logout(ProviderId.JIOTV)
        val signedOut = providerVisibleSources(flowOf(all), manager).first()
        assertEquals(listOf(10L, 11L, 12L), signedOut.sources.map { it.id })
        assertEquals(listOf(10L), signedOut.movieSourceIds)
        assertEquals(listOf(11L), signedOut.seriesSourceIds)
    }

    @Test
    fun `provider channel visibility follows the active provider and keeps ordinary channels`() {
        val providerStream = providerChannelStream(ProviderId.JIOTV, "42")
        val ordinaryStream = "https://cdn.example/live.m3u8"

        assertTrue(
            isProviderChannelVisible(providerStream, providerSourceUrl(ProviderId.JIOTV), ProviderId.JIOTV),
        )
        assertFalse(
            isProviderChannelVisible(providerStream, providerSourceUrl(ProviderId.JIOTV), ProviderId.AIRTEL_XSTREAM),
        )
        assertFalse(
            isProviderChannelVisible(providerStream, providerSourceUrl(ProviderId.JIOTV), null),
        )
        // A retained channel row whose source row is already gone is still identified by its marker.
        assertFalse(isProviderChannelVisible(providerStream, null, ProviderId.AIRTEL_XSTREAM))
        assertTrue(isProviderChannelVisible(ordinaryStream, null, ProviderId.AIRTEL_XSTREAM))
        assertTrue(isProviderChannelVisible(ordinaryStream, "https://playlist.example/local.m3u", null))

        assertTrue(isProviderPlaybackAllowed(null, null))
        assertTrue(isProviderPlaybackAllowed(null, ProviderId.JIOTV))
        assertTrue(isProviderPlaybackAllowed(ProviderId.JIOTV, ProviderId.JIOTV))
        assertFalse(isProviderPlaybackAllowed(ProviderId.JIOTV, ProviderId.AIRTEL_XSTREAM))
        assertFalse(isProviderPlaybackAllowed(ProviderId.JIOTV, null))
    }
}
