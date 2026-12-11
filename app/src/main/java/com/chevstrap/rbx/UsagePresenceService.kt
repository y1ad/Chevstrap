package com.chevstrap.rbx

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import chevstrap.gateway.DiscordWsManager
import chevstrap.preference.PrefsManager
import com.chevstrap.rbx.appDirectories.RobloxClientData
import com.chevstrap.rbx.integrations.RobloxDiscordRPC
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Basic (no root) Discord presence.
 *
 * The normal activity tracking reads Roblox's log files, which Android does not let a
 * regular app do. This service does not need them: it asks UsageStatsManager (Usage Access
 * permission) which app is in the foreground and, while a Roblox client is, publishes a
 * generic "Playing Roblox" presence. It cannot know the game name.
 *
 * It is started from LaunchHandler when Roblox is launched through Chevstrap, and stops on
 * its own when Roblox has been closed for a while.
 */
class UsagePresenceService : Service() {

    private var executor: ScheduledExecutorService? = null
    private var rpc: DiscordWsManager? = null

    // The state below is only touched from the worker thread (except resetState).
    private var foregroundPackage: String? = null
    private var lastEventQueryMs = 0L
    private var serviceStartMs = 0L
    private var lastRobloxSeenMs = 0L
    private var sessionStartMs = 0L
    private var presenceSent = false
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()

        try {
            PrefsManager.initialize(applicationContext)
        } catch (e: Exception) {
            App.logger.writeException(LOG_TAG, e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        startWorker()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        executor?.shutdownNow()
        executor = null
        releasePresence(stopConnection = true)

        super.onDestroy()
    }

    // Android 15+ limits dataSync foreground services; stop cleanly when the system asks.
    override fun onTimeout(startId: Int) {
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    private fun enterForeground(): Boolean {
        return try {
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW
                )
            )

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.chevstrap_icon)
                .setContentTitle("Chevstrap")
                .setContentText("Showing your Roblox session on Discord")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )

            true
        } catch (e: Exception) {
            App.logger.writeLine(LOG_TAG, "Could not enter foreground")
            App.logger.writeException(LOG_TAG, e)
            false
        }
    }

    @Synchronized
    private fun startWorker() {
        executor?.shutdownNow()
        resetState()

        val pool = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "Chevstrap-UsagePresence").apply {
                isDaemon = true
            }
        }

        executor = pool

        pool.scheduleWithFixedDelay(
            { safeTick() },
            0L,
            POLL_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )

        App.logger.writeLine(LOG_TAG, "Basic activity watcher started")
    }

    private fun resetState() {
        val now = System.currentTimeMillis()

        foregroundPackage = null
        serviceStartMs = now
        lastEventQueryMs = now - INITIAL_LOOKBACK_MS
        lastRobloxSeenMs = 0L
        sessionStartMs = 0L
        presenceSent = false
        finished = false
    }

    private fun safeTick() {
        try {
            tick()
        } catch (e: Exception) {
            App.logger.writeException(LOG_TAG, e)
        }
    }

    private fun tick() {
        if (finished) {
            return
        }

        val now = System.currentTimeMillis()

        val token = runCatching { PrefsManager.getToken() }.getOrDefault("")

        if (
            !App.config.data.usagePresenceEnabled ||
            token.isBlank() ||
            !hasUsageAccess(this)
        ) {
            App.logger.writeLine(
                LOG_TAG,
                "Disabled, no Discord login or no Usage Access. Stopping."
            )
            finish()
            return
        }

        updateForegroundPackage(now)

        val current = foregroundPackage
        val robloxInForeground =
            current != null && current in RobloxClientData.ALL_PACKAGES

        if (robloxInForeground) {
            lastRobloxSeenMs = now

            if (sessionStartMs == 0L) {
                sessionStartMs = now

                App.logger.writeLine(
                    LOG_TAG,
                    "Roblox is in the foreground ($current). Session started."
                )
            }
        }

        if (sessionStartMs == 0L) {
            if (now - serviceStartMs > WAIT_FOR_ROBLOX_MS) {
                App.logger.writeLine(
                    LOG_TAG,
                    "Roblox did not come to the foreground in time. Stopping."
                )
                finish()
            }
            return
        }

        val sessionActive =
            robloxInForeground || now - lastRobloxSeenMs <= GRACE_MS

        if (!sessionActive) {
            App.logger.writeLine(
                LOG_TAG,
                "Roblox has been closed. Clearing presence and stopping."
            )
            finish()
            return
        }

        // If the log based tracker works (e.g. virtual space) and is already inside a game,
        // let it publish the detailed presence instead of this generic one.
        if (isDetailedPresenceActive()) {
            if (presenceSent) {
                releasePresence(stopConnection = false)
            }
        } else if (!presenceSent) {
            sendPresence()
        }
    }

    @Suppress("DEPRECATION")
    private fun updateForegroundPackage(now: Long) {
        val manager =
            getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return

        val events = manager.queryEvents(lastEventQueryMs, now) ?: return
        val event = UsageEvents.Event()

        while (events.hasNextEvent()) {
            events.getNextEvent(event)

            when (event.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND ->
                    foregroundPackage = event.packageName

                UsageEvents.Event.MOVE_TO_BACKGROUND ->
                    if (event.packageName == foregroundPackage) {
                        foregroundPackage = null
                    }
            }
        }

        // Small overlap so no event is lost between polls; replaying is harmless.
        lastEventQueryMs = now - EVENT_OVERLAP_MS
    }

    private fun isDetailedPresenceActive(): Boolean {
        return runCatching {
            CustomWatcher.getInstance()
                .activityWatcher
                ?.isInExperienceState() == true
        }.getOrDefault(false)
    }

    private fun sendPresence() {
        val manager = rpc ?: DiscordWsManager().also { rpc = it }

        manager.setSession(
            PrefsManager.getToken(),
            PrefsManager.getStatus()
        )

        val activity = JSONObject()
            .put("name", "Roblox")
            .put("type", 0)
            .put("application_id", RobloxDiscordRPC.APPLICATION_ID)
            .put("created_at", System.currentTimeMillis())
            .put("details", "Playing Roblox")
            .put("state", "Using Chevstrap")
            .put(
                "timestamps",
                JSONObject().put("start", sessionStartMs)
            )

        manager.setRPC(activity.toString())
        presenceSent = true

        App.logger.writeLine(LOG_TAG, "Basic presence sent")
    }

    private fun releasePresence(stopConnection: Boolean) {
        val manager = rpc

        if (manager != null) {
            if (stopConnection) {
                manager.stopRPC()
                rpc = null
            } else {
                manager.clearRPC()
            }
        }

        presenceSent = false
    }

    private fun finish() {
        if (finished) {
            return
        }

        finished = true
        releasePresence(stopConnection = true)
        stopSelf()
    }

    companion object {
        private const val LOG_TAG = "UsagePresenceService"
        private const val CHANNEL_ID = "chevstrap_usage_presence"
        private const val CHANNEL_NAME = "Roblox activity on Discord"
        private const val NOTIFICATION_ID = 1003

        private const val POLL_INTERVAL_MS = 3_000L
        private const val INITIAL_LOOKBACK_MS = 120_000L
        private const val EVENT_OVERLAP_MS = 2_000L
        private const val GRACE_MS = 20_000L
        private const val WAIT_FOR_ROBLOX_MS = 120_000L

        @JvmStatic
        fun start(context: Context) {
            if (!hasUsageAccess(context)) {
                App.logger.writeLine(
                    LOG_TAG,
                    "Usage Access is not granted, basic activity will not start"
                )
                return
            }

            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, UsagePresenceService::class.java)
                )
            } catch (e: Exception) {
                App.logger.writeLine(LOG_TAG, "Could not start the service")
                App.logger.writeException(LOG_TAG, e)
            }
        }

        @JvmStatic
        @Suppress("DEPRECATION")
        fun hasUsageAccess(context: Context): Boolean {
            val appOps =
                context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                    ?: return false

            val mode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        context.packageName
                    )
                } else {
                    appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        context.packageName
                    )
                }

            return if (mode == AppOpsManager.MODE_DEFAULT) {
                context.checkCallingOrSelfPermission(
                    android.Manifest.permission.PACKAGE_USAGE_STATS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                mode == AppOpsManager.MODE_ALLOWED
            }
        }

        @JvmStatic
        fun openUsageAccessSettings(context: Context) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                App.logger.writeException(LOG_TAG, e)
            }
        }
    }
}
