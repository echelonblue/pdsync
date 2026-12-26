package nl.pdsync.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

interface StateStore {
    fun load(): SyncState
    fun save(state: SyncState)
}

data class Report(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val trashed: Int = 0,
    val moved: Int = 0,
    val conflicts: Int = 0,
    val problems: List<Problem> = emptyList(),
    /** Set when nothing was done because too much would be deleted. */
    val blockedDeletions: Int = 0,
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0,
    /** Synced paths whose signature on Drive could not be verified. A warning, not a failure. */
    val unverified: List<String> = emptyList(),
)

/** How far a run is, counted in changes and in bytes to transfer. [current] is the path being worked on. */
data class Progress(val done: Int, val total: Int, val bytesDone: Long, val bytesTotal: Long, val current: String)

class SyncEngine(
    private val remote: Remote,
    private val store: StateStore,
    private val root: File,
    private val rootUid: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val mode: SyncMode = SyncMode.BIDIRECTIONAL,
    private val propagateDeletions: Boolean = true,
    private val conflictPolicy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    private val filters: List<Filter> = emptyList(),
    private val emptyFolders: Boolean = true,
    private val trashDays: Int = 0,
    private val onProgress: (Progress) -> Unit = {},
) {
    private val stamp get() = SimpleDateFormat(TRASH_STAMP, Locale.ROOT).format(Date(now()))

    suspend fun sync(allowMassDelete: Boolean = false): Report {
        purgeTrash(root, trashDays, now())
        var state = RemoteTree(remote).refresh(store.load(), rootUid)
        store.save(state)
        val scanned = scanLocal(root)
        val view = remoteView(state.remote, rootUid)
        val problems = view.problems.toMutableList()

        val known = mutableMapOf<String, Boolean>()
        scanned.forEach { (path, entry) -> known[path] = entry.isDir }
        view.byPath.forEach { (path, node) -> known[path] = node.isDir || known[path] == true }
        state.base.forEach { (path, entry) -> known.getOrPut(path) { entry.isDir } }
        val filtered = filteredPaths(known, filters)
        // Nothing to report about what the user left out.
        problems.removeAll { problem -> (parents(problem.path) + problem.path).any { it in filtered } }
        // A filtered path loses its history, so that removing the filter later merges and deletes nothing.
        if (filtered.any { it in state.base }) {
            state = state.copy(base = state.base - filtered)
            store.save(state)
        }
        val local = scanned - filtered
        val remoteFiles = view.byPath - filtered
        val unverified = remoteFiles.filterValues { it.unverified }.keys.sorted()

        // "A.txt" on the phone and "a.txt" on Drive, never synced: one file to Android, two to Drive.
        val remoteByFold = remoteFiles.keys.filter { it !in local }.associateBy { it.lowercase() }
        val caseClashes = local.keys.filter { it !in remoteFiles && it !in state.base }.mapNotNull { path ->
            remoteByFold[path.lowercase()]?.takeIf { it !in state.base }?.let { other ->
                problems += Problem(path, "differs only in case from \"$other\" on Drive")
                listOf(path, other)
            }
        }.flatten()
        val skipped = view.blocked + caseClashes

        fun blocked(path: String) = skipped.any { path == it || path.startsWith("$it/") }
        val hashes = mutableMapOf<String, String>()
        val context = currentCoroutineContext()
        // Comparing can hash many files without suspending, so a cancel is looked for here.
        val localSha1 = { path: String ->
            context.ensureActive()
            hashes.getOrPut(path) { sha1(File(root, path)).hex() }
        }
        val localSeen = local.filterKeys { !blocked(it) }
        val remoteSeen = remoteFiles.filterKeys { !blocked(it) }
        val baseSeen = state.base.filterKeys { !blocked(it) }
        var actions = reconcile(localSeen, remoteSeen, baseSeen, localSha1, problems)
        // With unreadable names on Drive, "not there" proves nothing.
        if (view.unreadableNames) actions = actions.filterNot { it is Action.TrashLocal }
        // Only the source side's moves are followed.
        actions = detectMoves(
            actions, localSeen, remoteSeen, baseSeen, localSha1,
            onPhone = mode != SyncMode.DOWNLOAD,
            onDrive = mode != SyncMode.UPLOAD,
        )
        // Conflicts that a leading side will settle, so that the report still counts them.
        val settled = actions.filterIsInstance<Action.Conflict>().map { it.path }.toSet()
        actions = applyMode(actions, mode, propagateDeletions, conflictPolicy) { path ->
            local[path]?.isDir ?: view.byPath[path]?.isDir ?: state.base.getValue(path).isDir
        }

        // A folder that still holds filtered content stays where it is.
        val holdsFilteredOnPhone = scanned.keys.filter { it in filtered }.flatMap(::parents).toSet()
        val holdsFilteredOnDrive = view.byPath.keys.filter { it in filtered }.flatMap(::parents).toSet()
        actions = actions.filterNot {
            it is Action.TrashLocal && it.path in holdsFilteredOnPhone ||
                it is Action.TrashRemote && it.path in holdsFilteredOnDrive
        }
        if (!emptyFolders) actions = withoutEmptyFolders(actions)

        val deletions = countDeletions(actions)
        val oneSideEmpty = state.base.isNotEmpty() && (local.isEmpty() || remoteFiles.isEmpty())
        if (!allowMassDelete && deletions > 0 && (oneSideEmpty || deletions > maxOf(10, state.base.size / 4))) {
            return Report(problems = problems, blockedDeletions = deletions, unverified = unverified)
        }

        var report = Report()
        val base = state.base.toMutableMap()
        val nodes = state.remote.toMutableMap()
        val uidByPath = view.byPath.mapValues { it.value.uid }.toMutableMap()

        fun parentUid(path: String): String =
            if ('/' !in path) rootUid
            else uidByPath[path.substringBeforeLast('/')] ?: error("Parent folder is not on Drive")

        // Folders first (top down), then files, then removals (bottom up).
        val ordered = actions.sortedWith(
            compareBy<Action> {
                when (it) {
                    is Action.CreateRemoteDir, is Action.CreateLocalDir -> 0
                    is Action.MoveLocal, is Action.MoveRemote -> 1
                    is Action.TrashLocal, is Action.TrashRemote -> 3
                    else -> 2
                }
            }.thenComparator { a, b ->
                if (a is Action.TrashLocal || a is Action.TrashRemote) b.path.compareTo(a.path) else a.path.compareTo(b.path)
            },
        )

        // The changes are planned further down; until then these stay empty.
        var total = 0
        var bytesTotal = 0L
        var changes = 0
        var bytesDone = 0L
        var fileBytes = 0L
        var current = ""
        fun report(inFile: Long = 0) =
            onProgress(Progress(changes, total, bytesDone + fileBytes + inFile, bytesTotal, current))

        suspend fun upload(path: String, existing: RemoteNode?) {
            val file = File(root, path)
            val size = file.length()
            val mtime = file.lastModified()
            val hash = sha1(file)
            val done = if (existing?.revisionUid != null) {
                remote.uploadRevision(existing.revisionUid, file, hash) { report(it) }
            } else {
                remote.upload(parentUid(path), file.name, file, hash) { report(it) }
            }
            fileBytes += size
            // Recorded at once: an event that lags behind must not look like a remote deletion.
            nodes[done.nodeUid] = RemoteNode(
                done.nodeUid, parentUid(path), file.name, false, done.revisionUid, size, hash.hex(), mtime,
            )
            uidByPath[path] = done.nodeUid
            base[path] = BaseEntry(false, done.nodeUid, done.revisionUid, size, mtime, hash.hex())
            report = report.copy(uploaded = report.uploaded + 1, uploadedBytes = report.uploadedBytes + size)
        }

        suspend fun download(path: String, node: RemoteNode, expectAbsent: Boolean = false) {
            val target = File(root, path)
            val temp = File(root, "$TEMP_DIR/${node.uid.hashCode()}").apply { parentFile!!.mkdirs() }
            try {
                temp.delete()
                check(node.size == null || node.size < root.usableSpace) { "Not enough free space on the phone" }
                remote.download(node.revisionUid ?: error("File has no revision"), temp) { report(it) }
                fileBytes += temp.length()
                val hash = sha1(temp).hex()
                check(node.sha1 == null || node.sha1 == hash) { "Checksum mismatch after download" }
                val seen = if (expectAbsent) null else local[path]
                val unchanged = if (seen == null) !target.exists()
                else target.length() == seen.size && target.lastModified() == seen.mtime
                check(unchanged) { "File changed on the phone during sync" }
                target.parentFile!!.mkdirs()
                node.mtime?.let { temp.setLastModified(it) }
                check(temp.renameTo(target)) { "Cannot move the download into place" }
                base[path] = BaseEntry(false, node.uid, node.revisionUid, target.length(), target.lastModified(), hash)
                report = report.copy(
                    downloaded = report.downloaded + 1,
                    downloadedBytes = report.downloadedBytes + target.length(),
                )
            } finally {
                temp.delete()
            }
        }

        fun size(action: Action): Long {
            val onPhone = local[action.path]?.size ?: 0
            val onDrive = view.byPath[action.path]?.size ?: 0
            return when (action) {
                is Action.Upload -> onPhone
                is Action.Download, is Action.Replace -> onDrive
                is Action.Conflict -> onPhone + onDrive
                else -> 0
            }
        }
        // Bookkeeping is not a change the user would count.
        total = ordered.count { it !is Action.Adopt && it !is Action.Forget }
        bytesTotal = ordered.sumOf(::size)

        var done = 0
        try {
            for (action in ordered) {
                // Not every change suspends, so a cancelled run is stopped here too.
                currentCoroutineContext().ensureActive()
                val path = action.path
                val node = view.byPath[path]
                val counted = action !is Action.Adopt && action !is Action.Forget
                current = path
                fileBytes = 0
                if (counted) report()
                try {
                    when (action) {
                        is Action.CreateRemoteDir -> {
                            val name = path.substringAfterLast('/')
                            val parent = parentUid(path)
                            val uid = remote.createFolder(parent, name)
                            nodes[uid] = RemoteNode(uid, parent, name, true)
                            uidByPath[path] = uid
                            base[path] = BaseEntry(true, uid)
                        }
                        is Action.CreateLocalDir -> {
                            val dir = File(root, path)
                            check(dir.isDirectory || dir.mkdirs()) { "Cannot create folder" }
                            base[path] = BaseEntry(true, node!!.uid)
                        }
                        is Action.Upload -> upload(path, node)
                        is Action.Download -> download(path, node!!)
                        is Action.Replace -> {
                            val file = File(root, path)
                            val seen = local.getValue(path)
                            check(file.length() == seen.size && file.lastModified() == seen.mtime) { "File changed during sync" }
                            val kept = File(root, "$TRASH_DIR/$stamp/$path")
                            kept.parentFile!!.mkdirs()
                            check(file.renameTo(kept)) { "Cannot move to the sync trash" }
                            // Stopped here, the missing file must not read as deleted on the phone.
                            base.remove(path)
                            download(path, node!!, expectAbsent = true)
                        }
                        is Action.Conflict -> {
                            val copy = conflictName(path)
                            check(File(root, path).renameTo(File(root, copy))) { "Cannot rename for conflict" }
                            base.remove(path)
                            download(path, node!!, expectAbsent = true)
                            upload(copy, null)
                            report = report.copy(conflicts = report.conflicts + 1)
                        }
                        is Action.Adopt -> {
                            // As seen by the scan: an edit made since then must still count as a change next run.
                            val seen = local.getValue(path)
                            base[path] = if (node!!.isDir) BaseEntry(true, node.uid)
                            else BaseEntry(false, node.uid, node.revisionUid, seen.size, seen.mtime, hashes[path] ?: node.sha1)
                        }
                        is Action.TrashLocal -> {
                            val file = File(root, path)
                            val seen = local.getValue(path)
                            if (seen.isDir) {
                                if (file.list()?.isEmpty() == true && file.delete()) base.remove(path)
                            } else {
                                check(file.length() == seen.size && file.lastModified() == seen.mtime) { "File changed during sync" }
                                val target = File(root, "$TRASH_DIR/$stamp/$path")
                                target.parentFile!!.mkdirs()
                                check(file.renameTo(target)) { "Cannot move to the sync trash" }
                                base.remove(path)
                                report = report.copy(trashed = report.trashed + 1)
                            }
                        }
                        is Action.TrashRemote -> {
                            val uid = node!!.uid
                            // A folder that still holds something (skipped or new) stays.
                            if (!node.isDir || nodes.values.none { it.parentUid == uid }) {
                                remote.trash(uid)
                                nodes.remove(uid)
                                base.remove(path)
                                report = report.copy(trashed = report.trashed + 1)
                            }
                        }
                        is Action.Forget -> base.remove(path)
                        is Action.MoveLocal -> {
                            val source = File(root, action.from)
                            val target = File(root, path)
                            val seen = local.getValue(action.from)
                            check(source.length() == seen.size && source.lastModified() == seen.mtime) { "File changed during sync" }
                            // Phone storage ignores case, so a rename that only changes case goes through a third name.
                            val caseOnly = action.from.equals(path, ignoreCase = true)
                            check(caseOnly || !target.exists()) { "Something is already there" }
                            val temp = File(root, "$TEMP_DIR/move").apply { parentFile!!.mkdirs() }
                            target.parentFile!!.mkdirs()
                            check(source.renameTo(temp)) { "Cannot rename" }
                            if (!temp.renameTo(target)) {
                                temp.renameTo(source)
                                error("Cannot rename")
                            }
                            base[path] = base.getValue(action.from).copy(localMtime = target.lastModified())
                            base.remove(action.from)
                            uidByPath[path] = node!!.uid
                            report = report.copy(moved = report.moved + 1)
                        }
                        is Action.MoveRemote -> {
                            val old = view.byPath.getValue(action.from)
                            val name = path.substringAfterLast('/')
                            val parent = parentUid(path)
                            try {
                                remote.move(old.uid, old.parentUid, old.name!!, parent, name)
                                nodes[old.uid] = old.copy(parentUid = parent, name = name)
                                uidByPath[path] = old.uid
                                base[path] = base.getValue(action.from)
                                base.remove(action.from)
                                report = report.copy(moved = report.moved + 1)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // A cancel can surface as an ordinary failure.
                                currentCoroutineContext().ensureActive()
                                // Only a real refusal justifies a new upload. If this check fails, or the node
                                // changed meanwhile, the next run sorts it out.
                                val current = remote.nodes(listOf(old.uid)).singleOrNull()
                                val untouched = current != null && current.name == old.name &&
                                    current.parentUid == old.parentUid && current.revisionUid == old.revisionUid
                                if (!untouched) throw e
                                problems += Problem(path, "rename refused (${e.javaClass.simpleName}), uploaded again")
                                // A rename must not fail forever: transfer it instead, then drop the old one.
                                upload(path, null)
                                // Without deletions the old file and its history stay, so it is not copied back.
                                if (propagateDeletions) {
                                    remote.trash(old.uid)
                                    nodes.remove(old.uid)
                                    base.remove(action.from)
                                    report = report.copy(trashed = report.trashed + 1)
                                }
                            }
                        }
                    }
                    if (path in settled && action !is Action.Conflict) report = report.copy(conflicts = report.conflicts + 1)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    problems += Problem(path, e.message ?: e.javaClass.simpleName)
                }
                if (counted) {
                    changes++
                    bytesDone += size(action)
                }
                if (++done % 10 == 0) store.save(state.copy(base = base.toMap(), remote = nodes.toMap()))
            }
        } finally {
            state = state.copy(base = base, remote = nodes)
            store.save(state)
        }
        return report.copy(problems = problems, unverified = unverified)
    }

    /** Drops new folders that no file is going into. */
    private fun withoutEmptyFolders(actions: List<Action>): List<Action> {
        val used = actions.filter {
            it is Action.Upload || it is Action.Download || it is Action.Conflict || it is Action.Replace ||
                it is Action.MoveLocal || it is Action.MoveRemote
        }.flatMap { parents(it.path) }.toSet()
        return actions.filterNot {
            (it is Action.CreateRemoteDir || it is Action.CreateLocalDir) && it.path !in used
        }
    }

    /** "a/photo.jpg" becomes "a/photo (conflict 20261225-231500).jpg". */
    private fun conflictName(path: String): String {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val copy = "${name.substring(0, dot)} (conflict $stamp)${name.substring(dot)}"
        return if (dir.isEmpty()) copy else "$dir/$copy"
    }
}
