package tv.own.owntv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PR 1 contract guards for the no-provider scaffold.
 *
 * These read the staged source tree rather than inflating the app, so they need no Robolectric
 * or Compose test dependency. They exist to catch the exact regressions PR 1 must not allow:
 * the launcher identity and its two categories, self-update installation, Android backup,
 * externally reachable deep-link entry points, the retired LAN/sports startup hooks, and the
 * routing that keeps every profile state on the native catalogue or the Provider Manager (PR 2
 * replaced the no-provider scaffold screen; PR 3 added the active provider's catalogue while the
 * manager remains the only sign-in/switch/sign-out surface).
 */
class ScaffoldContractTest {

    /** Gradle runs :app's JVM tests with the module directory as the working directory. */
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    private val manifest: String get() = read("src/main/AndroidManifest.xml")

    /** The contents of one required XML element; fails the test if the element is absent. */
    private fun xmlBlock(xml: String, tag: String): String {
        val start = xml.indexOf("<$tag>")
        val end = xml.indexOf("</$tag>")
        assertTrue("<$tag> element missing or malformed", start >= 0 && end > start)
        return xml.substring(start + "<$tag>".length, end)
    }

    @Test
    fun `app keeps its own package identity and OpenStream label`() {
        val build = read("build.gradle.kts")
        assertTrue(build.contains("""applicationId = "org.wpfy.openstreamtv""""))
        // The Kotlin namespace stays upstream's so the imported sources keep compiling.
        assertTrue(build.contains("""namespace = "tv.own.owntv""""))
        assertTrue(manifest.contains("""android:label="@string/ost_app_name""""))
    }

    @Test
    fun `every launcher activity keeps both launcher categories`() {
        val activities = Regex("<activity\\b[^>]*>.*?</activity>", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifest)
            .map { it.value }
            .toList()
        val launcherActivities = activities.filter {
            it.contains("android.intent.category.LAUNCHER") ||
                it.contains("android.intent.category.LEANBACK_LAUNCHER")
        }
        assertTrue("no launcher activity found", launcherActivities.isNotEmpty())
        launcherActivities.forEach { activity ->
            val name = Regex("""android:name="([^"]+)"""").find(activity)?.groupValues?.get(1) ?: "<unnamed>"
            assertTrue("$name must carry LEANBACK_LAUNCHER", activity.contains("android.intent.category.LEANBACK_LAUNCHER"))
            assertTrue("$name must carry LAUNCHER", activity.contains("android.intent.category.LAUNCHER"))
        }
        val main = launcherActivities.first { it.contains("""android:name=".MainActivity"""") }
        assertTrue(main.contains("android.intent.category.LEANBACK_LAUNCHER"))
        assertTrue(main.contains("android.intent.category.LAUNCHER"))
    }

    @Test
    fun `self-update install permission is not present`() {
        assertFalse(manifest.contains("REQUEST_INSTALL_PACKAGES"))
    }

    @Test
    fun `automatic and device-transfer backup stay excluded`() {
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        val domains = listOf("root", "file", "database", "sharedpref", "external")
        val fullBackup = read("src/main/res/xml/backup_rules.xml")
        domains.forEach { domain ->
            assertTrue("backup_rules.xml must exclude $domain", fullBackup.contains("""<exclude domain="$domain" path="." />"""))
        }
        // API 31+ runs cloud backup AND device-to-device transfer as separate channels: allowBackup
        // does not cover D2D, so each block must exist and exclude every domain on its own.
        val extraction = read("src/main/res/xml/data_extraction_rules.xml")
        listOf("cloud-backup", "device-transfer").forEach { block ->
            val section = xmlBlock(extraction, block)
            assertTrue("$block element must not be empty", section.isNotBlank())
            domains.forEach { domain ->
                assertTrue("$block must exclude $domain", section.contains("""<exclude domain="$domain" path="." />"""))
            }
        }
    }

    @Test
    fun `no browsable deep link lets an outside intent reach the scaffold`() {
        assertFalse(manifest.contains("android.intent.category.BROWSABLE"))
        assertFalse(manifest.contains("""android:scheme="owntv""""))
    }

    @Test
    fun `startup LAN sync and upstream sports services stay retired`() {
        val app = read("src/main/java/tv/own/owntv/OwnTVApp.kt")
        assertFalse(app.contains("LocalAutoSyncStarter"))
        assertFalse(app.contains("SportsRepository"))
    }

    @Test
    fun `every profile state is routed to the native catalogue or provider manager`() {
        val activity = read("src/main/java/tv/own/owntv/MainActivity.kt")
        // The host shows the active provider's catalogue, and the real Provider Manager with no
        // active session or when the catalogue opens the provider chooser.
        assertTrue(activity.contains("ProviderCatalogHost("))
        // The upstream source-onboarding wizard must never be composed.
        assertFalse(activity.contains("Onboarding("))
        // Nor may the gate or the shell be composed before a provider exists.
        assertFalse(activity.contains("OwnTVShell("))
        assertFalse(activity.contains("ProfileGate("))
    }
}
