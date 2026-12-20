package my.torrstream.app.player

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters

/**
 * Плеер «грузится», а данные есть и ничего не движется.
 *
 * На высоком битрейте бывает так: ExoPlayer в BUFFERING, в ХУДе секунд десять буфера, но позиция
 * стоит, буфер ExoPlayer не растёт, упреждающий буфер не докачивается — и TorrServer (или
 * MonoServer) тоже стоит, потому что у него ничего не просят. Перемотка на 10–15 с в любую
 * сторону это снимает: ExoPlayer сбрасывает очереди дорожек и заново открывает источник.
 * Ожидание раздачи (данных впереди нет или они прибывают) сторож не трогает — при нём хотя бы
 * что-то из трёх меняется.
 *
 * Поэтому: playWhenReady, BUFFERING, и за [STALL_MS] не изменились ни позиция, ни
 * bufferedPosition, ни конец скачанного в кольце, а впереди есть данные: у ExoPlayer не меньше
 * [DATA_AHEAD_MS], если он не грузит, или [REBUFFER_MS], если грузит; или в кольце, из которого
 * плеер сейчас читает, не меньше [RING_AHEAD_BYTES]. Читает мимо кольца (перемотали за окно) —
 * скачанное в нём лежит у старого места, это ожидание раздачи, а не зависание. Тогда — перемотка
 * на ту же точку (как VideoFreezeWatchdog: EXACT, на 1 мс назад). Встали снова на том же
 * месте — сначала сбросить кольцо (deep), чтобы перечитать с сервера новым соединением. Не больше
 * [MAX_RECOVERIES] на серию, счёт сбрасывается, когда показ ушёл вперёд на [PROGRESS_RESET_MS].
 *
 * Что именно встало, сторож сообщает в [onStall] — оттуда отчёт диагностики (buffer_stall):
 * причина зависания пока не найдена, отчёты нужны, чтобы её найти.
 */
@OptIn(UnstableApi::class)
class BufferStallWatchdog(
    private val player: ExoPlayer,
    private val handler: Handler,
    /** Кольцо этого файла: (байт впереди, конец скачанного); null — кольца нет. */
    private val ring: () -> Pair<Long, Long>?,
    private val onStall: (Stall) -> Unit,
) : Player.Listener {

    data class Stall(
        val positionMs: Long,
        val exoAheadMs: Long,
        val ringAheadBytes: Long,
        val isLoading: Boolean,
        val attempt: Int,
        /** Повтор на том же месте — кольцо сбросить перед перемоткой. */
        val deep: Boolean,
    )

    private var windowStartMs = -1L
    private var windowPosition = 0L
    private var windowBuffered = 0L
    private var windowRingEnd = -1L
    private var recoveries = 0
    private var lastRecoveryPosition = -1L
    private var released = false

    private val tick = object : Runnable {
        override fun run() {
            if (released) return
            check()
            if (watching()) handler.postDelayed(this, POLL_MS)
        }
    }

    fun attach() = player.addListener(this)

    fun release() {
        released = true
        player.removeListener(this)
        handler.removeCallbacks(tick)
    }

    private fun watching() = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING

    private fun restart() {
        handler.removeCallbacks(tick)
        windowStartMs = -1L
        if (watching()) handler.postDelayed(tick, POLL_MS)
    }

    override fun onPlaybackStateChanged(playbackState: Int) = restart()

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = restart()

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        recoveries = 0
        lastRecoveryPosition = -1L
        restart()
    }

    private fun check() {
        if (!watching()) return
        val now = SystemClock.elapsedRealtime()
        val position = player.currentPosition
        val buffered = player.bufferedPosition
        val r = ring()
        val ringEnd = r?.second ?: -1L
        if (windowStartMs < 0 || position != windowPosition || buffered > windowBuffered + MOVE_MS ||
            ringEnd != windowRingEnd
        ) {
            windowStartMs = now
            windowPosition = position
            windowBuffered = buffered
            windowRingEnd = ringEnd
            return
        }
        if (now - windowStartMs < STALL_MS) return
        val exoAhead = (buffered - position).coerceAtLeast(0L)
        val ringAhead = r?.first ?: 0L
        // Пока ExoPlayer грузит, после остановки на подгрузку он сам ждёт [REBUFFER_MS] запаса —
        // секунда-две в буфере при медленной раздаче не зависание. Не грузит, а данные есть —
        // зависание при любом запасе
        val exoEnough = if (player.isLoading) REBUFFER_MS else DATA_AHEAD_MS
        if (exoAhead < exoEnough && ringAhead < RING_AHEAD_BYTES) return // данных нет — ждём раздачу

        windowStartMs = -1L
        if (lastRecoveryPosition >= 0 && position - lastRecoveryPosition > PROGRESS_RESET_MS) recoveries = 0
        if (recoveries >= MAX_RECOVERIES) return
        val deep = lastRecoveryPosition >= 0 && position - lastRecoveryPosition <= SAME_SPOT_MS
        recoveries++
        lastRecoveryPosition = position
        Log.w(TAG, "buffering stalled at $position ms: exo ahead $exoAhead ms, ring ahead $ringAhead B, " +
                "loading ${player.isLoading}, deep $deep")
        onStall(Stall(position, exoAhead, ringAhead, player.isLoading, recoveries, deep))
        if (released) return
        val previous = player.seekParameters
        player.setSeekParameters(SeekParameters.EXACT)
        player.seekTo((position - 1).coerceAtLeast(0))
        player.setSeekParameters(previous)
    }

    private companion object {
        const val TAG = "BufferStallWatchdog"
        const val POLL_MS = 1_000L
        /** Столько ничего не движется — зависание, а не ожидание раздачи. */
        const val STALL_MS = 8_000L
        /** Рост буфера ExoPlayer меньше этого — не движение (округления позиций). */
        const val MOVE_MS = 200L
        const val DATA_AHEAD_MS = 1_000L
        /** Media3 DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS (StreamLoadControl его не меняет) и запас. */
        const val REBUFFER_MS = 6_000L
        const val RING_AHEAD_BYTES = 4L * 1024 * 1024
        const val SAME_SPOT_MS = 5_000L
        const val PROGRESS_RESET_MS = 30_000L
        const val MAX_RECOVERIES = 4
    }
}
