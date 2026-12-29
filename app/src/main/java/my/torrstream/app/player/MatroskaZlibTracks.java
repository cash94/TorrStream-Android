package my.torrstream.app.player;

import android.util.SparseBooleanArray;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.ExtractorInput;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Дорожки MKV, сжатые zlib (ContentCompAlgo 0) — так старые mkvmerge по умолчанию пишут субтитры.
 *
 * MatroskaExtractor знает только «срезанный заголовок» (algo 3) и на zlib бросает весь файл
 * («ContentCompAlgo 0 not supported» — 11 отчётов 1.1.49–1.1.52): фильм уходил в libVLC, без Dolby
 * Vision и прямого вывода звука, хотя картинка и звук в нём обычные. Здесь блок такой дорожки
 * распаковывается целиком и отдаётся разборщику уже несжатым.
 *
 * Зовут подклассы MatroskaExtractor (Dv7Converter.Matroska / AssMatroska) из своих переопределений.
 */
@OptIn(markerClass = UnstableApi.class)
final class MatroskaZlibTracks {

    static final int ID_TRACK_ENTRY = 0xAE;
    static final int ID_CONTENT_COMPRESSION = 0x5034;
    static final int ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254;
    private static final int ID_SIMPLE_BLOCK = 0xA3;
    private static final int ID_BLOCK = 0xA1;
    private static final int ALGORITHM_ZLIB = 0;
    /** Относительное время (2 байта) и флаги (1) — после номера дорожки. */
    private static final int BLOCK_HEADER_BYTES = 3;
    private static final int LACING_MASK = 0x06;
    /** Кадр больше этого — не кадр, а порча. */
    private static final int MAX_INFLATED_BYTES = 64 * 1024 * 1024;

    private final SparseBooleanArray compressed = new SparseBooleanArray();
    private boolean currentTrack;

    void onStartMaster(int id) {
        if (id == ID_TRACK_ENTRY) currentTrack = false;
        // Алгоритм можно не указывать: по умолчанию это и есть zlib
        else if (id == ID_CONTENT_COMPRESSION) currentTrack = true;
    }

    /** @return true — алгоритм наш, родителю его не показывать. */
    boolean onAlgorithm(long value) {
        currentTrack = value == ALGORITHM_ZLIB;
        return currentTrack;
    }

    void onEndTrackEntry(int trackNumber) {
        compressed.put(trackNumber, currentTrack);
        currentTrack = false;
    }

    boolean isEmpty() {
        return compressed.indexOfValue(true) < 0;
    }

    /** @return блок с распакованным кадром; null — блок не сжат, вход не тронут. */
    @Nullable
    byte[] inflateBlock(int id, int contentSize, ExtractorInput input) throws IOException {
        if ((id != ID_SIMPLE_BLOCK && id != ID_BLOCK) || isEmpty() || contentSize <= 0) return null;
        final byte[] number = new byte[Math.min(4, contentSize)];
        input.resetPeekPosition();
        input.peekFully(number, 0, number.length);
        input.resetPeekPosition();
        final int numberLength = Integer.numberOfLeadingZeros(number[0] & 0xFF) - 24 + 1;
        if (numberLength > number.length) return null;
        int track = (number[0] & 0xFF) & (0xFF >> numberLength);
        for (int i = 1; i < numberLength; i++) track = (track << 8) | (number[i] & 0xFF);
        final int header = numberLength + BLOCK_HEADER_BYTES;
        if (!compressed.get(track) || contentSize <= header) return null;

        final byte[] block = new byte[contentSize];
        input.readFully(block, 0, contentSize);
        if ((block[header - 1] & LACING_MASK) != 0) {
            throw ParserException.createForMalformedContainer("Lacing in a zlib track not supported", null);
        }
        return inflate(block, header);
    }

    static ExtractorInput asInput(byte[] data) {
        return new DefaultExtractorInput(new DataReader() {
            private int position;

            @Override
            public int read(byte[] buffer, int offset, int length) {
                if (length == 0) return 0;
                if (position == data.length) return C.RESULT_END_OF_INPUT;
                final int count = Math.min(length, data.length - position);
                System.arraycopy(data, position, buffer, offset, count);
                position += count;
                return count;
            }
        }, 0, data.length);
    }

    /** Начало блока как есть, дальше — распакованный кадр. Испорченный кадр — сколько распаковалось. */
    private static byte[] inflate(byte[] block, int header) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(block.length * 3);
        out.write(block, 0, header);
        final Inflater inflater = new Inflater();
        try {
            inflater.setInput(block, header, block.length - header);
            final byte[] buffer = new byte[16 * 1024];
            while (!inflater.finished() && out.size() < MAX_INFLATED_BYTES) {
                final int count = inflater.inflate(buffer);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
                out.write(buffer, 0, count);
            }
        } catch (DataFormatException ignored) {
            // Порча одного кадра — не повод обрывать фильм
        } finally {
            inflater.end();
        }
        return out.toByteArray();
    }
}
