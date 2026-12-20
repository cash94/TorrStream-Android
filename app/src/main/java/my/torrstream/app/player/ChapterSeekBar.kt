package my.torrstream.app.player

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatSeekBar

/**
 * Draws chapter ticks on the seek bar's real progress track.
 *
 * AbsSeekBar draws its track in a canvas translated by paddingLeft/paddingTop, while this
 * overlay is drawn in view coordinates. The same padding translation and thumb travel range
 * must be applied here or the ticks float above/left of the track and drift from the thumb.
 *
 * Only the chapter under the playhead uses the theme focus colour. The others stay the
 * lighter marker grey, not the track colour. The active tick is a little taller, with
 * rounded caps, and the extra length eases from the chapter being left to the one entered.
 */
class ChapterSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatSeekBar(context, attrs) {
    private val density = resources.displayMetrics.density
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }
    private val trackBounds = Rect()
    private val rangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = HudStyle.SKIP_RANGE_COLOR
    }
    private val rangeRect = RectF()
    /** Отрезки заставки и титров (начало, конец), мс; на дорожке — красным. */
    private var skipRanges: List<Pair<Long, Long>> = emptyList()
    private var skipDurationMs = 0L
    private var positionsMs: List<Long> = emptyList()
    private var durationMs = 0L
    private var accentColor = HudStyle.DEFAULT_FOCUS_COLOR
    private val idleHalf = 4f * density
    private val activeHalf = 5.75f * density

    private var shownIndex = -1
    private var fadingIndex = -1
    private var fade = 1f
    private var primed = false
    private var animator: ValueAnimator? = null

    fun setMarkers(positions: List<Long>, duration: Long, color: Int) {
        val normalized = positions.distinct().sorted()
        if (positionsMs == normalized && durationMs == duration && accentColor == color) return
        positionsMs = normalized
        durationMs = duration
        accentColor = color
        animator?.cancel()
        primed = false
        shownIndex = -1
        fadingIndex = -1
        fade = 1f
        invalidate()
    }

    /** Отрезки пропуска (заставка, титры) — у конца 0 или за длительностью: до конца файла. */
    fun setSkipRanges(ranges: List<Pair<Long, Long>>, duration: Long) {
        if (skipRanges == ranges && skipDurationMs == duration) return
        skipRanges = ranges
        skipDurationMs = duration
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val hasMarkers = durationMs > 0L && positionsMs.isNotEmpty()
        val hasRanges = skipDurationMs > 0L && skipRanges.isNotEmpty()
        if (!hasMarkers && !hasRanges || max <= 0) return

        val track = progressDrawable ?: return
        track.copyBounds(trackBounds)
        val trackWidth = trackBounds.width().toFloat()
        if (trackWidth <= 0f) return
        if (hasRanges) drawSkipRanges(canvas, trackWidth)
        if (hasMarkers) drawMarkers(canvas, trackWidth)

        // The markers are intentionally drawn above the track but below the thumb. AbsSeekBar
        // normally draws the thumb inside super.onDraw(), so paint it once more at its exact
        // native coordinates to keep the current-position dot visually uninterrupted.
        thumb?.let { drawable ->
            val thumbOffset = (drawable.intrinsicWidth.takeIf { it > 0 }
                ?: drawable.bounds.width()) / 2
            canvas.save()
            canvas.translate((paddingLeft - thumbOffset).toFloat(), paddingTop.toFloat())
            drawable.draw(canvas)
            canvas.restore()
        }
    }

    /** Поверх дорожки, во всю её высоту, в тех же координатах, что и метки глав. */
    private fun drawSkipRanges(canvas: Canvas, trackWidth: Float) {
        val left = paddingLeft + trackBounds.left.toFloat()
        // Сама дорожка утоплена на толщину кольца фокуса (HudStyle.seekTrack) — по ней и рисуем
        val ring = HudStyle.RING_DP * density
        val top = paddingTop + trackBounds.top + ring
        val bottom = paddingTop + trackBounds.bottom - ring
        if (bottom <= top) return
        val radius = (bottom - top) / 2f
        // Короткий отрезок на длинном фильме всё равно должен быть виден
        val minWidth = 3f * density
        skipRanges.forEach { (startMs, endMs) ->
            val end = if (endMs <= startMs || endMs > skipDurationMs) skipDurationMs else endMs
            val start = startMs.coerceIn(0L, skipDurationMs)
            if (end <= start) return@forEach
            val x0 = left + trackWidth * start / skipDurationMs
            var x1 = left + trackWidth * end / skipDurationMs
            if (x1 - x0 < minWidth) x1 = minOf(x0 + minWidth, left + trackWidth)
            rangeRect.set(x0, top, x1, bottom)
            canvas.drawRoundRect(rangeRect, radius, radius, rangePaint)
        }
    }

    private fun drawMarkers(canvas: Canvas, trackWidth: Float) {
        val positionMs = progress.toLong() * durationMs / max
        moveHighlight(positionsMs.indexOfLast { it <= positionMs })

        // AbsSeekBar.setThumbPos() translates the thumb by paddingLeft - thumbOffset and
        // gives it the full inner width plus the thumb's two half-width overhangs. Its centre
        // therefore travels from paddingLeft to paddingLeft + (width - horizontal padding).
        // Use precisely the same coordinate system as the thumb, including SeekBar's integer
        // progress quantisation, so a chapter marker and the thumb centre coincide pixel-for-pixel.
        val left = paddingLeft + trackBounds.left.toFloat()
        val centerY = paddingTop + trackBounds.exactCenterY()

        positionsMs.forEachIndexed { index, position ->
            if (position <= 0L || position >= durationMs) return@forEachIndexed
            val emphasis = emphasis(index)
            val quantized = (position.toDouble() * max.toDouble() / durationMs)
                .toInt()
                .coerceIn(0, max)
            val x = left + trackWidth * quantized / max
            val half = idleHalf + (activeHalf - idleHalf) * emphasis
            markerPaint.color = blend(HudStyle.SEEK_MARKER_COLOR, accentColor, emphasis)
            markerPaint.alpha = (175 + 60 * emphasis).toInt()
            canvas.drawLine(x, centerY - half, x, centerY + half, markerPaint)
        }
    }

    private fun moveHighlight(index: Int) {
        if (index < 0) return
        if (!primed) {
            shownIndex = index
            fadingIndex = -1
            fade = 1f
            primed = true
            return
        }
        if (index == shownIndex) return
        fadingIndex = shownIndex
        shownIndex = index
        animator?.cancel()
        fade = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                fade = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun emphasis(index: Int): Float = when (index) {
        shownIndex -> fade
        fadingIndex -> 1f - fade
        else -> 0f
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val clamped = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * clamped).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * clamped).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * clamped).toInt(),
        )
    }
}
