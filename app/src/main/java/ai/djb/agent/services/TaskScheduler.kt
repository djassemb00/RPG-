package ai.djb.agent.services

import ai.djb.agent.AgentApp
import ai.djb.agent.core.AgentNotifications
import ai.djb.agent.core.LogLevel
import ai.djb.agent.core.Repeat
import ai.djb.agent.core.ScheduledTask
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Schedules agent tasks so they run without the app being open.
 *
 * Android constraints shape the design honestly:
 *  - WorkManager is the only reliable mechanism without a foreground service.
 *  - Periodic work has a 15-minute floor, so sub-15-minute cadences are impossible.
 *  - A worker runs with no Activity, so any HIGH-risk tool that needs a tap will be
 *    denied by the permission gate; background tasks must be written to avoid them
 *    (or run in a mode the user explicitly allows). We report that, not hide it.
 */
object TaskScheduler {

    private const val NIGHT_WORK = "agent_night_shift"

    private const val WORK_PREFIX = "agent_task_"
    private const val TICK_WORK = "agent_schedule_tick"

    fun scheduleAll(context: Context) {
        val app = context.applicationContext as AgentApp
        val tasks = app.tasks.load()
        tasks.forEach { scheduleOne(context, it) }

        // A single periodic worker that catches tasks whose OneTime work was lost
        // (device rebooted, app force-stopped, etc.).
        val tick = PeriodicWorkRequestBuilder<TaskTickWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(TICK_WORK, ExistingPeriodicWorkPolicy.KEEP, tick)

        scheduleNightShift(context)
    }

    /**
     * Automatic cross-device sync.
     *
     * "Don't forget me" is a promise about time, not about a button: a user who never opens
     * the cloud screen must still get their learning off the phone. So this runs on a
     * 6-hour cadence — frequent enough that a lost phone costs hours rather than weeks,
     * rare enough that it costs almost nothing in battery or quota.
     *
     * Network is required and the retry is exponential, because a sync attempted on a dead
     * connection cannot succeed and must not be treated as a data event.
     */
    private const val SYNC_WORK = "agent_cloud_sync"

    fun scheduleSync(context: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!enabled) {
            wm.cancelUniqueWork(SYNC_WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniquePeriodicWork(SYNC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * Arms the night shift.
     *
     * Fifteen minutes is WorkManager's floor and also exactly the grace period the owner
     * asked for, so the check cadence and the requirement coincide. Whether it actually
     * works is decided inside the worker, by pure logic, from observed device state.
     *
     * Registered unconditionally and fired always: leaving it unscheduled while the switch
     * is off would mean a user who enables it at 23:00 waits until the next reboot.
     */
    fun scheduleNightShift(context: Context) {
        val request = PeriodicWorkRequestBuilder<NightShiftWorker>(15, TimeUnit.MINUTES)
            // Charging is checked in the policy, not here: a constraint here would silently
            // skip the run and hide the real reason from the log.
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(NIGHT_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun scheduleOne(context: Context, task: ScheduledTask) {
        val wm = WorkManager.getInstance(context)

        if (!task.enabled) {
            wm.cancelUniqueWork(WORK_PREFIX + task.id)
            return
        }
        when (task.repeat) {
            Repeat.HOURLY, Repeat.DAILY, Repeat.WEEKLY -> {
                val intervalMinutes = when (task.repeat) {
                    Repeat.HOURLY -> 60L
                    Repeat.DAILY -> 24L * 60L
                    Repeat.WEEKLY -> 7L * 24L * 60L
                    else -> 60L
                }.coerceAtLeast(15L)
                val request = PeriodicWorkRequestBuilder<TaskWorker>(intervalMinutes, TimeUnit.MINUTES)
                    .setInitialDelay(initialDelayMinutes(task), TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(androidx.work.workDataOf(TaskWorker.KEY_TASK_ID to task.id))
                    .build()
                wm.enqueueUniquePeriodicWork(
                    WORK_PREFIX + task.id,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            }
            Repeat.ONCE -> {
                val request = OneTimeWorkRequestBuilder<TaskWorker>()
                    .setInitialDelay(initialDelayMinutes(task), TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(androidx.work.workDataOf(TaskWorker.KEY_TASK_ID to task.id))
                    .build()
                wm.enqueueUniqueWork(WORK_PREFIX + task.id, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }

    fun cancel(context: Context, taskId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_PREFIX + taskId)
    }

    private fun initialDelayMinutes(task: ScheduledTask): Long {
        val next = task.computeNextRun()
        val deltaMs = next - System.currentTimeMillis()
        return (deltaMs / 60_000L).coerceAtLeast(0L)
    }
}

/** Executes one scheduled task in the background. */
class TaskWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val id = inputData.getString(KEY_TASK_ID) ?: return@withContext Result.failure()
        val app = applicationContext as AgentApp
        val task = app.tasks.load().firstOrNull { it.id == id } ?: return@withContext Result.success()

        if (!task.enabled) return@withContext Result.success()

        // A background run has no foreground UI, so make that explicit in the log
        // instead of silently failing every screen-touching tool.
        app.bus.emit(
            ai.djb.agent.core.AgentEvent.Log(
                "تنفيذ مجدول: ${task.title} (بدون واجهة — أدوات الشاشة سترفض)",
                LogLevel.INFO,
            )
        )
        AgentNotifications.show(applicationContext, "مهمة مجدولة: ${task.title}")

        val answer = try {
            app.engine.runBlockingTask(task.prompt)
        } catch (e: Exception) {
            val msg = e.message ?: "فشل غير معروف"
            app.store.appendLog("""{"at":${System.currentTimeMillis()},"kind":"scheduled_error","text":"$id: $msg"}""")
            saveOutcome(app, task, ok = false, result = msg)
            AgentNotifications.clear(applicationContext)
            return@withContext if (task.onFailure == ai.djb.agent.core.OnFailure.RETRY_ONCE) {
                Result.retry()
            } else {
                Result.success()
            }
        }

        val ok = answer.isNotBlank()
        saveOutcome(app, task, ok = ok, result = answer.take(500))
        AgentNotifications.show(
            applicationContext,
            "${task.title}: ${if (ok) "تم" else "انتهى بلا نتيجة"}",
        )
        Result.success()
    }

    private fun saveOutcome(app: AgentApp, task: ScheduledTask, ok: Boolean, result: String) {
        val now = System.currentTimeMillis()
        val finished = task.copy(
            lastRunAt = now,
            lastResult = result,
            lastOk = ok,
            runCount = task.runCount + 1,
            failCount = task.failCount + if (ok) 0 else 1,
            // ONCE tasks disable themselves after a single run.
            enabled = if (task.repeat == Repeat.ONCE) false else task.enabled,
            nextRunAt = if (task.repeat == Repeat.ONCE) 0 else task.computeNextRun(now),
        )
        app.tasks.upsert(finished)
        app.store.appendLog(
            """{"at":$now,"kind":"scheduled_run","text":"${task.id}: ${if (ok) "ok" else "fail"} ${result.take(120)}"}"""
        )
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
    }
}

/**
 * Safety net: if a device reboot or force-stop lost the OneTime work, this picks up
 * anything whose nextRunAt has already passed.
 */
class TaskTickWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val app = applicationContext as AgentApp
        app.tasks.rearmAll()
        val due = app.tasks.due()
        due.forEach { TaskScheduler.scheduleOne(applicationContext, it) }
        app.bus.emit(
            ai.djb.agent.core.AgentEvent.Log("فحص المجدول: ${due.size} مهمة مستحقة.")
        )
        Result.success()
    }
}

/** Re-arms everything after a reboot. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            runCatching { TaskScheduler.scheduleAll(context) }
        }
    }
}

/**
 * The automatic sync tick.
 *
 * It reports what happened into the log so the promise is auditable: if the app says it
 * remembers across devices, there must be a line saying when it last did so. A failed sync
 * is logged as a failure and retried by WorkManager — never silently counted as success,
 * because "no news" is exactly how the earlier backup gap stayed invisible for so long.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as AgentApp
        if (!app.settings.autoSync || !app.cloud.isConfigured()) return@withContext Result.success()

        val report = ai.djb.agent.core.SyncEngine(app.store, app.settings, app.cloud).sync()
        app.bus.emit(
            ai.djb.agent.core.AgentEvent.Log(
                if (report.ok) "مزامنة تلقائية: ${report.message}" else "مزامنة تلقائية فشلت: ${report.message}"
            )
        )
        // A refusal is a race, not a broken server: ask WorkManager for another attempt
        // rather than waiting six hours with stale state.
        if (report.ok) Result.success() else Result.retry()
    }
}
