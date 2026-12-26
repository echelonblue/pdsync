package nl.pdsync.sync

import kotlinx.serialization.Serializable

/** A file or folder found on the phone. [path] is relative to the sync root and uses '/'. */
data class LocalEntry(val path: String, val isDir: Boolean, val size: Long = 0, val mtime: Long = 0)

/** A node below the remote sync root. */
@Serializable
data class RemoteNode(
    val uid: String,
    val parentUid: String,
    /** Null when the name could not be decrypted. */
    val name: String?,
    val isDir: Boolean,
    val revisionUid: String? = null,
    val size: Long? = null,
    val sha1: String? = null,
    val mtime: Long? = null,
    /** Drive could not verify who wrote the name, the key or the content. */
    val unverified: Boolean = false,
)

/** What both sides looked like after the last successful sync of one path. */
@Serializable
data class BaseEntry(
    val isDir: Boolean,
    val nodeUid: String,
    val revisionUid: String? = null,
    val size: Long = 0,
    val localMtime: Long = 0,
    val sha1: String? = null,
)

@Serializable
data class SyncState(
    val base: Map<String, BaseEntry> = emptyMap(),
    val remote: Map<String, RemoteNode> = emptyMap(),
    val rootUid: String? = null,
    val scopeId: String? = null,
    val cursor: String? = null,
    /** False for a cache made before signatures were noted: it is listed once more. */
    val signaturesNoted: Boolean = false,
)
