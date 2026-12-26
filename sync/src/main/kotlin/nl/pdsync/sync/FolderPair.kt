package nl.pdsync.sync

import kotlinx.serialization.Serializable
import java.security.MessageDigest

/** One folder on the phone kept equal to one folder on Drive. [remoteName] is its path as shown when picked. */
@Serializable
data class FolderPair(
    val localPath: String,
    val remoteUid: String,
    val remoteName: String,
    // The defaults are how a pair behaved before these settings existed.
    val mode: SyncMode = SyncMode.BIDIRECTIONAL,
    val deletions: Boolean = true,
    val conflicts: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    val filters: List<Filter> = emptyList(),
    val schedules: List<Schedule> = emptyList(),
    /** For a sync started by hand; each schedule has its own. */
    val manual: Conditions = Conditions.ANY,
    val excludeFromSyncAll: Boolean = false,
    val emptyFolders: Boolean = true,
    /** Days a file stays in the phone's sync trash before a sync removes it for good; 0 keeps it. */
    val trashDays: Int = 0,
) {
    /** Identifies the pair and its history. */
    val id: String
        get() = MessageDigest.getInstance("SHA-256").digest("$localPath\n$remoteUid".toByteArray()).hex()

    /**
     * Two pairs may not share or nest folders, on either side: each would see the other's changes and
     * deletions as its own.
     */
    fun overlaps(other: FolderPair): Boolean =
        nested(localPath, other.localPath) || remoteUid == other.remoteUid || nested(remoteName, other.remoteName)

    private fun nested(a: String, b: String): Boolean {
        val x = a.trimEnd('/').lowercase() + "/"
        val y = b.trimEnd('/').lowercase() + "/"
        return x.startsWith(y) || y.startsWith(x)
    }
}
