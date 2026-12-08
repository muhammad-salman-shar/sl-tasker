package com.neurasamu.build.sl_tasker.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.neurasamu.build.sl_tasker.data.db.AppDatabase
import com.neurasamu.build.sl_tasker.data.repository.TaskRepository
import com.neurasamu.build.sl_tasker.data.timer.ActiveTimer
import com.neurasamu.build.sl_tasker.data.timer.TimerRuntime
import com.neurasamu.build.sl_tasker.data.timer.TimerStore
import com.neurasamu.build.sl_tasker.util.SoundFx
import com.neurasamu.build.sl_tasker.ui.timer.TimerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TimerService : Service() {

    companion object {
        const val CHANNEL_ID = "timer_fgs_channel"
        const val NOTIF_ID = 9101
        const val ACTION_START = "TIMER_ACTION_START"
        const val ACTION_PAUSE = "TIMER_ACTION_PAUSE"
        const val ACTION_RESUME = "TIMER_ACTION_RESUME"
        const val ACTION_GIVE_UP = "TIMER_ACTION_GIVE_UP"
        const val ACTION_STOP = "TIMER_ACTION_STOP"
        const val ACTION_SHOW_OVERLAY = "TIMER_ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "TIMER_ACTION_HIDE_OVERLAY"
        const val EXTRA_OCC_ID = "extra_occ_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MINUTES = "extra_minutes"
        const val EXTRA_ACCENT = "extra_accent"
        const val EXTRA_STEP_GOAL = "extra_step_goal"

        fun startIntent(ctx: Context, timer: ActiveTimer): Intent =
            Intent(ctx, TimerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_OCC_ID, timer.occurrenceId)
                putExtra(EXTRA_TITLE, timer.taskTitle)
                putExtra(EXTRA_MINUTES, timer.durationMinutes)
                putExtra(EXTRA_ACCENT, timer.accentColorArgb)
                putExtra(EXTRA_STEP_GOAL, timer.stepGoal)
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tickJob: Job? = null
    private var store: TimerStore? = null
    private var repository: TaskRepository? = null

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var timeLabel: TextView? = null
    private var pauseBtn: TextView? = null
    private var expandedContainer: LinearLayout? = null
    private var collapsedView: TextView? = null
    private var overlayVisible = false
    private var overlayAllowed = false
    private var overlayCollapsed = false
    private var stepWakeLock: android.os.PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        store = TimerStore(applicationContext)
        repository = TaskRepository(AppDatabase.getInstance(applicationContext))
        createChannel()
        ensureForeground("SL Tasker")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_PAUSE -> handlePause()
            ACTION_RESUME -> handleResume()
            ACTION_GIVE_UP -> handleGiveUp()
            ACTION_STOP -> handleStop()
            ACTION_SHOW_OVERLAY -> showOverlay()
            ACTION_HIDE_OVERLAY -> hideOverlay()
            else -> {
                // Service recreated — reload from store
                scope.launch {
                    val saved = store?.load()
                    if (saved != null) {
                        TimerRuntime.set(saved)
                        startTicker()
                        if (overlayVisible) ensureOverlay()
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun handleStart(intent: Intent) {
        val occId = intent.getLongExtra(EXTRA_OCC_ID, -1L)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Task"
        val minutes = intent.getIntExtra(EXTRA_MINUTES, 1).coerceAtLeast(1)
        val accent = intent.getIntExtra(EXTRA_ACCENT, 0xFF00E5FF.toInt())

        // Avoid duplicate start if already running same occurrence
        val existing = TimerRuntime.active.value
        if (existing != null && existing.occurrenceId == occId && (existing.isStepMode || existing.remainingSeconds() > 0)) {
            return
        }

        val stepGoal = intent.getIntExtra(EXTRA_STEP_GOAL, 0).coerceAtLeast(0)
        if (stepGoal > 0) {
            acquireStepWakeLock()
            try { com.neurasamu.build.sl_tasker.util.StepTrackerManager.restartListening(applicationContext) } catch (_: Throwable) {}
        } else {
            releaseStepWakeLock()
        }
        val initialSteps = com.neurasamu.build.sl_tasker.util.StepTrackerManager.todaySteps.value
        val timer = ActiveTimer(
            occurrenceId = occId,
            taskTitle = title,
            totalSeconds = minutes * 60,
            startedAtMillis = System.currentTimeMillis(),
            elapsedBeforePauseSeconds = 0,
            elapsedRealtimeAtStart = android.os.SystemClock.elapsedRealtime(),
            isPaused = false,
            accentColorArgb = accent,
            durationMinutes = minutes,
            stepGoal = stepGoal,
            initialStepsAtStart = initialSteps
        )
        TimerRuntime.set(timer)
        scope.launch { store?.save(timer) }
        ensureForeground(
            if (stepGoal > 0) "Steps: $title (0/$stepGoal)" else "Timer: $title",
            isStep = stepGoal > 0
        )
        startTicker()
        // Overlay starts hidden — TimerActivity will hide/show as needed
    }

    private fun handlePause() {
        val t = TimerRuntime.active.value ?: return
        if (t.isPaused) return
        val paused = t.copy(
            isPaused = true,
            elapsedBeforePauseSeconds = t.elapsedNow(),
            startedAtMillis = System.currentTimeMillis()
        )
        TimerRuntime.set(paused)
        scope.launch { store?.save(paused) }
        updateOverlayUi()
    }

    private fun handleResume() {
        val t = TimerRuntime.active.value ?: return
        if (!t.isPaused) return
        val resumed = t.copy(
            isPaused = false,
            startedAtMillis = System.currentTimeMillis(),
            elapsedRealtimeAtStart = android.os.SystemClock.elapsedRealtime()
        )
        TimerRuntime.set(resumed)
        scope.launch { store?.save(resumed) }
        updateOverlayUi()
    }

    private fun handleGiveUp() {
        val t = TimerRuntime.active.value ?: return
        scope.launch {
            try { repository?.dropHealth(40) } catch (_: Throwable) {}
            try { com.neurasamu.build.sl_tasker.util.SoundFx.giveUp() } catch (_: Throwable) {}
            clearTimerAndStop()
        }
    }

    private fun handleStop() {
        scope.launch { clearTimerAndStop() }
    }

    private suspend fun clearTimerAndStop() {
        tickJob?.cancel()
        TimerRuntime.set(null)
        try { store?.clear() } catch (_: Throwable) {}
        releaseStepWakeLock()
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = scope.launch {
            var tickCount = 0
            while (true) {
                delay(500L)
                tickCount++
                val t = TimerRuntime.active.value ?: break
                if (t.isStepMode && !t.isPaused && tickCount % 4 == 0) {
                    try { com.neurasamu.build.sl_tasker.util.StepTrackerManager.flushAndEnsureListening(applicationContext) } catch (_: Throwable) {}
                    val curWalked = t.sessionSteps(com.neurasamu.build.sl_tasker.util.StepTrackerManager.todaySteps.value)
                    ensureForeground("Steps: ${t.taskTitle} ($curWalked/${t.stepGoal})", isStep = true)
                }
                val doneBySteps = t.isStepMode &&
                    t.sessionSteps(com.neurasamu.build.sl_tasker.util.StepTrackerManager.todaySteps.value) >= t.stepGoal
                val doneByTime = !t.isStepMode && t.remainingSeconds() <= 0
                if (doneBySteps || doneByTime) {
                    onTimerComplete(t)
                    break
                }
                updateOverlayUi()
            }
        }
    }

    private suspend fun onTimerComplete(t: ActiveTimer) {
        try { repository?.completeOccurrence(t.occurrenceId) } catch (_: Throwable) {}
        try { com.neurasamu.build.sl_tasker.util.SoundFx.timerEnd() } catch (_: Throwable) {}
        // give beep time before closing
        kotlinx.coroutines.delay(4000L)
        clearTimerAndStop()
    }

    // ---- Overlay (shown when app backgrounded / timer screen dismissed) ----

    fun showOverlay() {
        overlayVisible = true
        if (TimerRuntime.active.value != null) ensureOverlay()
    }

    fun hideOverlay() {
        overlayVisible = false
        removeOverlay()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOverlay() {
        if (overlayView != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.canDrawOverlays(this)) {
            overlayAllowed = false
            return
        }
        overlayAllowed = true

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val accent = TimerRuntime.active.value?.accentColorArgb ?: 0xFF00E5FF.toInt()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = android.widget.FrameLayout(this)

        // ================ COLLAPSED VIEW: circle with just MM or SS ================
        val collapsedView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE0A0E18.toInt())
                setStroke(dp(2), accent)
            }
        }
        val collapsedParams = android.widget.FrameLayout.LayoutParams(dp(34), dp(34))

        // ================ EXPANDED VIEW ================
        val expandedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = 28f * density
                setColor(0xE60A0E18.toInt())
                setStroke(dp(1.5f.toInt()), accent)
            }
        }

        val initTimer = TimerRuntime.active.value
        val timeLabel = TextView(this).apply {
            text = if (initTimer?.isStepMode == true) "👟 0/${initTimer.stepGoal}" else "00:00"
            setTextColor(Color.WHITE)
            textSize = if (initTimer?.isStepMode == true) 13f else 15f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, 0, dp(8), 0)
        }
        expandedContainer.addView(timeLabel)

        val pauseBtn = TextView(this).apply {
            text = "❚❚"
            setTextColor(accent)
            textSize = 16f
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                if (TimerRuntime.active.value?.isPaused == true) {
                    startService(Intent(this@TimerService, TimerService::class.java).apply {
                        action = ACTION_RESUME
                    })
                } else {
                    startService(Intent(this@TimerService, TimerService::class.java).apply {
                        action = ACTION_PAUSE
                    })
                }
            }
        }
        expandedContainer.addView(pauseBtn)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFFF1744.toInt())
            textSize = 16f
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                startService(Intent(this@TimerService, TimerService::class.java).apply {
                    action = ACTION_GIVE_UP
                })
            }
        }
        expandedContainer.addView(closeBtn)

        val collapseBtn = TextView(this).apply {
            text = "▼"
            setTextColor(accent)
            textSize = 18f
            setPadding(dp(6), 0, 0, 0)
            setOnClickListener {
                overlayCollapsed = true
                switchOverlay(root, wm, true, accent)
                updateOverlayUi()
            }
        }

        // Insert collapse button at LEFT (index 0) — "left side, near time"
        expandedContainer.addView(collapseBtn, 0)

        val expandedParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
        )

        // Start with initial state
        if (overlayCollapsed) {
            root.addView(collapsedView, collapsedParams)
        } else {
            root.addView(expandedContainer, expandedParams)
        }

        // Hold references
        this.expandedContainer = expandedContainer
        this.collapsedView = collapsedView
        this.timeLabel = timeLabel
        this.pauseBtn = pauseBtn

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - dp(200)
            y = dp(200)
        }

        // Drag handling on root (works for both collapsed and expanded)
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downTime = 0L

        root.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    downTime = System.currentTimeMillis()
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (kotlin.math.abs(dx) > 10 || kotlin.math.abs(dy) > 10) moved = true
                    params.x = (startX + dx).toInt()
                    params.y = (startY + dy).toInt()
                    try { wm.updateViewLayout(root, params) } catch (_: Throwable) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && System.currentTimeMillis() - downTime < 250) {
                        if (overlayCollapsed) {
                            overlayCollapsed = false
                            switchOverlay(root, wm, false, accent)
                            updateOverlayUi()
                        } else {
                            try {
                                startActivity(Intent(this@TimerService, TimerActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                            } catch (_: Throwable) {}
                        }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(root, params)
            overlayView = root
            overlayParams = params
            updateOverlayUi()
        } catch (_: Throwable) {
            overlayView = null
        }
    }

    private fun switchOverlay(
        root: android.widget.FrameLayout,
        wm: WindowManager,
        collapse: Boolean,
        accent: Int
    ) {
        root.removeAllViews()
        val density = resources.displayMetrics.density
        val sizePx = (34 * density).toInt()
        if (collapse) {
            val cv = this.collapsedView ?: return
            root.addView(cv, android.widget.FrameLayout.LayoutParams(sizePx, sizePx))
        } else {
            val ec = this.expandedContainer ?: return
            root.addView(ec, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun removeOverlay() {
        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (_: Throwable) {}
        overlayView = null
        overlayParams = null
        timeLabel = null
        pauseBtn = null
    }

    private fun updateOverlayUi() {
        val t = TimerRuntime.active.value ?: return
        pauseBtn?.text = if (t.isPaused) "▶" else "❚❚"
        if (t.isStepMode) {
            val walked = t.sessionSteps(com.neurasamu.build.sl_tasker.util.StepTrackerManager.todaySteps.value)
            timeLabel?.text = "👟 $walked/${t.stepGoal}"
            collapsedView?.text = "$walked"
        } else {
            val rem = t.remainingSeconds()
            val mm = rem / 60
            val ss = rem % 60
            timeLabel?.text = "%02d:%02d".format(mm, ss)
            // Collapsed view: MM if > 60s, else SS
            collapsedView?.text = if (rem > 60) "${mm}m" else "${ss}s"
        }
    }

    // ---- Foreground notification ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Task Timer",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun ensureForeground(title: String, isStep: Boolean = false) {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, TimerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(if (isStep) "Step counter running" else "Timer running")
            .setContentText(title)
            .setOngoing(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    private fun acquireStepWakeLock() {
        try {
            if (stepWakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
            stepWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SLTasker:StepQuest")
                .apply {
                    setReferenceCounted(false)
                    acquire(2L * 60L * 60L * 1000L)
                }
        } catch (_: Throwable) {}
    }

    private fun releaseStepWakeLock() {
        try {
            if (stepWakeLock?.isHeld == true) stepWakeLock?.release()
        } catch (_: Throwable) {}
        stepWakeLock = null
    }

    override fun onDestroy() {
        releaseStepWakeLock()
        scope.cancel()
        removeOverlay()
        super.onDestroy()
    }
}
