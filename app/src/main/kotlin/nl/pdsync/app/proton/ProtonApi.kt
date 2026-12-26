package nl.pdsync.app.proton

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import nl.pdsync.app.BuildConfig
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException

const val BASE_URL = "https://drive-api.proton.me/"

// An honest identification, as the SDK's usage guidelines require for third-party apps.
val APP_VERSION = "external-drive-pdsync@${BuildConfig.VERSION_NAME}-alpha"

/**
 * Public keys Proton's servers may present, as published in Proton's own Android library
 * (protoncore_android, network/data Constants.DEFAULT_SPKI_PINS): the current one and two backups. If Proton
 * moves to other keys, every call fails until these are updated.
 */
val PROTON_PINS: CertificatePinner = CertificatePinner.Builder().add(
    "**.proton.me",
    "sha256/CT56BhOTmj5ZIPgb/xD5mH8rY3BLo/MlhP7oPyJUEDo=",
    "sha256/35Dx28/uzN3LeltkCBQ8RHK0tlNSa2kCpCRGNp34Gxc=",
    "sha256/qYIukVc63DEITct8sFT7ebIq5qsWmuscaIKeJx+5J5A=",
).build()

class ApiException(val status: Int, message: String) : IOException(message)

class NotLoggedInException : IOException("Not logged in")

/** Adds the session headers and refreshes the access token, one refresh at a time. */
class ProtonApi(private val sessions: SessionStore) {
    /** Set when a connection was refused over the certificate keys; the sync clears and reads it. */
    @Volatile
    var pinRefused = false

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .certificatePinner(PROTON_PINS)
        .eventListener(object : EventListener() {
            override fun callFailed(call: Call, ioe: IOException) {
                if (ioe is SSLPeerUnverifiedException && ioe.message.orEmpty().startsWith("Certificate pinning")) {
                    pinRefused = true
                }
            }
        })
        .build()
    private val refreshLock = Mutex()

    /** Session headers only go to Proton's own hosts, over TLS. */
    fun Request.Builder.authorize(url: HttpUrl, session: Session?): Request.Builder {
        require(url.isHttps && url.host.endsWith(".proton.me")) { "Refusing to call ${url.host}" }
        header("x-pm-appversion", APP_VERSION)
        if (session != null) {
            header("x-pm-uid", session.uid)
            header("Authorization", "Bearer ${session.accessToken}")
        }
        return this
    }

    /** Returns true when a newer access token than [rejected] is available. */
    suspend fun refresh(rejected: Session): Boolean = refreshLock.withLock {
        val current = sessions.load() ?: return false
        if (current.accessToken != rejected.accessToken) return true
        val body = buildJsonObject {
            put("ResponseType", "token")
            put("GrantType", "refresh_token")
            put("RefreshToken", current.refreshToken)
        }
        withContext(Dispatchers.IO) {
            val url = "${BASE_URL}auth/v4/refresh"
            val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON))
            val built = request.build()
            http.newCall(request.authorize(built.url, current).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    // Only a definite rejection ends the session; a busy or broken server does not.
                    if (response.code in listOf(400, 401, 422)) sessions.clear()
                    return@withContext false
                }
                val data = Json.parseToJsonElement(response.body!!.string()).jsonObject
                sessions.save(
                    current.copy(
                        accessToken = data.getValue("AccessToken").jsonPrimitive.content,
                        refreshToken = data["RefreshToken"]?.jsonPrimitive?.content ?: current.refreshToken,
                    ),
                )
                true
            }
        }
    }

    /** Ends the session at Proton. False when that could not be confirmed. */
    suspend fun revoke(): Boolean = withContext(Dispatchers.IO) {
        try {
            var refreshed = false
            while (true) {
                val session = sessions.load() ?: break // Proton already refused to renew it
                val url = Request.Builder().url("${BASE_URL}auth/v4").build().url
                val code = http.newCall(Request.Builder().url(url).delete().authorize(url, session).build())
                    .execute().use { it.code }
                if (code == 401 && !refreshed && refresh(session)) {
                    refreshed = true
                    continue
                }
                return@withContext code in 200..299 || sessions.load() == null
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    /** JSON call to an account endpoint. [session] null means: without authentication. */
    suspend fun get(path: String, authenticated: Boolean = true, query: Map<String, String> = emptyMap()): JsonObject {
        var refreshed = false
        var retried = false
        while (true) {
            val session = if (authenticated) sessions.load() ?: throw NotLoggedInException() else null
            val built = Request.Builder().url(BASE_URL + path).build()
            val url = built.url.newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
            val response: Response = withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url(url).authorize(url, session).build()).execute()
            }
            response.use {
                if (it.isSuccessful) {
                    return withContext(Dispatchers.IO) { Json.parseToJsonElement(it.body!!.string()).jsonObject }
                }
                when {
                    it.code == 401 && session != null && !refreshed && refresh(session) -> refreshed = true
                    it.code == 429 && !retried -> {
                        retried = true
                        delay((it.header("retry-after")?.toLongOrNull() ?: 10) * 1000)
                    }
                    else -> throw ApiException(it.code, "HTTP ${it.code} on $path")
                }
            }
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
