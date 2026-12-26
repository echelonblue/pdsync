package nl.pdsync.app.proton

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.pdsync.app.aesOpen
import nl.pdsync.app.aesSeal
import nl.pdsync.app.forgetKeystoreKey
import nl.pdsync.app.keystoreKey
import java.io.File

@Serializable
data class Session(val uid: String, val accessToken: String, val refreshToken: String, val keyPassword: String) {
    override fun toString() = "Session(<hidden>)"
}

/** The session and key password, encrypted with a key that never leaves the Android Keystore. */
class SessionStore(context: Context) {
    private val file = File(context.noBackupFilesDir, "session.bin")
    private var cached: Session? = null

    @Synchronized
    fun load(): Session? {
        cached?.let { return it }
        if (!file.exists()) return null
        return runCatching {
            val bytes = file.readBytes()
            Json.decodeFromString<Session>(String(aesOpen(keystoreKey(ALIAS), bytes)))
        }.getOrNull().also { cached = it }
    }

    @Synchronized
    fun save(session: Session) {
        val temp = File(file.path + ".tmp")
        val plain = Json.encodeToString(Session.serializer(), session).toByteArray()
        // A key that stopped working is replaced: the new session overwrites all that it had sealed.
        temp.writeBytes(
            runCatching { aesSeal(keystoreKey(ALIAS), plain) }.getOrElse {
                forgetKeystoreKey(ALIAS)
                aesSeal(keystoreKey(ALIAS), plain)
            },
        )
        check(temp.renameTo(file))
        cached = session
    }

    @Synchronized
    fun clear() {
        file.delete()
        forgetKeystoreKey(ALIAS)
        cached = null
    }

    private companion object {
        const val ALIAS = "pdsync-session"
    }
}
