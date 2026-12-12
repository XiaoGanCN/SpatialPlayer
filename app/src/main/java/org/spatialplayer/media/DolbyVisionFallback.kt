package org.spatialplayer.media

import android.media.MediaCodecList
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.container.NalUnitUtil
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.HevcConfig
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor

/**
 * Plays the HDR10 base layer of a Dolby Vision film on a device that has no Dolby Vision decoder.
 *
 * ## The bug this exists for
 *
 * A Dolby Vision Profile 7 UHD remux carries its picture as an ordinary HEVC Main10 stream plus a
 * second, enhancement layer and a Dolby Vision configuration record. The base layer is a valid
 * HDR10 stream on its own - that is the whole point of the format, and it is what a non-Dolby
 * display is supposed to show.
 *
 * Media3's Matroska extractor does not do that. On finding the configuration record it relabels the
 * track `video/dolby-vision`:
 *
 * ```java
 * if (dolbyVisionConfigBytes != null) {
 *   DolbyVisionConfig dolbyVisionConfig = DolbyVisionConfig.parse(...);
 *   if (dolbyVisionConfig != null) {
 *     codecs = dolbyVisionConfig.codecs;
 *     mimeType = MimeTypes.VIDEO_DOLBY_VISION;
 *   }
 * }
 * ```
 *
 * On the reference device (Sony XQ-DQ72, Snapdragon 8 Gen 2) **no decoder is registered for
 * `video/dolby-vision`** - the panel advertises HDR10 and HLG only - so the candidate list for that
 * type is empty, `MediaCodecVideoRenderer.supportsFormatInternal` returns
 * `FORMAT_UNSUPPORTED_SUBTYPE`, and the video track group ends up `supported=false`. Media3 then
 * drops the track **without an error**: the player reports READY, the clock runs, the audio plays,
 * and the picture is black. Measured on a clip cut from the user's film:
 *
 * ```
 * group :: #1 type=video selected=false supported=false
 * state :: READY      isPlaying :: true      position advancing
 * ffmpeg/video: decoded 1 frame      ← the decoder is fine
 * selector :: video/hevc        -> [c2.qti.hevc.decoder hw=true, ...]
 * selector :: video/dolby-vision -> []                    ← nothing claims it
 * ```
 *
 * Relabelling the *same* track as `video/hevc` decodes it immediately, which is what this does - but
 * only when the platform really cannot decode Dolby Vision, so a device that can still shows the
 * full Dolby Vision presentation.
 *
 * ## How it is installed
 *
 * The relabelling has to happen on the `Format` Media3 builds, which no public API exposes, so this
 * wraps the extractor instead: the Matroska extractor is left untouched and its `Format` is
 * rewritten on the way past. Everything else about the file - all 51 subtitle tracks, the TrueHD
 * track, the chapter atoms - is still the stock extractor's work.
 *
 * Not a preference and not a profile: this is a correctness fallback, and it does nothing at all on
 * a device with a Dolby Vision decoder.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object DolbyVisionFallback {

    /** `video/dolby-vision` decoder names, if the platform has any. Cheap enough to ask once. */
    private val deviceHasDolbyVisionDecoder: Boolean by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.contains(MimeTypes.VIDEO_DOLBY_VISION)
            }
        }.getOrDefault(false)
    }

    fun isNeeded(): Boolean = !deviceHasDolbyVisionDecoder

    /**
     * The extractors to hand the player.
     *
     * When the device can play Dolby Vision, the stock factory is returned untouched - there is
     * nothing to fix and the original path is the one to keep.
     */
    @Volatile
    var lastFormatNote: String? = null
        private set

    internal fun extractorsFactory(transport: () -> M2tsPackets.Layout? = { null }): ExtractorsFactory {
        return ExtractorsFactory {
            DefaultExtractorsFactory().createExtractors().map { extractor ->
                when (extractor) {
                    is androidx.media3.extractor.ts.TsExtractor -> RewritingExtractor(BlurayTsExtractor(transport))
                    is MatroskaExtractor, is Mp4Extractor, is FragmentedMp4Extractor -> RewritingExtractor(extractor)
                    else -> extractor
                }
            }.toTypedArray()
        }
    }

    /**
     * Rewrites Dolby Vision base layers on non-DV devices and recovers missing HDR `ColorInfo`
     * from HEVC/AVC SPS VUI so containers that omit `colr`/`Colour` boxes still drive native HDR.
     */
    private fun Format.normalizeForHdr(): Format {
        val originalMime = sampleMimeType
        val originalCodecs = codecs
        val isDv = originalMime == MimeTypes.VIDEO_DOLBY_VISION
        var current = this
        val notes = ArrayList<String>(2)

        if (isDv && isNeeded()) {
            val baseMime = when {
                originalCodecs?.startsWith("dva", ignoreCase = true) == true -> MimeTypes.VIDEO_H264
                originalCodecs?.startsWith("dav1", ignoreCase = true) == true -> MimeTypes.VIDEO_AV1
                else -> MimeTypes.VIDEO_H265
            }
            val builder = current.buildUpon().setSampleMimeType(baseMime)
            runCatching { builder.setCodecs(null) }
            current = runCatching { builder.build() }.getOrDefault(current)
            notes += "DV→${baseMime.substringAfter('/')}"
        }

        val existingColor = current.colorInfo
        val missingTransfer = existingColor == null || existingColor.colorTransfer == Format.NO_VALUE
        val missingSpace = existingColor == null || existingColor.colorSpace == Format.NO_VALUE
        val missingBitDepth = existingColor == null || existingColor.lumaBitdepth == Format.NO_VALUE
        if ((missingTransfer || missingSpace || missingBitDepth) &&
            (current.sampleMimeType == MimeTypes.VIDEO_H265 || current.sampleMimeType == MimeTypes.VIDEO_H264)
        ) {
            val recovered = extractVuiColorInfo(current)
            val merged = mergeColorInfo(existingColor, recovered, isDv, originalCodecs)
            if (merged != null && merged != existingColor) {
                current = runCatching { current.buildUpon().setColorInfo(merged).build() }.getOrDefault(current)
                notes += "VUI color recovered"
            }
        } else if (isDv && missingTransfer) {
            val inferred = mergeColorInfo(existingColor, null, isDv = true, originalCodecs = originalCodecs)
            if (inferred != null && inferred != existingColor) {
                current = runCatching { current.buildUpon().setColorInfo(inferred).build() }.getOrDefault(current)
                notes += "DV transfer inferred"
            }
        }

        if (current.sampleMimeType?.startsWith("video/") == true) {
            lastFormatNote = notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        }
        return current
    }

    private fun mergeColorInfo(
        existing: ColorInfo?,
        vui: ColorInfo?,
        isDv: Boolean,
        originalCodecs: String?,
    ): ColorInfo? {
        var space = existing?.colorSpace?.takeIf { it != Format.NO_VALUE }
            ?: vui?.colorSpace?.takeIf { it != Format.NO_VALUE }
            ?: Format.NO_VALUE
        var range = existing?.colorRange?.takeIf { it != Format.NO_VALUE }
            ?: vui?.colorRange?.takeIf { it != Format.NO_VALUE }
            ?: Format.NO_VALUE
        var transfer = existing?.colorTransfer?.takeIf { it != Format.NO_VALUE }
            ?: vui?.colorTransfer?.takeIf { it != Format.NO_VALUE }
            ?: Format.NO_VALUE
        val lumaBits = existing?.lumaBitdepth?.takeIf { it != Format.NO_VALUE }
            ?: vui?.lumaBitdepth?.takeIf { it != Format.NO_VALUE }
            ?: Format.NO_VALUE
        val chromaBits = existing?.chromaBitdepth?.takeIf { it != Format.NO_VALUE }
            ?: vui?.chromaBitdepth?.takeIf { it != Format.NO_VALUE }
            ?: Format.NO_VALUE

        // Dolby Vision Profile 7 & 8.1 carry an HDR10 (BT.2020 PQ) base layer; Profile 8.4 carries HLG.
        if (isDv && transfer == Format.NO_VALUE) {
            val c = originalCodecs?.lowercase().orEmpty()
            when {
                c.contains(".08.04") || c.startsWith("dvhe.08.04") || c.startsWith("dvh1.08.04") -> {
                    transfer = C.COLOR_TRANSFER_HLG
                    if (space == Format.NO_VALUE) space = C.COLOR_SPACE_BT2020
                }
                c.contains(".07") || c.contains(".08.01") || c.contains(".08.02") || c.contains(".08.06") -> {
                    transfer = C.COLOR_TRANSFER_ST2084
                    if (space == Format.NO_VALUE) space = C.COLOR_SPACE_BT2020
                }
            }
        }

        if (space == Format.NO_VALUE && range == Format.NO_VALUE && transfer == Format.NO_VALUE && lumaBits == Format.NO_VALUE) {
            return existing
        }
        return ColorInfo.Builder()
            .setColorSpace(space)
            .setColorRange(range)
            .setColorTransfer(transfer)
            .setHdrStaticInfo(existing?.hdrStaticInfo)
            .setLumaBitdepth(lumaBits)
            .setChromaBitdepth(chromaBits)
            .build()
    }

    private fun extractVuiColorInfo(format: Format): ColorInfo? {
        val initData = format.initializationData
        if (initData.isEmpty()) return null
        if (format.sampleMimeType == MimeTypes.VIDEO_H265) {
            // 1. Scan Annex-B NAL units (standard Media3 Format.initializationData layout).
            for (chunk in initData) {
                parseHevcAnnexB(chunk)?.let { return it }
            }
            // 2. Fallback: raw hvcC configuration record.
            for (chunk in initData) {
                val cfg = runCatching { HevcConfig.parse(ParsableByteArray(chunk)) }.getOrNull() ?: continue
                if (cfg.colorTransfer != Format.NO_VALUE || cfg.colorSpace != Format.NO_VALUE || cfg.bitdepthLuma != Format.NO_VALUE) {
                    return ColorInfo.Builder()
                        .setColorSpace(cfg.colorSpace)
                        .setColorRange(cfg.colorRange)
                        .setColorTransfer(cfg.colorTransfer)
                        .setLumaBitdepth(cfg.bitdepthLuma)
                        .setChromaBitdepth(cfg.bitdepthChroma)
                        .build()
                }
            }
        } else if (format.sampleMimeType == MimeTypes.VIDEO_H264) {
            for (chunk in initData) {
                parseAvcAnnexB(chunk)?.let { return it }
            }
        }
        return null
    }

    private fun parseHevcAnnexB(bytes: ByteArray): ColorInfo? {
        val starts = findAnnexBStarts(bytes)
        for (i in starts.indices) {
            val nalStart = starts[i]
            val nalEnd = if (i + 1 < starts.size) trimStartCode(bytes, starts[i + 1]) else bytes.size
            if (nalEnd - nalStart < 4) continue
            val nalType = (bytes[nalStart].toInt() shr 1) and 0x3F
            if (nalType != NalUnitUtil.H265_NAL_UNIT_TYPE_SPS) continue
            val sps = runCatching { NalUnitUtil.parseH265SpsNalUnit(bytes, nalStart, nalEnd, null) }.getOrNull()
                ?: continue
            if (sps.colorTransfer != Format.NO_VALUE || sps.colorSpace != Format.NO_VALUE || sps.bitDepthLumaMinus8 > 0) {
                return ColorInfo.Builder()
                    .setColorSpace(sps.colorSpace)
                    .setColorRange(sps.colorRange)
                    .setColorTransfer(sps.colorTransfer)
                    .setLumaBitdepth(sps.bitDepthLumaMinus8 + 8)
                    .setChromaBitdepth(sps.bitDepthChromaMinus8 + 8)
                    .build()
            }
        }
        return null
    }

    private fun parseAvcAnnexB(bytes: ByteArray): ColorInfo? {
        val starts = findAnnexBStarts(bytes)
        for (i in starts.indices) {
            val nalStart = starts[i]
            val nalEnd = if (i + 1 < starts.size) trimStartCode(bytes, starts[i + 1]) else bytes.size
            if (nalEnd - nalStart < 4) continue
            val nalType = bytes[nalStart].toInt() and 0x1F
            if (nalType != 7) continue // H.264 SPS
            val sps = runCatching { NalUnitUtil.parseSpsNalUnit(bytes, nalStart, nalEnd) }.getOrNull()
                ?: continue
            if (sps.colorTransfer != Format.NO_VALUE || sps.colorSpace != Format.NO_VALUE) {
                return ColorInfo.Builder()
                    .setColorSpace(sps.colorSpace)
                    .setColorRange(sps.colorRange)
                    .setColorTransfer(sps.colorTransfer)
                    .setLumaBitdepth(sps.bitDepthLumaMinus8 + 8)
                    .setChromaBitdepth(sps.bitDepthChromaMinus8 + 8)
                    .build()
            }
        }
        return null
    }

    private fun findAnnexBStarts(bytes: ByteArray): IntArray {
        val list = ArrayList<Int>(4)
        var i = 0
        while (i + 3 < bytes.size) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) {
                if (bytes[i + 2] == 1.toByte()) {
                    list.add(i + 3)
                    i += 3
                    continue
                } else if (i + 3 < bytes.size && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte()) {
                    list.add(i + 4)
                    i += 4
                    continue
                }
            }
            i++
        }
        return list.toIntArray()
    }

    private fun trimStartCode(bytes: ByteArray, nextNalStart: Int): Int {
        return when {
            nextNalStart >= 4 && bytes[nextNalStart - 4] == 0.toByte() && bytes[nextNalStart - 3] == 0.toByte() &&
                bytes[nextNalStart - 2] == 0.toByte() && bytes[nextNalStart - 1] == 1.toByte() -> nextNalStart - 4
            nextNalStart >= 3 && bytes[nextNalStart - 3] == 0.toByte() &&
                bytes[nextNalStart - 2] == 0.toByte() && bytes[nextNalStart - 1] == 1.toByte() -> nextNalStart - 3
            else -> nextNalStart
        }
    }

    private class RewritingExtractor(private val delegate: Extractor) : Extractor {

        override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

        override fun init(output: ExtractorOutput) = delegate.init(RewritingOutput(output))

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
            delegate.read(input, seekPosition)

        override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

        override fun release() = delegate.release()

        override fun getUnderlyingImplementation(): Extractor = delegate
    }

    private class RewritingOutput(private val delegate: ExtractorOutput) : ExtractorOutput {

        override fun track(id: Int, type: Int): TrackOutput =
            RewritingTrackOutput(delegate.track(id, type))

        override fun endTracks() = delegate.endTracks()

        override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) = delegate.seekMap(seekMap)
    }

    private class RewritingTrackOutput(private val delegate: TrackOutput) : TrackOutput {

        override fun format(format: Format) {
            delegate.format(
                if (format.sampleMimeType?.startsWith("video/") == true) {
                    format.normalizeForHdr()
                } else {
                    format
                },
            )
        }

        override fun durationUs(durationUs: Long) = delegate.durationUs(durationUs)

        override fun sampleData(input: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean): Int =
            delegate.sampleData(input, length, allowEndOfInput)

        override fun sampleData(
            input: androidx.media3.common.DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int = delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)

        override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int) =
            delegate.sampleData(data, length)

        override fun sampleData(
            data: androidx.media3.common.util.ParsableByteArray,
            length: Int,
            sampleDataPart: Int,
        ) = delegate.sampleData(data, length, sampleDataPart)

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            encryptionData: TrackOutput.CryptoData?,
        ) = delegate.sampleMetadata(timeUs, flags, size, offset, encryptionData)
    }
}
