package org.spatialplayer.ui

import android.content.Context
import android.util.Log
import org.spatialplayer.R
import org.spatialplayer.SettingsStore
import org.spatialplayer.media.DecoderProfile
import org.spatialplayer.media.DeviceCapabilities
import org.spatialplayer.media.MediaTracks
import org.spatialplayer.media.PlayerEngine
import org.spatialplayer.media.UpmixMode
import org.spatialplayer.ui.PlayerChoiceValues.SUBTITLE_OFF
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_AUDIO_HEADER
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_AUDIO_PREFIX
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_TEXT_HEADER
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_TEXT_PREFIX
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_TEXT_SHOW_ALL
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_UPMIX_ADVANCED
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_UPMIX_HEADER
import org.spatialplayer.ui.PlayerChoiceValues.VALUE_UPMIX_PREFIX
import java.util.Locale

/** Builds inspector rows from current playback state whenever a panel is shown. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerPanels(
    private val context: Context,
    private val inspectorSheet: InspectorSheet,
    private val settings: SettingsStore,
) {
    private fun getString(id: Int, vararg args: Any): String = context.getString(id, *args)

    fun populateSpeedPanel(current: Float) {
        val choices = (SPEED_OPTIONS.toList() + current).distinct().sorted().mapIndexed { index, speed ->
            InspectorSheet.Choice(
                panel = InspectorSheet.Panel.SPEED,
                value = speed.toString(),
                title = String.format(Locale.US, "%.2f×", speed),
                subtitle = speedHint(speed),
                selected = kotlin.math.abs(speed - current) < 0.01f,
                enabled = true,
                section = if (index == 0) "Playback speed" else null,
            )
        }
        inspectorSheet.setChoices(InspectorSheet.Panel.SPEED, choices)
    }

    fun populateDecoderPanel(engine: PlayerEngine) {
        val sheet = inspectorSheet

        val choices = DecoderProfile.entries.map { profile ->
            InspectorSheet.Choice(
                panel = InspectorSheet.Panel.DECODER,
                value = profile.name,
                title = profile.label,
                subtitle = profile.detail,
                selected = profile == engine.decoderProfile,
                enabled = true,
                section = if (profile == DecoderProfile.entries.first()) "Policy" else null,
            )
        }
        sheet.setChoices(InspectorSheet.Panel.DECODER, choices)
    }

    fun populateAudioPanel(engine: PlayerEngine, mediaTracks: MediaTracks) {
        val sheet = inspectorSheet
        val spatial = DeviceCapabilities.spatialSnapshot(context)
        val choices = ArrayList<InspectorSheet.Choice>()

        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.AUDIO,
            value = "spatial_auto",
            title = "Auto (head-tracking devices)",
            subtitle = DeviceCapabilities.spatialRouteSummary(context),
            selected = engine.spatialMode == SettingsStore.SPATIAL_MODE_AUTO,
            enabled = true,
            section = "Spatial",
        )

        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.AUDIO,
            value = "spatial_on",
            title = getString(R.string.spatial_audio),
            subtitle = if (spatial.headTrackerAvailable && spatial.enabled) {
                "Manual override · head tracking available"
            } else {
                "Manual override · request spatial audio on any output"
            },
            selected = engine.spatialMode == SettingsStore.SPATIAL_MODE_ON,
            enabled = true,
        )

        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.AUDIO,
            value = "spatial_off",
            title = "Ask the system not to spatialise",
            // Deliberately worded as a request: the platform has the final say, and on the
            // reference device it keeps spatialising even when asked not to.
            subtitle = "Manual override · off for all outputs",
            selected = engine.spatialMode == SettingsStore.SPATIAL_MODE_OFF,
            enabled = true,
        )

        // The upmix, where the user already is. Having to leave the player, find the library, open
        // Settings and come back made a control that changes how the current song sounds into one
        // nobody would reach mid-playback.
        val currentUpmix = when {
            engine.upmixAdvanced -> "advanced"
            engine.upmixMode == UpmixMode.WIDE -> getString(R.string.upmix_wide)
            engine.upmixMode == UpmixMode.FRONT -> getString(R.string.upmix_front)
            else -> getString(R.string.upmix_surround)
        }
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.AUDIO,
            value = VALUE_UPMIX_HEADER,
            title = getString(R.string.settings_upmix),
            subtitle = when {
                engine.isStereoUpmixActive -> "Stereo → 5.1 · $currentUpmix"
                (engine.player?.audioFormat?.channelCount ?: 0) > 2 -> "Original surround · upmix bypassed"
                !engine.spatialAudioEnabled -> "Upmix off"
                else -> "Stereo only · original surround passes through"
            },
            selected = false,
            enabled = false,
            section = "Upmix",
        )
        if (!engine.hasVideo) {
            for (mode in listOf(UpmixMode.SURROUND, UpmixMode.WIDE, UpmixMode.FRONT)) {
                val label = when (mode) {
                    UpmixMode.WIDE -> getString(R.string.upmix_wide)
                    UpmixMode.FRONT -> getString(R.string.upmix_front)
                    else -> getString(R.string.upmix_surround)
                }
                choices += InspectorSheet.Choice(
                    panel = InspectorSheet.Panel.AUDIO,
                    value = "$VALUE_UPMIX_PREFIX${mode.name}",
                    title = label,
                    subtitle = null,
                    selected = !engine.upmixAdvanced && engine.upmixMode == mode,
                    enabled = true,
                )
            }
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.AUDIO,
                value = VALUE_UPMIX_ADVANCED,
                title = "Advanced matrix",
                subtitle = "Per-channel mapping; opens Settings",
                selected = engine.upmixAdvanced,
                enabled = true,
            )
        }

        // Audio pre-gain slider (dB) with live DSP adjustment.
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.AUDIO,
            value = engine.audioPreGainDb.toString(),
            title = "Audio pre-gain (dB)",
            subtitle = "Boost quiet tracks with soft peak limiting",
            range = SettingsStore.MIN_AUDIO_PRE_GAIN_DB..SettingsStore.MAX_AUDIO_PRE_GAIN_DB,
            stepSize = 1f,
            defaultValue = SettingsStore.DEFAULT_AUDIO_PRE_GAIN_DB,
            section = "Gain",
        )

        // One row per audio stream. A file with several dubs has to be switchable mid-playback.
        val audio = mediaTracks.audio
        if (audio.size > 1) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.AUDIO,
                value = VALUE_AUDIO_HEADER,
                title = "${audio.size} audio tracks",
                subtitle = "Selecting one keeps playing and switches the stream",
                selected = false,
                enabled = false,
                section = "Audio track",
            )
        }
        for ((index, track) in audio.withIndex()) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.AUDIO,
                value = "$VALUE_AUDIO_PREFIX${track.id}",
                title = track.label,
                subtitle = track.detail,
                selected = track.selected,
                enabled = track.supported,
                section = if (audio.size == 1 && index == 0) "Audio track" else null,
            )
        }

        sheet.setChoices(InspectorSheet.Panel.AUDIO, choices)
    }

    fun populateHeadTrackingPanel(state: org.spatialplayer.media.HeadTrackingController.State) {
        val choices = ArrayList<InspectorSheet.Choice>(6)
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = "ht_recenter",
            title = "Recenter now",
            subtitle = String.format(
                Locale.US,
                "Anchor center to current head pose (yaw %+.0f° · pitch %+.0f°)",
                state.relativeYawDeg,
                state.relativePitchDeg,
            ),
            selected = false,
            enabled = state.sensorAvailable || state.spatialHeadTrackerAvailable || state.rootActive,
            section = "Arbitrary center",
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = "ht_mode_${SettingsStore.HT_CENTER_LOCKED}",
            title = "Locked center",
            subtitle = "Keep soundstage glued to the anchored center (disables 6 s auto-recenter · root)",
            selected = state.mode == org.spatialplayer.media.HeadTrackingController.Mode.LOCKED,
            enabled = true,
            section = "Tracking mode",
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = "ht_mode_${SettingsStore.HT_CENTER_FOLLOW}",
            title = "Follow head",
            subtitle = String.format(
                Locale.US,
                "Smoothly drift center toward your head at %.0f°/s (root)",
                state.followDegPerSec,
            ),
            selected = state.mode == org.spatialplayer.media.HeadTrackingController.Mode.FOLLOW,
            enabled = true,
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = "ht_mode_${SettingsStore.HT_CENTER_SYSTEM}",
            title = "System default",
            subtitle = "Android / headset default (auto-recenters after ~6 s stillness)",
            selected = state.mode == org.spatialplayer.media.HeadTrackingController.Mode.SYSTEM,
            enabled = true,
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = state.followDegPerSec.toString(),
            title = "Follow speed (°/s)",
            subtitle = "How fast the center follows when Follow head is active",
            range = SettingsStore.MIN_HT_FOLLOW_DPS..SettingsStore.MAX_HT_FOLLOW_DPS,
            stepSize = 1f,
            defaultValue = SettingsStore.DEFAULT_HT_FOLLOW_DPS,
            section = "Follow rate",
        )
        val statusText = buildString {
            append(
                when {
                    state.sensorAvailable -> "Live head pose streaming"
                    state.spatialHeadTrackerAvailable -> "Head tracker ready (play audio to stream pose)"
                    else -> "No head-tracking headset detected"
                },
            )
            append(" · ")
            append(state.transport)
            state.rootError?.let { append(" · ").append(it) }
        }
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.HEAD_TRACKING,
            value = "ht_status_header",
            title = "Status",
            subtitle = statusText,
            selected = false,
            enabled = false,
            section = "Diagnostics",
        )
        inspectorSheet.setChoices(InspectorSheet.Panel.HEAD_TRACKING, choices)
    }

    fun populateSubtitlePanel(
        mediaTracks: MediaTracks,
        subtitleVisibleCount: Int,
        subtitleSizeSp: Float,
        subtitlePositionFraction: Float,
        glassBackground: Boolean = false,
        subtitlesDisabled: Boolean = false,
    ) {
        val sheet = inspectorSheet
        val choices = ArrayList<InspectorSheet.Choice>()

        val textTracks = mediaTracks.text

        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.SUBTITLES,
            value = SUBTITLE_OFF,
            title = getString(R.string.subtitle_off),
            subtitle = null,
            selected = subtitlesDisabled || textTracks.none { it.selected },
            enabled = true,
            section = "Tracks",
        )

        // A remux can carry fifty or more subtitle tracks and building a row for each one makes the
        // panel slow to open and impossible to scan. The cap keeps the common case instant; whatever
        // is selected is always listed, wherever it falls, and the rest are one tap away.
        val limit = subtitleVisibleCount
        val selectedTracks = textTracks.filter { it.selected }
        val listed = if (textTracks.size <= limit) {
            textTracks
        } else {
            // Always keep whatever is selected, then fill up to the cap in file order. The selected
            // tracks are collected first and the list is filtered back into its original order
            // afterwards, so the panel still reads top-to-bottom like the container does rather than
            // putting the current track first - and it is exactly `limit` rows when there are enough,
            // which a "take(limit - selected)" formulation gets wrong whenever a selected track is
            // already inside the first block.
            val keep = LinkedHashSet(selectedTracks.map { it.id })
            for (track in textTracks) {
                if (keep.size >= limit) break
                keep += track.id
            }
            textTracks.filter { it.id in keep }
        }

        // Logged as well as shown: the panel cannot be introspected (the player never settles for
        // uiautomator), so this is how the cap is asserted on a file with more tracks than the cap.
        if (textTracks.size > listed.size) {
            Log.i(TAG, "subtitle list capped: showing ${listed.size} of ${textTracks.size} tracks")
        }

        for (track in listed) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.SUBTITLES,
                value = "$VALUE_TEXT_PREFIX${track.id}",
                title = track.label,
                subtitle = track.detail,
                selected = !subtitlesDisabled && track.selected,
                enabled = track.supported,
            )
        }

        if (listed.size < textTracks.size) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.SUBTITLES,
                value = VALUE_TEXT_SHOW_ALL,
                title = "More tracks (${textTracks.size-listed.size})",
                subtitle = getString(
                    R.string.subtitle_tracks_limited,
                    listed.size,
                    textTracks.size,
                ),
                selected = false,
                enabled = true,
            )
        }

        if (textTracks.isEmpty()) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.SUBTITLES,
                value = VALUE_TEXT_HEADER,
                title = "No embedded subtitle tracks",
                subtitle = null,
                selected = false,
                enabled = false,
            )
        }

        // Styling sliders. Fixed subtitle geometry cannot suit portrait, a landscape window and a
        // TV-style layout at once.
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.SUBTITLES,
            value = subtitleSizeSp.toString(),
            title = getString(R.string.subtitle_size),
            range = SettingsStore.MIN_SUBTITLE_SIZE..SettingsStore.MAX_SUBTITLE_SIZE,
            stepSize = 1f,
            defaultValue = SettingsStore.DEFAULT_SUBTITLE_SIZE,
            section = "Styling",
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.SUBTITLES,
            value = (subtitlePositionFraction * 100f).toString(),
            title = getString(R.string.subtitle_bottom_padding),
            range = 0f..45f,
            stepSize = 1f,
            defaultValue = SettingsStore.DEFAULT_SUBTITLE_POSITION * 100f,
            section = null,
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.SUBTITLES,
            value = if (glassBackground) "subtitle_glass_off" else "subtitle_glass_on",
            title = "Liquid Glass background",
            subtitle = if (glassBackground) "On · refracting glass chip behind subtitle text" else "Off · standard transparent subtitle rendering",
            selected = glassBackground,
            enabled = true,
            section = null,
        )

        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.SUBTITLES,
            value = "add_external",
            title = getString(R.string.subtitle_external),
            subtitle = "Sidecar files next to the video are picked up automatically",
            selected = false,
            enabled = true,
            section = "External",
        )

        sheet.setChoices(InspectorSheet.Panel.SUBTITLES, choices)
    }

    fun populateScalingPanel(scaleMode: Int) {
        val sheet = inspectorSheet
        val choices = listOf(
            Triple(VideoRectCalculator.SCALE_FIT, R.string.scale_fit, "Fit the whole picture, bars as needed"),
            Triple(VideoRectCalculator.SCALE_FILL, R.string.scale_fill, "Fill the screen, no cropping"),
            Triple(VideoRectCalculator.SCALE_ZOOM, R.string.scale_zoom, "Fill the screen and crop the overflow"),
            Triple(VideoRectCalculator.SCALE_STRETCH, R.string.scale_stretch, "Ignore aspect ratio (distorts)"),
        ).mapIndexed { index, (mode, titleRes, detail) ->
            InspectorSheet.Choice(
                panel = InspectorSheet.Panel.SCALING,
                value = "scale_$mode",
                title = getString(titleRes),
                subtitle = detail,
                selected = mode == scaleMode,
                enabled = true,
                section = if (index == 0) "Scaling" else null,
            )
        }
        sheet.setChoices(InspectorSheet.Panel.SCALING,choices)
    }

    fun populatePlaybackPanel(
        ambientEnabled: Boolean,
        doubleTapJumpMs: Long,
        manualBrightness: Float = -1f,
        hdrWindowBoost: Boolean = true,
        native4kAvailable: Boolean = false,
        native4kLabel: String? = null,
        native4kEnabled: Boolean = true,
        sdrGpuEnabled: Boolean = false,
        sdrGpuActiveNow: Boolean = false,
    ) {
        val choices = ArrayList<InspectorSheet.Choice>(8)
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.PLAYBACK,
            value = if (ambientEnabled) "ambient_off" else "ambient_on",
            title = getString(R.string.ambient_glow),
            subtitle = if (ambientEnabled) "On" else "Off",
            selected = ambientEnabled,
            enabled = true,
            section = "Ambient",
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.PLAYBACK,
            // Seconds, like the range: the setting itself is milliseconds, and feeding ms to a bar
            // whose range is seconds pinned it at the top and printed "10000" as its reading.
            value = (doubleTapJumpMs / 1000f).toString(),
            title = getString(R.string.settings_jump_length),
            subtitle = null,
            // A slider over the four lengths people actually ask for; 10s is the default.
            range = SettingsStore.MIN_JUMP_MS/1000f..SettingsStore.MAX_JUMP_MS/1000f,
            stepSize = 0.5f,
            defaultValue = SettingsStore.DEFAULT_JUMP_MS / 1000f,
            section = "Gestures",
        )
        val canWriteBrightness = android.provider.Settings.System.canWrite(context)
        var displaySectionAdded = false
        fun displaySection(): String? = if (!displaySectionAdded) {
            displaySectionAdded = true
            "Display & HDR"
        } else {
            null
        }
        if (native4kAvailable) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.PLAYBACK,
                value = "native_4k_toggle",
                title = "Native 4K display mode",
                subtitle = if (native4kEnabled) {
                    "On · switches panel to ${native4kLabel ?: "native 4K"} for >1080p video"
                } else {
                    "Off · stays in system display resolution"
                },
                selected = native4kEnabled,
                enabled = true,
                section = displaySection(),
            )
        }
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.PLAYBACK,
            value = "sdr_gpu_toggle",
            title = "Consistent SDR color (GPU)",
            subtitle = when {
                sdrGpuEnabled && sdrGpuActiveNow -> "Active · TextureView GPU SDR (no HWC gamma shift)"
                sdrGpuEnabled -> "On · HDR stays native SurfaceView; SDR uses GPU"
                else -> "Off · native zero-copy SurfaceView"
            },
            selected = sdrGpuEnabled,
            enabled = true,
            section = displaySection(),
        )
        if (!canWriteBrightness) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.PLAYBACK,
                value = "grant_write_settings",
                title = "Unify with system brightness",
                subtitle = "Allow brightness gesture to control system brightness (avoids capping HDR)",
                selected = false,
                enabled = true,
                section = displaySection(),
            )
        }
        if (manualBrightness >= 0f) {
            choices += InspectorSheet.Choice(
                panel = InspectorSheet.Panel.PLAYBACK,
                value = "reset_brightness",
                title = "Reset brightness to system",
                subtitle = String.format(Locale.US, "Currently manual %.0f%% (can cap HDR peak brightness)", manualBrightness * 100f),
                selected = false,
                enabled = true,
                section = displaySection(),
            )
        }
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.PLAYBACK,
            value = "hdr_boost_toggle",
            title = "HDR window color mode",
            subtitle = if (hdrWindowBoost) "On · requests extended HDR display headroom" else "Off · default SDR window mode",
            selected = hdrWindowBoost,
            enabled = true,
            section = displaySection(),
        )
        choices += InspectorSheet.Choice(
            panel = InspectorSheet.Panel.PLAYBACK,
            value = "check_hdr",
            title = "Check HDR mapping",
            subtitle = "Inspect live HDR/SDR headroom, transfer & mastering metadata",
            selected = false,
            enabled = true,
        )

        inspectorSheet.setChoices(InspectorSheet.Panel.PLAYBACK, choices)
    }

    /** A word for the rates worth naming, so the list is not five bare numbers. */
    private fun speedHint(speed: Float): String? = when (speed) {
        0.5f -> "Half speed"
        1f -> "Normal"
        2f -> "Double speed"
        else -> null
    }

    private companion object {
        const val TAG = "PlayerActivity"
        val SPEED_OPTIONS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
    }
}
