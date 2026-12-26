package nl.pdsync.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import me.proton.core.crypto.android.pgp.GOpenPGPCrypto
import me.proton.drive.sdk.ClientHost
import me.proton.drive.sdk.ProtonDriveSdk
import me.proton.drive.sdk.PublicAddressResolver
import me.proton.drive.sdk.SdkHttpClient
import me.proton.drive.sdk.SdkHttpResponse
import me.proton.drive.sdk.UserAddressResolver
import me.proton.drive.sdk.entity.Address
import me.proton.drive.sdk.entity.ClientCreateRequest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Both native stacks must live in one process: PGP (key unlock) and the Drive SDK. No account needed. */
@RunWith(AndroidJUnit4::class)
class NativeSmokeTest {
    private object NoKeys : UserAddressResolver, PublicAddressResolver {
        override suspend fun getAddress(id: String): Address = error("none")
        override suspend fun getDefaultAddress(): Address = error("none")
        override suspend fun <T> getAddressPrimaryPrivateKey(id: String, block: (ByteArray) -> T): T = error("none")
        override suspend fun <T> getAddressPrivateKeys(id: String, block: (List<ByteArray>) -> T): T = error("none")
        override suspend fun getAddressPublicKeys(emailAddress: String): List<ByteArray> = emptyList()
    }

    @Test fun pgpAndDriveSdkWorkTogether(): Unit = runBlocking {
        val pgp = GOpenPGPCrypto()
        var requests = 0
        val rejecting = SdkHttpClient {
            requests++
            SdkHttpResponse(401, mapOf("Content-Type" to listOf("application/json")),
                """{"Code":401,"Error":"test"}""".byteInputStream())
        }
        val client = ProtonDriveSdk.protonDriveClientCreate(
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            host = ClientHost("smoke", rejecting, NoKeys, NoKeys),
            request = ClientCreateRequest("https://drive-api.proton.me/", ProtonDriveSdk.loggerProvider { _, _, _ -> }),
        )
        val failure = runCatching { client.getMyFilesFolder() }.exceptionOrNull()
        client.close()
        assertNotNull(failure)
        assertTrue(requests > 0)
        assertNotNull(pgp.getArmored(byteArrayOf(1, 2, 3)))
    }
}
