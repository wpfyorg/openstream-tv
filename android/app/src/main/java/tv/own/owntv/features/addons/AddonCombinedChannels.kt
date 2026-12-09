package tv.own.owntv.features.addons

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bounds for one combined add-on channel collection. Every number here is a hard stop: reaching one
 * ends that read cleanly and is reported in the collection's status, never as a failure of the
 * whole list.
 */
internal object AddonCombinedLimits {
    const val QUICK_CANDIDATES = AddonLimits.MAX_LOADED_ITEMS
    const val QUICK_CATALOGS_PER_INSTALL = 4
    const val MAX_PAGES_PER_CATALOG = 12
    const val DEADLINE_MS = 60_000L
    const val PROCESS_DEADLINE_MS = 240_000L
    const val PROCESS_REQUESTS = 180
    // IDs can be much longer than display labels. Bound retained input independently of rows.
    const val MAX_RETAINED_CHARS = 8_000_000
    /** Cache codec's independent 16 MiB hard cap, with room for headers/status/bindings. */
    const val PROCESS_CACHE_BUDGET_BYTES = AddonPlaylistCacheCodec.MAX_BYTES - 64 * 1024
    const val MAX_VOLATILE_ARTWORK_CHARS = 1_000_000
    const val MAX_SEEN_PAGE_IDS = 12_000
}

/**
 * How one install's contribution to a combined collection ended. The names are the only text ever
 * shown for a source's outcome; no URL, host or response text is carried anywhere.
 */
internal enum class AddonCombinedSourceOutcome {
    /** Every eligible catalogue was paged to an observable end within budget. */
    COMPLETE,

    /** Paging did not advance: no advertised skip, an exactly repeated page, or no new rows. */
    UNPAGEABLE,

    /** A budget stopped the read early: rows, catalogues, pages, skip or the time deadline. */
    CAPPED,

    /**
     * Eligible rows were dropped because their request route could not be built within the URL
     * ceiling (too long, invalid, traversal or over-encoded). The rows are never kept and the
     * source is never labelled complete afterwards.
     */
    ROUTE_LIMITED,

    /** A catalogue read failed; the source contributed whatever was collected before that. */
    FAILED,
}

/**
 * What actually happened during one combined collection: fixed counts per outcome, plus the
 * installs that could not be enumerated at all. A list is [isComplete] only when nothing was
 * capped, unpaged, route-limited, failed or excluded — a full capped or unpageable response was
 * not read to an end, and a source whose rows were dropped never looks complete.
 */
internal data class AddonCombinedStatus(
    val complete: Int,
    val unpageable: Int,
    val capped: Int,
    val failed: Int,
    /** Installs whose eligible rows were dropped because their request route could not be built. */
    val routeLimited: Int,
    /** Installs whose TV catalogues all require a search this app will not auto-supply. */
    val searchOnly: Int,
    /** Installs whose TV catalogues all require a filter this app cannot set. */
    val unsupported: Int,
    val contributingInstalls: Int,
    val installedWithTv: Int,
) {
    val isComplete: Boolean
        get() = unpageable == 0 && capped == 0 && failed == 0 && routeLimited == 0 &&
            searchOnly == 0 && unsupported == 0
}

/**
 * The verified same-source (same-Bridge) namespace adapter.
 *
 * The Bridge reference encoder derives item ids from the plugin name and data URL — not from the
 * profile — so distinct installs of one deployment (several profiles on one HTTPS origin) publish
 * the same opaque id for the same channel. A token is issued only when that deployment contract is
 * verified from the install's own manifest data: the manifest URL is HTTPS on the deployment's
 * profile route `/u/<profile>/manifest.json`, the manifest advertises the documented id-prefix
 * family, and the row's opaque id actually uses that prefix. The token is a fixed-length digest of
 * the origin plus the catalogue and item route type: no origin, path or decoded id payload is ever
 * present in it, and the id itself is compared opaquely and never decoded, logged or persisted.
 * No host, profile or account identifier is hardcoded here; only the documented prefix family.
 */
internal object AddonBridgeIdentity {

    /** The Bridge reference encoder's documented id family prefix. */
    private const val FAMILY_PREFIX = AddonLimits.BRIDGE_ID_PREFIX
    private const val TOKEN_PREFIX = "bridge1-"

    /**
     * The verified same-deployment token for one install: a fixed-length digest of its origin, or
     * null when the deployment contract is not verified. Verified means the manifest URL is HTTPS
     * on the deployment's profile route `/u/<profile>/manifest.json` and the manifest advertises
     * the documented id-prefix family. The token carries no origin, path, profile or decoded id
     * payload, and is compared only in memory.
     */
    fun deploymentToken(entry: AddonEntry): String? {
        val url = try {
            AddonUrls.validateManifest(entry.url)
        } catch (_: AddonException) {
            return null
        }
        if (!url.isHttps) return null
        val segments = url.encodedPathSegments
        if (segments.size != 3 || segments[0] != "u" || segments[1].isBlank() || segments[2] != "manifest.json") {
            return null
        }
        if (entry.manifest.resources.none { resource -> resource.idPrefixes.any { it == FAMILY_PREFIX } }) return null
        return TOKEN_PREFIX + sha256Hex(url.scheme + "://" + url.host + ":" + url.port)
    }

    /** The namespace token for one row, or null when the deployment contract is not verified. */
    fun token(
        entry: AddonEntry,
        catalogType: String,
        catalogId: String,
        itemType: String,
        itemId: String,
    ): String? {
        if (!itemId.startsWith(FAMILY_PREFIX)) return null
        return deploymentToken(entry)?.let { deployment ->
            deployment + "-" + catalogType + "-" + catalogId + "-" + itemType
        }
    }

    private fun sha256Hex(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            builder.append(HEX[value ushr 4]).append(HEX[value and 0xf])
        }
        return builder.toString()
    }

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
}

/** One contributing source of a combined channel: the request identity plus the install's name. */
internal data class AddonCombinedSourceChoice(
    val provenance: AddonChannelProvenance,
    val sourceName: String,
) {
    /** The original item route type, requested verbatim when this choice is tuned. */
    val itemType: String get() = provenance.itemType

    /** The install-scoped opaque item id, requested verbatim when this choice is tuned. */
    val itemId: String get() = provenance.itemId
}

/**
 * One visible combined-list row: the chosen request identity plus every proven contributing row.
 * Rows without proof of equality stay separate rows, so every source choice here is proven to be
 * the same channel.
 */
internal data class AddonCombinedRow(
    val name: String,
    val matchedBy: AddonChannelMatch,
    val chosen: AddonChannelProvenance,
    /** Full provenance of every contributing row, chosen first then sorted: kept for diagnostics. */
    val members: List<AddonChannelProvenance>,
    /** One exposed choice per actual request route (install, item type, item id), chosen first. */
    val sources: List<AddonCombinedSourceChoice>,
) {
    val key: String get() = chosen.scopedRequestKey()
}

/** The result of one combined collection: de-duplicated groups plus the honest status. */
internal class AddonCombinedCollection(
    val groups: List<AddonChannelGroup>,
    val status: AddonCombinedStatus,
    /** Catalogue artwork is volatile: even HTTPS paths can contain secrets. Never serialize it. */
    val artwork: Map<AddonChannelProvenance, String> = emptyMap(),
)

/** Whether the TV section should offer the combined list for the currently installed sources. */
internal fun combinedChannelsAvailable(entries: List<AddonEntry>): Boolean =
    entries.count { entry -> entry.manifest.catalogs.any { it.type == "tv" } } >= 2

/**
 * Maps kernel groups to visible rows, resolving each member's install display name. The full
 * provenance of every contributing row is retained for diagnostics, but only **one choice per
 * actual request route** (install, item type, item id) is exposed: an item listed by one install
 * in several catalogues is the same stream request whichever catalogue named it, so it gets one
 * manual row and one Auto attempt — never duplicate buttons or duplicate fallback requests. The
 * kept provenance for a route is the first in the members list (chosen row first, then sorted),
 * so the choice never depends on the order rows arrived in.
 */
internal fun combinedRowsOf(groups: List<AddonChannelGroup>, entries: List<AddonEntry>): List<AddonCombinedRow> {
    val names = entries.associate { entry -> entry.manifest.id to entry.manifest.name }
    return groups.map { group ->
        val routes = LinkedHashMap<String, AddonChannelProvenance>()
        group.members.forEach { member ->
            val route = member.installId + "\u001F" + member.itemType + "\u001F" + member.itemId
            if (route !in routes) routes[route] = member
        }
        AddonCombinedRow(
            name = group.name,
            matchedBy = group.matchedBy,
            chosen = group.provenance,
            members = group.members,
            sources = routes.values.map { member ->
                AddonCombinedSourceChoice(member, names[member.installId] ?: member.installId)
            },
        )
    }
}

/**
 * Collects the combined live-TV channel list from every installed source's enumerable TV
 * catalogues, then de-duplicates it with [AddonChannelDeduper].
 *
 * The collection is bounded in every dimension and deterministic: installs and catalogues are read
 * in a deterministic order — enumerable catalogues shared across installs of one verified
 * same-Bridge deployment are read before unique ones, and first catalogues are interleaved across
 * installs so one slow install cannot eat the whole deadline — and the kernel's candidate ceiling
 * is water-filled across the participating catalogue reads (so one bulk 1,694-row response cannot
 * consume the whole budget and every install still progresses). Each page reuses the transport's
 * own byte ceiling and call timeout, and the whole run has a wall-clock deadline. A source's
 * failure, cap or unpageable read never stops the others. `skip` is sent only when a catalogue
 * advertises it, advances by the raw returned page length, and a page whose ordered fingerprint
 * repeats, or that contributes no new row identity at all, ends that catalogue as unpageable —
 * never as complete. Only an observable empty page proves an end; a page whose rows were all
 * filtered out or all invalid is not an end. Excluded catalogues are counted per install even
 * when that install has other enumerable catalogues.
 *
 * The caller's coroutine scope owns cancellation: leaving the screen stops the collection between
 * reads. Candidates carry identifiers only; no stream URL is ever requested here.
 */
internal data class AddonProcessProgress(val cataloguesVisited: Int, val cataloguesTotal: Int)

internal suspend fun collectCombinedChannels(
    source: AddonSource,
    entries: List<AddonEntry>,
    deadlineMs: Long = AddonCombinedLimits.DEADLINE_MS,
    processAll: Boolean = false,
    onProgress: (AddonProcessProgress) -> Unit = {},
): AddonCombinedCollection {
    val installs = entries.sortedBy { it.manifest.id }
    val searchOnly = sortedSetOf<String>()
    val unsupported = sortedSetOf<String>()
    val extraCapped = sortedSetOf<String>()
    val pairOutcomes = LinkedHashMap<Pair<String, String>, AddonCombinedSourceOutcome>()
    val maxCandidates = if (processAll) AddonChannelDedupeLimits.MAX_CANDIDATES else AddonCombinedLimits.QUICK_CANDIDATES
    val candidates = ArrayList<AddonChannelCandidate>(minOf(maxCandidates, AddonCombinedLimits.QUICK_CANDIDATES))
    var remaining = maxCandidates
    var remainingChars = AddonCombinedLimits.MAX_RETAINED_CHARS
    var remainingPersistedBytes = AddonCombinedLimits.PROCESS_CACHE_BUDGET_BYTES
    var requests = 0

    // Classify each install's enumerable TV catalogues, in a deterministic order. An excluded
    // catalogue (required search, required genre, or an extra this app cannot supply) is counted
    // even when the install has other enumerable catalogues, so the status never hides the fact
    // that part of that install could not be enumerated.
    data class Read(val entry: AddonEntry, val catalog: AddonCatalog)
    data class Plan(val entry: AddonEntry, val enumerable: List<AddonCatalog>)

    val plans = ArrayList<Plan>()
    var installedWithTv = 0
    for (entry in installs) {
        val installId = entry.manifest.id
        val tvCatalogs = entry.manifest.catalogs.filter { it.type == "tv" }
        if (tvCatalogs.isEmpty()) continue
        installedWithTv++
        val enumerable = tvCatalogs
            .filter { catalog -> catalog.unsupportedRequiredExtra == null && !catalog.requiresSearch && !catalog.requiresGenre }
            .sortedBy { it.id }
        val excluded = tvCatalogs.filter { catalog ->
            catalog.unsupportedRequiredExtra != null || catalog.requiresSearch || catalog.requiresGenre
        }
        if (excluded.any { it.requiresSearch }) searchOnly += installId
        if (excluded.any { it.requiresSearch.not() }) unsupported += installId
        if (enumerable.isNotEmpty()) plans += Plan(entry, enumerable)
    }

    // Rank enumerable catalogues shared across installs of one verified same-Bridge deployment
    // ahead of unique ones (shared count descending, catalogue id tiebreak). Same-deployment
    // installs publish overlapping channels, so a capped budget captures the mergeable overlap
    // first; a same-id catalogue of an unrelated deployment never inflates the rank.
    val deploymentTokens = installs.associate { entry -> entry.manifest.id to AddonBridgeIdentity.deploymentToken(entry) }
    val enumerableIds = plans.associate { plan -> plan.entry.manifest.id to plan.enumerable.map { it.id }.toSet() }
    fun sharedCount(entry: AddonEntry, catalogId: String): Int {
        val mine = deploymentTokens[entry.manifest.id] ?: return 0
        var count = 0
        for (plan in plans) {
            if (plan.entry.manifest.id == entry.manifest.id) continue
            val theirs = deploymentTokens[plan.entry.manifest.id] ?: continue
            if (theirs != mine) continue
            if (catalogId in enumerableIds.getValue(plan.entry.manifest.id)) count++
        }
        return count
    }

    val reads = ArrayList<Read>()
    val seenReads = HashSet<kotlin.Pair<String, String>>()
    val ranked = plans.map { plan ->
        plan.entry to plan.enumerable.sortedWith(
            compareByDescending<AddonCatalog> { catalog -> sharedCount(plan.entry, catalog.id) }
                .thenBy { it.id },
        )
    }
    val truncated = ranked.map { (entry, catalogs) ->
        val readCatalogs = if (processAll) catalogs else catalogs.take(AddonCombinedLimits.QUICK_CATALOGS_PER_INSTALL)
        if (readCatalogs.size < catalogs.size) extraCapped += entry.manifest.id
        entry to readCatalogs
    }
    // Interleave catalogue reads across installs (each install's first catalogue before any
    // install's second), so one slow install's catalogue group cannot eat the whole deadline
    // before every other install's first catalogue was read.
    val maxPerInstall = truncated.maxOfOrNull { it.second.size } ?: 0
    for (index in 0 until maxPerInstall) {
        truncated.forEach { (entry, catalogs) ->
            catalogs.getOrNull(index)?.let { catalog ->
                if (seenReads.add(entry.manifest.id to catalog.id)) reads += Read(entry, catalog)
            }
        }
    }

    val artwork = HashMap<AddonChannelProvenance, String>()
    var artworkChars = 0
    suspend fun readPair(pair: Read, quota: Int, charQuota: Int): AddonCombinedSourceOutcome {
        val entry = pair.entry
        val catalog = pair.catalog
        // Kernel validation is checked before any request: a row the kernel could never accept
        // must not consume a request or a budget share.
        if (!admissibleIdentifier(entry.manifest.id, AddonChannelDedupeLimits.MAX_INSTALL_ID) ||
            !admissibleIdentifier(catalog.id, AddonChannelDedupeLimits.MAX_CATALOG_ID)
        ) {
            return AddonCombinedSourceOutcome.FAILED
        }
        // The exact base every route for this install is built from; without it no row's route can
        // be preflighted, and every request would fail at the transport anyway.
        val baseUrl = try {
            AddonUrls.validateManifest(entry.url)
        } catch (_: AddonException) {
            return AddonCombinedSourceOutcome.FAILED
        }
        var routeLimitedRows = 0
        var skip: Int? = null
        var pages = 0
        var taken = 0
        var consumedChars = 0
        var seenChars = 0
        data class Route(val type: String, val id: String)
        val seenRawIds = HashSet<Route>()
        val outcome = run {
            while (true) {
                if (remaining <= 0 || remainingChars <= 0 || taken >= quota || requests >= AddonCombinedLimits.PROCESS_REQUESTS) {
                    return@run AddonCombinedSourceOutcome.CAPPED
                }
                if (pages >= AddonCombinedLimits.MAX_PAGES_PER_CATALOG) return@run AddonCombinedSourceOutcome.CAPPED
                requests++
                val items = try {
                    source.fetchCatalog(entry, catalog, search = null, skip = skip, genre = null)
                } catch (e: AddonException) {
                    coroutineContext.ensureActive()
                    return@run AddonCombinedSourceOutcome.FAILED
                }
                pages++
                // An observable empty page is the only proven end of a catalogue. A page whose rows
                // were all filtered out or all invalid is not an end: later pages may still carry
                // TV rows, so the read continues and is never labelled complete on that evidence.
                if (items.isEmpty()) return@run AddonCombinedSourceOutcome.COMPLETE
                // The raw returned page — before any TV filtering — drives the repeat fingerprint,
                // the stall test and the skip offset, so a catalogue mixing non-TV rows cannot
                // skew paging or end the read early.
                var newRawIds = 0
                for (item in items) {
                    if (!seenRawIds.add(Route(item.type, item.id))) continue
                    newRawIds++
                    seenChars += item.id.length
                    if (seenRawIds.size > AddonCombinedLimits.MAX_SEEN_PAGE_IDS || seenChars > AddonCombinedLimits.MAX_RETAINED_CHARS / 2) {
                        return@run AddonCombinedSourceOutcome.CAPPED
                    }
                    if (!AddonBrowseSection.TV.acceptsItem(catalog.type, item.type)) continue
                    if (!admissibleIdentifier(item.id, AddonChannelDedupeLimits.MAX_ITEM_ID) ||
                        !admissibleText(item.name, AddonChannelDedupeLimits.MAX_NAME)) {
                        routeLimitedRows++
                        continue
                    }
                    // Exact local route preflight only: never fetch streams to build the playlist.
                    val streamResource = "stream"
                    try {
                        AddonUrls.resource(baseUrl, streamResource, item.type, item.id)
                    } catch (_: AddonException) {
                        routeLimitedRows++
                        continue
                    }
                    // Same declaration the transport requires at tune time. A catalogue entry
                    // alone is not a playable route. Other installs are evaluated independently.
                    if (entry.manifest.resourceFor(streamResource, item.type, item.id) == null) {
                        routeLimitedRows++
                        continue
                    }
                    val cost = item.id.length + item.name.length + item.type.length
                    // The encrypted cache stores every candidate's identifiers again as modified
                    // UTF fields. Charge worst-case one group + one member per row, including each
                    // writeUTF length prefix and modified-UTF encoding; real deduplication only saves
                    // space. This is separate from the retained-character and absolute cache caps.
                    val persistedName = item.name.takeIf { it.isNotBlank() } ?: item.id
                    val persistedCost = persistedRowCost(entry.manifest.id, catalog.type, catalog.id, item.type, item.id, persistedName)
                    if (taken >= quota || remaining <= 0 || cost > minOf(remainingChars, charQuota - consumedChars) ||
                        (processAll && persistedCost > remainingPersistedBytes)) {
                        return@run AddonCombinedSourceOutcome.CAPPED
                    }
                    candidates += AddonChannelCandidate(
                        installId = entry.manifest.id,
                        catalogType = catalog.type,
                        catalogId = catalog.id,
                        itemType = item.type,
                        itemId = item.id,
                        name = item.name,
                        kind = AddonChannelKind.TV,
                        identityNamespace = AddonBridgeIdentity.token(entry, catalog.type, catalog.id, item.type, item.id),
                    )
                    if (processAll && artworkChars < AddonCombinedLimits.MAX_VOLATILE_ARTWORK_CHARS) {
                        val image = addonLiveArtwork(item.logo, item.poster)
                        if (image != null && artworkChars + image.length <= AddonCombinedLimits.MAX_VOLATILE_ARTWORK_CHARS) {
                            artwork[AddonChannelProvenance(entry.manifest.id, catalog.type, catalog.id, item.type, item.id)] = image
                            artworkChars += image.length
                        }
                    }
                    taken++
                    remaining--
                    remainingChars -= cost
                    consumedChars += cost
                    if (processAll) remainingPersistedBytes -= persistedCost
                }
                if (pages > 1 && newRawIds == 0) return@run AddonCombinedSourceOutcome.UNPAGEABLE
                if (!catalog.supportsSkip) return@run AddonCombinedSourceOutcome.UNPAGEABLE
                // Use the source's schedule or its raw page length before filtering to TV rows.
                val nextSkip = try {
                    AddonUrls.nextOffset(skip ?: 0, items.size, catalog)
                        ?: return@run AddonCombinedSourceOutcome.COMPLETE
                } catch (failure: AddonException) {
                    return@run when (failure.failure) {
                        AddonFailure.LIMIT -> AddonCombinedSourceOutcome.CAPPED
                        AddonFailure.NOT_SUPPORTED -> AddonCombinedSourceOutcome.UNPAGEABLE
                        else -> throw failure
                    }
                }
                if (pages >= AddonCombinedLimits.MAX_PAGES_PER_CATALOG) return@run AddonCombinedSourceOutcome.CAPPED
                skip = nextSkip
            }
            return@run AddonCombinedSourceOutcome.CAPPED
        }
        // A read that dropped eligible rows because their route could not be built was not a
        // complete read, whatever its paging end: no false complete.
        return if (outcome == AddonCombinedSourceOutcome.COMPLETE && routeLimitedRows > 0) {
            AddonCombinedSourceOutcome.ROUTE_LIMITED
        } else {
            outcome
        }
    }

    // Water-fill the candidate ceiling across the participating reads: each read may take its even
    // share of what is left, so a bulk response is truncated at its share — never the whole list —
    // and every install still progresses. The wall-clock deadline stops the whole run cleanly.
    val plannedSources = plans.size.coerceAtLeast(1)
    val sourceAllowance = maxOf(1, maxCandidates / plannedSources)
    val sourceCharAllowance = AddonCombinedLimits.MAX_RETAINED_CHARS / plannedSources
    val usedBySource = HashMap<String, Int>()
    val charsUsedBySource = HashMap<String, Int>()
    onProgress(AddonProcessProgress(0, reads.size))
    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(deadlineMs)
    withTimeoutOrNull(deadlineMs) {
        for ((index, pair) in reads.withIndex()) {
            coroutineContext.ensureActive()
            if (remaining <= 0 || remainingChars <= 0 || requests >= AddonCombinedLimits.PROCESS_REQUESTS) break
            val installId = pair.entry.manifest.id
            // Processing should admit a bulk channel catalogue without the quick-list's small
            // per-catalogue slice, while reserving row capacity for every other source.
            val quota = if (processAll) {
                // Every install retains its initial fair share until it has had a read. Once an
                // install is visited (including an empty/failed read), unused capacity is safely
                // reusable by later catalogues, bounded by both global caps.
                val firstVisit = installId !in usedBySource
                val futureReservations = (plans.size - usedBySource.size - if (firstVisit) 1 else 0)
                    .coerceAtLeast(0) * sourceAllowance
                (remaining - futureReservations).coerceAtLeast(0)
            } else {
                maxOf(1, remaining / (reads.size - index))
            }
            val charQuota = if (processAll) {
                val firstVisit = installId !in charsUsedBySource
                val futureCharReservations = (plans.size - charsUsedBySource.size - if (firstVisit) 1 else 0)
                    .coerceAtLeast(0) * sourceCharAllowance
                (remainingChars - futureCharReservations).coerceAtLeast(0)
            } else remainingChars
            val before = remaining
            val charsBefore = remainingChars
            pairOutcomes[installId to pair.catalog.id] = if (quota <= 0 || charQuota <= 0) {
                AddonCombinedSourceOutcome.CAPPED
            } else {
                val remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                val sliceMs = (remainingMs / (reads.size - index)).coerceAtLeast(1L)
                withTimeoutOrNull(sliceMs) { readPair(pair, quota, charQuota) }
                    ?: AddonCombinedSourceOutcome.CAPPED
            }
            usedBySource[installId] = usedBySource.getOrDefault(installId, 0) + before - remaining
            charsUsedBySource[installId] = charsUsedBySource.getOrDefault(installId, 0) + charsBefore - remainingChars
            onProgress(AddonProcessProgress(index + 1, reads.size))
        }
    }
    reads.forEach { pair ->
        val key = pair.entry.manifest.id to pair.catalog.id
        if (key !in pairOutcomes) pairOutcomes[key] = AddonCombinedSourceOutcome.CAPPED
    }

    // Aggregate to one outcome per install, worst first: a failed read is never hidden by a
    // completed one, a cap anywhere in the install keeps its contribution honestly partial, and a
    // dropped row keeps a paged-to-end install off the complete list.
    val severity = mapOf(
        AddonCombinedSourceOutcome.COMPLETE to 0,
        AddonCombinedSourceOutcome.UNPAGEABLE to 1,
        AddonCombinedSourceOutcome.ROUTE_LIMITED to 2,
        AddonCombinedSourceOutcome.CAPPED to 3,
        AddonCombinedSourceOutcome.FAILED to 4,
    )
    val perInstall = pairOutcomes.entries.groupBy({ it.key.first }, { it.value })
    val counts = AddonCombinedSourceOutcome.entries.associateWith { 0 }.toMutableMap()
    perInstall.forEach { (installId, outcomes) ->
        val worst = outcomes.maxByOrNull { severity.getValue(it) }!!
        if (extraCapped.contains(installId) && severity.getValue(worst) < severity.getValue(AddonCombinedSourceOutcome.CAPPED)) {
            counts[AddonCombinedSourceOutcome.CAPPED] = counts.getValue(AddonCombinedSourceOutcome.CAPPED) + 1
        } else {
            counts[worst] = counts.getValue(worst) + 1
        }
    }

    val groups = AddonChannelDeduper.dedupe(candidates)
    return AddonCombinedCollection(
        groups = groups,
        artwork = artwork,
        status = AddonCombinedStatus(
            complete = counts.getValue(AddonCombinedSourceOutcome.COMPLETE),
            unpageable = counts.getValue(AddonCombinedSourceOutcome.UNPAGEABLE),
            capped = counts.getValue(AddonCombinedSourceOutcome.CAPPED),
            failed = counts.getValue(AddonCombinedSourceOutcome.FAILED),
            routeLimited = counts.getValue(AddonCombinedSourceOutcome.ROUTE_LIMITED),
            searchOnly = searchOnly.size,
            unsupported = unsupported.size,
            contributingInstalls = candidates.map { it.installId }.distinct().size,
            installedWithTv = installedWithTv,
        ),
    )
}

/** Kernel admission rules, checked before a row can consume a budget share or a request. */
private fun admissibleIdentifier(value: String, maxLength: Int): Boolean {
    val trimmed = value.trim()
    return trimmed.isNotEmpty() && trimmed.length <= maxLength && trimmed.none { it < ' ' }
}

private fun admissibleText(value: String, maxLength: Int): Boolean =
    value.length <= maxLength && value.none { it < ' ' }

/** Exact DataOutputStream.writeUTF payload size plus a conservative per-row/group allowance. */
private fun persistedRowCost(install: String, catalogType: String, catalogId: String, type: String, id: String, name: String): Int {
    fun utf(value: String): Int = 2 + value.sumOf { c ->
        when (c.code) { in 1..0x7f -> 1; in 0..0x7ff -> 2; else -> 3 }
    }
    // group name/kind/match/member count + provenance's five writeUTF fields + slack for row framing.
    return 64 + utf(name) + utf(AddonChannelKind.TV.name) + utf(AddonChannelMatch.UNIQUE.name) +
        utf(install) + utf(catalogType) + utf(catalogId) + utf(type) + utf(id)
}
