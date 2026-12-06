package tv.own.owntv.features.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleaseParserTest {

    @Test
    fun `stable versions map to the release versionCode formula`() {
        assertEquals(10000L, ReleaseVersion.parse("1.0.0")?.versionCode)
        assertEquals(10800L, ReleaseVersion.parse("v1.8.0")?.versionCode)
        assertEquals(11234L, ReleaseVersion.parse("v1.12.34")?.versionCode)
    }

    @Test
    fun `prerelease and malformed tags are not stable versions`() {
        assertNull(ReleaseVersion.parse("v1.8.0-beta.1"))
        assertNull(ReleaseVersion.parse("1.8"))
        assertNull(ReleaseVersion.parse("nightly"))
        assertNull(ReleaseVersion.parse("v1.8.100"))
        assertNull(ReleaseVersion.parse("v01.8.0"))
        assertNull(ReleaseVersion.parse("v1.08.0"))
    }

    @Test
    fun `native asset naming rejects the retired companion and OpenWrt packages`() {
        assertEquals(
            "openstream-tv-native-android-1.8.0-standard-arm.apk",
            NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM),
        )
        assertEquals(
            "openstream-tv-native-android-1.8.0-x86_64-x86_64.apk",
            NativeUpdateAsset.name("1.8.0", UpdateFlavor.X86_64),
        )
        assertNull(NativeUpdateAsset.parse("openstream-tv-android-app-1.7.0.apk"))
        assertNull(NativeUpdateAsset.parse("openstream-1.7.0-r1_aarch64_cortex-a53.apk"))
        assertNull(NativeUpdateAsset.parse("openstream-1.7.0-r1_x86_64.apk"))
        assertNull(NativeUpdateAsset.parse("openstream-tv-native-android-1.8.0-universal.apk"))
        assertNull(NativeUpdateAsset.parse("openstream-tv-native-android-1.8.0-standard-x86_64.apk"))
    }

    @Test
    fun `standard arm device selects the standard arm native asset`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name)),
            deviceAbis = listOf("arm64-v8a", "armeabi-v7a"),
            installedVersionCode = ReleaseVersion.parse("1.7.0")!!.versionCode,
        )
        val available = selection as ReleaseSelection.Available
        assertEquals("1.8.0", available.release.version)
        assertEquals(10800L, available.release.versionCode)
        assertEquals(name, available.release.assetName)
        assertEquals(UpdateFlavor.STANDARD_ARM, available.release.flavor)
    }

    @Test
    fun `32-bit arm device also selects the standard arm native asset`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name)),
            deviceAbis = listOf("armeabi-v7a", "armeabi"),
            installedVersionCode = 0,
        )
        assertTrue(selection is ReleaseSelection.Available)
    }

    @Test
    fun `x86_64 device selects only the emulator native asset`() {
        val x86 = NativeUpdateAsset.name("1.8.0", UpdateFlavor.X86_64)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", x86)),
            deviceAbis = listOf("x86_64", "x86"),
            installedVersionCode = 0,
        )
        assertEquals(x86, (selection as ReleaseSelection.Available).release.assetName)
    }

    @Test
    fun `unsupported abi is not offered another flavor`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        assertEquals(
            ReleaseSelection.UnsupportedDevice,
            UpdateReleaseParser.select(
                json = releases(release("v1.8.0", name)),
                deviceAbis = listOf("x86"),
                installedVersionCode = 0,
            ),
        )
    }

    @Test
    fun `v1_7_0 legacy companion and OpenWrt assets are never an update`() {
        val json = """
            [{
              "tag_name": "v1.7.0",
              "draft": false,
              "prerelease": false,
              "body": "release",
              "assets": [
                {"name": "openstream-tv-android-app-1.7.0.apk", "size": 90000000,
                 "browser_download_url": "https://github.com/wpfyorg/openstream-tv/releases/download/v1.7.0/openstream-tv-android-app-1.7.0.apk"},
                {"name": "openstream-1.7.0-r1_aarch64_cortex-a53.apk", "size": 1000,
                 "browser_download_url": "https://github.com/wpfyorg/openstream-tv/releases/download/v1.7.0/openstream-1.7.0-r1_aarch64_cortex-a53.apk"}
              ]
            }]
        """.trimIndent()
        assertEquals(
            ReleaseSelection.NoNativeRelease,
            UpdateReleaseParser.select(json, listOf("arm64-v8a"), installedVersionCode = 0),
        )
    }

    @Test
    fun `prerelease and draft releases are skipped`() {
        val name = NativeUpdateAsset.name("1.9.0", UpdateFlavor.STANDARD_ARM)
        val stableName = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(
                release("v1.9.0", name, prerelease = true),
                release("v1.8.0", stableName, draft = true),
                release("v1.7.5", NativeUpdateAsset.name("1.7.5", UpdateFlavor.STANDARD_ARM)),
            ),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals("1.7.5", (selection as ReleaseSelection.Available).release.version)
    }

    @Test
    fun `newest stable release without a native asset does not hide an older native release`() {
        val native = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(
                release("v1.9.0", "openstream-tv-android-app-1.9.0.apk"),
                release("v1.8.0", native),
            ),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals("1.8.0", (selection as ReleaseSelection.Available).release.version)
    }

    @Test
    fun `asset version must match its release tag`() {
        val selection = UpdateReleaseParser.select(
            json = releases(
                release(
                    "v1.8.0",
                    "openstream-tv-native-android-1.7.0-standard-arm.apk",
                ),
            ),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals(ReleaseSelection.NoNativeRelease, selection)
    }

    @Test
    fun `unofficial http and wrong-repository asset urls are skipped`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val wrongRepo = "https://github.com/other/repo/releases/download/v1.8.0/$name"
        val insecure = "http://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/$name"
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name, url = wrongRepo), release("v1.8.1", name)),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals(ReleaseSelection.NoNativeRelease, selection)
        assertEquals(
            ReleaseSelection.NoNativeRelease,
            UpdateReleaseParser.select(
                json = releases(release("v1.8.0", name, url = insecure)),
                deviceAbis = listOf("arm64-v8a"),
                installedVersionCode = 0,
            ),
        )
    }

    @Test
    fun `zero-sized native assets are skipped`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name, size = 0)),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals(ReleaseSelection.NoNativeRelease, selection)
    }

    @Test
    fun `oversized native assets are skipped`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name, size = MAX_UPDATE_APK_BYTES + 1)),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals(ReleaseSelection.NoNativeRelease, selection)
    }

    @Test
    fun `installed build at or above the release versionCode is up to date`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        assertEquals(
            ReleaseSelection.UpToDate,
            UpdateReleaseParser.select(
                json = releases(release("v1.8.0", name)),
                deviceAbis = listOf("arm64-v8a"),
                installedVersionCode = ReleaseVersion.parse("1.8.0")!!.versionCode,
            ),
        )
        // The intentionally-high debug STB versionCode (99999) can never be replaced by a release.
        assertEquals(
            ReleaseSelection.UpToDate,
            UpdateReleaseParser.select(
                json = releases(release("v1.8.0", name)),
                deviceAbis = listOf("arm64-v8a"),
                installedVersionCode = 99_999L,
            ),
        )
    }

    @Test
    fun `release notes are bounded`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        val selection = UpdateReleaseParser.select(
            json = releases(release("v1.8.0", name, body = "x".repeat(20_000))),
            deviceAbis = listOf("arm64-v8a"),
            installedVersionCode = 0,
        )
        assertEquals(MAX_RELEASE_NOTES_CHARS, (selection as ReleaseSelection.Available).release.notes.length)
    }

    @Test
    fun `official asset url check is exact`() {
        val name = NativeUpdateAsset.name("1.8.0", UpdateFlavor.STANDARD_ARM)
        assertTrue(
            isOfficialAssetUrl(
                "https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/$name",
                "v1.8.0",
                name,
            ),
        )
        assertTrue(
            !isOfficialAssetUrl(
                "https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/other.apk",
                "v1.8.0",
                name,
            ),
        )
        val failure = runCatching {
            UpdateReleaseParser.select("not json", listOf("arm64-v8a"), 0)
        }.exceptionOrNull()
        assertTrue(failure is ReleaseFormatException)

        assertTrue(isAllowedDownloadUrl("https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/$name"))
        assertTrue(isAllowedDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset/file"))
        assertTrue(isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/file?x=1"))
        assertFalse(isAllowedDownloadUrl("https://example.invalid/$name"))
        assertFalse(isAllowedDownloadUrl("http://release-assets.githubusercontent.com/file"))
        assertFalse(isAllowedDownloadUrl("https://release-assets.githubusercontent.com:8443/file"))
        assertFalse(isAllowedDownloadUrl("https://user@release-assets.githubusercontent.com/file"))
        assertFalse(isAllowedDownloadUrl("https://github.com/other/repo/releases/download/v1.8.0/$name"))
        assertFalse(isAllowedDownloadUrl("https://sub.githubusercontent.com/file"))
    }

    @Test
    fun `redirects are checked before the follow-up request`() {
        val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/file?x=1"
        assertEquals(cdn, UpdateDownloadPolicy.resolveRedirect("https://github.com/release", cdn))
        assertEquals(
            "https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/b.apk",
            UpdateDownloadPolicy.resolveRedirect(
                "https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/a.apk",
                "/wpfyorg/openstream-tv/releases/download/v1.8.0/b.apk",
            ),
        )
        assertNull(UpdateDownloadPolicy.resolveRedirect("https://github.com/release", "http://example.invalid/file"))
        assertNull(UpdateDownloadPolicy.resolveRedirect("https://github.com/release", "https://example.invalid/file"))
        assertNull(UpdateDownloadPolicy.resolveRedirect("https://github.com/release", "https://github.com:8443/file"))
        assertNull(UpdateDownloadPolicy.resolveRedirect("https://github.com/release", null))
    }

    private fun releases(vararg releases: String): String = "[${releases.joinToString(",")}]"

    private fun release(
        tag: String,
        assetName: String,
        url: String = "https://github.com/wpfyorg/openstream-tv/releases/download/$tag/$assetName",
        body: String = "notes",
        prerelease: Boolean = false,
        draft: Boolean = false,
        size: Long = 49L * 1024L * 1024L,
    ): String = """
        {
          "tag_name": "$tag",
          "draft": $draft,
          "prerelease": $prerelease,
          "body": "$body",
          "assets": [
            {"name": "$assetName", "size": $size, "browser_download_url": "$url"}
          ]
        }
    """.trimIndent()
}
