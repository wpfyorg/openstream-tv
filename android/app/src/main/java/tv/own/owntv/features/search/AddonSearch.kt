package tv.own.owntv.features.search

import tv.own.owntv.core.database.entity.ChannelEntity

/** Case-insensitive local name matching; deliberately ignores Live browse facets and makes no requests. */
internal fun addonSearchMatches(channels: List<ChannelEntity>, query: String): List<ChannelEntity> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList()
    return channels.filter { it.name.contains(term, ignoreCase = true) }
}
