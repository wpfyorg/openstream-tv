package tv.own.owntv.features.live

import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.player.resolveDirectTuneCandidate

internal sealed interface LineupNumberMatch {
    data class One(val channel: ChannelEntity) : LineupNumberMatch
    data class Many(val count: Int) : LineupNumberMatch
    data object None : LineupNumberMatch
}

/** Dial persisted numbers, not list positions. Prefer the current source; never pick an arbitrary duplicate. */
internal suspend fun lookupLineupNumber(
    currentSource: Long,
    sources: List<Long>,
    number: Int,
    zapContext: List<ChannelEntity>,
    find: suspend (List<Long>, Int) -> List<ChannelEntity>,
    visible: suspend (ChannelEntity) -> Boolean,
): LineupNumberMatch {
    if (currentSource !in sources) return LineupNumberMatch.None
    suspend fun match(ids: List<Long>): LineupNumberMatch {
        if (ids.isEmpty()) return LineupNumberMatch.None
        val candidates = find(ids, number).filter { visible(it) }
        if (candidates.isEmpty()) return LineupNumberMatch.None
        if (candidates.size == 1) return LineupNumberMatch.One(candidates.single())
        val id = resolveDirectTuneCandidate(candidates.map { it.id }, zapContext.mapTo(HashSet()) { it.id })
        return candidates.firstOrNull { it.id == id }?.let(LineupNumberMatch::One)
            ?: LineupNumberMatch.Many(candidates.size)
    }
    val local = match(listOf(currentSource))
    return if (local == LineupNumberMatch.None) match(sources.filter { it != currentSource }) else local
}
