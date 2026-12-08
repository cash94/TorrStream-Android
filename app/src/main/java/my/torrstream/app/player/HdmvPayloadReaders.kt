package my.torrstream.app.player

import android.util.Log
import android.util.SparseArray
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * Дорожки Blu-ray (HDMV) для [M2tsExtractor]: номера типов у диска свои, и часть их в обычном
 * TS значит другое (0x80 — не видео MPEG-2, а LPCM; 0x86 — не метки рекламы, а DTS-HD MA).
 *
 * - DTS-HD MA/HRA — ядро DTS, TrueHD — ядро AC-3 из того же потока: их берёт любой выход, и
 *   они есть на каждом диске. Дорожка без ядра объявляется неподдерживаемой — есть другие,
 *   играем их, нет — плеер уйдёт в libVLC сам.
 * - VC-1 в TS Media3 не разбирает: видео объявляется неподдерживаемым → libVLC, как и раньше.
 * - Второе видео (слой Dolby Vision, «картинка в картинке»), вторичный звук, меню — мимо:
 *   плеер ждёт формат каждой объявленной дорожки, а эти могут начаться через час.
 */
@OptIn(UnstableApi::class)
class HdmvPayloadReaders : TsPayloadReader.Factory {

    // На диске ключевой кадр — часто не IDR, а I-кадр открытой группы: без флага не перемотать
    private val base = DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
    private var hasVideo = false

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = base.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
        when (streamType) {
            MPEG1_VIDEO, TsExtractor.TS_STREAM_TYPE_H262, TsExtractor.TS_STREAM_TYPE_H264, TsExtractor.TS_STREAM_TYPE_H265 ->
                firstVideo { base.createPayloadReader(if (streamType == MPEG1_VIDEO) TsExtractor.TS_STREAM_TYPE_H262 else streamType, esInfo) }
            VC1_VIDEO -> firstVideo { PesReader(UnsupportedVideoReader("video/x-hdmv-vc1")) }
            LPCM -> PesReader(LpcmReader(esInfo.language))
            DTS, DTS_HD_HRA, DTS_HD_MA -> PesReader(DtsCoreReader(esInfo.language))
            TRUE_HD -> PesReader(TrueHdCoreReader(esInfo.language))
            E_AC3 -> base.createPayloadReader(TsExtractor.TS_STREAM_TYPE_E_AC3, esInfo)
            PGS -> PesReader(PgsReader(esInfo.language))
            MVC_VIDEO, MENU, TEXT_SUBTITLES, SECONDARY_E_AC3, SECONDARY_DTS -> null
            else -> base.createPayloadReader(streamType, esInfo)
        }

    private inline fun firstVideo(create: () -> TsPayloadReader?): TsPayloadReader? {
        if (hasVideo) return null
        hasVideo = true
        return create()
    }

    private companion object {
        const val MPEG1_VIDEO = 0x01
        const val MVC_VIDEO = 0x20
        const val LPCM = 0x80
        const val DTS = 0x82
        const val TRUE_HD = 0x83
        const val E_AC3 = 0x84
        const val DTS_HD_HRA = 0x85
        const val DTS_HD_MA = 0x86
        const val PGS = 0x90
        const val MENU = 0x91
        const val TEXT_SUBTITLES = 0x92
        const val SECONDARY_E_AC3 = 0xA1
        const val SECONDARY_DTS = 0xA2
        const val VC1_VIDEO = 0xEA
    }
}

/** Дорожка, которую не возьмёт ни один декодер: формат объявлен, данных нет. */
@OptIn(UnstableApi::class)
private class UnsupportedVideoReader(private val mime: String) : ElementaryStreamReader {
    override fun seek() = Unit

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_VIDEO).format(
            Format.Builder().setId(idGenerator.formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(mime).build(),
        )
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) = Unit
    override fun consume(data: ParsableByteArray) = data.skipBytes(data.bytesLeft())
}

/** Собирает пакет PES целиком: на диске звук и субтитры режутся по пакетам ровно. */
@OptIn(UnstableApi::class)
private abstract class PacketReader(
    protected val language: String?,
    private val trackType: Int,
) : ElementaryStreamReader {

    protected lateinit var output: TrackOutput
    protected var formatId: String? = null
    private val packet = ParsableByteArray(8 * 1024)
    private var size = 0
    private var timeUs = C.TIME_UNSET

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        formatId = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, trackType)
    }

    override fun seek() {
        size = 0
        timeUs = C.TIME_UNSET
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        size = 0
        timeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        val n = data.bytesLeft()
        // Пакет PES — до 64 КБ; больше бывает только у испорченного потока
        if (size + n > MAX_PACKET) return data.skipBytes(n)
        packet.ensureCapacity(size + n)
        data.readBytes(packet.data, size, n)
        size += n
    }

    override fun packetFinished() {
        val length = size
        size = 0
        if (length == 0 || timeUs == C.TIME_UNSET) return
        try {
            onPacket(packet.data, length, timeUs)
        } catch (e: RuntimeException) {
            // Испорченный пакет: Ac3Util и DtsUtil на мусоре выходят за край массива
            Log.w("HdmvReaders", "Damaged packet: $e")
        }
    }

    abstract fun onPacket(data: ByteArray, length: Int, timeUs: Long)

    protected fun sample(data: ByteArray, offset: Int, length: Int, timeUs: Long) {
        output.sampleData(ParsableByteArray(data, offset + length).apply { position = offset }, length)
        output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, length, 0, null)
    }

    protected fun format(mime: String): Format.Builder = Format.Builder()
        .setId(formatId)
        .setContainerMimeType(MimeTypes.VIDEO_MP2T)
        .setSampleMimeType(mime)
        .setLanguage(language)

    private companion object {
        const val MAX_PACKET = 256 * 1024
    }
}

/** Звук кадрами с заголовком: формат — по первому кадру; кадров так и нет — «не поддерживается». */
@OptIn(UnstableApi::class)
private abstract class AudioCoreReader(language: String?) : PacketReader(language, C.TRACK_TYPE_AUDIO) {

    private var current: Format? = null
    private var emptyPackets = 0

    protected fun onFormat(format: Format) {
        val old = current
        if (old != null && old.channelCount == format.channelCount && old.sampleRate == format.sampleRate &&
            old.sampleMimeType == format.sampleMimeType
        ) return
        current = format
        output.format(format)
    }

    /** Пакет без ядра. Плеер ждёт формат от каждой дорожки — не дождался бы вовсе. */
    protected fun onNoCore(mime: String) {
        if (current != null || ++emptyPackets < NO_CORE_PACKETS) return
        onFormat(format(mime).build())
    }

    private companion object {
        const val NO_CORE_PACKETS = 100
    }
}

/** DTS, DTS-HD HRA и MA: ядро DTS в начале пакета, надстройка за ним пропускается. */
@OptIn(UnstableApi::class)
private class DtsCoreReader(language: String?) : AudioCoreReader(language) {

    override fun onPacket(data: ByteArray, length: Int, timeUs: Long) {
        var at = 0
        var time = timeUs
        var found = false
        while (at + HEADER <= length) {
            if (!isSync(data, at)) {
                at++
                continue
            }
            val header = data.copyOfRange(at, at + HEADER)
            val frame = DtsUtil.getDtsFrameSize(header)
            if (frame < HEADER || at + frame > length) break
            val f = DtsUtil.parseDtsFormat(header, formatId, language, 0, MimeTypes.VIDEO_MP2T, null)
            if (f.sampleRate <= 0 || f.channelCount <= 0) break
            onFormat(f)
            sample(data, at, frame, time)
            found = true
            time += C.MICROS_PER_SECOND * DtsUtil.parseDtsAudioSampleCount(header) / f.sampleRate
            at += frame
        }
        if (!found) onNoCore("audio/x-hdmv-dts-without-core")
    }

    private fun isSync(data: ByteArray, at: Int) = data[at] == 0x7F.toByte() && data[at + 1] == 0xFE.toByte() &&
            data[at + 2] == 0x80.toByte() && data[at + 3] == 0x01.toByte()

    private companion object {
        const val HEADER = 18
    }
}

/** TrueHD: на диске в том же потоке отдельными пакетами идёт AC-3 — его и берём. */
@OptIn(UnstableApi::class)
private class TrueHdCoreReader(language: String?) : AudioCoreReader(language) {

    override fun onPacket(data: ByteArray, length: Int, timeUs: Long) {
        var at = 0
        var time = timeUs
        while (at + HEADER <= length && data[at] == 0x0B.toByte() && data[at + 1] == 0x77.toByte()) {
            val info = Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(data.copyOfRange(at, at + HEADER)))
            val mime = info.mimeType
            if (mime == null || info.sampleRate <= 0 || info.frameSize <= 0 || at + info.frameSize > length) break
            onFormat(format(mime).setChannelCount(info.channelCount).setSampleRate(info.sampleRate).build())
            sample(data, at, info.frameSize, time)
            time += C.MICROS_PER_SECOND * info.sampleCount / info.sampleRate
            at += info.frameSize
        }
        if (at == 0) onNoCore("audio/x-hdmv-truehd-without-core")
    }

    private companion object {
        const val HEADER = 128
    }
}

/** LPCM: 4 байта заголовка и отсчёты старшим байтом вперёд, 16/20/24 бита. Отдаём 16 бит. */
@OptIn(UnstableApi::class)
private class LpcmReader(language: String?) : AudioCoreReader(language) {

    override fun onPacket(data: ByteArray, length: Int, timeUs: Long) {
        if (length <= HEADER) return
        val layout = (data[2].toInt() and 0xF0) shr 4
        val channels = CHANNELS.getOrElse(layout) { 0 }
        val rate = when (data[2].toInt() and 0x0F) {
            1 -> 48_000
            4 -> 96_000
            5 -> 192_000
            else -> 0
        }
        val bytes = when ((data[3].toInt() and 0xC0) shr 6) {
            1 -> 2
            2, 3 -> 3
            else -> 0
        }
        if (channels == 0 || rate == 0 || bytes == 0) return onNoCore("audio/x-hdmv-lpcm-unknown")
        onFormat(
            format(MimeTypes.AUDIO_RAW).setChannelCount(channels).setSampleRate(rate)
                .setPcmEncoding(C.ENCODING_PCM_16BIT).build(),
        )
        // Каналов на диске всегда чётное число: у моно и 5.0 последний — пустой
        val stride = (channels + 1) / 2 * 2 * bytes
        val frames = (length - HEADER) / stride
        val order = when (channels) {
            6 -> ORDER_5_1
            8 -> ORDER_7_1
            else -> null
        }
        val pcm = ByteArray(frames * channels * 2)
        for (frame in 0 until frames) for (channel in 0 until channels) {
            val from = HEADER + frame * stride + channel * bytes
            val to = (frame * channels + (order?.get(channel) ?: channel)) * 2
            pcm[to] = data[from + 1]
            pcm[to + 1] = data[from]
        }
        if (frames > 0) sample(pcm, 0, pcm.size, timeUs)
    }

    private companion object {
        const val HEADER = 4

        /** Каналов по коду раскладки; 0 — такой нет. */
        val CHANNELS = intArrayOf(0, 1, 0, 2, 3, 3, 4, 4, 5, 6, 7, 8)

        // Диск: FL FR FC SL SR LFE и FL FR FC SL BL BR SR LFE; Android: FL FR FC LFE BL BR (SL SR)
        val ORDER_5_1 = intArrayOf(0, 1, 2, 4, 5, 3)
        val ORDER_7_1 = intArrayOf(0, 1, 2, 6, 4, 5, 7, 3)
    }
}

/** Субтитры PGS: по сегменту на пакет, показ заканчивается сегментом 0x80 — он и есть сэмпл. */
@OptIn(UnstableApi::class)
private class PgsReader(language: String?) : PacketReader(language, C.TRACK_TYPE_TEXT) {

    private val displaySet = java.io.ByteArrayOutputStream()
    private var startUs = C.TIME_UNSET

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        super.createTracks(extractorOutput, idGenerator)
        // Первый титр может быть через минуты, а формат плееру нужен сразу
        output.format(format(MimeTypes.APPLICATION_PGS).build())
    }

    override fun seek() {
        super.seek()
        displaySet.reset()
    }

    override fun onPacket(data: ByteArray, length: Int, timeUs: Long) {
        val first = data[0].toInt() and 0xFF
        if (first == PRESENTATION || displaySet.size() == 0) {
            displaySet.reset()
            startUs = timeUs
        }
        if (displaySet.size() + length > MAX_SET) return displaySet.reset()
        displaySet.write(data, 0, length)
        var at = 0
        var last = -1
        while (at + 3 <= length) {
            last = data[at].toInt() and 0xFF
            at += 3 + ((data[at + 1].toInt() and 0xFF) shl 8 or (data[at + 2].toInt() and 0xFF))
        }
        if (last != END) return
        val set = displaySet.toByteArray()
        displaySet.reset()
        sample(set, 0, set.size, startUs)
    }

    private companion object {
        const val PRESENTATION = 0x16
        const val END = 0x80
        const val MAX_SET = 4 * 1024 * 1024
    }
}
