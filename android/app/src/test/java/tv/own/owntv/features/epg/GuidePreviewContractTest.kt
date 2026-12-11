package tv.own.owntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contract guards for the TV Guide's preview tile (the 16:9 video above the EPG grid).
 *
 * The owner's screenshot showed a JioTV+ row with its logo and programme metadata but no picture: the
 * guide only ever drove Live TV's playlist engine, and a provider projection row must never enter that
 * engine. These read the staged source so no device or Compose test harness is needed, and pin the
 * incremental fix: the guide's tile runs the existing authenticated preview-only native tune for a
 * provider row, through the same decision Live TV's stage uses, on one surface.
 */
class GuidePreviewContractTest {

    /** Gradle runs :app's JVM tests with the module directory as the working directory. */
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    private val epgScreen get() = read("src/main/java/tv/own/owntv/features/epg/EpgScreen.kt")
    private val guideStage get() = read("src/main/java/tv/own/owntv/features/epg/GuideStage.kt")
    private val liveStage get() = read("src/main/java/tv/own/owntv/features/live/LiveStage.kt")
    private val panePreview get() = read("src/main/java/tv/own/owntv/features/live/NativePanePreview.kt")
    private val liveVm get() = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
    private val nativeHost get() = read("src/main/java/tv/own/owntv/features/playback/NativeTunePlayback.kt")
    private val shell get() = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")

    private fun between(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        if (from < 0) return ""
        val to = text.indexOf(end, from + start.length)
        return if (to < 0) text.substring(from) else text.substring(from + start.length, to)
    }

    private fun count(text: String, needle: String): Int {
        var found = 0
        var at = text.indexOf(needle)
        while (at >= 0) {
            found++
            at = text.indexOf(needle, at + needle.length)
        }
        return found
    }

    @Test
    fun `both guide entry points reach one shared tile that runs the native preview`() {
        // Live TV's Guide view and the standalone Guide are the same EpgScreen composable, so the
        // wiring lives inside it; both call sites keep handing it the player's exclusive surface.
        val guideCall = between(shell, "liveView == tv.own.owntv.core.settings.SettingsRepository.LiveView.GUIDE -> EpgScreen(", "selectedSection == MainSection.LIVE_TV -> LiveScreen(")
        assertEquals(true, guideCall.contains("liveMode = true"))
        assertEquals(true, guideCall.contains("previewEnabled = playerMode == PlayerMode.NONE"))
        val standaloneCall = between(shell, "selectedSection == MainSection.EPG -> EpgScreen(", "tv.own.owntv.features.shell.components.StageStatusCluster(")
        assertEquals(true, standaloneCall.contains("previewEnabled = playerMode == PlayerMode.NONE"))
        assertFalse(standaloneCall.contains("liveMode = true"))
        // The tile's provider row is previewed through this pane's decision: the channel the pane was
        // asked to play, only while the preview is on and no full/mini player owns the surface.
        assertTrue(epgScreen.contains("native = guideNative?.tune,"))
        assertTrue(epgScreen.contains("nativeStarting = guideNative?.starting == true,"))
        assertTrue(epgScreen.contains("isProviderChannel = liveVm::isProviderChannel"))
        assertTrue(epgScreen.contains("paneChannelId = paneChannel?.id"))
        assertTrue(epgScreen.contains("showVideo = effectivePreview && (!previewOnOk || paneChannel != null)"))
        assertTrue(epgScreen.contains("rememberNativePanePreview(liveVm, it)"))
        assertTrue(guideStage.contains("native: NativeTuneUi? = null,"))
    }

    @Test
    fun `only one surface is drawn and the logo stays behind it until the first frame`() {
        assertTrue(guideStage.contains("val playing = native == null && !nativeStarting && showVideo && previewState != tv.own.owntv.player.LivePreviewEngine.State.ERROR &&"))
        assertTrue(guideStage.contains("if (native != null) key(native.sink) {"))
        assertTrue(guideStage.contains("NativeVideoSurface(native.sink, false, aspectRatio, Modifier.fillMaxSize())"))
        assertTrue(guideStage.contains("if (buffering) OwnTVSpinner(sizeDp = 24)"))
        assertTrue(guideStage.contains("if (nativeStarting || (native == null && showVideo && previewState == tv.own.owntv.player.LivePreviewEngine.State.LOADING)) OwnTVSpinner(sizeDp = 24)"))
        assertTrue(liveStage.contains("if (loading || nativePreview?.starting == true) OwnTVSpinner(sizeDp = 28)"))
        assertTrue(liveStage.contains("val native = nativePreview?.tune"))
    }

    @Test
    fun `the native preview is the started, preview-only tune and both panes share it`() {
        // Foreground only: the tune is cancelled and released when the composition stops or leaves.
        assertTrue(panePreview.contains("lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(panePreview.contains("vm.runNativePreview(channel, muted = !audio)"))
        assertTrue(panePreview.contains("key(vm, channel.id, audio, lifecycle)"))
        assertTrue(panePreview.contains("NativePanePreview(starting = true)"))
        assertTrue(panePreview.contains("withFrameNanos { }"))
        assertTrue(panePreview.indexOf("withFrameNanos { }") < panePreview.indexOf("vm.runNativePreview(channel, muted = !audio)"))
        // Live TV's stage decides through the same function instead of its own copy.
        assertTrue(liveStage.contains("nativePaneChannel(channel, vm::isProviderChannel, requestedChannelId, showVideo)"))
        assertFalse(liveStage.contains("runNativePreview("))
        assertFalse(epgScreen.contains("runNativePreview("))
        // A preview tune never refreshes a stored provider credential.
        assertTrue(liveVm.contains("previewOnly = true,"))
        assertTrue(nativeHost.contains("allowsAuthRefresh = !previewOnly"))
    }

    @Test
    fun `playlist rows keep the shared preview and provider rows never enter it`() {
        assertTrue(liveVm.contains("if (isProviderChannel(channel)) {"))
        assertTrue(liveVm.contains("live.stopExo()"))
        assertTrue(liveVm.contains("nativePreviewHost.stop()"))
        assertTrue(liveVm.contains("live.preview(channel, muted = !livePreviewAudio.value)"))
        // Prompt deallocation: stopping the preview releases the native tune and clears both picks.
        val stop = between(liveVm, "fun stopPreview() {", "\n    }")
        assertTrue(stop.contains("nativePreviewHost.stop()"))
        assertTrue(stop.contains("_previewChannel.value = null"))
        assertTrue(stop.contains("_paneChannel.value = null"))
    }

    @Test
    fun `native tune gives up playlist players once without cancelling its own pick`() {
        val provider = between(liveVm, "private fun playNative(", "private fun releasePlaylistPlaybackForNative()")
        val handoff = between(liveVm, "private fun releasePlaylistPlaybackForNative()", "\n    }")
        val addon = between(liveVm, "private fun startAddonFrameGate(", "internal fun watchAddonChoice(")
        assertTrue(provider.contains("releasePlaylistPlaybackForNative()"))
        assertTrue(addon.contains("releasePlaylistPlaybackForNative()"))
        assertFalse(provider.contains("live.cancelTune()"))
        assertFalse((provider + addon + handoff).contains("previewEngine.stop()"))
        assertTrue(handoff.contains("live.releaseForArchive()"))
        assertTrue(handoff.contains("player.stop()"))
    }

    @Test
    fun `the pane cannot acquire a tune behind the full player or a hidden folder`() {
        val run = between(liveVm, "internal suspend fun runNativePreview(", "val owned =")
        assertTrue(run.contains("!livePreviewEnabled.value || nativeTune.value != null || paneChannel.value?.id != channel.id"))
        assertTrue(run.contains("isVisibleToActiveProfile(channel)"))
        assertTrue(run.contains("in hiddenCategoryIds.value"))
    }

    @Test
    fun `the guide keeps its own debounce, preview toggle and audio choice`() {
        // OK-first vs auto-follow: the follow waits for the highlight to settle.
        assertTrue(epgScreen.contains("val effectivePreview = guideEffectivePreview(state.addonScope, previewEnabled, livePreviewSetting, guidePreview)"))
        assertTrue(guideEffectivePreview(false, previewEnabled = true, livePreview = true, guidePreview = true))
        assertFalse(guideEffectivePreview(true, previewEnabled = true, livePreview = true, guidePreview = true))
        assertTrue(epgScreen.contains("if (!effectivePreview || !previewArmed) return@LaunchedEffect"))
        assertTrue(epgScreen.contains("if (!previewOnOk) delay(700)"))
        // Guide preview switched off stops what is already playing.
        assertTrue(epgScreen.contains("if (!guidePreview && previewEnabled) liveVm.stopPreview()"))
        // Preview audio opt-in re-opens the tune muted or audible; it is the viewer's setting.
        assertTrue(panePreview.contains("muted = !audio"))
        // The tile is asked to play once per channel/preview change, not on every recomposition.
        assertEquals(1, count(epgScreen, "rememberNativePanePreview(liveVm, it)"))
    }

    @Test
    fun `guide has no inline add-ons popup and leaving it for settings releases preview`() {
        assertFalse(epgScreen.contains("AddonBrowseButton("))
        val handoff = between(shell, "LaunchedEffect(selectedSection, playerMode) {\n        if (selectedSection != MainSection.LIVE_TV", "\n    }")
        assertTrue(handoff.contains("selectedSection != MainSection.EPG && playerMode == PlayerMode.NONE) liveVm.stopPreview()"))
        assertTrue(shell.contains("openAddons = openSetupAddons && addonEligible"))
    }
}
