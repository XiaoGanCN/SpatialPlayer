import android.graphics.Rect
import org.spatialplayer.media.MatroskaChapters
import org.spatialplayer.media.M2tsPackets
import org.spatialplayer.media.UpmixMatrix
import org.spatialplayer.ui.VideoRectCalculator as Geometry
import java.io.ByteArrayInputStream
import java.nio.file.Files

private var checks = 0
private fun verify(name: String, condition: Boolean) {
    check(condition) { name }
    checks++
}

// Small, valid EBML fixture: an edition with a named chapter starting at one second.
private fun element(id: String, payload: ByteArray): ByteArray {
    val sizeBytes = when {
        payload.size < 127 -> byteArrayOf((0x80 or payload.size).toByte())
        payload.size < 16383 -> byteArrayOf((0x40 or (payload.size shr 8)).toByte(), (payload.size and 0xFF).toByte())
        else -> error("fixture payload too large: ${payload.size}")
    }
    return id.chunked(2).map { it.toInt(16).toByte() }.toByteArray() + sizeBytes + payload
}

fun main() {
    fun rect(mode: Int, rotation: Int = 0, zoom: Float = 1f, par: Float = 1f) =
        Geometry.compute(1000, 1000, 1920, 1080, par, rotation, mode, zoom)
    verify("fit preserves aspect and centers", rect(Geometry.SCALE_FIT) == Rect(0, 219, 1000, 781))
    verify("fill covers the container", rect(Geometry.SCALE_FILL) == Rect(-389, 0, 1389, 1000))
    verify("zoom at unity equals fill", rect(Geometry.SCALE_ZOOM) == rect(Geometry.SCALE_FILL))
    val zoomed = rect(Geometry.SCALE_ZOOM, zoom = 2f)
    verify("zoom enlarges both axes", zoomed.top == -500 && zoomed.bottom == 1500 && zoomed.left < -389)
    verify("stretch uses container bounds", rect(Geometry.SCALE_STRETCH) == Rect(0, 0, 1000, 1000))
    verify("rotation swaps video axes", rect(Geometry.SCALE_FIT, rotation = 90) == Rect(219, 0, 781, 1000))
    verify("invalid pixel aspect defaults to square", rect(Geometry.SCALE_FIT, par = 0f) == rect(Geometry.SCALE_FIT))
    verify("empty viewport", Geometry.compute(0, 500, 1920, 1080, 1f, 0, 0, 1f) == Rect())
    verify("unknown video fills viewport", Geometry.compute(500, 700, 0, 0, 1f, 0, 0, 1f) == Rect(0, 0, 500, 700))

    val matrix = UpmixMatrix.DEFAULT.withChannel(4, -75, 25).copy(subwooferLowPass = false)
    verify("matrix preferences round trip", UpmixMatrix.decode(matrix.encode()) == matrix)
    verify("missing preference defaults", UpmixMatrix.decode(null) == UpmixMatrix.DEFAULT)
    verify("truncated preference defaults", UpmixMatrix.decode("100,0") == UpmixMatrix.DEFAULT)
    verify("matrix gains clamp", matrix.withChannel(0, -200, 200).gains[0] == (-100 to 100))
    verify("invalid channel leaves matrix intact", matrix.withChannel(6, 0, 0) == matrix)
    verify("rear channels retain opposite polarity", UpmixMatrix.DEFAULT.gains[4] == (100 to -100) && UpmixMatrix.DEFAULT.gains[5] == (-100 to 100))

    val display = element("80", element("85", "Opening".toByteArray()) + element("437C", "eng".toByteArray()))
    val start = element("91", byteArrayOf(0x3b, 0x9a.toByte(), 0xca.toByte(), 0))
    val chapter = element("B6", start + display)
    val fixture = element("18538067", element("1043A770", element("45B9", chapter)))
    val chapters = MatroskaChapters.read(ByteArrayInputStream(fixture))
    verify("chapter timestamp", chapters.single().startMs == 1000L)
    verify("chapter title and language", chapters.single().title == "Opening" && chapters.single().language == "eng")
    verify("chapter depth and optional end", chapters.single().depth == 0 && chapters.single().endMs == null)
    val file = Files.createTempFile("spatial-chapters-", ".mkv").toFile()
    try {
        file.writeBytes(fixture)
        verify("file and stream parser agree", MatroskaChapters.read(file) == chapters)
    } finally { file.delete() }

    // Duplicate ChapLanguage/ChapString inside one ChapterDisplay must be skipped cleanly.
    val multiDisplay = element(
        "80",
        element("85", "Part One".toByteArray()) +
            element("85", "Duplicate".toByteArray()) +
            element("437C", "eng".toByteArray()) +
            element("437C", "jpn".toByteArray()),
    )
    val chapter1 = element("B6", start + multiDisplay)
    val chapter2 = element(
        "B6",
        element("91", byteArrayOf(0x77, 0x35, 0x94.toByte(), 0)) +
            element("80", element("85", "Part Two".toByteArray()) + element("437C", "eng".toByteArray())),
    )
    val trailingCluster = element("1F43B675", ByteArray(64) { 0x55 })
    val multiFixture = element("18538067", element("1043A770", element("45B9", chapter1 + chapter2)) + trailingCluster)
    var bytesConsumed = 0
    val countingStream = object : ByteArrayInputStream(multiFixture) {
        override fun read(): Int = super.read().also { if (it >= 0) bytesConsumed++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesConsumed += it }
        override fun skip(n: Long): Long = super.skip(n).also { bytesConsumed += it.toInt() }
    }
    val multiChapters = MatroskaChapters.read(countingStream)
    verify("duplicate ChapLanguage/ChapString preserves subsequent chapters",
        multiChapters.size == 2 && multiChapters[0].title == "Part One" && multiChapters[0].language == "eng" &&
            multiChapters[1].title == "Part Two" && multiChapters[1].startMs == 2000L)
    verify("chapter parser stops after Chapters without scanning trailing clusters",
        bytesConsumed < multiFixture.size - trailingCluster.size / 2)

    verify("invalid input is harmless", MatroskaChapters.read(ByteArrayInputStream(byteArrayOf(1, 2, 3))).isEmpty())
    verify("empty input is harmless", MatroskaChapters.read(ByteArrayInputStream(byteArrayOf())).isEmpty())
    val payload = ByteArray(188*17) { (it*17).toByte() }
    val packets = (0 until 17).flatMap { index ->
        (byteArrayOf(1,2,3,4) + payload.copyOfRange(index*188,(index+1)*188)).toList()
    }.toByteArray()
    for (fragment in listOf(1,7,191,192,4096)) {
        val stream=ByteArrayInputStream(packets)
        val reader=M2tsPackets.Reader({b,o,n->stream.read(b,o,minOf(n,fragment))})
        val result=java.io.ByteArrayOutputStream()
        val chunk=ByteArray(333)
        while(true) { val n=reader.read(chunk,0,chunk.size);if(n<0)break;result.write(chunk,0,n) }
        verify("M2TS strips timestamps with $fragment-byte upstream reads",result.toByteArray().contentEquals(payload))
    }
    var reusableStream = ByteArrayInputStream(packets)
    val reusableReader = M2tsPackets.Reader({ b, o, n -> reusableStream.read(b, o, n) })
    for (seek in listOf(0,1,187,188,189,1901,3195)) {
        reusableStream = ByteArrayInputStream(packets).apply { skip(M2tsPackets.rawPosition(seek.toLong())) }
        reusableReader.reset(seek % 188)
        val actual=ByteArray(payload.size-seek)
        verify("M2TS seek $seek retains exact payload bytes",reusableReader.read(actual,0,actual.size)==actual.size && actual.contentEquals(payload.copyOfRange(seek,payload.size)))
    }
    // Verify PMT section_length stops parsing before trailing stuffing bytes.
    val pmtPackets = ByteArray(192 * 3)
    for (i in 0 until 3) {
        pmtPackets[4 + i * 192] = 0x47
        pmtPackets[4 + i * 192 + 3] = 0x10 // payload present
    }
    // Packet 0 carries a minimal HDMV PMT with only primary HEVC (0x1011) inside section_length,
    // followed by fake 0x1015 bytes placed after the CRC in stuffing space.
    val p0 = 4
    pmtPackets[p0 + 1] = 0x41 // PUSI=1
    pmtPackets[p0 + 4] = 0x00 // pointer_field=0
    val pmt = p0 + 5
    pmtPackets[pmt] = 0x02 // table_id = PMT
    // section_length = 9 (header after length) + 4 (HDMV desc) + 5 (1 ES entry) + 4 (CRC) = 22
    pmtPackets[pmt + 1] = 0xB0.toByte()
    pmtPackets[pmt + 2] = 22
    pmtPackets[pmt + 10] = 0xF0.toByte()
    pmtPackets[pmt + 11] = 4 // program_info_length = 4 ("HDMV")
    pmtPackets[pmt + 12] = 'H'.code.toByte()
    pmtPackets[pmt + 13] = 'D'.code.toByte()
    pmtPackets[pmt + 14] = 'M'.code.toByte()
    pmtPackets[pmt + 15] = 'V'.code.toByte()
    // ES entry: HEVC (0x24) on PID 0x1011, es_info_length = 0
    pmtPackets[pmt + 16] = 0x24
    pmtPackets[pmt + 17] = 0xF0.toByte()
    pmtPackets[pmt + 18] = 0x11
    pmtPackets[pmt + 19] = 0xF0.toByte()
    pmtPackets[pmt + 20] = 0x00
    // Stuffing after CRC (pmt + 25): fake enhancement PID 0x1015 must be ignored!
    pmtPackets[pmt + 25] = 0x24
    pmtPackets[pmt + 26] = 0xF0.toByte()
    pmtPackets[pmt + 27] = 0x15
    pmtPackets[pmt + 28] = 0xF0.toByte()
    pmtPackets[pmt + 29] = 0x00
    val pmtLayout = M2tsPackets.inspect(pmtPackets, pmtPackets.size)
    verify("M2TS inspect respects PMT section_length", pmtLayout.m2ts && pmtLayout.bluray && !pmtLayout.dualLayerHevc)
    verify("M2TS offsets stay 64-bit for an 80 GiB movie",M2tsPackets.virtualLength(192L*500_000_000)==188L*500_000_000 && M2tsPackets.rawPosition(188L*500_000_000)==192L*500_000_000)
    verify("M2TS virtual length",M2tsPackets.virtualLength(packets.size.toLong())==payload.size.toLong())
    verify("ordinary TS is not normalized",!M2tsPackets.inspect(ByteArray(192*3),192*3).m2ts)
    println("PASS: $checks host checks (geometry, matrix preferences, Matroska chapters, M2TS packets/seeks)")
}
