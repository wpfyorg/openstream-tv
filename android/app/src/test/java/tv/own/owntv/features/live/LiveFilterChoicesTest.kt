package tv.own.owntv.features.live

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.addons.UNKNOWN_FACET

/**
 * The Live strip's labels are built without Compose so their order can be pinned offline: the
 * country pill reads the profile's own codes, an add-on group keeps the add-on's title, and the
 * unclassified marker is always last. No test resolves a URL or opens a device resource.
 */
class LiveFilterChoicesTest {

    private val locale = Locale.US
    private val unknown = "Unclassified"

    @Test
    fun `countries are localized and sorted by the display name`() {
        val choices = countryFilterChoices(listOf("US", "DE", "GB"), locale, unknown)

        assertEquals(listOf("DE", "GB", "US"), choices.map { it.id })
        assertEquals(listOf("Germany", "United Kingdom", "United States"), choices.map { it.label })
    }

    @Test
    fun `an add-on country marker stays last and invalid values are shown unchanged`() {
        val choices = countryFilterChoices(listOf("US", UNKNOWN_FACET, "not-a-region"), locale, unknown)

        assertEquals(UNKNOWN_FACET, choices.last().id)
        assertEquals("Unclassified", choices.last().label)
        assertEquals(setOf("US", "not-a-region"), choices.dropLast(1).map { it.id }.toSet())
        assertEquals("not-a-region", choices.first { it.id == "not-a-region" }.label)
        assertEquals("United States", choices.first { it.id == "US" }.label)
    }

    @Test
    fun `language captions use the viewer locale and place unknown last`() {
        val choices = languageFilterChoices(listOf("hin", UNKNOWN_FACET, "eng"), locale, unknown)
        assertEquals(listOf("eng", "hin", UNKNOWN_FACET), choices.map { it.id })
        assertEquals(listOf("English", "Hindi", unknown), choices.map { it.label })
    }

    @Test
    fun `an empty country facet offers no chips`() {
        assertTrue(countryFilterChoices(emptyList(), locale, unknown).isEmpty())
    }

    @Test
    fun `add-on groups keep the catalog names and put the unknown group last`() {
        val choices = groupFilterChoices(listOf("News", UNKNOWN_FACET, "Movies"), locale, unknown)

        assertEquals(listOf("Movies", "News", UNKNOWN_FACET), choices.map { it.id })
        assertEquals(unknown, choices.last().label)
    }

    @Test
    fun `sorting is stable for equal labels and does not depend on input order`() {
        val a = groupFilterChoices(listOf("News", "Movies", "Documentary"), locale, unknown)
        val b = groupFilterChoices(listOf("Documentary", "News", "Movies"), locale, unknown)

        assertEquals(a, b)
    }
}
