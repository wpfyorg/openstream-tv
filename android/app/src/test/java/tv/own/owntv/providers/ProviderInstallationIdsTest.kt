package tv.own.owntv.providers

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The installation ids are the one piece of device identity the app owns, so the contract is
 * narrow: two distinct 16-hex values, reused across readers, repaired when a stored line is
 * unusable, and never regenerated merely because a provider signed out (logout does not touch this
 * file). Storage is a plain file so these tests can exercise the same class without Android.
 */
class ProviderInstallationIdsTest {

    private fun newFile(): File {
        val directory = Files.createTempDirectory("provider-installation-ids").toFile()
        return File(directory, ProviderInstallationIds.FILE_NAME)
    }

    private val hex = Regex("^[0-9a-f]{16}$")

    @Test
    fun `a fresh install gets two distinct valid ids and stores both`() {
        val file = newFile()
        val ids = ProviderInstallationIds(file)

        val jioTv = ids.jioTvDeviceId()
        val jioTvPlus = ids.jioTvPlusAndroidId()

        assertTrue("jiotv id must be 16 hex characters: $jioTv", hex.matches(jioTv))
        assertTrue("jiotv+ id must be 16 hex characters: $jioTvPlus", hex.matches(jioTvPlus))
        assertNotEquals(jioTv, jioTvPlus)

        val stored = file.readText()
        assertTrue(stored.contains("${ProviderInstallationIds.KEY_JIO_TV}=$jioTv"))
        assertTrue(stored.contains("${ProviderInstallationIds.KEY_JIO_TV_PLUS}=$jioTvPlus"))
    }

    @Test
    fun `a fresh reader reuses the ids a previous launch stored`() {
        val file = newFile()
        val first = ProviderInstallationIds(file)
        val jioTv = first.jioTvDeviceId()
        val jioTvPlus = first.jioTvPlusAndroidId()
        val airtel = first.airtelDeviceId()
        val vzy = first.vzyDeviceId()

        val second = ProviderInstallationIds(file)

        assertEquals(jioTv, second.jioTvDeviceId())
        assertEquals(jioTvPlus, second.jioTvPlusAndroidId())
        assertEquals(airtel, second.airtelDeviceId())
        assertEquals(vzy, second.vzyDeviceId())
        assertTrue(hex.matches(airtel))
        assertTrue(vzy.matches(Regex("^ATV_[0-9a-f]{16}$")))
    }

    @Test
    fun `valid stored values are reused verbatim`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        file.writeText(
            "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n",
        )
        val ids = ProviderInstallationIds(file)

        assertEquals("0123456789abcdef", ids.jioTvDeviceId())
        assertEquals("fedcba9876543210", ids.jioTvPlusAndroidId())
        assertTrue(file.readText().contains("${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n"))
        assertTrue(file.readText().contains("${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n"))
    }

    @Test
    fun `an unusable value is repaired without replacing a valid sibling`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        file.writeText(
            "${ProviderInstallationIds.KEY_JIO_TV}=not-a-device-id\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n",
        )
        val ids = ProviderInstallationIds(file)

        val repaired = ids.jioTvDeviceId()
        assertTrue(hex.matches(repaired))
        assertEquals("fedcba9876543210", ids.jioTvPlusAndroidId())

        // The repaired value is what a later launch sees, so the identity is stable from here on.
        assertEquals(repaired, ProviderInstallationIds(file).jioTvDeviceId())
    }

    @Test
    fun `invalid Airtel and VZY ids are persisted while valid Jio ids stay unchanged`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        file.writeText(
            "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n" +
                "${ProviderInstallationIds.KEY_AIRTEL}=invalid-airtel\n" +
                "${ProviderInstallationIds.KEY_VZY}=invalid-vzy\n",
        )

        val first = ProviderInstallationIds(file)
        val airtel = first.airtelDeviceId()
        val vzy = first.vzyDeviceId()

        assertTrue(hex.matches(airtel))
        assertTrue(vzy.matches(Regex("^ATV_[0-9a-f]{16}$")))
        assertEquals("0123456789abcdef", first.jioTvDeviceId())
        assertEquals("fedcba9876543210", first.jioTvPlusAndroidId())

        val reloaded = ProviderInstallationIds(file)
        assertEquals(airtel, reloaded.airtelDeviceId())
        assertEquals(vzy, reloaded.vzyDeviceId())
        assertEquals("0123456789abcdef", reloaded.jioTvDeviceId())
        assertEquals("fedcba9876543210", reloaded.jioTvPlusAndroidId())
    }

    @Test
    fun `two providers never share one stored identity`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        file.writeText(
            "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=0123456789abcdef\n",
        )
        val ids = ProviderInstallationIds(file)

        assertEquals("0123456789abcdef", ids.jioTvDeviceId())
        assertNotEquals(ids.jioTvDeviceId(), ids.jioTvPlusAndroidId())
        assertNotEquals(
            ProviderInstallationIds(file).jioTvDeviceId(),
            ProviderInstallationIds(file).jioTvPlusAndroidId(),
        )
    }

    @Test
    fun `a missing file is treated as a fresh install`() {
        val file = File(requireNotNull(newFile().parentFile), "nested/missing/${ProviderInstallationIds.FILE_NAME}")
        val ids = ProviderInstallationIds(file)

        assertTrue(hex.matches(ids.jioTvDeviceId()))
        assertTrue(hex.matches(ids.jioTvPlusAndroidId()))
        assertTrue(file.isFile)
    }
}
