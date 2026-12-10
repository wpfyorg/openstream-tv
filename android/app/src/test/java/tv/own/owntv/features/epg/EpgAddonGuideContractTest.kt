package tv.own.owntv.features.epg

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the Guide's add-on path against the two regressions that are invisible in a unit test of
 * the reader alone: reading a provider/Room guide for an add-on row, and starting a stream merely
 * because a row received focus.
 */
class EpgAddonGuideContractTest {
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    @Test
    fun `add-on load branches before any provider source or guide read`() {
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        val runLoad = epg.substringAfter("private suspend fun runLoad()").substringBefore("private suspend fun runAddonLoad")
        val addonBranch = runLoad.indexOf("if (sourceSelection.addonSelected.value)")
        val providerSources = runLoad.indexOf("visibleLiveSourceIds(pid)")
        val providerGuide = runLoad.indexOf("refreshGuideScope()")
        assertTrue("add-on source check missing", addonBranch >= 0)
        assertTrue("provider source ids read before the add-on branch", addonBranch < providerSources)
        assertTrue("provider guide scope read before the add-on branch", addonBranch < providerGuide)

        val addonLoad = epg.substringAfter("private suspend fun runAddonLoad")
            .substringBefore("/** Apply per-channel manual EPG overrides")
        listOf("epgDao", "channelDao", "liveEpgReader", "guideReader", "sourceDao", "archiveGuide", "refreshGuideScope")
            .forEach { term ->
                assertFalse("add-on load must not read $term", addonLoad.contains(term))
            }
    }

    @Test
    fun `add-on rows never fall through to the provider guide or archive`() {
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        val programmesFor = epg.substringAfter("suspend fun programmesFor(channel: ChannelEntity)")
            .substringBefore("private fun prefetchAfter")
        assertTrue(
            "programmesFor must answer an add-on row before the provider row path",
            programmesFor.indexOf("isAddonGuideRow") in 1 until programmesFor.indexOf("scopedGuideRow"),
        )
        val dayProgrammes = epg.substringAfter("suspend fun dayProgrammes(")
            .substringBefore("suspend fun programmeFull")
        assertTrue(dayProgrammes.indexOf("isAddonGuideRow") in 1 until dayProgrammes.indexOf("scopedGuideRow"))
        assertTrue(epg.contains("if (channel.isAddonGuideRow()) return\n        archiveGuide.request"))
        assertTrue(epg.contains("if (channel.isAddonGuideRow()) return\n        // Provider rows carry"))
    }

    @Test
    fun `focus on an add-on row cannot open a stream`() {
        val screen = read("src/main/java/tv/own/owntv/features/epg/EpgScreen.kt")
        assertTrue(screen.contains("guideEffectivePreview(state.addonScope, previewEnabled, livePreviewSetting, guidePreview)"))
        assertTrue(screen.contains("if (!state.addonScope && (!effectivePreview || !previewOnOk)) liveVm.onChannelFocused(channel)"))
        assertTrue(screen.contains("recordingStarts = if (state.addonScope) emptySet()"))
        assertTrue(screen.contains("reminderStarts = if (state.addonScope) emptySet()"))
        assertTrue("the old Now/Next placeholder route must be gone", !screen.contains("state.addonScope -> GuideEmpty"))
    }

    @Test
    fun `optional plan refresh and profile scope changes cannot block or leak guide rows`() {
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        val runLoad = epg.substringAfter("private suspend fun runLoad()").substringBefore("private suspend fun runAddonLoad")
        assertTrue(runLoad.contains("jioPlans.store.snapshot(account, pid, source.id, nowMs)"))
        assertTrue(runLoad.contains("jioPlans.store.evidence(account, nowMs) == null"))
        assertTrue(runLoad.contains("jioPlanRefresh?.isActive != true"))
        assertTrue(runLoad.contains("jioPlanRefresh = viewModelScope.launch { jioPlans.refresh(active.session) }"))
        assertFalse(runLoad.contains("jioPlans.refresh(active.session)\n"))
        assertTrue(epg.contains("if (scopeKnown && scope != scopedGuideSources)"))
        assertTrue(epg.contains("if (currentProfileId() != pid || sourceSelection.addonSelected.value) return"))
        assertTrue(epg.contains("addonGuide.replace(null)\n                    clearRows()"))
    }

    @Test
    fun `hidden provider review does not retain overlay focus and add-on search survives remount`() {
        val screen = read("src/main/java/tv/own/owntv/features/epg/EpgScreen.kt")
        assertTrue(screen.contains("val visibleReview = !state.addonScope && review.isNotEmpty()"))
        assertTrue(screen.contains("dayOpen || visibleReview"))
        assertTrue(screen.contains("val enteringAddons = state.addonScope && !previousAddonScope"))
        assertTrue(screen.contains("if (enteringAddons) vm.setQuery(String())"))
    }

    @Test
    fun `an unavailable legacy preset does not use the generic guide importer`() {
        val settings = read("src/main/java/tv/own/owntv/features/settings/EpgSourcesViewModel.kt")
        val resync = settings.substringAfter("fun resync(source: EpgSource)").substringBefore("fun update(")
        val unavailable = resync.substringAfter("LegacyResync.UNAVAILABLE ->").substringBefore("LegacyResync.NOT_PRESET")
        assertTrue(unavailable.contains("_legacyResyncFailure.value = profile to source.id"))
        assertTrue(unavailable.contains("return@launch"))
        assertTrue(resync.substringAfter("LegacyResync.NOT_PRESET").contains("epgSyncScheduler.enqueueSync"))
    }

    @Test
    fun `add-on artwork uses the bounded add-on loader only`() {
        val stage = read("src/main/java/tv/own/owntv/features/epg/GuideStage.kt")
        assertTrue(stage.contains("addonArtwork = channel.isAddonGuideRow()"))
        assertTrue(stage.contains("guideLogoLoader(channel.isAddonGuideRow() && !channel.displayLogoUrl.isNullOrBlank())"))
        assertTrue(stage.contains("ADDON_IMAGE_LOADER"))
        val day = read("src/main/java/tv/own/owntv/features/epg/ProgrammeDayPage.kt")
        assertTrue(day.contains("addonArtwork = channel.isAddonGuideRow()"))
    }
}
