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
    fun `preset timer reconciliation waits for loaded metadata`() {
        val guides = read("src/main/java/tv/own/owntv/features/addons/AddonPresetGuides.kt")
        val init = guides.substringAfter("init {").substringBefore("private suspend fun canUse")
        assertTrue(init.indexOf("metadata.load()") in 1 until init.indexOf("settings.activeProfileId.combine(metadata.data)"))
        assertTrue(init.contains("configureTimer(record)"))
        val timer = guides.substringAfter("private fun configureTimer(").substringBefore("private fun ")
        val unavailable = timer.indexOf("if (threshold != null && data.release <= 0) return")
        assertTrue(unavailable >= 0 && timer.indexOf("work.cancelUniqueWork(timerName(record.key))") > unavailable)
        assertTrue(timer.contains("if (threshold == null || !hasBindings(record, data))"))
    }

    @Test
    fun `prefetch rows cannot publish after a guide reload or scope change`() {
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        val prefetch = epg.substringAfter("private fun prefetchAfter(channel: ChannelEntity)")
            .substringBefore("/** One channel's programmes")
        assertTrue(prefetch.contains("val revision = guideScopeRevision"))
        assertTrue(prefetch.indexOf("scopedGuideRow(ahead") < prefetch.indexOf("currentCoroutineContext().ensureActive()"))
        assertTrue(prefetch.indexOf("currentCoroutineContext().ensureActive()") < prefetch.indexOf("if (revision != guideScopeRevision)"))
        assertTrue(prefetch.indexOf("if (revision != guideScopeRevision)") < prefetch.indexOf("putRow(key, rows)"))
        assertTrue(epg.contains("fun load() {\n        // Invalidate speculative rows immediately"))
        assertTrue(epg.contains("if (scopeKnown && scope != scopedGuideSources) {\n            invalidateGuidePrefetch()"))
    }

    @Test
    fun `visible rows retry once against the new guide scope without publishing stale rows`() {
        val epg = read("src/main/java/tv/own/owntv/features/epg/EpgViewModel.kt")
        val row = epg.substringAfter("suspend fun programmesFor(channel: ChannelEntity)").substringBefore("private fun prefetchAfter(")
        val read = row.indexOf("val list = scopedGuideRow(row")
        val current = row.indexOf("if (revision == guideScopeRevision && sourceSelection.addonProfileId.value == null)")
        val cache = row.indexOf("putRow(key, list)")
        assertTrue(read >= 0 && current > read && cache > current)
        assertTrue(row.contains("repeat(2) { attempt ->"))
        assertTrue(row.contains("if (attempt != 0) return emptyList()"))
        assertTrue(row.contains("withTimeoutOrNull(ROW_RELOAD_WAIT_MS)"))
        assertTrue(row.contains("reload !== loadJob || sourceSelection.addonProfileId.value != null"))
        assertTrue(row.contains("_state.value.channels.firstOrNull { it.id == channel.id && it.sourceId == channel.sourceId }"))
    }

    @Test
    fun `legacy resync failure is visible only in the profile that attempted it`() {
        val screen = read("src/main/java/tv/own/owntv/features/settings/EpgSourcesScreen.kt")
        val viewModel = read("src/main/java/tv/own/owntv/features/settings/EpgSourcesViewModel.kt")
        assertTrue(screen.contains("legacyResyncFailure == (activeProfileId to source.id)"))
        assertTrue(screen.contains("vm.activeProfileId.collectAsStateWithLifecycle(initialValue = null)"))
        assertTrue(viewModel.contains("settings.activeProfileIdNow() == profile"))
        assertTrue(viewModel.contains("_legacyResyncFailure.value = profile to source.id"))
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
