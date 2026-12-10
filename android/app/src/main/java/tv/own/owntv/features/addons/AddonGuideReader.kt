package tv.own.owntv.features.addons

import tv.own.owntv.core.live.EpgNowNext
import tv.own.owntv.core.parser.XtEpgEntry

/** Add-on schedules never enter or query the provider/playlist EPG tables. */
internal class AddonGuideReader(private val guides: AddonPresetGuides) {
    val changes = guides.changes

    suspend fun schedules(
        data: AddonChannelData,
        profile: Long,
        candidates: Map<Long, Map<String, String>>,
        now: Long,
        nextWindowMs: Long = 0,
        windowStartMs: Long = now,
    ): Map<Long, List<AddonGuideProgramme>> {
        if (candidates.isEmpty()) return emptyMap()
        val revision = changes.value
        val presets = candidates.values.flatMap { it.keys }.toSet()
        val generations = guides.generations(data, profile, presets)
        if (generations.isEmpty() || revision != changes.value) return emptyMap()
        return addonSchedulesFor(candidates, data.presets.map { it.id }, generations, now, nextWindowMs, windowStartMs)
    }
}

internal fun addonSchedulesFor(
    candidates: Map<Long, Map<String, String>>,
    priority: List<String>,
    generations: Map<String, AddonGuideGeneration>,
    now: Long,
    nextWindowMs: Long = 0,
    windowStartMs: Long = now,
): Map<Long, List<AddonGuideProgramme>> {
    return candidates.mapNotNull { (row, bindings) ->
        val choices = priority.mapNotNull { preset ->
            val id = bindings[preset] ?: return@mapNotNull null
            generations[preset]?.byChannel?.get(id)
                ?.filter { it.stopMs > windowStartMs && it.startMs <= now + nextWindowMs }?.takeIf { it.isNotEmpty() }
        }
        val preferred = choices.firstOrNull { it.any { p -> p.startMs <= now && now < p.stopMs } } ?: choices.firstOrNull()
        preferred?.let { row to it.sortedBy { p -> p.startMs } }
    }.toMap()
}

internal fun List<AddonGuideProgramme>.addonNowNext(now: Long): EpgNowNext? {
    val current = lastOrNull { it.startMs <= now && now < it.stopMs }
    val upcoming = filter { it.startMs >= (current?.stopMs ?: now) && it.startMs > now }.take(5)
    if (current == null && upcoming.isEmpty()) return null
    return EpgNowNext(current?.toAddonProgramme(), upcoming.firstOrNull()?.toAddonProgramme(),
        upcoming.drop(1).map { it.toAddonProgramme() }, null, null, null)
}

internal fun AddonGuideProgramme.toAddonProgramme() = XtEpgEntry(title, description, startMs, stopMs, 0)
