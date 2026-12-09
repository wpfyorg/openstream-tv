package tv.own.owntv.features.search

import tv.own.owntv.core.database.entity.ChannelEntity

/** Selects only the authorized add-on projection for Jump to → Channels. */
internal fun addonCuratedChannels(
    addonSelected: Boolean,
    channelsIntent: Boolean,
    channels: List<ChannelEntity>,
): List<ChannelEntity> = if (addonSelected && channelsIntent) channels else emptyList()

/** Case-insensitive local name matching; deliberately ignores Live browse facets and makes no requests. */
internal fun addonSearchMatches(channels: List<ChannelEntity>, query: String): List<ChannelEntity> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList()
    return channels.filter { it.name.contains(term, ignoreCase = true) }
}
