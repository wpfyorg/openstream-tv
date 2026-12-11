package tv.own.owntv.features.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionMutation
import tv.own.owntv.providers.ProviderSessionMutationFailure
import tv.own.owntv.providers.transfer.ProviderLoginTransferCrypto
import tv.own.owntv.providers.transfer.ProviderLoginTransferService
import tv.own.owntv.providers.transfer.TransferException
import tv.own.owntv.providers.transfer.TransferExportCandidate
import tv.own.owntv.providers.transfer.TransferExportDiscovery
import tv.own.owntv.providers.transfer.TransferExportUnavailable
import tv.own.owntv.providers.transfer.TransferFailure
import tv.own.owntv.providers.transfer.TransferGeneration
import tv.own.owntv.providers.transfer.TransferPreview

/**
 * State for the provider-login transfer page. It never holds a passphrase or a decrypted credential
 * set: only the ciphertext the user chose, and credential-free candidate summaries. Ciphertext is
 * kept in the view model so a configuration change does not lose an active import or reopen a
 * document picker.
 */
data class ProviderTransferUiState(
    val candidates: List<TransferExportCandidate> = emptyList(),
    val unavailable: Map<ProviderId, TransferExportUnavailable> = emptyMap(),
    val discoveryLoading: Boolean = true,
    val discoveryFailure: TransferFailure? = null,
    val working: Boolean = false,
    val failure: TransferFailure? = null,
    val exported: ByteArray? = null,
    val exportedName: String = "openstream-provider-login.ostv",
    /** A picker has already been opened for [exported]; rotation must not open a second one. */
    val exportPickerLaunched: Boolean = false,
    /** App-generated basename offered only after the system has no save picker. No write yet. */
    val localExportName: String? = null,
    /** The destination write is still running; do not start or clear a newer export. */
    val exportSaving: Boolean = false,
    /** `true`/`false` when the accepted destination write finished while this flow still owned it. */
    val exportSaved: Boolean? = null,
    val exportSelection: Set<ProviderId> = emptySet(),
    /** The user changed the export checkboxes; later refreshes must not reselect providers. */
    val exportSelectionTouched: Boolean = false,
    val preview: TransferPreview? = null,
    val importBytes: ByteArray? = null,
    val importFileName: String = "",
    val importSelection: Set<ProviderId> = emptySet(),
    val importApplied: Boolean = false,
    /** Form identity whose import committed; older completions must not reset a newer form. */
    val importAppliedFormId: Long? = null,
    /** The currently selected document is still being read. */
    val importReadLoading: Boolean = false,
    /** An import write owns the file/preview; a late read must not replace it. */
    val importInProgress: Boolean = false,
) {
    internal fun offerLocalDestination(name: String): ProviderTransferUiState =
        if (exported != null && exportPickerLaunched && !exportSaving && localExportName == null) {
            copy(localExportName = name)
        } else this

    internal fun discoveryFailed(reason: TransferFailure) =
        copy(candidates = emptyList(), unavailable = emptyMap(), discoveryLoading = false, discoveryFailure = reason)

    internal fun discoverySucceeded(discovery: TransferExportDiscovery) = copy(
        candidates = discovery.candidates,
        unavailable = discovery.unavailable,
        discoveryLoading = false,
        discoveryFailure = null,
        exportSelection = reconciledExportSelection(
            exportSelection,
            discovery.candidates.map { it.provider }.toSet(),
            exportSelectionTouched,
        ),
    )
}

/**
 * Owns the transfer operations so a screen rotation cannot leave a passphrase in a saved state.
 * Each operation runs on the view-model scope; the caller clears its own passphrase buffers as soon
 * as the call returns.
 */
class ProviderTransferViewModel(
    private val service: ProviderLoginTransferService,
    private val manager: ProviderSessionManager,
) : ViewModel() {

    private val _state = MutableStateFlow(ProviderTransferUiState())
    val state: StateFlow<ProviderTransferUiState> = _state.asStateFlow()

    /** One transfer operation at a time; an early refusal still wipes the caller's passphrase. */
    private val operation = Mutex()

    /** The preview/file generation; a reply is published only while its token is current. */
    private val previewGeneration = TransferGeneration()
    private var previewToken: Long? = null
    private val candidateGeneration = CandidateLoadGeneration()

    /** A form identity must survive leaving and re-entering the screen with this view model. */
    private val importFormGeneration = ImportFormIdGenerator()

    fun nextImportFormId(previousFormId: Long): Long = importFormGeneration.next(previousFormId)

    /** Export completion ownership; abandoning the workflow invalidates a pending export. */
    private val exportGeneration = TransferGeneration()

    init {
        viewModelScope.launch {
            manager.restore()
            loadCandidates()
        }
    }

    fun refresh() {
        viewModelScope.launch { loadCandidates() }
    }

    private suspend fun loadCandidates() {
        val token = candidateGeneration.begin()
        _state.update { it.copy(discoveryLoading = true) }
        val discovery = try {
            service.exportCandidates()
        } catch (e: TransferException) {
            _state.update { current ->
                if (candidateGeneration.isCurrent(token)) current.discoveryFailed(e.failure) else current
            }
            return
        }
        _state.update { current ->
            if (candidateGeneration.isCurrent(token)) current.discoverySucceeded(discovery) else current
        }
    }

    fun ensureExportSelection() = _state.update {
        if (it.exportSelectionTouched) it else it.copy(exportSelection = it.candidates.map { c -> c.provider }.toSet())
    }

    fun clearFailure() = _state.update { it.copy(failure = null) }

    fun clearExported() {
        exportGeneration.invalidate()
        _state.update {
            it.copy(exported = null, exportPickerLaunched = false, exportSaving = false, localExportName = null)
        }
    }

    fun abandonExport() = clearExported()

    fun setExportSelection(selection: Set<ProviderId>) = _state.update {
        it.copy(exportSelection = selection, exportSelectionTouched = true)
    }

    fun markExportPickerLaunched() = _state.update { it.copy(exportPickerLaunched = true) }

    fun offerLocalExport() {
        val name = "openstream-provider-login-${UUID.randomUUID()}.ostv"
        _state.update { it.offerLocalDestination(name) }
    }

    fun clearExportSaved() = _state.update { it.copy(exportSaved = null, localExportName = null) }

    /**
     * Runs the accepted destination write on the view-model scope so a configuration change cannot
     * lose its result. The [write] callback receives the ciphertext captured for this export and is
     * expected to be the bounded document write: a destination that never returns is force-closed at
     * its deadline and reported as `false`, never as a save.
     *
     * A document provider can block `openOutputStream`/`write` past cancellation. The process-wide
     * gate keeps at most one such write alive, while abandoning the workflow releases the UI without
     * reporting the unconfirmed output as saved. The gate is released from this job's completion,
     * i.e. when the write call has actually returned, so a stalled destination cannot leave the
     * export form permanently `BUSY` while nothing is written, and a UI timeout never frees it while
     * a write may still be in flight. A late completion only clears the gate; it never touches a
     * newer export's state.
     */
    fun saveAcceptedExport(localName: String? = null, write: suspend (ByteArray) -> Boolean) {
        val pending = _state.value
        val bytes = pending.exported ?: return
        // Never pair a stale button or document-picker result with a different destination.
        if (pending.exportSaving || !pending.exportPickerLaunched || localName != pending.localExportName) return
        if (!ExportWriteGate.tryStart()) {
            // The previous write is still blocked on the document provider. Release this form but
            // do not start another blocking write.
            _state.update { it.copy(exportSaving = false, failure = TransferFailure.BUSY) }
            return
        }
        val token = exportGeneration.current()
        _state.update { it.copy(exportSaving = true) }
        val job = viewModelScope.launch {
            val saved = try {
                write(bytes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val current = exportGeneration.isCurrent(token)
            _state.update {
                if (!current) {
                    it.copy(exportSaving = false)
                } else {
                    it.copy(
                        exported = null,
                        exportPickerLaunched = false,
                        exportSaving = false,
                        exportSaved = saved,
                    )
                }
            }
        }
        // Covers cancellation before the launched body starts. The separate document worker
        // limit still counts any I/O that has not stopped after the UI reports a timeout.
        job.invokeOnCompletion { ExportWriteGate.finish() }
    }

    fun clearPreview() {
        previewToken = null
        previewGeneration.invalidate()
        _state.update { it.copy(preview = null, failure = null) }
    }

    fun beginImportRead(): Long {
        val token = previewGeneration.begin()
        _state.update { it.copy(importReadLoading = true, importBytes = null, importFileName = "", preview = null) }
        return token
    }

    fun isImportReadCurrent(token: Long): Boolean = previewGeneration.isCurrent(token)

    fun finishImportRead(token: Long) {
        if (!previewGeneration.isCurrent(token)) return
        _state.update { it.copy(importReadLoading = false) }
    }

    fun publishImportFile(token: Long, fileName: String, bytes: ByteArray) {
        if (!previewGeneration.isCurrent(token)) return
        if (_state.value.importInProgress) return
        previewToken = null
        _state.update {
            it.copy(
                importFileName = fileName,
                importBytes = bytes,
                importReadLoading = false,
                preview = null,
                importSelection = emptySet(),
                failure = null,
            )
        }
    }

    fun setImportFile(fileName: String, bytes: ByteArray) {
        publishImportFile(previewGeneration.begin(), fileName, bytes)
    }

    fun clearImportFile() {
        previewToken = null
        previewGeneration.invalidate()
        _state.update {
            it.copy(
                importFileName = "",
                importBytes = null,
                importReadLoading = false,
                preview = null,
                importSelection = emptySet(),
            )
        }
    }

    fun importReadFailure(token: Long, failure: TransferFailure) {
        if (!previewGeneration.isCurrent(token)) return
        _state.update { it.copy(importReadLoading = false, failure = failure) }
    }

    fun setImportSelection(selection: Set<ProviderId>) = _state.update {
        it.copy(importSelection = selection)
    }

    fun clearImportApplied() = _state.update { it.copy(importApplied = false, importAppliedFormId = null) }

    fun beginExport(selected: Set<ProviderId>, passphrase: CharArray) {
        // A previous destination write can retain its permit after the foreground attempt ends.
        // BUSY reports that this attempt was refused; never queue another write behind it.
        if (_state.value.exportSaving || ExportWriteGate.isInFlight() || !operation.tryLock()) {
            passphrase.fill('\u0000')
            _state.update { it.copy(failure = TransferFailure.BUSY) }
            return
        }
        val token = exportGeneration.begin()
        _state.update {
            it.copy(
                working = true,
                failure = null,
                exported = null,
                exportSaved = null,
                exportPickerLaunched = false,
                localExportName = null,
                exportSelection = selected,
                exportSelectionTouched = true,
            )
        }
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) { service.export(selected, passphrase) }
                if (!exportGeneration.isCurrent(token)) {
                    _state.update { it.copy(working = false) }
                    return@launch
                }
                _state.update { it.copy(working = false, exported = bytes) }
            } catch (e: TransferException) {
                if (!exportGeneration.isCurrent(token)) {
                    _state.update { it.copy(working = false) }
                    return@launch
                }
                _state.update { it.copy(working = false, failure = e.failure) }
            } finally {
                passphrase.fill('\u0000')
                operation.unlock()
            }
        }
    }

    fun beginPreview(file: ByteArray, fileName: String, passphrase: CharArray) {
        if (!operation.tryLock()) {
            passphrase.fill('\u0000')
            _state.update { it.copy(failure = TransferFailure.BUSY) }
            return
        }
        val token = previewGeneration.begin()
        previewToken = token
        _state.update {
            it.copy(
                working = true,
                failure = null,
                preview = null,
                importFileName = fileName,
                importBytes = file,
                importSelection = emptySet(),
                importApplied = false,
            )
        }
        viewModelScope.launch {
            try {
                val preview = withContext(Dispatchers.Default) { service.preview(file, passphrase) }
                if (!previewGeneration.isCurrent(token)) {
                    _state.update { it.copy(working = false) }
                    return@launch
                }
                val defaultSelection = preview.candidates
                    .filterNot { it.expired || it.replacesExisting }
                    .map { it.provider }
                    .toSet()
                _state.update {
                    it.copy(
                        working = false,
                        preview = preview,
                        importSelection = defaultSelection,
                    )
                }
            } catch (e: TransferException) {
                if (!previewGeneration.isCurrent(token)) {
                    _state.update { it.copy(working = false) }
                    return@launch
                }
                _state.update { it.copy(working = false, failure = e.failure) }
            } finally {
                passphrase.fill('\u0000')
                operation.unlock()
            }
        }
    }

    fun beginImport(
        file: ByteArray,
        selected: Set<ProviderId>,
        passphrase: CharArray,
        formId: Long = 0L,
    ) {
        if (!operation.tryLock()) {
            passphrase.fill('\u0000')
            _state.update { it.copy(failure = TransferFailure.BUSY) }
            return
        }
        val token = previewToken
        if (token == null || !previewGeneration.isCurrent(token)) {
            passphrase.fill('\u0000')
            operation.unlock()
            _state.update { it.copy(working = false, failure = TransferFailure.INVALID_SESSION) }
            return
        }
        _state.update { it.copy(working = true, failure = null, importInProgress = true) }
        viewModelScope.launch {
            var committed = false
            try {
                val result = withContext(Dispatchers.Default) {
                    service.import(file, passphrase, selected)
                }
                val current = previewGeneration.isCurrent(token)
                when (result) {
                    is ProviderSessionMutation.Applied -> {
                        committed = true
                        // A committed write cannot be undone by a stale preview token. Publish the
                        // completion and refresh session-dependent state even if the user left.
                        previewToken = null
                        _state.update {
                            val ownsCurrentPreview = previewGeneration.isCurrent(token)
                            it.copy(
                                working = false,
                                importApplied = true,
                                importAppliedFormId = formId,
                                failure = null,
                                preview = if (ownsCurrentPreview) null else it.preview,
                                importBytes = if (ownsCurrentPreview) null else it.importBytes,
                                importFileName = if (ownsCurrentPreview) "" else it.importFileName,
                                importSelection = if (ownsCurrentPreview) emptySet() else it.importSelection,
                            )
                        }
                    }
                    is ProviderSessionMutation.Rejected -> {
                        // Keep the preview and ciphertext so a recoverable store failure can be
                        // retried; a refusal is still shown as an error while this preview owns it.
                        if (current) {
                            _state.update {
                                it.copy(
                                    working = false,
                                    failure = when (result.failure) {
                                        ProviderSessionMutationFailure.WRITE_FAILED ->
                                            TransferFailure.STORE_WRITE
                                        ProviderSessionMutationFailure.EXISTING_SESSION ->
                                            TransferFailure.EXISTING_SESSION
                                        else -> TransferFailure.INVALID_SESSION
                                    },
                                )
                            }
                        } else {
                            _state.update { it.copy(working = false) }
                        }
                    }
                }
            } catch (e: TransferException) {
                if (previewGeneration.isCurrent(token)) {
                    _state.update { it.copy(working = false, failure = e.failure) }
                } else {
                    _state.update { it.copy(working = false) }
                }
            } finally {
                passphrase.fill('\u0000')
                _state.update { it.copy(importInProgress = false) }
                operation.unlock()
                // Candidate discovery is independent of the committed import. It must not keep
                // the form busy or hold the operation mutex while its asynchronous refresh runs.
                if (committed) refresh()
            }
        }
    }

    companion object {
        /** The format's own limit; the picker rejects a larger file before reading it all. */
        const val MAX_FILE_BYTES = ProviderLoginTransferCrypto.MAX_FILE_BYTES
    }
}

/**
 * Keeps an explicit selection (including an empty one) across a candidate refresh, while dropping
 * providers that disappeared. Before the user touches the checkboxes, available providers are the
 * default selection, so a refresh that completes after the form opens selects the fresh list.
 */
internal class CandidateLoadGeneration {
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)

    fun begin(): Long = generation.incrementAndGet()

    fun isCurrent(token: Long): Boolean = generation.get() == token
}

/** Advance past a restored form's ID before allocating any forms in the new process. */
internal class ImportFormIdGenerator {
    private val generation = AtomicLong(0L)

    fun next(previousFormId: Long): Long = generation.updateAndGet { maxOf(it, previousFormId) + 1 }
}

internal fun reconciledExportSelection(
    current: Set<ProviderId>,
    available: Set<ProviderId>,
    touched: Boolean,
): Set<ProviderId> = if (touched) current.intersect(available) else available

/**
 * Process-wide single-flight guard for the accepted save. A blocked document provider cannot be
 * interrupted by cancelling the coroutine, so the guard must survive view-model recreation and
 * refuse a second write until the first one actually returns. The accepted write is bounded by
 * `ProviderTransferDocumentIo.WRITE_DEADLINE_MILLIS` plus its close grace, so the guard is normally
 * freed within that bound; it stays closed if a provider ignores both the deadline and its
 * descriptor close, which is the safe direction for a possibly-running write.
 */
internal object ExportWriteGate {
    private val inFlight = AtomicBoolean(false)

    fun isInFlight(limiter: DocumentIoLimiter? = null): Boolean {
        val liveWrites = limiter?.live(DocumentIoKind.WRITE)
            ?: (if (ProviderTransferDocumentIo.hasLiveWrite()) 1 else 0)
        return inFlight.get() || liveWrites > 0
    }

    fun tryStart(limiter: DocumentIoLimiter? = null): Boolean {
        val liveWrites = limiter?.live(DocumentIoKind.WRITE)
            ?: (if (ProviderTransferDocumentIo.hasLiveWrite()) 1 else 0)
        return liveWrites == 0 && inFlight.compareAndSet(false, true)
    }

    fun finish() {
        inFlight.set(false)
    }
}
