package my.torrstream.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Целые файлы, на которых спотыкается сам Media3 1.11.1 (отчёты 1.1.49–1.1.52). Сначала — что
 * штатный разборщик падает, иначе тест ничего не доказывает, потом — что наш доходит до конца.
 *
 * - zlib-tracks.mkv: H.264 как есть, AAC с ContentCompAlgo 0, SRT со сжатием без указанного алгоритма;
 * - empty-nal-avc.mp4, empty-nal-hevc.mp4: перед NAL каждого кадра — пустой (длина 0).
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class BrokenByMedia3Test {

    @Test
    fun zlibTracks() {
        val data = asset("zlib-tracks.mkv")
        assertStockFails { extract(data, MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, 0)) }

        val tracks = extract(data, Dv7Converter.Matroska(SubtitleParser.Factory.UNSUPPORTED))
        assertEquals(48, tracks.single { it.type == C.TRACK_TYPE_VIDEO }.samples.size)
        val audio = tracks.single { it.format?.sampleMimeType == MimeTypes.AUDIO_AAC }
        assertEquals(189, audio.samples.size)
        val text = tracks.single { it.format?.sampleMimeType == MimeTypes.APPLICATION_SUBRIP }
        assertEquals(2, text.samples.size)
        assertTrue(String(text.samples[0]).trim().endsWith("Первая реплика"))
        assertTrue(String(text.samples[1]).trim().endsWith("Вторая реплика, она подлиннее первой"))
    }

    @Test
    fun emptyNalUnitsAvc() = emptyNalUnits("empty-nal-avc.mp4")

    @Test
    fun emptyNalUnitsHevc() = emptyNalUnits("empty-nal-hevc.mp4")

    private fun emptyNalUnits(name: String) {
        val data = asset(name)
        assertStockFails { extract(data, mp4(DefaultExtractorsFactory())) }
        val video = extract(data, mp4(AssSubtitles.baseExtractorsFactory())).single()
        assertEquals(48, video.samples.size)
        // Каждый кадр — цепочка NAL с кодом начала; пустой остался пустым
        assertTrue(video.samples.all { it.copyOf(4).contentEquals(byteArrayOf(0, 0, 0, 1)) })
    }

    private fun mp4(factory: DefaultExtractorsFactory): Extractor =
        factory.createExtractors().single { it.underlyingImplementation is Mp4Extractor }

    private fun assertStockFails(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            return
        }
        fail("stock extractor plays it")
    }

    private fun asset(name: String) =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    private fun extract(data: ByteArray, extractor: Extractor): List<Track> {
        val output = Output()
        extractor.init(output)
        val holder = PositionHolder()
        fun input(at: Long) = DefaultExtractorInput(Reader(data, at.toInt()), at, data.size.toLong())
        var input = input(0)
        repeat(100_000) {
            when (extractor.read(input, holder)) {
                Extractor.RESULT_END_OF_INPUT -> return output.tracks
                Extractor.RESULT_SEEK -> input = input(holder.position)
            }
        }
        throw AssertionError("extractor does not finish")
    }

    private class Reader(private val data: ByteArray, private var position: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (length < 0) throw IOException("length=$length")
            if (position >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - position, 1000)
            System.arraycopy(data, position, buffer, offset, n)
            position += n
            return n
        }
    }

    private class Output : ExtractorOutput {
        val tracks = mutableListOf<Track>()
        override fun track(id: Int, type: Int): TrackOutput =
            tracks.firstOrNull { it.id == id } ?: Track(id, type).also { tracks += it }
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
    }

    private class Track(val id: Int, val type: Int) : TrackOutput {
        var format: Format? = null
        val samples = mutableListOf<ByteArray>()
        private val pending = ByteArrayOutputStream()

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            val n = input.read(buffer, 0, length)
            if (n > 0) pending.write(buffer, 0, n)
            return n
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            pending.write(data.data, data.position, length)
            data.skipBytes(length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            assertNotNull("sample before format", format)
            val bytes = pending.toByteArray()
            val end = bytes.size - offset
            samples += bytes.copyOfRange(end - size, end)
            pending.reset()
            pending.write(bytes, end, offset)
        }
    }
}
