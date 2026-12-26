package nl.pdsync.sync

/** Keeps the cached copy of the remote folder current: one full scan, after that only events. */
class RemoteTree(private val remote: Remote) {

    suspend fun refresh(state: SyncState, rootUid: String): SyncState {
        val cursor = state.cursor
        val scope = state.scopeId
        if (state.rootUid != rootUid || cursor == null || scope == null || !state.signaturesNoted) {
            return scan(state, rootUid)
        }

        val nodes = state.remote.toMutableMap()
        val changed = linkedSetOf<String>()
        var last: String = cursor
        for (event in remote.events(scope, cursor)) {
            last = event.cursor
            when (event) {
                is RemoteEvent.ContinuityLost -> return scan(state, rootUid)
                is RemoteEvent.AccessLost -> error("Access to the Drive folder was lost")
                is RemoteEvent.Advanced -> Unit
                is RemoteEvent.Deleted -> {
                    check(event.uid != rootUid) { "The Drive folder was deleted" }
                    removeSubtree(nodes, event.uid)
                }
                is RemoteEvent.Changed ->
                    if (event.uid == rootUid || event.uid in nodes || event.parentUid == rootUid ||
                        event.parentUid in nodes || event.parentUid in changed
                    ) changed += event.uid
            }
        }
        if (changed.isNotEmpty()) apply(nodes, rootUid, changed.toList())
        return state.copy(remote = nodes, cursor = last)
    }

    private suspend fun apply(nodes: MutableMap<String, RemoteNode>, rootUid: String, uids: List<String>) {
        val found = remote.nodes(uids).associateBy { it.uid }
        check(rootUid !in uids || rootUid in found) { "The Drive folder was deleted or trashed" }
        uids.filter { it != rootUid && it !in found }.forEach { removeSubtree(nodes, it) }
        val newFolders = mutableListOf<String>()
        var pending = found.values.filter { it.uid != rootUid }
        // Parents first: a folder and its content can arrive in the same batch.
        while (pending.isNotEmpty()) {
            val (ready, waiting) = pending.partition { it.parentUid == rootUid || it.parentUid in nodes }
            if (ready.isEmpty()) {
                waiting.forEach { removeSubtree(nodes, it.uid) } // moved out of the synced folder
                break
            }
            for (node in ready) {
                if (node.isDir && node.uid !in nodes) newFolders += node.uid
                nodes[node.uid] = node
            }
            pending = waiting
        }
        // A folder that was moved or restored brings content that has no events of its own.
        newFolders.forEach { walk(nodes, it) }
    }

    private suspend fun scan(state: SyncState, rootUid: String): SyncState {
        val scope = remote.scopeOf(rootUid)
        // Taken before the scan, so changes made during it are replayed afterwards.
        val cursor = remote.latestCursor(scope)
        val nodes = mutableMapOf<String, RemoteNode>()
        walk(nodes, rootUid)
        val base = if (state.rootUid == rootUid) state.base else emptyMap()
        return SyncState(base, nodes, rootUid, scope, cursor, signaturesNoted = true)
    }

    private suspend fun walk(nodes: MutableMap<String, RemoteNode>, folderUid: String) {
        val queue = ArrayDeque(listOf(folderUid))
        while (queue.isNotEmpty()) {
            for (node in remote.children(queue.removeFirst())) {
                nodes[node.uid] = node
                if (node.isDir) queue += node.uid
            }
        }
    }

    private fun removeSubtree(nodes: MutableMap<String, RemoteNode>, uid: String) {
        val byParent = nodes.values.groupBy { it.parentUid }
        val queue = ArrayDeque(listOf(uid))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            byParent[next]?.forEach { queue += it.uid }
            nodes.remove(next)
        }
    }
}

private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")

fun isUsableName(name: String) =
    name.isNotEmpty() && name != "." && name != ".." && !ILLEGAL.containsMatchIn(name) &&
        !name.startsWith(".pdsync-", ignoreCase = true) && name.toByteArray().size <= 255

data class RemoteView(
    val byPath: Map<String, RemoteNode>,
    /** Paths that exist on Drive but cannot be represented on the phone. */
    val blocked: Set<String>,
    val unreadableNames: Boolean,
    val problems: List<Problem>,
)

fun remoteView(nodes: Map<String, RemoteNode>, rootUid: String): RemoteView {
    val byParent = nodes.values.groupBy { it.parentUid }
    val byPath = mutableMapOf<String, RemoteNode>()
    val blocked = mutableSetOf<String>()
    val problems = mutableListOf<Problem>()
    var unreadable = false
    val queue = ArrayDeque(listOf(rootUid to ""))
    while (queue.isNotEmpty()) {
        val (uid, prefix) = queue.removeFirst()
        // Phone storage ignores case, so "a" and "A" would overwrite each other.
        val groups = byParent[uid].orEmpty().groupBy { it.name?.lowercase() }
        for ((key, group) in groups) {
            if (key == null) {
                unreadable = true
                problems += Problem(prefix, "${group.size} name(s) cannot be decrypted")
                continue
            }
            val node = group.first()
            val name = node.name!!
            if (group.size > 1 || !isUsableName(name)) {
                group.forEach { blocked += prefix + it.name }
                problems += Problem(prefix + name, if (group.size > 1) "duplicate name (case ignored)" else "name not allowed on Android")
                continue
            }
            byPath[prefix + name] = node
            if (node.isDir) queue += node.uid to "$prefix$name/"
        }
    }
    return RemoteView(byPath, blocked, unreadable, problems)
}
