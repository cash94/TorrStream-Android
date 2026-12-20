package my.torrstream.app.player

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.inspector.frame.FrameExtractor
import com.google.common.util.concurrent.FutureCallback
import com.google.common.util.concurrent.Futures

/**
 * Кадр над ползунком, пока листают полосу перемотки.
 *
 * Кадры достаёт [FrameExtractor] Media3 — отдельный маленький плеер без звука: ближайший
 * ключевой кадр (CLOSEST_SYNC — не надо декодировать всё от него до точки), уменьшенный до
 * [FRAME_HEIGHT]. Декодеры — только программные: аппаратный на многих приставках один, и второй
 * экземпляр рядом с показом оборвал бы сам фильм. Нет программного (4K Dolby Vision и т. п.) —
 * превью просто нет. Проверяем это до первого запроса ([canDecode]): во многих прошивках
 * Mediatek/MStar (Changhong и др.) программные H.264/HEVC вырезаны, и тогда FrameExtractor не
 * падает, а молча ждёт кадр вечно — над полосой висела чёрная плитка.
 *
 * FrameExtractor внутри один на процесс, и задачи у него идут строго по очереди: зависшая
 * задача держит все следующие. Поэтому кадр, не пришедший за [FRAME_TIMEOUT_MS], выключает
 * превью до перезапуска приложения ([stuck]).
 *
 * Поток идёт с торрента, каждый кадр — это кусок файла у ключевого кадра, который TorrServer
 * должен скачать. Поэтому: запрос в работе всегда один; пока он идёт, ползунок мог уехать —
 * следующим берётся только последняя точка; готовые кадры лежат в кэше по [BUCKET_MS], и
 * обратный ход по полосе показывает их сразу. Читает напрямую с сервера, мимо упреждающего
 * буфера: кольцо — для показа, его окно двигать нельзя.
 *
 * Не получилось [MAX_FAILURES] раз подряд (нет декодера, GL, сервер) — для этого файла выключено.
 */
@OptIn(UnstableApi::class)
class SeekPreview(
    private val root: FrameLayout,
    private val seekBar: SeekBar,
    /** Фабрика источников для превью: те же разборщики, что у плеера, без кольца. */
    private val sourceFactory: () -> MediaSource.Factory,
) {
    private val context = root.context
    private val density = context.resources.displayMetrics.density

    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(Color.BLACK)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, CORNER_DP * density)
            }
        }
    }
    private val time = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 16f
        gravity = Gravity.CENTER
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
    }
    private val frame = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = (CORNER_DP + BORDER_DP) * density
            setColor(Color.BLACK)
            setStroke((BORDER_DP * density).toInt(), ContextCompat.getColor(context, android.R.color.white))
        }
        val pad = (BORDER_DP * density).toInt()
        setPadding(pad, pad, pad, pad)
        addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
    }
    private val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        visibility = View.GONE
        isFocusable = false
        addView(frame)
        addView(time, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = (4 * density).toInt() })
    }

    /** Только программные декодеры; один экземпляр — иначе FrameExtractor каждый раз строит плеер заново. */
    private val softwareOnly = MediaCodecSelector { mime, secure, tunneling ->
        MediaCodecUtil.getDecoderInfos(mime, secure, tunneling).filter { it.softwareOnly }
    }

    private var uri: Uri? = null
    /** Есть ли программный декодер для видео: по «mime|codecs», чтобы не спрашивать систему на каждом шаге. */
    private val decodable = HashMap<String, Boolean>()
    private var extractor: FrameExtractor? = null
    private var failures = 0
    private var disabled = Build.VERSION.SDK_INT < Build.VERSION_CODES.N

    private val cache = object : LruCache<Long, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    /** Какой отрезок сейчас извлекается; -1 — ничего. */
    private var inFlight = -1L
    /** Куда указывает ползунок (отрезок); -1 — превью не нужно. */
    private var wanted = -1L
    private var wantedMs = 0L

    init {
        root.addView(view, FrameLayout.LayoutParams(WRAP, WRAP))
    }

    /** Новый файл: прежние кадры к нему не относятся. */
    fun setMedia(newUri: Uri?) {
        if (newUri == uri) return
        hide()
        extractor?.close()
        extractor = null
        cache.evictAll()
        inFlight = -1L
        failures = 0
        disabled = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
        uri = newUri
    }

    /** Ползунок в [targetMs] из [durationMs]: показать кадр (из кэша или когда извлечётся). */
    fun show(targetMs: Long, durationMs: Long, timeText: String, video: Format?) {
        if (stuck || disabled || uri == null || durationMs <= 0 || !canDecode(video)) return
        val bucket = targetMs / BUCKET_MS
        wanted = bucket
        wantedMs = targetMs
        time.text = timeText
        val cached = cache.get(bucket)
        if (cached != null) image.setImageBitmap(cached)
        place(targetMs, durationMs)
        view.visibility = View.VISIBLE
        if (cached == null) extractNext()
    }

    /** Справится ли с этим видео программный декодер (с запасными mime, как у Dolby Vision). */
    private fun canDecode(video: Format?): Boolean {
        val mime = video?.sampleMimeType ?: return false
        return decodable.getOrPut(mime + "|" + video.codecs) {
            val found = try {
                MediaCodecUtil.getDecoderInfosSoftMatch(softwareOnly, video, false, false).isNotEmpty()
            } catch (e: Exception) {
                false
            }
            if (!found) Log.i(TAG, "no software decoder for $mime ${video.codecs}: preview off")
            found
        }
    }

    fun hide() {
        wanted = -1L
        view.visibility = View.GONE
    }

    fun release() {
        setMedia(null)
        root.removeView(view)
    }

    /** Над ползунком, по центру его, но не за краями экрана. */
    private fun place(targetMs: Long, durationMs: Long) {
        val width = (root.width * WIDTH_FRACTION).toInt().coerceAtLeast((160 * density).toInt())
        val height = width * 9 / 16
        val lp = frame.layoutParams
        if (lp == null || lp.width != width || lp.height != height) {
            frame.layoutParams = LinearLayout.LayoutParams(width, height)
        }
        val barPos = IntArray(2)
        val rootPos = IntArray(2)
        seekBar.getLocationInWindow(barPos)
        root.getLocationInWindow(rootPos)
        val trackLeft = barPos[0] - rootPos[0] + seekBar.paddingLeft
        val trackWidth = seekBar.width - seekBar.paddingLeft - seekBar.paddingRight
        val thumbX = trackLeft + trackWidth * (targetMs.toDouble() / durationMs)
        val margin = (12 * density).toInt()
        view.translationX = (thumbX - width / 2.0).toFloat()
            .coerceIn(margin.toFloat(), (root.width - width - margin).toFloat().coerceAtLeast(margin.toFloat()))
        // Над строкой статистики (буфер, осталось), что лежит сразу над полосой
        val labelHeight = time.lineHeight + (4 * density).toInt()
        view.translationY = (barPos[1] - rootPos[1] - height - labelHeight - 2 * margin - LIFT_DP * density)
            .coerceAtLeast(margin.toFloat())
    }

    private fun extractNext() {
        if (disabled || inFlight >= 0 || wanted < 0 || cache.get(wanted) != null) return
        val u = uri ?: return
        val ex = extractor ?: try {
            FrameExtractor.Builder(context, MediaItem.fromUri(u))
                .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                .setMediaCodecSelector(softwareOnly)
                .setMediaSourceFactory(sourceFactory())
                .setEffects(listOf(Presentation.createForHeight(FRAME_HEIGHT)))
                .build()
                .also { extractor = it }
        } catch (e: Throwable) {
            Log.w(TAG, "frame extractor unavailable: $e")
            disabled = true
            hide()
            return
        }
        val bucket = wanted
        val positionMs = wantedMs
        inFlight = bucket
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val future = ex.getFrame(positionMs)
        val timeout = Runnable {
            if (inFlight != bucket || ex !== extractor) return@Runnable
            Log.w(TAG, "no frame for $positionMs ms in $FRAME_TIMEOUT_MS ms: preview off until restart")
            stuck = true
            hide()
        }
        view.postDelayed(timeout, FRAME_TIMEOUT_MS)
        Futures.addCallback(future, object : FutureCallback<FrameExtractor.Frame> {
            override fun onSuccess(result: FrameExtractor.Frame) {
                view.removeCallbacks(timeout)
                if (ex !== extractor) return
                inFlight = -1L
                failures = 0
                Log.d(TAG, "frame for $positionMs ms: ${result.presentationTimeMs} ms, " +
                        "${result.bitmap.width}x${result.bitmap.height}, " +
                        "${android.os.SystemClock.elapsedRealtime() - startedAt} ms")
                cache.put(bucket, result.bitmap)
                if (wanted == bucket) image.setImageBitmap(result.bitmap)
                extractNext()
            }

            override fun onFailure(t: Throwable) {
                view.removeCallbacks(timeout)
                if (ex !== extractor) return
                inFlight = -1L
                Log.w(TAG, "preview at $positionMs ms failed: $t")
                if (++failures >= MAX_FAILURES) {
                    disabled = true
                    hide()
                    extractor?.close()
                    extractor = null
                    return
                }
                extractNext()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private companion object {
        const val TAG = "SeekPreview"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        /** Ключевые кадры в фильмах — раз в 2–10 с: точнее кэшировать незачем. */
        const val BUCKET_MS = 5_000L
        /** ~35 кадров 384×216 — обратный ход по полосе без новых запросов, память — как у пары постеров. */
        const val CACHE_BYTES = 12 * 1024 * 1024
        const val FRAME_HEIGHT = 216
        const val WIDTH_FRACTION = 0.17f
        const val CORNER_DP = 6f
        const val BORDER_DP = 2f
        const val LIFT_DP = 8f
        const val MAX_FAILURES = 3
        /** Первый кадр с холодной раздачи — до ~10 с; дольше — значит, извлекатель завис. */
        const val FRAME_TIMEOUT_MS = 30_000L

        /** Извлекатель процесса завис (см. KDoc класса): до перезапуска приложения превью нет. */
        @Volatile
        var stuck = false
    }
}
