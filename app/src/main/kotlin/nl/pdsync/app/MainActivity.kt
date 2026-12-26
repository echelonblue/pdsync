package nl.pdsync.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.pdsync.sync.ConflictPolicy
import nl.pdsync.sync.FolderPair
import nl.pdsync.sync.SyncMode
import java.io.File

private class Folder(val name: String, val id: String)

class MainActivity : ComponentActivity() {
    // Increased to redraw from stored settings and permissions.
    private var version by mutableIntStateOf(0)

    private val storage get() = Environment.getExternalStorageDirectory().absolutePath

    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Drive.init(this)
        SyncWorker.ensureScheduled(this)
        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            PDSyncTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) { Screen() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        version++
    }

    @Composable
    private fun Screen() {
        val current = version
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.logo), contentDescription = null, Modifier.size(40.dp))
            Text("PDSync", style = MaterialTheme.typography.headlineMedium)
        }
        val loggedIn = remember(current) { Drive.sessions.load() != null }
        if (!loggedIn) Login() else Main(current)
    }

    /** Under the login screen and the pair overview, not under a pair's settings. */
    @Composable
    private fun Footer() {
        ThemeSetting()
        Text(
            "Disclaimer: this is a third-party application not officially supported by Proton.\n" +
                "Logo: \"Quark structure proton\" by Arpad Horvath, CC BY-SA 2.5.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }

    @Composable
    private fun ThemeSetting() {
        // A change that alters day or night recreates the activity; the other ones only move the selection.
        var choice by remember { mutableStateOf(themeChoice) }
        Text("Theme", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeChoice.entries.forEach {
                FilterChip(choice == it, { choice = it; themeChoice = it }, { Text(it.label) })
            }
        }
    }

    @Composable
    private fun Login() {
        Text("You sign in through your browser at account.proton.me. Your password never enters this app.")
        val status by Drive.loginStatus.collectAsState()
        Button(onClick = {
            val context = applicationContext
            // A tab inside this app's task, so that returning to the app also closes the sign-in page.
            val back = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Drive.login(
                openBrowser = { CustomTabsIntent.Builder().build().launchUrl(this@MainActivity, Uri.parse(it)) },
                onSignedIn = { context.startActivity(back) },
            )
        }) { Text("Sign in to Proton") }
        if (status.isNotEmpty()) Text(status)
        LaunchedEffect(status) { if (status.isEmpty()) version++ }
        Footer()
    }

    @Composable
    private fun Main(current: Int) {
        if (!Environment.isExternalStorageManager()) {
            Text("Grant access to all files, otherwise the app cannot read your folders.")
            Button(onClick = {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
                )
            }) { Text("Grant access") }
            Footer()
            return
        }
        val pairs = remember(current) { Drive.pairs }
        val scope = rememberCoroutineScope()

        // Observed, not polled: nothing runs while nothing changes.
        val manager = remember { WorkManager.getInstance(this) }
        val manual by remember { manager.getWorkInfosForUniqueWorkFlow(SyncWorker.NOW) }.collectAsState(emptyList())
        val scheduled by remember { manager.getWorkInfosByTagFlow(SyncWorker.SCHEDULED) }.collectAsState(emptyList())
        // A scheduled job is waiting nearly all the time; only a running one counts.
        val running = manual.any { !it.state.isFinished } || scheduled.any { it.state == WorkInfo.State.RUNNING }

        var opened by rememberSaveable { mutableStateOf<String?>(null) }
        val open = pairs.firstOrNull { it.id == opened }
        if (open != null) {
            BackHandler { opened = null }
            PairScreen(
                open, storage, running,
                save = { change -> scope.launch { Drive.updatePair(open.id, change); version++ } },
                onReset = { scope.launch { Drive.resetHistory(open); version++ } },
                onRemove = { scope.launch { Drive.removePair(open); opened = null; version++ } },
                onClose = { opened = null },
            )
            return
        }

        if (remember(current) { Drive.unreadable }) {
            Text(UNREADABLE, color = MaterialTheme.colorScheme.error)
        } else {
            if (pairs.isEmpty()) Text("No folder pairs yet.")
            pairs.forEach { pair -> key(pair.id) { PairCard(pair, running, current) { opened = pair.id } } }

            NewPair()
        }

        if (pairs.isNotEmpty()) {
            Button(enabled = !running, onClick = { SyncWorker.now(this) }) {
                Text(if (running) "Syncing…" else "Sync all")
            }
        }

        TextButton(enabled = !running, onClick = {
            scope.launch {
                Drive.logout()
                version++
            }
        }) { Text("Sign out") }
        Footer()
    }

    @Composable
    private fun PairCard(pair: FolderPair, running: Boolean, current: Int, onOpen: () -> Unit) {
        val result = remember(current, running) { Drive.lastResult(pair) }
        var confirm by remember { mutableStateOf(false) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Phone: ${pair.localPath.removePrefix(storage)}")
                Text("Drive: ${pair.remoteName}")
                val totals = remember(current, running) { Drive.totals(pair) }
                if (totals.isNotEmpty()) Text("In sync: $totals", style = MaterialTheme.typography.bodySmall)
                val active by Drive.running.collectAsState()
                active?.takeIf { it.pairId == pair.id }?.let { SyncStatus(it) }
                if (result.isNotEmpty()) Text(result, style = MaterialTheme.typography.bodySmall)
                if ("Paused:" in result && !running) {
                    OutlinedButton(onClick = { confirm = true }) { Text("Allow deletions") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(enabled = !running, onClick = { SyncWorker.now(this@MainActivity, pair.id) }) { Text("Sync now") }
                    OutlinedButton(onClick = onOpen) { Text("Settings") }
                }
            }
        }
        if (confirm) {
            Confirm(
                "Deleted files go to the Drive trash or to .pdsync-trash in the phone folder. Continue?",
                onYes = { confirm = false; SyncWorker.now(this, pair.id, allowMassDelete = true) },
                onNo = { confirm = false },
            )
        }
    }

    @Composable
    private fun SyncStatus(active: Drive.Running) {
        // Scanning cannot be interrupted, so ending can take a moment.
        var cancelling by remember(active.pairId) { mutableStateOf(false) }
        OutlinedButton(enabled = !cancelling, onClick = { cancelling = true; Drive.cancelSync() }) {
            Text(if (cancelling) "Cancelling…" else "Cancel sync")
        }
        val progress = active.progress
        if (progress == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Comparing phone and Drive…", style = MaterialTheme.typography.bodySmall)
            return
        }
        LinearProgressIndicator({ progress.fraction }, Modifier.fillMaxWidth())
        Text("${progress.describe(this)}\n${progress.current}", style = MaterialTheme.typography.bodySmall)
    }

    @Composable
    private fun NewPair() {
        val scope = rememberCoroutineScope()
        var open by remember { mutableStateOf(false) }
        var local by remember { mutableStateOf<String?>(null) }
        var remote by remember { mutableStateOf<Folder?>(null) }
        var picking by remember { mutableStateOf("") }
        var refused by remember { mutableStateOf("") }
        var mode by remember { mutableStateOf(SyncMode.BIDIRECTIONAL) }
        var deletions by remember { mutableStateOf(false) }
        var conflicts by remember { mutableStateOf(ConflictPolicy.KEEP_BOTH) }

        fun reset() {
            mode = SyncMode.BIDIRECTIONAL
            deletions = false
            conflicts = ConflictPolicy.KEEP_BOTH
            open = false
            local = null
            remote = null
            refused = ""
        }

        if (!open) {
            OutlinedButton(onClick = { open = true }) { Text("Add folder pair") }
            return
        }
        Text("New pair", style = MaterialTheme.typography.titleMedium)
        Text("Phone folder: ${local?.removePrefix(storage) ?: "not chosen"}")
        OutlinedButton(onClick = { picking = "local" }) { Text("Choose phone folder") }
        Text("Drive folder: ${remote?.name ?: "not chosen"}")
        OutlinedButton(onClick = { picking = "remote" }) { Text("Choose Drive folder") }
        ModeSettings(mode, deletions, enabled = true) { m, d -> mode = m; deletions = d }
        if (mode == SyncMode.BIDIRECTIONAL) ConflictSettings(conflicts, enabled = true) { conflicts = it }
        if (refused.isNotEmpty()) Text(refused, color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(enabled = local != null && remote != null, onClick = {
                val pair = FolderPair(local!!, remote!!.id, remote!!.name, mode, deletions, conflicts)
                scope.launch {
                    val why = Drive.addPair(pair)
                    if (why == null) {
                        reset()
                        version++
                    } else {
                        refused = why
                    }
                }
            }) { Text("Add") }
            TextButton(onClick = { reset() }) { Text("Cancel") }
        }

        if (picking == "local") {
            FolderPicker(
                root = Folder("Internal storage", storage),
                children = { folder ->
                    File(folder.id).listFiles().orEmpty()
                        .filter { it.isDirectory && !it.name.startsWith(".") && it.name != "Android" }
                        .map { Folder(it.name, it.absolutePath) }
                },
                onPick = { folder, _ -> local = folder.id; picking = ""; refused = "" },
                onClose = { picking = "" },
                create = { parent, name ->
                    // A dot would hide the new folder from this picker.
                    require(!name.startsWith(".") && '/' !in name) { "A name cannot start with a dot or contain /" }
                    val folder = File(parent.id, name)
                    require(!folder.exists()) { "\"$name\" already exists" }
                    check(folder.mkdir()) { "Cannot create \"$name\": the phone does not allow this name here" }
                    Folder(name, folder.absolutePath)
                },
            )
        }
        if (picking == "remote") {
            var root by remember { mutableStateOf<Folder?>(null) }
            var error by remember { mutableStateOf("") }
            LaunchedEffect(Unit) {
                try {
                    root = withContext(Dispatchers.IO) { Folder("My files", Drive.remote().myFiles()) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = "Cannot open Drive: ${e.message}"
                }
            }
            if (error.isNotEmpty()) Text(error)
            root?.let { start ->
                FolderPicker(
                    root = start,
                    children = { folder ->
                        Drive.remote().children(folder.id).filter { it.isDir && it.name != null }
                            .map { Folder(it.name!!, it.uid) }
                    },
                    onPick = { folder, path -> remote = Folder(path, folder.id); picking = ""; refused = "" },
                    onClose = { picking = "" },
                )
            }
        }
    }

    @Composable
    private fun FolderPicker(
        root: Folder,
        children: suspend (Folder) -> List<Folder>,
        onPick: (Folder, String) -> Unit,
        onClose: () -> Unit,
        /** Offers "New folder" when given; throws with the reason when it cannot. */
        create: ((parent: Folder, name: String) -> Folder)? = null,
    ) {
        var trail by remember { mutableStateOf(listOf(root)) }
        var folders by remember { mutableStateOf<List<Folder>?>(null) }
        var error by remember { mutableStateOf("") }
        val here = trail.last()
        LaunchedEffect(here.id) {
            folders = null
            error = ""
            try {
                folders = withContext(Dispatchers.IO) { children(here).sortedBy { it.name.lowercase() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Cannot read the folder"
            }
        }
        // Null while no new folder is being named; a level change drops what was typed.
        var newName by remember(here.id) { mutableStateOf<String?>(null) }
        var refused by remember(here.id) { mutableStateOf("") }
        val path = trail.joinToString("/") { it.name }
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(path, style = MaterialTheme.typography.titleSmall) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    if (trail.size > 1) Entry("..") { trail = trail.dropLast(1) }
                    if (error.isNotEmpty()) Text(error) else if (folders == null) Text("Loading…")
                    folders?.forEach { folder -> Entry(folder.name) { trail = trail + folder } }
                    if (create != null) TextButton({ newName = "" }) { Text("+ New folder") }
                }
            },
            // The top level itself cannot be picked: syncing everything is never what was meant.
            confirmButton = { TextButton({ onPick(here, path) }, enabled = trail.size > 1) { Text("Use this folder") } },
            dismissButton = { TextButton(onClose) { Text("Cancel") } },
        )
        val typed = newName
        if (create != null && typed != null) {
            AlertDialog(
                onDismissRequest = { newName = null },
                title = { Text("New folder in ${here.name}", style = MaterialTheme.typography.titleSmall) },
                text = {
                    Column {
                        OutlinedTextField(
                            typed, { newName = it; refused = "" },
                            Modifier.fillMaxWidth(), label = { Text("Folder name") }, singleLine = true,
                        )
                        if (refused.isNotEmpty()) Text(refused, color = MaterialTheme.colorScheme.error)
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = typed.isNotBlank(),
                        // Opens the new folder, so that "Use this folder" picks it.
                        onClick = {
                            try {
                                trail = trail + create(here, typed.trim())
                            } catch (e: Exception) {
                                refused = e.message ?: "Cannot create the folder"
                            }
                        },
                    ) { Text("Create") }
                },
                dismissButton = { TextButton({ newName = null }) { Text("Cancel") } },
            )
        }
    }

    @Composable
    private fun Entry(name: String, onClick: () -> Unit) {
        Text(name, Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp))
    }
}
