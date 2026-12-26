package nl.pdsync.app.proton

import kotlinx.coroutines.suspendCancellableCoroutine
import me.proton.drive.sdk.SdkHttpClient
import me.proton.drive.sdk.SdkHttpClientException
import me.proton.drive.sdk.SdkHttpRequest
import me.proton.drive.sdk.SdkHttpRequestType
import me.proton.drive.sdk.SdkHttpResponse
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Carries the SDK's requests. The SDK retries 429 and 5xx itself; only the 401 is handled here. */
class SdkHttp(private val api: ProtonApi, private val sessions: SessionStore) : SdkHttpClient {

    override suspend fun execute(request: SdkHttpRequest): SdkHttpResponse {
        val streamed = request.type == SdkHttpRequestType.STORAGE_UPLOAD
        val buffered: ByteArray? = if (streamed) null else request.body?.readBytes()
        val session = sessions.load() ?: throw NotLoggedInException()
        var response = send(request, session, buffered)
        if (response.code == 401 && api.refresh(session) && !(streamed && request.body != null)) {
            response.close()
            response = send(request, sessions.load() ?: throw NotLoggedInException(), buffered)
        }
        return SdkHttpResponse(
            response.code,
            response.headers.names().associateWith { response.headers.values(it) },
            response.body?.byteStream(),
        )
    }

    private suspend fun send(request: SdkHttpRequest, session: Session, buffered: ByteArray?): Response {
        val url = request.url.toHttpUrl()
        val body: RequestBody? = when {
            buffered != null -> buffered.toRequestBody()
            request.body != null -> OneShotBody(request.body!!, request.contentLength)
            request.method.equals("GET", true) -> null
            else -> ByteArray(0).toRequestBody()
        }
        val builder = Request.Builder().url(url).method(request.method.uppercase(), body)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        with(api) { builder.authorize(url, session) }
        val call = api.http.newCall(builder.build())
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) =
                        continuation.resume(response) { _, value, _ -> value.close() }

                    override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
                })
            }
        } catch (e: SocketTimeoutException) {
            throw SdkHttpClientException.Timeout(e)
        } catch (e: IOException) {
            throw SdkHttpClientException.Connection(e)
        }
    }

    private class OneShotBody(private val stream: InputStream, private val length: Long) : RequestBody() {
        override fun contentType() = null
        override fun contentLength() = length
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            sink.writeAll(stream.source())
        }
    }
}
