package my.torrstream.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * Blu-ray .m2ts — 74 отчёта 1.1.42. Образец bluray-sample.m2ts (ffmpeg, mpegts_m2ts_mode): 4 с,
 * H.264 160×120 с ключевым кадром раз в секунду + AC-3 + DTS + LPCM + PGS, пакеты по 192 байта.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class M2tsExtractorTest {

    private val sample: ByteArray = InstrumentationRegistry.getInstrumentation().context.assets
        .open("bluray-sample.m2ts").use { it.readBytes() }

    /** Сами разборщики Media3 такой файл не узнают — иначе M2tsExtractor не нужен. */
    @Test
    fun stockExtractorsDoNotRecognizeIt() {
        for (extractor in DefaultExtractorsFactory().createExtractors()) {
            val recognized = try {
                extractor.sniff(input(sample, 0))
            } catch (e: EOFException) {
                false
            }
            assertFalse("$extractor", recognized)
        }
        assertTrue(extractor().sniff(input(sample, 0)))
        // Обычный TS — не его
        assertFalse(extractor().sniff(input(withoutExtraHeaders(sample), 0)))
    }

    @Test
    fun allTracksOfTheDisc() {
        val r = extract(sample)
        assertEquals(96, r.single(MimeTypes.VIDEO_H264).samples.size)
        val ac3 = r.single(MimeTypes.AUDIO_AC3)
        assertTrue("AC-3 frames: ${ac3.samples.size}", ac3.samples.size in 124..127)
        val dts = r.single(MimeTypes.AUDIO_DTS)
        assertTrue("DTS frames: ${dts.samples.size}", dts.samples.size in 370..377)
        assertTrue(dts.samples.all { it.data[0] == 0x7F.toByte() && it.data[1] == 0xFE.toByte() })
        val pcm = r.single(MimeTypes.AUDIO_RAW)
        assertEquals(2, pcm.format!!.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, pcm.format!!.pcmEncoding)
        val pcmBytes = pcm.samples.sumOf { it.data.size }
        assertTrue("PCM bytes: $pcmBytes", pcmBytes in 4 * 190_000..4 * 192_000)
        // Синус 440 Гц, а не шум: соседние отсчёты близки (перепутанный порядок байт — нет)
        val s = pcm.samples[20].data
        val levels = (0 until s.size / 4).map { (s[it * 4].toInt() and 0xFF) or (s[it * 4 + 1].toInt() shl 8) }
        assertTrue(levels.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < 1_000 })
        assertTrue(r.tracks.any { it.type == C.TRACK_TYPE_TEXT })
    }

    @Test
    fun durationAndSeeking() {
        val r = extract(sample)
        val map = r.seekMap!!
        assertTrue(map.isSeekable)
        assertTrue("duration ${map.durationUs}", map.durationUs in 3_700_000..4_300_000)
        assertTrue(map.getSeekPoints(2_500_000).first.position in 1L until sample.size)

        // Переход — туда же, куда у штатного TsExtractor в том же потоке без лишних байтов
        for (timeUs in longArrayOf(700_000, 1_500_000, 2_500_000)) {
            val seeked = extract(
                sample, seekToUs = timeUs,
                extractor = M2tsExtractor(DefaultSubtitleParserFactory(), TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES),
            ).single(MimeTypes.VIDEO_H264).samples
            val stock = extract(
                withoutExtraHeaders(sample), seekToUs = timeUs,
                extractor = TsExtractor(0, DefaultSubtitleParserFactory()),
            ).single(MimeTypes.VIDEO_H264).samples
            assertTrue(stock.isNotEmpty() && stock.size < 96)
            assertEquals(stock.map { it.timeUs to it.keyFrame }, seeked.map { it.timeUs to it.keyFrame })
            stock.zip(seeked).forEach { (x, y) -> assertArrayEquals(x.data, y.data) }
        }
    }

    /** Битрейт диска высокий, метки времени (PCR) редкие: последняя — за 1000 пакетов до конца. */
    @Test
    fun sparseTimestampsKeepSeeking() {
        val data = withoutTimestamps { it >= sample.size / 192 - 1_000 }
        val map = extract(data).seekMap!!
        assertTrue(map.isSeekable)
        assertTrue("duration ${map.durationUs}", map.durationUs > 2_000_000)
    }

    /** Длительности не узнать — не играть без перемотки, а отдать файл libVLC. */
    @Test
    fun withoutDurationIsUnsupported() {
        val data = withoutTimestamps { true }
        try {
            extract(data)
            fail("no error")
        } catch (e: ParserException) {
            assertFalse(e.contentIsMalformed)
        }
    }

    private fun withoutTimestamps(where: (Int) -> Boolean) = sample.copyOf().also { data ->
        for (p in 0 until data.size / 192) {
            val ts = p * 192 + 4
            val adaptation = data[ts + 3].toInt() and 0x20 != 0 && data[ts + 4] > 0
            if (adaptation && where(p)) data[ts + 5] = (data[ts + 5].toInt() and 0x10.inv()).toByte()
        }
    }

    /** Сеть рвётся посреди пакетов: после повтора ни байта не потеряно и не задвоено. */
    @Test
    fun brokenConnectionsLoseNothing() {
        val whole = extract(sample)
        // Больше 113 КБ: столько TsExtractor подсматривает разом, чтобы узнать длительность
        val broken = extract(
            sample, failEvery = 150_007,
            extractor = SeekGuardExtractor(
                M2tsExtractor(DefaultSubtitleParserFactory(), TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES),
            ),
        )
        assertEquals(whole.tracks.size, broken.tracks.size)
        for ((a, b) in whole.tracks.zip(broken.tracks)) {
            assertEquals(a.format?.sampleMimeType, b.format?.sampleMimeType)
            assertEquals("${a.format?.sampleMimeType}", a.samples.size, b.samples.size)
            for ((x, y) in a.samples.zip(b.samples)) {
                assertEquals(x.timeUs, y.timeUs)
                assertArrayEquals(x.data, y.data)
            }
        }
    }

    /** VC-1 в TS не разбираем: видео объявлено неподдерживаемым — плеер уходит в libVLC. */
    @Test
    fun vc1DiscDeclaresUnsupportedVideo() {
        val data = sample.copyOf()
        // Тип потока H.264 (1B) с PID 0x1011 в каждой PMT → VC-1 (EA); CRC PMT Media3 сверяет
        var patched = 0
        for (p in 0 until data.size / 192) {
            val ts = p * 192 + 4
            val pid = (data[ts + 1].toInt() and 0x1F shl 8) or (data[ts + 2].toInt() and 0xFF)
            if (pid != 0x100) continue
            val section = ts + 5 + (data[ts + 4].toInt() and 0xFF)
            val length = 3 + ((data[section + 1].toInt() and 0x0F shl 8) or (data[section + 2].toInt() and 0xFF))
            for (i in section until section + length - 4) {
                if (data[i] == 0x1B.toByte() && data[i + 1] == 0xF0.toByte() && data[i + 2] == 0x11.toByte()) {
                    data[i] = 0xEA.toByte()
                    patched++
                }
            }
            val crc = androidx.media3.common.util.Util.crc32(data, section, section + length - 4, -1)
            for (k in 0..3) data[section + length - 4 + k] = (crc ushr (24 - 8 * k)).toByte()
        }
        assertTrue("PMT found", patched > 0)
        val video = extract(data).tracks.single { it.type == C.TRACK_TYPE_VIDEO }
        assertEquals("video/x-hdmv-vc1", video.format!!.sampleMimeType)
    }

    @Test
    fun positionsMapBothWays() {
        for (packet in 0L..3L) {
            assertEquals(packet * 188, M2tsExtractor.toPayload(packet * 192))
            assertEquals(packet * 192, M2tsExtractor.toFile(packet * 188))
        }
        for (payload in 1L..1000L) assertEquals(payload, M2tsExtractor.toPayload(M2tsExtractor.toFile(payload)))
    }

    // region разбор

    private fun extractor(): Extractor = SeekGuardExtractor(M2tsExtractor(DefaultSubtitleParserFactory()))

    private fun withoutExtraHeaders(data: ByteArray) =
        ByteArray(data.size / 192 * 188) { data[it / 188 * 192 + 4 + it % 188] }

    private fun input(data: ByteArray, position: Long, failAfter: Int = Int.MAX_VALUE) =
        DefaultExtractorInput(Reader(data, position.toInt(), failAfter), position, data.size.toLong())

    private class Result(val tracks: List<Track>, val seekMap: SeekMap?) {
        fun single(mime: String) = tracks.single { it.format?.sampleMimeType == mime }
    }

    /** Как ProgressiveMediaPeriod: RESULT_SEEK — новый поток с позиции, сбой — с места ввода. */
    private fun extract(
        data: ByteArray,
        seekToUs: Long = C.TIME_UNSET,
        failEvery: Int = Int.MAX_VALUE,
        extractor: Extractor = extractor(),
    ): Result {
        val output = Output()
        extractor.init(output)
        val holder = PositionHolder()
        var input = input(data, 0, failEvery)
        var seekPending = seekToUs != C.TIME_UNSET
        var steps = 0
        while (true) {
            if (seekPending && output.seekMap != null) {
                seekPending = false
                val point = output.seekMap!!.getSeekPoints(seekToUs).first
                output.tracks.forEach { it.reset() }
                extractor.seek(point.position, seekToUs)
                input = input(data, point.position, failEvery)
            }
            try {
                when (extractor.read(input, holder)) {
                    Extractor.RESULT_END_OF_INPUT -> return Result(output.tracks, output.seekMap)
                    Extractor.RESULT_SEEK -> input = input(data, holder.position, failEvery)
                }
            } catch (e: IOException) {
                if (e.message != BROKEN) throw e
                input = input(data, input.position, failEvery)
            }
            if (++steps > 1_000_000) fail("extractor does not finish")
        }
    }

    private class Reader(private val data: ByteArray, private var position: Int, private var failAfter: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= data.size) return C.RESULT_END_OF_INPUT
            if (failAfter <= 0) throw IOException(BROKEN)
            val n = minOf(length, data.size - position, minOf(1000, failAfter))
            System.arraycopy(data, position, buffer, offset, n)
            position += n
            failAfter -= n
            return n
        }
    }

    private class Output : ExtractorOutput {
        val tracks = mutableListOf<Track>()
        var seekMap: SeekMap? = null
        override fun track(id: Int, type: Int): TrackOutput =
            tracks.firstOrNull { it.id == id } ?: Track(id, type).also { tracks += it }
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {
            this.seekMap = seekMap
        }
    }

    private class Sample(val data: ByteArray, val timeUs: Long, val keyFrame: Boolean)

    private class Track(val id: Int, val type: Int) : TrackOutput {
        var format: Format? = null
        val samples = mutableListOf<Sample>()
        private val pending = ByteArrayOutputStream()

        fun reset() {
            samples.clear()
            pending.reset()
        }

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            error("TsExtractor writes from memory")

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            pending.write(data.data, data.position, length)
            data.skipBytes(length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            assertNotNull("sample before format", format)
            val bytes = pending.toByteArray()
            val end = bytes.size - offset
            samples += Sample(bytes.copyOfRange(end - size, end), timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0)
            pending.reset()
            pending.write(bytes, end, offset)
        }
    }

    // endregion

    private companion object {
        const val BROKEN = "broken connection"
    }
}
