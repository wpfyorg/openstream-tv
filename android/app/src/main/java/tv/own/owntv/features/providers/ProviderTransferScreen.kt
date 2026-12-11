package tv.own.owntv.features.providers

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import tv.own.owntv.R
import tv.own.owntv.core.storage.StorageAccess
import tv.own.owntv.features.settings.SettingValue
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.features.settings.StageFullPage
import tv.own.owntv.features.settings.StageSettingRow
import tv.own.owntv.features.settings.StageSettingsNote
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.transfer.ProviderLoginTransferCrypto
import tv.own.owntv.providers.transfer.TransferException
import tv.own.owntv.providers.transfer.TransferFailure
import tv.own.owntv.providers.transfer.TransferExportUnavailable
import tv.own.owntv.ui.components.BrowseMode
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.StorageBrowser
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText
import androidx.tv.material3.Text

private enum class TransferStep { MENU, EXPORT, IMPORT }

private const val ANY_MIME_TYPE = "*/*"
private const val OSTV_EXTENSION = "ostv"

internal enum class ImportPickerChoice { OPEN_DOCUMENT, GET_CONTENT, LOCAL_BROWSER }

internal data class ImportSourceOptions(
    val systemPicker: ImportPickerChoice,
    val browseLocal: Boolean,
    val openDocumentSecondary: Boolean = false,
)

/**
 * On a television use the app-only browser first: some STBs expose unrelated handlers for document
 * intents. Offer Open Document as a secondary action only when it has a resolver. On phones keep
 * the platform picker first and the local browse action as an escape hatch.
 */
internal fun importSourceOptions(
    openDocument: Boolean,
    getContent: Boolean,
    isTelevision: Boolean,
): ImportSourceOptions {
    if (isTelevision) {
        return ImportSourceOptions(
            systemPicker = ImportPickerChoice.LOCAL_BROWSER,
            browseLocal = false,
            openDocumentSecondary = openDocument,
        )
    }
    val systemPicker = chooseImportPicker(openDocument, getContent)
    return ImportSourceOptions(
        systemPicker = systemPicker,
        browseLocal = systemPicker != ImportPickerChoice.LOCAL_BROWSER,
    )
}

/** Pick the system picker when one is visible; otherwise use the in-app TV browser. */
internal fun chooseImportPicker(openDocument: Boolean, getContent: Boolean): ImportPickerChoice = when {
    openDocument -> ImportPickerChoice.OPEN_DOCUMENT
    getContent -> ImportPickerChoice.GET_CONTENT
    else -> ImportPickerChoice.LOCAL_BROWSER
}

/** The in-app fallback only ever offers the transfer extension, case-insensitively. */
internal fun isImportFileNameAccepted(name: String): Boolean {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return false
    return name.substring(dot + 1).equals(OSTV_EXTENSION, ignoreCase = true)
}

/**
 * Settings › Providers › Import/export provider logins.
 *
 * The passphrase lives in Compose state only, is handed to the view model as a CharArray and is
 * wiped there after the operation. The selected file and the exported bytes are ciphertext; no
 * decrypted session is ever shown. The platform document picker, or the TV-safe in-app browser when
 * no picker exists, is the only file surface, and an import is committed by one manager write after
 * an explicit preview.
 */
@Composable
fun ProviderTransferScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: ProviderTransferViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var step by rememberSaveable { mutableStateOf(TransferStep.MENU) }
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val exportActionFocus = remember { FocusRequester() }
    var localError by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var showLocalImportBrowser by remember { mutableStateOf(false) }
    var importFormId by rememberSaveable { mutableStateOf(0L) }
    val isTelevision = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    val importSources = remember {
        importSourceOptions(
            importPickerResolves(context, Intent.ACTION_OPEN_DOCUMENT),
            importPickerResolves(context, Intent.ACTION_GET_CONTENT),
            isTelevision,
        )
    }
    // With no broad storage grant only the app-owned roots are read; the fallback never sends the
    // user to the all-files permission screen.
    val localImportRoots = remember {
        if (StorageAccess.hasStorageAccess(context)) null else StorageAccess.appRoots(context)
    }
    // One document read at a time. Selecting another file, or leaving the page, closes the previous
    // request's descriptor so a provider that stopped sending data cannot keep a stream and a
    // worker alive per attempt.
    var importReadRequest by remember { mutableStateOf<DocumentIoRequest?>(null) }
    var importReadJob by remember { mutableStateOf<Job?>(null) }
    var importReadToken by remember { mutableStateOf<Long?>(null) }

    val cancelImportRead: () -> Unit = {
        importReadRequest?.cancel()
        importReadRequest = null
        importReadJob?.cancel()
        importReadJob = null
        importReadToken?.let(vm::finishImportRead)
        importReadToken = null
    }

    LaunchedEffect(Unit) {
        // Re-entering the page after sign-in/sign-out must see fresh exportable sessions.
        vm.refresh()
    }

    // The file read belongs to the import form; leaving it releases the provider descriptor.
    LaunchedEffect(step) {
        if (step != TransferStep.IMPORT) cancelImportRead()
    }

    // Navigation away cancels the coroutine, but a blocked provider read only stops when its
    // descriptor is closed, so close it here as well.
    DisposableEffect(Unit) {
        onDispose { cancelImportRead() }
    }

    val clearTransferDraft: () -> Unit = {
        cancelImportRead()
        vm.abandonExport()
        vm.clearPreview()
        vm.clearImportFile()
        passphrase = ""
        confirm = ""
        localError = null
        notice = null
        step = TransferStep.MENU
    }
    val exit: () -> Unit = {
        clearTransferDraft()
        onBack()
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (step != TransferStep.EXPORT) return@rememberLauncherForActivityResult
        val bytes = state.exported
        if (uri == null || bytes == null) {
            vm.clearExported()
            return@rememberLauncherForActivityResult
        }
        // The write lives in the view model so a configuration change cannot lose the accepted
        // save. Only ciphertext is written; capture the application context before the lambda so
        // the retained view model never holds the Activity.
        val appContext = context.applicationContext
        // The write is bounded and force-closes a destination that never returns; only a write that
        // actually completed is reported as saved, and the single-write gate follows the worker.
        vm.saveAcceptedExport { data ->
            withContext(Dispatchers.IO) {
                ProviderTransferDocumentIo.writeDocument(appContext, uri, data)
            }
        }
    }

    val publishImportRead: (Long, ImportRead, String) -> Unit = { readToken, result, name ->
        when (result) {
            is ImportRead.Bytes -> vm.publishImportFile(
                readToken,
                resolvedImportDisplayName(name, context.getString(R.string.ost_transfer_file_selected)),
                result.bytes,
            )
            ImportRead.TooLarge -> {
                if (vm.isImportReadCurrent(readToken)) {
                    localError = context.getString(R.string.ost_transfer_error_file_too_large)
                }
            }
            ImportRead.Unreadable -> {
                if (vm.isImportReadCurrent(readToken)) {
                    localError = context.getString(R.string.ost_transfer_error_read)
                }
            }
        }
        vm.finishImportRead(readToken)
    }

    val startImportRead: ((DocumentIoRequest) -> DocumentImportRead) -> Unit = { read ->
        cancelImportRead()
        vm.clearImportFile()
        val request = ProviderTransferDocumentIo.request()
        importReadRequest = request
        val readToken = vm.beginImportRead()
        importReadToken = readToken
        localError = null
        notice = null
        importReadJob = scope.launch {
            val result = withContext(Dispatchers.IO) { read(request) }
            if (importReadRequest === request) {
                importReadRequest = null
                importReadToken = null
            }
            publishImportRead(readToken, result.read, result.displayName.orEmpty())
        }
    }

    val publishImportUri: (Uri) -> Unit = { uri ->
        startImportRead { request ->
            ProviderTransferDocumentIo.readDocument(
                context.applicationContext,
                uri,
                ProviderTransferViewModel.MAX_FILE_BYTES,
                request,
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || step != TransferStep.IMPORT) return@rememberLauncherForActivityResult
        publishImportUri(uri)
    }

    val getContentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null || step != TransferStep.IMPORT) return@rememberLauncherForActivityResult
        publishImportUri(uri)
    }

    val launchOpenDocument: () -> Boolean = {
        try {
            importLauncher.launch(
                arrayOf("application/octet-stream", "application/x-openstream-transfer", ANY_MIME_TYPE),
            )
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    val openImportPicker: () -> Unit = {
        localError = null
        notice = null
        val launched = when (importSources.systemPicker) {
            ImportPickerChoice.OPEN_DOCUMENT -> launchOpenDocument()
            ImportPickerChoice.GET_CONTENT -> try {
                getContentLauncher.launch(ANY_MIME_TYPE)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
            ImportPickerChoice.LOCAL_BROWSER -> false
        }
        if (!launched) showLocalImportBrowser = true
    }

    // The file is encrypted before the picker opens, so the save callback only has ciphertext in
    // memory. The view model records that the picker was launched so rotation cannot open a second
    // one; a cancelled picker clears both the bytes and the flag.
    LaunchedEffect(step, state.exported, state.exportPickerLaunched) {
        val bytes = state.exported
        if (step == TransferStep.EXPORT && bytes != null && !state.exportPickerLaunched) {
            // No package-visibility pre-check: starting another app's activity does not depend on
            // it, and a launch that really fails is reported by the ActivityNotFound handler below.
            vm.markExportPickerLaunched()
            try {
                exportLauncher.launch(state.exportedName)
            } catch (_: ActivityNotFoundException) {
                // The user accepted creating ciphertext, not a different storage destination.
                // Keep only the encrypted bytes and wait for an explicit local save or Back.
                vm.offerLocalExport()
            }
        }
    }

    LaunchedEffect(state.exportSaved) {
        val saved = state.exportSaved ?: return@LaunchedEffect
        val savedMessage = state.localExportName?.let { name ->
            context.getString(R.string.ost_transfer_export_local_done, context.packageName, name)
        } ?: context.getString(R.string.ost_transfer_export_done)
        vm.clearExportSaved()
        when (step) {
            TransferStep.EXPORT, TransferStep.MENU -> {
                step = TransferStep.MENU
                if (saved) {
                    notice = savedMessage
                } else {
                    localError = context.getString(R.string.ost_transfer_error_write)
                }
            }
            // A different form owns the screen now; keep its passphrase and step untouched.
            TransferStep.IMPORT -> Unit
        }
    }

    LaunchedEffect(state.importApplied) {
        if (state.importApplied) {
            val ownsForm = ownsImportForm(state.importAppliedFormId, importFormId)
            vm.clearImportApplied()
            if (ownsForm) vm.clearImportFile()
            // A committed older operation is reported, but only its own form may be reset.
            if (ownsForm && step == TransferStep.IMPORT) {
                passphrase = ""
                confirm = ""
                step = TransferStep.MENU
            }
            notice = context.getString(R.string.ost_transfer_import_done)
        }
    }

    BackHandler(enabled = step != TransferStep.MENU) {
        step = TransferStep.MENU
        passphrase = ""
        confirm = ""
        localError = null
        vm.clearFailure()
        vm.abandonExport()
        vm.clearPreview()
        vm.clearImportFile()
    }

    if (showLocalImportBrowser) {
        StorageBrowser(
            title = stringResource(R.string.ost_transfer_import_pick_local),
            mode = BrowseMode.FILE,
            fileExtensions = setOf(OSTV_EXTENSION),
            roots = localImportRoots,
            allowAccessSettings = false,
            emptyMessage = stringResource(R.string.ost_transfer_import_no_local_files),
            note = if (localImportRoots != null) {
                stringResource(R.string.ost_transfer_import_local_note)
            } else {
                null
            },
            onPick = { file ->
                showLocalImportBrowser = false
                if (!isImportFileNameAccepted(file.name)) {
                    localError = context.getString(R.string.ost_transfer_import_only_ostv)
                    return@StorageBrowser
                }
                startImportRead { request ->
                    DocumentImportRead(
                        ProviderTransferDocumentIo.readLocalFile(
                            file,
                            ProviderTransferViewModel.MAX_FILE_BYTES,
                            request,
                            allowedRoots = localImportRoots?.map { it.file },
                        ),
                        file.name,
                    )
                }
            },
            onDismiss = { showLocalImportBrowser = false },
        )
    }

    val openSettingsSearch = tv.own.owntv.features.settings.LocalSettingsSearch.current
    CompositionLocalProvider(
        tv.own.owntv.features.settings.LocalSettingsSearch provides openSettingsSearch?.let { openSearch ->
            {
                // Search explicitly leaves the workflow. Rotation leaves the draft in place.
                clearTransferDraft()
                openSearch()
            }
        },
    ) {
    StageFullPage(
        parents = listOf(stringResource(R.string.settings_group_providers)),
        title = stringResource(R.string.ost_transfer_title),
        count = "",
        onBack = exit,
        modifier = modifier,
        handleBack = step == TransferStep.MENU,
    ) {
        when (step) {
            TransferStep.MENU -> {
                StageSettingsNote(
                    stringResource(R.string.ost_transfer_title),
                    stringResource(R.string.ost_transfer_intro),
                )
                StageSettingsNote(
                    stringResource(R.string.ost_transfer_import),
                    stringResource(R.string.ost_transfer_warning),
                )
                StageSettingRow(
                    icon = OwnTVIcon.SHARE,
                    title = stringResource(R.string.ost_transfer_export),
                    desc = stringResource(R.string.ost_transfer_settings_summary),
                    value = SettingValue.Opens(null),
                    onClick = {
                        if (state.exportSaving) return@StageSettingRow
                        step = TransferStep.EXPORT
                        localError = null
                        notice = null
                        passphrase = ""
                        confirm = ""
                        vm.ensureExportSelection()
                        vm.refresh()
                        vm.clearFailure()
                        vm.clearImportFile()
                        vm.clearExported()
                    },
                )
                StageSettingRow(
                    icon = OwnTVIcon.DOWNLOADS,
                    title = stringResource(R.string.ost_transfer_import),
                    desc = stringResource(R.string.ost_transfer_import_heading),
                    value = SettingValue.Opens(null),
                    onClick = {
                        if (state.exportSaving) return@StageSettingRow
                        step = TransferStep.IMPORT
                        importFormId = vm.nextImportFormId(importFormId)
                        localError = null
                        notice = null
                        passphrase = ""
                        confirm = ""
                        vm.clearFailure()
                        vm.clearPreview()
                        vm.clearImportFile()
                        vm.abandonExport()
                    },
                )
            }

            TransferStep.EXPORT -> {
                Text(
                    stringResource(R.string.ost_transfer_export_heading),
                    style = stageText(26, 700),
                    color = StageColors.Text,
                )
                val localName = state.localExportName
                if (localName != null && state.exported != null) {
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(localName) {
                        androidx.compose.runtime.withFrameNanos { }
                        runCatching { cancelFocus.requestFocus() }
                    }
                    StageSettingsNote(
                        stringResource(R.string.ost_transfer_export_no_picker),
                        stringResource(R.string.ost_transfer_export_local_note, context.packageName),
                    )
                    StageButton(
                        text = stringResource(if (state.exportSaving) R.string.ost_transfer_export_saving else R.string.ost_transfer_export_save_local),
                        enabled = !state.exportSaving,
                        onClick = {
                            val appContext = context.applicationContext
                            vm.saveAcceptedExport(localName = localName) { data ->
                                withContext(Dispatchers.IO) {
                                    ProviderTransferDocumentIo.writeAppExport(appContext, localName, data)
                                }
                            }
                        },
                    )
                    StageButton(
                        text = stringResource(R.string.common_cancel),
                        modifier = Modifier.focusRequester(cancelFocus),
                        enabled = !state.exportSaving,
                        onClick = clearTransferDraft,
                    )
                } else if (state.discoveryLoading) {
                    StageSettingsNote(stringResource(R.string.ost_transfer_loading_logins), null)
                } else if (state.candidates.isEmpty()) {
                    val discoveryError = state.discoveryFailure
                    if (discoveryError != null) {
                        Text(failureText(discoveryError), style = stageText(18, 500), color = StageColors.Muted)
                        StageButton(
                            text = stringResource(R.string.ost_transfer_retry_discovery),
                            onClick = { if (!state.discoveryLoading) vm.refresh() },
                            enabled = !state.discoveryLoading,
                        )
                    } else {
                        StageSettingsNote(stringResource(R.string.ost_transfer_export_empty), null)
                        ExportUnavailableNotes(state.unavailable)
                    }
                } else {
                    state.candidates.forEach { candidate ->
                        val on = candidate.provider in state.exportSelection
                        StageSettingRow(
                            icon = if (on) OwnTVIcon.CHECK else OwnTVIcon.ADD,
                            title = providerLabel(candidate.provider),
                            desc = expiryLabel(candidate.expiresAtEpochMillis),
                            value = SettingValue.Switch(on),
                            modifier = providerSelectionSemantics(on),
                            onClick = {
                                if (state.exportSaving) return@StageSettingRow
                                val next = if (on) {
                                    state.exportSelection - candidate.provider
                                } else {
                                    state.exportSelection + candidate.provider
                                }
                                vm.setExportSelection(next)
                            },
                        )
                    }
                    ExportUnavailableNotes(state.unavailable)
                    StageFieldRow(
                        icon = OwnTVIcon.PENCIL,
                        label = stringResource(R.string.ost_transfer_passphrase),
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        placeholder = stringResource(R.string.ost_transfer_passphrase_placeholder),
                        password = true,
                        keyboardType = KeyboardType.Password,
                    )
                    StageFieldRow(
                        icon = OwnTVIcon.PENCIL,
                        label = stringResource(R.string.ost_transfer_passphrase_confirm),
                        value = confirm,
                        onValueChange = { confirm = it },
                        placeholder = stringResource(R.string.ost_transfer_passphrase_confirm),
                        password = true,
                        keyboardType = KeyboardType.Password,
                        actionFocus = exportActionFocus,
                    )
                    val exportValidation = exportPassphraseProblem(passphrase, confirm)
                    val exportValidationText = when (exportValidation) {
                        ExportPassphraseProblem.WEAK -> stringResource(R.string.ost_transfer_error_weak)
                        ExportPassphraseProblem.MISMATCH -> stringResource(R.string.ost_transfer_error_match)
                        ExportPassphraseProblem.NONE -> null
                    }
                    Text(
                        exportValidationText ?: stringResource(R.string.ost_transfer_export_validation_hint),
                        style = stageText(15, 500),
                        color = StageColors.Muted,
                    )
                    StageButton(
                        modifier = Modifier.focusRequester(exportActionFocus),
                        enabled = !state.discoveryLoading,
                        text = when {
                            state.exportSaving -> stringResource(R.string.ost_transfer_export_saving)
                            state.working -> stringResource(R.string.ost_transfer_export_working)
                            else -> stringResource(R.string.ost_transfer_export_action)
                        },
                        onClick = {
                            if (state.exportSaving || state.working || state.discoveryLoading) return@StageButton
                            notice = null
                            localError = exportValidation.resourceId()?.let(context::getString)
                            if (localError == null && state.exportSelection.isEmpty()) {
                                localError = context.getString(R.string.ost_transfer_error_choose_provider)
                            }
                            if (localError == null) {
                                vm.beginExport(state.exportSelection, passphrase.toCharArray())
                                passphrase = ""
                                confirm = ""
                            }
                        },
                    )
                }
            }

            TransferStep.IMPORT -> {
                Text(
                    stringResource(R.string.ost_transfer_import_heading),
                    style = stageText(26, 700),
                    color = StageColors.Text,
                )
                StageSettingsNote(
                    stringResource(R.string.ost_transfer_import),
                    stringResource(R.string.ost_transfer_warning),
                )
                StageButton(
                    text = stringResource(
                        if (isTelevision || importSources.systemPicker == ImportPickerChoice.LOCAL_BROWSER) {
                            R.string.ost_transfer_import_browse_local
                        } else {
                            R.string.ost_transfer_import_pick
                        },
                    ),
                    onClick = {
                        if (state.working || state.importReadLoading) return@StageButton
                        if (isTelevision) showLocalImportBrowser = true else openImportPicker()
                    },
                )
                if (importSources.openDocumentSecondary) {
                    StageButton(
                        text = stringResource(R.string.ost_transfer_import_pick_system),
                        onClick = {
                            if (state.working || state.importReadLoading) return@StageButton
                            localError = null
                            notice = null
                            if (!launchOpenDocument()) {
                                localError = context.getString(R.string.ost_transfer_error_read)
                            }
                        },
                    )
                }
                if (importSources.browseLocal) {
                    StageButton(
                        text = stringResource(R.string.ost_transfer_import_browse_local),
                        icon = OwnTVIcon.FOLDER,
                        onClick = {
                            if (state.working) return@StageButton
                            localError = null
                            notice = null
                            showLocalImportBrowser = true
                        },
                    )
                }
                if (state.importFileName.isNotBlank()) {
                    Text(
                        stringResource(R.string.ost_transfer_import_selected, state.importFileName),
                        style = stageText(17, 500),
                        color = StageColors.Muted,
                    )
                }
                StageFieldRow(
                    icon = OwnTVIcon.PENCIL,
                    label = stringResource(R.string.ost_transfer_passphrase),
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    placeholder = stringResource(R.string.ost_transfer_passphrase_placeholder),
                    password = true,
                    keyboardType = KeyboardType.Password,
                )
                StageButton(
                    enabled = state.importBytes != null && !state.importReadLoading && !state.working && !state.importInProgress,
                    text = if (state.importReadLoading) {
                        stringResource(R.string.ost_transfer_reading)
                    } else if (state.working) {
                        stringResource(R.string.ost_transfer_preview_checking)
                    } else {
                        stringResource(R.string.ost_transfer_preview_action)
                    },
                    onClick = {
                        notice = null
                        localError = null
                        val bytes = state.importBytes
                        if (bytes == null) {
                            localError = context.getString(R.string.ost_transfer_error_read)
                            return@StageButton
                        }
                        if (passphraseProblem(passphrase) != null) {
                            localError = context.getString(R.string.ost_transfer_error_weak)
                            return@StageButton
                        }
                        vm.beginPreview(bytes, state.importFileName, passphrase.toCharArray())
                    },
                )

                val preview = state.preview
                if (preview != null) {
                    Spacer(Modifier.height(18.mpx))
                    Text(
                        stringResource(R.string.ost_transfer_preview_heading),
                        style = stageText(26, 700),
                        color = StageColors.Text,
                    )
                    preview.candidates.forEach { candidate ->
                        val blocked = candidate.expired || candidate.replacesExisting
                        val on = candidate.provider in state.importSelection
                        val desc = buildString {
                            append(expiryLabel(candidate.expiresAtEpochMillis))
                            if (candidate.expired) {
                                append(" · ")
                                append(context.getString(R.string.ost_transfer_expired))
                            }
                            if (candidate.replacesExisting) {
                                append(" · ")
                                append(context.getString(R.string.ost_transfer_replaces))
                            }
                        }
                        StageSettingRow(
                            icon = if (on) OwnTVIcon.CHECK else OwnTVIcon.ADD,
                            title = providerLabel(candidate.provider),
                            desc = desc,
                            value = SettingValue.Switch(on),
                            modifier = providerSelectionSemantics(on),
                            enabled = !blocked,
                            onClick = {
                                if (blocked) return@StageSettingRow
                                val next = if (on) {
                                    state.importSelection - candidate.provider
                                } else {
                                    state.importSelection + candidate.provider
                                }
                                vm.setImportSelection(next)
                            },
                        )
                    }
                    Text(
                        stringResource(R.string.ost_transfer_device_bound),
                        style = stageText(16, 500),
                        color = StageColors.Muted,
                    )
                    StageButton(
                        text = if (state.working) {
                            stringResource(R.string.ost_transfer_import_working)
                        } else {
                            stringResource(R.string.ost_transfer_confirm_action)
                        },
                        onClick = {
                            notice = null
                            localError = null
                            val bytes = state.importBytes
                            if (bytes == null) {
                                localError = context.getString(R.string.ost_transfer_error_read)
                                return@StageButton
                            }
                            if (state.importSelection.isEmpty()) {
                                localError = context.getString(R.string.ost_transfer_import_no_selection)
                                return@StageButton
                            }
                            if (passphraseProblem(passphrase) != null) {
                                localError = context.getString(R.string.ost_transfer_error_weak)
                                return@StageButton
                            }
                            vm.beginImport(bytes, state.importSelection, passphrase.toCharArray(), importFormId)
                        },
                    )
                }
            }
        }

        Row(
            modifier = Modifier.padding(top = 20.mpx),
            horizontalArrangement = Arrangement.spacedBy(14.mpx),
        ) {
            if (step != TransferStep.MENU) {
                StageButton(
                    text = stringResource(R.string.ost_transfer_back_to_menu),
                    onClick = {
                        step = TransferStep.MENU
                        passphrase = ""
                        confirm = ""
                        localError = null
                        vm.clearFailure()
                        vm.clearPreview()
                        vm.clearImportFile()
                        vm.abandonExport()
                    },
                )
            }
        }

        localError?.let {
            Text(it, style = stageText(18, 500), color = StageColors.Muted)
        }
        state.failure?.let {
            Text(failureText(it), style = stageText(18, 500), color = StageColors.Muted)
        }
        notice?.let {
            Text(it, style = stageText(18, 500), color = StageColors.Muted)
        }
    }
    }
}

@Composable
private fun providerLabel(provider: ProviderId): String = when (provider) {
    ProviderId.JIOTV -> stringResource(R.string.ost_provider_jio_tv)
    ProviderId.JIOTV_PLUS -> stringResource(R.string.ost_provider_jio_tv_plus)
    else -> provider.wireId
}

@Composable
private fun expiryLabel(expiresAtEpochMillis: Long?): String {
    val text = expiresAtEpochMillis?.let {
        DateFormat.getDateTimeInstance().format(Date(it))
    } ?: return stringResource(R.string.ost_transfer_no_expiry)
    return stringResource(R.string.ost_transfer_expires, text)
}

private fun providerSelectionSemantics(checked: Boolean): Modifier = Modifier.semantics {
    role = Role.Switch
    toggleableState = ToggleableState(checked)
}

@Composable
private fun ExportUnavailableNotes(unavailable: Map<ProviderId, TransferExportUnavailable>) {
    unavailable.forEach { (provider, reason) ->
        val label = when (reason) {
            TransferExportUnavailable.SIGNED_OUT -> R.string.ost_transfer_unavailable_signed_out
            TransferExportUnavailable.EXPIRED -> R.string.ost_transfer_unavailable_expired
            TransferExportUnavailable.INCOMPLETE -> R.string.ost_transfer_unavailable_incomplete
            TransferExportUnavailable.INVALID_DATA -> R.string.ost_transfer_unavailable_invalid_data
        }
        StageSettingsNote(
            stringResource(R.string.ost_transfer_provider_unavailable, providerLabel(provider), stringResource(label)),
            null,
        )
    }
}

@Composable
private fun failureText(failure: TransferFailure): String = stringResource(
    when (failure) {
        TransferFailure.WEAK_PASSPHRASE -> R.string.ost_transfer_error_weak
        TransferFailure.DECRYPT_FAILED -> R.string.ost_transfer_error_decrypt
        TransferFailure.UNSUPPORTED_FORMAT -> R.string.ost_transfer_error_format
        TransferFailure.UNSUPPORTED_VERSION -> R.string.ost_transfer_error_version
        TransferFailure.UNSUPPORTED_PARAMETERS -> R.string.ost_transfer_error_parameters
        TransferFailure.TOO_LARGE -> R.string.ost_transfer_error_too_large
        TransferFailure.TRUNCATED -> R.string.ost_transfer_error_truncated
        TransferFailure.UNSUPPORTED_PROVIDER -> R.string.ost_transfer_error_provider
        TransferFailure.INVALID_SESSION -> R.string.ost_transfer_error_session
        TransferFailure.NO_SESSIONS -> R.string.ost_transfer_error_empty
        TransferFailure.EXPIRED_SESSION -> R.string.ost_transfer_error_expired
        TransferFailure.INVALID_CLOCK -> R.string.ost_transfer_error_clock
        TransferFailure.NON_PORTABLE_SESSION -> R.string.ost_transfer_error_nonportable
        TransferFailure.EXISTING_SESSION -> R.string.ost_transfer_error_existing
        TransferFailure.INSTALLATION_ID_UNAVAILABLE -> R.string.ost_transfer_error_installation_id
        TransferFailure.STORE_READ -> R.string.ost_transfer_error_store_read
        TransferFailure.STORE_WRITE -> R.string.ost_transfer_error_store_write
        TransferFailure.BUSY -> R.string.ost_transfer_error_busy
        TransferFailure.ENCODE_FAILED -> R.string.ost_transfer_error_encode
    },
)

internal fun ownsImportForm(completedFormId: Long?, currentFormId: Long): Boolean =
    completedFormId == currentFormId

internal fun resolvedImportDisplayName(name: String, fallback: String): String =
    name.takeIf { it.isNotBlank() } ?: fallback

internal enum class ExportPassphraseProblem { WEAK, MISMATCH, NONE }

internal fun exportPassphraseProblem(
    passphrase: String,
    confirm: String,
): ExportPassphraseProblem = when {
    passphraseProblem(passphrase) != null -> ExportPassphraseProblem.WEAK
    passphrase != confirm -> ExportPassphraseProblem.MISMATCH
    else -> ExportPassphraseProblem.NONE
}

private fun ExportPassphraseProblem.resourceId(): Int? = when (this) {
    ExportPassphraseProblem.WEAK -> R.string.ost_transfer_error_weak
    ExportPassphraseProblem.MISMATCH -> R.string.ost_transfer_error_match
    ExportPassphraseProblem.NONE -> null
}

private fun passphraseProblem(passphrase: String): TransferFailure? {
    val chars = passphrase.toCharArray()
    return try {
        ProviderLoginTransferCrypto.validatePassphrase(chars)
        null
    } catch (e: TransferException) {
        e.failure
    } finally {
        chars.fill('\u0000')
    }
}

private fun importPickerResolves(context: Context, action: String): Boolean {
    val intent = Intent(action).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = ANY_MIME_TYPE
    }
    return runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
}
