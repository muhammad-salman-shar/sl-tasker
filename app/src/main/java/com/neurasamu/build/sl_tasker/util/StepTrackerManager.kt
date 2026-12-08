package com.neurasamu.build.sl_tasker.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.neurasamu.build.sl_tasker.data.block.BlockPrefs
import com.neurasamu.build.sl_tasker.data.db.AppDatabase
import com.neurasamu.build.sl_tasker.data.model.PlayerStatsEntity
import com.neurasamu.build.sl_tasker.domain.engine.GamificationEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Calendar
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Adaptive Dual-Sensor Step Counter Manager:
 * 1) Primary: Hardware TYPE_STEP_DETECTOR (instant step events) or TYPE_STEP_COUNTER.
 * 2) Automatic Standby Fallback: Adaptive gravity-calibrated TYPE_ACCELEROMETER stride detector.
 *    If hardware step sensor is missing, unpermitted, or silent for >3.5s while walking,
 *    the stride detector seamlessly counts live steps with zero double-counting.
 */
object StepTrackerManager : SensorEventListener {

    const val STEPS_PER_REWARD = 500
    const val HP_PER_500_STEPS = 25
    const val SCROLL_SECONDS_PER_500_STEPS = 600

    private const val PREFS = "sl_step_tracker_prefs"
    private const val KEY_DAY_EPOCH = "day_epoch"
    private const val KEY_BASELINE_RAW = "baseline_raw"
    private const val KEY_TODAY_STEPS = "today_steps"
    private const val KEY_WEEKLY_STEPS = "weekly_steps"
    private const val KEY_WEEK_EPOCH = "week_epoch"
    private const val KEY_REWARDED_MILESTONES = "rewarded_milestones_today"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var appContext: Context? = null
    @Volatile private var sensorManager: SensorManager? = null
    @Volatile private var isListening = false
    @Volatile private var hardwareRegistered = false
    @Volatile private var hardwareSensorType: Int = -1
    @Volatile private var accelRegistered = false
    @Volatile private var lastHardwareStepMs = 0L

    // Adaptive gravity-tracking accelerometer stride state
    @Volatile private var gravityMag = 9.81f
    @Volatile private var smoothLinear = 0f
    @Volatile private var peakArmed = false
    @Volatile private var lastAccelPeakMs = 0L
    @Volatile private var consecutiveStrides = 0

    private val _todaySteps = MutableStateFlow(0)
    val todaySteps: StateFlow<Int> = _todaySteps

    private val _weeklySteps = MutableStateFlow(0)
    val weeklySteps: StateFlow<Int> = _weeklySteps

    private val _sensorAvailable = MutableStateFlow(true)
    val sensorAvailable: StateFlow<Boolean> = _sensorAvailable

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        rolloverIfNewDay(ctx)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _todaySteps.value = p.getInt(KEY_TODAY_STEPS, 0)
        _weeklySteps.value = p.getInt(KEY_WEEKLY_STEPS, 0)
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        val hasAny = sm?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null ||
            sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
            sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        _sensorAvailable.value = hasAny
    }

    private fun hasActivityRecognitionPermission(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACTIVITY_RECOGNITION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun registerSafe(sm: SensorManager, sensor: Sensor, rate: Int): Boolean {
        return try {
            sm.registerListener(this, sensor, rate, 0) || sm.registerListener(this, sensor, rate)
        } catch (_: Throwable) {
            try {
                sm.registerListener(this, sensor, rate)
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun syncOnceInBackground(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) init(ctx)
        if (isListening) return
        if (!hasActivityRecognitionPermission(ctx)) return
        val sm = sensorManager ?: (ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager) ?: return
        val counter = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        val oneShot = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                try { sm.unregisterListener(this) } catch (_: Throwable) {}
                this@StepTrackerManager.onSensorChanged(event)
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        try {
            sm.registerListener(oneShot, counter, SensorManager.SENSOR_DELAY_NORMAL)
        } catch (_: Throwable) {}
    }

    fun restartListening(context: Context) {
        stopListening()
        startListening(context)
    }

    fun startListening(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) init(ctx)

        val hasActivityPerm = hasActivityRecognitionPermission(ctx)
        if (isListening) {
            // If permission was just granted while running accel-only, re-bind to include hardware step sensor
            if (hasActivityPerm && !hardwareRegistered) {
                stopListening()
            } else {
                try { sensorManager?.flush(this) } catch (_: Throwable) {}
                return
            }
        }

        val sm = sensorManager ?: (ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager) ?: return
        sensorManager = sm

        hardwareRegistered = false
        hardwareSensorType = -1
        accelRegistered = false

        if (hasActivityPerm) {
            val detector = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            val counter = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (detector != null && registerSafe(sm, detector, SensorManager.SENSOR_DELAY_FASTEST)) {
                hardwareRegistered = true
                hardwareSensorType = Sensor.TYPE_STEP_DETECTOR
            } else if (counter != null && registerSafe(sm, counter, SensorManager.SENSOR_DELAY_UI)) {
                hardwareRegistered = true
                hardwareSensorType = Sensor.TYPE_STEP_COUNTER
            }
        }

        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accel != null && registerSafe(sm, accel, SensorManager.SENSOR_DELAY_GAME)) {
            accelRegistered = true
        }

        isListening = hardwareRegistered || accelRegistered
        _sensorAvailable.value = isListening
        if (isListening) {
            try { sm.flush(this) } catch (_: Throwable) {}
        }
    }

    fun flushAndEnsureListening(context: Context) {
        val ctx = context.applicationContext
        val hasActivityPerm = hasActivityRecognitionPermission(ctx)
        if (!isListening || (hasActivityPerm && !hardwareRegistered)) {
            startListening(ctx)
            return
        }
        try {
            sensorManager?.flush(this)
        } catch (_: Throwable) {}
    }

    fun stopListening() {
        if (!isListening) return
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {}
        isListening = false
        hardwareRegistered = false
        hardwareSensorType = -1
        accelRegistered = false
        consecutiveStrides = 0
        peakArmed = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val ctx = appContext ?: return
        val ev = event ?: return
        rolloverIfNewDay(ctx)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        when (ev.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> {
                lastHardwareStepMs = System.currentTimeMillis()
                consecutiveStrides = 0
                val inc = ev.values.size.coerceAtLeast(1)
                applyDeltaSteps(ctx, p, inc, explicitToday = null)
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val rawTotal = ev.values.firstOrNull()?.toInt() ?: return
                val savedBaseline = p.getInt(KEY_BASELINE_RAW, -1)
                if (savedBaseline < 0 || rawTotal < savedBaseline) {
                    val carryOver = p.getInt(KEY_TODAY_STEPS, 0)
                    p.edit().putInt(KEY_BASELINE_RAW, rawTotal - carryOver).apply()
                    return
                }
                val newToday = (rawTotal - savedBaseline).coerceAtLeast(0)
                val prevToday = p.getInt(KEY_TODAY_STEPS, 0)
                val delta = (newToday - prevToday).coerceAtLeast(0)
                if (delta > 0) {
                    lastHardwareStepMs = System.currentTimeMillis()
                    consecutiveStrides = 0
                    applyDeltaSteps(ctx, p, delta, explicitToday = newToday)
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val now = System.currentTimeMillis()
                // Stay completely quiet when hardware step sensor is actively firing
                if (hardwareRegistered && (now - lastHardwareStepMs) < 3500L) {
                    return
                }
                val x = ev.values.getOrNull(0) ?: return
                val y = ev.values.getOrNull(1) ?: return
                val z = ev.values.getOrNull(2) ?: return
                val mag = sqrt(x * x + y * y + z * z)
                gravityMag = 0.96f * gravityMag + 0.04f * mag
                val linear = mag - gravityMag
                smoothLinear = 0.55f * smoothLinear + 0.45f * linear

                if (smoothLinear > 1.15f && !peakArmed && (now - lastAccelPeakMs) >= 280L) {
                    peakArmed = true
                    if ((now - lastAccelPeakMs) <= 1800L) {
                        consecutiveStrides++
                    } else {
                        consecutiveStrides = 1
                    }
                    lastAccelPeakMs = now

                    // Require 2 rhythmic strides to ignore random phone pickups, then count every step
                    if (consecutiveStrides >= 2) {
                        val inc = if (consecutiveStrides == 2) 2 else 1
                        if (hardwareSensorType == Sensor.TYPE_STEP_COUNTER) {
                            val savedBaseline = p.getInt(KEY_BASELINE_RAW, -1)
                            if (savedBaseline >= 0) {
                                p.edit().putInt(KEY_BASELINE_RAW, savedBaseline + inc).apply()
                            }
                        }
                        applyDeltaSteps(ctx, p, inc, explicitToday = null)
                    }
                } else if (smoothLinear < 0.35f) {
                    peakArmed = false
                }
            }
        }
    }

    private fun applyDeltaSteps(
        ctx: Context,
        p: android.content.SharedPreferences,
        delta: Int,
        explicitToday: Int?
    ) {
        val newToday = explicitToday ?: (p.getInt(KEY_TODAY_STEPS, 0) + delta)
        val newWeekly = p.getInt(KEY_WEEKLY_STEPS, 0) + delta
        p.edit()
            .putInt(KEY_TODAY_STEPS, newToday)
            .putInt(KEY_WEEKLY_STEPS, newWeekly)
            .apply()
        _todaySteps.value = newToday
        _weeklySteps.value = newWeekly
        checkAndAwardStepMilestones(ctx, newToday)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun checkAndAwardStepMilestones(ctx: Context, currentSteps: Int) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val earnedMilestones = currentSteps / STEPS_PER_REWARD
        val alreadyAwarded = p.getInt(KEY_REWARDED_MILESTONES, 0)
        if (earnedMilestones <= alreadyAwarded) return

        val newlyEarned = earnedMilestones - alreadyAwarded
        p.edit().putInt(KEY_REWARDED_MILESTONES, earnedMilestones).apply()

        val hpGain = newlyEarned * HP_PER_500_STEPS
        val scrollSecGain = newlyEarned * SCROLL_SECONDS_PER_500_STEPS

        scope.launch {
            try {
                val db = AppDatabase.getInstance(ctx)
                val statsDao = db.playerStatsDao()
                val cur = statsDao.getPlayerStats() ?: PlayerStatsEntity()
                val newHp = min(GamificationEngine.MAX_HEALTH, cur.health + hpGain)
                statsDao.insertOrUpdate(
                    cur.copy(
                        health = newHp,
                        recoveryModeActive = if (newHp >= 50) false else cur.recoveryModeActive
                    )
                )
                BlockPrefs(ctx).grantScrollQuotaSeconds(scrollSecGain)
                SystemEvents.toast(
                    "Walk-to-Earn (${earnedMilestones * STEPS_PER_REWARD} steps): +$hpGain HP & +${scrollSecGain / 60}m Scroll Quota!"
                )
            } catch (_: Throwable) {}
        }
    }

    private fun rolloverIfNewDay(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cal = Calendar.getInstance()
        val todayKey = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
        val weekKey = cal.get(Calendar.YEAR) * 100 + cal.get(Calendar.WEEK_OF_YEAR)

        val storedDay = p.getInt(KEY_DAY_EPOCH, -1)
        val storedWeek = p.getInt(KEY_WEEK_EPOCH, -1)

        if (storedDay != todayKey) {
            p.edit()
                .putInt(KEY_DAY_EPOCH, todayKey)
                .putInt(KEY_BASELINE_RAW, -1)
                .putInt(KEY_TODAY_STEPS, 0)
                .putInt(KEY_REWARDED_MILESTONES, 0)
                .apply()
            _todaySteps.value = 0
        }
        if (storedWeek != weekKey) {
            p.edit()
                .putInt(KEY_WEEK_EPOCH, weekKey)
                .putInt(KEY_WEEKLY_STEPS, 0)
                .apply()
            _weeklySteps.value = 0
        }
    }
}
