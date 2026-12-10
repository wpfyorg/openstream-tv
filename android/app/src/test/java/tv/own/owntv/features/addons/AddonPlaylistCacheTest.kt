package tv.own.owntv.features.addons

import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.SessionKeyLookup
import tv.own.owntv.providers.SessionKeyProvider

class AddonPlaylistCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmSessionCipher(object : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(key)
        override fun keyForEncryption(): SecretKey = key
    })

    private val entry = AddonEntry(
        url = "https://addon.example/u/synthetic/manifest.json",
        manifest = AddonJson.parseManifest(checkNotNull(javaClass.getResource("/addons/manifest-tv.json")).readText()),
        addedAtEpochMillis = 12,
    )
    private val row = AddonChannelProvenance(entry.manifest.id, "tv", "live", "other", "cnc:" + "a".repeat(3_660))
    private val status = AddonCombinedStatus(1, 0, 0, 0, 0, 0, 0, 1, 1)
    private val group = AddonChannelGroup("Synthetic channel", AddonChannelKind.TV, AddonChannelMatch.UNIQUE, row, listOf(row))
    private val snapshot = AddonPlaylistSnapshot(7, 1234, addonPlaylistBindings(listOf(entry)), AddonCombinedCollection(listOf(group), status))

    @Test fun `encrypted snapshot round trips without writing opaque IDs or install URLs in plaintext`() {
        val directory = temporary.newFolder()
        assertTrue(AddonPlaylistCache(directory, cipher).write(snapshot))
        val bytes = File(directory, "7.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("cnc:"))
        assertFalse(bytes.contains("synthetic/manifest"))
        assertFalse(bytes.contains("Synthetic channel"))
        val read = checkNotNull(AddonPlaylistCache(directory, cipher).read(7))
        assertEquals(snapshot.updatedAtMs, read.updatedAtMs)
        assertEquals(0L, read.publicationOrder) // volatile order never changes the v1 disk format
        assertEquals(listOf(group), read.collection.groups)
        assertEquals(status, read.collection.status)
        assertTrue(read.appliesTo(listOf(entry)))
    }

    @Test fun `repeat source selections decode once but reject tampered and missing cache files`() {
        val directory = temporary.newFolder()
        var decodes = 0
        val cache = AddonPlaylistCache(directory, cipher) { bytes ->
            decodes++
            AddonPlaylistCacheCodec.decode(bytes)
        }
        assertTrue(cache.write(snapshot))
        repeat(3) { assertEquals(snapshot.updatedAtMs, cache.read(7)?.updatedAtMs) }
        assertEquals(1, decodes)
        val next = snapshot.copy(updatedAtMs = snapshot.updatedAtMs + 1)
        assertTrue(cache.write(next))
        assertEquals(next.updatedAtMs, cache.read(7)?.updatedAtMs)
        assertEquals(2, decodes)
        val file = File(directory, "7.bin")
        file.writeBytes(file.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        assertNull(cache.read(7))
        assertTrue(file.delete())
        assertNull(cache.read(7))
        assertEquals(2, decodes)
    }

    @Test fun `a cached locator cannot silently move to a replaced or removed install`() {
        assertFalse(snapshot.appliesTo(emptyList()))
        assertFalse(snapshot.appliesTo(listOf(entry.copy(url = "https://addon.example/u/replaced/manifest.json"))))
        assertFalse(snapshot.appliesTo(listOf(entry.copy(addedAtEpochMillis = 13))))
        assertFalse(snapshot.appliesTo(listOf(entry.copy(manifest = entry.manifest.copy(version = "2.1.0")))))
    }

    @Test fun `catalogue identity requirements and order invalidate cached bindings`() {
        val original = addonPlaylistBindings(listOf(entry))
        assertEquals(original, addonPlaylistBindings(listOf(entry.copy(manifest = entry.manifest.copy(catalogs = entry.manifest.catalogs.toList())))))
        val catalog = entry.manifest.catalogs.first()
        val changedId = entry.copy(manifest = entry.manifest.copy(catalogs = listOf(catalog.copy(id = catalog.id + "-replacement"))))
        val changedRequirement = entry.copy(manifest = entry.manifest.copy(catalogs = listOf(
            catalog.copy(extras = catalog.extras + AddonExtra("genre", true, listOf("News"))),
        )))
        val orderedCatalogs = listOf(catalog, catalog.copy(id = catalog.id + "-second"))
        val ordered = entry.copy(manifest = entry.manifest.copy(catalogs = orderedCatalogs))
        val changedOrder = ordered.copy(manifest = ordered.manifest.copy(catalogs = orderedCatalogs.reversed()))
        assertFalse(snapshot.copy(installBindings = original).appliesTo(listOf(changedId)))
        assertFalse(snapshot.copy(installBindings = original).appliesTo(listOf(changedRequirement)))
        val collisionLeft = entry.copy(manifest = entry.manifest.copy(catalogs = listOf(catalog.copy(id = "a", name = "bc"))))
        val collisionRight = entry.copy(manifest = entry.manifest.copy(catalogs = listOf(catalog.copy(id = "ab", name = "c"))))
        assertFalse(addonPlaylistBindings(listOf(collisionLeft)) == addonPlaylistBindings(listOf(collisionRight)))
        val orderedBindings = addonPlaylistBindings(listOf(ordered))
        assertEquals(orderedBindings, addonPlaylistBindings(listOf(ordered.copy(manifest = ordered.manifest.copy(catalogs = orderedCatalogs.toList())))))
        assertFalse(orderedBindings == addonPlaylistBindings(listOf(changedOrder)))
    }

    @Test fun `resource type and prefix boundaries keep different stream declarations distinct`() {
        val typeBound = entry.copy(manifest = entry.manifest.copy(resources = listOf(
            AddonResource("stream", listOf("tv"), emptyList()),
        )))
        val prefixBound = entry.copy(manifest = entry.manifest.copy(resources = listOf(
            AddonResource("stream", emptyList(), listOf("tv")),
        )))
        val bound = snapshot.copy(installBindings = addonPlaylistBindings(listOf(typeBound)))
        assertTrue(bound.appliesTo(listOf(typeBound)))
        assertFalse(bound.appliesTo(listOf(prefixBound)))
        assertFalse(bound.appliesTo(listOf(typeBound.copy(manifest = typeBound.manifest.copy(resources = emptyList())))))
    }

    @Test fun `publication order accepts clock rollback and a verified withdrawal`() {
        val olderDisplayTime = snapshot.copy(updatedAtMs = 1_000, publicationOrder = 2)
        val newerPublication = snapshot.copy(updatedAtMs = 900, publicationOrder = 3)
        assertTrue(newerPublication.updatedAtMs < olderDisplayTime.updatedAtMs)
        assertTrue(newerPublication.publicationOrder > olderDisplayTime.publicationOrder)
        val empty = newerPublication.copy(
            updatedAtMs = 800,
            publicationOrder = 4,
            collection = AddonCombinedCollection(emptyList(), status.copy(contributingInstalls = 0)),
        )
        assertTrue(empty.publicationOrder > newerPublication.publicationOrder)
        assertTrue(empty.collection.groups.isEmpty())
        assertEquals(0, AddonLivePlaylist.project(empty, listOf(entry)).channels.size)
    }

    @Test fun `only complete empty refreshes can persist an authoritative withdrawal`() {
        val cache = AddonPlaylistCache(temporary.newFolder(), cipher)
        val completeEmpty = AddonCombinedCollection(emptyList(), status.copy(contributingInstalls = 0))
        val partialEmpty = AddonCombinedCollection(emptyList(), completeEmpty.status.copy(complete = 0, failed = 1))
        assertTrue(partialEmpty.shouldRetainPrevious(snapshot.collection))
        assertTrue(partialEmpty.shouldRetainPrevious(null))
        assertFalse(completeEmpty.shouldRetainPrevious(snapshot.collection))
        assertTrue(cache.write(snapshot))
        val withdrawn = snapshot.copy(updatedAtMs = 1235, collection = completeEmpty)
        assertTrue(cache.write(withdrawn))
        val read = checkNotNull(cache.read(7))
        assertEquals(withdrawn.updatedAtMs, read.updatedAtMs)
        assertEquals(withdrawn.installBindings, read.installBindings)
        assertTrue(read.collection.groups.isEmpty())
        assertEquals(completeEmpty.status, read.collection.status)
    }

    @Test fun `selected projection rejects stale bindings after removing or editing one of multiple installs`() {
        val other = entry.copy(
            url = "https://addon.example/u/other/manifest.json",
            manifest = entry.manifest.copy(id = "org.openstream.synthetic.other"),
            addedAtEpochMillis = 13,
        )
        val installed = listOf(entry, other)
        val selectedSnapshot = snapshot.copy(installBindings = addonPlaylistBindings(installed))
        fun projectionFor(profileId: Long, current: List<AddonEntry>) =
            selectedSnapshot.takeIf { it.profileId == profileId && it.appliesTo(current) }
                ?.let { AddonLivePlaylist.project(it, current) }
        assertTrue(selectedSnapshot.appliesTo(installed))
        assertEquals(1, projectionFor(7, installed)?.channels?.size)

        val afterRemove = listOf(entry)
        val afterEdit = listOf(entry, other.copy(url = "https://addon.example/u/edited/manifest.json"))
        assertNull(projectionFor(7, afterRemove))
        assertNull(projectionFor(7, afterEdit))
        assertNull(projectionFor(8, installed))
    }

    @Test fun `moved or tampered ciphertext never produces a different profile playlist`() {
        val directory = temporary.newFolder()
        val cache = AddonPlaylistCache(directory, cipher)
        assertTrue(cache.write(snapshot))
        val original = File(directory, "7.bin")
        original.copyTo(File(directory, "8.bin"))
        assertNull(cache.read(8))
        val tampered = original.readBytes()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 1).toByte()
        original.writeBytes(tampered)
        assertNull(cache.read(7))
    }

    @Test fun `native Live TV projection keeps stable non Room ids and never projects a stream URL`() {
        val first = AddonLivePlaylist.project(snapshot, listOf(entry))
        val channel = first.channels.single()
        assertTrue(channel.id < 0L)
        assertEquals(0L, channel.sourceId)
        assertEquals("", channel.streamUrl)
        assertEquals(group.name, channel.name)
        assertEquals("other", first.rows.getValue(channel.id).sources.single().itemType)
        val added = row.copy(itemId = "cnc:synthetic-extra")
        val newGroup = group.copy(name = "Added", provenance = added, members = listOf(added))
        val next = snapshot.copy(collection = AddonCombinedCollection(listOf(newGroup, group), status))
        val refreshed = AddonLivePlaylist.project(next, listOf(entry))
        assertEquals(channel.id, refreshed.channels.last().id)
    }

    @Test fun `artwork URLs are not written even inside the encrypted cache but conflicts survive`() {
        val image = "https://images.example/synthetic-private/logo.png"
        val withArt = snapshot.copy(collection = AddonCombinedCollection(
            listOf(group.copy(conflicted = true)), status, mapOf(row to image),
        ))
        val encoded = AddonPlaylistCacheCodec.encode(withArt)
        assertFalse(encoded.toString(Charsets.ISO_8859_1).contains(image))
        val read = AddonPlaylistCacheCodec.decode(encoded)
        assertTrue(read.collection.groups.single().conflicted)
        assertTrue(read.collection.artwork.isEmpty())
    }

    @Test fun `legacy multi-catalogue rows without conflict evidence stay playable but unclassified`() {
        val multiple = group.copy(members = listOf(row, row.copy(catalogId = "other")))
        val changed = snapshot.copy(collection = AddonCombinedCollection(listOf(multiple), status))
        val v1 = AddonPlaylistCacheCodec.encode(changed).dropLast(8).toByteArray()
        val old = AddonPlaylistCacheCodec.decode(v1)
        assertTrue(old.collection.groups.single().conflicted)
        assertEquals(multiple.members, old.collection.groups.single().members)
    }

    @Test fun `a rejected write will not replace the last good cache`() {
        val cache = AddonPlaylistCache(temporary.newFolder(), cipher)
        assertTrue(cache.write(snapshot))
        val invalid = group.copy(name = "x".repeat(AddonChannelDedupeLimits.MAX_NAME + 1))
        assertFalse(cache.write(snapshot.copy(collection = AddonCombinedCollection(listOf(invalid), status))))
        assertEquals(listOf(group), cache.read(7)?.collection?.groups)
    }
}
