package tv.own.owntv.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.core.storage.StorageAccess
import java.io.File

enum class BrowseMode { FOLDER, FILE }

/** One directory's contents, already split and sorted off the main thread. */
private data class Listing(val folders: List<File>, val files: List<File>) {
    companion object { val EMPTY = Listing(emptyList(), emptyList()) }
}

/** Where the browser goes on Back / the parent row for the current directory. */
internal sealed interface StorageBackTarget {
    data object Roots : StorageBackTarget
    data class Parent(val directory: File) : StorageBackTarget
}

/** Navigation invalidates pending actions; dismissal also stops listing updates. */
internal class StorageBrowserActions {
    private var current = 0L
    private var dismissed = false
    fun begin(): Long = ++current
    fun isCurrent(action: Long): Boolean = !dismissed && action == current
    fun dismiss() { dismissed = true }

    fun shouldRefreshCreatedDirectory(directory: File, displayed: File?): Boolean =
        !dismissed && directory == displayed
}

private fun canonicalPath(file: File): String =
    runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

private fun withinRoot(path: String, root: String): Boolean {
    val prefix = root.trimEnd(File.separatorChar) + File.separator
    return path == root || path.startsWith(prefix)
}

/** Fail closed when a caller explicitly limits the browser to supplied roots. */
internal fun isWithinStorageRoots(file: File, roots: List<File>): Boolean {
    val path = runCatching { file.canonicalPath }.getOrNull() ?: return false
    return roots.any { root ->
        val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return@any false
        withinRoot(path, rootPath)
    }
}

/**
 * Explicit roots use canonical containment. The unrestricted picker follows the lexical parent
 * of an alias instead, so leaving a symlink takes the viewer back to the directory they entered it from.
 */
internal fun storageBackTarget(current: File, roots: List<File>, restricted: Boolean = true): StorageBackTarget {
    if (!restricted) {
        if (current in roots) return StorageBackTarget.Roots
        return current.parentFile?.let { StorageBackTarget.Parent(it) } ?: StorageBackTarget.Roots
    }
    val currentPath = canonicalPath(current)
    val root = roots
        .map { canonicalPath(it) }
        .filter { withinRoot(currentPath, it) }
        .maxByOrNull { it.length }
        ?: return StorageBackTarget.Roots
    if (currentPath == root) return StorageBackTarget.Roots
    val parent = current.parentFile ?: return StorageBackTarget.Roots
    return if (withinRoot(canonicalPath(parent), root)) {
        StorageBackTarget.Parent(parent)
    } else {
        StorageBackTarget.Roots
    }
}

/**
 * An in-app file/folder picker (the TV-safe replacement for SAF). In [BrowseMode.FOLDER] the user
 * navigates and taps "Use this folder"; in [BrowseMode.FILE] tapping a matching file picks it. Grabs
 * focus on open and after each navigation so the remote lands on the list immediately.
 *
 * [roots] and [allowAccessSettings] let a caller reuse the TV-safe browser without exposing the
 * all-files permission setting: [tv.own.owntv.core.storage.StorageAccess.appRoots] stay readable
 * without any broad storage grant, while a caller with access can pass the normal roots.
 */
@Composable
fun StorageBrowser(
    title: String,
    mode: BrowseMode,
    onPick: (File) -> Unit,
    onDismiss: () -> Unit,
    fileExtensions: Set<String>? = null,
    roots: List<StorageAccess.StorageRoot>? = null,
    allowAccessSettings: Boolean = true,
    emptyMessage: String? = null,
    note: String? = null,
) {
    // Hosted in a real window: D-pad focus physically cannot escape to the screen behind. An
    // inline overlay loses focus containment when rows are added/removed (the grant-access row
    // after returning from system settings) and Compose reassigns focus outside the trap.
    // "New folder" is opened beside this popup, never inside it: a popup nested in another inherits the
    // first one's already-applied popup theme, so it skipped the user's popup font and size settings.
    var createIn by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val actions = remember { StorageBrowserActions() }
    val dismiss = { actions.dismiss(); onDismiss() }
    // Back is the browser's own (it climbs a folder first), so the popup does not close on it.
    tv.own.owntv.ui.stage.StagePopup(onDismiss = dismiss, title = null, eyebrow = null, width = 900.mpx, scroll = false, dismissOnBackPress = false) {
        StorageBrowserContent(
            title,
            mode,
            onPick,
            dismiss,
            fileExtensions,
            actions,
            onNewFolder = { createIn = it },
            rootsOverride = roots,
            allowAccessSettings = allowAccessSettings,
            emptyMessage = emptyMessage,
            note = note,
        )
    }
    createIn?.let { create ->
        NewFolderDialog(
            onCreate = { name -> create(name); createIn = null },
            onDismiss = { createIn = null },
        )
    }
}

@Composable
private fun StorageBrowserContent(
    title: String,
    mode: BrowseMode,
    onPick: (File) -> Unit,
    onDismiss: () -> Unit,
    fileExtensions: Set<String>?,
    actions: StorageBrowserActions,
    /** Ask for a folder name; the lambda creates it in the folder shown now. */
    onNewFolder: (onCreate: (String) -> Unit) -> Unit,
    rootsOverride: List<StorageAccess.StorageRoot>?,
    allowAccessSettings: Boolean,
    emptyMessage: String?,
    note: String?,
) {
    val context = LocalContext.current
    val roots = remember(rootsOverride) { rootsOverride ?: StorageAccess.storageRoots(context) }
    val rootFiles = remember(roots) { roots.map { it.file } }
    val restricted = rootsOverride != null
    var current by remember { mutableStateOf<File?>(null) } // null = the roots list
    var hasAccess by remember { mutableStateOf(StorageAccess.hasStorageAccess(context)) }
    var refresh by remember { mutableIntStateOf(0) }
    val firstFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val listingOwner = remember(rootFiles, restricted) { Any() }
    val currentListingOwner by rememberUpdatedState(listingOwner)

    DisposableEffect(rootFiles, restricted) {
        onDispose { actions.begin() }
    }

    fun runIfInScope(file: File, action: () -> Unit) {
        val generation = actions.begin()
        val from = current
        if (!restricted) {
            action()
        } else {
            scope.launch {
                val allowed = withContext(Dispatchers.IO) { isWithinStorageRoots(file, rootFiles) }
                if (allowed && actions.isCurrent(generation) && current == from) action()
            }
        }
    }

    fun goBack(dir: File) {
        val generation = actions.begin()
        if (!restricted) {
            current = (storageBackTarget(dir, rootFiles, restricted = false) as? StorageBackTarget.Parent)?.directory
            return
        }
        scope.launch {
            val target = withContext(Dispatchers.IO) { storageBackTarget(dir, rootFiles) }
            if (!actions.isCurrent(generation) || current != dir) return@launch
            current = (target as? StorageBackTarget.Parent)?.directory
        }
    }

    // Re-check on resume — the settings screen returns no activity result.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) hasAccess = StorageAccess.hasStorageAccess(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler { if (current != null) goBack(current!!) else onDismiss() }

    // Re-grab focus after opening or navigating, not after a background folder creation. The
    // clicked row is removed in the same recompose, and its focus teardown lands AFTER an immediate
    // request — which would leave focus on whatever sits behind the overlay.
    LaunchedEffect(current, hasAccess) {
        kotlinx.coroutines.delay(120)
        runCatching { firstFocus.requestFocus() }
    }


        // scroll = false: the listing below is a height-capped LazyColumn, which cannot nest inside
        // the popup's own vertical scroll.
    Column(Modifier.fillMaxWidth()) {
            Text(title, style = tv.own.owntv.ui.theme.stageText(34, 800), color = tv.own.owntv.ui.theme.StageColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(current?.absolutePath ?: stringResource(R.string.setup_pick_location), style = tv.own.owntv.ui.theme.stageText(16, 500), color = tv.own.owntv.ui.theme.StageColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.mpx, bottom = 18.mpx))
            if (note != null) {
                Text(
                    note,
                    style = tv.own.owntv.ui.theme.stageText(16, 500),
                    color = tv.own.owntv.ui.theme.StageColors.Muted,
                    modifier = Modifier.padding(bottom = 12.mpx),
                )
            }

            val dir = current
            // listFiles() plus the per-child isDirectory/isFile stats are disk work, and a
            // `remember` block still runs it on the main thread during composition: a USB drive with
            // a large folder stalled the frame. Load it on IO instead; the ".." / roots rows render
            // immediately either way, so D-pad focus still lands the moment the dialog opens.
            val listing by key(dir, listingOwner) {
                produceState(Listing.EMPTY, refresh, mode, fileExtensions) {
                    value = withContext(Dispatchers.IO) {
                        val children = runCatching { dir?.listFiles()?.toList() }.getOrNull().orEmpty()
                        val inScope = { file: File -> !restricted || isWithinStorageRoots(file, rootFiles) }
                        Listing(
                            folders = children.filter { it.isDirectory && inScope(it) }.sortedBy { it.name.lowercase() },
                            files = if (mode == BrowseMode.FILE) {
                                children.filter { it.isFile && inScope(it) && (fileExtensions == null || it.extension.lowercase() in fileExtensions) }
                                    .sortedBy { it.name.lowercase() }
                            } else emptyList(),
                        )
                    }
                }
            }
            val folders = listing.folders
            val files = listing.files
            val scopedBackTarget by key(dir, rootFiles, restricted) {
                produceState<StorageBackTarget?>(null) {
                    if (restricted) {
                        value = withContext(Dispatchers.IO) { dir?.let { storageBackTarget(it, rootFiles) } }
                    }
                }
            }
            val backTarget = if (restricted) scopedBackTarget else dir?.let { storageBackTarget(it, rootFiles, restricted = false) }

            // Above the list, not below it. Below, the only way down to it was through every folder
            // in the listing — about thirty presses in a full directory, for the one action the user
            // opened a folder picker to perform. Above, it is a single Up from the first row no
            // matter how long the listing is, and the list still opens focused so navigating first
            // costs nothing.
            if (mode == BrowseMode.FOLDER && current != null) {
                tv.own.owntv.ui.stage.StageButton(stringResource(R.string.setup_use_folder), onClick = { current?.let { runIfInScope(it) { onPick(it) } } }, icon = OwnTVIcon.CHECK, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.fillMaxWidth().padding(bottom = 10.mpx))
            }

            // Cap the list to the screen (minus dialog chrome) so the footer buttons stay reachable.
            LazyColumn(Modifier.heightIn(max = 520.mpx).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.mpx)) {
                if (dir == null) {
                    if (!hasAccess && allowAccessSettings) {
                        item {
                            BrowserRow(OwnTVIcon.SETTINGS, stringResource(R.string.setup_grant_storage_access), Modifier.focusRequester(firstFocus)) {
                                StorageAccess.openStoragePermissionSettings(context)
                            }
                        }
                    }
                    itemsIndexed(roots) { i, root ->
                        val m = if (i == 0 && (hasAccess || !allowAccessSettings)) Modifier.focusRequester(firstFocus) else Modifier
                        BrowserRow(OwnTVIcon.DOWNLOADS, root.displayLabel(), m) {
                            runIfInScope(root.file) { current = root.file }
                        }
                    }
                    if (roots.isEmpty() && !allowAccessSettings && emptyMessage != null) {
                        item {
                            Text(
                                emptyMessage,
                                style = tv.own.owntv.ui.theme.stageText(17, 500),
                                color = tv.own.owntv.ui.theme.StageColors.Muted,
                                modifier = Modifier.padding(vertical = 16.mpx),
                            )
                        }
                    }
                } else {
                    val atRoot = backTarget !is StorageBackTarget.Parent
                    item { BrowserRow(OwnTVIcon.BACK, stringResource(if (atRoot) R.string.common_back else R.string.setup_from_current_folder), Modifier.focusRequester(firstFocus)) { goBack(dir) } }
                    itemsIndexed(folders) { _, f ->
                        BrowserRow(OwnTVIcon.DOWNLOADS, f.name) {
                            runIfInScope(f) { current = f }
                        }
                    }
                    itemsIndexed(files) { _, f ->
                        BrowserRow(OwnTVIcon.PLAYLIST, f.name) {
                            runIfInScope(f) { onPick(f) }
                        }
                    }
                }
            }

            Row(Modifier.fillMaxWidth().padding(top = 22.mpx), horizontalArrangement = Arrangement.spacedBy(14.mpx, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (dir != null) tv.own.owntv.ui.stage.StageButton(stringResource(R.string.setup_new_folder), onClick = {
                    val generation = actions.begin()
                    onNewFolder { name ->
                        if (actions.isCurrent(generation) && current == dir) {
                            scope.launch {
                                val created = withContext(Dispatchers.IO) {
                                    if (restricted && !isWithinStorageRoots(dir, rootFiles)) return@withContext false
                                    runCatching { File(dir, StorageAccess.sanitize(name)).mkdirs() }.getOrDefault(false)
                                }
                                // A return to the same directory may already have listed it before
                                // creation completed. Refresh in place without replaying navigation.
                                if (created && listingOwner === currentListingOwner &&
                                    actions.shouldRefreshCreatedDirectory(dir, current)
                                ) refresh++
                            }
                        }
                    }
                }, icon = OwnTVIcon.ADD, height = 56.mpx, textSize = 19)
                tv.own.owntv.ui.stage.StageButton(
                    stringResource(R.string.common_cancel),
                    onClick = onDismiss,
                    height = 56.mpx,
                    textSize = 19,
                    modifier = if (roots.isEmpty() && dir == null && !allowAccessSettings) {
                        Modifier.focusRequester(firstFocus)
                    } else {
                        Modifier
                    },
                )
            }
        }
}

@Composable
private fun NewFolderDialog(onCreate: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    // A popup window of its own: drawn in the browser's layer, the browser's focus trap kept the cursor
    // behind this dialog and the name could never be typed. Deferred a beat so the window is attached.
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(120)
        runCatching { focus.requestFocus() }
    }
    tv.own.owntv.ui.stage.StagePopup(onDismiss = onDismiss, title = null, eyebrow = null, width = 756.mpx) {
        Text(stringResource(R.string.setup_new_folder), style = tv.own.owntv.ui.theme.stageText(38, 800), color = tv.own.owntv.ui.theme.StageColors.Text, modifier = Modifier.padding(bottom = 22.mpx))
        tv.own.owntv.features.settings.StageFieldRow(
            icon = tv.own.owntv.ui.components.OwnTVIcon.PENCIL,
            label = stringResource(R.string.setup_folder_name),
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            placeholder = stringResource(R.string.setup_folder_example),
        )
        Row(Modifier.fillMaxWidth().padding(top = 24.mpx), horizontalArrangement = Arrangement.spacedBy(14.mpx, Alignment.End)) {
            tv.own.owntv.ui.stage.StageButton(stringResource(R.string.common_cancel), onClick = onDismiss, height = 56.mpx, textSize = 19)
            tv.own.owntv.ui.stage.StageButton(stringResource(R.string.common_create), onClick = { if (name.isNotBlank()) onCreate(name) }, height = 56.mpx, textSize = 19, tinted = true)
        }
    }
}

@Composable
private fun StorageAccess.StorageRoot.displayLabel(): String = when (kind) {
    StorageAccess.RootKind.INTERNAL -> stringResource(R.string.content_storage_internal)
    StorageAccess.RootKind.REMOVABLE -> volumeName ?: stringResource(R.string.content_storage_removable)
    StorageAccess.RootKind.APP -> stringResource(R.string.content_storage_app)
}

@Composable
private fun BrowserRow(icon: OwnTVIcon, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    tv.own.owntv.ui.stage.StagePopupOption(
        title = label, onClick = onClick, modifier = modifier,
        leading = { tv.own.owntv.ui.stage.StagePopupIcon(icon) },
    )
}
