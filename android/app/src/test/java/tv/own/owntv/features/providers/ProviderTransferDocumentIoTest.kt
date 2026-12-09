package tv.own.owntv.features.providers

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline fixtures for the document IO boundary. A document provider is simulated by a stream that
 * parks in `read`/`write` and only leaves when its descriptor is closed (or when the test releases
 * it), so no Android framework, no provider, and no device is involved.
 */
class ProviderTransferDocumentIoTest {

    @Test
    fun `a stalled document read is answered at the deadline and its descriptor is closed`() {
        val limiter = DocumentIoLimiter()
        val stream = StallingInputStream()
        val runner = runner(limiter, stream.readStarted)
        val request = runner.request()
        withIoCaller(runner, stream::release, call = {
            runner.run(DocumentIoKind.READ, request, DEADLINE, GRACE) { readAttached(stream, request, 1_024) }
        }) { outcome ->
            assertEquals(DocumentIoOutcome.TimedOut, outcome)
            assertTrue("the provider descriptor must be closed", awaitTrue { stream.closeCalls.get() >= 1 })
            assertTrue(request.isCancelled())
            assertTrue("the permit follows the worker", awaitTrue { limiter.live(DocumentIoKind.READ) == 0 })
        }
    }

    @Test
    fun `a provider that ignores the descriptor close keeps its read permit`() {
        // A single-permit limiter shows the accounting: the stalled worker is the only allowed read.
        val limiter = DocumentIoLimiter(maxLiveReads = 1)
        // close() is a no-op for this provider: only the test can release the worker.
        val stream = StallingInputStream(closeUnblocks = false)
        val runner = runner(limiter, stream.readStarted)
        val request = runner.request()
        withIoCaller(runner, stream::release, call = {
            runner.run(DocumentIoKind.READ, request, DEADLINE, GRACE) { readAttached(stream, request, 1_024) }
        }) { outcome ->
            assertEquals(DocumentIoOutcome.TimedOut, outcome)
            assertTrue(awaitTrue { stream.closeCalls.get() >= 1 })
            // No early release: the stalled worker still owns the provider, so a second read is
            // refused instead of accumulating threads and open streams.
            assertEquals(1, limiter.live(DocumentIoKind.READ))
            assertFalse(limiter.tryAcquire(DocumentIoKind.READ))

            stream.release()
            assertTrue(awaitTrue { limiter.live(DocumentIoKind.READ) == 0 })
            assertTrue(limiter.tryAcquire(DocumentIoKind.READ))
            limiter.release(DocumentIoKind.READ)
        }
    }

    @Test
    fun `cancelling a request closes the descriptor before the deadline`() {
        val limiter = DocumentIoLimiter()
        val runner = runner(limiter)
        val stream = StallingInputStream()
        val request = runner.request()
        val result = CompletableFuture<DocumentIoOutcome<ImportRead>>()
        try {
            val worker = thread(name = "stalled-document-read") {
                result.complete(
                    runner.run(DocumentIoKind.READ, request, LONG_DEADLINE, GRACE) {
                        request.attach(stream)
                        readStreamBounded(stream, 1_024)
                    },
                )
            }
            assertTrue(stream.readStarted.await(3, TimeUnit.SECONDS))

            val startedAt = System.nanoTime()
            request.cancel()

            assertTrue(awaitTrue { stream.closeCalls.get() >= 1 })
            assertEquals(DocumentIoOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("cancellation must not wait for the deadline: ${elapsedMillis}ms", elapsedMillis < 3_000)
            worker.join(5_000)
            assertFalse(worker.isAlive)
        } finally {
            stream.release()
            runner.shutdown()
        }
    }

    @Test
    fun `descriptor cleanup for separate requests can proceed concurrently`() {
        val limiter = DocumentIoLimiter()
        val runner = runner(limiter)
        val started = AtomicInteger(0)
        val release = CountDownLatch(1)
        val allStarted = CountDownLatch(3)
        val requests = List(3) { runner.request() }
        try {
            requests.forEach { request ->
                request.attach(java.io.Closeable {
                    started.incrementAndGet()
                    allStarted.countDown()
                    release.await()
                })
            }
            val caller = thread(name = "cancel-document-requests") { requests.forEach { it.cancel() } }
            assertTrue("independent descriptor closes must not serialize", allStarted.await(2, TimeUnit.SECONDS))
            assertEquals(3, started.get())
            release.countDown()
            caller.join(2_000)
            assertFalse(caller.isAlive)
        } finally {
            release.countDown()
            runner.shutdown()
        }
    }

    @Test
    fun `a rejected asynchronous close never runs on the cancelling caller`() {
        val closedExecutor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1), daemonThreads("rejected-close-test"),
        ).apply { shutdownNow() }
        val request = DocumentIoRequest(closedExecutor)
        val closed = AtomicInteger(0)
        assertTrue(request.attach(java.io.Closeable { closed.incrementAndGet() }))
        request.cancel()
        assertTrue(request.isCancelled())
        assertEquals(0, closed.get())
        assertTrue(request.cleanupFailure is java.util.concurrent.RejectedExecutionException)
    }

    @Test
    fun `a watchdog close holds the permit after the worker returns`() {
        val limiter = DocumentIoLimiter(maxLiveReads = 1)
        val runner = runner(limiter)
        val request = runner.request()
        val opened = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val result = CompletableFuture<DocumentIoOutcome<Unit>>()
        val caller = thread(name = "watchdog-test") {
            result.complete(runner.run(DocumentIoKind.READ, request, LONG_DEADLINE, GRACE) {
                assertTrue(request.attach(java.io.Closeable {
                    closing.countDown()
                    releaseClose.await()
                }))
                opened.countDown()
                releaseIo.await()
            })
        }
        try {
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            request.cancel()
            assertTrue(closing.await(3, TimeUnit.SECONDS))
            releaseIo.countDown()
            assertEquals(DocumentIoOutcome.Cancelled, result.get(3, TimeUnit.SECONDS))
            assertFalse(limiter.tryAcquire(DocumentIoKind.READ))
            releaseClose.countDown()
            assertTrue(awaitTrue { limiter.live(DocumentIoKind.READ) == 0 })
        } finally {
            releaseIo.countDown()
            releaseClose.countDown()
            runner.shutdown()
            caller.join(3_000)
        }
    }

    @Test
    fun `an open that completes after cancellation skips reading and closes on its worker`() {
        val limiter = DocumentIoLimiter(maxLiveReads = 1)
        val runner = runner(limiter)
        val request = runner.request()
        val openedLate = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val result = CompletableFuture<DocumentIoOutcome<ImportRead>>()
        val started = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val caller = thread(name = "late-open-test") {
            result.complete(runner.run(DocumentIoKind.READ, request, LONG_DEADLINE, GRACE) {
                started.countDown()
                openedLate.await()
                val stream = object : InputStream() {
                    override fun read(): Int {
                        reads.incrementAndGet()
                        return -1
                    }
                    override fun close() {
                        closing.countDown()
                        releaseClose.await()
                    }
                }
                readAttached(stream, request, 1_024)
            })
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            request.cancel()
            openedLate.countDown()
            assertTrue(closing.await(3, TimeUnit.SECONDS))
            assertFalse(limiter.tryAcquire(DocumentIoKind.READ))
            releaseClose.countDown()
            assertEquals(DocumentIoOutcome.Cancelled, result.get(3, TimeUnit.SECONDS))
            assertTrue(awaitTrue { limiter.live(DocumentIoKind.READ) == 0 })
            assertEquals(0, reads.get())
        } finally {
            openedLate.countDown()
            releaseClose.countDown()
            runner.shutdown()
            caller.join(3_000)
        }
    }

    @Test
    fun `an admitted write can wait for the executor to finish its previous task`() {
        val workers = boundedDocumentExecutor(3, daemonThreads("busy-workers-test"))
        val closes = boundedDocumentExecutor(3, daemonThreads("busy-workers-close-test"))
        val runner = DocumentIoRunner(workers, closes)
        val unavailable = CountDownLatch(3)
        val returnWorkers = CountDownLatch(1)
        val newWrite = CompletableFuture<DocumentIoOutcome<Boolean>>()
        val caller = thread(start = false, name = "queued-write-test") {
            newWrite.complete(runner.run(DocumentIoKind.WRITE, runner.request(), LONG_DEADLINE, GRACE) { true })
        }
        try {
            // Workers are not yet accepting tasks, although the operation permit is free.
            repeat(3) {
                workers.execute {
                    unavailable.countDown()
                    returnWorkers.await()
                }
            }
            assertTrue(unavailable.await(3, TimeUnit.SECONDS))
            caller.start()
            assertTrue(awaitTrue { workers.queue.size == 1 })
            assertEquals(1, runner.limiter.live(DocumentIoKind.WRITE))
            assertFalse(runner.limiter.tryAcquire(DocumentIoKind.WRITE))
            returnWorkers.countDown()
            assertEquals(DocumentIoOutcome.Done(true), newWrite.get(3, TimeUnit.SECONDS))
        } finally {
            returnWorkers.countDown()
            runner.shutdown()
            caller.join(3_000)
        }
    }

    @Test
    fun `a stream that keeps delivering past the cap is rejected, not buffered`() {
        val endless = object : InputStream() {
            override fun read(): Int = 7
            override fun read(destination: ByteArray, offset: Int, length: Int): Int {
                destination.fill(7, offset, offset + length)
                return length
            }
        }

        assertEquals(ImportRead.TooLarge, readStreamBounded(endless, 1_024))
    }

    @Test
    fun `too large survives a throwing close while successful read requires clean close`() {
        val oversized = object : InputStream() {
            override fun read(): Int = -1
            override fun read(destination: ByteArray, offset: Int, length: Int): Int {
                destination[offset] = 1
                destination[offset + 1] = 2
                return 2
            }
            override fun close() { throw IOException("close failed") }
        }
        assertEquals(ImportRead.TooLarge, readAndClosePreservingTooLarge(oversized, 1))

        val exact = object : InputStream() {
            private var delivered = false
            override fun read(): Int = -1
            override fun read(destination: ByteArray, offset: Int, length: Int): Int {
                if (delivered) return -1
                delivered = true
                destination[offset] = 1
                return 1
            }
            override fun close() { throw IOException("close failed") }
        }
        try {
            readAndClosePreservingTooLarge(exact, 1)
            throw AssertionError("successful read must fail if descriptor close fails")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun `a stream that ends at the cap is accepted`() {
        val exact = ByteArray(64) { it.toByte() }
        val read = readStreamBounded(exact.inputStream(), exact.size)
        assertTrue(read is ImportRead.Bytes)
        assertEquals(exact.size, (read as ImportRead.Bytes).bytes.size)
    }

    @Test
    fun `a stalled destination write is reported as a failure and frees the write permit`() {
        val limiter = DocumentIoLimiter()
        val sink = StallingOutputStream()
        val runner = runner(limiter, sink.writeStarted)
        val request = runner.request()
        withIoCaller(runner, sink::release, call = {
            runner.run(DocumentIoKind.WRITE, request, DEADLINE, GRACE) {
                request.attach(sink)
                writeStreamBounded(sink, ByteArray(8))
                true
            }
        }) { outcome ->
            // A destination that never returns is never reported as saved.
            assertEquals(DocumentIoOutcome.TimedOut, outcome)
            assertTrue(awaitTrue { sink.closeCalls.get() >= 1 })
            assertTrue(awaitTrue { limiter.live(DocumentIoKind.WRITE) == 0 })

            // The next export to a healthy destination is accepted again.
            assertEquals(
                DocumentIoOutcome.Done(true),
                runner.run(DocumentIoKind.WRITE, runner.request(), LONG_DEADLINE, GRACE) {
                    writeStreamBounded(ByteArrayOutputStream(), ByteArray(8))
                    true
                },
            )
        }
    }

    @Test
    fun `only one write may be live and the read ceiling is released by its worker`() {
        val limiter = DocumentIoLimiter(maxLiveReads = 2)

        assertTrue(limiter.tryAcquire(DocumentIoKind.WRITE))
        assertFalse("a second destination write must be refused", limiter.tryAcquire(DocumentIoKind.WRITE))
        limiter.release(DocumentIoKind.WRITE)
        assertTrue(limiter.tryAcquire(DocumentIoKind.WRITE))
        limiter.release(DocumentIoKind.WRITE)

        assertTrue(limiter.tryAcquire(DocumentIoKind.READ))
        assertTrue(limiter.tryAcquire(DocumentIoKind.READ))
        assertFalse("the read ceiling must be bounded", limiter.tryAcquire(DocumentIoKind.READ))
        assertEquals(2, limiter.live(DocumentIoKind.READ))
        limiter.release(DocumentIoKind.READ)
        assertTrue(limiter.tryAcquire(DocumentIoKind.READ))
        limiter.release(DocumentIoKind.READ)
        limiter.release(DocumentIoKind.READ)
    }

    @Test
    fun `the export gate stays closed until a stalled write worker really stops`() {
        val limiter = DocumentIoLimiter()
        val sink = StallingOutputStream(closeUnblocks = false)
        val runner = runner(limiter, sink.writeStarted)
        val request = runner.request()
        ExportWriteGate.finish()
        try {
            assertTrue(ExportWriteGate.tryStart(limiter))
            withIoCaller(runner, sink::release, call = {
                runner.run(DocumentIoKind.WRITE, request, DEADLINE, GRACE) {
                    request.attach(sink)
                    writeStreamBounded(sink, ByteArray(8))
                    true
                }
            }) { outcome ->
                assertEquals(DocumentIoOutcome.TimedOut, outcome)
                assertEquals(1, limiter.live(DocumentIoKind.WRITE))
                // Simulate foreground job completion while its real bounded worker is still stalled.
                ExportWriteGate.finish()
                assertTrue(ExportWriteGate.isInFlight(limiter))
                assertFalse(ExportWriteGate.tryStart(limiter))
            }
            assertTrue(awaitTrue { limiter.live(DocumentIoKind.WRITE) == 0 })
        } finally {
            ExportWriteGate.finish()
            runner.shutdown()
        }
        assertFalse(ExportWriteGate.isInFlight(limiter))
    }

    private fun <T> withIoCaller(
        runner: DocumentIoRunner,
        release: () -> Unit,
        call: () -> T,
        verify: (T) -> Unit,
    ) {
        val result = FutureTask { call() }
        val caller = thread(isDaemon = true, name = "bounded-document-test-caller") { result.run() }
        try {
            verify(result.get(7, TimeUnit.SECONDS))
        } finally {
            release()
            runner.shutdown()
            caller.join(3_000)
            assertFalse("document caller must stop after fixture teardown", caller.isAlive)
        }
    }

    // Hold the return from execute until the fake provider is in its blocking call. The runner's
    // real timeout then tests the I/O boundary, regardless of how long worker scheduling took.
    private fun runner(limiter: DocumentIoLimiter, started: CountDownLatch? = null): DocumentIoRunner = DocumentIoRunner(
        workers = object : ThreadPoolExecutor(
            3, 3, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(3), daemonThreads("document-io-test"),
        ) {
            override fun execute(command: Runnable) {
                super.execute(command)
                if (started != null) assertTrue("fixture worker never entered I/O", started.await(5, TimeUnit.SECONDS))
            }
        },
        closeScheduler = ThreadPoolExecutor(
            3, 3, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(3),
            daemonThreads("document-close-test"), ThreadPoolExecutor.AbortPolicy(),
        ),
        limiter = limiter,
    )

    private fun daemonThreads(name: String): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }

    private fun awaitTrue(timeoutMillis: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private companion object {
        const val DEADLINE = 100L
        const val GRACE = 300L
        const val LONG_DEADLINE = 30_000L
    }
}

/**
 * A document provider input that never returns from `read` on its own. Closing the descriptor is
 * what unblocks it; a provider that ignores that close is simulated with `closeUnblocks = false`,
 * where only [release] (or the runner's shutdown interrupt) lets the worker leave.
 */
private class StallingInputStream(private val closeUnblocks: Boolean = true) : InputStream() {

    private val closed = CountDownLatch(1)
    private val released = CountDownLatch(1)

    val closeCalls = AtomicInteger(0)
    val readStarted = CountDownLatch(1)

    override fun read(): Int = throw IOException("single byte reads are not used")

    override fun read(destination: ByteArray, offset: Int, length: Int): Int {
        readStarted.countDown()
        while (true) {
            if (closeUnblocks && closed.await(5, TimeUnit.MILLISECONDS)) break
            if (released.await(5, TimeUnit.MILLISECONDS)) break
        }
        throw IOException("document provider closed while reading")
    }

    override fun close() {
        closeCalls.incrementAndGet()
        closed.countDown()
    }

    fun release() {
        released.countDown()
    }
}

/** The same stalled provider on the save side: `write` does not return until it is closed. */
private class StallingOutputStream(private val closeUnblocks: Boolean = true) : OutputStream() {

    private val closed = CountDownLatch(1)
    private val released = CountDownLatch(1)

    val closeCalls = AtomicInteger(0)
    val writeStarted = CountDownLatch(1)

    override fun write(byte: Int) = throw IOException("single byte writes are not used")

    override fun write(source: ByteArray, offset: Int, length: Int) {
        writeStarted.countDown()
        while (true) {
            if (closeUnblocks && closed.await(5, TimeUnit.MILLISECONDS)) break
            if (released.await(5, TimeUnit.MILLISECONDS)) break
        }
        throw IOException("document destination closed while writing")
    }

    override fun close() {
        closeCalls.incrementAndGet()
        closed.countDown()
    }

    fun release() {
        released.countDown()
    }
}
