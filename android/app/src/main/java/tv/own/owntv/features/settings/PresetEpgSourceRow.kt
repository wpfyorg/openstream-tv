package tv.own.owntv.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tv.own.owntv.R
import tv.own.owntv.core.settings.EpgAutoRefresh
import tv.own.owntv.core.settings.EpgRefresh
import tv.own.owntv.core.settings.PlaylistRefresh
import tv.own.owntv.features.addons.AddonGuideFailure
import tv.own.owntv.features.addons.AddonGuideSubscription
import tv.own.owntv.features.addons.AddonGuideWorkStatus
import tv.own.owntv.features.addons.AddonPresetGuides
import tv.own.owntv.ui.components.DayStepperDialog
import tv.own.owntv.ui.components.OwnTVIcon

@Composable
internal fun PresetEpgSourceRow(
    record: AddonGuideSubscription,
    guides: AddonPresetGuides,
    rowFocus: FocusRequester?,
    resync: () -> Unit,
    cancel: () -> Unit,
    onOptions: () -> Unit,
    onRemove: () -> Unit,
) {
    val work by remember(record.key, record.authorization) { guides.observe(record) }
        .collectAsStateWithLifecycle(AddonGuideWorkStatus())
    val revision by guides.changes.collectAsStateWithLifecycle()
    val counts by produceState<Pair<Int, Int>?>(null, record, revision) { value = guides.summary(record) }
    val previous = counts?.let { (channels, programmes) ->
        stringResource(
            R.string.settings_epg_sources_status_count,
            pluralStringResource(R.plurals.settings_epg_sources_status_count_channels, channels, channels),
            pluralStringResource(R.plurals.settings_epg_sources_status_count_programmes, programmes, programmes),
        )
    }
    val status = when {
        work.pending -> stringResource(R.string.ost_preset_guide_syncing)
        work.storage -> stringResource(R.string.ost_preset_guide_storage)
        else -> when (work.failure) {
            AddonGuideFailure.NETWORK -> stringResource(R.string.ost_preset_guide_network)
            AddonGuideFailure.DOCUMENT -> stringResource(R.string.ost_preset_guide_document)
            AddonGuideFailure.LIMIT -> stringResource(R.string.ost_preset_guide_limit)
            AddonGuideFailure.NO_BINDINGS -> stringResource(R.string.ost_preset_guide_no_bindings)
            AddonGuideFailure.NO_MATCH -> stringResource(R.string.ost_preset_guide_no_match)
            AddonGuideFailure.NO_WINDOW -> stringResource(R.string.ost_preset_guide_no_window)
            null -> previous ?: stringResource(R.string.settings_epg_sources_not_synced)
        }
    }
    val subtitle = if (previous != null && (work.failure != null || work.storage)) {
        stringResource(R.string.ost_preset_guide_kept, status, previous)
    } else status
    val back = rowFocus ?: remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val refreshTitle = stringResource(R.string.settings_epg_sources_auto_refresh_title)
    val actions = listOf(
        StageAction(
            OwnTVIcon.REFRESH,
            stringResource(if (work.pending) R.string.common_cancel else R.string.settings_sources_resync),
            if (work.pending) cancel else resync,
        ),
        StageAction(OwnTVIcon.CLOCK, refreshTitle, onOptions),
        StageAction(OwnTVIcon.TRASH, stringResource(R.string.common_delete), onRemove, danger = true),
    )
    StageSettingRow(
        icon = OwnTVIcon.EPG,
        title = record.name,
        desc = subtitle,
        value = SettingValue.Choice(epgRefreshLabel(record.refresh)),
        onClick = { runCatching { actionFocus.requestFocus() } },
        modifier = Modifier.focusRequester(back).focusProperties { right = actionFocus },
        help = SettingHelp(
            title = record.name,
            text = stringResource(R.string.ost_preset_guide_scope, record.url),
            extra = { StageActionColumn(actions, back, actionFocus) },
        ),
    )
}

@Composable
internal fun PresetEpgRefreshDialog(
    refresh: EpgRefresh,
    onChange: (EpgRefresh) -> Unit,
    onDismiss: () -> Unit,
) {
    var days by remember { mutableStateOf(false) }
    if (days) {
        DayStepperDialog(
            title = stringResource(R.string.settings_sources_refresh_days_title),
            hint = stringResource(R.string.settings_sources_refresh_days_hint),
            initialDays = refresh.manualDays,
            minDays = PlaylistRefresh.MIN_MANUAL_DAYS,
            maxDays = PlaylistRefresh.MAX_MANUAL_DAYS,
            label = { count -> pluralStringResource(R.plurals.settings_sources_refresh_days, count, count) },
            onConfirm = { count -> onChange(EpgRefresh(EpgAutoRefresh.MANUAL, count)) },
            onDismiss = onDismiss,
        )
    } else PickerDialog(
        title = stringResource(R.string.settings_epg_sources_auto_refresh_title),
        options = EpgAutoRefresh.entries.map { it.name to epgAutoRefreshLabel(it) },
        selected = refresh.mode.name,
        onSelect = { value ->
            val mode = EpgAutoRefresh.entries.firstOrNull { it.name == value } ?: return@PickerDialog
            if (mode == EpgAutoRefresh.MANUAL) days = true else onChange(EpgRefresh(mode))
        },
        onDismiss = onDismiss,
    )
}
