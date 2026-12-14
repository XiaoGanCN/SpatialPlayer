package org.spatialplayer

import android.content.Context
import android.content.SharedPreferences
import org.spatialplayer.media.DecoderProfile
import org.spatialplayer.media.UpmixMatrix
import org.spatialplayer.media.UpmixMode

/**
 * Every persisted preference, in one place.
 *
 * There was no such thing before: each screen owned whichever keys it happened to need, read them
 * from a shared file with its own string literals, and applied a default of its own invention. Two
 * screens that disagreed about a default could not be reconciled, and nothing could list what the
 * app actually remembers - which is what a settings screen has to do.
 *
 * Values are read through typed properties so a default appears exactly once, next to the key it
 * belongs to. Nothing here caches: these are cheap reads from an already-loaded `SharedPreferences`,
 * and the settings screen has to see changes the player makes.
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ playback

    /**
     * Length of a double-tap jump and of the skip buttons, in milliseconds.
     *
     * Clamped on the way in rather than on the way out, so a corrupt value cannot travel any
     * further into the app.
     */
    var doubleTapJumpMs: Long
        get() = prefs.getLong(KEY_JUMP_MS, DEFAULT_JUMP_MS).coerceIn(MIN_JUMP_MS, MAX_JUMP_MS)
        set(value) {
            val clamped = value.coerceIn(MIN_JUMP_MS, MAX_JUMP_MS)
            if (clamped != doubleTapJumpMs) prefs.edit().putLong(KEY_JUMP_MS, clamped).apply()
        }

    /** Which decoder profile the player builds its renderers from. See `DecoderProfile`. */
    var decoderProfile: String
        get() = prefs.getString(KEY_DECODER_PROFILE, null) ?: DEFAULT_DECODER_PROFILE
        set(value) {
            if (value != decoderProfile) prefs.edit().putString(KEY_DECODER_PROFILE, value).apply()
        }

    /** Spatial routing mode: `AUTO` (head-tracking devices only), `ON` (manual), or `OFF` (manual). */
    var spatialMode: String
        get() = prefs.getString(KEY_SPATIAL_MODE, null) ?: SPATIAL_MODE_AUTO
        set(value) {
            val normalized = when (value) {
                SPATIAL_MODE_ON, SPATIAL_MODE_OFF, SPATIAL_MODE_AUTO -> value
                else -> SPATIAL_MODE_AUTO
            }
            if (normalized != spatialMode) {
                prefs.edit().putString(KEY_SPATIAL_MODE, normalized).apply()
            }
        }

    /** Effective spatial-audio preference; writing sets a manual override (`ON` / `OFF`). */
    var spatialEnabled: Boolean
        get() = when (spatialMode) {
            SPATIAL_MODE_ON -> true
            SPATIAL_MODE_OFF -> false
            else -> org.spatialplayer.media.DeviceCapabilities.shouldAutoEnableSpatial(appContext)
        }
        set(value) {
            val mode = if (value) SPATIAL_MODE_ON else SPATIAL_MODE_OFF
            prefs.edit()
                .putString(KEY_SPATIAL_MODE, mode)
                .putBoolean(KEY_SPATIAL, value)
                .apply()
        }

    /** Whether the ambient wash behind the picture is drawn. */
    var ambientEnabled: Boolean
        get() = prefs.getBoolean(KEY_AMBIENT, true)
        set(value) {
            if (value != ambientEnabled) prefs.edit().putBoolean(KEY_AMBIENT, value).apply()
        }

    // ------------------------------------------------------------------ gestures

    /**
     * How much of the window a full-height vertical drag covers, as a fraction of the range.
     *
     * Higher means a shorter drag moves further, so the useful band is narrow: below about 0.15 the
     * volume feels stuck, above about 0.6 it jumps several steps at a time.
     */
    var verticalGain: Float
        get() = prefs.getFloat(KEY_VERTICAL_GAIN, DEFAULT_VERTICAL_GAIN)
            .coerceIn(MIN_VERTICAL_GAIN, MAX_VERTICAL_GAIN)
        set(value) {
            val clamped = value.coerceIn(MIN_VERTICAL_GAIN, MAX_VERTICAL_GAIN)
            if (clamped != verticalGain) prefs.edit().putFloat(KEY_VERTICAL_GAIN, clamped).apply()
        }

    // ------------------------------------------------------------------ subtitles

    /** Subtitle text size in sp. */
    var subtitleSizeSp: Float
        get() = prefs.getFloat(KEY_SUBTITLE_SIZE, DEFAULT_SUBTITLE_SIZE)
            .coerceIn(MIN_SUBTITLE_SIZE, MAX_SUBTITLE_SIZE)
        set(value) {
            val clamped = value.coerceIn(MIN_SUBTITLE_SIZE, MAX_SUBTITLE_SIZE)
            if (clamped != subtitleSizeSp) prefs.edit().putFloat(KEY_SUBTITLE_SIZE, clamped).apply()
        }

    /** How far up from the bottom of the window subtitles sit, as a fraction of its height. */
    var subtitlePositionFraction: Float
        get() = prefs.getFloat(KEY_SUBTITLE_POSITION, DEFAULT_SUBTITLE_POSITION)
            .coerceIn(0f, MAX_SUBTITLE_POSITION)
        set(value) {
            val clamped = value.coerceIn(0f, MAX_SUBTITLE_POSITION)
            if (clamped != subtitlePositionFraction) prefs.edit().putFloat(KEY_SUBTITLE_POSITION, clamped).apply()
        }

    /**
     * Whether music keeps playing with the app in the background or the screen off.
     *
     * On by default, which is what a music player is expected to do - and the media notification is
     * how it is controlled once the screen is gone.
     */
    var backgroundAudio: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_AUDIO, true)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_AUDIO, value).apply()

    /**
     * The same question for anything with a picture.
     *
     * Off by default: leaving a hardware video decoder running behind a black screen is not what
     * anyone wants from a video player, and the picture cannot be seen anyway. Offered because some
     * people listen to concert films or commentary tracks with the screen off.
     */
    var backgroundVideo: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_VIDEO, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_VIDEO, value).apply()

    /**
     * How the stereo upmix spreads two channels across six; see `UpmixMode`.
     *
     * Stored by name rather than by ordinal so reordering the enum cannot silently change what a
     * stored preference means.
     */
    var upmixMode: String
        get() = prefs.getString(KEY_UPMIX_MODE, UpmixMode.SURROUND.name) ?: UpmixMode.SURROUND.name
        set(value) = prefs.edit().putString(KEY_UPMIX_MODE, value).apply()

    /**
     * Whether the manual matrix is in use instead of the presets.
     *
     * Kept apart from [upmixMode] rather than folded into it, so switching to the advanced editor and
     * back does not lose either choice.
     */
    var upmixAdvanced: Boolean
        get() = prefs.getBoolean(KEY_UPMIX_ADVANCED, false)
        set(value) = prefs.edit().putBoolean(KEY_UPMIX_ADVANCED, value).apply()

    /** The manual mapping; see `UpmixMatrix`. */
    var upmixMatrix: String
        get() = prefs.getString(KEY_UPMIX_MATRIX, null) ?: DEFAULT_UPMIX_MATRIX
        set(value) {
            if (value != upmixMatrix) prefs.edit().putString(KEY_UPMIX_MATRIX, value).apply()
        }

    /** Real-time audio pre-gain in dB (-12 to +18 dB). */
    var audioPreGainDb: Float
        get() = prefs.getFloat(KEY_AUDIO_PRE_GAIN_DB, DEFAULT_AUDIO_PRE_GAIN_DB)
            .coerceIn(MIN_AUDIO_PRE_GAIN_DB, MAX_AUDIO_PRE_GAIN_DB)
        set(value) {
            val clamped = value.coerceIn(MIN_AUDIO_PRE_GAIN_DB, MAX_AUDIO_PRE_GAIN_DB)
            if (clamped != audioPreGainDb) prefs.edit().putFloat(KEY_AUDIO_PRE_GAIN_DB, clamped).apply()
        }

    /** Optional Liquid Glass chip background behind text subtitles (off by default). */
    var subtitleGlassBackground: Boolean
        get() = prefs.getBoolean(KEY_SUBTITLE_GLASS, false)
        set(value) {
            if (value != subtitleGlassBackground) prefs.edit().putBoolean(KEY_SUBTITLE_GLASS, value).apply()
        }

    /** Head-tracking arbitrary center mode: SYSTEM, LOCKED, or FOLLOW. */
    var headTrackingCenterMode: String
        get() = prefs.getString(KEY_HT_CENTER_MODE, null) ?: HT_CENTER_SYSTEM
        set(value) {
            val normalized = when (value) {
                HT_CENTER_LOCKED, HT_CENTER_FOLLOW, HT_CENTER_SYSTEM -> value
                else -> HT_CENTER_SYSTEM
            }
            if (normalized != headTrackingCenterMode) {
                prefs.edit().putString(KEY_HT_CENTER_MODE, normalized).apply()
            }
        }

    /** Angular follow speed in degrees/sec for [HT_CENTER_FOLLOW]. */
    var headTrackingFollowDegPerSec: Float
        get() = prefs.getFloat(KEY_HT_FOLLOW_DPS, DEFAULT_HT_FOLLOW_DPS)
            .coerceIn(MIN_HT_FOLLOW_DPS, MAX_HT_FOLLOW_DPS)
        set(value) {
            val clamped = value.coerceIn(MIN_HT_FOLLOW_DPS, MAX_HT_FOLLOW_DPS)
            if (clamped != headTrackingFollowDegPerSec) {
                prefs.edit().putFloat(KEY_HT_FOLLOW_DPS, clamped).apply()
            }
        }

    /** Switch 4K-capable displays (e.g. Xperia 1 V) to native 4K mode during >1080p playback. */
    var native4kDisplayMode: Boolean
        get() = prefs.getBoolean(KEY_NATIVE_4K_MODE, false)
        set(value) {
            if (value != native4kDisplayMode) prefs.edit().putBoolean(KEY_NATIVE_4K_MODE, value).apply()
        }

    /** Route SDR video through GPU TextureView for consistent ~2.2 gamma (HDR stays native SurfaceView). */
    var sdrGpuComposition: Boolean
        get() = prefs.getBoolean(KEY_SDR_GPU_COMPOSITION, false)
        set(value) {
            if (value != sdrGpuComposition) prefs.edit().putBoolean(KEY_SDR_GPU_COMPOSITION, value).apply()
        }

    companion object {
        const val FILE = "spatial_player"

        const val KEY_JUMP_MS = "double_tap_jump_ms"
        const val KEY_DECODER_PROFILE = "decoder_profile"
        const val KEY_SPATIAL = "spatial_enabled"
        const val KEY_SPATIAL_MODE = "spatial_mode"
        const val SPATIAL_MODE_AUTO = "AUTO"
        const val SPATIAL_MODE_ON = "ON"
        const val SPATIAL_MODE_OFF = "OFF"
        const val KEY_AMBIENT = "ambient_enabled"
        const val KEY_VERTICAL_GAIN = "vertical_gain"
        const val KEY_SUBTITLE_SIZE = "subtitle_size_sp"
        const val KEY_SUBTITLE_POSITION = "subtitle_position"
        const val KEY_UPMIX_MODE = "upmix_mode"

        const val KEY_UPMIX_ADVANCED = "upmix_advanced"

        const val KEY_UPMIX_MATRIX = "upmix_matrix"

        const val KEY_BACKGROUND_AUDIO = "background_audio"

        const val KEY_BACKGROUND_VIDEO = "background_video"

        const val KEY_AUDIO_PRE_GAIN_DB = "audio_pre_gain_db"
        const val KEY_SUBTITLE_GLASS = "subtitle_glass_background"
        const val KEY_HT_CENTER_MODE = "head_tracking_center_mode"
        const val KEY_HT_FOLLOW_DPS = "head_tracking_follow_dps"
        const val KEY_NATIVE_4K_MODE = "native_4k_display_mode"
        const val KEY_SDR_GPU_COMPOSITION = "sdr_gpu_composition"

        const val HT_CENTER_SYSTEM = "SYSTEM"
        const val HT_CENTER_LOCKED = "LOCKED"
        const val HT_CENTER_FOLLOW = "FOLLOW"

        const val DEFAULT_HT_FOLLOW_DPS = 10f
        const val MIN_HT_FOLLOW_DPS = 2f
        const val MAX_HT_FOLLOW_DPS = 45f

        const val DEFAULT_AUDIO_PRE_GAIN_DB = 0f
        const val MIN_AUDIO_PRE_GAIN_DB = -12f
        const val MAX_AUDIO_PRE_GAIN_DB = 18f

        const val DEFAULT_JUMP_MS = 10_000L
        const val MIN_JUMP_MS = 1_000L
        const val MAX_JUMP_MS = 60_000L

        const val DEFAULT_VERTICAL_GAIN = 0.30f
        const val MIN_VERTICAL_GAIN = 0.10f
        const val MAX_VERTICAL_GAIN = 1.50f

        const val DEFAULT_SUBTITLE_SIZE = 18f
        const val MIN_SUBTITLE_SIZE = 10f
        const val MAX_SUBTITLE_SIZE = 40f

        const val DEFAULT_SUBTITLE_POSITION = 0.06f
        const val MAX_SUBTITLE_POSITION = 0.45f

        /**
         * Twenty is comfortably more than anyone picks from, and low enough that the panel opens
         * without a visible pause on a phone.
         */

        val DEFAULT_DECODER_PROFILE: String = DecoderProfile.AUTO.name
        val DEFAULT_UPMIX_MATRIX: String by lazy { UpmixMatrix.DEFAULT.encode() }
    }
}
