package nl.pdsync.sync

sealed interface Action {
    val path: String
    data class CreateRemoteDir(override val path: String) : Action
    data class CreateLocalDir(override val path: String) : Action
    data class Upload(override val path: String) : Action
    data class Download(override val path: String) : Action
    data class Conflict(override val path: String) : Action
    /** Both changed and Drive leads: the phone's version is kept in the sync trash. */
    data class Replace(override val path: String) : Action
    /** Both sides already hold the same thing; only the base has to learn it. */
    data class Adopt(override val path: String) : Action
    data class TrashRemote(override val path: String) : Action
    data class TrashLocal(override val path: String) : Action
    data class Forget(override val path: String) : Action
    /** Renamed or moved on Drive: do the same on the phone. */
    data class MoveLocal(override val path: String, val from: String) : Action
    /** Renamed or moved on the phone: do the same on Drive. */
    data class MoveRemote(override val path: String, val from: String) : Action
}

data class Problem(val path: String, val reason: String)

/**
 * Three-way comparison of phone, Drive and the state after the last sync. Pure: it touches nothing.
 * [localSha1] is only asked for files whose size or time differ from the base.
 */
fun reconcile(
    local: Map<String, LocalEntry>,
    remote: Map<String, RemoteNode>,
    base: Map<String, BaseEntry>,
    localSha1: (String) -> String,
    problems: MutableList<Problem> = mutableListOf(),
): List<Action> {
    val actions = mutableListOf<Action>()
    for (path in (local.keys + remote.keys + base.keys).sorted()) {
        val l = local[path]
        val r = remote[path]
        val b = base[path]
        if (l != null && r != null && l.isDir != r.isDir) {
            problems += Problem(path, "file on one side, folder on the other")
            continue
        }
        if (b != null && (l?.isDir ?: b.isDir) != b.isDir) {
            problems += Problem(path, "changed between file and folder")
            continue
        }
        val isDir = l?.isDir ?: r?.isDir ?: b!!.isDir
        actions += if (isDir) {
            dirAction(path, l != null, r != null, b != null)
        } else {
            fileAction(path, l, r, b, localSha1)
        } ?: continue
    }
    return keepNeededParents(actions)
}

private fun dirAction(path: String, l: Boolean, r: Boolean, b: Boolean): Action? = when {
    l && r -> if (b) null else Action.Adopt(path)
    l -> if (b) Action.TrashLocal(path) else Action.CreateRemoteDir(path)
    r -> if (b) Action.TrashRemote(path) else Action.CreateLocalDir(path)
    else -> Action.Forget(path)
}

private fun fileAction(
    path: String,
    l: LocalEntry?,
    r: RemoteNode?,
    b: BaseEntry?,
    localSha1: (String) -> String,
): Action? {
    fun sameContent() = r?.sha1 != null && l?.size == r.size && localSha1(path) == r.sha1
    if (b == null) {
        return when {
            l != null && r != null -> if (sameContent()) Action.Adopt(path) else Action.Conflict(path)
            l != null -> Action.Upload(path)
            else -> Action.Download(path)
        }
    }
    val localChanged = l != null && (l.size != b.size || l.mtime != b.localMtime) &&
        (l.size != b.size || b.sha1 == null || localSha1(path) != b.sha1)
    val remoteChanged = r != null && r.revisionUid != b.revisionUid
    return when {
        l != null && r != null -> when {
            localChanged && remoteChanged -> if (sameContent()) Action.Adopt(path) else Action.Conflict(path)
            localChanged -> Action.Upload(path)
            remoteChanged -> Action.Download(path)
            // Only the timestamp moved: remember it, so the file is not hashed again.
            l.mtime != b.localMtime -> Action.Adopt(path)
            else -> null
        }
        // Edit beats delete.
        l != null -> if (localChanged) Action.Upload(path) else Action.TrashLocal(path)
        r != null -> if (remoteChanged) Action.Download(path) else Action.TrashRemote(path)
        else -> Action.Forget(path)
    }
}

/** A folder that is about to receive files must not be trashed: it is created again on the side that lost it. */
private fun keepNeededParents(actions: List<Action>): List<Action> {
    val neededRemote = actions.filter { it is Action.Upload || it is Action.CreateRemoteDir || it is Action.Conflict }
        .flatMap { parents(it.path) }.toSet()
    val neededLocal = actions.filter { it is Action.Download || it is Action.CreateLocalDir || it is Action.Conflict }
        .flatMap { parents(it.path) }.toSet()
    return actions.map {
        when {
            it is Action.TrashLocal && it.path in neededRemote -> Action.CreateRemoteDir(it.path)
            it is Action.TrashRemote && it.path in neededLocal -> Action.CreateLocalDir(it.path)
            else -> it
        }
    }
}

fun parents(path: String): List<String> {
    val parts = path.split('/')
    return (1 until parts.size).map { parts.take(it).joinToString("/") }
}
