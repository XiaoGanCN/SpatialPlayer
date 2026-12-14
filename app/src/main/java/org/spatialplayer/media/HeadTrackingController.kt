package org.spatialplayer.media

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Spatial audio head-tracking indicator & root arbitrary-center controller.
 *
 * Pose sources:
 * 1. Direct app `Sensor.TYPE_HEAD_TRACKER` (root-free on ROMs that permit it).
 * 2. Root `HeadTrackingRootHelper` `SENSOR_START` (`HT>RAW` at 25 Hz via `su 1041`, required on
 *    Android 14+ ROMs like Xperia 1 V where `SensorService` restricts `TYPE_HEAD_TRACKER` to
 *    `AID_AUDIOSERVER`).
 * 3. Root `HeadTrackingRootHelper` `LISTEN_START` (`HT>ACTUAL` from `ISpatializerHeadToSoundStagePoseCallback`).
 *
 * Arbitrary center control (verified against `/system/lib64/libheadtracking.so` `ModeSelector::calculate`):
 * - `WORLD_RELATIVE`: `HeadToStage = (H_anchor^-1 * H(t))^-1 * ScreenToStage`
 * - `STATIC` (while phone rotates >= 18 deg within 750 ms): `HeadToStage = ScreenToStage`
 * - Fast head turns (`180 deg` in `< 0.5 s`) NEVER trigger `ANCHOR` or `TRANSFORM` while the phone
 *   is steady, so AOSP's native hardware `WORLD_RELATIVE` tracks at 100% zero-latency speed without
 *   engaging `PoseRateLimiter`.
 * - Only once the head has been genuinely still (`< 8 deg` for `3.8 s`, well before AOSP's `6.0 s`
 *   auto-recenter window) does an atomic `ANCHOR` fire silently at `~0 deg/s` to reset AOSP's timer
 *   while preserving `H_anchor * ScreenToStage == qCenter` invariant forever.
 */
class HeadTrackingController(
    context: Context,
    private val onStateChanged: (State) -> Unit,
) {
    enum class Mode(val label: String) {
        SYSTEM("System default"),
        LOCKED("Locked center"),
        FOLLOW("Follow head"),
    }

    data class State(
        val mode: Mode = Mode.SYSTEM,
        val followDegPerSec: Float = DEFAULT_FOLLOW_DEG_PER_SEC,
        val sensorAvailable: Boolean = false,
        val spatialHeadTrackerAvailable: Boolean = false,
        val rootActive: Boolean = false,
        val rootError: String? = null,
        /** Current head yaw relative to the arbitrary center, in degrees (+right, -left). */
        val relativeYawDeg: Float = 0f,
        val relativePitchDeg: Float = 0f,
        val transport: String = "system",
    )

    private data class Quat(val w: Float, val x: Float, val y: Float, val z: Float)

    private class RootSession(
        val gen: Int,
        val process: Process,
        val writer: BufferedWriter,
        val replies: BlockingQueue<String>,
        val readerThread: Thread,
        val stderrThread: Thread,
    )

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "headtrack-root").apply { isDaemon = true }
    }

    private var active = false
    @Volatile private var mode = Mode.SYSTEM
    @Volatile private var followDegPerSec = DEFAULT_FOLLOW_DEG_PER_SEC

    private var appHeadSensor: Sensor? = null
    private var appSensorRegistered = false
    private var phoneSensor: Sensor? = null
    private var phoneSensorRegistered = false
    @Volatile private var rootRawSensorActive = false
    @Volatile private var actualPoseActive = false
    @Volatile private var spatialHtAvailable = false
    private var lastRawRxMs = 0L
    private var lastActualRxMs = 0L
    private var lastRecoveryAttemptMs = 0L

    private val poseLock = Any()
    private var hasCenter = false
    private var qCenter = IDENTITY
    private var qLastHead = IDENTITY
    private var qPrevHead = IDENTITY
    private var qAnchorHead = IDENTITY
    private var qLastSentTransform = IDENTITY
    private var lastRawSampleMs = 0L
    private var lastAnchorMs = 0L
    private var lastTransformSentMs = 0L
    private var lastDebugLogMs = 0L
    private var lastUiPushMs = 0L

    // True head-stillness tracker (mirrors AOSP autoRecenterWindowDuration = 6000 ms / 10.5 deg).
    private var hasStillRef = false
    private var qStillRef = IDENTITY
    private var stillSinceMs = 0L
    private var systemRecentering = false

    // Rolling 750 ms phone-motion tracker (mirrors AOSP ScreenStillnessDetector: 750 ms / 15 deg).
    private var hasPhoneRef = false
    private var qPhoneRef = IDENTITY
    private var phoneRefMs = 0L
    private var phoneMovingUntilMs = 0L
    private var needsPostSpinReanchor = false

    private val sessionGen = AtomicInteger(0)
    @Volatile private var session: RootSession? = null
    private val rootReady = AtomicBoolean(false)
    @Volatile private var rootError: String? = null
    @Volatile private var lastStderr: String? = null
    @Volatile private var transportLabel = "system"

    @Volatile private var currentState = State()
    val state: State get() = currentState

    private val sensorPollRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            val nowMs = SystemClock.uptimeMillis()
            if (appHeadSensor == null) {
                findAppHeadTrackerSensor()?.let { attachAppHeadSensor(it) }
            }
            if (rootRawSensorActive && lastRawRxMs > 0L && nowMs - lastRawRxMs > 4_500L) {
                rootRawSensorActive = false
            }
            if (actualPoseActive && lastActualRxMs > 0L && nowMs - lastActualRxMs > 4_500L) {
                actualPoseActive = false
            }
            // Query AudioService Spatializer off the UI thread so periodic polling never stalls frames.
            if (!ioExecutor.isShutdown) {
                ioExecutor.execute {
                    if (!active) return@execute
                    val prevSpatial = spatialHtAvailable
                    val nextSpatial = DeviceCapabilities.spatialSnapshot(appContext, forceRefresh = true).headTrackerAvailable
                    spatialHtAvailable = nextSpatial
                    val streamMissing = appHeadSensor == null && !rootRawSensorActive && !actualPoseActive
                    val helperDead = !rootReady.get() || session?.process?.isAlive != true
                    val tMs = SystemClock.uptimeMillis()
                    if ((helperDead || (nextSpatial && streamMissing)) &&
                        tMs - lastRecoveryAttemptMs >= 5_000L
                    ) {
                        lastRecoveryAttemptMs = tMs
                        Log.i(TAG, "watchdog recovering head tracking (helperDead=$helperDead streamMissing=$streamMissing)")
                        mainHandler.post { if (active) applyMode(retryRoot = true, preserveCenter = true) }
                    } else if (prevSpatial != nextSpatial) {
                        mainHandler.post { if (active) publishState(currentState.relativeYawDeg, currentState.relativePitchDeg) }
                    }
                }
            }
            mainHandler.postDelayed(this, 2_500L)
        }
    }

    private val dynamicCallback = object : SensorManager.DynamicSensorCallback() {
        override fun onDynamicSensorConnected(sensor: Sensor) {
            if (sensor.type == Sensor.TYPE_HEAD_TRACKER) {
                attachAppHeadSensor(sensor)
            }
        }

        override fun onDynamicSensorDisconnected(sensor: Sensor) {
            if (sensor === appHeadSensor) {
                detachAppHeadSensor()
            }
        }
    }

    private val phoneMotionListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < 3) return
            val qPhone = if (event.values.size >= 4) {
                normalize(Quat(event.values[3], event.values[0], event.values[1], event.values[2]))
            } else {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val w = sqrt((1f - x * x - y * y - z * z).coerceAtLeast(0f))
                normalize(Quat(w, x, y, z))
            }
            val nowMs = SystemClock.uptimeMillis()
            synchronized(poseLock) {
                if (!hasPhoneRef) {
                    qPhoneRef = qPhone
                    phoneRefMs = nowMs
                    hasPhoneRef = true
                    return
                }
                val elapsed = nowMs - phoneRefMs
                val movedDeg = angularDistanceDeg(qPhoneRef, qPhone)
                if (movedDeg >= PHONE_MOVE_THRESHOLD_DEG && elapsed <= PHONE_WINDOW_MS) {
                    // Genuine rapid phone rotation matching AOSP's ScreenStillnessDetector!
                    qPhoneRef = qPhone
                    phoneRefMs = nowMs
                    phoneMovingUntilMs = nowMs + 950L
                    needsPostSpinReanchor = true
                } else if (elapsed >= PHONE_WINDOW_MS) {
                    // Roll the reference window forward so slow wrist drift never falsely triggers.
                    qPhoneRef = qPhone
                    phoneRefMs = nowMs
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val appSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_HEAD_TRACKER || event.values.size < 3) return
            onRawHeadPose(event.values[0], event.values[1], event.values[2], fromRoot = false)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Processes raw un-recentered 25 Hz `TYPE_HEAD_TRACKER` pose from either app or root helper. */
    private fun onRawHeadPose(rx: Float, ry: Float, rz: Float, fromRoot: Boolean) {
        val nowMs = SystemClock.uptimeMillis()
        if (fromRoot) {
            lastRawRxMs = nowMs
            rootRawSensorActive = true
        }
        val qHead = rotVecToQuat(rx, ry, rz)

        val yawDeg: Float
        val pitchDeg: Float
        var commandToSend: String? = null

        synchronized(poseLock) {
            val dtSec = if (lastRawSampleMs > 0L) {
                ((nowMs - lastRawSampleMs) / 1000f).coerceIn(0f, 0.25f)
            } else {
                0f
            }
            lastRawSampleMs = nowMs

            val headSpeedDegPerSec = if (hasCenter && dtSec > 0.005f) {
                angularDistanceDeg(qPrevHead, qHead) / dtSec
            } else {
                0f
            }
            qPrevHead = qHead
            qLastHead = qHead

            if (!hasCenter) {
                qCenter = qHead
                qAnchorHead = qHead
                qLastSentTransform = IDENTITY
                qStillRef = qHead
                hasStillRef = true
                stillSinceMs = nowMs
                systemRecentering = false
                hasCenter = true
                lastAnchorMs = nowMs
            } else {
                // Update true stillness window (< 8 deg movement) used by both SYSTEM mirror and
                // stillness-only ANCHOR prevention in LOCKED/FOLLOW.
                if (!hasStillRef || angularDistanceDeg(qStillRef, qHead) >= HEAD_STILL_THRESHOLD_DEG) {
                    qStillRef = qHead
                    stillSinceMs = nowMs
                    hasStillRef = true
                    systemRecentering = false
                }

                if (mode == Mode.FOLLOW && dtSec > 0f) {
                    qCenter = slewToward(qCenter, qHead, followDegPerSec, dtSec)
                    systemRecentering = false
                } else if (mode == Mode.SYSTEM) {
                    val actualFresh = actualPoseActive && (nowMs - lastActualRxMs < 800L)
                    if (!actualFresh) {
                        if (nowMs - stillSinceMs >= SYSTEM_AUTO_RECENTER_MS) {
                            systemRecentering = true
                        }
                        if (systemRecentering && dtSec > 0f) {
                            qCenter = slewToward(qCenter, qHead, 90f, dtSec)
                            if (angularDistanceDeg(qCenter, qHead) < 0.5f) {
                                qCenter = qHead
                                systemRecentering = false
                                stillSinceMs = nowMs
                            }
                        }
                    }
                }
            }

            val qRel = mul(conjugate(qCenter), qHead)
            yawDeg = -extractYawDeg(qRel)
            pitchDeg = extractPitchDeg(qRel)

            if (mode != Mode.SYSTEM && rootReady.get()) {
                val phoneMoving = nowMs < phoneMovingUntilMs
                val sinceAnchorMs = nowMs - lastAnchorMs
                val sinceTransformMs = nowMs - lastTransformSentMs
                val headStillDurationMs = nowMs - stillSinceMs

                if (phoneMoving) {
                    // Phone is genuinely rotating (>= 18 deg / 750 ms): AOSP enters STATIC
                    // (HeadToStage = ScreenToStage), so drive ScreenToStage directly.
                    if (sinceTransformMs >= DIRECT_UPDATE_INTERVAL_MS) {
                        val sDirect = normalize(mul(conjugate(qHead), qCenter))
                        if (angularDistanceDeg(qLastSentTransform, sDirect) >= TRANSFORM_DEADBAND_DEG) {
                            qLastSentTransform = sDirect
                            qAnchorHead = qHead
                            lastTransformSentMs = nowMs
                            val v = quatToRotVec(sDirect)
                            commandToSend = "TRANSFORM ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
                        }
                    }
                } else if (needsPostSpinReanchor ||
                    (headStillDurationMs >= ANCHOR_STILL_INTERVAL_MS &&
                        sinceAnchorMs >= ANCHOR_STILL_INTERVAL_MS &&
                        headSpeedDegPerSec < STEADY_SPEED_DEG_PER_SEC)
                ) {
                    // Fire ANCHOR ONLY while the head is genuinely still (4.8 s < AOSP's 6.0 s)
                    // or right after a phone spin settles — never mid-turn, so fast 180 deg turns
                    // track at 100% native hardware speed with PoseRateLimiter never triggered.
                    val wasPostSpin = needsPostSpinReanchor
                    needsPostSpinReanchor = false
                    val driftFromAnchorDeg = angularDistanceDeg(qHead, qAnchorHead)
                    lastAnchorMs = nowMs
                    stillSinceMs = nowMs
                    qStillRef = qHead
                    if (!wasPostSpin && driftFromAnchorDeg < 2.0f && mode == Mode.LOCKED) {
                        // Head is already at qAnchorHead: ScreenToStage is already exact, so a
                        // single RECENTER resets AOSP's 6 s timer with zero 2-IPC phase discontinuity.
                        qAnchorHead = qHead
                        commandToSend = "RECENTER"
                    } else {
                        val sAnchor = normalize(mul(conjugate(qHead), qCenter))
                        qAnchorHead = qHead
                        qLastSentTransform = sAnchor
                        lastTransformSentMs = nowMs
                        val v = quatToRotVec(sAnchor)
                        commandToSend = "ANCHOR ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
                    }
                } else if (mode == Mode.FOLLOW && sinceTransformMs >= DIRECT_UPDATE_INTERVAL_MS) {
                    val sFollow = normalize(mul(conjugate(qAnchorHead), qCenter))
                    if (angularDistanceDeg(qLastSentTransform, sFollow) >= TRANSFORM_DEADBAND_DEG) {
                        qLastSentTransform = sFollow
                        lastTransformSentMs = nowMs
                        val v = quatToRotVec(sFollow)
                        commandToSend = "TRANSFORM ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
                    }
                }
            }
        }

        if (commandToSend != null) {
            if (nowMs - lastDebugLogMs >= 1_500L) {
                lastDebugLogMs = nowMs
                Log.i(TAG, "mode=$mode yaw=${fmt(yawDeg)} cmd=$commandToSend")
            }
            sendAsync(commandToSend)
        }

        pushPoseToUi(yawDeg, pitchDeg)
    }

    /** Live pose from audioserver `ISpatializerHeadToSoundStagePoseCallback`. */
    private fun onActualPoseFromSystem(rx: Float, ry: Float, rz: Float) {
        val nowMs = SystemClock.uptimeMillis()
        lastActualRxMs = nowMs
        val becameActive = !actualPoseActive
        actualPoseActive = true
        val actualHeadToStage = rotVecToQuat(rx, ry, rz)
        val qHeadRelStage = conjugate(actualHeadToStage)

        if (mode == Mode.SYSTEM) {
            synchronized(poseLock) {
                if (hasCenter) {
                    qCenter = normalize(mul(qLastHead, actualHeadToStage))
                }
            }
            val yawDeg = -extractYawDeg(qHeadRelStage)
            val pitchDeg = extractPitchDeg(qHeadRelStage)
            if (becameActive) {
                lastUiPushMs = nowMs
                publishState(yawDeg, pitchDeg)
            } else {
                pushPoseToUi(yawDeg, pitchDeg)
            }
            return
        }

        if (appHeadSensor != null || rootRawSensorActive) return

        val yawDeg = -extractYawDeg(qHeadRelStage)
        val pitchDeg = extractPitchDeg(qHeadRelStage)
        if (becameActive) {
            lastUiPushMs = nowMs
            publishState(yawDeg, pitchDeg)
        } else {
            pushPoseToUi(yawDeg, pitchDeg)
        }
    }

    private fun pushPoseToUi(yawDeg: Float, pitchDeg: Float) {
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastUiPushMs >= 32L) {
            lastUiPushMs = nowMs
            publishState(yawDeg, pitchDeg)
        }
    }

    fun start(initialMode: Mode, followSpeed: Float) {
        val modeChanged = initialMode != mode
        mode = initialMode
        followDegPerSec = followSpeed.coerceIn(MIN_FOLLOW_DEG_PER_SEC, MAX_FOLLOW_DEG_PER_SEC)
        spatialHtAvailable = DeviceCapabilities.spatialSnapshot(appContext).headTrackerAvailable
        if (active) {
            // Already running (e.g. kept alive across screen-off background playback):
            // preserve the locked center and only recover if helper/sensor dropped!
            if (modeChanged || !rootReady.get() || session?.process?.isAlive != true) {
                applyMode(retryRoot = true, preserveCenter = !modeChanged)
            } else {
                refreshIfNeeded()
            }
            return
        }
        active = true
        sensorManager?.registerDynamicSensorCallback(dynamicCallback, mainHandler)
        findAppHeadTrackerSensor()?.let { attachAppHeadSensor(it) }
        mainHandler.removeCallbacks(sensorPollRunnable)
        mainHandler.postDelayed(sensorPollRunnable, 2_500L)
        applyMode(retryRoot = true, preserveCenter = false)
        publishState(0f, 0f)
    }

    fun refreshIfNeeded() {
        if (!active) return
        spatialHtAvailable = DeviceCapabilities.spatialSnapshot(appContext).headTrackerAvailable
        if (appHeadSensor == null) {
            findAppHeadTrackerSensor()?.let { attachAppHeadSensor(it) }
        }
        val helperDead = !rootReady.get() || session?.process?.isAlive != true
        val streamDead = appHeadSensor == null && !rootRawSensorActive && !actualPoseActive
        if (helperDead || (spatialHtAvailable && streamDead)) {
            applyMode(retryRoot = true, preserveCenter = true)
        } else {
            publishState(currentState.relativeYawDeg, currentState.relativePitchDeg)
        }
    }

    fun configure(newMode: Mode, followSpeed: Float) {
        val modeChanged = newMode != mode
        mode = newMode
        followDegPerSec = followSpeed.coerceIn(MIN_FOLLOW_DEG_PER_SEC, MAX_FOLLOW_DEG_PER_SEC)
        val helperDead = !rootReady.get() || session?.process?.isAlive != true
        if (modeChanged || helperDead) {
            val nowMs = SystemClock.uptimeMillis()
            synchronized(poseLock) {
                if (modeChanged && hasCenter) {
                    qCenter = qLastHead
                    qAnchorHead = qLastHead
                    qLastSentTransform = IDENTITY
                    qStillRef = qLastHead
                    stillSinceMs = nowMs
                    lastAnchorMs = nowMs
                    lastTransformSentMs = nowMs
                    needsPostSpinReanchor = false
                }
            }
            applyMode(retryRoot = true, preserveCenter = !modeChanged)
        }
        publishState(currentState.relativeYawDeg, currentState.relativePitchDeg)
    }

    /**
     * Manually aims the soundstage center to [stageYawDeg] clockwise relative to the user's
     * current head orientation (`0°` = straight ahead, `+90°` = right ear, `-90°` = left ear).
     *
     * Uses low-latency `TRANSFORM` updates while dragging ([commitAnchor] = false) and commits a
     * clean `ANCHOR` on release ([commitAnchor] = true). Automatically switches from `SYSTEM` to
     * `LOCKED` so the manually placed soundstage stays anchored.
     */
    fun setCenterOffsetFromHead(stageYawDeg: Float, commitAnchor: Boolean) {
        val nowMs = SystemClock.uptimeMillis()
        val rad = Math.toRadians(stageYawDeg.toDouble()).toFloat()
        val qOffset = rotVecToQuat(0f, 0f, -rad)
        var cmd: String? = null
        val yawOut: Float
        val pitchOut: Float
        val switchedToLocked = mode == Mode.SYSTEM
        if (switchedToLocked) {
            mode = Mode.LOCKED
            attachPhoneSensor()
        }
        synchronized(poseLock) {
            if (!hasCenter) {
                qLastHead = IDENTITY
                qAnchorHead = IDENTITY
                hasCenter = true
            }
            qCenter = normalize(mul(qLastHead, qOffset))
            qStillRef = qLastHead
            stillSinceMs = nowMs
            needsPostSpinReanchor = false
            val qRel = mul(conjugate(qCenter), qLastHead)
            yawOut = -extractYawDeg(qRel)
            pitchOut = extractPitchDeg(qRel)

            if (commitAnchor) {
                val sAnchor = normalize(mul(conjugate(qLastHead), qCenter))
                qAnchorHead = qLastHead
                qLastSentTransform = sAnchor
                lastAnchorMs = nowMs
                lastTransformSentMs = nowMs
                val v = quatToRotVec(sAnchor)
                cmd = "ANCHOR ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
            } else if (nowMs - lastTransformSentMs >= 45L) {
                val sLive = normalize(mul(conjugate(qAnchorHead), qCenter))
                qLastSentTransform = sLive
                lastTransformSentMs = nowMs
                val v = quatToRotVec(sLive)
                cmd = "TRANSFORM ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
            }
        }
        if (switchedToLocked) {
            applyMode(retryRoot = true, preserveCenter = true)
        } else if (cmd != null && rootReady.get()) {
            sendAsync(cmd)
        }
        lastUiPushMs = nowMs
        publishState(yawOut, pitchOut)
    }

    fun recenterNow() {
        val nowMs = SystemClock.uptimeMillis()
        synchronized(poseLock) {
            if (hasCenter) {
                qCenter = qLastHead
                qAnchorHead = qLastHead
                qLastSentTransform = IDENTITY
                qStillRef = qLastHead
                stillSinceMs = nowMs
                lastAnchorMs = nowMs
                lastTransformSentMs = nowMs
                needsPostSpinReanchor = false
            }
        }
        ioExecutor.execute {
            if (ensureRootHelper()) {
                sendSync("ANCHOR 0 0 0")
            }
            mainHandler.post { publishState(0f, 0f) }
        }
        publishState(0f, 0f)
    }

    fun stop() {
        if (!active) return
        active = false
        mainHandler.removeCallbacks(sensorPollRunnable)
        sensorManager?.unregisterDynamicSensorCallback(dynamicCallback)
        detachAppHeadSensor()
        detachPhoneSensor()
        rootRawSensorActive = false
        actualPoseActive = false
        synchronized(poseLock) {
            hasCenter = false
            hasPhoneRef = false
            hasStillRef = false
            qAnchorHead = IDENTITY
            qLastSentTransform = IDENTITY
            lastRawSampleMs = 0L
            needsPostSpinReanchor = false
        }
        ioExecutor.execute {
            stopRootHelperLocked(restoreSystem = true)
        }
    }

    fun release() {
        stop()
        ioExecutor.shutdown()
    }

    private fun findAppHeadTrackerSensor(): Sensor? {
        val sm = sensorManager ?: return null
        return sm.getDynamicSensorList(Sensor.TYPE_HEAD_TRACKER).firstOrNull()
            ?: sm.getSensorList(Sensor.TYPE_HEAD_TRACKER).firstOrNull()
            ?: sm.getDefaultSensor(Sensor.TYPE_HEAD_TRACKER)
    }

    private fun attachAppHeadSensor(sensor: Sensor) {
        if (appHeadSensor === sensor && appSensorRegistered) return
        detachAppHeadSensor()
        appHeadSensor = sensor
        synchronized(poseLock) {
            hasCenter = false
            lastRawSampleMs = 0L
        }
        appSensorRegistered = sensorManager?.registerListener(
            appSensorListener,
            sensor,
            SensorManager.SENSOR_DELAY_GAME,
        ) == true
        publishState(0f, 0f)
    }

    private fun detachAppHeadSensor() {
        if (appSensorRegistered) {
            sensorManager?.unregisterListener(appSensorListener)
            appSensorRegistered = false
        }
        appHeadSensor = null
        synchronized(poseLock) {
            if (!rootRawSensorActive) hasCenter = false
        }
        publishState(0f, 0f)
    }

    private fun attachPhoneSensor() {
        if (phoneSensorRegistered) return
        val sm = sensorManager ?: return
        val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return
        phoneSensor = s
        synchronized(poseLock) { hasPhoneRef = false }
        phoneSensorRegistered = sm.registerListener(phoneMotionListener, s, SensorManager.SENSOR_DELAY_UI)
    }

    private fun detachPhoneSensor() {
        if (phoneSensorRegistered) {
            sensorManager?.unregisterListener(phoneMotionListener)
            phoneSensorRegistered = false
        }
        phoneSensor = null
    }

    private fun applyMode(retryRoot: Boolean, preserveCenter: Boolean) {
        if (!active) return
        if (mode == Mode.SYSTEM) detachPhoneSensor() else attachPhoneSensor()

        ioExecutor.execute {
            if (!active) return@execute
            if (!retryRoot && !rootReady.get()) return@execute
            if (!ensureRootHelper()) {
                transportLabel = when {
                    appHeadSensor != null -> "25 Hz sensor (no root)"
                    mode == Mode.SYSTEM -> "system (root needed for indicator on this ROM)"
                    else -> "root unavailable"
                }
                mainHandler.post { publishState(currentState.relativeYawDeg, currentState.relativePitchDeg) }
                return@execute
            }

            val statusRes = sendSync("STATUS")
            if (statusRes.startsWith("OK ") && statusRes.contains("ht=true")) {
                spatialHtAvailable = true
            }
            val rawRes = if (appHeadSensor == null) sendSync("SENSOR_START", 5_000L) else "OK app"
            val hasRaw = appHeadSensor != null || rawRes.startsWith("OK")
            if (rawRes.startsWith("OK") && appHeadSensor == null) {
                rootRawSensorActive = true
                lastRawRxMs = SystemClock.uptimeMillis()
            }
            val listenRes = sendSync("LISTEN_START")

            if (mode == Mode.SYSTEM) {
                sendSync("TRANSFORM 0 0 0")
                sendSync("MODE $HEAD_TRACKING_MODE_RELATIVE_WORLD")
                transportLabel = when {
                    hasRaw -> "system · 25 Hz head sensor (root)"
                    listenRes.startsWith("OK") -> "system · audioserver pose (root)"
                    else -> "system"
                }
                rootError = null
            } else {
                sendSync("MODE $HEAD_TRACKING_MODE_RELATIVE_WORLD")
                val anchorCmd = synchronized(poseLock) {
                    if (preserveCenter && hasCenter) {
                        val s = normalize(mul(conjugate(qLastHead), qCenter))
                        qAnchorHead = qLastHead
                        qLastSentTransform = s
                        val v = quatToRotVec(s)
                        "ANCHOR ${fmt(v[0])} ${fmt(v[1])} ${fmt(v[2])}"
                    } else {
                        qAnchorHead = qLastHead
                        qCenter = qLastHead
                        qLastSentTransform = IDENTITY
                        "ANCHOR 0 0 0"
                    }
                }
                val anchorRes = sendSync(anchorCmd)
                if (anchorRes.startsWith("OK")) {
                    val nowMs = SystemClock.uptimeMillis()
                    synchronized(poseLock) {
                        qStillRef = qLastHead
                        stillSinceMs = nowMs
                        lastAnchorMs = nowMs
                        lastTransformSentMs = nowMs
                        needsPostSpinReanchor = false
                    }
                    transportLabel = when {
                        hasRaw && mode == Mode.LOCKED -> "locked world-anchor · 25 Hz (root)"
                        hasRaw && mode == Mode.FOLLOW -> "follow-slew · 25 Hz (root)"
                        else -> "root active (raw sensor unavailable: ${rawRes.removePrefix("ERR ")})"
                    }
                    rootError = if (hasRaw) null else rawRes.removePrefix("ERR ")
                } else {
                    rootError = anchorRes.removePrefix("ERR ").ifBlank { "anchor failed" }
                    transportLabel = "root error"
                }
            }
            mainHandler.post { publishState(currentState.relativeYawDeg, currentState.relativePitchDeg) }
        }
    }

    private fun ensureRootHelper(): Boolean {
        val current = session
        if (rootReady.get() && current != null && current.process.isAlive) return true
        stopRootHelperLocked(restoreSystem = false)
        return try {
            val myGen = sessionGen.incrementAndGet()
            val apkPath = appContext.applicationInfo.sourceDir
            val cmd = "CLASSPATH='$apkPath' /system/bin/app_process64 /system/bin org.spatialplayer.media.HeadTrackingRootHelper"
            val proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(false)
                .start()
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream))
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val errReader = BufferedReader(InputStreamReader(proc.errorStream))
            val sessionReplies = LinkedBlockingQueue<String>()
            lastStderr = null

            val errThread = Thread({
                val sb = StringBuilder()
                try {
                    while (true) {
                        val line = errReader.readLine() ?: break
                        Log.d(TAG, "helper stderr: $line")
                        if (sb.length < 220) {
                            if (sb.isNotEmpty()) sb.append(" | ")
                            sb.append(line.trim())
                            if (sessionGen.get() == myGen) lastStderr = sb.toString()
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "headtrack-root-stderr-$myGen").apply {
                isDaemon = true
                start()
            }

            val t = Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (sessionGen.get() != myGen) break
                        if (!line.startsWith(PROTO_PREFIX)) continue
                        val payload = line.substring(PROTO_PREFIX.length)
                        when {
                            payload.startsWith("RAW ") -> {
                                val parts = payload.split(' ')
                                if (parts.size >= 4) {
                                    val rx = parts[1].toFloatOrNull()
                                    val ry = parts[2].toFloatOrNull()
                                    val rz = parts[3].toFloatOrNull()
                                    if (rx != null && ry != null && rz != null) {
                                        onRawHeadPose(rx, ry, rz, fromRoot = true)
                                    }
                                }
                            }
                            payload.startsWith("ACTUAL ") -> {
                                val parts = payload.split(' ')
                                if (parts.size >= 4) {
                                    val rx = parts[1].toFloatOrNull()
                                    val ry = parts[2].toFloatOrNull()
                                    val rz = parts[3].toFloatOrNull()
                                    if (rx != null && ry != null && rz != null) {
                                        onActualPoseFromSystem(rx, ry, rz)
                                    }
                                }
                            }
                            else -> sessionReplies.offer(payload)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    // Only clear shared state if THIS session is still the active generation;
                    // a dying old session must never clobber a newly launched replacement!
                    if (sessionGen.get() == myGen) {
                        rootReady.set(false)
                        rootRawSensorActive = false
                        actualPoseActive = false
                    }
                    sessionReplies.offer("ERR eof")
                }
            }, "headtrack-root-reader-$myGen").apply {
                isDaemon = true
                start()
            }

            session = RootSession(myGen, proc, writer, sessionReplies, t, errThread)

            val ready = sessionReplies.poll(6_000L, TimeUnit.MILLISECONDS)
            if (ready == "READY") {
                val probe = sendSync("PROBE")
                if (probe.startsWith("OK")) {
                    rootReady.set(true)
                    rootError = null
                    Log.i(TAG, "head-tracking root helper ready (gen=$myGen): $probe")
                    return true
                }
                rootError = probe.removePrefix("ERR ").ifBlank { "probe failed" }
            } else {
                val errHint = lastStderr?.take(120)
                rootError = when {
                    ready != null && ready.startsWith("ERR ") -> ready.removePrefix("ERR ")
                    !errHint.isNullOrBlank() -> errHint
                    ready == null -> "root helper timed out (check KernelSU)"
                    else -> "su denied or helper exited"
                }
            }
            Log.w(TAG, "head-tracking root helper failed (gen=$myGen): $rootError")
            stopRootHelperLocked(restoreSystem = false)
            false
        } catch (t: Throwable) {
            rootError = t.message ?: "su unavailable"
            Log.w(TAG, "failed to launch root helper", t)
            false
        }
    }

    private fun sendSync(command: String, timeoutMs: Long = 2_500L): String {
        val current = session ?: return "ERR not started"
        return try {
            current.writer.write(command)
            current.writer.newLine()
            current.writer.flush()
            current.replies.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: "ERR timeout"
        } catch (t: Throwable) {
            if (sessionGen.get() == current.gen) rootReady.set(false)
            "ERR ${t.message}"
        }
    }

    private fun sendAsync(command: String) {
        if (ioExecutor.isShutdown) return
        ioExecutor.execute {
            if (!rootReady.get()) return@execute
            val reply = sendSync(command)
            if (!reply.startsWith("OK")) {
                Log.w(TAG, "root command failed ($command): $reply")
            }
        }
    }

    private fun stopRootHelperLocked(restoreSystem: Boolean) {
        val old = session
        sessionGen.incrementAndGet()
        session = null
        rootReady.set(false)
        rootRawSensorActive = false
        actualPoseActive = false
        if (old == null) return
        try {
            if (restoreSystem && old.process.isAlive) {
                runCatching {
                    old.writer.write("SENSOR_STOP\nLISTEN_STOP\nTRANSFORM 0 0 0\nMODE $HEAD_TRACKING_MODE_RELATIVE_WORLD\n")
                    old.writer.flush()
                }
            }
            runCatching {
                old.writer.write("QUIT\n")
                old.writer.flush()
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { old.writer.close() }
            runCatching { old.process.destroy() }
            runCatching {
                if (!old.process.waitFor(250L, TimeUnit.MILLISECONDS)) {
                    old.process.destroyForcibly()
                }
            }
            old.readerThread.interrupt()
            old.stderrThread.interrupt()
        }
    }

    private fun publishState(yawDeg: Float, pitchDeg: Float) {
        val next = State(
            mode = mode,
            followDegPerSec = followDegPerSec,
            sensorAvailable = appHeadSensor != null || rootRawSensorActive || actualPoseActive,
            spatialHeadTrackerAvailable = spatialHtAvailable,
            rootActive = rootReady.get(),
            rootError = rootError,
            relativeYawDeg = yawDeg,
            relativePitchDeg = pitchDeg,
            transport = transportLabel,
        )
        currentState = next
        onStateChanged(next)
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.5f", v)

    companion object {
        private const val TAG = "HeadTrackingCtrl"
        private const val PROTO_PREFIX = "HT>"
        private const val HEAD_TRACKING_MODE_RELATIVE_WORLD = 1

        // Re-anchor ONLY after 4.8 s of genuine head stillness (< 8 deg movement), always safely
        // before AOSP's 6.0 s auto-recenter timer and never during fast 180 deg head turns.
        private const val ANCHOR_STILL_INTERVAL_MS = 4_800L
        private const val HEAD_STILL_THRESHOLD_DEG = 8f
        private const val STEADY_SPEED_DEG_PER_SEC = 10f
        private const val DIRECT_UPDATE_INTERVAL_MS = 65L
        private const val TRANSFORM_DEADBAND_DEG = 0.6f
        private const val PHONE_WINDOW_MS = 750L
        private const val PHONE_MOVE_THRESHOLD_DEG = 18f
        private const val SYSTEM_AUTO_RECENTER_MS = 6_000L

        const val DEFAULT_FOLLOW_DEG_PER_SEC = 10f
        const val MIN_FOLLOW_DEG_PER_SEC = 2f
        const val MAX_FOLLOW_DEG_PER_SEC = 45f

        private val IDENTITY = Quat(1f, 0f, 0f, 0f)

        private fun rotVecToQuat(rx: Float, ry: Float, rz: Float): Quat {
            val angle = sqrt(rx * rx + ry * ry + rz * rz)
            if (angle < 1e-6f) return IDENTITY
            val half = angle * 0.5f
            val s = sin(half) / angle
            return normalize(Quat(cos(half), rx * s, ry * s, rz * s))
        }

        private fun quatToRotVec(q: Quat): FloatArray {
            val n = normalize(if (q.w < 0f) Quat(-q.w, -q.x, -q.y, -q.z) else q)
            val sinHalf = sqrt(n.x * n.x + n.y * n.y + n.z * n.z)
            if (sinHalf < 1e-6f) return floatArrayOf(0f, 0f, 0f)
            val angle = 2f * atan2(sinHalf, n.w)
            val scale = angle / sinHalf
            return floatArrayOf(n.x * scale, n.y * scale, n.z * scale)
        }

        private fun normalize(q: Quat): Quat {
            val mag = sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z)
            return if (mag < 1e-6f) IDENTITY else Quat(q.w / mag, q.x / mag, q.y / mag, q.z / mag)
        }

        private fun conjugate(q: Quat): Quat = Quat(q.w, -q.x, -q.y, -q.z)

        private fun mul(a: Quat, b: Quat): Quat = Quat(
            w = a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
            x = a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            y = a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            z = a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        )

        private fun angularDistanceDeg(a: Quat, b: Quat): Float {
            val dot = kotlin.math.abs(a.w * b.w + a.x * b.x + a.y * b.y + a.z * b.z).coerceIn(0f, 1f)
            return Math.toDegrees((2.0 * acos(dot.toDouble()))).toFloat()
        }

        private fun slewToward(from: Quat, to: Quat, degPerSec: Float, dtSec: Float): Quat {
            val distDeg = angularDistanceDeg(from, to)
            if (distDeg < 0.05f) return to
            val maxStepDeg = degPerSec * dtSec
            val t = (maxStepDeg / distDeg).coerceIn(0f, 1f)
            return slerp(from, to, t)
        }

        private fun slerp(a: Quat, b: Quat, t: Float): Quat {
            var bx = b.x
            var by = b.y
            var bz = b.z
            var bw = b.w
            var dot = a.w * bw + a.x * bx + a.y * by + a.z * bz
            if (dot < 0f) {
                dot = -dot
                bw = -bw
                bx = -bx
                by = -by
                bz = -bz
            }
            if (dot > 0.9995f) {
                return normalize(
                    Quat(
                        w = a.w + t * (bw - a.w),
                        x = a.x + t * (bx - a.x),
                        y = a.y + t * (by - a.y),
                        z = a.z + t * (bz - a.z),
                    ),
                )
            }
            val theta0 = acos(dot.coerceIn(-1f, 1f))
            val sin0 = sin(theta0)
            val s0 = sin((1f - t) * theta0) / sin0
            val s1 = sin(t * theta0) / sin0
            return normalize(
                Quat(
                    w = s0 * a.w + s1 * bw,
                    x = s0 * a.x + s1 * bx,
                    y = s0 * a.y + s1 * by,
                    z = s0 * a.z + s1 * bz,
                ),
            )
        }

        private fun extractYawDeg(q: Quat): Float {
            val siny = 2f * (q.w * q.z + q.x * q.y)
            val cosy = 1f - 2f * (q.y * q.y + q.z * q.z)
            return Math.toDegrees(atan2(siny.toDouble(), cosy.toDouble())).toFloat()
        }

        private fun extractPitchDeg(q: Quat): Float {
            val sinp = (2f * (q.w * q.x - q.z * q.y)).coerceIn(-1f, 1f)
            return Math.toDegrees(kotlin.math.asin(sinp.toDouble())).toFloat()
        }
    }
}
