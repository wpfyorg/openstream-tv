package tv.own.owntv.features.addons

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AddonPresetGuideCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = AddonPresetKey(12, "region-a")
    private val ids = setOf("Exact.Service")
    private val hash = guideBindingHash(ids)
    private val record = AddonGuideGeneration(
        "original-consent", hash, 10_000L,
        listOf(AddonGuideProgramme("Exact.Service", 1_000L, 15_000L, "Current test show")),
    )

    @Test fun `offline restart keeps the prior good import without reading network or provider state`() {
        val directory = temporary.newFolder()
        assertTrue(AddonPresetGuideCache(directory).replace(key, record))
        val cache = AddonPresetGuideCache(directory)
        val restored = checkNotNull(cache.read(key, record.authorization, hash))
        assertEquals(record, restored)
        assertEquals("Current test show", restored.programmes.addonNowNext(11_000L)?.now?.title)
        assertNull(restored.programmes.addonNowNext(15_000L))
    }

    @Test fun `same XMLTV ID in multiple sources and profiles stays independent`() {
        val cache = AddonPresetGuideCache(temporary.newFolder())
        val otherSource = AddonPresetKey(key.profile, "region-b")
        val otherProfile = AddonPresetKey(88, key.preset)
        val changed = record.copy(programmes = listOf(record.programmes.single().copy(title = "Other guide")))
        assertTrue(cache.replace(key, record))
        assertTrue(cache.replace(otherSource, changed))
        assertNull(cache.read(otherProfile, record.authorization, hash))
        assertEquals(record, cache.read(key, record.authorization, hash))
        assertEquals(changed, cache.read(otherSource, record.authorization, hash))
        cache.remove(key)
        assertNull(cache.read(key, record.authorization, hash))
        assertEquals(changed, cache.read(otherSource, record.authorization, hash))
    }

    @Test fun `a changed exact binding or new authorization never reads the old generation`() {
        val cache = AddonPresetGuideCache(temporary.newFolder())
        assertTrue(cache.replace(key, record))
        assertNotEquals(hash, guideBindingHash(setOf("exact.service")))
        assertEquals(guideBindingHash(setOf("a", "b")), guideBindingHash(linkedSetOf("b", "a")))
        assertNull(cache.read(key, "re-activated", hash))
        assertNull(cache.read(key, record.authorization, guideBindingHash(setOf("exact.service"))))
        assertEquals(record, cache.read(key, record.authorization, hash))
    }

    @Test fun `unusable update leaves old bytes and a truncated cache never partially loads`() {
        val directory = temporary.newFolder()
        val cache = AddonPresetGuideCache(directory)
        assertTrue(cache.replace(key, record))
        val invalid = record.copy(programmes = listOf(record.programmes.single().copy(title = "")))
        assertFalse(cache.replace(key, invalid))
        assertEquals(record, AddonPresetGuideCache(directory).read(key, record.authorization, hash))
        val file = File(directory, "12-region-a.bin")
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertNull(AddonPresetGuideCache(directory).read(key, record.authorization, hash))
    }
}
