package tv.own.owntv.providers.transfer

import java.util.concurrent.atomic.AtomicLong

/**
 * A monotonically increasing token for a preview/file request. A response is published only while
 * its token is still current; choosing another file, clearing the preview, switching mode or
 * leaving the workflow invalidates older replies deterministically.
 */
class TransferGeneration {
    private val value = AtomicLong(0)

    fun begin(): Long = value.incrementAndGet()

    fun current(): Long = value.get()

    fun invalidate() {
        value.incrementAndGet()
    }

    fun isCurrent(token: Long): Boolean = token == value.get()
}
