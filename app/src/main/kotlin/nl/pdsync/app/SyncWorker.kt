package nl.pdsync.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import nl.pdsync.sync.Conditions
import nl.pdsync.sync.FolderPair
import nl.pdsync.sync.Schedule
import nl.pdsync.sync.nextRun
import java.util.concurrent.TimeUnit

/**
 * A sync started by hand, or one run of a schedule. A schedule is a chain of delayed one-time jobs: each
 * run queues the next, so the clock time does not drift. No continuous sync and no file watching.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        Drive.init(applicationContext)
        // Unreadable is not the same as no pairs: ending here would break the chain of scheduled runs.
        if (Drive.unreadable) return if (SCHEDULE in inputData.keyValueMap) Result.retry() else Result.failure()
        val scheduleId = inputData.getString(SCHEDULE) ?: return manual()
        val pair = Drive.pairs.firstOrNull { it.id == inputData.getString(PAIR) } ?: return Result.success()
        val schedule = pair.schedules.firstOrNull { it.id == scheduleId && it.enabled } ?: return Result.success()
        if (Drive.sessions.load() != null) {
            val following = schedule.nextRun(inputData.getLong(DUE, System.currentTimeMillis()))
            // Try again while this run still comes before the next one.
            val waiting = applicationContext.blockedBy(schedule.conditions) != null &&
                System.currentTimeMillis() + RETRY_MINUTES * 60_000 < following
            if (waiting) return Result.retry()
            foreground()
            showingProgress { Drive.sync(select = { it.id == pair.id }, conditions = { schedule.conditions }) }
                .forEach { notify(schedule, it) }
        }
        // Appended, so that queueing does not cancel the run that is still finishing.
        enqueue(applicationContext, pair, schedule, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    private suspend fun manual(): Result {
        if (Drive.sessions.load() == null || Drive.pairs.isEmpty()) return Result.success()
        val only = inputData.getString(PAIR)
        foreground()
        val outcomes = showingProgress {
            Drive.sync(
                select = { if (only == null) !it.excludeFromSyncAll else it.id == only },
                conditions = { it.manual },
                allowMassDeleteFor = inputData.getString(ALLOW_MASS_DELETE),
            )
        }
        return if (outcomes.none { it.failed }) Result.success() else Result.failure()
    }

    // Starting a foreground service from the background can be refused; the sync still runs then.
    private suspend fun foreground() {
        runCatching { setForeground(getForegroundInfo()) }
    }

    private fun channel(id: String, name: String, importance: Int): NotificationManager {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(id, name, importance))
        return manager
    }

    private fun notify(schedule: Schedule, outcome: Drive.Outcome) {
        val wanted = if (outcome.failed) schedule.notifyProblems
        else schedule.notifySuccess && !outcome.text.startsWith("Skipped") && outcome.text != CANCELLED
        if (!wanted) return
        val open = PendingIntent.getActivity(
            applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val folder = outcome.pair.localPath.substringAfterLast('/')
        val notification = Notification.Builder(applicationContext, "results")
            .setContentTitle(if (outcome.failed) "Sync of $folder needs attention" else "$folder synced")
            .setContentText(outcome.notice)
            .setStyle(Notification.BigTextStyle().bigText(outcome.notice))
            .setSmallIcon(R.drawable.ic_quarks)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        channel("results", "Results", NotificationManager.IMPORTANCE_DEFAULT)
            .notify(schedule.id.hashCode(), notification)
    }

    /** Keeps the progress notification current while [block] runs. */
    private suspend fun <T> showingProgress(block: suspend () -> T): T = coroutineScope {
        val manager = channel("sync", "Sync", NotificationManager.IMPORTANCE_LOW)
        val updates = launch {
            Drive.running.filterNotNull().collect {
                manager.notify(PROGRESS_ID, progressNotification(it))
                // Android drops updates that come too fast; the flow keeps only the latest one meanwhile.
                delay(500)
            }
        }
        try {
            block()
        } finally {
            updates.cancelAndJoin()
            // Also removes it when the foreground service was refused.
            manager.cancel(PROGRESS_ID)
        }
    }

    private fun progressNotification(active: Drive.Running?): Notification {
        val progress = active?.progress
        val folder = Drive.pairs.firstOrNull { it.id == active?.pairId }?.localPath?.substringAfterLast('/')
        val open = PendingIntent.getActivity(
            applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(applicationContext, "sync")
            .setContentTitle(if (folder == null) "PDSync is syncing" else "Syncing $folder")
            .setSmallIcon(R.drawable.ic_quarks)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (progress == null) {
            builder.setContentText("Comparing phone and Drive…").setProgress(0, 0, true)
        } else {
            val permille = (progress.fraction * 1000).toInt()
            builder.setContentText(progress.describe(applicationContext))
                .setProgress(1000, permille, false)
        }
        return builder.build()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        channel("sync", "Sync", NotificationManager.IMPORTANCE_LOW)
        return ForegroundInfo(
            PROGRESS_ID, progressNotification(Drive.running.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        const val NOW = "sync-now"
        const val SCHEDULED = "sync-scheduled"
        private const val PAIR = "pair"
        private const val SCHEDULE = "schedule"
        private const val DUE = "due"
        private const val ALLOW_MASS_DELETE = "allowMassDeleteFor"
        private const val RETRY_MINUTES = 15L
        private const val PROGRESS_ID = 1

        /** Every pair that takes part in "Sync all", or only [pairId]. */
        fun now(context: Context, pairId: String? = null, allowMassDelete: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(PAIR to pairId, ALLOW_MASS_DELETE to pairId.takeIf { allowMassDelete }))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
        }

        private fun work(scheduleId: String) = "schedule-$scheduleId"

        private fun enqueue(context: Context, pair: FolderPair, schedule: Schedule, policy: ExistingWorkPolicy) {
            val conditions: Conditions = schedule.conditions
            val now = System.currentTimeMillis()
            val due = schedule.nextRun(now)
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInitialDelay(due - now, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(PAIR to pair.id, SCHEDULE to schedule.id, DUE to due))
                .setConstraints(
                    Constraints.Builder()
                        // The exact conditions are checked in doWork; this only avoids pointless wake-ups.
                        .setRequiredNetworkType(if (conditions.metered) NetworkType.CONNECTED else NetworkType.UNMETERED)
                        .setRequiresCharging(conditions.charging)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                .addTag(SCHEDULED)
                .addTag("pair-${pair.id}")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(work(schedule.id), policy, request)
        }

        /** Queues what is missing and leaves waiting runs alone, so opening the app moves no time. */
        fun ensureScheduled(context: Context) {
            Drive.init(context)
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork("sync-periodic") // from earlier versions
            for (pair in Drive.pairs) {
                for (schedule in pair.schedules) {
                    if (schedule.enabled) enqueue(context, pair, schedule, ExistingWorkPolicy.KEEP)
                }
            }
        }

        /** After a schedule was added or edited. */
        fun reschedule(context: Context, pair: FolderPair, schedule: Schedule) {
            if (schedule.enabled) enqueue(context, pair, schedule, ExistingWorkPolicy.REPLACE)
            else cancel(context, schedule.id)
        }

        fun cancel(context: Context, scheduleId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(work(scheduleId))
        }

        fun cancelPair(context: Context, pairId: String) {
            WorkManager.getInstance(context).cancelAllWorkByTag("pair-$pairId")
        }

        fun cancelSchedules(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(SCHEDULED)
        }
    }
}
