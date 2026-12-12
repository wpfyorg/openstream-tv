package tv.own.owntv

import org.junit.Assert.assertEquals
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
 * keeps the upstream LAN/backup workflows unreachable while native provider sign-in is
 * offered.
 */
class ScaffoldContractTest {

    /** Gradle runs :app's JVM tests with the module directory as the working directory. */
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    /** The repository root, two levels above the :app module (`android/app`). */
    private fun readRepo(relative: String): String {
        val root = checkNotNull(moduleDir.parentFile?.parentFile) {
            "cannot locate the repository root from ${moduleDir.absolutePath}"
        }
        return File(root, relative).readText()
    }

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
        assertTrue(shell.contains("playlistInteractive = selectableSources.size > 1 || canSelectAddon"))
        assertTrue(shell.contains("val canSelectAddon = selectableSources.any"))
    }

    @Test
    fun `entertainment sections open the isolated add-on browser without changing the active provider`() {
        val path = "src/main/java/tv/own/owntv/features/"
        // Live TV's add-on entry is the shared source picker (see the next test), not a second
        // browse button on its channel list.
        assertFalse(read(path + "live/LiveScreen.kt").contains("AddonBrowseSection"))
        for (screen in listOf("movies/MoviesScreen.kt", "series/SeriesScreen.kt")) {
            // Both the Cinematic and Separate panels toolbars expose the same browser.
            assertEquals(2, Regex("AddonBrowseSection\\.ENTERTAINMENT").findAll(read(path + screen)).count())
        }
        val button = read(path + "addons/AddonBrowseButton.kt")
        assertTrue(button.contains("val active = profile ?: return null"))
        assertTrue(button.contains("active.id == it && !active.isKids"))
        assertTrue(button.contains("key(selectedId, section)"))
        assertFalse(button.contains("setActivePlaylist"))
    }

    @Test
    fun `Live TV offers the virtual add-on playlist through the one source inventory`() {
        val path = "src/main/java/tv/own/owntv/features/"
        val menu = read(path + "shell/components/PlaylistPickerDialog.kt")
        val shell = read(path + "shell/OwnTVShell.kt")
        val button = read(path + "addons/AddonBrowseButton.kt")
        assertTrue(menu.contains("SourceInventoryKind.ADDON"))
        assertTrue(shell.contains("StageSourceInventoryMenu"))
        assertTrue(shell.contains("shellVm.selectSource(ref)"))
        assertTrue(shell.contains("if (showPlaylistPicker) shellVm.refreshAddonAvailability()"))
        assertTrue(button.contains("if (addonAdultProfileId() == null) return"))
        assertFalse(button.contains("setActivePlaylist"))
        val live = read(path + "live/LiveViewModel.kt")
        assertTrue(live.contains("addon.filtered(query, filters, topic)"))
        assertTrue(live.contains("PagingData.from(visible)"))
        val tune = live.substringAfter("private fun playAddonChannel(").substringBefore("internal fun watchAddonChoice(")
        assertTrue(tune.contains("nativeHost.openAddon("))
        assertTrue(tune.contains("title = row.name"))
        assertTrue(tune.contains("automaticFallback = preferred == null"))
    }

    @Test
    fun `Playlists confirms activation before exposing a clear route to Live TV`() {
        val path = "src/main/java/tv/own/owntv/features/"
        val settings = read(path + "settings/SettingsViewModel.kt")
        val playlists = read(path + "settings/ManageSourcesScreen.kt")
        val settingsPage = read(path + "shell/components/SettingsScreen.kt")
        val shell = read(path + "shell/OwnTVShell.kt")

        assertTrue(settings.contains("SourceActivation(ref, ActivationPhase.SWITCHING)"))
        assertTrue(settings.contains("inventory.first { items -> items.any { it.ref == ref && it.active } }"))
        assertTrue(settings.contains("ActivationPhase.CONFIRMED else ActivationPhase.FAILED"))
        assertTrue(playlists.contains("R.string.ost_sources_switch_confirmed"))
        assertTrue(playlists.contains("R.string.ost_sources_open_live_tv"))
        assertTrue(playlists.contains("active && onOpenLiveTv != null"))
        assertTrue(settingsPage.contains("onOpenLiveTv = onOpenLiveTv"))
        assertTrue(shell.contains("onOpenLiveTv = { restoreFocus = false; onSelectSection(MainSection.LIVE_TV) }"))
    }

    @Test
    fun `Live TV routes D-pad Up from the first channel to the browse strip with sources one step away`() {
        val path = "src/main/java/tv/own/owntv/features/"
        val list = read(path + "live/LiveScreen.kt")
        val guide = read(path + "epg/EpgScreen.kt")
        val shell = read(path + "shell/OwnTVShell.kt")
        // The Guide still owns its tool row, so its Up goes straight to the source picker.
        assertTrue(guide.contains("onClick = sourcesAction"))
        assertTrue(guide.contains("sourcesAction != null && sourcesFocus.requestFocus()"))
        // The list's first Up lands on the compact browse control; the same source picker is its
        // Sources row, so the two views still reach the same place without a permanent tool row.
        assertTrue(list.contains("runCatching { browseMenuFocus.requestFocus() }"))
        assertTrue(list.contains("onSources = sourcesAction?.let"))
        assertTrue(list.contains("onOpenSources.takeIf { lockedKey == null }"))
        assertTrue(guide.contains("onOpenSources.takeIf { liveMode }"))
        assertEquals(2, Regex("onOpenSources = if \\(playlistInteractive\\)").findAll(shell).count())
    }

    @Test
    fun `signed out provider rows cannot reach Home Search More or the rail`() {
        val home = read("src/main/java/tv/own/owntv/features/home/HomeViewModel.kt")
        assertTrue(home.contains("isProviderChannelVisible("))
        assertTrue(home.contains("providerProjection.publication"))
        assertTrue(home.contains("providerSessions.state"))
        val search = read("src/main/java/tv/own/owntv/features/search/SearchViewModel.kt")
        assertTrue(search.contains("providerVisibleSources("))
        assertTrue(search.contains("providerProjection.publication"))
        val more = read("src/main/java/tv/own/owntv/features/more/MoreCountsViewModel.kt")
        assertTrue(more.contains("providerVisibleSources("))
        val rail = read("src/main/java/tv/own/owntv/features/shell/RailCountsViewModel.kt")
        assertTrue(rail.contains("providerVisibleSources("))
        assertTrue(rail.contains("isProviderChannelVisible("))
        val settings = read("src/main/java/tv/own/owntv/features/settings/SettingsViewModel.kt")
        assertTrue(settings.contains("isProviderSourceVisible("))
        assertTrue(settings.contains("val loadedSources: StateFlow<List<SourceEntity>?> = combine("))
        val epgSources = read("src/main/java/tv/own/owntv/features/settings/EpgSourcesViewModel.kt")
        assertTrue(epgSources.contains("visibleSources(pid)"))
        val customize = read("src/main/java/tv/own/owntv/features/customize/CustomizeViewModel.kt")
        assertTrue(customize.contains("providerVisibleSources("))
        val customizeItems = read("src/main/java/tv/own/owntv/features/customize/CustomizeItemsViewModel.kt")
        assertTrue(customizeItems.contains("providerVisibleSources("))
        val sports = read("src/main/java/tv/own/owntv/features/sports/SportsViewModel.kt")
        assertTrue(sports.contains("providerVisibleSources("))
        val sportsSettings = read("src/main/java/tv/own/owntv/features/sports/SportsSettingsViewModel.kt")
        assertTrue(sportsSettings.contains("providerVisibleSources("))
        val sportsPlayback = read("src/main/java/tv/own/owntv/features/sports/SportsPlayback.kt")
        assertTrue(sportsPlayback.contains("providerVisibleSources("))
        // The pill and picker follow the one inventory, which is built from the same provider-filtered
        // source flow as every other consumer; the first signed-in provider is never assumed.
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("val inventory by shellVm.inventory.collectAsStateWithLifecycle()"))
        assertTrue(shell.contains("StageSourceInventoryMenu("))
        assertTrue(shell.contains("activeInventory"))
        assertFalse(shell.contains("signedInProviders.first().provider"))
        val shellVm = read("src/main/java/tv/own/owntv/features/shell/ShellViewModel.kt")
        assertTrue(shellVm.contains("isProviderSourceVisible(it.url, activeProvider)"))
        assertTrue(shellVm.contains("visibleActivePlaylistId(id, sources)"))
        val projection = read("src/main/java/tv/own/owntv/providers/sync/ProviderRoomSync.kt")
        assertTrue(projection.contains("adoptProviderDefault(sourceId, providerSources)"))
        assertTrue(projection.contains("PROJECTION_RECOVERY_MS"))
        assertTrue(projection.contains("guideDays"))
        // Projection updates by local id; core's upsertAll is INSERT OR REPLACE and would orphan favourites.
        assertTrue(projection.contains("categoryDao.updateAll(updatedCategories)"))
        assertTrue(projection.contains("channelDao.updateAll(updatedRows)"))
        val settingsScreen = read("src/main/java/tv/own/owntv/features/shell/components/SettingsScreen.kt")
        assertTrue(settingsScreen.contains("ManageSourcesScreen(onBack = { tab = SettingsTab.ROOT }"))
        val picker = read("src/main/java/tv/own/owntv/features/shell/components/PlaylistPickerDialog.kt")
        assertTrue(picker.contains("onOpenRoomPlaylists"))
    }

    @Test
    fun `native playback and history refuse an inactive provider`() {
        val live = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        assertTrue(live.contains("isProviderPlaybackAllowed("))
        assertTrue(live.contains("fun ensurePlaying(channel: ChannelEntity): Boolean"))
        val byId = live.substringAfter("suspend fun ensurePlayingByIdAsync(").substringBefore("private var historyJob")
        assertTrue(byId.contains("channelDao.getById(channelId)"))
        assertTrue(byId.contains("if (!isProviderPlayable(providerOf(channel))) return false"))
        // Both the synchronous entry point and the coroutine that actually tunes check again.
        assertTrue(live.contains("if (!isProviderPlayable(providerOf(channel))) return false"))
        assertTrue(live.contains("if (!isProviderPlayable(providerOf(channel))) return"))
        // History is gated before the debounce and once more after it.
        assertTrue(live.contains("if (!isProviderPlayable(providerOf(channel))) return@launch"))
        // Direct-tune must not report Found for a source that just left the active set.
        assertTrue(live.contains("if (!stillCurrent() || current.sourceId !in selection.sourceIds) return DirectTuneResult.Cancelled"))
        assertTrue(live.contains("providerSessions.state.value.revision == generation"))
        assertTrue(live.contains("isVisibleToActiveProfile(row)"))
        // A dialled channel that is already playing supersedes a pending Add-on frame gate.
        val providerNumberTune = live.substringAfter("suspend fun tuneByNumber(number: Int)")
            .substringBefore("private suspend fun tuneAddonByNumber")
        val addonNumberTune = live.substringAfter("private suspend fun tuneAddonByNumber(")
            .substringBefore("    /** The bounded provider-order window")
        assertTrue(providerNumberTune.contains("clearPendingAddonPick()"))
        assertTrue(addonNumberTune.contains("clearPendingAddonPick()"))
        // Clearing the gate must also restore a channel that was stopped in the background.
        assertTrue(providerNumberTune.contains("nativeHost.foreground()"))
        assertTrue(addonNumberTune.contains("nativeHost.foreground()"))
        // A provider:// placeholder cannot be handed to the recorder.
        assertTrue(live.contains("if (isProviderChannel(channel)) return"))
        assertTrue(live.contains("if (isProviderChannel(channel)) return null"))
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        assertTrue(epg.contains("providerOfChannelStream(channel.streamUrl) != null) return"))
        assertTrue(epg.contains("providerOfSourceUrl(sourceUrl)"))
        // Multiview's playlist engines cannot carry a provider tune, and the browse menu hides
        // recorder actions for the same marker.
        val screen = read("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")
        assertTrue(screen.contains("providerChannel = vm.isProviderChannel(ch)"))
        assertTrue(screen.contains("if (!providerChannel) {"))
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("!liveVm.isProviderChannel(first)"))
        assertTrue(live.contains("if (isProviderChannel(channel)) return"))
        // Native playback joins the sealed-category guard and the foreground resume waits for it.
        val sealed = read("src/main/java/tv/own/owntv/features/shell/SealedPlaybackEffect.kt")
        assertTrue(sealed.contains("liveVm.nativeTune.value != null"))
        assertTrue(sealed.contains("liveVm.stopNativeTune()"))
        assertTrue(shell.contains("shellVm.afterSealCheck { liveVm.onNativeForeground(foregroundEpoch) }"))
        // A channel change keeps the viewer's provider-player volume and mute.
        val engine = read("src/main/java/tv/own/owntv/features/playback/Media3NativePlayerEngine.kt")
        assertTrue(engine.contains("initialVolume: Int = 100"))
        val native = read("src/main/java/tv/own/owntv/features/playback/NativeTunePlayback.kt")
        assertTrue(Regex("Media3NativePlayerEngine\\(\\s*context, client, if \\(silent\\) 0 else lastVolume, lastAudibleVolume,").containsMatchIn(native))
    }

    @Test
    fun `shell provider playback has one audio focus owner while standalone Media3 retains focus handling`() {
        val engine = read("src/main/java/tv/own/owntv/features/playback/Media3NativePlayerEngine.kt")
        val native = read("src/main/java/tv/own/owntv/features/playback/NativeTunePlayback.kt")
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        val standalone = read("src/main/java/tv/own/owntv/features/playback/NativeLivePlayerScreen.kt")
        assertTrue(engine.contains("audioManagedByPlaybackSession: Boolean = false"))
        assertTrue(engine.contains("val ownsAudioFocus = !audioManagedByPlaybackSession && !silentPreview"))
        assertTrue(engine.contains("setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, ownsAudioFocus)"))
        assertTrue(engine.contains("setHandleAudioBecomingNoisy(!silentPreview)"))
        assertTrue(engine.contains(".setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)"))
        assertTrue(native.contains("audioManagedByPlaybackSession = !previewOnly"))
        assertTrue(native.contains("val silent = previewOnly && previewMuted"))
        assertTrue(shell.contains("playbackSession.attach("))
        assertTrue(shell.contains("nativeTune != null -> nativeTune!!.player"))
        assertTrue(standalone.contains("Media3NativePlayerEngine(context.applicationContext, client)"))
    }

    @Test
    fun `provider rows never offer dead recordings, multiview tiles or hidden archive players`() {
        // The Guide's programme actions build the same menu Live TV uses; a provider channel's
        // provider:// placeholder cannot be recorded, so neither the menu nor the day page may offer
        // a Record that the recorder would silently drop. Existing rows stay cancellable.
        val guide = read("src/main/java/tv/own/owntv/features/epg/GuideStage.kt")
        assertTrue(guide.contains("val recordable = !addon && tv.own.owntv.providers.sync.providerOfChannelStream(ch.streamUrl) == null"))
        assertTrue(guide.contains("else -> if (!addon && upcoming && recordable) ({ vm.record(ch, p) }) else null"))
        // A pre-existing series rule stays stoppable on a provider channel; only a new rule is refused.
        // Add-on rows are always excluded, including the stop-existing-rule path.
        assertTrue(guide.contains("onSeries = if (!addon && upcoming && (recordable || seriesRule != null))"))
        assertTrue(guide.contains("!addon && !upcoming && canCatchup && recording == null && recordable) ({ vm.record(ch, p) }) else null"))
        // A Multiview tile runs a playlist engine, which cannot carry a provider tune: the grid
        // refuses the channel outright, and the picker hides the provider's folders and channels.
        val grid = read("src/main/java/tv/own/owntv/features/multiview/MultiviewState.kt")
        assertTrue(grid.contains("if (live.isProviderChannel(channel)) return"))
        val live = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        assertTrue(live.contains("val providerSourceIds: StateFlow<Set<Long>>"))
        assertTrue(live.contains("sourceId = sourceId,"))
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("val providerSourceIds by liveVm.providerSourceIds.collectAsStateWithLifecycle()"))
        assertTrue(shell.contains("browserRailItems.filterNot { it.sourceId != null && it.sourceId in providerSourceIds }"))
        assertTrue(shell.contains("zapChannels.filterNot(liveVm::isProviderChannel)"))
        assertTrue(shell.contains("} else if (pickChannels.isNotEmpty()) {"))
        // A catch-up jump always starts the internal timeshift, so its fullscreen follow must not be
        // held back by the external live-player setting (which only routes live tunes elsewhere).
        val screen = read("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")
        assertTrue(screen.contains("if (vm.playCatchupAt(ch, offset)) onFullscreen()"))
        assertFalse(screen.contains("playCatchupAt(ch, offset) && !externalPlayerOn"))
    }

    @Test
    fun `installer confirmation waits for the foreground and Installing has a bounded escape`() {
        val manager = read("src/main/java/tv/own/owntv/features/update/AppUpdateManager.kt")
        assertTrue(manager.contains("delay(CONFIRMATION_WINDOW_MS)"))
        assertTrue(manager.contains("delay(INSTALL_WATCHDOG_MS)"))
        assertTrue(manager.contains("fun expireInstall("))
        assertTrue(manager.contains("fun cancelInstall("))
        assertTrue(manager.contains("InstallCancelledException"))
        assertTrue(manager.contains("installGeneration"))
        assertFalse(manager.contains("context.startActivity("))
        val activity = read("src/main/java/tv/own/owntv/MainActivity.kt")
        assertTrue(activity.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue(activity.contains("updates.onConfirmationLaunched(launched)"))
        val dialog = read("src/main/java/tv/own/owntv/features/update/UpdateDialog.kt")
        assertTrue(dialog.contains("val installing = state is AppUpdateManager.State.Installing"))
        assertTrue(dialog.contains("dismissOnBackPress = !installing"))
        assertTrue(dialog.contains("onDismiss = { if (!installing) dismiss() }"))
        // Closing while Android waits for the install grant must not leave the permission text
        // pinned to the update card, and the card itself must not drop a staged APK it still needs.
        assertTrue(dialog.contains("manager.deferInstallPermission()"))
        // The startup card is a notification: it only hides itself. If it deferred or reset the
        // manager while the About dialog owned the permission request, returning from the
        // permission screen could no longer resume the install.
        val toast = read("src/main/java/tv/own/owntv/features/update/UpdateStatusToast.kt")
        assertFalse(toast.contains("manager.reset()"))
        assertFalse(toast.contains("manager.deferInstallPermission()"))
        assertTrue(toast.contains("onDone()"))
        // The card's own callback is the host's, so the reset must not live there either.
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertFalse(shell.contains("onDone = { showStartupToast = false; updateManager.reset() }"))
        assertTrue(shell.contains("onDone = { showStartupToast = false }"))
    }

    @Test
    fun `a box without a system installer hands the update to its own installer`() {
        val manager = read("src/main/java/tv/own/owntv/features/update/AppUpdateManager.kt")
        // The per-app "install unknown apps" grant is asked for before the download, not discovered
        // from a session failure whose message names nothing the user can act on.
        assertTrue(manager.contains("State.NeedsInstallPermission"))
        assertTrue(manager.contains("canRequestPackageInstalls"))
        // A missing confirmation activity, or a session service that refuses to create a session,
        // switches to the device installer instead of failing the download.
        assertTrue(manager.contains("fun onHandOffFinished("))
        assertTrue(manager.contains("fun deferInstallPermission("))
        assertTrue(manager.contains("requestHandOff"))
        assertTrue(manager.contains("val handOff: StateFlow<File?>"))
        // The hand-off is launched by the Activity, like the session confirmation.
        assertFalse(manager.contains("context.startActivity("))

        val installer = read("src/main/java/tv/own/owntv/features/update/UpdateInstaller.kt")
        assertTrue(installer.contains("Intent.ACTION_VIEW"))
        assertTrue(installer.contains("APK_MIME_TYPE"))
        assertTrue(installer.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(installer.contains("com.android.packageinstaller"))

        val activity = read("src/main/java/tv/own/owntv/MainActivity.kt")
        assertTrue(activity.contains("updates.handOff.collect"))
        assertTrue(activity.contains("updates.onHandOffFinished("))
        // onResume, not onStart: a cancelled translucent resolver resumes without starting again.
        assertTrue(activity.contains("updates.onForeground()"))

        // Package visibility: the APK VIEW intent must be declared to be resolvable on Android 11+.
        assertTrue(manifest.contains("application/vnd.android.package-archive"))
    }

    @Test
    fun `release workflow validates every signing secret and PRs build the shrunk APK`() {
        val release = readRepo(".github/workflows/release.yml")
        listOf(
            "ANDROID_KEYSTORE_BASE64",
            "ANDROID_KEYSTORE_PASSWORD",
            "ANDROID_KEY_ALIAS",
            "ANDROID_KEY_PASSWORD",
        ).forEach { secret ->
            assertTrue("release.yml must validate $secret", release.contains(secret))
        }
        assertTrue(release.contains("for name in"))
        val app = readRepo(".github/workflows/android-app.yml")
        assertTrue(app.contains(":app:assembleStandardRelease"))
        val build = read("build.gradle.kts")
        assertTrue(build.contains("isMinifyEnabled = true"))
        assertTrue(build.contains("isShrinkResources = true"))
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
        assertFalse(read("src/main/java/tv/own/owntv/features/shell/components/SettingsScreen.kt").contains("onOpenPlaylist"))
        assertFalse(read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt").contains("onOpenPlaylist"))
        // One source inventory now serves the provider rows, the cached add-on channels and every
        // ordinary playlist, with one selection authority for the pill and Settings.
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("StageSourceInventoryMenu"))
        assertTrue(shell.contains("shellVm.selectSource(ref)"))
        // Provider sign-in is reached through OwnTV's own source chooser, not a parallel browse UI.
        val chooser = read("src/main/java/tv/own/owntv/features/setup/AddSourceChooserScreen.kt")
        assertTrue(chooser.contains("onProviders"))
    }

    @Test
    fun `source chooser restores local imports and add-ons without exposing the LAN listener`() {
        val chooser = read("src/main/java/tv/own/owntv/features/setup/AddSourceChooserScreen.kt")
        val sources = read("src/main/java/tv/own/owntv/features/settings/ManageSourcesScreen.kt")
        val app = read("src/main/java/tv/own/owntv/OwnTVApp.kt")
        assertTrue(chooser.indexOf("onClick = onProviders") in 0 until chooser.indexOf("onClick = onAddons"))
        assertTrue(chooser.indexOf("onClick = onAddons") in 0 until chooser.indexOf("onClick = onManualPlaylist"))
        assertTrue(sources.contains("onManualPlaylist = { typeM3uFromPairedPhone = false; addMode = AddMode.MANUAL }"))
        assertTrue(sources.contains("onTypeFromPairedPhone = if (activeAdultProfile)"))
        assertTrue(sources.contains("typeM3uFromPairedPhone = true; addMode = AddMode.MANUAL"))
        assertTrue(sources.contains("AddMode.MANUAL -> AddSourceScreen("))
        assertTrue(sources.contains("vm.addM3u("))
        assertTrue(sources.contains("vm.addXtream("))
        assertTrue(sources.contains("features.addons.AddonsScreen("))
        assertTrue(app.contains("addonsModule,"))
        assertFalse(chooser.contains("onRemote"))
        assertFalse(sources.contains("addMode = AddMode.REMOTE"))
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
    fun `paired phone playlist typing is reachable only through the adult-gated manual setup`() {
        val sources = read("src/main/java/tv/own/owntv/features/settings/ManageSourcesScreen.kt")
        assertTrue(sources.contains("shouldShowPairedPhonePlaylistInput"))
        assertTrue(sources.contains("onTypeFromPairedPhone = if (activeAdultProfile)"))
        assertTrue(sources.contains("typeM3uFromPairedPhone = true; addMode = AddMode.MANUAL"))
        assertTrue(sources.contains("typeM3uFromPairedPhone = false; addMode = AddMode.MANUAL"))
        assertTrue(sources.contains("typeM3uFromPairedPhone = typeM3uFromPairedPhone"))
        assertTrue(read("src/main/java/tv/own/owntv/features/setup/AddSourceScreen.kt").contains("autoEdit = typeM3uFromPairedPhone && !editing"))
        assertFalse(sources.contains("onEditFromPhone = {"))
    }

    @Test
    fun `provider channels are projected into the imported screens' own tables`() {
        val sync = read("src/main/java/tv/own/owntv/providers/sync/ProviderRoomSync.kt")
        // The catalogue and guide land in the same Room tables Live/EPG/Home already read, and the
        // provider session manager is never written from here.
        assertTrue(sync.contains("channelDao.insertAll(newRows)"))
        assertTrue(sync.contains("channelDao.updateAll(updatedRows)"))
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
