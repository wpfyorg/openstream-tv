package tv.own.owntv.features.epg

/**
 * Which stored guide rows may answer for the currently selected source.
 *
 * Guide reads are keyed by XMLTV/EPG id alone, which is right when there is no source filter: one
 * playlist's `xmltv.php` can legitimately cover another playlist's channels. But once a source is
 * selected, an unrelated playlist that happens to carry the same XMLTV id must not take the row
 * over — the guide must describe the channels of the source the user chose.
 *
 * The selected source's own id is always allowed (an Xtream/M3U bulk guide, or a native provider's
 * projection guide, writes rows under its own source id). Standalone XMLTV feeds keep their
 * explicit role and remain available by their negative EPG-source ids. Other playlist/projection
 * ids are excluded.
 *
 * Returns null when the selection is "All" or no longer points at a known source: the caller then
 * keeps the existing unfiltered read, which is the merged-view behaviour.
 */
internal fun scopedGuideSourceIds(
    selectedSourceId: Long,
    sourceIds: Collection<Long>,
    epgSourceIds: Collection<Long>,
): Set<Long>? {
    // The pending sentinel is not the merged All view: while a first provider projection is
    // being built, no playlist-owned guide row is eligible to answer.
    if (selectedSourceId == tv.own.owntv.providers.sync.SOURCE_SWITCH_PENDING_ID) return emptySet()
    if (selectedSourceId <= 0L || selectedSourceId !in sourceIds) return null
    return buildSet {
        add(selectedSourceId)
        addAll(epgSourceIds)
    }
}

/** True when [sourceId] may answer a scoped guide read. Null [allowed] means no scope. */
internal fun sourceAllowedInGuide(allowed: Set<Long>?, sourceId: Long): Boolean =
    allowed == null || sourceId in allowed
