package tv.own.owntv.providers.iptvorg

import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline tests for the persisted last-good snapshot. Every case writes only to a temporary
 * directory; the no-backup app location is never touched.
 */
class IptvOrgSnapshotStoreTest {

    private val directory: File = Files.createTempDirectory("iptv-org-snapshot").toFile()

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun newStore(limits: IptvOrgLimits = IptvOrgLimits()): IptvOrgSnapshotStore =
        IptvOrgSnapshotStore(File(directory, IptvOrgSnapshotStore.FILE_NAME), limits)

    private fun entries(): List<IptvOrgCatalogEntry> = IptvOrgM3u.parse(
        sequenceOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"News.uk\" group-title=\"News\" tvg-logo=\"https://cdn.example.com/logo.png\",News",
            "https://cdn.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"Movie.us\" group-title=\"Movies\",Movie",
            "https://cdn.example.com/live/movie.mpd",
        ),
    )

    @Test
    fun `a saved snapshot loads back as the same validated entries`() {
        val store = newStore()
        val snapshot = entries()

        store.save(snapshot)

        assertEquals(snapshot, store.load())
    }

    @Test
    fun `version one snapshots keep their playable rows without country metadata IDs`() {
        val entry = entries().first()
        val legacyRow = row(entry.channel.id, entry.channel.name, entry.manifestUrl.toString()).dropLast(1)
        File(directory, IptvOrgSnapshotStore.FILE_NAME).writeText("iptv-org-snapshot:v1\n$legacyRow\nend:1")

        val loaded = newStore().load().single()
        assertEquals(entry.channel.id, loaded.channel.id)
        assertEquals(entry.manifestUrl, loaded.manifestUrl)
        assertEquals(null, loaded.tvgId)
    }

    @Test
    fun `the persisted file is a header, one row per entry and a count terminator`() {
        val store = newStore()
        val snapshot = entries()
        store.save(snapshot)

        val lines = File(directory, IptvOrgSnapshotStore.FILE_NAME).readLines()

        assertEquals(snapshot.size + 2, lines.size)
        assertEquals(IptvOrgSnapshotStore.HEADER, lines.first())
        assertEquals(IptvOrgSnapshotStore.TERMINATOR_PREFIX + snapshot.size, lines.last())
        assertTrue(lines.drop(1).dropLast(1).all { it.count { c -> c == '\t' } == 5 })
    }

    @Test
    fun `a file cut at a complete row boundary is rejected by the terminator count`() {
        val store = newStore()
        store.save(entries())
        val file = File(directory, IptvOrgSnapshotStore.FILE_NAME)
        val lines = file.readLines().toMutableList()
        // Drop the last complete row but keep the header and the old count terminator.
        lines.removeAt(lines.lastIndex - 1)
        file.writeText(lines.joinToString("\n"))

        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `a stale header, a missing terminator or rows after it reject the whole file`() {
        val file = File(directory, IptvOrgSnapshotStore.FILE_NAME)
        val id = entries().first().channel.id
        val validManifest = "https://cdn.example.com/live/news.m3u8"
        // Every fixture ends at the count exactly as the writer does, so a rejected file fails for
        // the targeted structure and not merely for an unexpected trailing newline.
        fun framed(body: String): String = "${IptvOrgSnapshotStore.HEADER}\n$body"

        file.writeText("iptv-org-snapshot:v0\n${row(id, "News", validManifest)}\n${IptvOrgSnapshotStore.TERMINATOR_PREFIX}1")
        assertTrue(newStore().load().isEmpty())

        file.writeText(framed(row(id, "News", validManifest)))
        assertTrue(newStore().load().isEmpty())

        file.writeText(
            framed("${row(id, "News", validManifest)}\n${IptvOrgSnapshotStore.TERMINATOR_PREFIX}1\n${row(id, "News", validManifest)}"),
        )
        assertTrue(newStore().load().isEmpty())

        file.writeText(framed("${row(id, "News", validManifest)}\n${IptvOrgSnapshotStore.TERMINATOR_PREFIX}2"))
        assertTrue(newStore().load().isEmpty())
    }

    @Test
    fun `a corrupt id, blank name, bad base64 or private manifest rejects the whole file`() {
        val validId = entries().first().channel.id
        val validManifest = "https://cdn.example.com/live/news.m3u8"
        val file = File(directory, IptvOrgSnapshotStore.FILE_NAME)
        fun framed(row: String, count: Int = 1): String =
            "${IptvOrgSnapshotStore.HEADER}\n$row\n${IptvOrgSnapshotStore.TERMINATOR_PREFIX}$count"

        file.writeText(framed(row("not-an-id", "News", validManifest)))
        assertTrue(newStore().load().isEmpty())

        file.writeText(framed(row(validId, " ", validManifest)))
        assertTrue(newStore().load().isEmpty())

        // A literal invalid Base64 field, not a Base64-encoded one: row() would happily encode "***".
        val invalidBase64Row = "%%%\t" + listOf("News", "", "", validManifest, "").joinToString("\t") { field(it) }
        file.writeText(framed(invalidBase64Row))
        assertTrue(newStore().load().isEmpty())

        // The optional category and logo are allowed to be empty, but a malformed Base64 field or a
        // non-empty logo the feed policy would refuse is corruption, not an absent value.
        file.writeText(framed(rawRow(validId, "News", "%%%", "", validManifest)))
        assertTrue(newStore().load().isEmpty())

        file.writeText(framed(rawRow(validId, "News", "", "%%%", validManifest)))
        assertTrue(newStore().load().isEmpty())

        file.writeText(framed(rawRow(validId, "News", "", field("http://192.168.1.2/logo.png"), validManifest)))
        assertTrue(newStore().load().isEmpty())

        // The feed's own URL policy applies to a restored entry, so a local HTTP manifest cannot
        // become tunable just because it was written into the cache file.
        file.writeText(framed(row(validId, "News", "http://192.168.1.2/live.m3u8")))
        assertTrue(newStore().load().isEmpty())
    }

    @Test
    fun `an oversized file is rejected without being parsed`() {
        newStore().save(entries())
        val saved = File(directory, IptvOrgSnapshotStore.FILE_NAME).length()

        val tinyLimit = IptvOrgLimits(maxBytes = (saved / 2).coerceAtLeast(1L))

        assertTrue(newStore(tinyLimit).load().isEmpty())
    }

    @Test
    fun `more entries than the channel ceiling are rejected`() {
        newStore().save(entries())

        assertTrue(newStore(IptvOrgLimits(maxChannels = 1)).load().isEmpty())
    }

    @Test
    fun `a failed write keeps the previous snapshot`() {
        val store = newStore()
        val old = entries()
        store.save(old)
        // Occupy the temporary path with a directory so the atomic replacement cannot be prepared.
        assertTrue(File(directory, IptvOrgSnapshotStore.FILE_NAME + IptvOrgSnapshotStore.TEMP_SUFFIX).mkdirs())

        store.save(IptvOrgM3u.parse(sequenceOf("#EXTM3U", "#EXTINF:-1 tvg-id=\"Other.uk\",Other", "https://cdn.example.com/live/other.m3u8")))

        assertEquals(old, store.load())
    }

    @Test
    fun `an empty snapshot never replaces a saved one`() {
        val store = newStore()
        val old = entries()
        store.save(old)

        store.save(emptyList())

        assertEquals(old, store.load())
    }

    @Test
    fun `version two rejects an undecodable metadata id but accepts a blank one`() {
        val entry = entries().first()
        val manifest = entry.manifestUrl.toString()
        val file = File(directory, IptvOrgSnapshotStore.FILE_NAME)
        fun framed(row: String): String =
            "${IptvOrgSnapshotStore.HEADER}\n$row\n${IptvOrgSnapshotStore.TERMINATOR_PREFIX}1"

        // A literal invalid Base64 field, not an encoded one: corruption must reject the file
        // instead of silently dropping the id (which would quietly remove the channel from its
        // country after a restart).
        file.writeText(framed(rawRow(entry.channel.id, "News", "", "", manifest, "%%%")))
        assertTrue(newStore().load().isEmpty())

        // A truly blank optional field is still "no metadata id" and loads.
        file.writeText(framed(rawRow(entry.channel.id, "News", "", "", manifest, "")))
        assertEquals(null, newStore().load().single().tvgId)

        // A decodable value is restored exactly, so the country join keeps its input across a restart.
        file.writeText(framed(rawRow(entry.channel.id, "News", "", "", manifest, field("News.uk@SD"))))
        assertEquals("News.uk@SD", newStore().load().single().tvgId)
    }

    private fun row(id: String, name: String, manifest: String): String =
        rawRow(id, name, "", "", manifest)

    /** Builds a row with the two optional fields supplied as already-encoded text. */
    private fun rawRow(
        id: String,
        name: String,
        category: String,
        logo: String,
        manifest: String,
        tvgId: String = "",
    ): String = listOf(field(id), field(name), category, logo, field(manifest), tvgId).joinToString("\t")

    private fun field(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
}
