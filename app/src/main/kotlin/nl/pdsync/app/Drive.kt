package nl.pdsync.app

import android.content.Context
import android.os.Environment
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import nl.pdsync.app.proton.DriveRemote
import nl.pdsync.app.proton.Keys
import nl.pdsync.app.proton.ProtonApi
import nl.pdsync.app.proton.SdkHttp
import nl.pdsync.app.proton.SessionStore
import nl.pdsync.app.proton.WebLogin
import nl.pdsync.sync.Conditions
import nl.pdsync.sync.FolderPair
import nl.pdsync.sync.Progress
import nl.pdsync.sync.Repeat
import nl.pdsync.sync.Report
import nl.pdsync.sync.Schedule
import nl.pdsync.sync.StateStore
import nl.pdsync.sync.SyncEngine
import nl.pdsync.sync.SyncState
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID

const val UNREADABLE = "Saved settings cannot be read. Restart the phone; if that does not help, sign out."

const val CANCELLED = "Cancelled. What was already transferred stays; the next sync continues."

private const val PIN_REFUSED =
    "Proton's certificate keys are not the expected ones. Try another network; if it stays, update the app."

/** Process-wide wiring: session, SDK client, settings and the one sync that may run at a time. */
object Drive {
    private lateinit var app: Context
    lateinit var sessions: SessionStore
        private set
    private lateinit var api: ProtonApi
    lateinit var webLogin: WebLogin
        private set
    private lateinit var vault: Vault
    private var remote: DriveRemote? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val clientLock = Mutex()

    /** Guards every change of the saved pairs. Never held during a sync; taken after [lock], not before. */
    private val pairsLock = Any()

    /** Counts the times a cancel was asked, so that it also reaches a run still waiting for its turn. */
    private val cancels = MutableStateFlow(0)

    /** Ends the running sync and drops the pairs still waiting; schedules stay. */
    fun cancelSync() = cancels.update { it + 1 }

    /** Empty when idle. Lives here so that a recreated activity does not lose a login in progress. */
    val loginStatus = MutableStateFlow("")
    private var loginRunning = false

    fun login(openBrowser: (String) -> Unit, onSignedIn: () -> Unit) {
        if (loginRunning) return
        loginRunning = true
        loginStatus.value = "Waiting for sign-in in the browser…"
        scope.launch(Dispatchers.Main) {
            loginStatus.value = try {
                webLogin.login(openBrowser)
                onSignedIn()
                ""
            } catch (e: Exception) {
                Log.w("PDSync", "Login failed: ${e.javaClass.simpleName}")
                "Sign-in failed: ${e.message}"
            } finally {
                loginRunning = false
            }
        }
    }

    private val prefs get() = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        vault = Vault(app)
        // Without the key the app must still start, to say so and to offer signing out.
        runCatching { encryptLeftovers() }.onFailure { Log.w("PDSync", "Cannot encrypt: ${it.javaClass.simpleName}") }
        sessions = SessionStore(app)
        api = ProtonApi(sessions)
        webLogin = WebLogin(api, sessions)
        runCatching { migrateInterval() }.onFailure { Log.w("PDSync", "Cannot migrate: ${it.javaClass.simpleName}") }
    }

    /** Encrypts what an earlier version wrote readable. */
    private fun encryptLeftovers() {
        val edit = prefs.edit().remove("lastResult")
        prefs.all.forEach { (name, value) ->
            val named = name == "pairs" || name.startsWith("result-")
            if (named && value is String && !vault.isSealed(value)) edit.putString(name, vault.seal(value))
        }
        edit.apply()
        File(app.filesDir, "state").listFiles().orEmpty().filter { it.name.endsWith(".json") }.forEach { file ->
            if (!vault.isSealed(file)) write(file, vault.seal(file.readText()))
        }
    }

    private fun write(file: File, text: String) {
        file.parentFile!!.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(text)
        check(temp.renameTo(file)) { "Cannot save the sync state" }
    }

    /** For the screen only. Anything that acts on the pairs uses [storedPairs], which does not hide a failure. */
    val pairs: List<FolderPair> get() = runCatching { storedPairs() }.getOrDefault(emptyList())

    /** True when pairs are saved but cannot be read, which is not the same as having none. */
    val unreadable: Boolean get() = runCatching { storedPairs() }.isFailure

    /** Throws when the Keystore cannot open the saved pairs. */
    fun storedPairs(): List<FolderPair> {
        prefs.getString("pairs", null)?.let { stored ->
            // Paths saved while the app was Dutch: the overlap check needs one spelling of the root.
            return Json.decodeFromString<List<FolderPair>>(vault.open(stored))
                .map { it.copy(remoteName = englishRoot(it.remoteName)) }
        }
        // The single pair of the first version: same folders, so the same history.
        val local = prefs.getString("local", null) ?: return emptyList()
        val uid = prefs.getString("remoteUid", null) ?: return emptyList()
        return listOf(FolderPair(local, uid, englishRoot(prefs.getString("remoteName", "") ?: "")))
    }

    private fun savePairs(value: List<FolderPair>) {
        prefs.edit().putString("pairs", vault.seal(Json.encodeToString(ListSerializer(FolderPair.serializer()), value)))
            .remove("local").remove("remoteUid").remove("remoteName").apply()
    }

    private fun englishRoot(path: String) =
        if (path.startsWith("Mijn bestanden")) "My files" + path.removePrefix("Mijn bestanden") else path

    /** Returns why the pair cannot be added, or null when it was. */
    suspend fun addPair(pair: FolderPair): String? = withContext(Dispatchers.IO) {
        synchronized(pairsLock) {
            val saved = runCatching { storedPairs() }.getOrElse { return@withContext UNREADABLE }
            try {
                // The saved tree also catches a folder that was moved inside another pair's folder after it was picked.
                val clash = saved.firstOrNull { it.overlaps(pair) || pair.remoteUid in stateStore(it).load().remote }
                if (clash != null) {
                    "Overlaps an existing pair (${clash.localPath} ↔ ${clash.remoteName}). " +
                        "Folders may not be the same or inside each other."
                } else {
                    // A leftover history would make the first run delete instead of merge.
                    stateFile(pair).delete()
                    savePairs(saved + pair)
                    null
                }
            } catch (e: Exception) {
                Log.w("PDSync", "Cannot add a pair: ${e.javaClass.simpleName}")
                "Cannot add the pair: the history of another pair cannot be read. Reset that pair's history first."
            }
        }
    }

    /** Stops syncing these folders. No file is touched, on either side. */
    suspend fun removePair(pair: FolderPair) = lock.withLock {
        if (!change { saved -> saved.filterNot { it.id == pair.id } }) return@withLock
        stateFile(pair).delete()
        prefs.edit().remove("result-${pair.id}").remove("totals-${pair.id}").apply()
        SyncWorker.cancelPair(app, pair.id)
    }

    /** Changes the saved pair, not a copy the screen may still hold; its history stays. */
    suspend fun updatePair(id: String, change: (FolderPair) -> FolderPair) = lock.withLock {
        change { saved -> saved.map { if (it.id == id) change(it) else it } }
    }

    /** Leaves the saved pairs as they are, and returns false, when they cannot be read. */
    private fun change(edit: (List<FolderPair>) -> List<FolderPair>): Boolean =
        runCatching { synchronized(pairsLock) { savePairs(edit(storedPairs())) } }
            .onFailure { Log.w("PDSync", "Cannot change the pairs: ${it.javaClass.simpleName}") }
            .isSuccess

    /** Forgets what was synced. The next run merges both sides again and deletes nothing. */
    suspend fun resetHistory(pair: FolderPair) = lock.withLock {
        stateFile(pair).delete()
        prefs.edit().remove("result-${pair.id}").remove("totals-${pair.id}").apply()
    }

    /** The pair being synced right now; [progress] is null while both sides are still being compared. */
    data class Running(val pairId: String, val progress: Progress? = null)

    val running = MutableStateFlow<Running?>(null)

    /** What the pair held after its last run: "12 files, 3 folders, 4.5 MB". */
    fun totals(pair: FolderPair): String = prefs.getString("totals-${pair.id}", "") ?: ""

    private fun saveTotals(pair: FolderPair) {
        val state = stateStore(pair).load()
        // With deletions off the history also keeps what was removed on one side: that is not in sync.
        val entries = state.base.filter { (path, entry) ->
            entry.nodeUid in state.remote && File(pair.localPath, path).exists()
        }.values
        val (folders, files) = entries.partition { it.isDir }
        val size = Formatter.formatShortFileSize(app, files.sumOf { it.size })
        prefs.edit().putString("totals-${pair.id}", "${files.size} files, ${folders.size} folders, $size").apply()
    }

    fun lastResult(pair: FolderPair): String =
        runCatching { vault.open(prefs.getString("result-${pair.id}", "") ?: "") }.getOrDefault("")

    /** Turns the one global interval of earlier versions into a schedule on every pair. */
    private fun migrateInterval() {
        val hours = prefs.getInt("intervalHours", 0)
        if (hours > 0) {
            val conditions = Conditions(
                anyNetwork = !prefs.getBoolean("wifiOnly", true),
                metered = !prefs.getBoolean("wifiOnly", true),
                charging = prefs.getBoolean("chargingOnly", false),
            )
            val start = System.currentTimeMillis()
            savePairs(storedPairs().map {
                val schedule = Schedule(
                    UUID.randomUUID().toString(), start = start, conditions = conditions,
                    repeat = if (hours == 24) Repeat.DAYS else Repeat.HOURS,
                    every = if (hours == 24) 1 else hours,
                )
                it.copy(schedules = it.schedules + schedule)
            })
        }
        prefs.edit().remove("intervalHours").remove("wifiOnly").remove("chargingOnly").apply()
    }

    suspend fun remote(): DriveRemote = clientLock.withLock {
        remote?.let { return it }
        val session = sessions.load() ?: error("Not signed in")
        val clientUid = prefs.getString("clientUid", null)
            ?: "pdsync-${UUID.randomUUID()}".also { prefs.edit().putString("clientUid", it).apply() }
        DriveRemote.create(
            scope, session.uid, clientUid, SdkHttp(api, sessions), Keys(api, sessions),
            File(app.filesDir, "state/thumbnails.busy"),
        )
            .also { remote = it }
    }

    /** Signs out here and at Proton; the phone is cleared also when Proton cannot be reached. */
    suspend fun logout() = withContext(NonCancellable + Dispatchers.IO) {
        cancelSync()
        lock.withLock {
            var revoked = false
            try {
                SyncWorker.cancelSchedules(app)
                remote?.close()
                revoked = api.revoke()
            } catch (e: Exception) {
                Log.w("PDSync", "Sign-out: ${e.javaClass.simpleName}")
            } finally {
                remote = null
                sessions.clear()
                File(app.filesDir, "state").deleteRecursively()
                synchronized(pairsLock) {
                    prefs.edit().clear().apply()
                    vault.forget()
                }
                Log.i("PDSync", if (revoked) "Session revoked" else "Session not revoked")
                loginStatus.value = if (revoked) "" else
                    "Signed out on this phone, but Proton did not confirm it. End this session at " +
                        "account.proton.me under Settings, Security."
            }
        }
    }

    /** [failed] covers everything the user may need to act on, also a paused deletion or a skipped file. */
    class Outcome(
        val pair: FolderPair,
        val text: String,
        val failed: Boolean,
        /** [text] for a notification: without file names, which could show on the lock screen. */
        val notice: String,
    )

    /**
     * Syncs the pairs that [select] picks, one after another; one that fails does not stop the others.
     * [conditions] says when each may run; a pair whose conditions are not met is reported as skipped.
     * [allowMassDeleteFor] is the id of the one pair whose pending deletions were confirmed.
     */
    suspend fun sync(
        select: (FolderPair) -> Boolean,
        conditions: (FolderPair) -> Conditions,
        allowMassDeleteFor: String? = null,
    ): List<Outcome> {
        val asked = cancels.value
        return withContext(Dispatchers.IO) {
            lock.withLock {
                val outcomes = mutableListOf<Outcome>()
                for (pair in storedPairs().filter(select)) {
                    if (cancels.value != asked) break
                    var failed = false
                    // Set where the result can hold file names.
                    var notice: String? = null
                    val blocked = app.blockedBy(conditions(pair))
                    val result = if (blocked != null) {
                        "Skipped: $blocked."
                    } else {
                        running.value = Running(pair.id)
                        api.pinRefused = false
                        val started = System.currentTimeMillis()
                        try {
                            // Without it Android lists only part of a folder, and the rest would look deleted.
                            check(Environment.isExternalStorageManager()) { "No access to all files" }
                            val report = cancellable(asked) {
                                SyncEngine(
                                    remote(), stateStore(pair), File(pair.localPath), pair.remoteUid,
                                    mode = pair.mode, propagateDeletions = pair.deletions,
                                    conflictPolicy = pair.conflicts, filters = pair.filters,
                                    emptyFolders = pair.emptyFolders, trashDays = pair.trashDays,
                                    onProgress = { running.value = Running(pair.id, it) },
                                ).sync(allowMassDelete = pair.id == allowMassDeleteFor)
                            }
                            failed = report.blockedDeletions > 0 || report.problems.isNotEmpty()
                            saveTotals(pair)
                            val seconds = (System.currentTimeMillis() - started) / 1000
                            notice = report.notice { Formatter.formatShortFileSize(app, it) }
                            report.summary { Formatter.formatShortFileSize(app, it) } +
                                "\nTook ${DateUtils.formatElapsedTime(seconds)}"
                        } catch (e: CancellationException) {
                            // Stopped by Android: pass it on. Stopped by the user: say so.
                            currentCoroutineContext().ensureActive()
                            if (cancels.value == asked) throw e
                            runCatching { saveTotals(pair) }
                            CANCELLED
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            // A cancel can also surface as an ordinary failure.
                            if (cancels.value != asked) {
                                runCatching { saveTotals(pair) }
                                CANCELLED
                            } else {
                                Log.w("PDSync", "Sync failed: ${e.javaClass.simpleName}")
                                failed = true
                                notice = "Sync failed. Open PDSync for details."
                                "Failed: ${e.message ?: e.javaClass.simpleName}"
                            }
                        } finally {
                            running.value = null
                        }
                    }
                    // The SDK turns a refused certificate into a general connection error.
                    val text = if (failed && api.pinRefused) "$PIN_REFUSED\n$result" else result
                    val time = DateFormat.getDateTimeInstance().format(Date())
                    prefs.edit().putString("result-${pair.id}", vault.seal("$time\n$text")).apply()
                    val short = notice ?: result
                    outcomes += Outcome(
                        pair, text, failed, if (failed && api.pinRefused) "$PIN_REFUSED\n$short" else short,
                    )
                }
                outcomes
            }
        }
    }

    /** Runs [block] until it ends or a cancel is asked after [asked]. */
    private suspend fun <T> cancellable(asked: Int, block: suspend () -> T): T = coroutineScope {
        val work = async { block() }
        val watcher = launch {
            cancels.first { it != asked }
            work.cancel()
        }
        try {
            work.await()
        } finally {
            watcher.cancel()
        }
    }

    // Keyed on both folders: the history of one pair must never drive deletions in another.
    private fun stateFile(pair: FolderPair) = File(app.filesDir, "state/${pair.id}.json")

    private fun stateStore(pair: FolderPair) = object : StateStore {
        val file = stateFile(pair)

        // A damaged file must stop the sync, not silently start over.
        override fun load() =
            if (file.exists()) Json.decodeFromString<SyncState>(vault.open(file.readText())) else SyncState()

        override fun save(state: SyncState) = write(file, vault.seal(Json.encodeToString(SyncState.serializer(), state)))
    }
}

fun Report.summary(size: (Long) -> String): String = buildString {
    if (blockedDeletions > 0) {
        append("Paused: $blockedDeletions deletions are waiting for confirmation.")
    } else {
        append("$uploaded uploaded (${size(uploadedBytes)}), $downloaded downloaded (${size(downloadedBytes)}), ")
        append("$moved moved, $trashed to trash, $conflicts conflicts.")
    }
    problems.take(10).forEach { append("\n• ${it.path}: ${it.reason}") }
    if (problems.size > 10) append("\n… and ${problems.size - 10} more")
    if (unverified.isNotEmpty()) {
        append("\nWarning: ${unverified.size} with a signature that could not be verified:")
        unverified.take(10).forEach { append("\n• $it") }
        if (unverified.size > 10) append("\n… and ${unverified.size - 10} more")
    }
}

/** The summary as counts only. */
fun Report.notice(size: (Long) -> String): String = buildString {
    append(copy(problems = emptyList(), unverified = emptyList()).summary(size))
    if (problems.isNotEmpty()) append("\n${problems.size} need attention.")
    if (unverified.isNotEmpty()) append("\n${unverified.size} with an unverified signature.")
    if (problems.isNotEmpty() || unverified.isNotEmpty()) append(" Open PDSync for details.")
}

/** By bytes when there is something to transfer, otherwise by number of changes. */
val Progress.fraction: Float
    get() = (if (bytesTotal > 0) bytesDone.toFloat() / bytesTotal else done.toFloat() / total.coerceAtLeast(1))
        .coerceIn(0f, 1f)

fun Progress.describe(context: Context): String {
    val sent = Formatter.formatShortFileSize(context, bytesDone)
    val all = Formatter.formatShortFileSize(context, bytesTotal)
    return "Change ${done + 1} of $total, $sent of $all"
}
