package me.lsong.media.http

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Bounded, cancellable HTTP transport shared by the protocol clients. */
class MediaHttpClient(
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build(),
    private val maxResponseBytes: Long = 8_000_000,
) {
    suspend fun getText(endpoint: MediaEndpoint): String =
        readBody(endpoint) { it.reader(Charsets.UTF_8).readText().removePrefix("\uFEFF") }

    /** Consume the decoded body on the HTTP worker. The stream is valid only within [consume]. */
    suspend fun <T> readBody(endpoint: MediaEndpoint, consume: (InputStream) -> T): T = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(endpoint.uri).apply {
            // Handle encoding here so both the wire bytes and the decoded bytes are bounded.
            header("Accept-Encoding","gzip")
            endpoint.headers.forEach { (key,value) -> header(key,value) }
        }.build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        val body = it.body ?: throw IOException("Empty response body")
                        if (body.contentLength() > maxResponseBytes) throw IOException("Response exceeds size limit")
                        val checkActive = { continuation.context.ensureActive() }
                        val wire = BoundedInput(body.byteStream(),maxResponseBytes,checkActive)
                        val content = if (it.header("Content-Encoding").equals("gzip", ignoreCase = true))
                            BoundedInput(GZIPInputStream(wire),maxResponseBytes,checkActive) else wire
                        val input = BufferedInputStream(content)
                        input.mark(2)
                        val gzip = input.read() == 0x1f && input.read() == 0x8b
                        input.reset()
                        val decoded = if (gzip) BoundedInput(GZIPInputStream(input),maxResponseBytes,checkActive) else input
                        decoded.use(consume)
                    }
                    continuation.resume(result)
                } catch (error: Exception) { continuation.resumeWithException(error) }
            }
        })
    }

    private class BoundedInput(
        input: InputStream, private var remaining: Long, private val checkActive: () -> Unit,
    ) : FilterInputStream(input) {
        override fun read(): Int {
            checkActive()
            return super.read().also { if (it >= 0) consume(1) }
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            checkActive()
            if (length == 0) return 0
            return super.read(bytes,offset,minOf(length.toLong(),remaining.coerceAtMost(Int.MAX_VALUE - 1L) + 1).toInt())
                .also { if (it > 0) consume(it) }
        }

        override fun skip(count: Long): Long = super.skip(minOf(count, remaining)).also { remaining -= it }

        private fun consume(count: Int) {
            remaining -= count
            if (remaining < 0) throw IOException("Response exceeds size limit")
        }
    }
}
