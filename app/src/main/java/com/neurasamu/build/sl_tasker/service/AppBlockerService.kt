package com.neurasamu.build.sl_tasker.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.neurasamu.build.sl_tasker.data.block.BlockMode
import com.neurasamu.build.sl_tasker.data.block.BlockPrefs
import com.neurasamu.build.sl_tasker.data.block.BlockState
import com.neurasamu.build.sl_tasker.data.block.PROTECTED_PACKAGES
import com.neurasamu.build.sl_tasker.data.datastore.UserPreferences
import com.neurasamu.build.sl_tasker.data.db.AppDatabase
import com.neurasamu.build.sl_tasker.data.repository.TaskRepository
import com.neurasamu.build.sl_tasker.ui.MainActivity
import com.neurasamu.build.sl_tasker.ui.block.BlockOverlayActivity
import com.neurasamu.build.sl_tasker.util.BlockerPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AppBlockerService : Service() {

    companion object {
        const val CHANNEL_ID = "app_blocker_fgs_channel"
        const val NOTIF_ID = 9102
        const val ACTION_START = "APP_BLOCKER_ACTION_START"
        const val ACTION_STOP = "APP_BLOCKER_ACTION_STOP"
        private const val POLL_INTERVAL_MS = 700L
        private const val SCREEN_OFF_POLL_MS = 2000L

        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun shouldRunFor(state: BlockState, health: Int): Boolean {
            val testOn = state.mode == BlockMode.TEST
            val strictOn = state.mode == BlockMode.STRICT
            val sealLockOn = state.sealLockEnabled && state.hasRegisteredSeal
            val penaltyActive = health < 40 && (strictOn || state.selectedPackages.isNotEmpty())
            return testOn || strictOn || sealLockOn || penaltyActive
        }

        fun start(context: Context) {
            val ctx = context.applicationContext
            if (!BlockerPermissions.hasUsageAccessPermission(ctx)) return
            val intent = Intent(ctx, AppBlockerService::class.java).apply {
                action = ACTION_START
            }
            try {
                ContextCompat.startForegroundService(ctx, intent)
            } catch (_: Throwable) {}
        }

        fun stop(context: Context) {
            val ctx = context.applicationContext
            try {
                ctx.stopService(Intent(ctx, AppBlockerService::class.java))
            } catch (_: Throwable) {}
        }

        fun syncServiceState(context: Context) {
            val ctx = context.applicationContext
            syncScope.launch {
                try {
                    val state = BlockPrefs(ctx).state.first()
                    val health = AppDatabase.getInstance(ctx).playerStatsDao().getPlayerStats()?.health ?: 100
                    if (shouldRunFor(state, health) && BlockerPermissions.hasUsageAccessPermission(ctx)) {
                        start(ctx)
                    } else {
                        stop(ctx)
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private lateinit var blockPrefs: BlockPrefs
    private lateinit var database: AppDatabase
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastPenaltyCheckAt = 0L
    private var lastEventQueryAt = 0L
    private var currentForegroundPkg: String? = null
    private var lastBlockedPkg: String? = null
    private var lastBlockedAt = 0L
    private var defaultLauncherPkg: String? = null

    override fun onCreate() {
        super.onCreate()
        blockPrefs = BlockPrefs(applicationContext)
        database = AppDatabase.getInstance(applicationContext)
        defaultLauncherPkg = resolveDefaultLauncherPackage()
        createChannel()
        ensureForeground()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoringAndSelf()
            return START_NOT_STICKY
        }
        ensureForeground()
        startPollingLoop()
        return START_STICKY
    }

    private fun startPollingLoop() {
        if (pollJob?.isActive == true) return
        pollJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (!BlockerPermissions.hasUsageAccessPermission(applicationContext)) {
                        stopMonitoringAndSelf()
                        break
                    }

                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (pm != null && !pm.isInteractive) {
                        delay(SCREEN_OFF_POLL_MS)
                        continue
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastPenaltyCheckAt > 20_000L) {
                        lastPenaltyCheckAt = now
                        try {
                            val autoDel = runCatching {
                                UserPreferences(applicationContext).isAutoDeleteMissedTasksEnabled()
                            }.getOrDefault(false)
                            TaskRepository(database).applyOverduePenalties(now, autoDeleteMissed = autoDel)
                        } catch (_: Throwable) {}
                    }

                    val state = blockPrefs.state.first()
                    val stats = database.playerStatsDao().getPlayerStats()
                    val health = stats?.health ?: 100

                    if (!shouldRunFor(state, health)) {
                        stopMonitoringAndSelf()
                        break
                    }

                    val fgPkg = detectForegroundPackage(now)
                    if (fgPkg != null && !state.isScrollSessionActive(now)) {
                        evaluateAndBlockIfNeeded(fgPkg, state, health, now)
                    }
                } catch (_: Throwable) {}

                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun detectForegroundPackage(now: Long): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val queryStart = if (lastEventQueryAt == 0L) {
            now - 60_000L
        } else {
            (lastEventQueryAt - 2_000L).coerceAtLeast(now - 30_000L)
        }

        try {
            val usageEvents = usm.queryEvents(queryStart, now)
            val event = UsageEvents.Event()
            var latestResumedPkg: String? = null
            var latestTs = 0L

            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                val isResumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (isResumed && !event.packageName.isNullOrBlank() && event.timeStamp >= latestTs) {
                    latestTs = event.timeStamp
                    latestResumedPkg = event.packageName
                }
            }

            lastEventQueryAt = now
            if (latestResumedPkg != null) {
                currentForegroundPkg = latestResumedPkg
                return currentForegroundPkg
            }
        } catch (_: Throwable) {}

        if (currentForegroundPkg == null) {
            try {
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 60_000L, now)
                currentForegroundPkg = stats?.maxByOrNull { it.lastTimeUsed }?.packageName
            } catch (_: Throwable) {}
        }
        return currentForegroundPkg
    }

    private fun evaluateAndBlockIfNeeded(
        pkg: String,
        state: BlockState,
        health: Int,
        now: Long
    ) {
        if (pkg == packageName) return
        if (pkg in PROTECTED_PACKAGES) return
        if (defaultLauncherPkg != null && pkg == defaultLauncherPkg) return
        if (pkg == lastBlockedPkg && now - lastBlockedAt < 1200L) return

        val testOn = state.mode == BlockMode.TEST
        val strictOn = state.mode == BlockMode.STRICT
        val sealLockOn = state.sealLockEnabled && state.hasRegisteredSeal
        val healthLow = health < 40

        val shouldBlock = when {
            testOn || sealLockOn -> pkg in state.selectedPackages
            healthLow -> if (strictOn) true else pkg in state.selectedPackages
            else -> false
        }
        if (!shouldBlock) return

        lastBlockedPkg = pkg
        lastBlockedAt = now
        mainHandler.post { launchOverlayWithRetry(pkg, retries = 2) }
    }

    private fun launchOverlayWithRetry(pkg: String, retries: Int) {
        try {
            val intent = Intent(applicationContext, BlockOverlayActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                putExtra("blocked_pkg", pkg)
            }
            applicationContext.startActivity(intent)
        } catch (_: Throwable) {
            if (retries > 0) {
                mainHandler.postDelayed({ launchOverlayWithRetry(pkg, retries - 1) }, 300L)
            } else {
                try {
                    Toast.makeText(applicationContext, "Blocked: $pkg", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun resolveDefaultLauncherPackage(): String? {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.resolveActivity(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved?.activityInfo?.packageName
        } catch (_: Throwable) {
            null
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "App Blocker Protection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active while focus or schedule app blocking is enabled"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun ensureForeground() {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("SL Tasker Focus Shield Active")
            .setContentText("Monitoring selected distractions during active focus rules")
            .setOngoing(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun stopMonitoringAndSelf() {
        pollJob?.cancel()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onDestroy() {
        pollJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
