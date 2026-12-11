package tv.own.owntv.providers.iptvorg

import okhttp3.HttpUrl
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * One logical channel and the single public manifest selected for it.
 *
 * Alternate entries for the same logical channel are reduced while parsing; unrelated channels that
 * merely share a display name (different `tvg-id`, or a different group when there is no id) stay
 * separate. [manifestUrl] is redacted by [toString] for the same reason [tv.own.owntv.providers.playback.NativePlayback]
 * redacts it.
 */
internal data class IptvOrgCatalogEntry(
    val channel: ProviderChannel,
    val manifestUrl: HttpUrl,
    val protocol: PlaybackProtocol,
    val tvgId: String? = null,
) {
    override fun toString(): String =
        "IptvOrgCatalogEntry(id=${channel.id}, protocol=$protocol, manifestUrl=<redacted>)"
}

/**
 * The process-local view of the official iptv-org feed.
 *
 * [entries] never performs provider I/O for a cached read. A caller that needs fresh data (the
 * catalogue sync) asks for a forced refresh; the playback resolver first uses the cache and only
 * refreshes once when a persisted channel id is not present. Forced refreshes are coalesced behind
 * the feed's short freshness/backoff window, so rapid repeats do not each reread the feed. That
 * keeps normal tunes network-free and makes a missing id at most one bounded feed read.
 */
internal interface IptvOrgCatalog {
    suspend fun entries(forceRefresh: Boolean = false): List<IptvOrgCatalogEntry>

    /**
     * Makes the snapshot returned by [entries] available to cached playback lookups. The catalogue
     * sync calls this only after its Room rows committed, so a failed write cannot strand a visible
     * retained channel without a resolvable entry.
     */
    suspend fun publish(snapshot: List<IptvOrgCatalogEntry>) = Unit
}

/**
 * Fixed ceilings for the public feed. The current index is roughly 11.5k entries and 2.6 MiB, so
 * these leave room for growth while still bounding memory and work on a TV box.
 */
internal data class IptvOrgLimits(
    val maxBytes: Long = 8L * 1024L * 1024L,
    val maxLines: Int = 200_000,
    val maxChannels: Int = 20_000,
) {
    init {
        require(maxBytes > 0)
        require(maxLines > 0)
        require(maxChannels > 0)
    }
}
