package nl.pdsync.app.proton

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.proton.core.crypto.android.pgp.GOpenPGPCrypto
import me.proton.core.crypto.common.pgp.VerificationStatus
import me.proton.drive.sdk.PublicAddressResolver
import me.proton.drive.sdk.UserAddressResolver
import me.proton.drive.sdk.entity.Address
import nl.pdsync.sync.openPgpKeyVersion

private class AddressKeys(val address: Address, val unlocked: List<ByteArray>, val public: List<ByteArray>)

private fun JsonObject.text(name: String): String? =
    get(name)?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

private fun JsonElement.number(name: String): Int = jsonObject.getValue(name).jsonPrimitive.int

/**
 * Supplies the SDK with the account's keys: user keys open with the key password, each address key opens with a
 * token that is encrypted and signed by a user key.
 */
class Keys(private val api: ProtonApi, private val sessions: SessionStore) :
    UserAddressResolver, PublicAddressResolver {

    private val pgp = GOpenPGPCrypto()
    private val lock = Mutex()
    private var cache: List<AddressKeys>? = null

    private suspend fun addresses(): List<AddressKeys> = lock.withLock {
        cache ?: load().also { cache = it }
    }

    private suspend fun load(): List<AddressKeys> {
        val password = (sessions.load() ?: throw NotLoggedInException()).keyPassword.toByteArray()
        val user = api.get("core/v4/users").getValue("User").jsonObject
        val userKeys = user.getValue("Keys").jsonArray.mapNotNull { element ->
            val armored = element.jsonObject.text("PrivateKey") ?: return@mapNotNull null
            runCatching { pgp.unlock(armored, password).use { armored to it.value.copyOf() } }
                .onFailure { logSkipped("user", element.jsonObject.text("ID"), it) }
                .getOrNull()
        }
        check(userKeys.isNotEmpty()) { "No user key could be unlocked" }
        val userPublic = userKeys.map { pgp.getPublicKey(it.first) }

        val list = api.get("core/v4/addresses", query = mapOf("Page" to "0", "PageSize" to "50"))
            .getValue("Addresses").jsonArray.map { it.jsonObject }.sortedBy { it.number("Order") }
        return list.mapNotNull { address ->
            val addressId = address.text("ID")!!
            val keys = mutableListOf<Address.Key>()
            val unlocked = mutableListOf<ByteArray>()
            val public = mutableListOf<ByteArray>()
            var primary = 0
            var primaryVersion: Int? = null
            for (element in address.getValue("Keys").jsonArray) {
                val key = element.jsonObject
                val armored = key.text("PrivateKey") ?: continue
                val bytes = runCatching {
                    val passphrase = key.text("Token")?.let { token ->
                        openToken(token, key.text("Signature")!!, userKeys.map { it.second }, userPublic)
                    } ?: password
                    pgp.unlock(armored, passphrase).use { it.value.copyOf() }
                }.onFailure { logSkipped("address", key.text("ID"), it) }.getOrNull() ?: continue
                val flags = key.number("Flags")
                val publicKey = pgp.getUnarmored(pgp.getPublicKey(armored))
                // An account can have two primary keys, the second one post-quantum (version 6). Sign with the
                // version 4 one: Drive rejects the other ("Invalid manifest signature").
                if (key.number("Primary") == 1 && primaryVersion != 4) {
                    primary = keys.size
                    primaryVersion = openPgpKeyVersion(publicKey)
                }
                unlocked += bytes
                public += publicKey
                keys += Address.Key(
                    addressId = addressId,
                    keyId = key.text("ID")!!,
                    active = key.number("Active") == 1,
                    allowedForEncryption = flags and 2 != 0,
                    allowedForVerification = flags and 1 != 0,
                )
            }
            if (keys.isEmpty()) return@mapNotNull null
            val status = when (address.number("Status")) {
                1 -> Address.Status.ENABLED
                else -> Address.Status.DISABLED
            }
            val info = Address(addressId, address.number("Order"), address.text("Email")!!, status, keys, primary)
            AddressKeys(info, unlocked, public)
        }
    }

    // Only the kind of failure and the key's id: never key material.
    private fun logSkipped(kind: String, id: String?, cause: Throwable) {
        Log.w("PDSync", "Cannot open $kind key $id: ${cause.javaClass.simpleName}")
    }

    private fun openToken(token: String, signature: String, userKeys: List<ByteArray>, userPublic: List<String>): ByteArray {
        for (userKey in userKeys) {
            val plain = runCatching { pgp.decryptData(token, userKey) }.getOrNull() ?: continue
            val verified = pgp.verifyText(String(plain), signature, userPublic.first()) ||
                userPublic.drop(1).any { pgp.verifyText(String(plain), signature, it) }
            check(verified) { "Address key token has no valid signature" }
            return plain
        }
        error("No user key opens the address key token")
    }

    private suspend fun find(id: String) =
        addresses().firstOrNull { it.address.addressId == id } ?: error("Unknown address")

    override suspend fun getAddress(id: String): Address = find(id).address

    override suspend fun getDefaultAddress(): Address =
        addresses().firstOrNull { it.address.status == Address.Status.ENABLED }?.address ?: error("No usable address")

    override suspend fun <T> getAddressPrimaryPrivateKey(id: String, block: (ByteArray) -> T): T =
        find(id).let { block(it.unlocked[it.address.primaryKeyIndex]) }

    override suspend fun <T> getAddressPrivateKeys(id: String, block: (List<ByteArray>) -> T): T =
        block(find(id).unlocked)

    override suspend fun getAddressPublicKeys(emailAddress: String): List<ByteArray> {
        addresses().firstOrNull { it.address.emailAddress.equals(emailAddress, ignoreCase = true) }
            ?.let { return it.public }
        return try {
            api.get("core/v4/keys/all", query = mapOf("Email" to emailAddress, "InternalOnly" to "1"))
                .getValue("Address").jsonObject.getValue("Keys").jsonArray
                .map { pgp.getUnarmored(it.jsonObject.text("PublicKey")!!) }
        } catch (e: ApiException) {
            if (e.status == 422) emptyList() else throw e // not a Proton address
        }
    }
}
