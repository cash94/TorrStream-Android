package my.torrstream.app.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor

/**
 * Разборщики MKV, понимающие дорожки, сжатые zlib (MatroskaZlibTracks), — обычный и с ASS. Тело
 * одинаковое, но родители разные. На Kotlin, потому что AssMatroskaExtractor не объявляет
 * исключений, и переопределить его на Java с IOException нельзя.
 */
@OptIn(UnstableApi::class)
open class ZlibMatroskaExtractor(parsers: SubtitleParser.Factory) : MatroskaExtractor(parsers, 0) {
    private val zlib = MatroskaZlibTracks()

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        zlib.onStartMaster(id)
        super.startMasterElement(id, contentPosition, contentSize)
    }

    override fun integerElement(id: Int, value: Long) {
        if (id == MatroskaZlibTracks.ID_CONTENT_COMPRESSION_ALGORITHM && zlib.onAlgorithm(value)) return
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        if (id == MatroskaZlibTracks.ID_TRACK_ENTRY) zlib.onEndTrackEntry(getCurrentTrack(id).number)
        super.endMasterElement(id)
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        val block = zlib.inflateBlock(id, contentSize, input)
        if (block == null) super.binaryElement(id, contentSize, input)
        else super.binaryElement(id, block.size, MatroskaZlibTracks.asInput(block))
    }
}

@OptIn(UnstableApi::class)
open class ZlibAssMatroskaExtractor(
    parsers: SubtitleParser.Factory,
    handler: AssHandler,
) : AssMatroskaExtractor(parsers, handler, 0) {
    private val zlib = MatroskaZlibTracks()

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        zlib.onStartMaster(id)
        super.startMasterElement(id, contentPosition, contentSize)
    }

    override fun integerElement(id: Int, value: Long) {
        if (id == MatroskaZlibTracks.ID_CONTENT_COMPRESSION_ALGORITHM && zlib.onAlgorithm(value)) return
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        if (id == MatroskaZlibTracks.ID_TRACK_ENTRY) zlib.onEndTrackEntry(getCurrentTrack(id).number)
        super.endMasterElement(id)
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        val block = zlib.inflateBlock(id, contentSize, input)
        if (block == null) super.binaryElement(id, contentSize, input)
        else super.binaryElement(id, block.size, MatroskaZlibTracks.asInput(block))
    }
}
