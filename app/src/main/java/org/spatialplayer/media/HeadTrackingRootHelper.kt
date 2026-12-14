package org.spatialplayer.media

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale

/**
 * Minimal root-privileged Binder + SensorService helper invoked via
 * `su -c "CLASSPATH=... app_process64 ..."` to drive Android's hidden `IAudioService`
 * spatializer head-tracking APIs AND read `Sensor.TYPE_HEAD_TRACKER` without modifying any
 * system files or partitions.
 *
 * Why two UIDs are coordinated here:
 * - `uid=0` (root) has permission to call `IAudioService.setSpatializerGlobalTransform`,
 *   `recenterHeadTracker`, and `setDesiredHeadTrackingMode`.
 * - `uid=1041` (`AID_AUDIOSERVER`) is the UID Android 14+ `SensorService` grants access to
 *   Bluetooth dynamic `Sensor.TYPE_HEAD_TRACKER` (`android.sensor.head_tracker`, type 37).
 *   When `SENSOR_START` is requested, this helper spawns a tiny `--raw-sensor` child via
 *   `su 1041` and relays its 25 Hz `HT>RAW <rx> <ry> <rz>` stream cleanly on stdout.
 */
object HeadTrackingRootHelper {

    private const val PREFIX = "HT>"
    private const val AID_AUDIOSERVER = 1041
    private val outLock = Any()

    private fun emit(line: String) {
        synchronized(outLock) {
            println("$PREFIX$line")
            System.out.flush()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.contains("--raw-sensor")) {
            runRawSensorMode()
            return
        }
        runControllerMode()
    }

    /** Child mode run as `uid=1041` (`AID_AUDIOSERVER`) to stream 25 Hz `Sensor.TYPE_HEAD_TRACKER`. */
    private fun runRawSensorMode() {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        val sm = resolveSystemSensorManager()
        if (sm == null) {
            emit("SENSOR_ERR no system SensorManager")
            return
        }
        val sensor = sm.getDynamicSensorList(Sensor.TYPE_HEAD_TRACKER).firstOrNull()
            ?: sm.getSensorList(Sensor.TYPE_HEAD_TRACKER).firstOrNull()
            ?: sm.getDefaultSensor(Sensor.TYPE_HEAD_TRACKER)
        if (sensor == null) {
            emit("SENSOR_ERR no TYPE_HEAD_TRACKER sensor")
            return
        }

        val ht = HandlerThread("ht-raw-sensor").apply {
            isDaemon = true
            start()
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size >= 3) {
                    emit(
                        String.format(
                            Locale.US,
                            "RAW %.5f %.5f %.5f",
                            event.values[0],
                            event.values[1],
                            event.values[2],
                        ),
                    )
                }
            }

            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
        }
        val ok = runCatching {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, Handler(ht.looper))
        }.getOrDefault(false)
        if (!ok) {
            runCatching { ht.quitSafely() }
            emit("SENSOR_ERR registerListener failed for ${sensor.name}")
            return
        }
        emit("SENSOR_OK ${sensor.name}")

        // Stay alive until parent closes stdin or sends QUIT.
        try {
            val reader = BufferedReader(InputStreamReader(System.`in`))
            while (true) {
                val line = reader.readLine() ?: break
                if (line.trim() == "QUIT") break
            }
        } finally {
            runCatching { sm.unregisterListener(listener) }
            runCatching { ht.quitSafely() }
        }
    }

    /** Main root (`uid=0`) controller mode owning `IAudioService` calls + optional `uid=1041` sensor child. */
    private fun runControllerMode() {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        var binderPoolStarted = false
        val joinMethod = runCatching { Binder::class.java.getMethod("joinThreadPool") }.getOrNull()
        if (joinMethod != null) {
            binderPoolStarted = true
            Thread({
                runCatching { joinMethod.invoke(null) }
            }, "ht-binder-pool").apply {
                isDaemon = true
                start()
            }
        }

        val service = resolveAudioService()
        if (service == null) {
            emit("ERR no audio service")
            return
        }

        val methods = service.javaClass.methods
        val setDesiredMode = methods.firstOrNull {
            it.name == "setDesiredHeadTrackingMode" && it.parameterTypes.size == 1
        }
        val getDesiredMode = methods.firstOrNull {
            it.name == "getDesiredHeadTrackingMode" && it.parameterTypes.isEmpty()
        }
        val getActualMode = methods.firstOrNull {
            it.name == "getActualHeadTrackingMode" && it.parameterTypes.isEmpty()
        }
        val isHeadTrackerAvailable = methods.firstOrNull {
            it.name == "isHeadTrackerAvailable" && it.parameterTypes.isEmpty()
        }
        val recenter = methods.firstOrNull {
            it.name == "recenterHeadTracker" && it.parameterTypes.isEmpty()
        }
        val setGlobalTransform = methods.firstOrNull {
            (it.name == "setSpatializerGlobalTransform" || it.name == "setGlobalTransform") &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == FloatArray::class.java
        }
        val registerPose = methods.firstOrNull {
            it.name == "registerHeadToSoundstagePoseCallback" && it.parameterTypes.size == 1
        }
        val unregisterPose = methods.firstOrNull {
            it.name == "unregisterHeadToSoundstagePoseCallback" && it.parameterTypes.size == 1
        }

        var rawProc: Process? = null
        var rawReaderThread: Thread? = null
        var rawSensorActive = false

        fun stopRawSensor() {
            rawSensorActive = false
            val p = rawProc
            rawProc = null
            if (p != null) {
                runCatching {
                    p.outputStream.write("QUIT\n".toByteArray())
                    p.outputStream.flush()
                    p.outputStream.close()
                }
                runCatching { p.destroy() }
                runCatching {
                    if (!p.waitFor(250L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        p.destroyForcibly()
                    }
                }
            }
            rawReaderThread?.interrupt()
            rawReaderThread = null
        }

        fun startRawSensor(): String {
            if (rawSensorActive && rawProc?.isAlive == true) return "OK already"
            stopRawSensor()
            val apkPath = System.getProperty("java.class.path")?.trim().orEmpty()
            if (apkPath.isEmpty()) return "ERR missing CLASSPATH"
            return try {
                val cmd = "CLASSPATH='$apkPath' /system/bin/app_process64 /system/bin org.spatialplayer.media.HeadTrackingRootHelper --raw-sensor"
                val proc = ProcessBuilder("su", AID_AUDIOSERVER.toString(), "-c", cmd)
                    .redirectErrorStream(false)
                    .start()
                val childIn = BufferedReader(InputStreamReader(proc.inputStream))
                val childErr = BufferedReader(InputStreamReader(proc.errorStream))
                Thread({
                    runCatching { while (childErr.readLine() != null) Unit }
                }, "ht-raw-stderr").apply { isDaemon = true; start() }

                val startupReply = java.util.concurrent.LinkedBlockingQueue<String>()
                val relay = Thread({
                    try {
                        while (true) {
                            val line = childIn.readLine() ?: break
                            if (!line.startsWith(PREFIX)) continue
                            val payload = line.substring(PREFIX.length)
                            when {
                                payload.startsWith("SENSOR_OK ") -> startupReply.offer("OK ${payload.removePrefix("SENSOR_OK ")}")
                                payload.startsWith("SENSOR_ERR ") -> startupReply.offer("ERR ${payload.removePrefix("SENSOR_ERR ")}")
                                payload.startsWith("RAW ") -> emit(payload)
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        rawSensorActive = false
                        startupReply.offer("ERR raw sensor child exited")
                    }
                }, "ht-raw-relay").apply {
                    isDaemon = true
                    start()
                }

                rawProc = proc
                rawReaderThread = relay

                val res = startupReply.poll(4_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: "ERR raw sensor timeout"
                if (res.startsWith("OK")) {
                    rawSensorActive = true
                    res
                } else {
                    stopRawSensor()
                    res
                }
            } catch (t: Throwable) {
                stopRawSensor()
                "ERR ${t.message}"
            }
        }

        val transformFloats = FloatArray(6)
        var registeredCallback: Any? = null

        fun stopListening() {
            val cb = registeredCallback ?: return
            registeredCallback = null
            runCatching { unregisterPose?.invoke(service, cb) }
        }

        // Elevate command-loop priority so ANCHOR's recenter + setGlobalTransform Binder calls
        // land back-to-back within < 0.25 ms without scheduler preemption between audioserver ticks.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        emit("READY")

        val reader = BufferedReader(InputStreamReader(System.`in`))
        try {
            while (true) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split(' ')
                when (parts[0]) {
                    "QUIT" -> break

                    "PROBE" -> {
                        val found = buildList {
                            if (setDesiredMode != null) add("mode")
                            if (recenter != null) add("recenter")
                            if (setGlobalTransform != null) add("transform")
                            if (registerPose != null) add("pose_cb")
                            if (binderPoolStarted) add("binder_pool")
                            add("raw_uid1041")
                        }
                        emit("OK ${found.joinToString(",")}")
                    }

                    "STATUS" -> {
                        val ht = runCatching { isHeadTrackerAvailable?.invoke(service) as? Boolean }.getOrNull() ?: false
                        val desired = runCatching { getDesiredMode?.invoke(service) as? Int }.getOrNull() ?: -99
                        val actual = runCatching { getActualMode?.invoke(service) as? Int }.getOrNull() ?: -99
                        emit("OK ht=$ht desired=$desired actual=$actual raw=$rawSensorActive")
                    }

                    "SENSOR_START" -> emit(startRawSensor())

                    "SENSOR_STOP" -> {
                        stopRawSensor()
                        emit("OK")
                    }

                    "LISTEN_START" -> {
                        if (registerPose == null) {
                            emit("ERR pose_cb unavailable")
                        } else if (registeredCallback != null) {
                            emit("OK")
                        } else {
                            val cb = createPoseCallback(registerPose.parameterTypes[0]) { pose ->
                                if (pose.size >= 6) {
                                    emit(
                                        String.format(
                                            Locale.US,
                                            "ACTUAL %.5f %.5f %.5f",
                                            pose[3],
                                            pose[4],
                                            pose[5],
                                        ),
                                    )
                                }
                            }
                            if (cb == null) {
                                emit("ERR callback creation failed")
                            } else {
                                val res = invokeSafe { registerPose.invoke(service, cb) }
                                if (res == "OK") registeredCallback = cb
                                emit(res)
                            }
                        }
                    }

                    "LISTEN_STOP" -> {
                        stopListening()
                        emit("OK")
                    }

                    "MODE" -> {
                        val mode = parts.getOrNull(1)?.toIntOrNull()
                        if (mode == null || setDesiredMode == null) {
                            emit("ERR mode unavailable")
                        } else {
                            emit(invokeSafe { setDesiredMode.invoke(service, mode) })
                        }
                    }

                    "RECENTER" -> {
                        if (recenter == null) {
                            emit("ERR recenter unavailable")
                        } else {
                            emit(invokeSafe { recenter.invoke(service) })
                        }
                    }

                    "ANCHOR" -> {
                        val rx = parts.getOrNull(1)?.toFloatOrNull()
                        val ry = parts.getOrNull(2)?.toFloatOrNull()
                        val rz = parts.getOrNull(3)?.toFloatOrNull()
                        if (rx == null || ry == null || rz == null) {
                            emit("ERR bad anchor")
                        } else if (recenter != null && setGlobalTransform != null) {
                            transformFloats[0] = 0f
                            transformFloats[1] = 0f
                            transformFloats[2] = 0f
                            transformFloats[3] = rx
                            transformFloats[4] = ry
                            transformFloats[5] = rz
                            emit(
                                invokeSafe {
                                    recenter.invoke(service)
                                    setGlobalTransform.invoke(service, transformFloats)
                                },
                            )
                        } else {
                            emit("ERR anchor unavailable")
                        }
                    }

                    "TRANSFORM" -> {
                        val rx = parts.getOrNull(1)?.toFloatOrNull()
                        val ry = parts.getOrNull(2)?.toFloatOrNull()
                        val rz = parts.getOrNull(3)?.toFloatOrNull()
                        if (rx == null || ry == null || rz == null) {
                            emit("ERR bad transform")
                        } else if (setGlobalTransform != null) {
                            transformFloats[0] = 0f
                            transformFloats[1] = 0f
                            transformFloats[2] = 0f
                            transformFloats[3] = rx
                            transformFloats[4] = ry
                            transformFloats[5] = rz
                            emit(invokeSafe { setGlobalTransform.invoke(service, transformFloats) })
                        } else {
                            emit("ERR transform unavailable")
                        }
                    }

                    else -> emit("ERR unknown command")
                }
            }
        } finally {
            stopRawSensor()
            stopListening()
        }
    }

    private fun resolveSystemSensorManager(): SensorManager? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val sysMain = atClass.getMethod("systemMain").invoke(null)
        val sysCtx = atClass.getMethod("getSystemContext").invoke(sysMain) as? Context
        sysCtx?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }.getOrNull()

    private fun createPoseCallback(callbackInterface: Class<*>, onPose: (FloatArray) -> Unit): Any? {
        return try {
            val ifaceName = runCatching {
                val stub = Class.forName("${callbackInterface.name}\$Stub")
                stub.getDeclaredField("DESCRIPTOR").apply { isAccessible = true }.get(null) as? String
            }.getOrNull() ?: callbackInterface.name
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        data.enforceInterface(ifaceName)
                        val pose = data.createFloatArray()
                        if (pose != null) onPose(pose)
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            Proxy.newProxyInstance(
                callbackInterface.classLoader,
                arrayOf(callbackInterface),
            ) { _, method, args ->
                when (method.name) {
                    "asBinder" -> binder
                    "onHeadToSoundStagePoseUpdated" -> {
                        (args?.firstOrNull() as? FloatArray)?.let(onPose)
                        null
                    }
                    "toString" -> "HeadTrackingPoseCallback"
                    "hashCode" -> System.identityHashCode(binder)
                    "equals" -> args?.firstOrNull() === binder
                    else -> null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeSafe(call: () -> Any?): String = try {
        call()
        "OK"
    } catch (t: Throwable) {
        val cause = t.cause ?: t
        "ERR ${cause.javaClass.simpleName}: ${cause.message}"
    }

    private fun resolveAudioService(): Any? = try {
        val sm = Class.forName("android.os.ServiceManager")
        val getService: Method = sm.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "audio") ?: return null
        val stub = Class.forName("android.media.IAudioService\$Stub")
        val asInterface = stub.getMethod("asInterface", IBinder::class.java)
        asInterface.invoke(null, binder)
    } catch (_: Throwable) {
        null
    }
}
