package org.spatialplayer.media

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader

/** Join HDMV's separate core/extension PES packets into one lossless DTS-HD access unit. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class BlurayDtsReader(private val language:String?,private val roles:Int) : ElementaryStreamReader {
    private lateinit var output:TrackOutput
    private var formatId:String?=null
    private var format:Format?=null
    private var hdPublished = false
    private var pesBuf = ByteArray(16 * 1024)
    private var pesSize = 0
    private var accessBuf = ByteArray(32 * 1024)
    private var accessSize = 0
    private val sampleScratch = ParsableByteArray()
    private var pesTime=C.TIME_UNSET
    private var frameTime=C.TIME_UNSET
    override fun createTracks(extractorOutput:ExtractorOutput,idGenerator:TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId();formatId=idGenerator.formatId
        output=extractorOutput.track(idGenerator.trackId,C.TRACK_TYPE_AUDIO)
    }
    override fun seek() { pesSize=0;accessSize=0;pesTime=C.TIME_UNSET;frameTime=C.TIME_UNSET }
    override fun packetStarted(pesTimeUs:Long,flags:Int) { pesSize=0;pesTime=pesTimeUs }
    override fun consume(data:ParsableByteArray) {
        val size=data.bytesLeft()
        // Malformed/missing PES boundaries must not grow a buffer without limit.
        if(pesSize+size>MAX_BUFFER_BYTES) { pesSize=0;data.skipBytes(size);return }
        ensurePesCapacity(pesSize+size)
        System.arraycopy(data.data,data.position,pesBuf,pesSize,size)
        pesSize+=size
        data.skipBytes(size)
    }
    override fun packetFinished(isEndOfInput: Boolean) {
        val len = pesSize
        pesSize = 0
        if(len<4) { if (isEndOfInput) emit(); return }
        val extension=pesBuf[0]==0x64.toByte() && pesBuf[1]==0x58.toByte() && pesBuf[2]==0x20.toByte() && pesBuf[3]==0x25.toByte()
        if(!extension) {
            emit()
            if(len<18)return
            if (format == null) {
                val core=runCatching { DtsUtil.parseDtsFormat(pesBuf,formatId,language,roles,MimeTypes.VIDEO_MP2T,null) }.getOrNull() ?: return
                publish(core.buildUpon().setSampleMimeType(MimeTypes.AUDIO_DTS_HD).build())
            }
            frameTime=pesTime
            appendAccessUnit(pesBuf, len)
        } else if(accessSize>0) {
            // Stock DtsReader labels every extension as DTS Express and emits it separately.
            // That changes formats mid-frame and nextlib cannot construct the Express decoder.
            if (!hdPublished) {
                runCatching { DtsUtil.parseDtsHdHeader(pesBuf) }.getOrNull()?.let { hd ->
                    val current=format
                    if(current!=null && hd.channelCount>0 && hd.sampleRate>0) {
                        hdPublished = true
                        publish(current.buildUpon().setChannelCount(hd.channelCount).setSampleRate(hd.sampleRate).build())
                    }
                }
            }
            if(accessSize+len<=MAX_BUFFER_BYTES) appendAccessUnit(pesBuf, len)
            emit()
        }
        if (isEndOfInput) emit()
    }
    private fun ensurePesCapacity(required: Int) {
        if (required <= pesBuf.size) return
        var next = pesBuf.size * 2
        while (next < required) next *= 2
        pesBuf = pesBuf.copyOf(minOf(next, MAX_BUFFER_BYTES))
    }
    private fun appendAccessUnit(src: ByteArray, len: Int) {
        val required = accessSize + len
        if (required > accessBuf.size) {
            var next = accessBuf.size * 2
            while (next < required) next *= 2
            accessBuf = accessBuf.copyOf(minOf(next, MAX_BUFFER_BYTES))
        }
        System.arraycopy(src, 0, accessBuf, accessSize, len)
        accessSize = required
    }
    private fun publish(value:Format) {
        if(value.sampleRate==format?.sampleRate && value.channelCount==format?.channelCount)return
        format=value;output.format(value)
    }
    private fun emit() {
        val len = accessSize
        if(len==0)return
        if(frameTime!=C.TIME_UNSET && format!=null) {
            sampleScratch.reset(accessBuf, len)
            output.sampleData(sampleScratch, len)
            output.sampleMetadata(frameTime,C.BUFFER_FLAG_KEY_FRAME,len,0,null)
        }
        accessSize = 0
    }
    private companion object {
        const val MAX_BUFFER_BYTES = 256 * 1024
    }
}
