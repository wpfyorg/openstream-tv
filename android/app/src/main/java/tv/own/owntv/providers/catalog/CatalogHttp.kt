package tv.own.owntv.providers.catalog

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource

/**
 * The one HTTP reader every catalogue source uses.
 *
 * The app's [OkHttpClient] is reused, but calls run on a derived client that refuses redirects (a
 * redirected request could replay provider headers against another origin) and reads at most the
 * caller's byte ceiling. Each read has a coroutine deadline that also covers time spent queued
 * inside OkHttp's dispatcher: OkHttp's own call timeout does not start until a queued call runs, so
 * [withTimeoutOrNull] is what actually bounds the wait before [enqueue][Call.enqueue]. Cancelling
 * the coroutine cancels the in-flight call, and both the response and every failure are reduced to
 * a fixed [IOException] message: no URL, request header, provider body or credential-bearing query
 * string ever reaches a log or the UI. Operational diagnostics keep only the safe HTTP status
 * integer and a fixed failure category.
 */
internal class CatalogHttp(
    client: OkHttpClient,
    /** Whole-read deadline, including time spent queued inside OkHttp's dispatcher. */
    private val timeoutMillis: Long = TimeUnit.SECONDS.toMillis(REQUEST_TIMEOUT_SECONDS),
) {

    private val http: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .build()

    suspend fun read(request: Request, maxBytes: Long = DEFAULT_MAX_BYTES): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val limit = maxBytes.coerceAtMost(Long.MAX_VALUE - 1L)
        val body = withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    call.enqueue(
                        object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                if (continuation.isActive) {
                                    logFailure(status = null, category = CATEGORY_IO)
                                    continuation.resumeWithException(IOException(READ_FAILED))
                                }
                            }

                            override fun onResponse(call: Call, response: Response) {
                                val result: Result<String> = try {
                                    Result.success(
                                        response.use { open ->
                                            if (!open.isSuccessful) {
                                                throw CatalogFailure(
                                                    message = "catalog request failed (HTTP ${open.code})",
                                                    status = open.code,
                                                    category = CATEGORY_HTTP,
                                                )
                                            }
                                            val declaredLength = open.body.contentLength()
                                            if (declaredLength > limit) {
                                                // Do not even ask for the source when the size is
                                                // known to exceed the ceiling.
                                                throw CatalogFailure(
                                                    message = RESPONSE_TOO_LARGE,
                                                    category = CATEGORY_TOO_LARGE,
                                                )
                                            }
                                            val contentType = open.body.contentType()
                                            val bounded = readBounded(open.body.source(), limit)
                                            // Let OkHttp's BOM-aware reader apply the declared charset,
                                            // so a bounded body still decodes exactly like
                                            // ResponseBody.string().
                                            bounded.asResponseBody(contentType, bounded.size).string()
                                        },
                                    )
                                } catch (e: CatalogFailure) {
                                    // Our own fixed status/oversize errors are safe. Re-wrap to drop
                                    // any suppressed close exception (which may carry a sensitive
                                    // message).
                                    Result.failure(
                                        CatalogFailure(
                                            message = e.message ?: READ_FAILED,
                                            status = e.status,
                                            category = e.category,
                                        ),
                                    )
                                } catch (_: IOException) {
                                    // A body read/close (or a transport failure) can carry a sensitive
                                    // URL or host in its message. Never forward it.
                                    Result.failure(
                                        CatalogFailure(READ_FAILED, category = CATEGORY_IO),
                                    )
                                } catch (_: RuntimeException) {
                                    // A broken transport/body must not leak its message or type
                                    // through the catalogue boundary.
                                    Result.failure(
                                        CatalogFailure(READ_FAILED, category = CATEGORY_UNEXPECTED),
                                    )
                                }
                                if (continuation.isActive) {
                                    result.fold(
                                        onSuccess = { continuation.resume(it) },
                                        onFailure = { failure ->
                                            val catalogFailure = failure as? CatalogFailure
                                            logFailure(
                                                status = catalogFailure?.status,
                                                category = catalogFailure?.category ?: CATEGORY_IO,
                                            )
                                            continuation.resumeWithException(failure)
                                        },
                                    )
                                }
                            }
                        },
                    )
                } catch (_: RuntimeException) {
                    // A refused enqueue (for example a shut-down dispatcher) is still one fixed
                    // failure at this boundary.
                    if (continuation.isActive) {
                        logFailure(status = null, category = CATEGORY_UNEXPECTED)
                        continuation.resumeWithException(IOException(READ_FAILED))
                    }
                }
            }
        }
        if (body == null) {
            // The coroutine deadline fired while the call was still queued or running. Cancelling
            // the coroutine already cancelled the call through invokeOnCancellation.
            logFailure(status = null, category = CATEGORY_TIMEOUT)
            throw IOException(READ_FAILED)
        }
        return body
    }

    private fun readBounded(source: BufferedSource, maxBytes: Long): Buffer {
        val buffer = Buffer()
        while (buffer.size <= maxBytes) {
            val remaining = maxBytes + 1L - buffer.size
            val read = source.read(buffer, minOf(remaining, READ_CHUNK_BYTES))
            if (read == -1L) break
        }
        if (buffer.size > maxBytes) {
            throw CatalogFailure(RESPONSE_TOO_LARGE, category = CATEGORY_TOO_LARGE)
        }
        return buffer
    }

    /**
     * A fixed, safe failure this class itself decided to report. Internal so the add-on transport
     * can read the safe HTTP status integer for an opaque authorization-denied classification —
     * never a message, header, URL or body from the source.
     */
    internal class CatalogFailure(
        message: String,
        val status: Int? = null,
        val category: String = CATEGORY_IO,
    ) : IOException(message)

    private companion object {
        val LOGGER: Logger = Logger.getLogger(CatalogHttp::class.java.name)

        const val REQUEST_TIMEOUT_SECONDS = 20L
        const val DEFAULT_MAX_BYTES = 4L * 1024L * 1024L
        const val READ_CHUNK_BYTES = 8L * 1024L
        const val READ_FAILED = "catalog request failed"
        const val RESPONSE_TOO_LARGE = "catalog response too large"
        const val NO_STATUS = -1

        const val CATEGORY_HTTP = "http"
        const val CATEGORY_TIMEOUT = "timeout"
        const val CATEGORY_IO = "io"
        const val CATEGORY_TOO_LARGE = "too_large"
        const val CATEGORY_UNEXPECTED = "unexpected"

        /**
         * Operational diagnostics retain only the safe status integer and a fixed failure
         * category — never the exception, request URL/headers, provider body or credentials.
         */
        fun logFailure(status: Int?, category: String) {
            LOGGER.log(
                Level.WARNING,
                "catalog read failed: status={0} category={1}",
                arrayOf<Any>(status ?: NO_STATUS, category),
            )
        }
    }
}
