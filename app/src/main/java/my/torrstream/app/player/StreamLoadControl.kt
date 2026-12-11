package my.torrstream.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * Буфер заданного размера, который не запирает сам себя.
 *
 * Предел памяти (по умолчанию 50 МБ) считается по всем дорожкам файла, а «сколько секунд впереди»
 * — по самой отстающей. У UHD-ремукса с восемью дорожками или плохо перемешанного TS 50 МБ набираются
 * раньше, чем приходит полсекунды звука: грузить больше нельзя, играть нечего, и через 4 с Media3
 * сдаётся («stuck buffering and not loading», 7 отчётов 1.1.42), а плеер принимал это за сбой
 * декодера. Пока играть нечего, даём набрать ещё — до [EXTRA_BYTES] сверх предела и пока в куче есть
 * место.
 *
 * Старт и перемотка — с первой секунды загруженного, а не с 2,5 с, как по умолчанию: данные из
 * упреждающего буфера приходят со скоростью памяти, а с сервера лишние полторы секунды ожидания на
 * каждой перемотке заметны. После остановки на подгрузку ждём, как и раньше, 5 с — иначе на
 * медленной раздаче показ дёргается короткими остановками.
 */
@OptIn(UnstableApi::class)
class StreamLoadControl private constructor(
    private val targetBytes: Int,
    private val memory: DefaultAllocator,
) : DefaultLoadControl(
    memory,
    DEFAULT_MIN_BUFFER_MS,
    DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    DEFAULT_MAX_BUFFER_MS,
    DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    START_PLAYBACK_MS,
    DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
    DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
    DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS,
    targetBytes,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS_FOR_LOCAL_PLAYBACK,
    DEFAULT_BACK_BUFFER_DURATION_MS,
    DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME,
) {

    constructor(targetBytes: Int) :
            this(targetBytes, DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE))

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        super.shouldContinueLoading(parameters) ||
                (parameters.bufferedDurationUs < STARVING_US &&
                        memory.totalBytesAllocated < targetBytes + EXTRA_BYTES && heapHasRoom())

    private fun heapHasRoom(): Boolean {
        val runtime = Runtime.getRuntime()
        val used = runtime.totalMemory() - runtime.freeMemory()
        return runtime.maxMemory() - used > HEAP_RESERVE_BYTES
    }

    private companion object {
        /** Запас меньше этого — играть нечего (порог Media3 для «застрял» — 0,5 с). */
        const val STARVING_US = 1_000_000L
        const val START_PLAYBACK_MS = 1_000
        const val EXTRA_BYTES = 64 * 1024 * 1024
        const val HEAP_RESERVE_BYTES = 48L * 1024 * 1024
    }
}
