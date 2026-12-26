package nl.pdsync.app.proton

import android.util.Log
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.proton.drive.sdk.ClientHost
import me.proton.drive.sdk.LoggerProvider
import me.proton.drive.sdk.ProgressUpdate
import me.proton.drive.sdk.ProtonDriveClient
import me.proton.drive.sdk.ProtonSdkError
import me.proton.drive.sdk.ProtonDriveSdk
import me.proton.drive.sdk.entity.ClientCreateRequest
import me.proton.drive.sdk.entity.DriveEvent
import me.proton.drive.sdk.entity.DriveEventId
import me.proton.drive.sdk.entity.FileDownloaderRequest
import me.proton.drive.sdk.entity.FileNode
import me.proton.drive.sdk.entity.FileRevisionUploaderRequest
import me.proton.drive.sdk.entity.FileUploaderRequest
import me.proton.drive.sdk.entity.FolderNode
import me.proton.drive.sdk.entity.IdentifiedResult
import me.proton.drive.sdk.entity.Node
import me.proton.drive.sdk.entity.NodeMoveItem
import me.proton.drive.sdk.entity.NodeUid
import me.proton.drive.sdk.entity.RevisionUid
import me.proton.drive.sdk.entity.ScopeId
import nl.pdsync.sync.Remote
import nl.pdsync.sync.RemoteEvent
import nl.pdsync.sync.RemoteNode
import nl.pdsync.sync.Uploaded
import nl.pdsync.sync.hex
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** The only file that talks to the Drive SDK, so that an SDK upgrade stays in one place. */
class DriveRemote private constructor(
    private val client: ProtonDriveClient,
    /** See [thumbnails]. */
    private val thumbnailsBusy: File,
) : Remote, AutoCloseable {

    suspend fun myFiles(): String = client.getMyFilesFolder().uid.value

    override suspend fun scopeOf(folderUid: String): String =
        (client.getNode(NodeUid(folderUid)) ?: error("Drive folder not found")).treeEventScopeId.id

    override suspend fun latestCursor(scopeId: String): String =
        client.enumerateEvents(ScopeId(scopeId), null).toList().lastOrNull()?.id?.value
            ?: error("No event cursor")

    override suspend fun children(folderUid: String): List<RemoteNode> =
        nodes(client.enumerateFolderChildrenNodeUids(NodeUid(folderUid)).toList().map { it.value })

    // Only a node that does not exist is left out. Anything else must stop the sync: taken for "gone", it
    // would delete the phone's copy.
    override suspend fun nodes(uids: List<String>): List<RemoteNode> =
        uids.chunked(100).flatMap { chunk ->
            client.enumerateNodes(chunk.map { NodeUid(it) }).toList()
                .mapNotNull { result ->
                    when (result) {
                        is IdentifiedResult.Success -> result.value
                        is IdentifiedResult.Failure ->
                            if (result.error.error?.additionalData is ProtonSdkError.Data.NodeNotFound) null
                            else throw result.error
                    }
                }
                .filter { it.trashTime == null }
                .mapNotNull { it.toRemote() }
        }

    private fun Node.toRemote(): RemoteNode? {
        val parent = parentUid?.value ?: ""
        return when (this) {
            is FolderNode -> RemoteNode(
                uid.value, parent, name.getOrNull(), isDir = true,
                unverified = nameAuthor.isFailure || keyAuthor.isFailure,
            )
            is FileNode -> RemoteNode(
                uid.value, parent, name.getOrNull(), isDir = false,
                revisionUid = activeRevision.uid.value,
                size = activeRevision.claimedSize,
                sha1 = activeRevision.claimedDigests?.sha1?.hex(),
                mtime = activeRevision.claimedModificationTime?.toInstant()?.toEpochMilli(),
                unverified = nameAuthor.isFailure || keyAuthor.isFailure ||
                    activeRevision.contentAuthor?.isFailure == true,
            )
            else -> null
        }
    }

    override suspend fun events(scopeId: String, cursor: String): List<RemoteEvent> =
        client.enumerateEvents(ScopeId(scopeId), DriveEventId(cursor)).toList().map { event ->
            val id = event.id.value
            when (event) {
                is DriveEvent.NodeUpdated -> RemoteEvent.Changed(id, event.nodeUid.value, event.parentNodeUid?.value)
                is DriveEvent.NodeDeleted -> RemoteEvent.Deleted(id, event.nodeUid.value)
                is DriveEvent.ContinuityLost -> RemoteEvent.ContinuityLost(id)
                is DriveEvent.ScopeAccessLost -> RemoteEvent.AccessLost(id)
                is DriveEvent.CursorAdvanced, is DriveEvent.SharedWithMeUpdated -> RemoteEvent.Advanced(id)
            }
        }

    override suspend fun createFolder(parentUid: String, name: String): String =
        client.createFolder(NodeUid(parentUid), name).uid.value

    override suspend fun upload(
        parentUid: String, name: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit,
    ): Uploaded {
        val request = FileUploaderRequest(
            parentFolderUid = NodeUid(parentUid),
            name = name,
            mediaType = mediaType(file),
            fileSize = file.length(),
            lastModificationTime = file.modified(),
            overrideExistingDraftByOtherClient = false,
        )
        return client.uploader(request).use { uploader ->
            coroutineScope { transfer(uploader, this, file, sha1, onBytes) }
        }
    }

    private fun mediaType(file: File) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

    override suspend fun uploadRevision(
        revisionUid: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit,
    ): Uploaded {
        val request = FileRevisionUploaderRequest(RevisionUid(revisionUid), file.modified(), file.length())
        return client.uploader(request).use { uploader ->
            coroutineScope { transfer(uploader, this, file, sha1, onBytes) }
        }
    }

    // The SDK verifies the stream against the digest, so a file that changes while uploading is rejected.
    private suspend fun transfer(
        uploader: me.proton.drive.sdk.Uploader,
        scope: CoroutineScope,
        file: File,
        sha1: ByteArray,
        onBytes: (Long) -> Unit,
    ): Uploaded = uploader.uploadFromStream(
        scope, FileInputStream(file).channel, thumbnails(file, mediaType(file), thumbnailsBusy), sha1Provider = { sha1 },
    )
        .use { controller ->
            val result = endingOnCancel(
                // By itself the SDK only pauses. Cancel ends the transfer; dispose then deletes the draft.
                cleanUp = {
                    runCatching { controller.cancel() }
                    runCatching { controller.dispose() }
                },
            ) { watching(controller.progressFlow, onBytes) { controller.awaitCompletion() } }
            Uploaded(result.nodeUid.value, result.revisionUid.value)
        }

    /** Runs [cleanUp] when [transfer] ends because the sync was cancelled, however the SDK reports that. */
    private suspend fun <T> endingOnCancel(cleanUp: suspend () -> Unit, transfer: suspend () -> T): T =
        try {
            transfer()
        } catch (e: Exception) {
            if (e is CancellationException || !currentCoroutineContext().isActive) {
                // Limited: the sync lock is held until this returns.
                withContext(NonCancellable) { withTimeoutOrNull(CLEAN_UP_MILLIS) { cleanUp() } }
            }
            throw e
        }

    private suspend fun <T> watching(
        updates: Flow<ProgressUpdate?>,
        onBytes: (Long) -> Unit,
        transfer: suspend () -> T,
    ): T = coroutineScope {
        // Never ends by itself.
        val watcher = launch { updates.filterNotNull().collect { onBytes(it.bytesCompleted) } }
        try {
            transfer()
        } finally {
            watcher.cancel()
        }
    }

    private fun File.modified(): OffsetDateTime =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(lastModified()), ZoneOffset.UTC)

    override suspend fun download(revisionUid: String, into: File, onBytes: (Long) -> Unit) {
        client.downloader(FileDownloaderRequest(RevisionUid(revisionUid))).use { downloader ->
            FileOutputStream(into).channel.use { channel ->
                coroutineScope {
                    downloader.downloadToStream(this, channel).use { controller ->
                        endingOnCancel(cleanUp = { controller.cancel() }) {
                            watching(controller.progressFlow, onBytes) { controller.awaitCompletion() }
                        }
                    }
                }
            }
        }
    }

    override suspend fun move(uid: String, parentUid: String, name: String, newParentUid: String, newName: String) {
        val item = NodeMoveItem(NodeUid(uid), NodeUid(parentUid), name, newName)
        client.moveNodes(listOf(item), NodeUid(newParentUid)).toList()
            .filterIsInstance<IdentifiedResult.Failure<*>>().firstOrNull()?.let { throw it.error }
    }

    override suspend fun trash(uid: String) {
        client.trashNodes(listOf(NodeUid(uid))).toList()
            .filterIsInstance<IdentifiedResult.Failure<*>>().firstOrNull()?.let { throw it.error }
    }

    override fun close() = client.close()

    companion object {
        private const val CLEAN_UP_MILLIS = 10_000L

        suspend fun create(
            scope: CoroutineScope,
            userId: String,
            clientUid: String,
            http: SdkHttp,
            keys: Keys,
            thumbnailsBusy: File,
        ): DriveRemote = DriveRemote(
            ProtonDriveSdk.protonDriveClientCreate(
                coroutineScope = scope,
                host = ClientHost(userId, http, keys, keys),
                request = ClientCreateRequest(
                    baseUrl = BASE_URL,
                    loggerProvider = ProtonDriveSdk.loggerProvider { level, category, _ ->
                        // Not the message: it can hold names or ids.
                        if (level >= LoggerProvider.Level.WARN) Log.w("PDSync/$category", "SDK $level")
                    },
                    bindingsLanguage = "kotlin",
                    uid = clientUid,
                ),
            ),
            thumbnailsBusy,
        )
    }
}
