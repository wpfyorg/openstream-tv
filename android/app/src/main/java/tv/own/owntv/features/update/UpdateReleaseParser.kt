package tv.own.owntv.features.update

import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The public release repository this app owns. Both the checker and the About navigation use it;
 * core's generic updater is not used because it accepts any release APK, including the retired
 * companion and OpenWrt packages.
 */
internal const val OPENSTREAM_RELEASE_REPO = "wpfyorg/openstream-tv"

/** GitHub's unauthenticated release listing, newest first. One full page is enough. */
internal const val OPENSTREAM_RELEASES_API =
    "https://api.github.com/repos/$OPENSTREAM_RELEASE_REPO/releases?per_page=100"

/** Upper bound for the release JSON; a page of release bodies is far below this. */
internal const val MAX_RELEASE_JSON_BYTES = 4L * 1024L * 1024L

/** Upper bound for a native APK. The current universal-ish flavor is about 49 MB. */
internal const val MAX_UPDATE_APK_BYTES = 150L * 1024L * 1024L

/** Release notes are rendered in a dialog; keep the same bound core used. */
internal const val MAX_RELEASE_NOTES_CHARS = 16_000

/** The only two native artifact families the app publishes. */
internal enum class UpdateFlavor(
    /** The token in the release asset name. */
    val assetToken: String,
) {
    /** The `standard` Gradle flavor: arm64-v8a plus armeabi-v7a. */
    STANDARD_ARM("standard-arm"),

    /** The `x86_64` Gradle flavor, used by emulators only. */
    X86_64("x86_64-x86_64");

    companion object {
        /**
         * Pick the artifact family from the device's primary ABI. An arm device gets the `standard`
         * flavor whether it is 64-bit or 32-bit; an x86_64 emulator gets the emulator flavor.
         * Anything else (x86, MIPS, RISC-V) has no published artifact.
         */
        fun forAbis(abis: List<String>): UpdateFlavor? = when (abis.firstOrNull()?.lowercase(Locale.ROOT)) {
            "arm64-v8a", "armeabi-v7a" -> STANDARD_ARM
            "x86_64" -> X86_64
            else -> null
        }
    }
}

/** A stable semantic version whose build metadata maps directly to the Android versionCode. */
internal data class ReleaseVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) {
    /** Without the release tag's `v` prefix. */
    val name: String = "$major.$minor.$patch"

    /**
     * major*10000 + minor*100 + patch. The release workflow injects the same value as
     * VERSION_CODE, so the checker can reject a release older than the installed app without
     * downloading it. Minor and patch are therefore limited to two digits.
     */
    val versionCode: Long = major.toLong() * 10_000L + minor * 100L + patch

    companion object {
        private val STABLE_TAG = Regex(
            """^v?(0|[1-9]\d{0,2})\.(0|[1-9]\d?)\.(0|[1-9]\d?)$""",
        )

        /** Parses only stable `X.Y.Z` / `vX.Y.Z`; no leading zeros. Prereleases do not match. */
        fun parse(raw: String): ReleaseVersion? {
            val match = STABLE_TAG.matchEntire(raw.trim()) ?: return null
            val (major, minor, patch) = match.destructured
            return ReleaseVersion(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

/** The exact native-asset name contract shared by the release workflow, checker and tests. */
internal object NativeUpdateAsset {
    private const val PREFIX = "openstream-tv-native-android-"

    private val NAME = Regex(
        """^openstream-tv-native-android-(\d{1,3}\.\d{1,2}\.\d{1,2})-(standard-arm|x86_64-x86_64)\.apk$""",
    )

    fun name(version: String, flavor: UpdateFlavor): String = "$PREFIX$version-${flavor.assetToken}.apk"

    /** Returns null for the retired companion (`openstream-tv-android-app-*`), OpenWrt `.apk`s and anything else. */
    fun parse(assetName: String): Parsed? {
        val match = NAME.matchEntire(assetName) ?: return null
        val (version, token) = match.destructured
        val flavor = UpdateFlavor.entries.firstOrNull { it.assetToken == token } ?: return null
        return Parsed(version, flavor)
    }

    internal data class Parsed(val version: String, val flavor: UpdateFlavor)
}

/** One verified native release the checker selected for this device. */
internal data class NativeRelease(
    val version: String,
    val versionCode: Long,
    val notes: String,
    val assetUrl: String,
    val assetName: String,
    val flavor: UpdateFlavor,
)

internal sealed interface ReleaseSelection {
    data class Available(val release: NativeRelease) : ReleaseSelection
    data object UpToDate : ReleaseSelection
    /** No published native APK for this device exists yet (only legacy/other assets). */
    data object NoNativeRelease : ReleaseSelection
    data object UnsupportedDevice : ReleaseSelection
}

/** Thrown when GitHub returned something that is not a release array. */
internal class ReleaseFormatException : Exception()

/**
 * Reads the GitHub Releases response and chooses the newest stable native release that:
 *  - is not a draft or prerelease and has a stable `vX.Y.Z` tag;
 *  - contains the exact asset for this device's flavor and that release's version;
 *  - points at this repository's HTTPS release-download path; and
 *  - is newer than the installed versionCode.
 *
 * The retired `openstream-tv-android-app-*.apk` companion, OpenWrt `.apk` packages and any other
 * asset are never candidates. [ReleaseSelection.NoNativeRelease] means no native APK has been
 * published yet, which is different from already running the latest native version.
 */
internal object UpdateReleaseParser {
    fun select(
        json: String,
        deviceAbis: List<String>,
        installedVersionCode: Long,
    ): ReleaseSelection {
        val flavor = UpdateFlavor.forAbis(deviceAbis) ?: return ReleaseSelection.UnsupportedDevice
        val array = try {
            JSONArray(json)
        } catch (_: JSONException) {
            throw ReleaseFormatException()
        }

        var sawNativeForFlavor = false
        var best: NativeRelease? = null
        for (index in 0 until array.length()) {
            val release = array.optJSONObject(index) ?: continue
            val candidate = parseRelease(release, flavor) ?: continue
            sawNativeForFlavor = sawNativeForFlavor || candidate.nativeForFlavor
            val available = candidate.release ?: continue
            if (available.versionCode <= installedVersionCode) continue
            if (best == null || available.versionCode > best.versionCode) best = available
        }
        return when {
            best != null -> ReleaseSelection.Available(best)
            sawNativeForFlavor -> ReleaseSelection.UpToDate
            else -> ReleaseSelection.NoNativeRelease
        }
    }

    private data class ParsedRelease(val release: NativeRelease?, val nativeForFlavor: Boolean)

    private fun parseRelease(release: JSONObject, flavor: UpdateFlavor): ParsedRelease? {
        if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) return null
        val tag = release.optString("tag_name").trim()
        val version = ReleaseVersion.parse(tag) ?: return null
        val assets = release.optJSONArray("assets") ?: return ParsedRelease(null, false)

        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name").trim()
            val parsed = NativeUpdateAsset.parse(name) ?: continue
            if (parsed.version != version.name || parsed.flavor != flavor) continue
            val size = asset.optLong("size", 0L)
            if (size <= 0L || size > MAX_UPDATE_APK_BYTES) continue
            val url = asset.optString("browser_download_url").trim()
            if (!isOfficialAssetUrl(url, tag, name)) continue
            return ParsedRelease(
                NativeRelease(
                    version = version.name,
                    versionCode = version.versionCode,
                    notes = release.optString("body").take(MAX_RELEASE_NOTES_CHARS),
                    assetUrl = url,
                    assetName = name,
                    flavor = flavor,
                ),
                nativeForFlavor = true,
            )
        }
        return ParsedRelease(null, false)
    }
}

/**
 * The asset URL must be HTTPS on github.com and point at this repository's release-download path
 * for the tag and filename we selected. GitHub's later redirect to its asset CDN is checked
 * separately by the downloader.
 */
internal fun isOfficialAssetUrl(url: String, tag: String, assetName: String): Boolean {
    val parsed = try {
        URI(url)
    } catch (_: Exception) {
        return false
    }
    if (parsed.scheme?.equals("https", ignoreCase = true) != true) return false
    val host = parsed.host ?: return false
    if (!host.equals("github.com", ignoreCase = true)) return false
    if (parsed.userInfo != null || parsed.port != -1) return false
    if (parsed.rawQuery != null || parsed.rawFragment != null) return false
    return parsed.path == "/$OPENSTREAM_RELEASE_REPO/releases/download/$tag/$assetName"
}

/** GitHub serves release downloads from github.com after redirecting to an asset CDN. */
internal fun isAllowedDownloadUrl(url: String): Boolean {
    val parsed = try {
        URI(url)
    } catch (_: Exception) {
        return false
    }
    if (!parsed.scheme.equals("https", ignoreCase = true)) return false
    if (parsed.userInfo != null || parsed.port != -1 || parsed.rawFragment != null) return false
    val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
    return when (host) {
        // A redirect may only stay on this repository's release-download path.
        "github.com" -> parsed.path?.startsWith(RELEASE_DOWNLOAD_PREFIX) == true
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com" -> true
        else -> false
    }
}

private const val RELEASE_DOWNLOAD_PREFIX = "/$OPENSTREAM_RELEASE_REPO/releases/download/"

/**
 * Redirect handling for the APK download. Auto-follow is disabled, so this resolves one hop and
 * only returns it when the next URL is an allowlisted HTTPS origin.
 */
internal object UpdateDownloadPolicy {
    const val MAX_REDIRECTS = 5

    fun resolveRedirect(current: String, location: String?): String? {
        if (location.isNullOrBlank()) return null
        val next = try {
            URI(current).resolve(location).toString()
        } catch (_: Exception) {
            return null
        }
        return next.takeIf(::isAllowedDownloadUrl)
    }
}
