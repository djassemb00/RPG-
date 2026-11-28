package ai.djb.agent.services

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ai.djb.agent.AgentApp
import ai.djb.agent.core.AgentNotifications
import ai.djb.agent.core.NightShift
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fires periodically and asks [NightShift] whether it may work. Almost always: no.
 *
 * That is the design. The worker's job is not to work, it is to *check whether working is
 * allowed* — and the check is a pure function tested without a phone. Doing it this way
 * means the dangerous part (a judgement about idle phones, batteries and autonomy) is
 * verifiable, and the untestable part (asking Android whether the screen is off) is three
 * lines that cannot be wrong in an interesting way.
 */
class NightShiftWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val app = applicationContext as AgentApp
        val state = observe(app)
        val window = NightShift.Window(
            startHour = app.settings.nightStartHour,
            endHour = app.settings.nightEndHour,
        )

        when (val decision = NightShift.decide(state, window)) {
            is NightShift.Decision.Wait -> {
                // Logged at debug volume only: a nightly "not yet" every fifteen minutes
                // would fill the audit log with noise and hide real events.
                app.store.appendLog(
                    org.json.JSONObject().apply {
                        put("at", System.currentTimeMillis())
                        put("kind", "night_wait")
                        put("text", decision.reason.take(200))
                    }.toString()
                )
                Result.success()
            }
            is NightShift.Decision.Run -> runShift(app, decision)
        }
    }

    /**
     * Reads the device, without guessing.
     *
     * `lastInteraction` is the honest measure of "the phone is not being used": a screen
     * that is off because the phone was put down at a party is idle; a screen that just
     * went dark in someone's hand is not. Idle time is derived from that, not from the
     * clock alone.
     */
    private fun observe(app: AgentApp): NightShift.State {
        val power = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val battery = BatteryState.read(applicationContext)

        val screenOn = power?.isInteractive ?: true
        val idleMinutes = app.settings.lastUserInteractionAt
            .takeIf { it > 0 }
            .let { last ->
                if (last == null) 0 else ((System.currentTimeMillis() - last) / 60_000).toInt()
            }

        val metrics = runCatching { app.metricsSummary() }.getOrNull()

        return NightShift.State(
            enabled = app.settings.nightShift,
            nowMinutes = LocalDateTime.now().let { it.hour * 60 + it.minute },
            screenOff = !screenOn || (keyguard?.isKeyguardLocked == true),
            // isDeviceIdleMode is the OS's own opinion, and it is stricter than ours.
            deviceIdle = power?.isDeviceIdleMode ?: false,
            idleForMinutes = idleMinutes.coerceAtLeast(0),
            batteryPercent = battery.percent,
            charging = battery.charging,
            autonomy = app.settings.autonomy,
            runsRecorded = metrics?.runs ?: 0,
            successRate = metrics?.successRate ?: 0.0,
            sessionMinutesSoFar = app.settings.nightSessionMinutes,
            alreadyRanTonight = app.settings.nightRanOn == LocalDateTime.now().toLocalDate().toString(),
        )
    }

    /**
     * Runs the shift, then records that tonight is spent.
     *
     * The record is written *before* the work, not after: if the process is killed mid-way
     * the shift must not restart itself and burn the night twice.
     */
    private suspend fun runShift(app: AgentApp, decision: NightShift.Decision.Run): Result {
        app.settings.nightRanOn = LocalDateTime.now().toLocalDate().toString()
        app.settings.nightSessionMinutes = 0
        app.store.appendLog(
            org.json.JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("kind", "night_start")
                put("text", "${decision.mode} — ${decision.reason}".take(300))
            }.toString()
        )
        AgentNotifications.show(applicationContext, "نوبة ليلية: ${decision.mode.name}")

        return try {
            val outcome = app.runNightShift(decision.mode)
            app.store.appendLog(
                org.json.JSONObject().apply {
                    put("at", System.currentTimeMillis())
                    put("kind", "night_end")
                    put("text", outcome.take(400))
                }.toString()
            )
            AgentNotifications.show(applicationContext, "انتهت النوبة الليلية")
            Result.success()
        } catch (e: Exception) {
            app.store.appendLog(
                org.json.JSONObject().apply {
                    put("at", System.currentTimeMillis())
                    put("kind", "night_error")
                    put("text", (e.message ?: e.javaClass.simpleName).take(300))
                }.toString()
            )
            // Failure is not retried: a night that failed once will fail again at 03:00 and
            // wake nobody. The owner reads the log in the morning.
            Result.success()
        }
    }
}

/** Battery reading, isolated because it is the one part that cannot be faked in a test. */
internal object BatteryState {
    data class Reading(val percent: Int, val charging: Boolean)

    fun read(context: Context): Reading {
        val manager = context.getSystemService(android.os.BatteryManager::class.java)
        val intent = context.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
        )
        val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL ||
            (manager?.isCharging == true)
        return Reading(percent, charging)
    }
}

/** True on API 23+, which this app requires; kept explicit so the service is readable. */
internal val nightShiftSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
