package nl.pdsync.app.proton

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sign-in through the browser, as the Proton Drive CLI does it: the password is typed on account.proton.me only,
 * and this app receives a forked session plus the key password, encrypted with a key from the URL fragment.
 */
class WebLogin(private val api: ProtonApi, private val sessions: SessionStore) {

    suspend fun login(openBrowser: (String) -> Unit) {
        val init = api.get("auth/v4/sessions/forks", authenticated = false)
        val selector = init.getValue("Selector").jsonPrimitive.content
        val userCode = init.getValue("UserCode").jsonPrimitive.content

        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val payload = "0:$userCode:${Base64.getEncoder().encodeToString(key)}:$CLIENT_ID"
        openBrowser(
            "https://account.proton.me/desktop/login?app=drive&pv=3#payload=" +
                URLEncoder.encode(payload, "UTF-8").replace("+", "%20"),
        )

        withTimeout(10 * 60 * 1000L) {
            while (true) {
                delay(5000)
                val response = try {
                    api.get("auth/v4/sessions/forks/$selector", authenticated = false)
                } catch (e: ApiException) {
                    if (e.status == 422) continue else throw e // 422: not signed in yet
                } catch (e: java.io.IOException) {
                    continue // the app is in the background while the browser is open
                }
                sessions.save(
                    Session(
                        uid = response.getValue("UID").jsonPrimitive.content,
                        accessToken = response.getValue("AccessToken").jsonPrimitive.content,
                        refreshToken = response.getValue("RefreshToken").jsonPrimitive.content,
                        keyPassword = keyPassword(key, response.getValue("Payload").jsonPrimitive.content),
                    ),
                )
                break
            }
        }
    }

    private fun keyPassword(key: ByteArray, payload: String): String {
        val blob = Base64.getDecoder().decode(payload)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12))
        cipher.updateAAD("fork".toByteArray())
        val json = String(cipher.doFinal(blob, 12, blob.size - 12))
        return Json.parseToJsonElement(json).jsonObject.getValue("keyPassword").jsonPrimitive.content
    }

    private companion object {
        const val CLIENT_ID = "external-drive"
    }
}
