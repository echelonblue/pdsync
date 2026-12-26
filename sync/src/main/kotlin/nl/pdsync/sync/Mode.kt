package nl.pdsync.sync

enum class SyncMode { BIDIRECTIONAL, UPLOAD, DOWNLOAD }

/** Two-way only: what happens to a file that changed on both sides. */
enum class ConflictPolicy { KEEP_BOTH, PHONE_WINS, DRIVE_WINS }

/**
 * Narrows the two-way plan to what a pair allows.
 *
 * One-way: only the destination is written. The source wins a conflict, and something removed from the
 * destination is put back. A destination-only change is left alone until the source changes too.
 *
 * [deletions] off: a removal on one side is not repeated on the other. The base entry stays, so the file is
 * not copied back either (two-way). A proven rename or move removes nothing and is followed either way.
 *
 * [conflicts] decides two-way conflicts. It does not touch "edited on one side, removed on the other": there
 * the edit always wins.
 */
fun applyMode(
    actions: List<Action>,
    mode: SyncMode,
    deletions: Boolean,
    conflicts: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    isDir: (String) -> Boolean,
): List<Action> =
    actions.mapNotNull { action ->
        val path = action.path
        when (action) {
            is Action.Adopt, is Action.Forget -> action
            is Action.Upload, is Action.CreateRemoteDir -> action.takeIf { mode != SyncMode.DOWNLOAD }
            is Action.Download, is Action.Replace, is Action.CreateLocalDir -> action.takeIf { mode != SyncMode.UPLOAD }
            is Action.Conflict -> when (mode) {
                SyncMode.BIDIRECTIONAL -> when (conflicts) {
                    ConflictPolicy.KEEP_BOTH -> action
                    ConflictPolicy.PHONE_WINS -> Action.Upload(path)
                    ConflictPolicy.DRIVE_WINS -> Action.Replace(path)
                }
                SyncMode.UPLOAD -> Action.Upload(path)
                SyncMode.DOWNLOAD -> Action.Replace(path)
            }
            // Removed on Drive.
            is Action.TrashLocal -> when {
                mode == SyncMode.UPLOAD -> if (isDir(path)) Action.CreateRemoteDir(path) else Action.Upload(path)
                else -> action.takeIf { deletions }
            }
            // Removed on the phone.
            is Action.TrashRemote -> when {
                mode == SyncMode.DOWNLOAD -> if (isDir(path)) Action.CreateLocalDir(path) else Action.Download(path)
                else -> action.takeIf { deletions }
            }
            is Action.MoveLocal -> action.takeIf { mode != SyncMode.UPLOAD }
            is Action.MoveRemote -> action.takeIf { mode != SyncMode.DOWNLOAD }
        }
    }
