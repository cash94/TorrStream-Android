package my.torrstream.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.ParserException
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingSeekMap
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor

/**
 * Blu-ray и AVCHD (.m2ts, .mts): MPEG-TS с пакетами по 192 байта.
 *
 * На диске перед каждым пакетом TS (188 байт, первый — 0x47) стоят ещё 4 байта с временем
 * прибытия. TsExtractor из Media3 знает только 188 и такой файл не узнаёт, поэтому каждый
 * BDMV уходил в libVLC: в 1.1.42 это 74 отчёта из 277 (37 файлов с 20 устройств).
 *
 * Здесь лишние 4 байта вырезаются на лету, и дальше файл читает тот же TsExtractor — он видит
 * обычный TS. Позиции он считает «по вырезанному», поэтому переходы и карта перемотки
 * переводятся туда и обратно ([toFile], [toPayload]). Дорожки Blu-ray — [HdmvPayloadReaders].
 */
@OptIn(UnstableApi::class)
class M2tsExtractor(
    subtitleParserFactory: SubtitleParser.Factory,
    timestampSearchBytes: Int = TIMESTAMP_SEARCH_BYTES,
) : Extractor {

    private val ts = TsExtractor(
        TsExtractor.MODE_SINGLE_PMT,
        /* extractorFlags= */ 0,
        subtitleParserFactory,
        TimestampAdjuster(0),
        HdmvPayloadReaders(),
        timestampSearchBytes,
    )
    private val scratch = ByteArray(SCRATCH_PACKETS * FILE_PACKET)
    private val tsSeek = PositionHolder()

    /** Настоящий ввод — на время одного [read]. */
    private var source: ExtractorInput? = null

    /** Ввод, который видит TsExtractor; живёт между вызовами — в нём подсмотренные вперёд байты. */
    private var inner: DefaultExtractorInput? = null

    private var lengthKnown = false

    /** Где остановился настоящий ввод: оказался не там — [inner] устарел. */
    private var expectedPosition = C.INDEX_UNSET.toLong()

    /** После сбоя чтения — откуда перечитать (место в файле), см. [read]. */
    private var resumeAt = C.INDEX_UNSET.toLong()

    override fun sniff(input: ExtractorInput): Boolean {
        val head = ByteArray(SNIFF_PACKETS * FILE_PACKET)
        if (!input.peekFully(head, 0, head.size, /* allowEndOfInput= */ true)) return false
        return (0 until SNIFF_PACKETS).all { head[it * FILE_PACKET + EXTRA_HEADER] == SYNC_BYTE }
    }

    override fun init(output: ExtractorOutput) {
        ts.init(object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) {
                // Длительность не нашлась — перемотки не было бы вовсе; в libVLC она есть
                if (!seekMap.isSeekable && lengthKnown) {
                    throw ParserException.createForUnsupportedContainerFeature("m2ts without duration")
                }
                output.seekMap(FileSeekMap(seekMap))
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (resumeAt != C.INDEX_UNSET.toLong()) {
            val at = resumeAt
            resumeAt = C.INDEX_UNSET.toLong()
            if (input.position != at) {
                seekPosition.position = at
                return Extractor.RESULT_SEEK
            }
        }
        source = input
        lengthKnown = input.length != C.LENGTH_UNSET.toLong()
        val tsInput = inner?.takeIf { input.position == expectedPosition }
            ?: DefaultExtractorInput(payloadReader, toPayload(input.position), payloadLength(input.length))
                .also { inner = it }
        val result = try {
            ts.read(tsInput, tsSeek)
        } catch (e: Exception) {
            // Чтение оборвалось на полпути: настоящий ввод мог уйти вперёд того, что TsExtractor
            // успел получить. Загрузчик продолжит с места ввода — вернёмся туда, где TsExtractor
            resumeAt = toFile(tsInput.position)
            inner = null
            throw e
        } finally {
            expectedPosition = input.position
            source = null
        }
        if (result == Extractor.RESULT_SEEK) {
            seekPosition.position = toFile(tsSeek.position)
            inner = null
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        inner = null
        resumeAt = C.INDEX_UNSET.toLong()
        ts.seek(toPayload(position), timeUs)
    }

    override fun release() = ts.release()

    /** Читает файл кусками по много пакетов и оставляет от каждого 188 байт TS. */
    private val payloadReader = DataReader { target, offset, length ->
        val input = checkNotNull(source)
        var copied = 0
        while (copied == 0) {
            val inPacket = (input.position % FILE_PACKET).toInt()
            val toRead = when {
                length == 0 -> return@DataReader 0
                // Посреди пакета — дочитать его; заголовок (первые 4 байта) в счёт не идёт
                inPacket != 0 || length < PAYLOAD -> {
                    val header = maxOf(0, EXTRA_HEADER - inPacket)
                    header + minOf(length, FILE_PACKET - inPacket - header)
                }
                else -> minOf(length / PAYLOAD, SCRATCH_PACKETS) * FILE_PACKET
            }
            val n = input.read(scratch, 0, toRead)
            if (n == C.RESULT_END_OF_INPUT) return@DataReader C.RESULT_END_OF_INPUT
            var at = 0
            while (at < n) {
                val place = (inPacket + at) % FILE_PACKET
                if (place < EXTRA_HEADER) {
                    at += EXTRA_HEADER - place
                    continue
                }
                val part = minOf(FILE_PACKET - place, n - at)
                System.arraycopy(scratch, at, target, offset + copied, part)
                copied += part
                at += part
            }
        }
        copied
    }

    private class FileSeekMap(seekMap: SeekMap) : ForwardingSeekMap(seekMap) {
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val points = super.getSeekPoints(timeUs)
            return SeekMap.SeekPoints(points.first.inFile(), points.second.inFile())
        }

        private fun SeekPoint.inFile() = SeekPoint(timeUs, toFile(position))
    }

    companion object {
        private const val EXTRA_HEADER = 4
        private const val PAYLOAD = TsExtractor.TS_PACKET_SIZE
        private const val FILE_PACKET = EXTRA_HEADER + PAYLOAD
        private const val SYNC_BYTE = TsExtractor.TS_SYNC_BYTE.toByte()
        private const val SNIFF_PACKETS = 5
        private const val SCRATCH_PACKETS = 64

        /**
         * Сколько байт подряд искать метку времени (PCR) — в конце файла и на каждом шаге
         * перехода. На диске она бывает раз в 100 мс: при 100 Мбит/с это 1,2 МБ. Штатных 112 КБ
         * не хватает уже на 9 Мбит/с — длительность выходила 00:00, переход бросал в начало.
         */
        private const val TIMESTAMP_SEARCH_BYTES = 8_000 * PAYLOAD

        /** Место в файле → место в потоке TS без лишних байтов. */
        fun toPayload(file: Long): Long =
            file / FILE_PACKET * PAYLOAD + maxOf(0L, file % FILE_PACKET - EXTRA_HEADER)

        /** Место в потоке TS → место в файле; начало пакета — вместе с его лишними байтами. */
        fun toFile(payload: Long): Long {
            val rest = payload % PAYLOAD
            return payload / PAYLOAD * FILE_PACKET + if (rest == 0L) 0L else rest + EXTRA_HEADER
        }

        private fun payloadLength(file: Long): Long =
            if (file == C.LENGTH_UNSET.toLong()) file else file / FILE_PACKET * PAYLOAD
    }
}
