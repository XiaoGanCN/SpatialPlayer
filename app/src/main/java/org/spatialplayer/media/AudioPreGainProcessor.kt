package org.spatialplayer.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Real-time PCM pre-gain stage with soft peak limiting for quiet movie mixes.
 *
 * Works across any channel layout (mono, stereo, 5.1, 7.1). Once installed in the sink's
 * processor chain, [gainDb] can be adjusted live on the UI thread with zero player rebuild.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AudioPreGainProcessor(initialGainDb: Float = 0f) : BaseAudioProcessor() {

    @Volatile
    private var linearGain: Float = dbToLinear(initialGainDb)

    @Volatile
    var gainDb: Float = initialGainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        set(value) {
            val clamped = value.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
            field = clamped
            linearGain = dbToLinear(clamped)
        }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val gain = linearGain
        val out = replaceOutputBuffer(remaining)

        // Unity fast path: direct copy with zero DSP work.
        if (abs(gain - 1f) < 0.001f) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val sampleCount = remaining / 2
        if (gain < 1f) {
            for (i in 0 until sampleCount) {
                val sample = inputBuffer.short.toInt()
                val scaled = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out.putShort(scaled.toShort())
            }
        } else {
            val invFullScale = 1f / 32768f
            for (i in 0 until sampleCount) {
                val normalized = inputBuffer.short.toFloat() * invFullScale * gain
                val limited = softLimit(normalized)
                val outSample = (limited * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out.putShort(outSample.toShort())
            }
        }
        if (remaining and 1 != 0) {
            out.put(inputBuffer.get())
        }
        out.flip()
    }

    /** Soft knee above 0.85 full-scale so positive pre-gain boosts loudness without harsh clipping. */
    private fun softLimit(x: Float): Float {
        val ax = abs(x)
        if (ax <= KNEE) return x
        val shaped = KNEE + HEADROOM * tanh(((ax - KNEE) / HEADROOM).toDouble()).toFloat()
        return if (x < 0f) -shaped else shaped
    }

    companion object {
        const val MIN_GAIN_DB = -12f
        const val MAX_GAIN_DB = 18f
        private const val KNEE = 0.85f
        private const val HEADROOM = 1f - KNEE

        private fun dbToLinear(db: Float): Float =
            10.0.pow(db.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) / 20.0).toFloat()
    }
}
