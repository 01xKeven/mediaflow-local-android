package com.mediaflow.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "ProxyService"

class ProxyService : Service() {

    inner class LocalBinder : Binder() {
        val service: ProxyService get() = this@ProxyService
    }

    private val binder = LocalBinder()

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Coroutine error: ${t.message}", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)

    lateinit var proxyManager: ProxyManager
        private set

    lateinit var tunnelManager: TunnelManager
        private set

    @Volatile
    private var isStarting = false

    private var sessionExpiryJob: Job? = null

    private lateinit var voeHelper: VoeHelperServer
    private lateinit var configRepo: ConfigRepository

    override fun onCreate() {
        super.onCreate()
        proxyManager = ProxyManager(applicationContext)
        tunnelManager = TunnelManager(
            context = applicationContext,
            onLog = { line -> proxyManager.emitLog(line) },
            onUrlReady = { url ->
                scope.launch {
                    if (proxyManager.isRunning) {
                        val cfg = configRepo.config.first()
                        if (!cfg.localOnlyMode) {
                            AdSessionManager.commitPendingSession(this@ProxyService)
                            scheduleSessionExpiryCheck()
                            updateNotification(runningText(cfg.port, true, url, localOnly = false), true)
                        }
                    }
                }
            }
        )
        voeHelper = VoeHelperServer { line -> proxyManager.emitLog(line) }
        configRepo = ConfigRepository(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxy()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (BuildConfig.FLAVOR == "mobile" && !AdSessionManager.isSessionActive(this)) {
                    updateNotification(getString(R.string.notif_session_expired), false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notif_starting), false))
                startProxy()
                return START_STICKY
            }
            ACTION_QUIT -> {
                try { tunnelManager.stop() } catch (_: Exception) {}
                try { voeHelper.stop() } catch (_: Exception) {}
                try { proxyManager.stop() } catch (_: Exception) {}
                sessionExpiryJob?.cancel()
                removeNotification()
                stopSelf()
                sendBroadcast(Intent(ACTION_QUIT_APP).setPackage(packageName))
                return START_NOT_STICKY
            }
        }

        if (BuildConfig.FLAVOR == "mobile" && !AdSessionManager.isSessionActive(this)) {
            updateNotification(getString(R.string.notif_session_expired), false)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notif_starting), false))
        startProxy()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Keep the proxy running when the user swipes the app away from Recent Apps.
        if (proxyManager.isRunning) {
            scope.launch {
                val cfg = configRepo.config.first()
                updateNotification(runningText(cfg.port, true, tunnelManager.tunnelUrl, cfg.localOnlyMode), true)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        sessionExpiryJob?.cancel()
        try { tunnelManager.stop() } catch (_: Exception) {}
        try { voeHelper.stop() } catch (_: Exception) {}
        try { proxyManager.stop() } catch (_: Exception) {}
        scope.cancel()
        super.onDestroy()
    }

    fun stopProxy() {
        sessionExpiryJob?.cancel()
        sessionExpiryJob = null
        try {
            tunnelManager.stop()
            voeHelper.stop()
            proxyManager.stop()
            removeNotification()
            stopSelf()
        } catch (t: Throwable) {
            Log.e(TAG, "Error stopping proxy: ${t.message}", t)
        }
    }

    fun startProxy() {
        if (proxyManager.isRunning || isStarting) return
        if (BuildConfig.FLAVOR == "mobile" && !AdSessionManager.isSessionActive(this)) {
            updateNotification(getString(R.string.notif_session_expired), false)
            return
        }
        isStarting = true
        scope.launch {
            try {
                val cfg = configRepo.config.first()
                if (proxyManager.isRunning) return@launch
                val ok = proxyManager.start(cfg)
                if (ok) {
                    voeHelper.start(cfg.port, cfg.apiPassword)
                    if (cfg.localOnlyMode) {
                        tunnelManager.stop()
                        AdSessionManager.commitPendingSession(this@ProxyService)
                        scheduleSessionExpiryCheck()
                        updateNotification(runningText(cfg.port, true, null, localOnly = true), true)
                    } else {
                        tunnelManager.start(cfg.port)
                        // Only start the expiry countdown now if a committed session is already running.
                        if (AdSessionManager.remainingMs(this@ProxyService) > 0L) {
                            scheduleSessionExpiryCheck()
                        }
                        updateNotification(getString(R.string.notif_connecting_tunnel), true)
                    }
                } else {
                    updateNotification(runningText(cfg.port, false, null, cfg.localOnlyMode), false)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start proxy: ${t.message}", t)
                updateNotification(getString(R.string.notif_start_error, t.message ?: ""), false)
            } finally {
                isStarting = false
            }
        }
    }

    fun rescheduleSessionExpiry() {
        scheduleSessionExpiryCheck()
    }

    private fun scheduleSessionExpiryCheck() {
        sessionExpiryJob?.cancel()
        if (BuildConfig.FLAVOR != "mobile") return
        val remaining = AdSessionManager.remainingMs(this)
        if (remaining <= 0L) {
            if (AdSessionManager.pendingDurationMs(this) > 0L) {
                // Waiting for tunnel DNS to finish connecting before starting countdown.
                return
            }
            stopForExpiredSession()
            return
        }
        sessionExpiryJob = scope.launch {
            delay(remaining)
            if (!AdSessionManager.isSessionActive(this@ProxyService)) {
                stopForExpiredSession()
            } else {
                scheduleSessionExpiryCheck()
            }
        }
    }

    private fun stopForExpiredSession() {
        try {
            tunnelManager.stop()
            voeHelper.stop()
            proxyManager.stop()
        } catch (t: Throwable) {
            Log.e(TAG, "Error stopping expired session: ${t.message}", t)
        }
        updateNotification(getString(R.string.notif_session_ended), false)
        stopSelf()
    }

    private fun runningText(port: Int, ok: Boolean, tunnelUrl: String? = null, localOnly: Boolean = false): String {
        if (!ok) return getString(R.string.notif_start_failed)
        if (localOnly) {
            return getString(R.string.notif_running_local, NetworkUtils.buildAccessUrl(port))
        }
        val target = tunnelUrl ?: NetworkUtils.buildAccessUrl(port)
        return getString(R.string.notif_running_tunnel, target)
    }

    private fun removeNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    // -------------------------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.notif_channel_desc) }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: String, isRunning: Boolean): Notification {
        // Launch whichever activity the installed flavor registered as its
        // launcher entry point (MainActivity for mobile, TvMainActivity for
        // tv) — the service stays flavor-agnostic by asking PackageManager.
        val launchIntent = packageManager
            .getLaunchIntentForPackage(packageName)
            ?.apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP }
            ?: Intent()
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val toggleIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ProxyService::class.java).apply {
                action = if (isRunning) ACTION_STOP else ACTION_START
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val quitIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ProxyService::class.java).apply { action = ACTION_QUIT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(
                if (isRunning) getString(R.string.notif_title_running)
                else getString(R.string.notif_title_stopped)
            )
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .addAction(
                0,
                if (isRunning) getString(R.string.notif_action_stop)
                else getString(R.string.notif_action_start),
                toggleIntent,
            )
            .addAction(0, getString(R.string.notif_action_quit), quitIntent)
            .build()
    }

    private fun updateNotification(status: String, isRunning: Boolean) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(status, isRunning))
        } catch (_: Exception) {}
    }

    companion object {
        const val CHANNEL_ID = "mediaflow_proxy"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.mediaflow.proxy.ACTION_START"
        const val ACTION_STOP = "com.mediaflow.proxy.ACTION_STOP"
        const val ACTION_QUIT = "com.mediaflow.proxy.ACTION_QUIT"
        const val ACTION_QUIT_APP = "com.mediaflow.proxy.ACTION_QUIT_APP"
    }
}
