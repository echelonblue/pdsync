package nl.pdsync.sync

/**
 * Turns "trash here, transfer there" into a rename where both are provably the same file. Anything doubtful
 * stays a transfer plus a delete.
 */
fun detectMoves(
    actions: List<Action>,
    local: Map<String, LocalEntry>,
    remote: Map<String, RemoteNode>,
    base: Map<String, BaseEntry>,
    localSha1: (String) -> String,
    onPhone: Boolean = true,
    onDrive: Boolean = true,
): List<Action> {
    val moves = mutableMapOf<String, Action>() // new path to the move that replaces its transfer
    val gone = mutableSetOf<String>()

    // Moved on Drive: the node keeps its id, so this is exact.
    val downloads = actions.filterIsInstance<Action.Download>().filter { it.path !in base }
        .associateBy { remote.getValue(it.path).uid }
    for (trash in if (onDrive) actions.filterIsInstance<Action.TrashLocal>() else emptyList()) {
        val old = base[trash.path]?.takeIf { !it.isDir } ?: continue
        val target = downloads[old.nodeUid] ?: continue
        if (remote.getValue(target.path).revisionUid != old.revisionUid) continue
        moves[target.path] = Action.MoveLocal(target.path, trash.path)
        gone += trash.path
    }

    // Moved on the phone: a rename keeps size and time; only such candidates are hashed.
    val uploads = actions.filterIsInstance<Action.Upload>().filter { it.path !in base && it.path !in remote }
    val trashed = actions.filterIsInstance<Action.TrashRemote>().filter { onPhone }
        .filter { base[it.path]?.let { b -> !b.isDir && b.size > 0 && b.sha1 != null } == true }
    val candidates = trashed.associate { trash ->
        val old = base.getValue(trash.path)
        trash.path to uploads.map { it.path }.filter {
            val file = local.getValue(it)
            file.size == old.size && file.mtime == old.localMtime && localSha1(it) == old.sha1
        }
    }
    val claims = candidates.values.flatten().groupingBy { it }.eachCount()
    for ((from, targets) in candidates) {
        val to = targets.singleOrNull() ?: continue
        if (claims[to] != 1) continue
        moves[to] = Action.MoveRemote(to, from)
        gone += from
    }

    return actions.filterNot { it.path in gone && (it is Action.TrashLocal || it is Action.TrashRemote) }
        .map { moves[it.path] ?: it }
}

/** How many removals the user should be asked about: a folder that merely empties because of moves is not one. */
fun countDeletions(actions: List<Action>): Int {
    val trash = actions.filter { it is Action.TrashLocal || it is Action.TrashRemote }
    val movedFrom = actions.mapNotNull {
        when (it) {
            is Action.MoveLocal -> it.from
            is Action.MoveRemote -> it.from
            else -> null
        }
    }
    return trash.count { action ->
        val inside = action.path + "/"
        val emptiedByMove = movedFrom.any { it.startsWith(inside) } && trash.none { it.path.startsWith(inside) }
        !emptiedByMove
    }
}
