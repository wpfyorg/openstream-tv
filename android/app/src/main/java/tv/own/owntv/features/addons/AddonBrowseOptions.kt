package tv.own.owntv.features.addons

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import java.util.Locale
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.features.live.LiveViewModel
import tv.own.owntv.features.settings.PickerDialog
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StagePopupCheck
import tv.own.owntv.ui.stage.StagePopupOption
import tv.own.owntv.ui.stage.StagePopupRadio
import tv.own.owntv.ui.stage.StageSearchField
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.mpx

@Composable
internal fun AddonGuidePresets(onSelect: (AddonGuidePreset) -> Unit, onDismiss: () -> Unit) {
    val repo = koinInject<AddonChannelDataRepository>()
    val data by repo.data.collectAsStateWithLifecycle()
    LaunchedEffect(repo) { repo.refreshIfDue() }
    val title = stringResource(R.string.ost_epg_presets_title)
    val notice = stringResource(R.string.ost_epg_presets_notice)
    if (data.presets.isEmpty()) {
        StagePopup(onDismiss = onDismiss, title = title, body = notice) {
            Text(stringResource(R.string.ost_epg_presets_empty))
        }
    } else {
        PickerDialog(
            title = title,
            options = data.presets.map { it.id to it.name },
            selected = "",
            descriptions = data.presets.associate { it.id to it.website.host },
            subtitle = notice,
            onSelect = { id -> data.presets.firstOrNull { it.id == id }?.let(onSelect) },
            onDismiss = onDismiss,
        )
    }
}

/** Shared between Add-ons and the existing Live TV list; changes commit only on Apply. */
@Composable
internal fun AddonLiveFilterTool(modifier: Modifier = Modifier, vm: LiveViewModel = koinViewModel()) {
    val profile = addonAdultProfileId() ?: return
    val available by vm.addonPlaylistAvailable.collectAsStateWithLifecycle()
    if (!available) return
    val chosen by vm.addonFilters.collectAsStateWithLifecycle()
    val repo = koinInject<AddonChannelDataRepository>()
    var open by remember(profile) { mutableStateOf(false) }
    var restore by remember(profile) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(open, restore) {
        if (!open && restore) {
            withFrameNanos { }
            runCatching { focus.requestFocus() }
            restore = false
        }
    }
    StageTool(
        text = stringResource(R.string.ost_addon_filters),
        icon = OwnTVIcon.LIST,
        onClick = { open = true },
        modifier = modifier.focusRequester(focus),
    )
    if (open) {
        val data by repo.data.collectAsStateWithLifecycle()
        LaunchedEffect(repo) { repo.refreshIfDue() }
        val options by produceState<AddonChannelFacets?>(null, profile, data.release) {
            value = vm.addonFilterOptions(profile)
        }
        val close = { open = false; restore = true }
        AddonFilterDialog(chosen, options, onApply = { vm.applyAddonFilters(profile, it); close() }, onDismiss = close)
    }
}

private enum class Facet(val title: Int) {
    GROUP(R.string.ost_addon_groups), COUNTRY(R.string.ost_addon_countries), LANGUAGE(R.string.ost_addon_languages);

    fun values(filters: AddonLiveFilters): Set<String> = when (this) {
        GROUP -> filters.groups
        COUNTRY -> filters.countries
        LANGUAGE -> filters.languages
    }

    fun values(options: AddonChannelFacets): Set<String> = when (this) {
        GROUP -> options.groups
        COUNTRY -> options.countries
        LANGUAGE -> options.languages
    }

    fun replace(filters: AddonLiveFilters, values: Set<String>): AddonLiveFilters = when (this) {
        GROUP -> filters.copy(groups = values)
        COUNTRY -> filters.copy(countries = values)
        LANGUAGE -> filters.copy(languages = values)
    }

    fun label(key: String, locale: Locale): String = when (this) {
        GROUP -> key
        COUNTRY -> Locale.Builder().setRegion(key).build().getDisplayCountry(locale).ifBlank { key }
        LANGUAGE -> Locale.forLanguageTag(key).getDisplayLanguage(locale).ifBlank { key }
    }
}

@Composable
private fun AddonFilterDialog(
    chosen: AddonLiveFilters,
    options: AddonChannelFacets?,
    onApply: (AddonLiveFilters) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(chosen) }
    var facet by remember { mutableStateOf<Facet?>(null) }
    var query by remember(facet) { mutableStateOf("") }
    val first = remember(facet) { FocusRequester() }
    val current = facet
    val unknown = stringResource(R.string.ost_addon_unclassified)
    val all = stringResource(R.string.ost_addon_all_values)
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val suggestedCountry = Resources.getSystem().configuration.locales[0]?.country.orEmpty()
    LaunchedEffect(current) { delay(80); runCatching { first.requestFocus() } }

    StagePopup(
        title = stringResource(current?.title ?: R.string.ost_addon_filters),
        onDismiss = { if (facet == null) onDismiss() else facet = null },
        scroll = false,
    ) {
        if (current == null) {
            Facet.entries.forEachIndexed { index, category ->
                val values = category.values(draft)
                StagePopupOption(
                    title = stringResource(category.title),
                    subtitle = if (values.isEmpty()) all else values.joinToString(limit = 3) {
                        if (it == UNKNOWN_FACET) unknown else category.label(it, locale)
                    },
                    onClick = { facet = category },
                    modifier = if (index == 0) Modifier.focusRequester(first) else Modifier,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.mpx)) {
                StageTool(stringResource(R.string.ost_addon_clear_filters), onClick = { draft = AddonLiveFilters() })
                StageTool(stringResource(R.string.ost_addon_apply_filters), onClick = { onApply(draft) }, boxed = true)
            }
        } else {
            val chosenValues = current.values(draft)
            val keys = (options?.let(current::values).orEmpty() + chosenValues + UNKNOWN_FACET)
                .map { key -> key to if (key == UNKNOWN_FACET) unknown else current.label(key, locale) }
                .sortedWith(compareBy<Pair<String, String>> { current != Facet.COUNTRY || it.first != suggestedCountry }
                    .thenBy { it.first == UNKNOWN_FACET }.thenBy { it.second.lowercase(locale) })
                .filter { query.isBlank() || it.second.contains(query.trim(), ignoreCase = true) }
            StageSearchField(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.common_search_hint),
                modifier = Modifier.fillMaxWidth(),
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                item {
                    StagePopupOption(
                        title = all,
                        modifier = Modifier.focusRequester(first),
                        onClick = { draft = current.replace(draft, emptySet()) },
                        leading = { focused -> StagePopupRadio(on = chosenValues.isEmpty(), focused = focused) },
                    )
                }
                items(keys, key = { it.first }) { (key, label) ->
                    val selected = key in chosenValues
                    StagePopupOption(
                        title = label,
                        subtitle = if (current == Facet.COUNTRY && key == suggestedCountry) stringResource(R.string.ost_addon_suggested_country) else null,
                        onClick = { draft = current.replace(draft, if (selected) chosenValues - key else chosenValues + key) },
                        leading = { focused -> StagePopupCheck(on = selected, focused = focused) },
                    )
                }
            }
            StageTool(stringResource(R.string.common_back), onClick = { facet = null }, boxed = true)
        }
    }
}
