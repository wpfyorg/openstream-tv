package tv.own.owntv.features.addons

import java.util.Locale

/**
 * Deterministic de-duplication of live-TV channel rows that several add-ons claim to carry.
 *
 * Distinct Bridge installs (for example Devs Choice, Live TV and Sports TV) routinely expose the
 * same broadcasters under overlapping catalogue ids. Two rows are the **same channel only with
 * proof**:
 *
 * - Inside one install, the same item id and item type is one channel whichever of that install's
 *   catalogues listed it (one namespace, verbatim). If those rows disagree on a label or proof
 *   qualifier the identity is conflicted and never merges outwards, so contradictory evidence
 *   cannot carry one catalogue's provenance under another's label.
 * - Across installs, a verified broadcaster identifier (both sides populated from one canonical
 *   namespace the integration has actually verified) merges the rows.
 * - Across installs of one **verified same-source namespace** — distinct installs of the same
 *   add-on deployment (for example several Bridge profiles on one origin) whose rows the
 *   integration has proven to come from that one deployment — the same original item route type,
 *   the exact opaque item id and the exact normalized display name merge. The token is a
 *   fixed-length digest the integration computed from verified deployment facts; no URL, decoded
 *   id payload or origin ever enters it. Divergent names or qualifiers keep the rows separate.
 * - Otherwise, an exact normalized display name **plus** an equal country, language, feed and
 *   region merges the rows. Every one of those qualifiers must be supplied; an unknown value never
 *   matches a known one.
 *
 * Anything else stays separate: equal item ids across installs without a verified shared namespace,
 * SD/HD and +1 feed variants, different languages, countries or regions, radio and event rows, and
 * ambiguous labels with partial qualifiers. Conservative means some duplicates survive; a wrong
 * merge can play the wrong channel, a missed merge only shows two rows.
 *
 * The kernel is pure and synchronous: no Android, network, coroutine or clock input, so the same
 * candidate list always produces the same groups whatever order the rows arrived in.
 */

/** Bounds for one [AddonChannelDeduper] call, aligned with the protocol ceilings. */
internal object AddonChannelDedupeLimits {
    /** A combined catalogue can never hold more rows than one catalogue browse can load. */
    const val MAX_CANDIDATES = 12_000
    const val MAX_INSTALL_ID = 200
    const val MAX_TYPE = 64
    const val MAX_CATALOG_ID = 500
    // Aligned with the protocol's item-id ceilings: ordinary ids are bounded by the protocol
    // content-id ceiling and Bridge id-family ids by their own larger bounded ceiling, so every
    // id the protocol parser admits can reach the kernel without failing the whole list.
    const val MAX_ITEM_ID = AddonLimits.MAX_CONTENT_ID_BRIDGE
    const val MAX_NAME = 200
    const val MAX_QUALIFIER = 120
    const val MAX_BROADCASTER = 200
    /** Verified same-source namespace tokens: digest + catalogue and type scope, never a URL. */
    const val MAX_IDENTITY_NAMESPACE = 700
}

/** What kind of row this is. Radio and event rows never merge with television rows. */
internal enum class AddonChannelKind { TV, RADIO, EVENT }

/** How the members of a group were proven equal. Single-row groups are always [UNIQUE]. */
internal enum class AddonChannelMatch {
    /** Both sides carried a verified broadcaster identifier from one namespace. */
    BROADCASTER_ID,

    /** Both sides carried one verified same-source namespace token, item id, type and name. */
    SOURCE_IDENTITY,

    /** Exact normalized name with equal country, language, feed and region on both sides. */
    EXACT_NAME,

    /** One row, or rows kept apart because no proof of equality existed. */
    UNIQUE,
}

/**
 * One catalogue row offered to the dedupe kernel. The record carries **identifiers only** — no
 * URL, stream address or credential can appear here because no field exists for one, so nothing a
 * manifest URL or stream response contains can flow into the kernel's output, diagnostics or a
 * future persisted snapshot.
 *
 * Qualifiers are structured facts the caller already knows (from a verified broadcaster mapping or
 * structured metadata). The kernel never parses them out of display names; a label like
 * "Star Sports 1 HD" is a name, not evidence.
 *
 * Identifier fields are kept verbatim, including case and non-blank surrounding spaces.
 * Classic-shape television entries can therefore keep their original route type.
 */
internal data class AddonChannelCandidate(
    /** The installed add-on's manifest id: the source scope every request identifier starts with. */
    val installId: String,
    val catalogType: String,
    val catalogId: String,
    val itemType: String,
    val itemId: String,
    /** Display label of the row; optional and never identity on its own. */
    val name: String? = null,
    val kind: AddonChannelKind = AddonChannelKind.TV,
    /** Structured qualifiers. `null` means unknown, which never matches a known value. */
    val country: String? = null,
    val language: String? = null,
    /** Feed variant: `sd`, `hd`, `+1`, `hd +1`, ... — kept distinct unless proven equal. */
    val feed: String? = null,
    val region: String? = null,
    /** Verified broadcaster identifier. Both fields are supplied together or neither. */
    val broadcasterNamespace: String? = null,
    val broadcasterId: String? = null,
    /**
     * A verified same-source namespace token: proof that the row's install belongs to one verified
     * add-on deployment (for example several profiles of one Bridge on one origin), scoped to the
     * catalogue and item route type it was read from. The integration computes it from facts it
     * verified itself — never from a display name or a provider URL — as a fixed-length digest, so
     * no origin, path or decoded id payload travels in it. Two rows merge on it only with the same
     * original item type, the exact opaque item id and the exact normalized name.
     */
    val identityNamespace: String? = null,
)

/**
 * The minimal provenance record for one row: the source scope and the request identifiers needed
 * to fetch that row's meta and streams later, and nothing else. This is the fallback record for a
 * channel kept separate absent proof, and the playback identity of a merged group's chosen row.
 */
internal data class AddonChannelProvenance(
    val installId: String,
    val catalogType: String,
    val catalogId: String,
    val itemType: String,
    val itemId: String,
) : Comparable<AddonChannelProvenance> {
    /**
     * The source-scoped request identifier. Every add-on read for this row is addressed with this
     * key; an item id is never interpreted outside the install, catalogue and type it came from.
     */
    fun scopedRequestKey(): String = listOf(
        installId,
        catalogType,
        catalogId,
        itemType,
        itemId,
    ).joinToString(SEPARATOR.toString())

    /**
     * Deterministic total order used to pick a group's representative and to sort output, so no
     * choice in the kernel depends on the order rows arrived in.
     */
    override fun compareTo(other: AddonChannelProvenance): Int = compareValuesBy(
        this,
        other,
        { it.installId },
        { it.catalogType },
        { it.catalogId },
        { it.itemType },
        { it.itemId },
    )

    companion object {
        /** Field separator for [scopedRequestKey]; rejected inside every kernel input string. */
        const val SEPARATOR = '\u001F'
    }
}

/** One de-duplicated channel: a chosen request identity plus every row proven to be the same. */
internal data class AddonChannelGroup(
    /** Display label of the chosen row, without exposing a Bridge upstream reference. */
    val name: String,
    val kind: AddonChannelKind,
    val matchedBy: AddonChannelMatch,
    /** The row this group resolves to for playback: its original types and ids, verbatim. */
    val provenance: AddonChannelProvenance,
    /** Provenance of every contributing row, chosen row first, then sorted. Identifiers only. */
    val members: List<AddonChannelProvenance>,
    val conflicted: Boolean = false,
)

internal object AddonChannelDeduper {

    private const val SEP = '\u001F'

    /** Sentinel for an unknown qualifier inside a merge key; no input string can contain it. */
    private const val UNKNOWN = '\u0000'

    /** Which proof produced a merge key; also decides a group's [AddonChannelMatch]. */
    private enum class KeyKind { BROADCASTER, IDENTITY, NAME, SOLO }

    /** A merge key: an exact equality class over proven facts, tagged with its proof kind. */
    private data class MergeKey(val kind: KeyKind, val value: String)

    /** One validated row plus the provenance record derived from it. */
    private data class Row(val candidate: AddonChannelCandidate, val provenance: AddonChannelProvenance)

    /** The combined, conflict-free attributes of every row sharing one install's item identity. */
    private data class Evidence(
        val name: String?,
        val kind: AddonChannelKind,
        val country: String?,
        val language: String?,
        val feed: String?,
        val region: String?,
        val broadcasterNamespace: String?,
        val broadcasterId: String?,
        val identityNamespace: String?,
    ) {
        val hasQualifiers: Boolean
            get() = country != null && language != null && feed != null && region != null

        val hasBroadcaster: Boolean
            get() = broadcasterNamespace != null && broadcasterId != null
    }

    /** One channel as far as a single install can speak for it: an item identity plus its evidence. */
    private data class Channel(
        val provenance: AddonChannelProvenance,
        val members: List<AddonChannelProvenance>,
        val evidence: Evidence,
        /** Rows of this identity disagree on a label or qualifier; cross-install merging is barred. */
        val conflicted: Boolean,
    )

    fun dedupe(candidates: List<AddonChannelCandidate>): List<AddonChannelGroup> {
        if (candidates.size > AddonChannelDedupeLimits.MAX_CANDIDATES) {
            throw AddonException(AddonFailure.LIMIT)
        }
        val rows = candidates.map(::validate)

        // Page repeats from one source: the same provenance twice must be the exact same row, or
        // the input is contradictory. Identical repeats collapse silently, whatever order they
        // arrived in; a different label or qualifier under the same identifiers is rejected rather
        // than resolved by arrival order.
        val distinct = LinkedHashMap<AddonChannelProvenance, Row>()
        rows.forEach { row ->
            val previous = distinct.put(row.provenance, row)
            if (previous != null && previous.candidate != row.candidate) {
                throw AddonException(AddonFailure.INVALID_DATA)
            }
        }

        // One install is one verified namespace: the same item id and type there is one channel
        // whichever of its catalogues listed it. Contradictory broadcaster ids or kinds for one
        // item identity are rejected rather than silently resolved.
        val clustered = LinkedHashMap<Triple<String, String, String>, MutableList<Row>>()
        distinct.values.forEach { row ->
            val identity = Triple(row.candidate.installId, row.candidate.itemType, row.candidate.itemId)
            clustered.getOrPut(identity) { ArrayList() }.add(row)
        }
        val channels = clustered.values.map(::combine)

        // Cross-install merging, strictly by proof. Keys are exact equality classes, so a merge is
        // never transitive through a third row and never bridges conflicting evidence: rows that
        // disagree on broadcaster id or on any qualifier simply land in different keys. A channel
        // whose own rows disagree is keyed solo, so conflicting evidence cannot become a bridge.
        val grouped = LinkedHashMap<MergeKey, MutableList<Channel>>()
        channels.forEach { channel ->
            grouped.getOrPut(mergeKey(channel)) { ArrayList() }.add(channel)
        }

        return grouped.entries.map { (key, members) ->
            // The chosen row is the provenance-lexicographic minimum, so it never depends on the
            // order rows arrived in. Every member is listed alongside it.
            val sorted = members.sortedBy(Channel::provenance)
            val chosen = sorted.first()
            val matchedBy = when {
                sorted.size == 1 -> AddonChannelMatch.UNIQUE
                key.kind == KeyKind.BROADCASTER -> AddonChannelMatch.BROADCASTER_ID
                key.kind == KeyKind.IDENTITY -> AddonChannelMatch.SOURCE_IDENTITY
                key.kind == KeyKind.NAME -> AddonChannelMatch.EXACT_NAME
                // A solo key cannot repeat, so a multi-member solo group is impossible; keep the
                // honest answer rather than inventing a proof.
                else -> AddonChannelMatch.UNIQUE
            }
            AddonChannelGroup(
                name = chosen.evidence.name ?: fallbackLabel(chosen.provenance.itemId),
                kind = chosen.evidence.kind,
                matchedBy = matchedBy,
                provenance = chosen.provenance,
                members = sorted.flatMap(Channel::members).sorted().distinct(),
                conflicted = chosen.conflicted,
            )
        }.sortedWith(
            compareBy<AddonChannelGroup>({ normalize(it.name) }, { it.kind })
                .thenBy { it.provenance },
        )
    }

    private fun fallbackLabel(itemId: String): String {
        val label = itemId.trim()
        if (label.startsWith(AddonLimits.BRIDGE_ID_PREFIX)) return String()
        val bounded = label.take(AddonChannelDedupeLimits.MAX_NAME)
        return if (bounded.lastOrNull()?.isHighSurrogate() == true) bounded.dropLast(1) else bounded
    }

    /** Bounds and sanity-checks one candidate. Request identifiers are never trimmed. */
    private fun validate(candidate: AddonChannelCandidate): Row {
        val installId = identifier(candidate.installId, AddonChannelDedupeLimits.MAX_INSTALL_ID)
        val catalogType = identifier(candidate.catalogType, AddonChannelDedupeLimits.MAX_TYPE)
        val catalogId = identifier(candidate.catalogId, AddonChannelDedupeLimits.MAX_CATALOG_ID)
        val itemType = identifier(candidate.itemType, AddonChannelDedupeLimits.MAX_TYPE)
        val itemId = identifier(candidate.itemId, AddonChannelDedupeLimits.MAX_ITEM_ID)
        val name = optional(candidate.name, AddonChannelDedupeLimits.MAX_NAME)
        val country = optional(candidate.country, AddonChannelDedupeLimits.MAX_QUALIFIER)
        val language = optional(candidate.language, AddonChannelDedupeLimits.MAX_QUALIFIER)
        val feed = optional(candidate.feed, AddonChannelDedupeLimits.MAX_QUALIFIER)
        val region = optional(candidate.region, AddonChannelDedupeLimits.MAX_QUALIFIER)
        val namespace = optional(candidate.broadcasterNamespace, AddonChannelDedupeLimits.MAX_BROADCASTER)
        val broadcasterId = optional(candidate.broadcasterId, AddonChannelDedupeLimits.MAX_BROADCASTER)
        val identityNamespace = optional(candidate.identityNamespace, AddonChannelDedupeLimits.MAX_IDENTITY_NAMESPACE)
        if ((namespace == null) != (broadcasterId == null)) {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
        return Row(
            candidate = candidate.copy(
                installId = installId,
                catalogType = catalogType,
                catalogId = catalogId,
                itemType = itemType,
                itemId = itemId,
                name = name,
                country = country,
                language = language,
                feed = feed,
                region = region,
                broadcasterNamespace = namespace,
                broadcasterId = broadcasterId,
                identityNamespace = identityNamespace,
            ),
            provenance = AddonChannelProvenance(
                installId = installId,
                catalogType = catalogType,
                catalogId = catalogId,
                itemType = itemType,
                itemId = itemId,
            ),
        )
    }

    /**
     * Combines every row of one install/item identity into a single channel. Present values are
     * combined by taking the deterministically smallest (normalized value, then raw spelling), which
     * never depends on row order and never invents a qualifier no row supplied.
     *
     * Rows of one identity that disagree on a name or on a proof qualifier are **conflicted**: the
     * install cannot say which feed/language/region the item really is. A conflicted channel keeps
     * the attributes of its chosen row and is never merged across installs, so contradictory
     * evidence can not become a bridge that carries one row's provenance under another row's label.
     * Contradictory broadcaster ids or kinds for one item identity are rejected outright rather
     * than resolved by arrival order.
     */
    private fun combine(rows: List<Row>): Channel {
        val kinds = rows.map { it.candidate.kind }.distinct()
        if (kinds.size > 1) throw AddonException(AddonFailure.INVALID_DATA)
        val namespaces = rows.mapNotNull { it.candidate.broadcasterNamespace }
        if (namespaces.map(::normalize).distinct().size > 1) throw AddonException(AddonFailure.INVALID_DATA)
        val broadcasterIds = rows.mapNotNull { it.candidate.broadcasterId }
        if (broadcasterIds.distinct().size > 1) throw AddonException(AddonFailure.INVALID_DATA)

        val names = rows.mapNotNull { it.candidate.name }
        val countries = rows.mapNotNull { it.candidate.country }
        val languages = rows.mapNotNull { it.candidate.language }
        val feeds = rows.mapNotNull { it.candidate.feed }
        val regions = rows.mapNotNull { it.candidate.region }
        val identityNamespaces = rows.mapNotNull { it.candidate.identityNamespace }
        val conflicted = listOf(names, countries, languages, feeds, regions)
            .any { values -> values.map(::normalize).distinct().size > 1 }

        val sorted = rows.sortedBy { it.provenance }
        // A conflicted identity displays the row it resolves to, so the label it shows is the label
        // of the row that will be played. An unconflicted identity uses every row's contribution.
        val evidence = if (conflicted) {
            evidenceOf(sorted.first().candidate)
        } else {
            Evidence(
                name = deterministicMin(names),
                kind = kinds.single(),
                country = deterministicMin(countries),
                language = deterministicMin(languages),
                feed = deterministicMin(feeds),
                region = deterministicMin(regions),
                broadcasterNamespace = deterministicMin(namespaces),
                broadcasterId = broadcasterIds.firstOrNull(),
                // Catalogue-scoped tokens legitimately differ inside one install when the item is
                // listed in more than one catalogue; the deterministic minimum keeps the choice
                // order-independent without inventing a conflict out of a listing difference.
                identityNamespace = deterministicMin(identityNamespaces),
            )
        }
        return Channel(
            provenance = sorted.first().provenance,
            members = sorted.map(Row::provenance),
            evidence = evidence,
            conflicted = conflicted,
        )
    }

    private fun evidenceOf(candidate: AddonChannelCandidate): Evidence = Evidence(
        name = candidate.name,
        kind = candidate.kind,
        country = candidate.country,
        language = candidate.language,
        feed = candidate.feed,
        region = candidate.region,
        broadcasterNamespace = candidate.broadcasterNamespace,
        broadcasterId = candidate.broadcasterId,
        identityNamespace = candidate.identityNamespace,
    )

    /** Smallest value by normalized form, then by raw spelling: never order-dependent. */
    private fun deterministicMin(values: List<String>): String? =
        values.minWithOrNull(compareBy(::normalize, { it }))

    /**
     * The merge key of one resolved channel. A conflicted channel is keyed solo on its own
     * provenance, so its contradictory evidence blocks every cross-install merge.
     */
    private fun mergeKey(channel: Channel): MergeKey =
        if (channel.conflicted) {
            MergeKey(KeyKind.SOLO, channel.provenance.scopedRequestKey())
        } else {
            mergeKey(channel.evidence, channel.provenance)
        }

    /**
     * The merge key of one resolved channel: an exact equality class over proven facts only.
     * - Broadcaster proof: a verified namespace + id and **all four** qualifiers on the row.
     * - Same-source proof: a verified same-source namespace token, the same original item type,
     *   the exact opaque item id and the exact normalized name. Qualifiers only veto: a qualifier
     *   known to differ on the two sides lands the rows in different keys, while unknown on both
     *   sides is not a contradiction the token's proof needs to overcome.
     * - Name proof: an exact normalized name and all four qualifiers.
     * - Everything else stands alone on its full provenance, so a row with partial qualifiers or
     *   no broadcaster id never merges across installs, whatever else it matches.
     */
    private fun mergeKey(evidence: Evidence, provenance: AddonChannelProvenance): MergeKey {
        val qualifierPart = listOf(evidence.country, evidence.language, evidence.feed, evidence.region)
            .joinToString(SEP.toString()) { normalize(it ?: UNKNOWN.toString()) }
        return when {
            evidence.hasBroadcaster && evidence.hasQualifiers -> MergeKey(
                KeyKind.BROADCASTER,
                listOf(evidence.kind, evidence.broadcasterNamespace, evidence.broadcasterId, qualifierPart)
                    .joinToString(SEP.toString()),
            )
            evidence.identityNamespace != null && evidence.name != null -> MergeKey(
                KeyKind.IDENTITY,
                listOf(
                    evidence.kind,
                    provenance.itemType,
                    evidence.identityNamespace,
                    provenance.itemId,
                    normalize(evidence.name),
                    qualifierPart,
                ).joinToString(SEP.toString()),
            )
            evidence.name != null && evidence.hasQualifiers -> MergeKey(
                KeyKind.NAME,
                listOf(evidence.kind, normalize(evidence.name), qualifierPart).joinToString(SEP.toString()),
            )
            else -> MergeKey(KeyKind.SOLO, provenance.scopedRequestKey())
        }
    }

    private fun identifier(value: String, maxLength: Int): String {
        if (value.isBlank() || value.length > maxLength) throw AddonException(AddonFailure.INVALID_DATA)
        // Control characters (including the provenance key separator) would let one identifier
        // impersonate another inside a scoped request key. Spaces in IDs are percent-encoded.
        if (value.any { it < ' ' }) throw AddonException(AddonFailure.INVALID_DATA)
        return value
    }

    private fun optional(value: String?, maxLength: Int): String? {
        val trimmed = value?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        if (trimmed.length > maxLength) throw AddonException(AddonFailure.INVALID_DATA)
        if (trimmed.any { it < ' ' }) throw AddonException(AddonFailure.INVALID_DATA)
        return trimmed
    }

    /** Display-name normalization: case and whitespace folding, nothing riskier. */
    private fun normalize(value: String): String {
        val lowered = value.lowercase(Locale.ROOT).trim()
        val folded = StringBuilder(lowered.length)
        var pendingSpace = false
        lowered.forEach { character ->
            if (character.isWhitespace()) {
                pendingSpace = true
            } else {
                if (pendingSpace && folded.isNotEmpty()) folded.append(' ')
                pendingSpace = false
                folded.append(character)
            }
        }
        return folded.toString()
    }
}
