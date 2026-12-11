package tv.own.owntv.features.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline, deterministic tests for [AddonChannelDeduper]. All fixtures are synthetic identifiers;
 * no manifest URL, stream URL, credential or private endpoint appears anywhere in this file, which
 * is itself the provenance rule the kernel enforces: its input and output types have no field a
 * URL could travel in.
 */
class AddonChannelDeduperTest {

    // The three Bridge installs the kernel is built for.
    private val devsChoice = "tv.stremio.bridge.devschoice"
    private val liveTv = "tv.stremio.bridge.livetv"
    private val sportsTv = "tv.stremio.bridge.sportstv"

    private fun candidate(
        installId: String,
        itemId: String,
        catalogType: String = "tv",
        catalogId: String = "channels",
        itemType: String = "tv",
        name: String? = null,
        kind: AddonChannelKind = AddonChannelKind.TV,
        country: String? = null,
        language: String? = null,
        feed: String? = null,
        region: String? = null,
        broadcasterNamespace: String? = null,
        broadcasterId: String? = null,
        identityNamespace: String? = null,
    ): AddonChannelCandidate = AddonChannelCandidate(
        installId = installId,
        catalogType = catalogType,
        catalogId = catalogId,
        itemType = itemType,
        itemId = itemId,
        name = name,
        kind = kind,
        country = country,
        language = language,
        feed = feed,
        region = region,
        broadcasterNamespace = broadcasterNamespace,
        broadcasterId = broadcasterId,
        identityNamespace = identityNamespace,
    )

    private fun described(
        installId: String,
        itemId: String,
        name: String,
        catalogId: String = "channels",
        feed: String = "sd",
        kind: AddonChannelKind = AddonChannelKind.TV,
        country: String = "in",
        language: String = "en",
        region: String? = "national",
        broadcasterNamespace: String? = null,
        broadcasterId: String? = null,
    ): AddonChannelCandidate = candidate(
        installId = installId,
        itemId = itemId,
        catalogId = catalogId,
        name = name,
        kind = kind,
        country = country,
        language = language,
        feed = feed,
        region = region,
        broadcasterNamespace = broadcasterNamespace,
        broadcasterId = broadcasterId,
    )

    @Test
    fun `equal item ids across installs stay separate without a verified namespace`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, itemId = "pqr7", name = "Channel Seven"),
                candidate(liveTv, itemId = "pqr7", name = "Channel Seven"),
                candidate(sportsTv, itemId = "pqr7", name = "Channel Seven"),
            ),
        )
        assertEquals(3, groups.size)
        groups.forEach { group ->
            assertEquals(AddonChannelMatch.UNIQUE, group.matchedBy)
            assertEquals(1, group.members.size)
        }
        assertEquals(
            listOf(devsChoice, liveTv, sportsTv),
            groups.map { it.provenance.installId },
        )
    }

    @Test
    fun `verified broadcaster ids merge rows across installs`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(sportsTv, "bbc-one-row", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
                described(devsChoice, "row-91", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
            ),
        )
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(AddonChannelMatch.BROADCASTER_ID, group.matchedBy)
        assertEquals("BBC One", group.name)
        // The chosen row is the provenance-lexicographic minimum, not the first row supplied.
        assertEquals(devsChoice, group.provenance.installId)
        assertEquals("row-91", group.provenance.itemId)
        assertEquals(
            listOf(
                AddonChannelProvenance(devsChoice, "tv", "channels", "tv", "row-91"),
                AddonChannelProvenance(sportsTv, "tv", "channels", "tv", "bbc-one-row"),
            ),
            group.members,
        )
    }

    @Test
    fun `broadcaster namespaces are part of the proof`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "a", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
                described(liveTv, "b", "BBC One", broadcasterNamespace = "tv.otherregistry", broadcasterId = "bbc-one"),
            ),
        )
        assertEquals(2, groups.size)
        groups.forEach { assertEquals(AddonChannelMatch.UNIQUE, it.matchedBy) }
    }

    @Test
    fun `exact name with every qualifier equal merges across installs`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(liveTv, "star-1", "Star Sports 1"),
                described(sportsTv, "ss1", "Star Sports 1", language = "EN"),
            ),
        )
        assertEquals(1, groups.size)
        assertEquals(AddonChannelMatch.EXACT_NAME, groups.single().matchedBy)
        assertEquals(2, groups.single().members.size)
    }

    @Test
    fun `name matching folds case and runs of whitespace only`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "a", "Star   sports  1"),
                described(liveTv, "b", "star sports 1"),
            ),
        )
        assertEquals(1, groups.size)
        assertEquals("Star   sports  1", groups.single().name)
    }

    @Test
    fun `name merge requires every qualifier on both sides`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "full", "Sony TV"),
                described(liveTv, "no-region", "Sony TV", region = null),
                candidate(liveTv, "bare", name = "Sony TV"),
            ),
        )
        assertEquals(3, groups.size)
        groups.forEach { assertEquals(AddonChannelMatch.UNIQUE, it.matchedBy) }
    }

    @Test
    fun `sd hd +1 language country region and kind variants stay separate`() {
        val base = described(devsChoice, "base", "Sony TV")
        val variants = listOf(
            described(liveTv, "hd", "Sony TV", feed = "hd"),
            described(liveTv, "plus1", "Sony TV", feed = "+1"),
            described(liveTv, "tamil", "Sony TV", language = "ta"),
            described(liveTv, "us", "Sony TV", country = "us"),
            described(liveTv, "south", "Sony TV", region = "south"),
            described(liveTv, "radio", "Sony TV", kind = AddonChannelKind.RADIO),
            described(sportsTv, "event", "Sony TV", kind = AddonChannelKind.EVENT),
        )
        val groups = AddonChannelDeduper.dedupe(variants + base)
        assertEquals(8, groups.size)
        groups.forEach { group ->
            assertEquals(AddonChannelMatch.UNIQUE, group.matchedBy)
            val expectedKind = when (group.provenance.itemId) {
                "radio" -> AddonChannelKind.RADIO
                "event" -> AddonChannelKind.EVENT
                else -> AddonChannelKind.TV
            }
            assertEquals(expectedKind, group.kind)
        }
        assertEquals(
            listOf("base", "event", "hd", "plus1", "radio", "south", "tamil", "us").sorted(),
            groups.map { it.provenance.itemId }.sorted(),
        )
    }

    @Test
    fun `radio rows merge with radio rows and never with television rows`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "fm-1", "City FM", kind = AddonChannelKind.RADIO),
                described(liveTv, "fm-2", "City FM", kind = AddonChannelKind.RADIO),
                described(sportsTv, "fm-tv", "City FM"),
            ),
        )
        assertEquals(2, groups.size)
        val radio = groups.single { it.kind == AddonChannelKind.RADIO }
        assertEquals(AddonChannelMatch.EXACT_NAME, radio.matchedBy)
        assertEquals(2, radio.members.size)
        val tv = groups.single { it.kind == AddonChannelKind.TV }
        assertEquals(AddonChannelMatch.UNIQUE, tv.matchedBy)
    }

    @Test
    fun `conflicting broadcaster ids keep identically named rows separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "one", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
                described(liveTv, "two", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-two"),
            ),
        )
        assertEquals(2, groups.size)
        groups.forEach { assertEquals(AddonChannelMatch.UNIQUE, it.matchedBy) }
    }

    @Test
    fun `same broadcaster id with different qualifiers stays separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "sd", "Sony TV", broadcasterNamespace = "tv.canonical", broadcasterId = "sony"),
                described(liveTv, "hd", "Sony TV", feed = "hd", broadcasterNamespace = "tv.canonical", broadcasterId = "sony"),
            ),
        )
        assertEquals(2, groups.size)
        groups.forEach { assertEquals(AddonChannelMatch.UNIQUE, it.matchedBy) }
    }

    @Test
    fun `same broadcaster id without full qualifiers does not merge`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "full", "Sony TV", broadcasterNamespace = "tv.canonical", broadcasterId = "sony"),
                AddonChannelCandidate(
                    installId = liveTv,
                    catalogType = "tv",
                    catalogId = "channels",
                    itemType = "tv",
                    itemId = "partial",
                    name = "Sony TV",
                    broadcasterNamespace = "tv.canonical",
                    broadcasterId = "sony",
                ),
            ),
        )
        assertEquals(2, groups.size)
        groups.forEach { assertEquals(AddonChannelMatch.UNIQUE, it.matchedBy) }
    }

    @Test
    fun `no transitive merging through a third row`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                // a and b share a verified broadcaster id.
                described(devsChoice, "a", "Name A", broadcasterNamespace = "tv.canonical", broadcasterId = "x"),
                described(liveTv, "b", "Name B", broadcasterNamespace = "tv.canonical", broadcasterId = "x"),
                // c's name equals b's, but it carries no broadcaster id: it must not ride along.
                described(sportsTv, "c", "Name B"),
                // d shares the broadcaster id but contradicts a's qualifiers.
                described(sportsTv, "d", "Name A", feed = "hd", broadcasterNamespace = "tv.canonical", broadcasterId = "x"),
            ),
        )
        assertEquals(3, groups.size)
        val broadcasterGroup = groups.single { it.matchedBy == AddonChannelMatch.BROADCASTER_ID }
        assertEquals(listOf("a", "b"), broadcasterGroup.members.map { it.itemId })
        val nameGroup = groups.filter { it.matchedBy == AddonChannelMatch.UNIQUE }
        assertEquals(2, nameGroup.size)
        assertTrue(nameGroup.all { it.members.size == 1 })
    }

    @Test
    fun `one install listing an item in two catalogues is one channel`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, catalogId = "all", itemId = "c1"),
                described(devsChoice, "c1", "Movies Now", catalogId = "entertainment"),
            ),
        )
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(AddonChannelMatch.UNIQUE, group.matchedBy)
        assertEquals("Movies Now", group.name)
        // The chosen provenance is the smallest catalogue id; both contributing rows are listed.
        assertEquals("all", group.provenance.catalogId)
        assertEquals(2, group.members.size)
    }

    @Test
    fun `conflicting feed inside one install never bridges another install`() {
        // The same item id is labelled sd in one of Devs Choice's catalogues and hd in another.
        // Picking either value would let the conflicted row merge with a different install's hd or
        // sd row and carry the other catalogue's provenance; the conflict must block that bridge.
        val conflicted = listOf(
            described(devsChoice, "movie", "Movies Now", catalogId = "all", feed = "sd"),
            described(devsChoice, "movie", "Movies Now", catalogId = "hd-feed", feed = "hd"),
        )
        val groups = AddonChannelDeduper.dedupe(
            conflicted + listOf(
                described(liveTv, "movie-hd", "Movies Now", feed = "hd"),
                described(sportsTv, "movie-sd", "Movies Now", feed = "sd"),
            ),
        )
        // The install's own two rows stay one channel; neither other install joins it.
        assertEquals(3, groups.size)
        val installChannel = groups.single { it.provenance.installId == devsChoice }
        assertEquals(AddonChannelMatch.UNIQUE, installChannel.matchedBy)
        assertEquals(listOf("movie", "movie"), installChannel.members.map { it.itemId })
        assertEquals(2, installChannel.members.size)
        // The label shown belongs to the row that will be played: the smallest catalogue id.
        assertEquals("all", installChannel.provenance.catalogId)
        assertEquals("Movies Now", installChannel.name)
        // Each other install keeps its own row, unmerged and unlabelled by the conflict.
        assertEquals(
            setOf(liveTv, sportsTv),
            groups.filter { it.provenance.installId != devsChoice }.map { it.provenance.installId }.toSet(),
        )
        // Same result whatever order the four rows arrive in.
        listOf(
            groups,
            AddonChannelDeduper.dedupe((conflicted + listOf(
                described(liveTv, "movie-hd", "Movies Now", feed = "hd"),
                described(sportsTv, "movie-sd", "Movies Now", feed = "sd"),
            )).reversed()),
            AddonChannelDeduper.dedupe(listOf(
                described(sportsTv, "movie-sd", "Movies Now", feed = "sd"),
                described(devsChoice, "movie", "Movies Now", catalogId = "hd-feed", feed = "hd"),
                described(liveTv, "movie-hd", "Movies Now", feed = "hd"),
                described(devsChoice, "movie", "Movies Now", catalogId = "all", feed = "sd"),
            )),
        ).forEach { result -> assertEquals(groups, result) }
    }

    @Test
    fun `conflicting labels inside one install also block the bridge`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                described(devsChoice, "c9", "Movies Now", catalogId = "all"),
                described(devsChoice, "c9", "Movies Now HD", catalogId = "hd-feed"),
                described(liveTv, "c9", "Movies Now"),
            ),
        )
        assertEquals(2, groups.size)
        val installChannel = groups.single { it.provenance.installId == devsChoice }
        assertEquals(AddonChannelMatch.UNIQUE, installChannel.matchedBy)
        assertEquals("Movies Now", installChannel.name)
        assertEquals("all", installChannel.provenance.catalogId)
    }

    @Test
    fun `case variants of one value combine deterministically without a conflict`() {
        // "SD"/"sd" is one claim, not a conflict; the combined value must not depend on order.
        val rows = listOf(
            described(devsChoice, "c3", "Sony TV", catalogId = "a", feed = "SD"),
            described(devsChoice, "c3", "sony tv", catalogId = "b", feed = "sd"),
            described(liveTv, "c3", "Sony TV", feed = "sd"),
        )
        val expected = AddonChannelDeduper.dedupe(rows)
        assertEquals(1, expected.size)
        val group = expected.single()
        assertEquals(AddonChannelMatch.EXACT_NAME, group.matchedBy)
        assertEquals(3, group.members.size)
        assertEquals("Sony TV", group.name)
        assertEquals(expected, AddonChannelDeduper.dedupe(rows.reversed()))
        assertEquals(expected, AddonChannelDeduper.dedupe(rows.shuffled(java.util.Random(11))))
    }

    @Test
    fun `contradictory broadcaster ids inside one install are rejected`() {
        try {
            AddonChannelDeduper.dedupe(
                listOf(
                    described(devsChoice, "c1", "Movies Now", catalogId = "all", broadcasterNamespace = "tv.canonical", broadcasterId = "one"),
                    described(devsChoice, "c1", "Movies Now", catalogId = "movies", broadcasterNamespace = "tv.canonical", broadcasterId = "two"),
                ),
            )
            throw AssertionError("expected INVALID_DATA")
        } catch (expected: AddonException) {
            assertEquals(AddonFailure.INVALID_DATA, expected.failure)
        }
    }

    @Test
    fun `contradictory kinds inside one install are rejected`() {
        try {
            AddonChannelDeduper.dedupe(
                listOf(
                    described(devsChoice, "c1", "Movies Now", catalogId = "all"),
                    described(devsChoice, "c1", "Movies Now", catalogId = "movies", kind = AddonChannelKind.RADIO),
                ),
            )
            throw AssertionError("expected INVALID_DATA")
        } catch (expected: AddonException) {
            assertEquals(AddonFailure.INVALID_DATA, expected.failure)
        }
    }

    @Test
    fun `repeated identical page rows collapse and conflicting ones are rejected`() {
        val repeated = listOf(
            described(devsChoice, "c1", "Movies Now"),
            described(devsChoice, "c1", "Movies Now"),
        )
        assertEquals(1, AddonChannelDeduper.dedupe(repeated).size)
        try {
            AddonChannelDeduper.dedupe(
                listOf(
                    described(devsChoice, "c1", "Movies Now"),
                    described(devsChoice, "c1", "Movies Now HD"),
                ),
            )
            throw AssertionError("expected INVALID_DATA")
        } catch (expected: AddonException) {
            assertEquals(AddonFailure.INVALID_DATA, expected.failure)
        }
    }

    @Test
    fun `output is identical whatever order the rows arrive in`() {
        val candidates = listOf(
            described(devsChoice, "r1", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
            described(liveTv, "r2", "BBC One", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-one"),
            described(sportsTv, "r3", "BBC Two", broadcasterNamespace = "tv.canonical", broadcasterId = "bbc-two"),
            described(devsChoice, "r4", "Star Sports 1"),
            described(liveTv, "r5", "Star Sports 1"),
            described(liveTv, "r6", "Star Sports 1", feed = "hd"),
            candidate(sportsTv, "r7", name = "Mystery Channel"),
            described(devsChoice, "r8", "City FM", kind = AddonChannelKind.RADIO),
            described(liveTv, "r9", "City FM", kind = AddonChannelKind.RADIO),
            candidate(devsChoice, "r10"),
            candidate(liveTv, "r10"),
        )
        val expected = AddonChannelDeduper.dedupe(candidates)
        // bbc-one merge, bbc-two solo, Star Sports 1 merge, its hd solo, the mystery solo, the
        // radio merge, and the two unprovable r10 rows: eight groups.
        assertEquals(8, expected.size)
        // Deterministic group order: by normalized name, then kind, then provenance.
        assertEquals(
            expected.map { it.name }.map { it.lowercase() }.sorted(),
            expected.map { it.name }.map { it.lowercase() },
        )
        listOf(
            candidates.reversed(),
            candidates.shuffled(java.util.Random(7)),
            candidates.take(5) + candidates.drop(5).reversed(),
            candidates.sortedBy { it.itemId },
        ).forEach { permutation ->
            assertEquals(expected, AddonChannelDeduper.dedupe(permutation))
        }
    }

    @Test
    fun `original catalogue and item types are preserved verbatim`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, catalogType = "tv", catalogId = "channels", itemType = "other", itemId = "44"),
                candidate(liveTv, catalogType = "tv", catalogId = "channels", itemType = "tv", itemId = "44"),
            ),
        )
        assertEquals(2, groups.size)
        val other = groups.single { it.provenance.itemType == "other" }
        assertEquals("tv", other.provenance.catalogType)
        assertEquals(
            devsChoice + AddonChannelProvenance.SEPARATOR + "tv" + AddonChannelProvenance.SEPARATOR +
                "channels" + AddonChannelProvenance.SEPARATOR + "other" + AddonChannelProvenance.SEPARATOR + "44",
            other.provenance.scopedRequestKey(),
        )
    }

    @Test
    fun `provenance records carry identifiers only`() {
        val provenance = AddonChannelProvenance(devsChoice, "tv", "channels", "tv", "pqr7")
        assertEquals(
            listOf("installId", "catalogType", "catalogId", "itemType", "itemId").sorted(),
            provenance.javaClass.declaredFields
                .map { it.name }
                .filterNot { it.startsWith("$") || it == "Companion" || it == "SEPARATOR" }
                .sorted(),
        )
        val separator = AddonChannelProvenance.SEPARATOR
        assertEquals(
            devsChoice + separator + "tv" + separator + "channels" + separator + "tv" + separator + "pqr7",
            provenance.scopedRequestKey(),
        )
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "pqr7"),
                candidate(liveTv, "pqr7"),
            ),
        )
        groups.flatMap { it.members + it.provenance }.forEach { member ->
            assertTrue(!member.scopedRequestKey().contains("http"))
            assertEquals(5, member.scopedRequestKey().split(separator).size)
        }
        // No field of the input or output types can hold a URL, token or credential.
        listOf(AddonChannelCandidate::class.java, AddonChannelProvenance::class.java, AddonChannelGroup::class.java)
            .forEach { type ->
                val names = type.declaredFields.map { it.name }
                assertTrue(names.none { it.contains("url", ignoreCase = true) })
                assertTrue(names.none { it.contains("token", ignoreCase = true) })
                assertTrue(names.none { it.contains("credential", ignoreCase = true) })
            }
        groups.forEach { group ->
            assertTrue(!group.toString().contains("http"))
        }
    }

    @Test
    fun `verified same-source namespace merges equal ids types and names across installs`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", name = "france  24", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(1, groups.size)
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, groups.single().matchedBy)
        assertEquals(2, groups.single().members.size)
        assertEquals(devsChoice, groups.single().provenance.installId)
    }

    @Test
    fun `same-source identity keeps divergent names separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "Star Sports 1", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", name = "Star Sports 1 HD", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
        assertTrue(groups.all { it.matchedBy == AddonChannelMatch.UNIQUE })
    }

    @Test
    fun `same-source identity keeps different opaque ids separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-two", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
    }

    @Test
    fun `same-source identity keeps different namespace tokens separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-def-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
    }

    @Test
    fun `same-source identity keeps different original item route types separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", itemType = "tv", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", itemType = "other", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
    }

    @Test
    fun `same-source identity with a known divergent qualifier stays separate`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", country = "in", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", name = "France 24", country = "fr", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
    }

    @Test
    fun `same-source identity merges with qualifiers unknown on both sides`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(sportsTv, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(1, groups.size)
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, groups.single().matchedBy)
    }

    @Test
    fun `a conflicted identity never bridges through the namespace`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                // One install's own rows disagree on the name, so the identity is conflicted.
                candidate(devsChoice, "cnc:opaque-one", catalogId = "all", name = "France 24", identityNamespace = "bridge1-abc-all-tv"),
                candidate(devsChoice, "cnc:opaque-one", catalogId = "news", name = "France 24 English", identityNamespace = "bridge1-abc-news-tv"),
                candidate(liveTv, "cnc:opaque-one", catalogId = "all", name = "France 24", identityNamespace = "bridge1-abc-all-tv"),
            ),
        )
        assertEquals(2, groups.size)
        val conflictedGroup = groups.single { it.provenance.installId == devsChoice }
        assertEquals(2, conflictedGroup.members.size)
        assertEquals(AddonChannelMatch.UNIQUE, conflictedGroup.matchedBy)
        val cleanGroup = groups.single { it.provenance.installId == liveTv }
        assertEquals(1, cleanGroup.members.size)
        assertEquals(AddonChannelMatch.UNIQUE, cleanGroup.matchedBy)
    }

    @Test
    fun `one install listing an item in two catalogues picks the namespace token deterministically`() {
        val forwards = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", catalogId = "all", name = "France 24", identityNamespace = "bridge1-abc-all-tv"),
                candidate(devsChoice, "cnc:opaque-one", catalogId = "news", name = "France 24", identityNamespace = "bridge1-abc-news-tv"),
            ),
        )
        val backwards = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", catalogId = "news", name = "France 24", identityNamespace = "bridge1-abc-news-tv"),
                candidate(devsChoice, "cnc:opaque-one", catalogId = "all", name = "France 24", identityNamespace = "bridge1-abc-all-tv"),
            ),
        )
        assertEquals(forwards, backwards)
        assertEquals(1, forwards.size)
        assertEquals(2, forwards.single().members.size)
    }

    @Test
    fun `same-source identity never merges radio with television`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                candidate(devsChoice, "cnc:opaque-one", name = "France 24", identityNamespace = "bridge1-abc-cat-tv"),
                candidate(liveTv, "cnc:opaque-one", name = "France 24", kind = AddonChannelKind.RADIO, identityNamespace = "bridge1-abc-cat-tv"),
            ),
        )
        assertEquals(2, groups.size)
    }

    @Test
    fun `an unnamed Bridge row does not expose its opaque request id`() {
        val id = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(3_656)
        val row = AddonChannelDeduper.dedupe(listOf(candidate(devsChoice, id))).single()
        assertEquals("", row.name)
        assertEquals(id, row.provenance.itemId)
    }

    @Test
    fun `fallback labels fit the cache without changing opaque playback routes`() {
        val max = AddonChannelDedupeLimits.MAX_NAME
        val padded = " ".repeat(max) + "x"
        val long = "A".repeat(max - 1) + "\uD83D\uDCFA" + "z"
        val rows = AddonChannelDeduper.dedupe(listOf(
            candidate(devsChoice, padded, name = padded.take(max)),
            candidate(devsChoice, long),
        )).associateBy { it.provenance.itemId }
        assertEquals("x", rows.getValue(padded).name)
        assertEquals("A".repeat(max - 1), rows.getValue(long).name)
    }

    @Test
    fun `Bridge family item ids are bounded by the family ceiling`() {
        // The family ceiling (3,840) is the kernel's item-id bound: a full-length opaque id is
        // admitted, one character past it is rejected with the fixed invalid-data failure.
        val atLimit = "cnc:" + "A".repeat(AddonChannelDedupeLimits.MAX_ITEM_ID - 4)
        val group = AddonChannelDeduper.dedupe(listOf(candidate(devsChoice, atLimit, name = "France 24"))).single()
        assertEquals("France 24", group.name)
        assertEquals(atLimit, group.provenance.itemId)
        val overLimit = "cnc:" + "A".repeat(AddonChannelDedupeLimits.MAX_ITEM_ID - 3)
        expectFailure(AddonFailure.INVALID_DATA) {
            AddonChannelDeduper.dedupe(listOf(candidate(devsChoice, overLimit, name = "France 24")))
        }
    }

    @Test
    fun `bounds reject oversized or malformed input with fixed failures`() {
        val atLimit = List(AddonChannelDedupeLimits.MAX_CANDIDATES) { index ->
            candidate(devsChoice, itemId = "item-$index")
        }
        assertEquals(AddonChannelDedupeLimits.MAX_CANDIDATES, AddonChannelDeduper.dedupe(atLimit).size)
        expectFailure(AddonFailure.LIMIT) {
            AddonChannelDeduper.dedupe(atLimit + candidate(devsChoice, "one-too-many"))
        }
        expectFailure(AddonFailure.INVALID_DATA) { candidate(devsChoice, " ").let { AddonChannelDeduper.dedupe(listOf(it)) } }
        expectFailure(AddonFailure.INVALID_DATA) {
            AddonChannelDeduper.dedupe(listOf(candidate(devsChoice, "id", name = "x".repeat(201))))
        }
        expectFailure(AddonFailure.INVALID_DATA) {
            AddonChannelDeduper.dedupe(
                listOf(candidate(devsChoice, "id", broadcasterNamespace = "tv.canonical")),
            )
        }
        expectFailure(AddonFailure.INVALID_DATA) {
            AddonChannelDeduper.dedupe(
                listOf(candidate(devsChoice, "bad" + AddonChannelProvenance.SEPARATOR + "id")),
            )
        }
    }

    private fun expectFailure(failure: AddonFailure, block: () -> Unit) {
        try {
            block()
        } catch (expected: AddonException) {
            assertEquals(failure, expected.failure)
            return
        }
        throw AssertionError("expected $failure")
    }
}
