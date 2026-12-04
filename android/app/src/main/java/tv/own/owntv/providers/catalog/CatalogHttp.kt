package tv.own.owntv.providers.catalog

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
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
 * redirected request could replay provider headers against another origin), bounds the whole call
 * to [REQUEST_TIMEOUT_SECONDS] and reads at most the caller's byte ceiling. Cancelling the coroutine
 * cancels the in-flight call, and both the response and every failure are reduced to a fixed
 * [IOException] message: no URL, request header, provider body or credential-bearing query string
 * ever reaches a log or the UI.
 */
internal class CatalogHttp(client: OkHttpClient) {

    private val http: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    suspend fun read(request: Request, maxBytes: Long = DEFAULT_MAX_BYTES): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val limit = maxBytes.coerceAtMost(Long.MAX_VALUE - 1L)
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException(READ_FAILED))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result: Result<String> = try {
                            Result.success(
                                response.use { open ->
                                    if (!open.isSuccessful) {
                                        throw CatalogFailure(
                                            "catalog request failed (HTTP ${open.code})",
                                        )
                                    }
                                    val declaredLength = open.body.contentLength()
                                    if (declaredLength > limit) {
                                        // Do not even ask for the source when the size is known to
                                        // exceed the ceiling.
                                        throw CatalogFailure(RESPONSE_TOO_LARGE)
                                    }
                                    val contentType = open.body.contentType()
                                    val bounded = readBounded(open.body.source(), limit)
                                    // Let OkHttp's BOM-aware reader apply the declared charset, so a
                                    // bounded body still decodes exactly like ResponseBody.string().
                                    bounded.asResponseBody(contentType, bounded.size).string()
                                },
                            )
                        } catch (e: CatalogFailure) {
                            // Our own fixed status/oversize errors are safe. Re-wrap to drop any
                            // suppressed close exception (which may carry a sensitive message).
                            Result.failure(CatalogFailure(e.message ?: READ_FAILED))
                        } catch (_: IOException) {
                            // A body read/close (or a transport failure) can carry a sensitive URL or
                            // host in its message. Never forward it.
                            Result.failure(IOException(READ_FAILED))
                        } catch (_: RuntimeException) {
                            // A broken transport/body must not leak its message or type through the
                            // catalogue boundary.
                            Result.failure(IOException(READ_FAILED))
                        }
                        if (continuation.isActive) {
                            result.fold(
                                onSuccess = { continuation.resume(it) },
                                onFailure = { continuation.resumeWithException(it) },
                            )
                        }
                    }
                },
            )
        }
    }

    private fun readBounded(source: BufferedSource, maxBytes: Long): Buffer {
        val buffer = Buffer()
        while (buffer.size <= maxBytes) {
            val remaining = maxBytes + 1L - buffer.size
            val read = source.read(buffer, minOf(remaining, READ_CHUNK_BYTES))
            if (read == -1L) break
        }
        if (buffer.size > maxBytes) {
            throw CatalogFailure(RESPONSE_TOO_LARGE)
        }
        return buffer
    }

    /** A fixed, safe failure this class itself decided to report. */
    private class CatalogFailure(message: String) : IOException(message)

    private companion object {
        const val REQUEST_TIMEOUT_SECONDS = 20L
        const val DEFAULT_MAX_BYTES = 4L * 1024L * 1024L
        const val READ_CHUNK_BYTES = 8L * 1024L
        const val READ_FAILED = "catalog request failed"
        const val RESPONSE_TOO_LARGE = "catalog response too large"
    }
}
