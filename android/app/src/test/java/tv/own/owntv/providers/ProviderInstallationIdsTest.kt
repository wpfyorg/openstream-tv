package tv.own.owntv.providers

import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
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
    fun `a dangling installation record is not treated as absent`() {
        val file = newFile().toPath()
        val missingTarget = file.resolveSibling("unavailable-installation-ids")
        try {
            Files.createSymbolicLink(file, missingTarget)
        } catch (unsupported: UnsupportedOperationException) {
            assumeNoException(unsupported)
        } catch (error: FileSystemException) {
            val permissionDenied = error is AccessDeniedException ||
                error.reason?.contains("permission denied", ignoreCase = true) == true ||
                error.reason?.contains("privilege", ignoreCase = true) == true
            if (permissionDenied) assumeNoException(error) else throw error
        }

        val ids = ProviderInstallationIds(file.toFile())
        assertTrue(hex.matches(ids.jioTvDeviceId()))
        assertTrue(runCatching { ids.requireJioTvDeviceId() }.exceptionOrNull() is IOException)
        assertEquals(missingTarget, Files.readSymbolicLink(file))
        assertFalse(Files.exists(missingTarget))
    }

    @Test
    fun `an existing record is not replaced when reading it fails with an IOException`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        val original =
            "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n" +
                "${ProviderInstallationIds.KEY_AIRTEL}=0011223344556677\n" +
                "${ProviderInstallationIds.KEY_VZY}=8899aabbccddeeff\n"
        file.writeText(original)

        val ids = ProviderInstallationIds(file, SecureRandom()) { throw IOException("transient read failure") }

        assertTrue(hex.matches(ids.jioTvDeviceId()))
        assertTrue(hex.matches(ids.jioTvPlusAndroidId()))
        assertTrue(hex.matches(ids.airtelDeviceId()))
        assertTrue(ids.vzyDeviceId().matches(Regex("^ATV_[0-9a-f]{16}$")))
        try {
            ids.requireJioTvDeviceId()
            throw AssertionError("transfer must not accept an unconfirmed identity")
        } catch (_: IOException) {
            // The unreadable record must not be replaced by process-only values.
        }
        // The record that could not be read is left exactly as it was, and no repair is attempted.
        assertEquals(original, file.readText())
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    @Test
    fun `transfer access refuses an unconfirmed fresh write while adapters retain process ids`() {
        val file = newFile()
        val ids = ProviderInstallationIds(file, writeFile = { _, _ -> throw IOException("temporary write failure") })

        assertTrue(hex.matches(ids.jioTvDeviceId()))
        try {
            ids.requireJioTvDeviceId()
            throw AssertionError("transfer must require a confirmed persistent identity")
        } catch (_: IOException) {
            // Retryable storage failure; ordinary provider callers can still use their process id.
        }
        assertFalse(file.exists())
    }

    @Test
    fun `an existing record is not replaced when reading it fails with a permission error`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        val original =
            "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
                "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n"
        file.writeText(original)

        val ids = ProviderInstallationIds(file, SecureRandom()) { throw SecurityException("permission denied") }

        assertTrue(hex.matches(ids.jioTvDeviceId()))
        assertEquals(original, file.readText())
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    @Test
    fun `valid unchanged Jio identity stays confirmed when sibling repair fails`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        val original = "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n"
        file.writeText(original)
        val ids = ProviderInstallationIds(file, writeFile = { _, _ -> throw IOException("repair failed") })

        assertEquals("0123456789abcdef", ids.requireJioTvDeviceId())
        assertTrue(runCatching { ids.requireJioTvPlusAndroidId() }.exceptionOrNull() is IOException)
        assertEquals(original, file.readText())
    }

    @Test
    fun `transfer can confirm existing IDs after a transient read failure without rewriting them`() {
        val file = newFile()
        val original = "${ProviderInstallationIds.KEY_JIO_TV}=0123456789abcdef\n" +
            "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=fedcba9876543210\n" +
            "${ProviderInstallationIds.KEY_AIRTEL}=0011223344556677\n" +
            "${ProviderInstallationIds.KEY_VZY}=8899aabbccddeeff\n"
        file.writeText(original)
        var readable = false
        val ids = ProviderInstallationIds(file, writeFile = { _, _ -> error("must not rewrite a valid record") }) {
            if (!readable) throw IOException("temporary read failure")
            it.readText()
        }

        assertTrue(runCatching { ids.requireJioTvDeviceId() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { ids.requireJioTvPlusAndroidId() }.exceptionOrNull() is IOException)
        assertEquals(original, file.readText())
        readable = true
        assertEquals("0123456789abcdef", ids.requireJioTvDeviceId())
        assertEquals("fedcba9876543210", ids.requireJioTvPlusAndroidId())
        assertEquals("0123456789abcdef", ids.jioTvDeviceId())
        assertEquals(original, file.readText())
    }

    @Test
    fun `a first-launch write can be retried without minting a second identity`() {
        val file = newFile()
        var writable = false
        val ids = ProviderInstallationIds(file, writeFile = { target, text ->
            if (!writable) throw IOException("temporary write failure")
            target.writeText(text)
        })

        val fallback = ids.jioTvDeviceId()
        assertTrue(runCatching { ids.requireJioTvDeviceId() }.exceptionOrNull() is IOException)
        assertFalse(file.exists())
        writable = true
        assertEquals(fallback, ids.requireJioTvDeviceId())
        assertEquals(fallback, ProviderInstallationIds(file).jioTvDeviceId())
    }

    @Test
    fun `repeated repair attempts preserve the distinct JioTV plus ID already handed to the adapter`() {
        val file = newFile()
        val originalId = "0123456789abcdef"
        val original = "${ProviderInstallationIds.KEY_JIO_TV}=$originalId\n" +
            "${ProviderInstallationIds.KEY_JIO_TV_PLUS}=$originalId\n"
        file.writeText(original)
        var writable = false
        val ids = ProviderInstallationIds(file, writeFile = { target, text ->
            if (!writable) throw IOException("temporary repair failure")
            target.writeText(text)
        })

        val provisional = ids.jioTvPlusAndroidId()
        assertNotEquals(originalId, provisional)
        repeat(2) {
            assertEquals(originalId, ids.requireJioTvDeviceId())
            assertTrue(runCatching { ids.requireJioTvPlusAndroidId() }.exceptionOrNull() is IOException)
            assertEquals(provisional, ids.jioTvPlusAndroidId())
            assertEquals(original, file.readText())
        }
        writable = true
        assertEquals(provisional, ids.requireJioTvPlusAndroidId())
        val persisted = ProviderInstallationIds(file)
        assertEquals(originalId, persisted.requireJioTvDeviceId())
        assertEquals(provisional, persisted.requireJioTvPlusAndroidId())
    }

    @Test
    fun `an empty readable record is repaired`() {
        val file = newFile()
        requireNotNull(file.parentFile).mkdirs()
        file.writeText("")

        val ids = ProviderInstallationIds(file)

        val jioTv = ids.jioTvDeviceId()
        assertTrue(hex.matches(jioTv))
        assertTrue(file.length() > 0)
        assertEquals(jioTv, ProviderInstallationIds(file).jioTvDeviceId())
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
