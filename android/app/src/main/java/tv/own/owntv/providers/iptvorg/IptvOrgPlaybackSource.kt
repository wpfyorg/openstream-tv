package tv.own.owntv.providers.iptvorg

import kotlinx.coroutines.CancellationException
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackResolutionException
import tv.own.owntv.providers.playback.ProviderPlaybackSource

/**
 * Resolves a projected iptv-org channel id to the public HLS/DASH manifest selected by the parser.
 *
 * Normal tunes use the catalogue snapshot the sync just populated, so they perform no provider I/O.
 * If a persisted channel id predates the cache, one bounded feed refresh is attempted; the resolver
 * never probes the channel's manifest or tries alternate URLs in the background. A guest session has
 * no credentials to refresh, and [NativePlayback] is returned with no headers, key request or DRM,
 * so the fixed public feed can never carry account material or act as a private endpoint.
 */
internal class IptvOrgPlaybackSource(
    private val catalog: IptvOrgCatalog,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.IPTV_ORG

    /**
     * The last snapshot fetched by a cold retained-row lookup. It never becomes the catalogue's
     * committed cache; it only prevents repeated multi-megabyte feed reads while the Room projection
     * has not published anything yet. Once a committed snapshot exists it wins and this is ignored.
     */
    @Volatile
    private var fallback: List<IptvOrgCatalogEntry>? = null

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        if (session.provider != provider) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        if (session.isExpiredAt(System.currentTimeMillis())) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        val id = channelId.trim()
        if (id.isEmpty()) throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)

        val cached = try {
            val committed = catalog.entries(forceRefresh = false)
            committed.firstOrNull { it.channel.id == id } ?: if (committed.isEmpty()) {
                // Cold start with retained rows and no committed snapshot: use the last fallback,
                // or fetch once and keep it as a lookup cache without publishing it. An empty
                // refresh must not erase a populated fallback.
                fallback?.firstOrNull { it.channel.id == id }
                    ?: run {
                        val fetched = catalog.entries(forceRefresh = true)
                        if (fetched.isNotEmpty()) fallback = fetched
                        fetched.firstOrNull { it.channel.id == id }
                    }
            } else {
                // A committed catalogue missing this id is stale: one bounded refresh, as before.
                catalog.entries(forceRefresh = true).firstOrNull { it.channel.id == id }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val entry = cached ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)

        return NativePlayback(
            manifestUrl = entry.manifestUrl,
            protocol = entry.protocol,
        )
    }
}
