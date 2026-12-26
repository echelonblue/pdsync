package nl.pdsync.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import nl.pdsync.sync.Conditions
import nl.pdsync.sync.ConflictPolicy
import nl.pdsync.sync.Filter
import nl.pdsync.sync.FilterCondition
import nl.pdsync.sync.FolderPair
import nl.pdsync.sync.Repeat
import nl.pdsync.sync.Schedule
import nl.pdsync.sync.SyncMode
import nl.pdsync.sync.nextRun
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.UUID

private enum class Tab(val title: String) {
    GENERAL("General"), SCHEDULING("Scheduling"), OPTIONS("Sync options"), CONNECTION("Connection"), FILTERS("Filters")
}

private fun time(millis: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

private val FilterCondition.label
    get() = when (this) {
        FilterCondition.FOLDER_NAME_EQUALS -> "Folder name equals"
        FilterCondition.FOLDER_NAME_CONTAINS -> "Folder name contains"
        FilterCondition.FILE_NAME_EQUALS -> "File name equals"
        FilterCondition.FILE_NAME_CONTAINS -> "File name contains"
        FilterCondition.FILE_NAME_STARTS_WITH -> "File name starts with"
        FilterCondition.FILE_NAME_ENDS_WITH -> "File name ends with"
    }

private fun Schedule.describe(): String {
    val unit = when (repeat) {
        Repeat.HOURS -> "hour"
        Repeat.DAYS -> "day"
        Repeat.WEEKS -> "week"
    }
    return if (every == 1) "Every $unit" else "Every $every ${unit}s"
}

/** The settings of one pair. [save] applies a change to the saved pair. */
@Composable
fun PairScreen(
    pair: FolderPair,
    storage: String,
    running: Boolean,
    save: ((FolderPair) -> FolderPair) -> Unit,
    onReset: () -> Unit,
    onRemove: () -> Unit,
    onClose: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.GENERAL) }
    TextButton(onClose) { Text("‹ All folder pairs") }
    Text("Phone: ${pair.localPath.removePrefix(storage)}")
    Text("Drive: ${pair.remoteName}")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tab.entries.forEach { FilterChip(tab == it, { tab = it }, { Text(it.title) }) }
    }
    when (tab) {
        Tab.GENERAL -> General(pair, running, save, onReset, onRemove)
        Tab.SCHEDULING -> Scheduling(pair, running, save)
        Tab.OPTIONS -> Options(pair, running, save)
        Tab.CONNECTION -> {
            Note("Used for a sync you start by hand. Each schedule has its own connection settings.")
            ConditionSettings(pair.manual, enabled = !running) { changed -> save { it.copy(manual = changed) } }
        }
        Tab.FILTERS -> Filters(pair, running, save)
    }
}

@Composable
private fun General(
    pair: FolderPair,
    running: Boolean,
    save: ((FolderPair) -> FolderPair) -> Unit,
    onReset: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirmDeletions by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    ModeSettings(pair.mode, pair.deletions, enabled = !running) { mode, deletions ->
        if (deletions && !pair.deletions) confirmDeletions = true
        save { it.copy(mode = mode, deletions = deletions && pair.deletions) }
    }
    if (pair.mode == SyncMode.BIDIRECTIONAL) {
        ConflictSettings(pair.conflicts, enabled = !running) { policy -> save { it.copy(conflicts = policy) } }
    }
    OutlinedButton(enabled = !running, onClick = { reset = true }) { Text("Reset history") }
    TextButton(enabled = !running, onClick = { remove = true }) { Text("Remove pair") }

    if (confirmDeletions) {
        Confirm(
            "Files you deleted earlier will now be removed on the other side too (via trash). Continue?",
            onYes = { save { it.copy(deletions = true) }; confirmDeletions = false },
            onNo = { confirmDeletions = false },
        )
    }
    if (reset) {
        Confirm(
            "Forget what was synced? The next run compares both sides again and deletes nothing. Files deleted " +
                "earlier can come back" +
                (if (pair.conflicts == ConflictPolicy.KEEP_BOTH && pair.mode == SyncMode.BIDIRECTIONAL) "."
                else ", and files that differ are replaced by the leading side."),
            onYes = { reset = false; onReset() },
            onNo = { reset = false },
        )
    }
    if (remove) {
        Confirm(
            "Stop syncing these folders? Files stay on both sides.",
            onYes = { remove = false; onRemove() },
            onNo = { remove = false },
        )
    }
}

@Composable
private fun Options(pair: FolderPair, running: Boolean, save: ((FolderPair) -> FolderPair) -> Unit) {
    Check("Leave this pair out of \"Sync all\"", pair.excludeFromSyncAll, !running) { on ->
        save { it.copy(excludeFromSyncAll = on) }
    }
    Check("Do not create empty folders", !pair.emptyFolders, !running) { on -> save { it.copy(emptyFolders = !on) } }
    TrashSettings(pair.trashDays, enabled = !running) { days -> save { it.copy(trashDays = days) } }
    Note(
        "Always on: file contents are verified, free space is checked before a download, and Drive is asked " +
            "only for what changed.",
    )
}

/** How long the phone's sync trash is kept. Any choice that deletes is confirmed first. */
@Composable
private fun TrashSettings(days: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    var custom by rememberSaveable { mutableStateOf(days !in listOf(0, 7, 28)) }
    var text by rememberSaveable { mutableStateOf(if (days > 0) days.toString() else "") }
    var confirm by remember { mutableStateOf<Int?>(null) }
    val number = text.toIntOrNull()?.takeIf { it in 1..3650 }

    fun choose(value: Int) {
        // A longer period removes nothing that the current one keeps.
        if (value == 0 || days in 1..value) onChange(value) else confirm = value
    }

    Text("Empty .pdsync-trash on the phone")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(0 to "Never", 7 to "After 1 week", 28 to "After 4 weeks").forEach { (value, label) ->
            FilterChip(!custom && days == value, { custom = false; choose(value) }, { Text(label) }, enabled = enabled)
        }
        FilterChip(custom, { custom = true }, { Text("Custom") }, enabled = enabled)
    }
    if (custom) {
        OutlinedTextField(
            text, { text = it }, label = { Text("Days") }, enabled = enabled, isError = number == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        OutlinedButton(enabled = enabled && number != null && number != days, onClick = { choose(number!!) }) {
            Text("Set")
        }
    }
    Note(
        (if (days == 0) "Nothing is removed." else "Files are removed for good after $days ${if (days == 1) "day" else "days"}.") +
            " Checked at each sync of this pair. The Drive trash is not touched.",
    )

    confirm?.let { value ->
        Confirm(
            "Files that have been in .pdsync-trash for more than $value ${if (value == 1) "day" else "days"} " +
                "are deleted permanently at the next sync. Continue?",
            onYes = { confirm = null; onChange(value) },
            onNo = { confirm = null; custom = days !in listOf(0, 7, 28) },
        )
    }
}

@Composable
private fun Scheduling(pair: FolderPair, running: Boolean, save: ((FolderPair) -> FolderPair) -> Unit) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf<Schedule?>(null) }
    if (pair.schedules.isEmpty()) Text("No schedules: this pair only syncs when you start it.")
    pair.schedules.forEach { schedule ->
        Card(Modifier.fillMaxWidth().clickable(enabled = !running) { editing = schedule }) {
            Column(Modifier.padding(16.dp)) {
                Text(schedule.name.ifBlank { schedule.describe() })
                Note(
                    if (schedule.enabled) "${schedule.describe()}, next about ${time(schedule.nextRun(System.currentTimeMillis()))}"
                    else "Off",
                )
            }
        }
    }
    Button(enabled = !running, onClick = {
        val hour = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        editing = Schedule(UUID.randomUUID().toString(), start = hour.timeInMillis)
    }) { Text("Add schedule") }
    Note("Times are approximate: Android may delay a run to save battery. No run while the battery is low.")

    editing?.let { original ->
        val exists = pair.schedules.any { it.id == original.id }
        ScheduleDialog(
            original,
            onSave = { changed ->
                editing = null
                save { it.copy(schedules = it.schedules.filterNot { s -> s.id == changed.id } + changed) }
                SyncWorker.reschedule(context.applicationContext, pair, changed)
            },
            onDelete = if (!exists) null else ({
                editing = null
                save { it.copy(schedules = it.schedules.filterNot { s -> s.id == original.id }) }
                SyncWorker.cancel(context.applicationContext, original.id)
            }),
            onClose = { editing = null },
        )
    }
}

@Composable
private fun ScheduleDialog(original: Schedule, onSave: (Schedule) -> Unit, onDelete: (() -> Unit)?, onClose: () -> Unit) {
    val context = LocalContext.current
    var schedule by remember { mutableStateOf(original) }
    var every by remember { mutableStateOf(original.every.toString()) }
    val number = every.toIntOrNull()?.takeIf { it in 1..999 }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Schedule") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(schedule.name, { schedule = schedule.copy(name = it) }, label = { Text("Name") })
                OutlinedButton(onClick = { pickTime(context, schedule.start) { schedule = schedule.copy(start = it) } }) {
                    Text("Start: ${time(schedule.start)}")
                }
                Check("Enabled", schedule.enabled) { schedule = schedule.copy(enabled = it) }
                OutlinedTextField(
                    every, { every = it }, label = { Text("Repeat every") }, isError = number == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(Repeat.HOURS to "Hours", Repeat.DAYS to "Days", Repeat.WEEKS to "Weeks").forEach { (value, label) ->
                        FilterChip(schedule.repeat == value, { schedule = schedule.copy(repeat = value) }, { Text(label) })
                    }
                }
                Text("Connection", style = MaterialTheme.typography.titleMedium)
                ConditionSettings(schedule.conditions, enabled = true) { schedule = schedule.copy(conditions = it) }
                Text("Notifications", style = MaterialTheme.typography.titleMedium)
                Check("When something needs attention", schedule.notifyProblems) {
                    schedule = schedule.copy(notifyProblems = it)
                }
                Check("After every successful sync", schedule.notifySuccess) {
                    schedule = schedule.copy(notifySuccess = it)
                }
                if (onDelete != null) TextButton(onDelete) { Text("Delete schedule") }
            }
        },
        confirmButton = { TextButton({ onSave(schedule.copy(every = number!!)) }, enabled = number != null) { Text("Save") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}

private fun pickTime(context: Context, current: Long, onPick: (Long) -> Unit) {
    val value = Calendar.getInstance().apply { timeInMillis = current }
    DatePickerDialog(context, { _, year, month, day ->
        value.set(year, month, day)
        TimePickerDialog(context, { _, hour, minute ->
            value.set(Calendar.HOUR_OF_DAY, hour)
            value.set(Calendar.MINUTE, minute)
            onPick(value.timeInMillis)
        }, value.get(Calendar.HOUR_OF_DAY), value.get(Calendar.MINUTE), true).show()
    }, value.get(Calendar.YEAR), value.get(Calendar.MONTH), value.get(Calendar.DAY_OF_MONTH)).show()
}

@Composable
private fun ConditionSettings(conditions: Conditions, enabled: Boolean, onChange: (Conditions) -> Unit) {
    val c = conditions
    Column {
        Check("Use any available connection", c.anyNetwork, enabled) { onChange(c.copy(anyNetwork = it)) }
        Check("Use Wi-Fi", c.wifi, enabled && !c.anyNetwork) { onChange(c.copy(wifi = it)) }
        Check("Use mobile data", c.cellular, enabled && !c.anyNetwork) { onChange(c.copy(cellular = it)) }
        Check("Use Ethernet", c.ethernet, enabled && !c.anyNetwork) { onChange(c.copy(ethernet = it)) }
        Check("Require VPN", c.requireVpn, enabled) { onChange(c.copy(requireVpn = it)) }
        Check("Sync when roaming", c.roaming, enabled) { onChange(c.copy(roaming = it)) }
        Check("Sync on a metered connection", c.metered, enabled) { onChange(c.copy(metered = it)) }
        Check("Only while charging", c.charging, enabled) { onChange(c.copy(charging = it)) }
        if (c.cellular && !c.metered && !c.anyNetwork) {
            Note("Mobile data is usually metered: without \"metered\" it will not be used.")
        }
    }
}

@Composable
private fun Filters(pair: FolderPair, running: Boolean, save: ((FolderPair) -> FolderPair) -> Unit) {
    var editing by remember { mutableStateOf<Pair<Int, Filter>?>(null) }
    Note(
        "With include filters only matching files are synced. Anything that matches an exclude filter is left " +
            "alone on both sides. Renaming a synced file into an excluded name removes the other copy (via trash).",
    )
    pair.filters.forEachIndexed { index, filter ->
        Card(Modifier.fillMaxWidth().clickable(enabled = !running) { editing = index to filter }) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Note("${if (filter.include) "Include" else "Exclude"}: ${filter.condition.label.lowercase()}")
                    Text(filter.text)
                }
                TextButton(enabled = !running, onClick = {
                    save { it.copy(filters = it.filters - filter) }
                }) { Text("Delete") }
            }
        }
    }
    Button(enabled = !running, onClick = {
        editing = -1 to Filter(false, FilterCondition.FOLDER_NAME_EQUALS, "")
    }) { Text("Add filter") }

    editing?.let { (index, original) ->
        var filter by remember { mutableStateOf(original) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (index < 0) "Add filter" else "Edit filter") },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!filter.include, { filter = filter.copy(include = false) }, { Text("Exclude") })
                        FilterChip(filter.include, { filter = filter.copy(include = true) }, { Text("Include") })
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterCondition.entries.forEach {
                            FilterChip(filter.condition == it, { filter = filter.copy(condition = it) }, { Text(it.label) })
                        }
                    }
                    OutlinedTextField(filter.text, { filter = filter.copy(text = it) }, label = { Text("Text") })
                }
            },
            confirmButton = {
                TextButton(enabled = filter.text.isNotBlank(), onClick = {
                    editing = null
                    // Keyboards like to add a space after a suggestion.
                    val saved = filter.copy(text = filter.text.trim())
                    save {
                        it.copy(
                            filters = if (index < 0) it.filters + saved
                            else it.filters.mapIndexed { i, old -> if (i == index) saved else old },
                        )
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton({ editing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Check(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Checkbox(checked, onChange, enabled = enabled)
    }
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall)

@Composable
fun ModeSettings(mode: SyncMode, deletions: Boolean, enabled: Boolean, onChange: (SyncMode, Boolean) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            SyncMode.BIDIRECTIONAL to "Two-way",
            SyncMode.UPLOAD to "Upload only",
            SyncMode.DOWNLOAD to "Download only",
        ).forEach { (value, label) ->
            FilterChip(mode == value, { onChange(value, deletions) }, { Text(label) }, enabled = enabled)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(deletions, { onChange(mode, it) }, enabled = enabled)
        Text("Propagate deletions")
    }
    Note(
        when (mode) {
            SyncMode.BIDIRECTIONAL ->
                if (deletions) "What you delete on one side is also removed on the other (via trash)."
                else "New and changed files go both ways. A deletion stays on its own side."
            SyncMode.UPLOAD ->
                "The phone is the source; nothing is written to the phone. " +
                    if (deletions) "Deleted on the phone goes to the Drive trash." else "Nothing is ever removed from Drive."
            SyncMode.DOWNLOAD ->
                "Drive is the source; nothing is written to Drive. " +
                    if (deletions) "Deleted on Drive goes to .pdsync-trash." else "Nothing is ever removed from the phone."
        },
    )
}

@Composable
fun ConflictSettings(policy: ConflictPolicy, enabled: Boolean, onChange: (ConflictPolicy) -> Unit) {
    Text("If a file changed on both sides")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            ConflictPolicy.KEEP_BOTH to "Keep both",
            ConflictPolicy.PHONE_WINS to "Phone wins",
            ConflictPolicy.DRIVE_WINS to "Drive wins",
        ).forEach { (value, label) ->
            FilterChip(policy == value, { onChange(value) }, { Text(label) }, enabled = enabled)
        }
    }
    Note(
        when (policy) {
            ConflictPolicy.KEEP_BOTH -> "The phone's version gets \"(conflict …)\" in its name."
            ConflictPolicy.PHONE_WINS -> "Drive gets the phone's version. PDSync keeps no copy of the old one; Drive's version history may."
            ConflictPolicy.DRIVE_WINS -> "The phone gets Drive's version; the old one moves to .pdsync-trash."
        },
    )
}

@Composable
fun Confirm(question: String, onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo,
        text = { Text(question) },
        confirmButton = { TextButton(onYes) { Text("Continue") } },
        dismissButton = { TextButton(onNo) { Text("Cancel") } },
    )
}
