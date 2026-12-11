package tv.own.owntv.features.live

import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Stable provider-order fallback for channel projections that combine sources.
 *
 * Source order is the profile's playlist order, not the database primary key. Within a source,
 * `sortOrder` is populated from the provider's catalogue sequence; channel number is only a
 * tie-breaker when two rows share that position. Equal/missing provider metadata keeps the
 * caller's existing order rather than silently sorting by channel name or Room id.
 */
internal fun providerChannelOrder(
    channels: List<ChannelEntity>,
    sourceOrder: List<Long>,
): List<ChannelEntity> {
    val sourceRank = sourceOrder.withIndex().associate { it.value to it.index }
    return channels.withIndex()
        .sortedWith(
            compareBy<IndexedValue<ChannelEntity>>(
                { sourceRank[it.value.sourceId] ?: Int.MAX_VALUE },
                { it.value.sortOrder.takeIf { position -> position >= 0 } ?: Int.MAX_VALUE },
                { it.value.number ?: Int.MAX_VALUE },
                { it.index },
            ),
        )
        .map { it.value }
}

/** Favorites float ahead of the provider order without disturbing the chosen order inside either set. */
internal fun favoriteFirstProviderOrder(
    channels: List<ChannelEntity>,
    sourceOrder: List<Long>,
    favoriteIds: Set<Long>,
): List<ChannelEntity> = providerChannelOrder(channels, sourceOrder)
    .withIndex()
    .sortedWith(compareBy<IndexedValue<ChannelEntity>>({ it.value.id !in favoriteIds }, { it.index }))
    .map { it.value }
