package my.torrstream.app.browser

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import my.torrstream.app.MainActivity
import my.torrstream.app.R
import my.torrstream.app.net.HttpHelper
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Трейлер баннера главной (home.js: startHeroTrailer) — плеером Media3 под WebView.
 *
 * В WebView ролик шёл через hls.js и MSE: разбор потока на главном потоке страницы, а каждый
 * кадр видео — перерисовка всего WebView (на слабом ТВ — около полутора ядер, пока ролик играет).
 * Здесь кадр выводит SurfaceView — отдельный аппаратный слой, мимо WebView.
 *
 * Слой лежит ПОД WebView, поэтому вид баннера не меняется: страница на время трейлера
 * прозрачна в окне кадра (html.hero-native-hole в styles.css), а картинка баннера, затемнение и
 * подписи рисуются поверх кадра, как прежде поверх <video>. Под прозрачной страницей — чёрная
 * подложка [layer]: всё, что было чёрным фоном страницы, остаётся чёрным.
 *
 * Порядок важен. Страница становится прозрачной только после события «ready» — когда подложка
 * уже видна и WebView прозрачен, иначе на кадр проступила бы картинка окна (welcome). После
 * [stop] подложка держится ещё [RESTORE_DELAY_MS]: страница к тому времени снова непрозрачна.
 *
 * Каждый запуск — свой номер (id), его даёт страница. Команды с чужим номером не выполняются:
 * отложенная остановка прошлого ролика не снимет новый.
 */
@OptIn(UnstableApi::class)
class HeroTrailer(private val activity: MainActivity, private val webView: View) {

    companion object {
        private const val RESTORE_DELAY_MS = 250L
    }

    private val main = Handler(Looper.getMainLooper())
    private var layer: FrameLayout? = null
    private var surface: SurfaceView? = null
    private var player: ExoPlayer? = null
    private var id = 0
    private var transparent = false
    /** Фон самого View WebView (welcome в activity_webview.xml) — его рисует не страница. */
    private var savedBackground: Drawable? = null
    /** Играл, когда приложение ушло в фон: вернётся — продолжаем. */
    private var resumeOnHostResume = false

    private val restore = Runnable { closeHole() }

    fun start(newId: Int, url: String, loop: Boolean, x: Double, y: Double, w: Double, h: Double, vw: Double) = main.post {
        main.removeCallbacks(restore)
        releasePlayer()
        id = newId
        openHole()
        val sv = surface ?: return@post
        place(x, y, w, h, vw)
        sv.visibility = View.VISIBLE

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(HttpHelper.userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(10_000)
        try {
            CookieManager.getInstance().getCookie(url)?.let { http.setDefaultRequestProperties(mapOf("Cookie" to it)) }
        } catch (_: Exception) {
        }
        // Ролику в баннере хватит нескольких секунд запаса — как maxBufferLength у hls.js
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(4_000, 12_000, 1_000, 2_000).build()
        val p = ExoPlayer.Builder(activity)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setLoadControl(load)
            .build()
        player = p
        // object-fit: cover — кадр заполняет окно, лишнее срезается
        p.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
        p.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        p.volume = 0f
        p.setVideoSurfaceView(sv)
        // Как capLevelToPlayerSize у hls.js: качество не больше окна кадра
        val lp = sv.layoutParams
        if (lp.width > 0 && lp.height > 0) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setViewportSize(lp.width, lp.height, false)
                .build()
        }
        val runId = newId
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                event(runId, "playing", JSONObject().put("t", p.currentPosition / 1000.0).put("d", durationS(p)))
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0)
                    event(runId, "size", JSONObject().put("w", videoSize.width).put("h", videoSize.height))
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) event(runId, "ended", JSONObject())
            }

            override fun onPlayerError(error: PlaybackException) {
                event(runId, "error", JSONObject().put("m", error.errorCodeName))
            }
        })
        val item = MediaItem.Builder().setUri(url)
        if (url.contains(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        p.setMediaItem(item.build())
        p.prepare()
        p.playWhenReady = true
    }

    fun rect(runId: Int, x: Double, y: Double, w: Double, h: Double, vw: Double) = main.post {
        if (runId == id && player != null) place(x, y, w, h, vw)
    }

    fun pause(runId: Int) = main.post { if (runId == id) player?.playWhenReady = false }

    fun play(runId: Int) = main.post { if (runId == id) player?.playWhenReady = true }

    fun volume(runId: Int, v: Double) = main.post {
        if (runId == id) player?.volume = v.toFloat().coerceIn(0f, 1f)
    }

    fun stop(runId: Int) = main.post {
        if (runId != id) return@post
        releasePlayer()
        main.removeCallbacks(restore)
        main.postDelayed(restore, RESTORE_DELAY_MS)
    }

    /** Приложение уходит в фон: звук трейлера не должен играть за чужим экраном. */
    fun onHostPause() {
        val p = player ?: return
        resumeOnHostResume = p.playWhenReady
        p.playWhenReady = false
    }

    fun onHostResume() {
        if (resumeOnHostResume) player?.playWhenReady = true
        resumeOnHostResume = false
    }

    /** Активность закрывается — плеер освобождаем сразу. */
    fun destroy() {
        main.removeCallbacks(restore)
        releasePlayer()
    }

    private fun durationS(p: ExoPlayer): Double {
        val d = p.duration
        return if (d == C.TIME_UNSET || d <= 0) 0.0 else d / 1000.0
    }

    /** Подложка и окно кадра видны, WebView прозрачен; странице — «ready» после кадра. */
    private fun openHole() {
        val parent = webView.parent as? ViewGroup ?: return
        var l = layer
        if (l == null) {
            l = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
            val sv = SurfaceView(activity)
            l.addView(sv, FrameLayout.LayoutParams(1, 1))
            sv.visibility = View.GONE
            // Сразу под WebView: подложка рисуется раньше него, кадр — сквозь неё
            parent.addView(l, parent.indexOfChild(webView), ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            layer = l
            surface = sv
        }
        l.visibility = View.VISIBLE
        if (!transparent) {
            // Два фона: основа страницы (setBackgroundColor) и фон самого View — сплошной
            // welcome под всей страницей. Прозрачными должны стать оба
            savedBackground = webView.background
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.background = null
            transparent = true
        }
        val runId = id
        Choreographer.getInstance().postFrameCallback {
            main.post { event(runId, "ready", JSONObject()) }
        }
    }

    /** Страница снова непрозрачна (stop + задержка) — возвращаем WebView его фон. */
    private fun closeHole() {
        surface?.visibility = View.GONE
        layer?.visibility = View.GONE
        if (transparent) {
            // Тот же цвет, что ставит MainActivity.onBrowserInitCompleted: прозрачная основа
            // WebView осталась бы навсегда
            webView.setBackgroundColor(ContextCompat.getColor(activity, R.color.lampa_background))
            webView.background = savedBackground
            savedBackground = null
            transparent = false
        }
    }

    /** Окно кадра в пикселях экрана: страница шлёт CSS-пиксели и свою ширину окна (vw). */
    private fun place(x: Double, y: Double, w: Double, h: Double, vw: Double) {
        val sv = surface ?: return
        if (vw <= 0 || webView.width <= 0) return
        val s = webView.width / vw
        val left = (x * s).roundToInt()
        val top = (y * s).roundToInt()
        val right = ((x + w) * s).roundToInt()
        val bottom = ((y + h) * s).roundToInt()
        val lp = sv.layoutParams as FrameLayout.LayoutParams
        val nw = (right - left).coerceAtLeast(1)
        val nh = (bottom - top).coerceAtLeast(1)
        if (lp.width != nw || lp.height != nh || lp.leftMargin != left + webView.left || lp.topMargin != top + webView.top) {
            lp.width = nw
            lp.height = nh
            lp.leftMargin = left + webView.left
            lp.topMargin = top + webView.top
            sv.layoutParams = lp
        }
    }

    private fun releasePlayer() {
        player?.let {
            it.clearVideoSurfaceView(surface)
            it.release()
        }
        player = null
        surface?.visibility = View.GONE
        resumeOnHostResume = false
    }

    private fun event(runId: Int, name: String, data: JSONObject) {
        activity.runVoidJsFunc("window.onAndroidHeroTrailer", "$runId, ${JSONObject.quote(name)}, $data")
    }
}
