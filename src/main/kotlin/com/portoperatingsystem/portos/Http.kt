package com.portoperatingsystem.portos

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The OkHttpClient used when none is injected. */
internal val defaultOkHttpClient: OkHttpClient by lazy { OkHttpClient() }

/** A fully read response: status, headers and body bytes. */
internal class RawResponse(val status: Int, val headers: Headers, val body: ByteArray) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

/** Thrown by [sendRequest] when the call timeout fires. */
internal class CallTimeoutException(cause: IOException) : IOException("timeout", cause)

/**
 * Sends a request and reads the whole response, suspending (never blocking the caller) and cancelling
 * the call when the coroutine is cancelled. [timeoutMillis] bounds the whole call (0 = none).
 */
internal suspend fun OkHttpClient.sendRequest(request: Request, timeoutMillis: Long): RawResponse {
    val call = newCall(request)
    call.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val err = if (e is InterruptedIOException) CallTimeoutException(e) else e
                cont.resumeWithException(err)
            }

            override fun onResponse(call: Call, response: Response) {
                val raw = try {
                    response.use { RawResponse(it.code, it.headers, it.body?.bytes() ?: ByteArray(0)) }
                } catch (e: IOException) {
                    cont.resumeWithException(if (e is InterruptedIOException) CallTimeoutException(e) else e)
                    return
                }
                cont.resume(raw)
            }
        })
    }
}
