package tv.own.owntv.features.live

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Guards the virtual add-on row action boundary without requiring a device or real add-on. */
class AddonLiveActionsContractTest {
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun source(relative: String): String = File(moduleDir, relative).readText()

    @Test
    fun `long press and remote menu open choices for the channel on that row`() {
        val screen = source("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")
        assertTrue(screen.contains("Key.Menu -> { contextChannel = channel; contextChannelId = channel.id; true }"))
        assertTrue(screen.contains("onLongClick = { contextChannel = channel; contextChannelId = channel.id }"))
        assertTrue(screen.contains("contextChannel?.takeIf(vm::isAddonRow)?.let { ch ->"))
        assertTrue(screen.contains("name = ch.name,"))
        assertTrue(screen.contains("sources = vm.addonChoices(ch),"))
    }

    @Test
    fun `virtual add-on rows do not enter the ordinary Room action menu`() {
        val screen = source("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")
        assertTrue(screen.contains("contextChannel?.takeUnless(vm::isAddonRow)?.let { ch ->"))
        val addonMenu = screen.substringAfter("contextChannel?.takeIf(vm::isAddonRow)?.let { ch ->")
            .substringBefore("// Long-press an ordinary channel → quick actions.")
        assertTrue(addonMenu.contains("AddonLiveChoices("))
        assertTrue(!addonMenu.contains("ChannelContextMenu("))
        assertTrue(!addonMenu.contains("vm.toggleFavorite"))
        assertTrue(!addonMenu.contains("vm.renameChannel"))
        assertTrue(!addonMenu.contains("vm.hideChannel"))
        assertTrue(!addonMenu.contains("vm.recordNow"))
    }

    @Test
    fun `the source chooser retains Auto and each real source choice`() {
        val choices = source("src/main/java/tv/own/owntv/features/addons/AddonLiveChoices.kt")
        assertTrue(choices.contains("onAuto: () -> Unit"))
        assertTrue(choices.contains("text = stringResource(R.string.ost_addons_combined_auto)"))
        assertTrue(choices.contains("sources.forEach { source ->") || choices.contains("items(sources, key = { it.provenance.scopedRequestKey() })"))
        assertTrue(choices.contains("onSelect(source)"))
    }

    @Test
    fun `fullscreen add-on handoff masks the old surface before releasing its decoder`() {
        val live = source("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        val handoff = live.substringAfter("private fun playAddonChannel(").substringBefore("internal fun watchAddonChoice(")
        assertTrue(handoff.indexOf("addonHandoffs.begin()") in 0 until handoff.indexOf("awaitFrame()"))
        assertTrue(handoff.indexOf("!addonHandoffs.canFinishFrames(pending.token, epoch)") in 0 until handoff.indexOf("nativePreviewHost.stop()"))
        assertTrue(handoff.indexOf("nativePreviewHost.stop()") in 0 until handoff.indexOf("nativeHost.openAddon("))
        val shell = source("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        val surfaces = shell.substringAfter("val native = nativeTune").substringBefore("val audioOnlyMedia")
        assertTrue(surfaces.indexOf("addonHandoff != null -> Box(") in 0 until surfaces.indexOf("native != null -> key(native.sink)"))
        assertTrue(surfaces.contains("OwnTVSpinner("))
        val tune = source("src/main/java/tv/own/owntv/features/playback/AddonDirectNativeTune.kt")
        assertTrue(tune.contains("MutableStateFlow<NativeLivePhase?>(NativeLivePhase.CONNECTING)"))
    }
}
