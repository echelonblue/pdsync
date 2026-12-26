package nl.pdsync.sync

import java.io.File

sealed interface RemoteEvent {
    val cursor: String
    data class Changed(override val cursor: String, val uid: String, val parentUid: String?) : RemoteEvent
    data class Deleted(override val cursor: String, val uid: String) : RemoteEvent
    data class Advanced(override val cursor: String) : RemoteEvent
    /** The server can no longer replay changes: scan the tree again. */
    data class ContinuityLost(override val cursor: String) : RemoteEvent
    data class AccessLost(override val cursor: String) : RemoteEvent
}

data class Uploaded(val nodeUid: String, val revisionUid: String)

/** Everything the engine needs from the cloud. Every call throws on failure. */
interface Remote {
    suspend fun scopeOf(folderUid: String): String
    suspend fun latestCursor(scopeId: String): String
    suspend fun children(folderUid: String): List<RemoteNode>
    /** Nodes that no longer exist or are trashed are left out of the result. Any other failure throws. */
    suspend fun nodes(uids: List<String>): List<RemoteNode>
    suspend fun events(scopeId: String, cursor: String): List<RemoteEvent>
    suspend fun createFolder(parentUid: String, name: String): String
    // [onBytes] gets the bytes of this file transferred so far, as often as the implementation knows them.
    suspend fun upload(parentUid: String, name: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit = {}): Uploaded
    suspend fun uploadRevision(revisionUid: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit = {}): Uploaded
    suspend fun download(revisionUid: String, into: File, onBytes: (Long) -> Unit = {})
    /** Renames and/or moves a node without transferring its content. */
    suspend fun move(uid: String, parentUid: String, name: String, newParentUid: String, newName: String)
    /** Moves to the Drive trash. Never deletes permanently. */
    suspend fun trash(uid: String)
}
