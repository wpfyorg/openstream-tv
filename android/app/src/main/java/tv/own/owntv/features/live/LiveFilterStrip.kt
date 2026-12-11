package tv.own.owntv.features.live

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import tv.own.owntv.R
import tv.own.owntv.core.live.LiveKey
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StagePopupOption
import tv.own.owntv.ui.stage.StagePopupRadio
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.mpx

/**
 * One chip choice in the top strip. A provider topic is a rail folder (`"$folderId"`); an add-on
 * topic is a public taxonomy ID, never a catalogue name. `null` at the strip level is the
 * All-topics / All-countries reset, so the ids never need a sentinel value.
 */
internal data class LiveFilterChoice(val id: String, val label: String)

internal data class LiveLanguageFacet(
    val choices: List<LiveFilterChoice>,
    val selected: Set<String>,
    val onSelect: (String?) -> Unit,
)

/**
 * The top strip over the standard Live list: the leading country pill, All topics, then the
 * horizontally scrollable chips without a shared background panel. Provider scope shortcuts appear
 * ahead of their category folders and never consume their own fixed column.
 *
 * The same surface serves both channel kinds. A provider profile offers the rail's built-in scope
 * shortcuts and its category folders as topics, with countries joined from the iptv-org metadata;
 * a cached add-on playlist offers reviewed topics and its country facet. Neither path re-scans or fetches anything
 * by itself — the country pill only refreshes metadata when it is actually opened.
 */
@Composable
internal fun LiveFilterStrip(
    /** Country pill visibility: a provider profile shows it only while an iptv-org source is live. */
    showCountry: Boolean,
    /** Localized, sorted country choices; may be empty (the picker then offers only All countries). */
    countryChoices: List<LiveFilterChoice>,
    /** The chosen country id, or null for All countries. */
    selectedCountry: String?,
    onCountry: (String?) -> Unit,
    language: LiveLanguageFacet? = null,
    useAllCategories: Boolean = false,
    /** The rail's built-in scope shortcuts; empty in add-on mode, whose rail is All channels alone. */
    scopes: List<LiveRailItem>,
    scope: LiveKey,
    onScope: (LiveKey) -> Unit,
    /** Topic/group chips, localized and sorted. */
    topics: List<LiveFilterChoice>,
    /** The chosen topic id, or null for All topics. */
    selectedTopic: String?,
    onTopic: (String?) -> Unit,
    /** Asked when the country pill is opened; the provider path refreshes metadata, add-ons no-op. */
    onRefreshCountries: () -> Unit,
    modifier: Modifier = Modifier,
    /** The compact browse control at the leading edge (search, sort, Guide view, Add-ons). */
    leading: (@Composable () -> Unit)? = null,
) {
    val allCountries = stringResource(R.string.ost_live_all_countries)
    val countryFocus = remember { FocusRequester() }
    var pickerOpen by remember { mutableStateOf(false) }
    var restoreCountryFocus by remember { mutableStateOf(false) }
    LaunchedEffect(showCountry) {
        if (!showCountry) pickerOpen = false
    }
    LaunchedEffect(restoreCountryFocus) {
        if (restoreCountryFocus) {
            withFrameNanos { }
            runCatching { countryFocus.requestFocus() }
            restoreCountryFocus = false
        }
    }
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.mpx, vertical = 8.mpx)
            .focusRestorer()
            .focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.mpx),
    ) {
        if (leading != null) {
            item("leading") { leading() }
        }
        if (showCountry) {
            item(R.string.ost_live_country) {
                StageTool(
                    text = countryChoices.firstOrNull { it.id == selectedCountry }?.label ?: allCountries,
                    trailingIcon = OwnTVIcon.CHEVRON_DOWN,
                    boxed = true,
                    onClick = { onRefreshCountries(); pickerOpen = true },
                    modifier = Modifier.focusRequester(countryFocus)
                        .widthIn(max = 245.mpx),
                )
            }
        }
        if (language != null) {
            item(R.string.ost_addon_languages) { LiveLanguagePill(language) }
        }
        item(R.string.ost_live_all_topics) {
            LiveFilterChip(
                stringResource(if (useAllCategories) R.string.ost_live_all_categories else R.string.ost_live_all_topics),
                selectedTopic == null, { onTopic(null) },
                Modifier.padding(start = 12.mpx),
            )
        }
        items(scopes, key = { it.key.toString() }) { item ->
            LiveFilterChip(
                liveScopeLabel(item), scope == item.key, { onScope(item.key) },
                // The scope shortcuts are exactly the built-ins the rendered rail has: hiding All or
                // Catch-up in Settings removes them here too instead of offering a scope with no
                // rail entry. Keys must be saveable (a String); a LiveKey object is not a Bundle
                // type Compose accepts.
                Modifier.padding(start = 12.mpx),
            )
        }
        items(topics, key = { it.id }) { topic ->
            LiveFilterChip(topic.label, selectedTopic == topic.id, { onTopic(topic.id) })
        }
    }
    if (showCountry && pickerOpen) {
        fun dismiss() {
            pickerOpen = false
            restoreCountryFocus = true
        }
        val first = remember { FocusRequester() }
        LaunchedEffect(countryChoices) {
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
        StagePopup(
            onDismiss = ::dismiss, title = stringResource(R.string.ost_live_country),
            eyebrow = null, width = 640.mpx, scroll = false,
        ) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item {
                    StagePopupOption(
                        title = allCountries, modifier = Modifier.focusRequester(first),
                        onClick = { onCountry(null); dismiss() },
                        leading = { focused -> StagePopupRadio(selectedCountry == null, focused) },
                    )
                }
                items(countryChoices, key = { it.id }) { choice ->
                    StagePopupOption(
                        title = choice.label,
                        onClick = { onCountry(choice.id); dismiss() },
                        leading = { focused -> StagePopupRadio(selectedCountry == choice.id, focused) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveLanguagePill(facet: LiveLanguageFacet) {
    val all = stringResource(R.string.ost_live_all_languages)
    val label = if (facet.selected.size > 1) stringResource(R.string.ost_live_multiple_languages)
    else facet.choices.firstOrNull { it.id in facet.selected }?.label ?: all
    val pillFocus = remember { FocusRequester() }
    var open by remember { mutableStateOf(false) }
    var returnToPill by remember { mutableStateOf(false) }
    LaunchedEffect(returnToPill) {
        if (returnToPill) {
            withFrameNanos { }
            runCatching { pillFocus.requestFocus() }
            returnToPill = false
        }
    }
    StageTool(
        text = label,
        trailingIcon = OwnTVIcon.CHEVRON_DOWN,
        boxed = true,
        onClick = { open = true },
        modifier = Modifier.focusRequester(pillFocus).widthIn(max = 245.mpx),
    )
    if (open) {
        fun close() {
            open = false
            returnToPill = true
        }
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
        StagePopup(
            onDismiss = ::close, title = stringResource(R.string.ost_addon_languages),
            eyebrow = null, width = 640.mpx, scroll = false,
        ) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item {
                    StagePopupOption(
                        title = all, modifier = Modifier.focusRequester(first),
                        onClick = { facet.onSelect(null); close() },
                        leading = { focused -> StagePopupRadio(facet.selected.isEmpty(), focused) },
                    )
                }
                items(facet.choices, key = { it.id }) { choice ->
                    StagePopupOption(
                        title = choice.label, onClick = { facet.onSelect(choice.id); close() },
                        leading = { focused -> StagePopupRadio(choice.id in facet.selected, focused) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveFilterChip(text: String, chosen: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    StageTool(
        text = null, value = text, onClick = onClick, boxed = chosen, valueAccent = chosen,
        modifier = modifier.widthIn(max = 240.mpx).semantics { selected = chosen },
    )
}

/** The rail's own copy for each built-in scope; the strip keeps "Recently watched" for History. */
@Composable
private fun liveScopeLabel(item: LiveRailItem): String =
    if (item.key == LiveKey.History) stringResource(R.string.content_category_recently_watched)
    else item.displayLabel()
