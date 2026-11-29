package ai.djb.agent.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import ai.djb.agent.AgentApp
import ai.djb.agent.MainActivity
import ai.djb.agent.R
import ai.djb.agent.core.ForegroundPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the agent alive with the screen off — the one capability that costs battery, so it
 * is written to be as visible and as temporary as possible.
 *
 * Three rules are enforced in code, not just documented:
 *  - **It refuses to start unless the owner turned it on.** [ForegroundPolicy] decides;
 *    calling `start` without consent does nothing but log.
 *  - **The notification cannot be dismissed**, and it carries the stop button. The evidence
 *    of it running and the way to stop it are the same object.
 *  - **It stops itself after the session cap.** Nothing here runs "forever" by default.
 */
class AgentForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "agent_foreground"
        const val NOTIFICATION_ID = 7311
        const val ACTION_STOP = "ai.djb.agent.STOP_FOREGROUND"
        const val ACTION_START = "ai.djb.agent.START_FOREGROUND"

        /** Starts only if the owner consented; returns whether it did. */
        fun start(context: Context): Boolean {
            val app = context.applicationContext as? AgentApp ?: return false
            val blocker = ForegroundPolicy.startBlocker(
                enabledByUser = app.settings.backgroundService,
                hasProvider = app.client.hasUsableProvider(),
                alreadyRunning = app.settings.foregroundRunning,
            )
            if (blocker != null) {
                app.store.appendLog(
                    org.json.JSONObject().apply {
                        put("at", System.currentTimeMillis())
                        put("kind", "foreground")
                        put("text", "رفض التشغيل: $blocker")
                    }.toString()
                )
                return false
            }
            val intent = Intent(context, AgentForegroundService::class.java)
                .setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, AgentForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext as AgentApp
        when (intent?.action) {
            ACTION_STOP -> stopSelfAndMark(app)
            else -> begin(app)
        }
        // Not sticky: a service resurrected by the system after a reboot would violate the
        // "never restart itself without the user" rule this file is built around.
        return START_NOT_STICKY
    }

    private fun begin(app: AgentApp) {
        createChannel()
        // Must call startForeground within seconds or Android kills the process.
        startInForeground(notificationText(app, 0))
        app.settings.foregroundRunning = true
        app.store.appendLog(
            org.json.JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("kind", "foreground")
                put("text", "بدأ التشغيل المستمر (حد ${ForegroundPolicy.MAX_SESSION_MINUTES} دقيقة)")
            }.toString()
        )

        ticker?.cancel()
        ticker = scope.launch {
            val startedAt = System.currentTimeMillis()
            while (true) {
                delay(30_000)
                val minutes = ((System.currentTimeMillis() - startedAt) / 60_000).toInt()
                if (!ForegroundPolicy.shouldKeepRunning(minutes)) {
                    stopSelfAndMark(app)
                    break
                }
                update(notificationText(app, minutes))
            }
        }
    }

    private fun notificationText(app: AgentApp, minutes: Int): String {
        val metrics = runCatching {
            ai.djb.agent.core.MetricsStore(app.store).records()
        }.getOrDefault(emptyList())
        val last = metrics.lastOrNull()
        return ForegroundPolicy.notificationText(minutes, if (last != null && last.steps > 0) 1 else 0)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "تشغيل الوكيل المستمر",
                // LOW: it must be visible, not noisy. An alarm tone every session would be
                // its own reason to uninstall.
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "إشعار دائم يظهر ما دام الوكيل يعمل في الخلفية"
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(text: String): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("djb ai يعمل في الخلفية")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)          // the user cannot swipe it away
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            // The stop action lives on the notification itself: the evidence and the exit
            // are in the same place, which is the only honest arrangement.
            .addAction(0, "إيقاف", stop)
            .build()
    }

    private fun startInForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun update(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun stopSelfAndMark(app: AgentApp) {
        app.settings.foregroundRunning = false
        app.store.appendLog(
            org.json.JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("kind", "foreground")
                put("text", "توقف التشغيل المستمر")
            }.toString()
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ticker?.cancel()
        scope.cancel()
        // A crash or an OS kill must not leave the flag saying "running" — the next start
        // would refuse itself as "already running" and the user could never restart it.
        runCatching {
            val app = applicationContext as? AgentApp ?: return
            app.settings.foregroundRunning = false
        }
        super.onDestroy()
    }
}
