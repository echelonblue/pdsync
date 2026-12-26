package nl.pdsync.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV = 12
private const val PREFIX = "enc:"

/** An AES key that never leaves the Android Keystore. */
fun keystoreKey(alias: String): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as SecretKey?)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        generateKey()
    }
}

/** Removes a key; what it sealed can no longer be opened. Never throws, so that signing out always finishes. */
fun forgetKeystoreKey(alias: String) {
    runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
}

/** IV followed by the ciphertext and its tag. */
fun aesSeal(key: SecretKey, plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    return cipher.iv + cipher.doFinal(plain)
}

/** Throws when the data was changed or sealed with another key. */
fun aesOpen(key: SecretKey, sealed: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV))
    return cipher.doFinal(sealed, IV, sealed.size - IV)
}

/**
 * Encrypts what names files and folders. The data itself is encrypted in software, because a sync history can
 * be large and the Keystore is slow; only the data key is wrapped by the Keystore.
 */
class Vault(context: Context) {
    private val file = File(context.noBackupFilesDir, "data.key")

    private var cached: SecretKey? = null

    private val key: SecretKey
        @Synchronized get() = cached ?: load().also { cached = it }

    private fun load(): SecretKey {
        val wrapper = keystoreKey("pdsync-data")
        if (!file.exists()) {
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val temp = File(file.path + ".tmp")
            temp.writeBytes(aesSeal(wrapper, raw))
            check(temp.renameTo(file)) { "Cannot save the data key" }
        }
        // Never replaced when it cannot be opened: that would silently orphan everything sealed with it.
        return SecretKeySpec(aesOpen(wrapper, file.readBytes()), "AES")
    }

    /** Only once everything sealed is deleted; also the way out when the key can no longer be opened. */
    @Synchronized
    fun forget() {
        cached = null
        file.delete()
        forgetKeystoreKey("pdsync-data")
    }

    fun seal(text: String): String = PREFIX + Base64.getEncoder().encodeToString(aesSeal(key, text.toByteArray()))

    /** Text written by an earlier version is returned as it is. */
    fun open(stored: String): String =
        if (!isSealed(stored)) stored
        else String(aesOpen(key, Base64.getDecoder().decode(stored.removePrefix(PREFIX))))

    fun isSealed(stored: String) = stored.startsWith(PREFIX)

    /** Reads only the start: this runs on the main thread and a history can be large. */
    fun isSealed(file: File) = file.bufferedReader().use { reader ->
        val start = CharArray(PREFIX.length)
        reader.read(start) == start.size && String(start) == PREFIX
    }
}
