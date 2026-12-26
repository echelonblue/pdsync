package nl.pdsync.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nl.pdsync.app.proton.ProtonApi
import nl.pdsync.app.proton.SessionStore
import nl.pdsync.sync.FolderPair
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CertificatePinner
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException

@RunWith(AndroidJUnit4::class)
class SecurityTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun vaultHidesNamesAndRefusesChangedData() {
        val sealed = Vault(context).seal("holiday/passport.jpg")
        assertTrue(sealed.startsWith("enc:"))
        assertFalse("passport" in sealed)
        // A second instance reads the key back from disk.
        assertEquals("holiday/passport.jpg", Vault(context).open(sealed))
        assertEquals("plain from before", Vault(context).open("plain from before"))
        val changed = sealed.dropLast(6) + (if (sealed[sealed.length - 6] == 'A') "B" else "A") + sealed.takeLast(5)
        assertThrows(Exception::class.java) { Vault(context).open(changed) }
    }

    @Test fun forgettingTheKeyStartsOver() {
        // Only on an empty install: this throws the data key away.
        assumeTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("pairs", null) == null)
        val vault = Vault(context)
        val old = vault.seal("before")
        vault.forget()
        assertThrows(Exception::class.java) { vault.open(old) }
        assertEquals("after", Vault(context).open(vault.seal("after")))
    }

    // These need a network connection. No account is involved.
    private val api = ProtonApi(SessionStore(context))
    private val http = api.http
    private val urls = listOf("https://drive-api.proton.me/tests/ping", "https://fra-storage.proton.me/")

    @Test fun protonPassesThePins() = urls.forEach { url ->
        http.newCall(Request.Builder().url(url).build()).execute().close()
    }

    @Test fun anotherKeyIsRefused() {
        val wrong = CertificatePinner.Builder().add("**.proton.me", "sha256/" + "A".repeat(43) + "=").build()
        val strict = http.newBuilder().certificatePinner(wrong).build()
        urls.forEach { url ->
            assertThrows(SSLPeerUnverifiedException::class.java) {
                strict.newCall(Request.Builder().url(url).build()).execute().close()
            }
        }
    }

    @Test fun aRefusedKeyIsRemembered() {
        val wrong = CertificatePinner.Builder().add("**.proton.me", "sha256/" + "A".repeat(43) + "=").build()
        val done = CountDownLatch(1)
        // Enqueued, like the sync does: that is the path on which the listener hears of a failure.
        http.newBuilder().certificatePinner(wrong).build().newCall(Request.Builder().url(urls[0]).build())
            .enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = done.countDown()
                override fun onResponse(call: Call, response: Response) = response.close()
            })
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertTrue(api.pinRefused)
    }

    @Test fun unreadablePairsAreNotTakenForNone() {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        // Only on an empty install: this overwrites the saved pairs.
        assumeTrue(prefs.getString("pairs", null) == null)
        prefs.edit().putString("pairs", "enc:" + "A".repeat(60)).commit()
        try {
            Drive.init(context)
            assertTrue(Drive.unreadable)
            assertThrows(Exception::class.java) { Drive.storedPairs() }
            val pair = FolderPair("/storage/emulated/0/x", "uid", "My files/x")
            assertEquals(UNREADABLE, runBlocking { Drive.addPair(pair) })
            assertEquals("enc:" + "A".repeat(60), prefs.getString("pairs", null))
        } finally {
            prefs.edit().remove("pairs").commit()
        }
    }
}
