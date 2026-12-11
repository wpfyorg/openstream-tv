package tv.own.owntv.providers.iptvorg

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer

/** Shared transport for the fixed public documents. Production uses a clean client. */
internal class IptvOrgPublicDocument(client: OkHttpClient) {
    private val http = client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(30_000L, TimeUnit.MILLISECONDS)
        .build()

    suspend fun <T> read(
        url: HttpUrl,
        maxBytes: Long,
        failureMessage: String,
        parse: (BufferedSource) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).get().build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(IOException(failureMessage))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    Result.success(response.use {
                        val type = it.body.contentType()?.toString().orEmpty()
                        if (!it.isSuccessful || type.startsWith("text/html", ignoreCase = true)) {
                            throw IOException(failureMessage)
                        }
                        parse(BoundedSource(it.body.source(), maxBytes).buffer())
                    })
                } catch (_: Exception) {
                    Result.failure(IOException(failureMessage))
                }
                result.onSuccess { continuation.resume(it) }
                result.onFailure { continuation.resumeWithException(it) }
            }
        })
    }

    /** Counts uncompressed bytes even when the response has no Content-Length. */
    private class BoundedSource(delegate: Source, private val maxBytes: Long) : ForwardingSource(delegate) {
        private var total = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0L) {
                total += read
                if (total > maxBytes) throw IOException("iptv-org document exceeds byte limit")
            }
            return read
        }
    }
}
