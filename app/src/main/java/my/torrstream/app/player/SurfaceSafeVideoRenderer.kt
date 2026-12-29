package my.torrstream.app.player

import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

/**
 * Декодер не принял новую поверхность на ходу — открыть его заново на ней, а не ронять плеер.
 *
 * Декодеры Amlogic («OMX.amlogic.*.awesome», 9 отчётов 1.1.49–1.1.52) на MediaCodec.setOutputSurface
 * отвечают IllegalArgumentException, и плеер пересобирался целиком. У Media3 для этого есть список
 * устройств без смены поверхности, но приставок в нём нет, а перечислить их нельзя — смотрим на сам отказ.
 */
@OptIn(UnstableApi::class)
class SurfaceSafeVideoRenderer(builder: Builder) : MediaCodecVideoRenderer(builder) {

    override fun setOutputSurfaceV23(codec: MediaCodecAdapter, surface: Surface) {
        try {
            super.setOutputSurfaceV23(codec, surface)
        } catch (e: IllegalArgumentException) {
            reopenOn(e)
        } catch (e: IllegalStateException) {
            reopenOn(e)
        }
    }

    private fun reopenOn(e: RuntimeException) {
        Log.w("SurfaceSafeRenderer", "Decoder rejected the new surface, reopening it: $e")
        releaseCodec()
        // Поверхность рендерер уже запомнил — новый декодер откроется сразу на ней
        maybeInitCodecOrBypass()
    }
}
