package tv.own.owntv.features.live

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the browse-surface shape without inflating the app: the Live list shows the group strip
 * (country pill, All topics, chips) and one compact menu, not the old row of source/search/sort/
 * Guide/Add-ons buttons. Add-on setup and its persisted filters stay on the Add-ons settings screen.
 */
class LiveTopStripContractTest {

    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    @Test
    fun `the Live browse surface is the strip plus one compact menu`() {
        val screen = read("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")

        assertTrue(screen.contains("LiveFilterStrip("))
        assertTrue(screen.contains("LiveBrowseMenuButton("))
        assertTrue(screen.contains("LiveBrowseMenu("))
        // The five-button tool row is gone from the browse surface.
        assertFalse(screen.contains("AddonLiveFilterTool("))
        assertFalse(screen.contains("AddonBrowseButton("))
        // Search is revealed on demand, not permanently toolrowed.
        assertTrue(screen.contains("if (searchVisible) {"))
        // The strip is handed the same provider/add-on choice models.
        assertTrue(screen.contains("addonTopics"))
        assertTrue(screen.contains("providerTopics"))
        assertTrue(screen.contains("vm.selectAddonTopic("))
        assertTrue(screen.contains("Modifier.padding(start = listX, end = margin, top = topicsTop)"))
        assertTrue(screen.contains("top = listTop + 12.mpx"))
        assertTrue(screen.contains("onNavigateDown = ::focusChannelList"))
        assertFalse(screen.contains("groupFilterChoices(addonGroups"))
        assertTrue(screen.contains("vm.selectAddonCountry("))
        assertTrue(screen.contains("vm::selectAddonLanguage"))
        assertTrue(screen.contains("metadataLine = if (addonPlaylistSelected)"))
        assertTrue(screen.contains("vm.selectTopic("))
        assertTrue(screen.contains("vm.selectCountry("))
    }

    @Test
    fun `add-on filter management stays in the Add-ons settings screen`() {
        val addons = read("src/main/java/tv/own/owntv/features/addons/AddonsScreen.kt")
        val options = read("src/main/java/tv/own/owntv/features/addons/AddonBrowseOptions.kt")

        assertTrue(addons.contains("AddonLiveFilterTool()"))
        assertTrue(options.contains("AddonFilterDialog("))
        assertTrue(options.contains("vm.applyAddonFilters(profile, it)"))
    }

    @Test
    fun `search reveal clears the current JioTV browse filter before asking for an unfiltered position`() {
        val vm = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        val reveal = vm.substringAfter("fun revealChannel(").substringBefore("fun revealDone()")
        val clear = reveal.indexOf("store.setView(account, c.profileId, source, all)")
        assertTrue(reveal.contains("providerSessions.state.value.revision == active.revision"))
        assertTrue(clear >= 0 && reveal.indexOf(".positionOf(channel.id") > clear)
    }

    @Test
    fun `entering an add-on source clears the old preview before any projection wins`() {
        val vm = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        val activation = vm.substringAfter("val isNewAddonSource =").substringBefore("internal fun isAddonRow")
        val transition = activation.substringAfter("if (isNewAddonSource) {").substringBefore("addonActivation?.cancel()")
        assertTrue(transition.contains("stopPreview()"))
        assertTrue(transition.contains("_search.value ="))
        val projection = activation.substringAfter("addonActivation = viewModelScope.launch")
        assertTrue(projection.contains("addonPlaylists.published.value !== snapshot"))
        assertFalse(projection.contains("stopPreview()"))
    }

    @Test
    fun `the compact menu keeps real browse controls reachable`() {
        val menu = read("src/main/java/tv/own/owntv/features/live/LiveBrowseMenu.kt")

        assertTrue(menu.contains("R.string.common_search"))
        assertTrue(menu.contains("R.string.ost_live_sort"))
        assertTrue(menu.contains("R.string.content_live_guide_view"))
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(shell.contains("MainSection.LIVE_TV && liveView == tv.own.owntv.core.settings.SettingsRepository.LiveView.GUIDE -> EpgScreen("))
        assertTrue(menu.contains("R.string.ost_live_tv_sources_picker"))
        assertTrue(menu.contains("R.string.content_epg_add"))
        assertTrue(menu.contains("contentDescription = label"))
    }

    @Test
    fun `the optional adult Add-ons menu link goes to Settings not a separate popup`() {
        val menu = read("src/main/java/tv/own/owntv/features/live/LiveBrowseMenu.kt")
        val screen = read("src/main/java/tv/own/owntv/features/live/LiveScreen.kt")
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")

        assertTrue(menu.contains("if (onOpenAddonSettings != null) StageMenuItem("))
        assertTrue(menu.contains("onClick = onOpenAddonSettings"))
        assertTrue(screen.contains("onOpenAddonSettings = onOpenAddonSettings?.let"))
        assertTrue(shell.contains("onOpenAddonSettings = if (addonEligible)"))
        assertTrue(shell.contains("openSetupAddons = true; onSelectSection(MainSection.SETTINGS)"))
    }

    @Test
    fun `the strip keeps the all-topics reset and the country picker`() {
        val strip = read("src/main/java/tv/own/owntv/features/live/LiveFilterStrip.kt")

        assertTrue(strip.contains("R.string.ost_live_all_topics"))
        assertTrue(strip.contains("R.string.ost_live_all_categories"))
        assertTrue(strip.contains("R.string.ost_live_all_languages"))
        assertFalse(strip.contains(".background(StageColors.ControlFill"))
        assertTrue(strip.contains("R.string.ost_live_country"))
        assertTrue(strip.contains("R.string.ost_live_all_countries"))
        // The country pill refreshes only when it is opened, never on composition.
        assertTrue(strip.contains("onRefreshCountries()"))
    }
}
