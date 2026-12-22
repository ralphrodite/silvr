package app.silvr.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.silvr.MainActivity
import app.silvr.R
import app.silvr.SilvrApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Pure formatting and API-level choices for [ClipDevelopService]'s foreground notification, kept
 * free of Android framework calls so they unit-test directly on the JVM.
 */
internal object ClipDevelopNotice {
    /** Media processing on API 35+, data sync on API 34 and below (docs/plan-video-mode.md Step 2). */
    @SuppressLint("InlinedApi")
    fun foregroundServiceType(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }

    /** Notification title: `"Developing clip · 37%"` for one clip, `"Developing 2 clips · 37%"` for more. */
    fun title(clips: Int, percent: Int): String {
        val p = percent.coerceIn(0, 100)
        return if (clips <= 1) "Developing clip · $p%" else "Developing $clips clips · $p%"
    }

    /** Secondary line while developing pauses between frames for the camera; null otherwise. */
    fun text(paused: Boolean): String? = if (paused) "Waits while the camera records" else null
}

/**
 * Keeps RAW video clips developing in the background while [ClipDevelopQueue.active] is > 0
 * (docs/plan-video-mode.md Step 2). Holds a timed partial wake lock renewed on every frame so the
 * CPU stays awake with the screen off, shows live progress with a clip-scoped Cancel action, and
 * halts cleanly if Android 15+'s foreground-service timeout fires ([onTimeout]).
 */
class ClipDevelopService : Service() {
    private val clipQueue: ClipDevelopQueue
        get() = (application as SilvrApp).services.clipQueue

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var notifications: NotificationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var watcher: Job? = null
    private var inForeground = false
    private var lastPosted: Notice? = null
    /** The latest start's id: stopping with it leaves a newer start, already on its way, running. */
    private var lastStartId = 0

    /** What the notification shows: posted again only when one of these changes, not every frame. */
    private data class Notice(val clipId: String?, val clips: Int, val percent: Int, val indeterminate: Boolean, val paused: Boolean)

    private fun ClipDevelopQueue.Progress.notice() = Notice(clipId, clips, percent, total <= 0, paused)

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        ensureChannel()
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            val clipId = intent.getStringExtra(EXTRA_CLIP_ID)
            if (!clipId.isNullOrEmpty()) {
                val cancelled = clipQueue.cancel(clipId)
                Log.i(TAG, "notification cancel for clip $clipId: ${if (cancelled) "cancelled" else "not queued"}")
            }
            if (!inForeground) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val initial = clipQueue.progress.value
        if (!enterForeground(initial)) {
            if (inForeground) stopForegroundAndSelf() else stopSelf()
            return START_NOT_STICKY
        }
        lastPosted = initial.notice()
        renewWakeLock()
        ensureWatching()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timed out (startId=$startId, type=$fgsType)")
        (application as SilvrApp).services.clipServiceTimedOut()
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        watcher = null
        lastPosted = null
        inForeground = false
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun enterForeground(progress: ClipDevelopQueue.Progress): Boolean = try {
        // The platform call (API 29+, Silvr's minimum), not ServiceCompat: androidx core 1.19.1
        // masks the type to the API 34 types (0x40000FFF), which turns mediaProcessing (API 35)
        // into "none", and Android 15+ refuses that (seen on the POCO, Android 16, 2026-12-02).
        startForeground(
            NOTIFICATION_ID,
            buildNotification(progress),
            ClipDevelopNotice.foregroundServiceType(Build.VERSION.SDK_INT),
        )
        inForeground = true
        true
    } catch (e: IllegalStateException) {
        Log.w(TAG, "startForeground refused", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "startForeground refused", e)
        false
    }

    private fun ensureWatching() {
        if (watcher?.isActive == true) return
        watcher = scope.launch {
            combine(clipQueue.progress, clipQueue.active) { progress, active -> progress to active }
                .collect { (progress, active) ->
                    // Read again: a clip queued since this value was emitted keeps the service.
                    if (active <= 0 && clipQueue.active.value <= 0) {
                        stopForegroundAndSelf()
                        return@collect
                    }
                    renewWakeLock()
                    val notice = progress.notice()
                    if (notice != lastPosted) {
                        lastPosted = notice
                        postNotification(progress)
                    }
                }
        }
    }

    private fun stopForegroundAndSelf() {
        watcher?.cancel()
        watcher = null
        lastPosted = null
        releaseWakeLock()
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        // A start that came after the latest one handled here keeps the service alive.
        stopSelf(lastStartId)
    }

    private fun ensureChannel() {
        val manager = notifications ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun postNotification(progress: ClipDevelopQueue.Progress) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notifications?.notify(NOTIFICATION_ID, buildNotification(progress))
    }

    private fun buildNotification(progress: ClipDevelopQueue.Progress): Notification {
        val indeterminate = progress.total <= 0
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_movie)
            .setContentTitle(ClipDevelopNotice.title(progress.clips, progress.percent))
            .setContentText(ClipDevelopNotice.text(progress.paused))
            .setProgress(100, if (indeterminate) 0 else progress.percent.coerceIn(0, 100), indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPending)

        val clipId = progress.clipId
        if (!clipId.isNullOrEmpty()) {
            // Distinct data URI per clip so a newer clip's PendingIntent never rewrites a stale notification's clipId.
            val cancelIntent = Intent(this, ClipDevelopService::class.java).apply {
                action = ACTION_CANCEL
                data = Uri.fromParts("clip", clipId, null)
                putExtra(EXTRA_CLIP_ID, clipId)
            }
            val cancelPending = PendingIntent.getService(
                this,
                REQUEST_CANCEL,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Cancel", cancelPending)
        }

        return builder.build()
    }

    private fun renewWakeLock() {
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            runCatching { lock.release() }
                .onFailure { Log.w(TAG, "wake lock release failed", it) }
        }
    }

    companion object {
        private const val TAG = "SilvrClip"
        private const val CHANNEL_ID = "clip_develop"
        private const val CHANNEL_NAME = "Clip developing"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_CANCEL = "app.silvr.action.CANCEL_CLIP_DEVELOP"
        private const val EXTRA_CLIP_ID = "clip_id"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_CANCEL = 2
        private const val WAKE_LOCK_TAG = "Silvr:ClipDevelop"
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L

        /** Starts the foreground service; returns false if Android refuses a foreground start right now. */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, ClipDevelopService::class.java))
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "foreground service start refused", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "foreground service start refused", e)
            false
        }
    }
}
