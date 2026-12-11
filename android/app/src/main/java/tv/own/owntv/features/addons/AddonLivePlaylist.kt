package tv.own.owntv.features.addons

import java.nio.ByteBuffer
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tv.own.owntv.core.database.entity.ChannelEntity

/** A source selected in Live TV. These are display rows, never Room inserts or stream URLs. */
internal class AddonLivePlaylist(
    val snapshot: AddonPlaylistSnapshot,
    val rows: Map<Long, AddonCombinedRow>,
    val channels: List<ChannelEntity>,
    val facets: Map<Long, AddonChannelFacets>,
    val dataRelease: Long,
    private val topics: Map<Long, Set<AddonLiveTopic>>,
) {
    fun filtered(query: String, filters: AddonLiveFilters, topic: AddonLiveTopic? = null): List<ChannelEntity> = channels.filter { channel ->
        val channelTopics = topics.getValue(channel.id)
        (topic == null || if (topic == AddonLiveTopic.UNCLASSIFIED) channelTopics.isEmpty() else topic in channelTopics) &&
            (query.isEmpty() || channel.name.contains(query, ignoreCase = true)) && filters.includes(facets.getValue(channel.id))
    }

    /** Numbers belong to the published combined list, never the current search or facet filter. */
    fun channelAtNumber(number: Int): ChannelEntity? =
        if (number in 1..channels.size) channels[number - 1].takeIf { it.number == number } else null

    fun topicOptions(): Set<AddonLiveTopic> = topics.values.flatMapTo(linkedSetOf()) {
        it.ifEmpty { setOf(AddonLiveTopic.UNCLASSIFIED) }
    }

    fun options(): AddonChannelFacets = AddonChannelFacets(
        groups = facets.values.flatMapTo(linkedSetOf()) { it.groups.ifEmpty { setOf(UNKNOWN_FACET) } },
        countries = facets.values.flatMapTo(linkedSetOf()) { it.countries.ifEmpty { setOf(UNKNOWN_FACET) } },
        languages = facets.values.flatMapTo(linkedSetOf()) { it.languages.ifEmpty { setOf(UNKNOWN_FACET) } },
    )
    companion object {
        fun project(snapshot: AddonPlaylistSnapshot, entries: List<AddonEntry>, data: AddonChannelData = AddonChannelData.empty): AddonLivePlaylist {
            val rows = LinkedHashMap<Long, AddonCombinedRow>()
            val facets = HashMap<Long, AddonChannelFacets>()
            val topics = HashMap<Long, Set<AddonLiveTopic>>()
            val catalogNames = entries.flatMap { entry ->
                entry.manifest.catalogs.map { Triple(entry.manifest.id, it.type, it.id) to it.name }
            }.toMap()
            val hash = MessageDigest.getInstance("SHA-256")
            val channels = combinedRowsOf(snapshot.collection.groups, entries).mapIndexed { index, row ->
                // Negative IDs belong only to these ephemeral rows. Keep a channel's focus/zap
                // identity across refreshes even when another channel was inserted before it.
                val bytes = hash.digest(row.key.toByteArray(Charsets.UTF_8))
                var id = ByteBuffer.wrap(bytes).long or Long.MIN_VALUE
                while (id == -1L || id in rows) id = if (id == -1L) Long.MIN_VALUE else id + 1
                rows[id] = row
                val group = snapshot.collection.groups[index]
                val matched = data.match(row.name)
                // Public broadcaster editions never identify an event feed. Keep event rows
                // playable and visible, but do not attach a broadcaster's guide, artwork or topic.
                val verified = matched.takeUnless { group.conflicted || group.kind == AddonChannelKind.EVENT }
                val advertisedGroups = row.members.mapNotNullTo(linkedSetOf()) {
                    catalogNames[Triple(it.installId, it.catalogType, it.catalogId)]?.takeUnless { name -> name == UNKNOWN_FACET }
                }
                topics[id] = AddonLiveTopic.classify(verified, advertisedGroups, group.conflicted, group.kind)
                facets[id] = AddonChannelFacets(
                    groups = advertisedGroups,
                    countries = verified?.let { setOf(it.country) }.orEmpty(),
                    languages = verified?.languages.orEmpty(),
                    guide = verified?.guide.orEmpty(),
                )
                // Reviewed public art survives a cold start without persisting any catalogue URL.
                val logo = verified?.publicLogo ?: snapshot.collection.artwork[group.provenance].takeUnless { group.conflicted }
                ChannelEntity(
                    id = id, sourceId = 0L, categoryId = null, name = row.name, streamUrl = "",
                    logoUrl = logo, epgChannelId = null, number = index + 1, remoteId = null,
                    sortOrder = index, providerName = null, contentHash = row.name.hashCode(),
                )
            }
            return AddonLivePlaylist(snapshot, rows, channels, facets, data.release, topics)
        }
    }
}

// A private-use scalar stays valid in the Android preferences XML.
internal const val UNKNOWN_FACET = "\uE000"

internal data class AddonChannelFacets(
    val groups: Set<String> = emptySet(),
    val countries: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
    val guide: Map<String, String> = emptyMap(),
)

internal data class AddonLiveFilters(
    val groups: Set<String> = emptySet(),
    val countries: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
) {
    fun includes(facets: AddonChannelFacets) = matches(groups, facets.groups) &&
        matches(countries, facets.countries) && matches(languages, facets.languages)

    private fun matches(chosen: Set<String>, actual: Set<String>): Boolean =
        chosen.isEmpty() || if (actual.isEmpty()) UNKNOWN_FACET in chosen else actual.any { it in chosen }
}

/** Preserve only already advertised artwork, no additional /meta calls and no persistent URLs. */
internal fun addonLiveArtwork(vararg advertised: String?): String? = advertised.firstNotNullOfOrNull { candidate ->
    candidate?.takeIf { it.length <= 1024 }?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    }?.toString()
}
