package com.playtranslate.jiten

import com.playtranslate.net.PtHttp
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The raw answer from one Jiten request; [body] is text, never logged. */
data class JitenHttpResponse(val code: Int, val body: String)

/** The seam [JitenClient] uses to reach the network, so tests can record
 *  calls and reply without sockets. */
interface JitenTransport {
    suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): JitenHttpResponse
}

/** A non-2xx answer from Jiten. The message carries the status code only:
 *  the response body can echo the API key or account data, so it is never
 *  copied into the exception. */
class JitenApiException(val statusCode: Int, message: String) : Exception(message)

/** OkHttp-backed [JitenTransport]. Redirects are off so the `X-Api-Key`
 *  header can never be forwarded to another host, and the shared client
 *  enforces the app's https-only policy ([PtHttp.clientBuilder]). */
class OkHttpJitenTransport(
    private val client: OkHttpClient = sharedClient,
) : JitenTransport {

    override suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): JitenHttpResponse = suspendCancellableCoroutine { cont ->
        val builder = Request.Builder().url(url)
        for ((name, value) in headers) {
            if (name.isNotBlank() && value.isNotBlank()) builder.header(name, value)
        }
        val requestBody = body?.toRequestBody(JSON)
        when (method.uppercase()) {
            "POST" -> builder.post(requestBody ?: ByteArray(0).toRequestBody(JSON))
            else -> builder.get()
        }
        val call = client.newCall(builder.build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    try {
                        val text = resp.body.string()
                        if (cont.isActive) cont.resume(JitenHttpResponse(resp.code, text))
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            }
        })
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        val sharedClient: OkHttpClient = PtHttp.clientBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
