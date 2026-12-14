package org.spatialplayer.media

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import java.util.Locale

/**
 * Turns the live engine state into the two monospace readouts.
 *
 * Kept apart from the UI so the formatting rules - which is exactly the part that has to stay
 * legible and honest - can be read and adjusted without touching view code.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PlaybackReport {

    /** The "is it actually working" panel. */
    fun inspection(
        sample: PlayerSample,
        tracks: List<MediaTrack>,
        decoderProfile: DecoderProfile,
        spatial: DeviceCapabilities.SpatialSnapshot,
        hdr: DeviceCapabilities.HdrSnapshot,
        ffmpegVersion: String,
        outputDevice: String?,
        videoSize: VideoSize?,
        videoFormat: Format? = null,
        isHardwareVideo: Boolean = true,
        audioPreGainDb: Float = 0f,
        windowBrightness: Float = -1f,
        windowColorModeLabel: String = "default",
        brightnessUnified: Boolean = false,
        rootPanelHdrSummary: String? = null,
        surfaceModeLabel: String = "SurfaceView (native)",
    ): String = buildString {
        section("HDR MAPPING")
        val color = videoFormat?.colorInfo
        val transfer = color?.colorTransfer ?: Format.NO_VALUE
        val streamIsHdr = transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG
        val verdict = when {
            videoFormat == null -> "no video stream"
            !streamIsHdr -> "SDR stream (standard brightness)"
            !isHardwareVideo -> "HDR degraded (software decoder outputs SDR)"
            !hdr.isHdr -> "HDR stream on SDR display"
            hdr.hdrSdrRatioAvailable && hdr.hdrSdrRatio > 1.05f ->
                String.format(Locale.US, "Native HDR active (%.2fx window headroom)", hdr.hdrSdrRatio)
            else -> "Native HDR SurfaceView active"
        }
        row("status", verdict)
        row("stream transfer", if (transfer != Format.NO_VALUE) colorTransferLabel(transfer) else "unspecified (SDR)")
        row("color space", colorSpaceLabel(color?.colorSpace ?: Format.NO_VALUE))
        row("color range", colorRangeLabel(color?.colorRange ?: Format.NO_VALUE))
        if (color != null && color.lumaBitdepth > 0) {
            row("bit depth", "${color.lumaBitdepth}-bit")
        }
        parseHdrStaticInfo(color?.hdrStaticInfo)?.let { staticInfo ->
            row("mastering peak", staticInfo.mastering)
            row("content light", staticInfo.contentLight)
        }
        rootPanelHdrSummary?.let { row("panel hbm (root)", it) }
        row(
            "ui window ratio",
            if (hdr.hdrSdrRatioAvailable) String.format(Locale.US, "%.2fx (SDR UI window)", hdr.hdrSdrRatio) else "unavailable",
        )
        row("window color mode", windowColorModeLabel)
        row("video surface", surfaceModeLabel)
        row(
            "window brightness",
            when {
                windowBrightness >= 0f -> String.format(Locale.US, "manual %.0f%% (override)", windowBrightness * 100f)
                brightnessUnified -> "system unified"
                else -> "system auto"
            },
        )
        row("hdr conversion", hdr.conversionModeLabel)
        DolbyVisionFallback.lastFormatNote?.let { row("hdr pipeline", it) }
        if (streamIsHdr && windowBrightness >= 0f) {
            note("Manual window brightness override is active; resetting to system auto in Playback may restore full HDR peak luminance.")
        } else if (streamIsHdr && isHardwareVideo) {
            note("Android scales HDR peak relative to your SDR brightness slider (up to 5x on Xperia 1 V; ~20%+ SDR slider hits 1000 nits peak).")
        }

        section("PLAYBACK")
        row("state", stateLabel(sample.state))
        row("position", timecode(sample.positionMs))
        row("duration", if (sample.durationMs > 0) timecode(sample.durationMs) else "unknown")
        row("buffered", timecode(sample.bufferedMs))
        val bufferedAhead = (sample.bufferedMs - sample.positionMs).coerceAtLeast(0L)
        row("buffer ahead", "${bufferedAhead / 1000}s")
        row("speed", String.format(Locale.US, "%.2fx", sample.playbackSpeed))

        section("VIDEO")
        row("mime", sample.videoMime)
        row("route", sample.videoCodecName)
        row(
            "resolution",
            if (sample.videoWidth > 0) "${sample.videoWidth}x${sample.videoHeight}" else "—",
        )
        row(
            "frame rate",
            if (sample.videoFrameRate > 0f) String.format(Locale.US, "%.3f fps", sample.videoFrameRate) else "—",
        )
        row("rendered", "${sample.renderedFrames} frames")
        row("dropped", "${sample.droppedFrames} frames")
        videoSize?.let { row("output size", "${it.width}x${it.height}") }

        section("AUDIO")
        row("mime", sample.audioMime)
        row("route", sample.audioCodecName)
        row(
            "channels",
            if (sample.audioChannelCount > 0) {
                "${sample.audioChannelCount} (${channelLayout(sample.audioChannelCount)})"
            } else {
                "—"
            },
        )
        row("sample rate", if (sample.audioSampleRate > 0) "${sample.audioSampleRate} Hz" else "—")
        row(
            "pre-gain",
            if (kotlin.math.abs(audioPreGainDb) < 0.05f) "0.0 dB (unity)"
            else String.format(Locale.US, "%+.1f dB", audioPreGainDb),
        )
        row("underruns", "${sample.audioUnderruns}")
        row("output", outputDevice ?: "—")

        section("SPATIAL")
        row("spatializer", if (spatial.available) "available" else "unavailable")
        row("enabled", spatial.enabled.toString())
        row("immersive level", spatial.immersiveLevelLabel)
        row("output spatializes", spatial.outputCanSpatialize.toString())
        row("head tracker", spatial.headTrackerAvailable.toString())
        if (!spatial.enabled || !spatial.headTrackerAvailable) {
            note("Head tracking is switched on by the system, in Settings > Sound & vibration.")
        }

        section("DISPLAY")
        row("hdr types", hdr.supportedHdrTypes.joinToString(", ").ifEmpty { "none" })
        row("hdr conversion", hdr.conversionModeLabel)
        row("preferred output", hdr.preferredHdrOutputType)
        row("peak luminance", String.format(Locale.US, "%.0f nits", hdr.maxLuminance))
        row("avg luminance", String.format(Locale.US, "%.0f nits", hdr.maxAverageLuminance))
        row(
            "refresh",
            String.format(Locale.US, "%.2f Hz (max %.2f)", hdr.currentRefreshRate, hdr.peakRefreshRate),
        )

        section("DECODER")
        row("policy", decoderProfile.label)
        row("policy detail", decoderProfile.detail)
        row("ffmpeg", ffmpegVersion)
        row("decoder inits", "${sample.decoderInitCount}")

        if (tracks.isNotEmpty()) {
            section("TRACKS")
            for (track in tracks) {
                val marker = if (track.selected) "*" else " "
                val support = if (track.supported) "" else "  [unsupported]"
                append("$marker ")
                append(track.type.padEnd(6))
                append(track.label)
                append(support)
                if (track.detail.isNotEmpty()) {
                    append("\n    ")
                    append(track.detail)
                }
                append('\n')
            }
        }

        sample.playerError?.let {
            section("ERROR")
            append(it).append('\n')
        }
    }

    /** The "what is this file" panel. */
    fun metadata(
        displayName: String,
        sizeBytes: Long,
        sample: PlayerSample,
        tracks: List<MediaTrack>,
        containerMime: String?,
    ): String = buildString {
        section("FILE")
        row("name", displayName)
        row("size", if (sizeBytes > 0) humanBytes(sizeBytes) else "unknown")
        row("container", containerMime ?: "—")
        row(
            "duration",
            if (sample.durationMs > 0) "${timecode(sample.durationMs)} (${sample.durationMs} ms)" else "unknown",
        )

        val video = tracks.firstOrNull { it.type == "video" }
        val audio = tracks.firstOrNull { it.type == "audio" }

        section("VIDEO STREAM")
        if (video != null) {
            row("codec", video.detail.ifEmpty { video.label })
        } else {
            row("codec", "none")
        }

        section("AUDIO STREAM")
        if (audio != null) {
            row("codec", audio.detail.ifEmpty { audio.label })
        } else {
            row("codec", "none")
        }

        val textTracks = tracks.filter { it.type == "text" }
        section("SUBTITLES")
        if (textTracks.isEmpty()) {
            row("tracks", "none")
        } else {
            for (track in textTracks) {
                row(track.label, if (track.selected) "selected" else "available")
            }
        }

        section("ALL TRACKS")
        if (tracks.isEmpty()) {
            append("no tracks reported yet\n")
        } else {
            for ((index, track) in tracks.withIndex()) {
                append("[")
                append((index + 1).toString().padStart(2, '0'))
                append("] ")
                append(track.type.padEnd(6))
                append(track.label)
                append('\n')
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    fun colorTransferLabel(transfer: Int): String = when (transfer) {
        C.COLOR_TRANSFER_LINEAR -> "linear"
        C.COLOR_TRANSFER_SDR -> "sdr"
        C.COLOR_TRANSFER_SRGB -> "srgb"
        C.COLOR_TRANSFER_GAMMA_2_2 -> "gamma2.2"
        C.COLOR_TRANSFER_ST2084 -> "PQ (HDR10)"
        C.COLOR_TRANSFER_HLG -> "HLG"
        else -> "transfer-$transfer"
    }

    private fun colorSpaceLabel(space: Int): String = when (space) {
        C.COLOR_SPACE_BT709 -> "BT.709"
        C.COLOR_SPACE_BT601 -> "BT.601"
        C.COLOR_SPACE_BT2020 -> "BT.2020"
        else -> "unspecified"
    }

    private fun colorRangeLabel(range: Int): String = when (range) {
        C.COLOR_RANGE_LIMITED -> "limited (TV)"
        C.COLOR_RANGE_FULL -> "full (PC)"
        else -> "unspecified"
    }

    private data class HdrStaticSummary(val mastering: String, val contentLight: String)

    /** Parses CTA-861.3 Type-1 static HDR metadata (25-byte block). */
    private fun parseHdrStaticInfo(bytes: ByteArray?): HdrStaticSummary? {
        if (bytes == null || bytes.size < 25) return null
        fun u16(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        val maxMasterNits = u16(17)
        val minMasterNits = u16(19) / 10_000f
        val maxCll = u16(21)
        val maxFall = u16(23)
        val mastering = if (maxMasterNits > 0) {
            String.format(Locale.US, "%d nits (min %.4f)", maxMasterNits, minMasterNits)
        } else {
            "unspecified"
        }
        val contentLight = if (maxCll > 0 || maxFall > 0) {
            "MaxCLL $maxCll · MaxFALL $maxFall nits"
        } else {
            "unspecified"
        }
        return HdrStaticSummary(mastering, contentLight)
    }

    /** Whether a format carries an HDR transfer function, for the HDR badge. */
    fun hdrLabel(format: Format?): String? {
        val color = format?.colorInfo ?: return null
        return when (color.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> null
        }
    }

    fun channelLayout(count: Int): String = when (count) {
        1 -> "mono"
        2 -> "stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${count}.0"
    }

    private fun stateLabel(state: Int): String = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "state-$state"
    }

    private fun StringBuilder.section(title: String) {
        if (isNotEmpty()) append('\n')
        append("── ")
        append(title)
        append(" ──")
        append('\n')
    }

    private fun StringBuilder.row(key: String, value: String) {
        append(key.padEnd(20))
        append(value)
        append('\n')
    }

    private fun StringBuilder.note(text: String) {
        append("  · ").append(text).append('\n')
    }

    fun timecode(ms: Long): String = org.spatialplayer.ui.TextSpans.timecode(ms)

    fun humanBytes(size: Long): String = org.spatialplayer.ui.TextSpans.bytes(size)

    /** MIME type for a container, for the metadata panel. */
    fun containerFor(name: String, reported: String?): String? {
        reported?.takeIf { it.isNotBlank() && it != "application/octet-stream" }?.let { return it }
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mkv" -> MimeTypes.VIDEO_MATROSKA
            "mp4", "m4v" -> MimeTypes.VIDEO_MP4
            "webm" -> MimeTypes.VIDEO_WEBM
            "ts", "m2ts", "mts" -> MimeTypes.VIDEO_MP2T
            "avi" -> MimeTypes.VIDEO_AVI
            "mov" -> "video/quicktime"
            "mpg", "mpeg" -> MimeTypes.VIDEO_MPEG
            "flac" -> MimeTypes.AUDIO_FLAC
            "mka" -> MimeTypes.AUDIO_MATROSKA
            "ac3" -> MimeTypes.AUDIO_AC3
            else -> null
        }
    }
}
