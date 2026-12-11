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
import com.chevstrap.rbx.models.entities.ExternalAssetFetcher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Discord presence for Roblox without root.
 *
 * The normal activity tracking reads Roblox's log files, which Android does not let a
 * regular app do. This service has two sources instead:
 *
 *  1. Usage Access (UsageStatsManager): tells whether a Roblox client is in the foreground.
 *     With only this, the presence is a generic 'Playing Roblox'.
 *  2. The autoexec script (see LocalBridge): tells which game is being played, so the
 *     presence can show the game name, creator, icon and a button. Its heartbeat also
 *     proves that Roblox is still alive when it is in the background.
 *
 * It is started from LaunchHandler when Roblox is launched through Chevstrap, and stops on
 * its own when Roblox has been closed for a while.
 */
class UsagePresenceService : Service() {

    private var executor: ScheduledExecutorService? = null
    private var rpc: DiscordWsManager? = null
    private var bridge: LocalBridge? = null

    @Volatile
    private var bridgeInfo: LocalBridge.Info? = null

    private val http = OkHttpClient()
    private val externalAssets = ExternalAssetFetcher()
    private val gameIconCache = HashMap<Long, String>()
    private var chevstrapIconAsset: String? = null

    // The state below is only touched from the worker thread (except resetState).
    private var foregroundPackage: String? = null
    private var lastEventQueryMs = 0L
    private var serviceStartMs = 0L
    private var lastRobloxSeenMs = 0L
    private var sessionStartMs = 0L
    private var presenceKey: String? = null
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

        bridge?.stop()
        bridge = null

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

        bridge?.stop()
        bridgeInfo = null

        bridge = LocalBridge { info -> bridgeInfo = info }.also {
            it.start()
        }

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

        App.logger.writeLine(LOG_TAG, "Roblox activity watcher started")
    }

    private fun resetState() {
        val now = System.currentTimeMillis()

        foregroundPackage = null
        serviceStartMs = now
        lastEventQueryMs = now - INITIAL_LOOKBACK_MS
        lastRobloxSeenMs = 0L
        sessionStartMs = 0L
        presenceKey = null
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

        if (!App.config.data.usagePresenceEnabled || token.isBlank()) {
            App.logger.writeLine(
                LOG_TAG,
                "Disabled or no Discord login. Stopping."
            )
            finish()
            return
        }

        val usageAvailable = hasUsageAccess(this)

        if (usageAvailable) {
            updateForegroundPackage(now)
        }

        val info = bridgeInfo?.takeIf { now - it.receivedAtMs <= BRIDGE_TTL_MS }

        // Roblox counts as alive when it is in the foreground (Usage Access) or when the
        // autoexec script has reported recently. The script keeps reporting while Roblox is
        // in the background (Discord overlay, system dialogs), so it also covers those.
        val current = foregroundPackage
        val inForeground =
            usageAvailable && current != null && current in RobloxClientData.ALL_PACKAGES

        val robloxActive = inForeground || info != null

        if (robloxActive) {
            lastRobloxSeenMs = now

            if (sessionStartMs == 0L) {
                sessionStartMs = now

                App.logger.writeLine(
                    LOG_TAG,
                    "Roblox is active. Session started."
                )
            }
        }

        if (sessionStartMs == 0L) {
            if (now - serviceStartMs > WAIT_FOR_ROBLOX_MS) {
                App.logger.writeLine(
                    LOG_TAG,
                    "Roblox did not show up in time. Stopping."
                )
                finish()
            }
            return
        }

        // Android gives no way to tell 'in the background' from 'closed' without root, so
        // the presence is kept for a long grace period after the last sign of life.
        if (!robloxActive && now - lastRobloxSeenMs > GRACE_MS) {
            App.logger.writeLine(
                LOG_TAG,
                "No sign of Roblox for a while. Clearing presence and stopping."
            )
            finish()
            return
        }

        // If the log based tracker works (e.g. virtual space) and is already inside a game,
        // let it publish the detailed presence instead of this one.
        if (isDetailedPresenceActive()) {
            if (presenceKey != null) {
                releasePresence(stopConnection = false)
            }
            return
        }

        if (info != null) {
            val key = "game:${info.placeId}"

            if (presenceKey != key) {
                sendGamePresence(info, key, now)
            }
        } else if (presenceKey == null) {
            sendBasicPresence()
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

    private fun baseActivity(startMs: Long): JSONObject {
        return JSONObject()
            .put("name", "Roblox")
            .put("type", 0)
            .put("application_id", RobloxDiscordRPC.APPLICATION_ID)
            .put("created_at", System.currentTimeMillis())
            .put("timestamps", JSONObject().put("start", startMs))
    }

    private fun sendBasicPresence() {
        val icon = chevstrapIconAsset
            ?: resolveExternalAsset(CHEVSTRAP_ICON_URL)?.also {
                chevstrapIconAsset = it
            }

        val activity = baseActivity(sessionStartMs)
            .put("details", "Playing Roblox")
            .put("state", "Using Chevstrap")

        if (icon != null) {
            activity.put(
                "assets",
                JSONObject()
                    .put("large_image", icon)
                    .put("large_text", "Roblox")
            )
        }

        publish(activity, BASIC_KEY)
    }

    private fun sendGamePresence(info: LocalBridge.Info, key: String, now: Long) {
        // Keep the session time when coming from the basic presence; restart it when the
        // player moves to a different game.
        val start =
            if (presenceKey != null && presenceKey != BASIC_KEY) now else sessionStartMs

        val title = info.name.ifBlank { "Playing Roblox" }
        val icon = gameIconAsset(info.universeId)

        val activity = baseActivity(start)
            .put("details", title)
            .put(
                "state",
                if (info.creator.isBlank()) "Using Chevstrap" else "By ${info.creator}"
            )
            .put("buttons", JSONArray().put("See game page"))
            .put(
                "metadata",
                JSONObject().put(
                    "button_urls",
                    JSONArray().put("https://www.roblox.com/games/${info.placeId}")
                )
            )

        if (icon != null) {
            activity.put(
                "assets",
                JSONObject()
                    .put("large_image", icon)
                    .put("large_text", title)
            )
        }

        publish(activity, key)
    }

    private fun publish(activity: JSONObject, key: String) {
        val manager = rpc ?: DiscordWsManager().also { rpc = it }

        manager.setSession(
            PrefsManager.getToken(),
            PrefsManager.getStatus()
        )

        manager.setRPC(activity.toString())
        presenceKey = key

        App.logger.writeLine(LOG_TAG, "Presence sent ($key)")
    }

    private fun gameIconAsset(universeId: Long): String? {
        if (universeId <= 0L) {
            return null
        }

        gameIconCache[universeId]?.let { return it }

        val url = gameIconUrl(universeId) ?: return null
        val asset = resolveExternalAsset(url) ?: return null

        gameIconCache[universeId] = asset
        return asset
    }

    private fun gameIconUrl(universeId: Long): String? {
        return try {
            val request = Request.Builder()
                .url(
                    "https://thumbnails.roblox.com/v1/games/icons" +
                            "?universeIds=$universeId&returnPolicy=PlaceHolder" +
                            "&size=512x512&format=Png&isCircular=false"
                )
                .build()

            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    JSONObject(response.body.string())
                        .optJSONArray("data")
                        ?.optJSONObject(0)
                        ?.optString("imageUrl")
                        ?.takeIf { it.startsWith("http") }
                }
            }
        } catch (e: Exception) {
            App.logger.writeException(LOG_TAG, e)
            null
        }
    }

    // Discord only accepts external images as 'mp:' ids, which it hands out through the
    // application's external-assets endpoint.
    private fun resolveExternalAsset(url: String): String? {
        return try {
            runBlocking {
                externalAssets.fetchMPOfUrl(RobloxDiscordRPC.APPLICATION_ID, url)
            }?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            App.logger.writeException(LOG_TAG, e)
            null
        }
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

        presenceKey = null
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

        private const val BASIC_KEY = "basic"

        private const val CHEVSTRAP_ICON_URL =
            "https://raw.githubusercontent.com/y1ad/Chevstrap/main/app/src/main/ic_launcher-playstore.png"

        private const val POLL_INTERVAL_MS = 3_000L
        private const val INITIAL_LOOKBACK_MS = 120_000L
        private const val EVENT_OVERLAP_MS = 2_000L
        private const val GRACE_MS = 600_000L
        private const val WAIT_FOR_ROBLOX_MS = 120_000L
        private const val BRIDGE_TTL_MS = 45_000L

        @JvmStatic
        fun start(context: Context) {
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
