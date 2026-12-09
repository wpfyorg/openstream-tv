package tv.own.owntv.features.providers

import android.content.ContentResolver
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass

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
 * The permit of a [DocumentIoLimiter] is released by the worker itself, so a provider that ignores
 * the descriptor close keeps its permit: refused is better than accumulating stalled reads, or than
 * starting a second write while the first one may still be in flight.
 */

internal enum class DocumentIoKind { READ, WRITE }

/** The terminal state of one bounded document operation. */
internal sealed interface DocumentIoOutcome<out T> {
    data class Done<T>(val value: T) : DocumentIoOutcome<T>
    data class Failed(val cause: Throwable) : DocumentIoOutcome<Nothing>

    /** The provider did not return in time; its descriptors were closed and its result dropped. */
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

    /** Called only by the worker that owns [kind], when it has actually stopped using the provider. */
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
 * The descriptors of one document operation.
 *
 * [attach] registers a descriptor the worker just opened; [cancel] closes everything through the
 * close watchdog so a provider whose `close()` blocks cannot block the caller. Both orders are
 * safe: attaching after a cancel closes that descriptor immediately.
 */
internal class DocumentIoRequest(private val closeScheduler: ExecutorService) {

    private val cancelled = AtomicBoolean(false)
    private val attached = ConcurrentLinkedQueue<Closeable>()

    fun attach(resource: Closeable) {
        if (cancelled.get()) {
            closeLater(resource)
            return
        }
        attached.add(resource)
        // A cancel that ran between the first check and the add has already drained the queue.
        if (cancelled.get() && attached.remove(resource)) closeLater(resource)
    }

    fun isCancelled(): Boolean = cancelled.get()

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        while (true) {
            val resource = attached.poll() ?: return
            closeLater(resource)
        }
    }

    private fun closeLater(resource: Closeable) {
        val close = Runnable {
            try {
                resource.close()
            } catch (_: Throwable) {
                // A provider that fails to close is already the failure we are recovering from.
            }
        }
        try {
            closeScheduler.execute(close)
        } catch (_: RejectedExecutionException) {
            close.run()
        }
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
                    // The permit follows the worker, not the caller: a stalled provider keeps it.
                    limiter.release(kind)
                    finished.countDown()
                }
            }
        } catch (_: RejectedExecutionException) {
            limiter.release(kind)
            return DocumentIoOutcome.Refused
        }

        if (await(finished, deadlineMillis)) {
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
        return DocumentIoOutcome.TimedOut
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
        // The limiter admits at most two reads plus one write, so workers need no task backlog.
        workers = boundedExecutor(MAX_LIVE_OPERATIONS, 0, daemonThreads(ProviderTransferDocumentIo::class)),
        // A close can block too. Keep cleanup on its own bounded pool sized to the live-operation
        // ceiling; its queue is finite and cannot grow with repeated user cancellations.
        closeScheduler = boundedExecutor(
            MAX_LIVE_OPERATIONS,
            MAX_LIVE_OPERATIONS,
            daemonThreads(DocumentIoRequest::class),
        ),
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
            val read = readAndClosePreservingTooLarge(
                openDocumentInput(context.contentResolver, uri, request),
                maxBytes,
            )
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
            val stream = FileInputStream(file)
            request.attach(stream)
            if (request.isCancelled()) throw InterruptedIOException()
            readAndClosePreservingTooLarge(stream, maxBytes)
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
     * force-closed at [WRITE_DEADLINE_MILLIS] and reported as a failure, so the caller never claims
     * a save it cannot confirm and the single-write gate that wraps this call is released as soon
     * as the worker really stopped.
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
            openDocumentOutput(context.contentResolver, uri, request).use { stream ->
                writeStreamBounded(stream, bytes)
            }
            true
        }
        return outcome is DocumentIoOutcome.Done && outcome.value
    }

    /**
     * Opens the picked document. Android's stream wrappers own the provider descriptor
     * (`ParcelFileDescriptor.AutoCloseInputStream` and friends), so closing the stream from the
     * close watchdog releases the descriptor and unblocks a `read` that is parked in the provider.
     */
    private fun openDocumentInput(
        resolver: ContentResolver,
        uri: Uri,
        request: DocumentIoRequest,
    ): InputStream {
        val stream = resolver.openInputStream(uri) ?: throw FileNotFoundException()
        request.attach(stream)
        if (request.isCancelled()) throw InterruptedIOException()
        return stream
    }

    private fun openDocumentOutput(
        resolver: ContentResolver,
        uri: Uri,
        request: DocumentIoRequest,
    ): OutputStream {
        val stream = resolver.openOutputStream(uri) ?: throw FileNotFoundException()
        request.attach(stream)
        // A provider may return from open only after our deadline. Do not start a late write.
        if (request.isCancelled()) throw InterruptedIOException()
        return stream
    }

    /** Named so a stalled document operation is identifiable in a thread dump or bug report. */
    private fun boundedExecutor(threads: Int, queueCapacity: Int, threadFactory: ThreadFactory): ExecutorService =
        ThreadPoolExecutor(
            threads,
            threads,
            0L,
            TimeUnit.MILLISECONDS,
            if (queueCapacity == 0) java.util.concurrent.SynchronousQueue() else ArrayBlockingQueue(queueCapacity),
            threadFactory,
            ThreadPoolExecutor.AbortPolicy(),
        )

    private fun daemonThreads(owner: KClass<*>): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, owner.java.simpleName).apply { isDaemon = true }
    }
}

/** Preserve the size refusal if close itself fails; successful reads still require a clean close. */
internal fun readAndClosePreservingTooLarge(stream: InputStream, maxBytes: Int): ImportRead {
    val result = readStreamBounded(stream, maxBytes)
    return try {
        stream.close()
        result
    } catch (error: Exception) {
        if (result is ImportRead.TooLarge) result else throw error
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
