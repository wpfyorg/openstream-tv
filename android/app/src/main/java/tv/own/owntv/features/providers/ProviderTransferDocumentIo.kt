package tv.own.owntv.features.providers

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.file.LinkOption
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.channels.Channels
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import tv.own.owntv.providers.transfer.ProviderLoginTransferCrypto

/**
 * Bounded, cancellation-aware I/O against an external document provider.
 *
 * A document provider is another process. `openInputStream`, `openOutputStream`, `read` and `write`
 * can therefore block for an unbounded time, and cancelling the coroutine does not return from a
 * blocked syscall. Two things must hold anyway:
 *
 *  - the app's own dispatchers never absorb the stall, so a wedged provider cannot exhaust
 *    `Dispatchers.IO`, and the UI gets an answer at a deadline instead of waiting forever;
 *  - a request owns and attempts to close its descriptors when the user moves on. A provider
 *    that ignores cancellation remains counted against a small live-operation ceiling.
 *
 * Every operation therefore runs on a worker thread of this module while the caller waits for a
 * bounded time. At the deadline the request's descriptors are closed from the close watchdog
 * thread; that is the only interruption a blocked document syscall honours. A result that arrives
 * after the deadline is discarded and never reported as success.
 *
 * The permit follows both the worker and any outstanding watchdog close. Refusing new work is
 * safer than accumulating stalled operations or starting a second write while the first may still
 * be in flight.
 */

internal enum class DocumentIoKind { READ, WRITE }

/** The terminal state of one bounded document operation. */
internal sealed interface DocumentIoOutcome<out T> {
    data class Done<T>(val value: T) : DocumentIoOutcome<T>
    data class Failed(val cause: Throwable) : DocumentIoOutcome<Nothing>

    /** The provider did not return in time; cleanup was requested and the result dropped. */
    data object TimedOut : DocumentIoOutcome<Nothing>

    /** The request was cancelled by the caller (another file, leaving the page) before it ended. */
    data object Cancelled : DocumentIoOutcome<Nothing>

    /** The live-operation ceiling is already reached; nothing was started. */
    data object Refused : DocumentIoOutcome<Nothing>
}

/**
 * Caps how many blocking document operations may be alive at once. `DocumentIoKind.WRITE` keeps the
 * single-write rule; reads allow a small ceiling so one stalled read does not lock the page out,
 * while repeated attempts cannot pile up threads or descriptors.
 */
internal class DocumentIoLimiter(
    private val maxLiveReads: Int = MAX_LIVE_READS,
    private val maxLiveWrites: Int = MAX_LIVE_WRITES,
) {
    init {
        require(maxLiveReads >= 1)
        require(maxLiveWrites >= 1)
    }

    private val reads = AtomicInteger(0)
    private val writes = AtomicInteger(0)

    fun tryAcquire(kind: DocumentIoKind): Boolean = reserve(counter(kind), capacity(kind))

    /** Releases an admitted operation after both its worker and any queued close have finished. */
    fun release(kind: DocumentIoKind) {
        val counter = counter(kind)
        val remaining = counter.decrementAndGet()
        check(remaining >= 0)
    }

    fun live(kind: DocumentIoKind): Int = counter(kind).get()

    private fun counter(kind: DocumentIoKind): AtomicInteger =
        if (kind == DocumentIoKind.READ) reads else writes

    private fun capacity(kind: DocumentIoKind): Int =
        if (kind == DocumentIoKind.READ) maxLiveReads else maxLiveWrites

    private fun reserve(counter: AtomicInteger, capacity: Int): Boolean {
        while (true) {
            val current = counter.get()
            if (current >= capacity) return false
            if (counter.compareAndSet(current, current + 1)) return true
        }
    }

    companion object {
        const val MAX_LIVE_READS = 2
        const val MAX_LIVE_WRITES = 1
    }
}

/**
 * One document operation owns one stream. The worker always closes it on exit, even when an
 * open completes after cancellation. A concurrent watchdog close can unblock I/O already in flight.
 * Neither case runs provider code on the cancelling caller.
 */
internal class DocumentIoRequest(private val closeScheduler: ExecutorService) {
    private val lock = Any()
    @Volatile private var cancelled = false
    @Volatile var cleanupFailure: RejectedExecutionException? = null
        private set
    private var attached: Closeable? = null
    private var workerDone = false
    private var closing = false
    private var releaseAfterClose: (() -> Unit)? = null

    /** False means the worker must close the late stream without starting any read or write. */
    fun attach(resource: Closeable): Boolean = synchronized(lock) {
        if (cancelled || workerDone) return@synchronized false
        check(attached == null)
        attached = resource
        true
    }

    fun isCancelled(): Boolean = cancelled

    fun cancel() {
        val resource = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            val stream = attached ?: return
            attached = null
            closing = true
            stream
        }
        try {
            closeScheduler.execute {
                try {
                    resource.close()
                } catch (_: Exception) {
                    // The cancelled operation is already a failure, regardless of close outcome.
                } finally {
                    closeFinished()
                }
            }
        } catch (error: RejectedExecutionException) {
            // The worker still owns the descriptor and will close it on exit. Never turn a
            // watchdog rejection into a blocking close on Main or the deadline waiter.
            cleanupFailure = error
            closeFinished()
        }
    }

    fun workerFinished(release: () -> Unit) {
        val releaseNow = synchronized(lock) {
            workerDone = true
            attached = null
            if (closing) releaseAfterClose = release
            !closing
        }
        if (releaseNow) release()
    }

    private fun closeFinished() {
        val release = synchronized(lock) {
            closing = false
            releaseAfterClose.also { releaseAfterClose = null }
        }
        release?.invoke()
    }
}

/**
 * Runs one blocking document operation on its own worker while the caller waits at most
 * `deadlineMillis`. Call it from a background thread; it never touches the main thread itself.
 */
internal class DocumentIoRunner(
    private val workers: ExecutorService,
    private val closeScheduler: ExecutorService,
    val limiter: DocumentIoLimiter = DocumentIoLimiter(),
) {

    fun request(): DocumentIoRequest = DocumentIoRequest(closeScheduler)

    fun <T> run(
        kind: DocumentIoKind,
        request: DocumentIoRequest,
        deadlineMillis: Long,
        graceMillis: Long,
        block: () -> T,
    ): DocumentIoOutcome<T> {
        if (!limiter.tryAcquire(kind)) return DocumentIoOutcome.Refused
        val outcome = AtomicReference<DocumentIoOutcome<T>?>(null)
        val finished = CountDownLatch(1)
        try {
            workers.execute {
                try {
                    outcome.set(
                        if (request.isCancelled()) {
                            DocumentIoOutcome.Cancelled
                        } else {
                            DocumentIoOutcome.Done(block())
                        },
                    )
                } catch (t: Throwable) {
                    outcome.set(DocumentIoOutcome.Failed(t))
                } finally {
                    request.workerFinished { limiter.release(kind) }
                    finished.countDown()
                }
            }
        } catch (_: RejectedExecutionException) {
            limiter.release(kind)
            return DocumentIoOutcome.Refused
        }

        if (await(finished, deadlineMillis)) {
            request.cleanupFailure?.let { return DocumentIoOutcome.Failed(it) }
            return if (request.isCancelled()) {
                DocumentIoOutcome.Cancelled
            } else {
                outcome.get() ?: missingOutcome()
            }
        }

        // Close the provider's descriptor and give the worker a bounded time to unwind. The result
        // of a late completion is discarded on purpose: a partially written document is not a save.
        request.cancel()
        await(finished, graceMillis)
        return request.cleanupFailure?.let { DocumentIoOutcome.Failed(it) } ?: DocumentIoOutcome.TimedOut
    }

    fun shutdown() {
        workers.shutdownNow()
        closeScheduler.shutdownNow()
    }

    private fun await(latch: CountDownLatch, millis: Long): Boolean = try {
        latch.await(millis, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun missingOutcome(): DocumentIoOutcome<Nothing> =
        DocumentIoOutcome.Failed(IllegalStateException())
}

/** Admitted operations can briefly wait for a worker to leave its completing task. */
internal fun boundedDocumentExecutor(threads: Int, threadFactory: ThreadFactory): ThreadPoolExecutor =
    ThreadPoolExecutor(
        threads,
        threads,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(threads),
        threadFactory,
        ThreadPoolExecutor.AbortPolicy(),
    )

/** A picked transfer file: the bounded read and the provider's display name. */
internal data class DocumentImportRead(val read: ImportRead, val displayName: String?)

internal sealed interface ImportRead {
    data class Bytes(val bytes: ByteArray) : ImportRead
    data object TooLarge : ImportRead
    data object Unreadable : ImportRead
}

/**
 * The app-wide document IO boundary. One shared limiter and one shared close watchdog: descriptors
 * are never closed on the caller's thread, and the credential-free transfer page is the only user.
 */
internal object ProviderTransferDocumentIo {

    /**
     * A document provider keeps returning bytes, but slowly: give up after this long. The cap fits a
     * 256 KiB transfer file even over a slow cloud provider, while a provider that never answers is
     * still bounded.
     */
    const val READ_DEADLINE_MILLIS = 15_000L

    /** A destination accepted the save but its `write` did not return: give up after this long. */
    const val WRITE_DEADLINE_MILLIS = 20_000L

    /** How long the worker gets to unwind after its descriptors were closed. */
    const val CLOSE_GRACE_MILLIS = 3_000L

    private val runner = DocumentIoRunner(
        // The limiter, not the worker queue, caps outstanding provider work. A released permit
        // can be acquired before the finishing executor thread is ready to accept another task.
        workers = boundedDocumentExecutor(MAX_LIVE_OPERATIONS, daemonThreads(ProviderTransferDocumentIo::class)),
        // A close can block too. Cleanup uses its own bounded pool and retains the operation permit.
        closeScheduler = boundedDocumentExecutor(MAX_LIVE_OPERATIONS, daemonThreads(DocumentIoRequest::class)),
        limiter = DocumentIoLimiter(),
    )

    fun request(): DocumentIoRequest = runner.request()

    fun hasLiveWrite(): Boolean = runner.limiter.live(DocumentIoKind.WRITE) > 0

    /**
     * Reads a picked document with a hard byte cap, a lifetime bound and provider-agnostic naming.
     * [request] lets the caller close the descriptor as soon as the selection changes.
     */
    fun readDocument(
        context: Context,
        uri: Uri,
        maxBytes: Int,
        request: DocumentIoRequest,
    ): DocumentImportRead {
        val outcome = runner.run(
            DocumentIoKind.READ,
            request,
            READ_DEADLINE_MILLIS,
            CLOSE_GRACE_MILLIS,
        ) {
            val stream = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
            val read = readAttached(stream, request, maxBytes)
            // A second provider query may block independently of the bounded descriptor read. Do
            // not query DISPLAY_NAME; the caller can use a generic label or URI path fallback.
            DocumentImportRead(read, null)
        }
        return when (outcome) {
            is DocumentIoOutcome.Done -> outcome.value
            else -> DocumentImportRead(ImportRead.Unreadable, null)
        }
    }

    /**
     * Reads a file the in-app TV browser picked. Local storage can be a slow or remote mount, so it
     * gets the same lifetime bound as a system document provider.
     */
    fun readLocalFile(
        file: File,
        maxBytes: Int,
        request: DocumentIoRequest = request(),
        allowedRoots: List<File>? = null,
    ): ImportRead {
        val outcome = runner.run(
            DocumentIoKind.READ,
            request,
            READ_DEADLINE_MILLIS,
            CLOSE_GRACE_MILLIS,
        ) {
            if (allowedRoots != null && !tv.own.owntv.ui.components.isWithinStorageRoots(file, allowedRoots)) {
                return@run ImportRead.Unreadable
            }
            if (!file.isFile || !file.canRead()) return@run ImportRead.Unreadable
            if (file.length() > maxBytes.toLong()) return@run ImportRead.TooLarge
            // Recheck containment at the local open boundary to catch a changed symlink after the
            // picker listing was built. This executes on the bounded IO worker, not the UI thread.
            if (allowedRoots != null && !tv.own.owntv.ui.components.isWithinStorageRoots(file, allowedRoots)) {
                return@run ImportRead.Unreadable
            }
            readAttached(FileInputStream(file), request, maxBytes)
        }
        return when (outcome) {
            is DocumentIoOutcome.Done -> outcome.value
            else -> ImportRead.Unreadable
        }
    }

    /**
     * Writes the accepted ciphertext to the destination the save picker returned.
     *
     * Returns `true` only for a write that actually completed. A destination that never returns is
     * sent a close request at [WRITE_DEADLINE_MILLIS] and reported as a failure. The single-write
     * gate is released only when the worker and watchdog really stop using the provider.
     */
    fun writeDocument(
        context: Context,
        uri: Uri,
        bytes: ByteArray,
        request: DocumentIoRequest = request(),
    ): Boolean {
        val outcome = runner.run(
            DocumentIoKind.WRITE,
            request,
            WRITE_DEADLINE_MILLIS,
            CLOSE_GRACE_MILLIS,
        ) {
            val output = context.contentResolver.openOutputStream(uri) ?: throw FileNotFoundException()
            output.use { stream ->
                if (!request.attach(stream) || request.isCancelled()) throw InterruptedIOException()
                writeStreamBounded(stream, bytes)
            }
            true
        }
        return outcome is DocumentIoOutcome.Done && outcome.value
    }

    /**
     * Saves already-encrypted transfer bytes into the fixed OwnTV child of the app's external
     * files directory. Only UUID-named .ostv exports are accepted; the create is exclusive and never overwrites.
     * All filesystem access runs on the bounded WRITE worker.
     */
    fun writeAppExport(context: Context, fileName: String, ciphertext: ByteArray): Boolean {
        return try {
            writeAppExportFromRoot(
                { context.getExternalFilesDir(null) },
                fileName,
                ciphertext,
                runner,
                WRITE_DEADLINE_MILLIS,
                CLOSE_GRACE_MILLIS,
            )
        } catch (_: Exception) {
            false
        }
    }

    /** Internal seam for deterministic filesystem tests; production always uses app external files. */
    internal fun writeAppExportInDirectory(
        directory: File,
        fileName: String,
        ciphertext: ByteArray,
        ioRunner: DocumentIoRunner,
        deadlineMillis: Long,
        graceMillis: Long,
        writeBytes: (OutputStream, ByteArray) -> Unit = ::writeStreamBounded,
    ): Boolean = writeAppExportFromRoot(
        { directory }, fileName, ciphertext, ioRunner, deadlineMillis, graceMillis, writeBytes,
    )

    private fun writeAppExportFromRoot(
        rootDirectory: () -> File?,
        fileName: String,
        ciphertext: ByteArray,
        ioRunner: DocumentIoRunner,
        deadlineMillis: Long,
        graceMillis: Long,
        writeBytes: (OutputStream, ByteArray) -> Unit = ::writeStreamBounded,
    ): Boolean {
        if (!isAppExportFileName(fileName) || !ProviderLoginTransferCrypto.hasSupportedEnvelope(ciphertext)) return false

        val request = ioRunner.request()
        val outcome = ioRunner.run(
            DocumentIoKind.WRITE,
            request,
            deadlineMillis,
            graceMillis,
        ) {
            if (request.isCancelled()) throw InterruptedIOException()
            val directory = rootDirectory() ?: throw FileNotFoundException()
            val exportDirectory = File(directory, "OwnTV")
            val target = File(exportDirectory, fileName)
            val root = directory.toPath().toAbsolutePath().normalize()
            val exportPath = exportDirectory.toPath().toAbsolutePath().normalize()
            if (exportPath.parent != root || Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
            ) throw FileNotFoundException()
            try {
                Files.createDirectory(exportPath)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Validate below; an existing ordinary directory is the only accepted case.
            }
            if (Files.isSymbolicLink(exportPath) ||
                !Files.isDirectory(exportPath, LinkOption.NOFOLLOW_LINKS)
            ) throw FileNotFoundException()

            var createdFileKey: Any? = null
            var completed = false
            try {
                if (request.isCancelled()) throw InterruptedIOException()
                val channel = Files.newByteChannel(
                    target.toPath(),
                    setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                )
                channel.use {
                    createdFileKey = fileKey(target)
                    if (!request.attach(it) || request.isCancelled()) throw InterruptedIOException()
                    val stream = Channels.newOutputStream(it)
                    writeBytes(stream, ciphertext)
                    stream.flush()
                }
                if (request.isCancelled()) throw InterruptedIOException()
                completed = true
                true
            } finally {
                // A failed, cancelled, or late operation may have created only our unique partial.
                // CREATE_NEW ensures collisions never enter this cleanup path.
                if (createdFileKey != null && (!completed || request.isCancelled())) {
                    try {
                        // Never remove a file replaced by somebody else while the write was blocked.
                        if (!Files.isSymbolicLink(exportPath) && fileKey(target) == createdFileKey) {
                            Files.deleteIfExists(target.toPath())
                        }
                    } catch (_: Exception) {
                        // The result remains failure; never block the caller with cleanup errors.
                    }
                }
            }
        }
        return outcome is DocumentIoOutcome.Done && outcome.value
    }

    internal fun isAppExportFileName(fileName: String): Boolean {
        val match = APP_EXPORT_NAME.matchEntire(fileName) ?: return false
        return try {
            UUID.fromString(match.groupValues[1]).toString() == match.groupValues[1].lowercase()
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private val APP_EXPORT_NAME = Regex("openstream-provider-login-([0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12})\\.ostv")

    private fun fileKey(file: File): Any? = Files.readAttributes(
        file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
    ).fileKey()

    /** Named so a stalled document operation is identifiable in a thread dump or bug report. */
    private fun daemonThreads(owner: KClass<*>): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, owner.java.simpleName).apply { isDaemon = true }
    }
}

/** Register the descriptor and recheck cancellation before the first read. */
internal fun readAttached(stream: InputStream, request: DocumentIoRequest, maxBytes: Int): ImportRead =
    readAndClosePreservingTooLarge(stream, maxBytes) { !request.attach(stream) || request.isCancelled() }

/** Preserve the size refusal if close itself fails; successful reads still require a clean close. */
internal fun readAndClosePreservingTooLarge(
    stream: InputStream,
    maxBytes: Int,
    cancelled: () -> Boolean = { false },
): ImportRead {
    var tooLarge = false
    return try {
        stream.use {
            val result = if (cancelled()) ImportRead.Unreadable else readStreamBounded(it, maxBytes)
            tooLarge = result is ImportRead.TooLarge
            result
        }
    } catch (error: Exception) {
        if (tooLarge) ImportRead.TooLarge else throw error
    }
}

/** Reads at most [maxBytes]; a stream that keeps delivering past the cap is rejected, not buffered. */
internal fun readStreamBounded(stream: InputStream, maxBytes: Int): ImportRead {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(READ_CHUNK_BYTES)
    var total = 0
    while (true) {
        val read = try {
            stream.read(buffer)
        } catch (_: Exception) {
            return ImportRead.Unreadable
        }
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) return ImportRead.TooLarge
        output.write(buffer, 0, read)
    }
    return ImportRead.Bytes(output.toByteArray())
}

/** Writes the whole ciphertext and flushes it to the destination stream. */
internal fun writeStreamBounded(stream: OutputStream, bytes: ByteArray) {
    stream.write(bytes)
    stream.flush()
}

private const val READ_CHUNK_BYTES = 8 * 1024
private const val MAX_LIVE_OPERATIONS = DocumentIoLimiter.MAX_LIVE_READS + DocumentIoLimiter.MAX_LIVE_WRITES
