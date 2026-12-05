package tv.own.owntv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PR 1 contract guards for the no-provider scaffold.
 *
 * These read the staged source tree rather than inflating the app, so they need no Robolectric
 * or Compose test dependency. They exist to catch the exact regressions the shipped build must not
 * allow: the launcher identity and its two categories, unsigned/unverified self-update installation,
 * Android backup, externally reachable deep-link entry points, the retired LAN/sports startup hooks,
 * the routing that makes the imported OwnTV shell the destination, and the source-flow routing that
 * keeps the upstream M3U/Xtream/LAN/backup workflows unreachable while native provider sign-in is
 * offered.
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
    fun `signed in-app update install permission is present`() {
        assertTrue(manifest.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
    }

    @Test
    fun `install callback is app-private, explicit and session bound`() {
        val receiver = Regex("""<receiver\b[^>]*UpdateInstallReceiver[^>]*>""").find(manifest)?.value
        assertTrue("UpdateInstallReceiver must be declared", receiver != null)
        assertTrue(receiver!!.contains("android:exported=\"false\""))

        val manager = read("src/main/java/tv/own/owntv/features/update/AppUpdateManager.kt")
        // targetSdk >= 35 rejects an immutable PendingIntent, and an implicit callback intent.
        assertTrue(manager.contains("PendingIntent.FLAG_MUTABLE"))
        assertFalse(manager.contains("FLAG_IMMUTABLE"))
        assertTrue(manager.contains("Intent(context, UpdateInstallReceiver::class.java)"))
        assertTrue(manager.contains("setRequireUserAction"))
        assertTrue(manager.contains("EXTRA_SESSION_ID"))
        assertTrue(manager.contains("abandonSession"))
        // The confirmation is launched by the foreground Activity, never by the Application context
        // a receiver runs in (Android 14+ silently blocks that BAL), and Installing has a real escape.
        assertTrue(manager.contains("val confirmation: StateFlow<Intent?>"))
        assertTrue(manager.contains("fun onConfirmationLaunched("))
        assertTrue(manager.contains("fun cancelInstall("))
        assertFalse(manager.contains("context.startActivity("))
        val activity = read("src/main/java/tv/own/owntv/MainActivity.kt")
        assertTrue(activity.contains("updates.confirmation.collect"))
        assertTrue(activity.contains("updates.onConfirmationLaunched("))
    }

    @Test
    fun `manual and startup update checks use the app-owned signed updater`() {
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        // Startup and manual checks share one state machine, and the once-per-launch gate remains.
        assertTrue(shell.contains("koinInject<AppUpdateManager>()"))
        assertTrue(shell.contains("startupUpdateCheckDone"))
        assertTrue(shell.contains("updateCheckOnStart"))
        assertTrue(shell.contains("updateManager.check()"))
        assertFalse(shell.contains("core.update.UpdateManager"))

        val app = read("src/main/java/tv/own/owntv/OwnTVApp.kt")
        assertTrue(app.contains("CoreBuildInfo.releaseRepo = \"\""))

        val dialog = read("src/main/java/tv/own/owntv/features/update/UpdateDialog.kt")
        assertTrue(dialog.contains("checkOnOpen"))
        assertTrue(dialog.contains("manager.check()"))
        assertTrue(dialog.contains("manager.downloadAndInstall()"))

        val about = read("src/main/java/tv/own/owntv/features/more/MorePages.kt")
        assertTrue(about.contains("R.string.ost_about_own_tv_credit"))
        assertTrue(about.contains("checkOnOpen = true"))

        val settings = read("src/main/java/tv/own/owntv/features/shell/components/SettingsScreen.kt")
        assertTrue(settings.contains("""GITHUB_REPO = "github.com/wpfyorg/openstream-tv""""))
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
    fun `provider projection refresh reaches Search and keeps the room switcher interactive`() {
        val search = read("src/main/java/tv/own/owntv/features/search/SearchViewModel.kt")
        // A re-login keeps the same source row, so only publication invalidates stale search results.
        assertTrue(search.contains("providerProjection.publication"))
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(
            shell.contains(
                "playlistInteractive = signedInProviders.size > 1 || visiblePlaylists.size > 1",
            ),
        )
    }

    @Test
    fun `compact touch onboarding scrolls and keeps the next action reachable`() {
        val frame = read("src/main/java/tv/own/owntv/features/setup/WizardFrame.kt")
        assertTrue(frame.contains("val compact = maxWidth < 720.dp || maxHeight < 560.dp"))
        assertTrue(frame.contains("WizardPanel("))
        // The compact page owns one vertical scroll; the panel itself must not create a second,
        // clipped scroll area that hides Get Started on a portrait phone.
        assertTrue(frame.contains(".verticalScroll(rememberScrollState())"))
        assertTrue(frame.contains(".safeDrawingPadding()"))
        assertTrue(frame.contains("StepDots(step, Modifier.padding(start = 10.dp), compact = true)"))
        val strings = read("src/main/res/values/strings.xml")
        assertTrue(strings.contains("""<string name="setup_welcome_title">Welcome to OpenStream TV</string>"""))
        // The upstream attribution stays where it was: this only changes the first-run title.
        assertTrue(strings.contains("App layer based on OwnTV (GPLv3)"))
    }

    @Test
    fun `LAN playlist sharing stays unreachable from More and Settings`() {
        val more = read("src/main/java/tv/own/owntv/features/more/MoreScreen.kt")
        // The page branches survive for upstream compatibility, but no sheet item offers them.
        assertFalse(more.contains("item(MoreItem.LOCAL_SYNC"))
        assertFalse(more.contains("item(MoreItem.BACKUP"))
        val settings = read("src/main/java/tv/own/owntv/features/shell/components/SettingsScreen.kt")
        assertFalse(settings.contains("open(SettingsTab.LOCAL_SYNC)"))
        assertFalse(settings.contains("open(SettingsTab.BACKUP)"))
        // The onboarding choice offers only a new profile; the LAN device-sync step has no card.
        val wizard = read("src/main/java/tv/own/owntv/features/setup/SetupWizard.kt")
        val setupChoice = wizard.substringAfter("Step.SETUP_CHOICE ->").substringBefore("Step.SYNC_DEVICE")
        assertFalse(setupChoice.contains("step = Step.SYNC_DEVICE"))
    }

    @Test
    fun `the imported OwnTV shell and its source flows are the destinations`() {
        val activity = read("src/main/java/tv/own/owntv/MainActivity.kt")
        // The real imported UI is the destination: its own shell, profile gate and onboarding.
        assertTrue(activity.contains("OwnTVShell("))
        assertTrue(activity.contains("ProfileGate("))
        assertTrue(activity.contains("Onboarding("))
        // The custom OpenStream catalogue host (its own Channels/Guide and player chrome) is not the
        // shipped destination any more.
        assertFalse(activity.contains("ProviderCatalogHost("))
        // The shell's playlist picker is the provider switcher, owned by the shell itself. The old
        // Activity-level selectPlaylist wiring was unreachable and has been removed.
        assertFalse(activity.contains("onSelectPlaylist"))
        assertFalse(activity.contains("selectPlaylist"))
        // Generic Room playlist switching is still present in the shell (the parity route the local
        // combined playlist will extend), alongside the provider picker.
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("StageRoomPlaylistMenu"))
        assertTrue(shell.contains("shellVm::setActivePlaylist"))
        // Provider sign-in is reached through OwnTV's own source chooser, not a parallel browse UI.
        val chooser = read("src/main/java/tv/own/owntv/features/setup/AddSourceChooserScreen.kt")
        assertTrue(chooser.contains("onProviders"))
    }

    @Test
    fun `upstream source forms stay out of the onboarding and source chooser`() {
        val chooser = read("src/main/java/tv/own/owntv/features/setup/AddSourceChooserScreen.kt")
        // No M3U/Xtream/Stalker form and no LAN "from your phone" listener in the add-source surface.
        assertFalse(chooser.contains("onStartM3u"))
        assertFalse(chooser.contains("onManual"))
        assertFalse(chooser.contains("onRemote"))
        val wizard = read("src/main/java/tv/own/owntv/features/setup/SetupWizard.kt")
        // The content step offers the provider session and linking existing playlists only.
        assertTrue(wizard.contains("onProviders = { step = Step.PROVIDERS }"))
        val setupChoice = wizard.substringAfter("Step.SETUP_CHOICE ->").substringBefore("Step.SYNC_DEVICE")
        assertFalse(setupChoice.contains("IMPORT_BACKUP_CHOOSER"))
        // The manual add-source steps are no longer reachable from the content step.
        val addContent = wizard.substringAfter("Step.ADD_CONTENT ->").substringBefore("Step.PROVIDERS ->")
        assertFalse(addContent.contains("ADD_SOURCE_REMOTE"))
        assertFalse(addContent.contains("Step.ADD_SOURCE"))
    }

    @Test
    fun `provider channels are projected into the imported screens' own tables`() {
        val sync = read("src/main/java/tv/own/owntv/providers/sync/ProviderRoomSync.kt")
        // The catalogue and guide land in the same Room tables Live/EPG/Home already read, and the
        // provider session manager is never written from here.
        assertTrue(sync.contains("channelDao.upsertAll"))
        assertTrue(sync.contains("epgDao.upsertProgrammes"))
        assertTrue(sync.contains("sourceDao.link"))
        assertFalse(sync.contains("manager.logout"))
        assertFalse(sync.contains("manager.switchActive"))
        // Playback is resolved per tune through the provider boundary, not from a stored URL.
        val live = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        assertTrue(live.contains("playNative("))
        assertTrue(live.contains("providerOf(channel)"))
    }
}
