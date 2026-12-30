package my.torrstream.app

import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.DialogInterface.BUTTON_NEGATIVE
import android.content.DialogInterface.BUTTON_NEUTRAL
import android.content.DialogInterface.BUTTON_POSITIVE
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Build.VERSION
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.airbnb.lottie.LottieAnimationView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.gotev.speech.GoogleVoiceTypingDisabledException
import net.gotev.speech.Logger
import net.gotev.speech.Speech
import net.gotev.speech.SpeechDelegate
import net.gotev.speech.SpeechRecognitionNotAvailable
import net.gotev.speech.SpeechUtil
import net.gotev.speech.engine.BaseSpeechRecognitionEngine
import net.gotev.speech.engine.BaseTextToSpeechEngine
import net.gotev.speech.engine.DummyOnInitListener
import net.gotev.speech.ui.SpeechProgressView
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import my.torrstream.app.browser.Browser
import my.torrstream.app.browser.ImageCache
import my.torrstream.app.browser.HeroTrailer
import my.torrstream.app.browser.SysView
import my.torrstream.app.browser.WebDataMigration
import my.torrstream.app.browser.WebViewEngine
//import my.torrstream.app.channels.ChannelManager.getChannelDisplayName
//import my.torrstream.app.channels.WatchNext
import my.torrstream.app.channels.Channels
import my.torrstream.app.channels.WatchNext
import my.torrstream.app.helpers.Backup.loadFromBackup
import my.torrstream.app.helpers.Helpers
import my.torrstream.app.helpers.Helpers.debugLogIntentData
import my.torrstream.app.helpers.Helpers.dp2px
import my.torrstream.app.helpers.Helpers.getJson
import my.torrstream.app.helpers.Helpers.isAndroidTV
import my.torrstream.app.helpers.Helpers.isTvContentProviderAvailable
import my.torrstream.app.helpers.Helpers.isValidJson
import my.torrstream.app.helpers.PermHelpers.hasMicPermissions
import my.torrstream.app.helpers.PermHelpers.verifyMicPermissions
import my.torrstream.app.helpers.Prefs
import my.torrstream.app.helpers.Prefs.addUrlHistory
import my.torrstream.app.helpers.Prefs.appLang
import my.torrstream.app.helpers.Prefs.appPlayer
import my.torrstream.app.helpers.Updater
import my.torrstream.app.helpers.Prefs.appPrefs
import my.torrstream.app.helpers.Prefs.appUrl
import my.torrstream.app.helpers.Prefs.backHoldExit
import my.torrstream.app.helpers.Prefs.defPrefs
import my.torrstream.app.helpers.Prefs.firstRun
import my.torrstream.app.helpers.Prefs.lampaSource
import my.torrstream.app.helpers.Prefs.lastPlayedPrefs
import my.torrstream.app.helpers.Prefs.migrate
import my.torrstream.app.helpers.Prefs.tvPlayer
import my.torrstream.app.helpers.Prefs.urlHistory
import my.torrstream.app.helpers.RemoteKeys
import my.torrstream.app.helpers.getAppVersion
import my.torrstream.app.helpers.coverDisplayCutout
import my.torrstream.app.helpers.hideSystemUI
import my.torrstream.app.helpers.isAmazonDev
import my.torrstream.app.helpers.isSafeForUse
import my.torrstream.app.helpers.isTvBox
import my.torrstream.app.models.LAMPA_CARD_KEY
import my.torrstream.app.models.LampaCard
import my.torrstream.app.tmdb.TMDB
import my.torrstream.app.net.HttpHelper
import my.torrstream.app.player.InternalPlayerActivity
import my.torrstream.app.sched.Scheduler
import java.util.Locale
import java.util.regex.Pattern
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.TvContractCompat
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature


class MainActivity : BaseActivity(),
    Browser.Listener {
    // Local properties
    private var browser: Browser? = null
    private var browserInitComplete = false

    /** Трейлер баннера главной под WebView (browser/HeroTrailer.kt); создаётся по первому запросу страницы. */
    private var heroTrailerInstance: HeroTrailer? = null

    @Synchronized
    fun heroTrailer(): HeroTrailer? {
        heroTrailerInstance?.let { return it }
        val view = browser?.getView() ?: return null
        return HeroTrailer(this, view).also { heroTrailerInstance = it }
    }

    /**
     * Смена движка WebView: источник, чьи данные (localStorage, IndexedDB) сейчас загружаются
     * в новый движок (browser/WebDataMigration). Пока не null, открыта служебная страница
     * источника, а не приложение.
     */
    private var engineImportOrigin: String? = null
    private var engineImportStarted = false
    private var isMenuVisible = false

    /** downTime последнего Escape, посланного странице вместо «Назад» (backToPage). */
    private var pageEscapeDownTime = -1L
    private lateinit var loaderView: View
    // Страница загрузилась, экран загрузки уходит (dismissLoader)
    private var loaderDismissed = false
    private lateinit var resultLauncher: ActivityResultLauncher<Intent>
    private lateinit var speechLauncher: ActivityResultLauncher<Intent>
    private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
    /** Системное окно распознавания открыто для строки поиска веб-интерфейса. */
    private var voiceSearchByIntent = false
    private lateinit var channelBrowsableLauncher: ActivityResultLauncher<Intent>
    /** Каналы, которые ждут системного вопроса «Показать на главном экране?» — по одному. */
    private val pendingBrowsableChannels = ArrayDeque<Long>()
    private lateinit var progressIndicator: LinearProgressIndicator
    private lateinit var playerStateManager: PlayerStateManager

    // Data class for menu items
    private data class MenuItem(
        val title: String,
        val action: String,
        val icon: Int
    )

    // Class for URL history
    private class UrlAdapter(context: Context) :
        ArrayAdapter<String>(
            context,
            R.layout.lampa_dropdown_item, // Custom dropdown layout
            android.R.id.text1, // ID of the TextView in the custom layout
            context.urlHistory.toMutableList() // Load URL history
        )

    companion object {
        // Constants
        const val VIDEO_COMPLETED_DURATION_MAX_PERCENTAGE = 96
        private const val EXTRA_TITLE_BASE = "title_base"
        // Логотип, название и фон TMDB и id фильма — для внешних плееров (Just+): у
        // TorrStream нет карточки Lampa, из которой их берёт Lampa
        private const val EXTRA_TITLE_LOGO = "title_logo"
        private const val EXTRA_TITLE_NAME = "title_name"
        private const val EXTRA_BACKGROUND = "background"
        private const val EXTRA_TMDB_ID = "tmdb_id"
        private const val TAG = "APP_MAIN"
        private const val RESULT_VIMU_ENDED = 2
        private const val RESULT_VIMU_START = 3
        private const val RESULT_VIMU_ERROR = 4
        private const val JS_SUCCESS = "SUCCESS"
        private const val JS_FAILURE = "FAILED"
        // Затухание экрана загрузки поверх готовой страницы
        private const val LOADER_FADE_MS = 250L
        // Если WebView так и не отчитался о кадре — убираем загрузчик всё равно
        private const val LOADER_DISMISS_TIMEOUT_MS = 1000L
        private const val IP4_DIG = "([01]?\\d?\\d|2[0-4]\\d|25[0-5])"
        private const val IP4_REGEX = "(${IP4_DIG}\\.){3}${IP4_DIG}"
        private const val IP6_DIG = "[0-9A-Fa-f]{1,4}"
        private const val IP6_REGEX =
            "((${IP6_DIG}:){7}${IP6_DIG}|(${IP6_DIG}:){1,7}:|:(:${IP6_DIG}){1,7}|(${IP6_DIG}::?){1,6}${IP6_DIG})"
        private const val DOMAIN_REGEX = "([-A-Za-z\\d]+\\.)+[-A-Za-z]{2,}"
        private const val URL_REGEX = "^https?://" + // Mandatory protocol
                // "^(https?://)?" + // Protocol (http or https, optional)
                "(\\[${IP6_REGEX}]|${IP4_REGEX}|${DOMAIN_REGEX})" +  // IPv6, IPv4, or domain
                "(:\\d+)?" +                      // Optional port
                "(/[-\\w@:%._+~#=&]*(/[-\\w@:%._+~#=&]*)*)?" + // Optional path (allows subpaths)
                "(\\?[\\w@:%._+~#=&-]*)?" +       // Optional query string
                "(#[\\w-]*)?" +                   // Optional fragment
                "$"

        // The built-in Media3 player identifies itself by our own package, so it slots into the
        // existing player-selection flow (prefs, chooser, launch) with no special casing.
        val INTERNAL_PLAYER: String = BuildConfig.APPLICATION_ID

        // Wrapped as a function expression because runVoidJsFunc() appends "(params)" to it.
        private const val JS_BACK_FALLBACK =
            "(function(){document.dispatchEvent(new KeyboardEvent('keydown'," +
                    "{keyCode:27,key:'Escape',bubbles:true,cancelable:true}));})"

        // Player Packages
        private val MX_PACKAGES = setOf(
            "com.mxtech.videoplayer.ad", // Standard
            "com.mxtech.videoplayer.pro", // Pro
            "com.mxtech.videoplayer.beta", // Beta
        )
        private val UPLAYER_PACKAGES = setOf(
            "com.uapplication.uplayer",  // Standard
            "com.uapplication.uplayer.beta", // Beta
        )
        private val VIMU_PACKAGES = setOf(
            "net.gtvbox.videoplayer",  // Standard
            "net.gtvbox.vimuhd",       // ViMu HD
            "net.gtvbox.vimu",         // Legacy
        )
        private val DDD_PLAYER_PACKAGES = setOf(
            "top.rootu.dddplayer"
        )
        private val JUSTPLUS_PLAYER_PACKAGES = setOf(
            "com.justplus.player",
            "com.lampaua.player"
        )
        private val EXO_PLAYER_PACKAGES = setOf(
            "com.google.android.exoplayer2.demo", // v2, Legacy
            "androidx.media3.demo.main", // v3, current
        )
        private val PLAYERS_BLACKLIST = setOf(
            "com.android.gallery3d",
            "com.android.tv.frameworkpackagestubs",
            "com.estrongs.android.pop",
            "com.estrongs.android.pop.pro",
            "com.ghisler.android.totalcommander",
            "com.google.android.apps.photos",
            "com.google.android.tv.frameworkpackagestubs",
            "com.instantbits.cast.webvideo",
            "com.lonelycatgames.xplore",
            "com.mitv.videoplayer",
            "com.mixplorer.silver",
            "com.opera.browser",
            "com.tcl.browser",
            "nextapp.fx",
            "org.droidtv.contentexplorer",
            "pl.solidexplorer2",
            // more to add...
        )
        private val URL_PATTERN = Pattern.compile(URL_REGEX)

        // Properties
        var LAMPA_URL: String = ""
        var SELECTED_PLAYER: String? = ""
        var delayedVoidJsFunc = mutableListOf<List<String>>()
        var playerTimeCode: String = "continue"
        var playerAutoNext: Boolean = true
        var lampaActivity: String = "{}" // JSON
        /** Web app's clientId, read out of the WebView so progress saving needs no page support. */
        var webClientId: String? = null
        /** Цвет фокуса «Внешнего вида» веба — для старого веба, который не шлёт focus_color. */
        var webFocusColor: String? = null
        lateinit var urlAdapter: ArrayAdapter<String>
    }

    inline fun <reified T> T.logDebug(message: String) {
        if (BuildConfig.DEBUG)
            Log.d(T::class.simpleName, message)
    }

    // adb shell setprop log.tag.MainActivity DEBUG
    // usage: debugLog<MainActivity> { "..." }
    inline fun <reified T> debugLog(block: () -> String) {
        if (BuildConfig.DEBUG || Log.isLoggable(T::class.simpleName, Log.DEBUG)) {
            Log.d(T::class.simpleName, block())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebViewEngine.onActivityStart(this)
        WebViewEngine.startupError?.let {
            WebViewEngine.startupError = null
            App.toast(it)
        }
        LAMPA_URL = appUrl
        SELECTED_PLAYER = appPlayer
        logDebug("onCreate LAMPA_URL: $LAMPA_URL")
        logDebug("onCreate SELECTED_PLAYER: $SELECTED_PLAYER")
        // Свой TorrServer: запускали в прошлый раз — поднимаем снова (если порт свободен)
        my.torrstream.app.torrserver.TorrServerManager.autostartIfNeeded()
        playerStateManager = PlayerStateManager(this).apply {
            purgeOldStates()
        }

        setupActivity()
        setupBrowser()
        setupUI()
        setupIntents()

        // Новое открытие приложения, а не пересоздание экрана (смена языка и т. п.)
        if (savedInstanceState == null) App.checkForUpdatesOnLaunch()

        if (firstRun) {
            CoroutineScope(Dispatchers.Default).launch {
                logDebug("First run scheduleUpdate(sync: true)")
                Scheduler.scheduleUpdate(true)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent) // getIntent() should always return the most recent
        logDebug("onNewIntent() processIntent")
        processIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        if (!isTvBox) setupFab()
        logDebug("onResume() browserInitComplete $browserInitComplete")
        if (browserInitComplete)
            browser?.resumeTimers()
        heroTrailerInstance?.onHostResume()
        logDebug("onResume() isSafeForUse ${browser.isSafeForUse()}")
    }

    override fun onPause() {
        // Свернули посреди диктовки — микрофон отпускаем, строка получит, что успели
        if (isVoiceSearchListening()) stopVoiceSearch(retry = false)
        heroTrailerInstance?.onHostPause()
        if (browserInitComplete) {
            if (engineImportOrigin == null && WebViewEngine.switchPending(this)) {
                // Движок сменится при следующем запуске («Позже» в диалоге) — выгружаем
                // свежие данные: в нём продолжают работать. Таймеры WebView — после выгрузки,
                // на паузе её колбэки могли бы не дойти
                WebDataMigration.export(this, browser, WebViewEngine.runningKey) {
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) browser?.pauseTimers()
                }
            } else {
                browser?.pauseTimers()
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        heroTrailerInstance?.destroy()
        if (browserInitComplete) {
            browser?.apply {
                // Destroy only if not already destroyed
                if (!isDestroyed) {
                    destroy()
                }
            }
        }
        try {
            Speech.getInstance()?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // handle user pressed Home
    override fun onUserLeaveHint() {
        logDebug("onUserLeaveHint()")
        if (browserInitComplete)
            browser?.apply {
                // Ждёт смена движка — таймеры на паузу ставит onPause, уже после выгрузки
                // данных: на паузе скрипт выгрузки не доходил до конца
                if (engineImportOrigin != null || !WebViewEngine.switchPending(this@MainActivity)) pauseTimers()
                clearCache(true)
            }
        super.onUserLeaveHint()
    }

    // handle configuration changes (language / screen orientation)
    override fun onConfigurationChanged(newConfig: Configuration) {
        logDebug("onConfigurationChanged()")
        super.onConfigurationChanged(newConfig)
        lifecycleScope.launch {
            delay(300) // Small delay for configuration to settle
            hideSystemUI()
            showFab(true)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU
            || keyCode == KeyEvent.KEYCODE_TV_CONTENTS_MENU
            || keyCode == KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU
        ) {
            logDebug("Menu key pressed")
            showMenuDialog()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * Кнопка-псевдоним «Назад» (RemoteKeys: ESCAPE, «B» геймпада, назначенная в меню) — на входе
     * переписывается в KEYCODE_BACK. Дальше работают обычные пути: onBackPressedDispatcher,
     * удержание (onKeyLongPress). Без этого ESCAPE и нестандартные коды уходили в WebView,
     * страница их не знает — RETURN на пультах Tanix, X96 и их клонов не делал ничего.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Наш же Escape из backToPage, который страница не обработала: WebView возвращает
        // такие нажатия в окно (onUnhandledKeyEvent). Подменить его на «Назад» — значит
        // снова послать Escape, и так по кругу. Глушим.
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.downTime == pageEscapeDownTime)
            return true
        return super.dispatchKeyEvent(RemoteKeys.toBack(this, event) ?: event)
    }

    // Удержание «Назад» — меню приложения или, если так выбрано в «Прочем», выход.
    // При выходе двойным нажатием (его ловит страница) удержание — тоже меню
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            logDebug("Back button long pressed, exit=$backHoldExit")
            if (backHoldExit) appExit() else showMenuDialog()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    /** Меню приложения по кнопке из веба — когда удержание «Назад» занято выходом. */
    fun openAppMenu() = showMenuDialog()

    override fun onBrowserInitCompleted() {
        browserInitComplete = true
        HttpHelper.rememberWebUserAgent(browser?.getUserAgentString() + " TorrStream_client")
        browser?.apply {
            setUserAgentString(HttpHelper.userAgent)
            setBackgroundColor(ContextCompat.getColor(baseContext, R.color.lampa_background))
            addJavascriptInterface(AndroidJS(this@MainActivity, this), "AndroidJS")
            addJavascriptInterface(WebDataMigration.bridge, WebDataMigration.BRIDGE)
        }
        logDebug("onBrowserInitCompleted LAMPA_URL: $LAMPA_URL")
        if (LAMPA_URL.isEmpty()) {
            logDebug("onBrowserInitCompleted showUrlInputDialog")
            showUrlInputDialog()
        } else {
            // Движок сменили — сначала данные прежнего движка, потом приложение
            val origin = WebDataMigration.pendingImportOrigin(this, WebViewEngine.runningKey, LAMPA_URL)
            if (origin != null) {
                engineImportOrigin = origin
                App.toast(R.string.webview_engine_migrating, false)
                browser?.loadUrl(WebDataMigration.bootUrl(origin))
                return
            }
            logDebug("onBrowserInitCompleted load $LAMPA_URL")
            browser?.loadUrl(LAMPA_URL)
        }
    }

    /**
     * Открылась служебная страница источника — загружаем в неё данные прежнего движка и
     * открываем приложение. Ошибка переноса приложение не задерживает: оно откроется с тем,
     * что есть в папке нового движка.
     */
    /**
     * Убрать экран загрузки, когда под ним уже нарисована страница.
     *
     * WebView лежит под загрузчиком (activity_webview.xml) и только что стал видимым
     * (onBrowserPageFinished), но его первый кадр ещё не готов. Поэтому ждём
     * VisualStateCallback — он приходит, когда текущее состояние страницы попадёт в
     * следующий кадр, — и только тогда гасим загрузчик. Гасим не рывком, а за
     * LOADER_FADE_MS: веб-загрузчик под ним — та же картинка, и затухание прячет
     * разницу в фазе вращения кольца и «дыхания» знака.
     *
     * Флаг ставится сразу: по нему runVoidJsFunc решает, что страница готова, — как
     * раньше по loaderView.isGone, который выставлялся здесь же синхронно.
     */
    private fun dismissLoader(webView: View) {
        if (loaderDismissed) return
        loaderDismissed = true
        var started = false
        val fade = Runnable {
            if (started) return@Runnable
            started = true
            loaderView.animate().alpha(0f).setDuration(LOADER_FADE_MS).withEndAction {
                loaderView.visibility = View.GONE
                loaderView.alpha = 1f
                findViewById<View>(R.id.loaderMark)?.clearAnimation()
            }.start()
        }
        if (webView is WebView && WebViewFeature.isFeatureSupported(WebViewFeature.VISUAL_STATE_CALLBACK)) {
            WebViewCompat.postVisualStateCallback(webView, 0L) { fade.run() }
            // Страховка: колбэк не приходит, если WebView так и не нарисовал кадр
            loaderView.postDelayed(fade, LOADER_DISMISS_TIMEOUT_MS)
        } else {
            loaderView.post(fade)
        }
    }

    private fun continueEngineImport() {
        val origin = engineImportOrigin ?: return
        if (engineImportStarted) return
        engineImportStarted = true
        WebDataMigration.runImport(this, browser, origin) { ok, retry, error ->
            engineImportOrigin = null
            if (!ok && !retry) App.toast(getString(R.string.webview_engine_migrate_failed, error ?: "?"))
            browser?.loadUrl(LAMPA_URL)
        }
    }

    override fun onBrowserPageFinished(view: ViewGroup, url: String) {
        logDebug("onBrowserPageFinished url: $url")
        if (engineImportOrigin != null) {
            // Служебная страница переноса данных: движок страницу открыл — он рабочий,
            // а загрузчик остаётся на экране до приложения
            WebViewEngine.markHealthy(this)
            continueEngineImport()
            return
        }
        // Restore Lampa settings and reload if migrate flag set
        if (migrate) {
            migrateSettings()
        }
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
        }
        // Страница открылась — выбранный движок WebView рабочий
        WebViewEngine.markHealthy(this)
        // Switch Loader (Note it control delayedVoidJsFunc)
        dismissLoader(view)

        Log.d(TAG, "LAMPA onLoadFinished $url")

        // Hack to skip reload from Back history
        if (url.trimEnd('/').equals(LAMPA_URL, true)) {
            // 1s delay after deep link to load content and after storage listener setup
            val waitDelay = 1000L
            // Lazy Load Intent
            processIntent(intent, waitDelay)
            lifecycleScope.launch {
                delay(waitDelay)
                // Process delayed functions with safe iteration
                val itemsToProcess = delayedVoidJsFunc.toList()
                delayedVoidJsFunc.clear() // Clear before processing
                for (item in itemsToProcess) {
                    runVoidJsFunc(item[0], item[1])
                }
                cacheWebClientId()
                cacheWebFocusColor()
                cacheWebTorrServer()
                publishSafeArea()
                // Background update Android TV channels and recommendations
                withContext(Dispatchers.Default) {
                    delay(waitDelay)
                    Scheduler.scheduleUpdate(false) // false for one shot, true is onBoot
                }
            }
        }
    }

    private fun isAfterEndCreditsPosition(positionMillis: Long, duration: Long): Boolean {
        return duration > 0 && positionMillis >= duration * VIDEO_COMPLETED_DURATION_MAX_PERCENTAGE / 100
    }

    /** Cutout size in CSS pixels, kept so it can be re-published after each page load. */
    private var safeArea: IntArray? = null

    /**
     * Hands the display cutout to the page instead of padding the WebView.
     *
     * Padding the view would shrink the page away from the edges, which is the opposite of what
     * is wanted: the app should run edge to edge, with its own background and content behind the
     * notch. Only the elements that would become unreadable there need to move, and the page is
     * the only thing that knows which those are — so it gets the measurements as CSS variables.
     */
    private fun applyCutoutInsets() {
        val target = findViewById<View>(R.id.webView) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(target) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            // Measured, not guessed: three attempts at covering the cutout changed nothing on
            // real hardware, and this says whether the window is even told there is one.
            // displayCutout и layoutInDisplayCutoutMode — API 28: на Android 6–8.1 их вызов
            // бросал NoSuchMethodError прямо в обработчике отступов окна
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Log.i(
                TAG,
                "Insets cutout=$cutout " +
                        "systemBars=${insets.getInsets(WindowInsetsCompat.Type.systemBars())} " +
                        "displayCutout=${window?.decorView?.rootWindowInsets?.displayCutout} " +
                        "mode=${window?.attributes?.layoutInDisplayCutoutMode}",
            )
            safeArea = intArrayOf(
                (cutout.top / density).toInt(),
                (cutout.right / density).toInt(),
                (cutout.bottom / density).toInt(),
                (cutout.left / density).toInt(),
            )
            publishSafeArea()
            insets
        }
        ViewCompat.requestApplyInsets(target)
    }

    /** Re-run after every page load: a fresh document has none of these variables set. */
    private fun publishSafeArea() {
        val area = safeArea ?: return
        val js = buildString {
            append("(function(){var s=document.documentElement.style;")
            append("s.setProperty('--safe-top','").append(area[0]).append("px');")
            append("s.setProperty('--safe-right','").append(area[1]).append("px');")
            append("s.setProperty('--safe-bottom','").append(area[2]).append("px');")
            append("s.setProperty('--safe-left','").append(area[3]).append("px');")
            append("})()")
        }
        browser?.evaluateJavascript(js) { }
    }

    private fun setupActivity() {
        // Ночная тема ставится в App.onCreate, а не здесь: из onCreate уже созданной
        // активности AppCompat применял её пересозданием — дважды за каждый холодный
        // старт, с чёрным кадром между заставкой и экраном загрузки и тремя поднятиями WebView
        coverDisplayCutout()
        @Suppress("DEPRECATION")
        if (VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU)
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        else // API > 33
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                android.R.anim.fade_in,
                android.R.anim.fade_out
            )
        onBackPressedDispatcher.addCallback { backToPage() }
    }

    /**
     * «Назад» в веб-интерфейс — настоящим нажатием Escape в WebView.
     *
     * Раньше шли через window.history.back(): страница ловит popstate и сама шлёт себе Escape.
     * На приставках Tanix это не срабатывало — «Назад» не делал ничего, хотя «Стереть»
     * (настоящая клавиша, Backspace) работала. Настоящая клавиша доходит до обработчика
     * клавиш страницы так же, как с клавиатуры, без истории и без синтетического события.
     *
     * История нужна, только когда WebView ушёл со страницы приложения на чужую (вход,
     * внешняя ссылка), — тогда обычный goBack.
     */
    private fun backToPage() {
        val web = browser?.getView() as? WebView
        val url = web?.url
        val appPage = url == null || isAppPage(url)
        if (web == null || !loaderDismissed) {
            runVoidJsFunc(JS_BACK_FALLBACK, "")
            return
        }
        if (!appPage && web.canGoBack()) {
            web.goBack()
            return
        }
        // Без фокуса WebView клавиша до страницы не доходит
        if (!web.hasFocus()) web.requestFocus()
        val now = SystemClock.uptimeMillis()
        pageEscapeDownTime = now
        web.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0))
        web.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0))
    }

    /** Страница с адреса приложения (или служебная: about:, data:), а не чужой сайт. */
    private fun isAppPage(url: String): Boolean {
        val host = url.toUri().host ?: return true
        return host.equals(LAMPA_URL.toUri().host, ignoreCase = true)
    }

    private fun setupBrowser() {
        if (Helpers.isWebViewAvailable(this)) {
            useSystemWebView()
        } else {
            setContentView(R.layout.activity_empty)
            App.toast(R.string.generic_error, true)
            finish()
        }
        // https://developer.android.com/develop/background-work/background-tasks/scheduling/wakelock
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun useSystemWebView() {
        setContentView(R.layout.activity_webview)
        loaderView = findViewById(R.id.loaderView)
        findViewById<View>(R.id.loaderMark)
            ?.startAnimation(AnimationUtils.loadAnimation(this, R.anim.loader_breathe))
        applyCutoutInsets()
        browser = SysView(this, R.id.webView)
        browser?.initialize()
    }

    private fun handleSpeechResult(result: androidx.activity.result.ActivityResult) {
        if (voiceSearchByIntent) {
            voiceSearchByIntent = false
            val text = if (result.resultCode == RESULT_OK)
                result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            else null
            if (text != null) voiceSearchEvent("result", text.trim()) else voiceSearchEvent("cancel")
            return
        }
        if (result.resultCode == RESULT_OK) {
            // There are no request codes
            val data: Intent? = result.data
            val spokenText: String? =
                data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.let { results ->
                    results[0]
                }
            // Do something with spokenText.
            if (spokenText != null) {
                runVoidJsFunc("window.voiceResult", "'" + spokenText.replace("'", "\\'") + "'")
            }
        }
    }

    // Some external video player api specs:
    // vlc https://wiki.videolan.org/Android_Player_Intents/
    // justplayer https://github.com/moneytoo/Player/issues/203
    // mxplayer https://mx.j2inter.com/api
    // mpv http://mpv-android.github.io/mpv-android/intent.html
    // vimu https://www.vimu.tv/player-api
    private fun handlePlayerResult(result: androidx.activity.result.ActivityResult) {
        val data: Intent? = result.data
        val videoUrl: String = data?.data?.toString() ?: "null"
        val resultCode = result.resultCode

        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Returned videoUrl: $videoUrl")
            when (resultCode) {
                RESULT_OK -> Log.d(TAG, "RESULT_OK")
                RESULT_CANCELED -> Log.d(TAG, "RESULT_CANCELED")
                RESULT_FIRST_USER -> Log.d(TAG, "RESULT_FIRST_USER")
                RESULT_VIMU_ENDED -> Log.d(TAG, "RESULT_VIMU_ENDED")
                RESULT_VIMU_START -> Log.d(TAG, "RESULT_VIMU_START")
                RESULT_VIMU_ERROR -> Log.e(TAG, "RESULT_VIMU_ERROR")
                else -> Log.w(TAG, "Undefined result code [$resultCode]")
            }
        }
        debugLogIntentData(TAG, data)

        data?.let { intent ->
            when (intent.action) {
                // Just+ Player Playlist API
                "com.justplus.player.result" ->
                    handleJustPlusPlayerResult(intent, resultCode, videoUrl)
                // MX & Just Player
                "com.mxtech.intent.result.VIEW" ->
                    handleMxPlayerResult(intent, resultCode, videoUrl)
                // VLC
                "org.videolan.vlc.player.result" ->
                    handleVlcPlayerResult(intent, resultCode, videoUrl)
                // MPV
                "is.xyz.mpv.MPVActivity.result" ->
                    handleMpvPlayerResult(intent, resultCode, videoUrl)
                // UPlayer
                "com.uapplication.uplayer.result", "com.uapplication.uplayer.beta.result" ->
                    handleUPlayerResult(intent, resultCode, videoUrl)
                // ViMu
                "net.gtvbox.videoplayer.result", "net.gtvbox.vimuhd.result" ->
                    handleViMuPlayerResult(intent, resultCode, videoUrl)
                "top.rootu.dddplayer.intent.result.VIEW" ->
                    handleDddPlayerResult(intent, resultCode, videoUrl)
                // Built-in Media3 player
                InternalPlayerActivity.RESULT_ACTION ->
                    handleInternalPlayerResult(intent, resultCode, videoUrl)
                // Others
                else -> handleGenericPlayerResult(intent, resultCode, videoUrl)
            }
        }
    }

    private fun handleInternalPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        if (resultCode != RESULT_OK) {
            Log.e(TAG, "Invalid state [resultCode=$resultCode]")
            return
        }
        val pos = intent.getLongExtra("position", 0L)
        val dur = intent.getLongExtra("duration", 0L)
        val endBy = intent.getStringExtra("end_by")
        // Автопропуск переключили в шестерёнке плеера — веб хранит его у себя
        // (localStorage autoSkipIntro) и пришлёт в следующий запуск сам
        if (intent.hasExtra(InternalPlayerActivity.Extras.AUTO_SKIP)) {
            val on = intent.getBooleanExtra(InternalPlayerActivity.Extras.AUTO_SKIP, false)
            browser?.evaluateJavascript(
                "window.setAutoSkip ? setAutoSkip($on) : localStorage.setItem('autoSkipIntro','$on')"
            ) { }
        }

        when {
            // Trust the player's own verdict rather than inferring completion from the numbers.
            endBy == InternalPlayerActivity.END_BY_COMPLETION -> {
                Log.i(TAG, "Playback completed")
                resultPlayer(videoUrl, pos.toInt(), dur.toInt(), true)
            }

            pos > 0 && dur > 0 -> {
                val ended = isAfterEndCreditsPosition(pos, dur)
                Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended:$ended]")
                resultPlayer(videoUrl, pos.toInt(), dur.toInt(), ended)
            }

            else -> Log.i(TAG, "Playback stopped with no progress to save")
        }
    }

    private fun handleDddPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        when (resultCode) {
            RESULT_OK -> {
                val pos = intent.getLongExtra("position", 0L)
                val dur = intent.getLongExtra("duration", 0L)
                // val endBy = intent.getStringExtra("end_by") // "user" or "playback_completion"

                if (pos > 0 && dur > 0) {
                    val ended = isAfterEndCreditsPosition(pos, dur)
                    Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended:$ended]")
                    resultPlayer(videoUrl, pos.toInt(), dur.toInt(), ended)
                } else if (pos == 0L && dur == 0L) {
                    // Возможно воспроизведение завершилось полностью
                    Log.i(TAG, "Playback completed (DDD)")
                    resultPlayer(videoUrl, 0, 0, true)
                }
            }
            RESULT_CANCELED -> Log.i(TAG, "Playback stopped by user")
            else -> Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }
    private fun handleMxPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        when (resultCode) {
            RESULT_OK -> {
                when (intent.getStringExtra("end_by")) {
                    "playback_completion" -> {
                        Log.i(TAG, "Playback completed")
                        resultPlayer(videoUrl, 0, 0, true)
                    }

                    "user" -> {
                        val pos = intent.getIntExtra("position", 0)
                        val dur = intent.getIntExtra("duration", 0)
                        if (pos > 0 && dur > 0) {
                            val ended = isAfterEndCreditsPosition(pos.toLong(), dur.toLong())
                            Log.i(
                                TAG,
                                "Playback stopped [position=$pos, duration=$dur, ended:$ended]"
                            )
                            resultPlayer(videoUrl, pos, dur, ended)
                        } else {
                            Log.e(TAG, "Invalid state [position=$pos, duration=$dur]")
                        }
                    }

                    else -> Log.e(TAG, "Invalid state [endBy=${intent.getStringExtra("end_by")}]")
                }
            }

            RESULT_CANCELED -> Log.i(TAG, "Playback stopped by user")
            RESULT_FIRST_USER -> Log.e(TAG, "Playback stopped by unknown error")
            else -> Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun handleVlcPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        if (resultCode == RESULT_OK) {
            val pos = intent.getLongExtra("extra_position", 0L)
            val dur = intent.getLongExtra("extra_duration", 0L)
            val url =
                if (videoUrl.isEmpty() || videoUrl == "null") intent.getStringExtra("extra_uri")
                    ?: videoUrl else videoUrl
            when {
                pos > 0L && dur > 0L -> {
                    val ended = isAfterEndCreditsPosition(pos, dur)
                    Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended:$ended]")
                    resultPlayer(url, pos.toInt(), dur.toInt(), ended)
                }

                pos == 0L && dur == 0L -> {
                    Log.i(TAG, "Playback error?")
                    resultPlayer(url, 0, 0, false)
                }

                pos > 0L -> {
                    Log.i(TAG, "Playback stopped with no duration! ENDED")
                    resultPlayer(url, pos.toInt(), pos.toInt(), true)
                }
            }
        } else {
            Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun handleMpvPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        if (resultCode == RESULT_OK) {
            val pos = intent.getIntExtra("position", 0)
            val dur = intent.getIntExtra("duration", 0)
            when {
                dur > 0 -> {
                    val ended = isAfterEndCreditsPosition(pos.toLong(), dur.toLong())
                    Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended:$ended]")
                    resultPlayer(videoUrl, pos, dur, ended)
                }

                dur == 0 && pos == 0 -> {
                    Log.i(TAG, "Playback completed")
                    resultPlayer(videoUrl, 0, 0, true)
                }
            }
        } else {
            Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun handleUPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        when (resultCode) {
            RESULT_OK -> {
                val pos = intent.getLongExtra("position", 0L)
                val dur = intent.getLongExtra("duration", 0L)
                if (pos > 0L && dur > 0L) {
                    val ended =
                        intent.getBooleanExtra("isEnded", pos == dur) || isAfterEndCreditsPosition(
                            pos,
                            dur
                        )
                    Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended=$ended]")
                    resultPlayer(videoUrl, pos.toInt(), dur.toInt(), ended)
                }
            }

            RESULT_CANCELED -> Log.e(
                TAG,
                "Playback Error. It isn't possible to get the duration or create the playlist."
            )

            else -> Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun handleViMuPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        when (resultCode) {
            RESULT_FIRST_USER -> {
                Log.i(TAG, "Playback completed")
                resultPlayer(videoUrl, 0, 0, true)
            }

            RESULT_CANCELED, RESULT_VIMU_START, RESULT_VIMU_ENDED -> {
                val pos = intent.getIntExtra("position", 0)
                val dur = intent.getIntExtra("duration", 0)
                if (pos > 0 && dur > 0) { // ViMu duration can be -1 on playback error
                    val ended = isAfterEndCreditsPosition(pos.toLong(), dur.toLong())
                    Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended=$ended]")
                    resultPlayer(videoUrl, pos, dur, ended)
                }
            }

            RESULT_VIMU_ERROR -> Log.e(TAG, "Playback error")
            else -> Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun handleGenericPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        when (resultCode) {
            RESULT_FIRST_USER -> {
                Log.i(TAG, "Playback completed")
                resultPlayer(videoUrl, 0, 0, true)
            }

            RESULT_OK, RESULT_CANCELED, RESULT_VIMU_START, RESULT_VIMU_ENDED -> {
                val pos = intent.getIntExtra("position", 0)
                val dur = intent.getIntExtra("duration", 0)
                val ended = isAfterEndCreditsPosition(pos.toLong(), dur.toLong())
                Log.i(TAG, "Playback stopped [position=$pos, duration=$dur, ended=$ended]")
                resultPlayer(videoUrl, pos, dur, ended)
            }

            else -> Log.e(TAG, "Invalid state [resultCode=$resultCode]")
        }
    }

    private fun setupIntents() {
        resultLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                handlePlayerResult(result)
            }
        speechLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                handleSpeechResult(result)
            }
        micPermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                // Без разрешения — системное окно: ему наше разрешение не нужно
                if (granted) listenVoiceSearch() else recognizeVoiceSearchByIntent()
            }
        channelBrowsableLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                requestNextChannelBrowsable()
            }
    }

    private fun setupUI() {
        hideSystemUI() // Must be invoked after setContentView!
    }

    private fun migrateSettings() {
        lifecycleScope.launch {
            restoreStorage { callback ->
                if (callback.contains(JS_SUCCESS, true)) {
                    Log.d(TAG, "migrateSettings - Lampa settings restored. Restart.")
                    recreate()
                } else {
                    App.toast(R.string.settings_rest_fail)
                }
            }
            this@MainActivity.migrate = false
        }
    }

    private fun dumpStorage(callback: (String) -> Unit) {
        val backupJavascript = """
            (function() {
                console.log('Backing up localStorage to App Prefs');
                try {
                    AndroidJS.clear();
                    let count = 0;
                    for (let i = 0; i < localStorage.length; i++) {
                        const key = localStorage.key(i);
                        AndroidJS.set(key, localStorage.getItem(key));
                        count++;
                    }
                    return '${JS_SUCCESS}. ' + count + ' items backed up.';
                } catch (error) {
                    return '${JS_FAILURE}: ' + error.message;
                }
            })()
            """.trimIndent()
        browser?.evaluateJavascript(backupJavascript) { result ->
            if (result.contains(JS_SUCCESS, true)) {
                logDebug("localStorage backed up. Result $result")
                callback(result) // Success
            } else {
                Log.e(TAG, "Failed to dump localStorage.")
                callback(result) // Failure
            }
        }
    }

    private fun restoreStorage(callback: (String) -> Unit) {
        val restoreJavascript = """
            (function() {
                console.log('Restoring localStorage from App Prefs');
                try {
                    AndroidJS.dump();
                    var len = AndroidJS.size();
                    for (i = 0; i < len; i++) {
                        var key = AndroidJS.key(i);
                        console.log('[' + key + ']');
                        localStorage.setItem(key, AndroidJS.get(key));
                    }
                    return '${JS_SUCCESS}. ' + len + ' items restored.';
                } catch (error) {
                    return '${JS_FAILURE}: ' + error.message;
                }
            })()
            """.trimIndent()
        browser?.evaluateJavascript(restoreJavascript) { result ->
            if (result.contains(JS_SUCCESS, true)) {
                logDebug("localStorage restored. Result $result")
                callback(result) // Success
            } else {
                Log.e(TAG, "Failed to restore localStorage.")
                callback(result) // Failure
            }
        }
    }

    private fun clearStorage() {
        browser?.evaluateJavascript("localStorage.clear()") { Log.d(TAG, "localStorage cleared") }
    }

    private fun processIntent(intent: Intent?, delay: Long = 0) {
        // Log intent data for debugging
        debugLogIntentData(TAG, intent)
        intent ?: return
        // Карточка из канала на главном экране Android TV
        intent.getStringExtra(Channels.EXTRA_CARD)?.let { card ->
            // Страница может перезагрузиться, а processIntent зовётся на каждой загрузке:
            // карточка должна открыться один раз
            intent.removeExtra(Channels.EXTRA_CARD)
            openCardOverHome(card)
            browser?.setFocus()
            return
        }
        // Parse intent extras
        val sid = intent.getStringExtra("id") ?: intent.getIntExtra("id", -1)
            .toString() // Change to String
        val mediaType = intent.getStringExtra("media") ?: ""
        val source = intent.getStringExtra("source") ?: lampaSource.ifEmpty { "tmdb" }
        // Parse intent data
        intent.data?.let { uri ->
            parseUriData(intent, uri, delay)
        }
        // Handle PlayNext
        if (intent.getBooleanExtra("continueWatch", false) == true) {
            handleContinueWatch(intent, delay)
            // Handle opening a card
        } else if (sid != "-1" && mediaType.isNotEmpty()) {
            handleOpenCard(intent, sid, mediaType, source, delay)
        }
        // Handle search command
        intent.getStringExtra("cmd")?.let { cmd ->
            when (cmd) {
                "open_settings" -> showMenuDialog()
            }
        }
        // Запрос извне («Найди Аватар в TorrStream» у ассистента, ACTION_SEARCH):
        // открываем поиск TorrStream с этим запросом
        intent.getStringExtra(SearchManager.QUERY)?.let { query ->
            // processIntent зовётся на каждой загрузке страницы — поиск один раз
            intent.removeExtra(SearchManager.QUERY)
            if (query.isNotBlank()) openWebSearch(query.trim())
        }
        // Fix initial focus
        browser?.setFocus()
    }

    // Helper function to handle URI data
    private fun parseUriData(
        intent: Intent,
        uri: Uri,
        delay: Long = 0L
    ) {
        if (uri.host?.contains("themoviedb.org") == true && uri.pathSegments.size >= 2) {
            val videoType = uri.pathSegments[0]
            val sid = "\\d+".toRegex().find(uri.pathSegments[1])?.value // Keep as String
            if (videoType in listOf(
                    "movie",
                    "tv"
                ) && sid?.toIntOrNull() != null
            ) { // Change comparison to String
                handleTmdbIntent(intent, videoType, sid, delay) // Pass id as String
            }
        }
        if (intent.action == "GLOBALSEARCH") {
            handleGlobalSearch(intent, uri)
        }
    }

    // Helper function to handle TMDB intents
    private fun handleTmdbIntent(
        intent: Intent,
        videoType: String,
        sid: String,
        delay: Long = 0
    ) { // Change id to String
        val source = intent.getStringExtra("source") ?: "tmdb"
        val card = "{id: '$sid', source: 'tmdb'}" // Use String id in JSON
        lifecycleScope.launch {
            openLampaContent(
                "{id: '$sid', method: '$videoType', source: '$source', component: 'full', card: $card}",
                delay
            )
        }
    }

    // Выбор из глобального поиска Android TV (search/SearchProvider):
    // data = content://my.torrstream.app.atvsearch/video/<tmdb id>, в EXTRA_DATA_KEY —
    // JSON {media_type, title, poster} (или просто "movie"/"tv")
    private fun handleGlobalSearch(intent: Intent, uri: Uri) {
        val sid = uri.lastPathSegment?.takeIf { it.toIntOrNull() != null }
        val extra = intent.getStringExtra(SearchManager.EXTRA_DATA_KEY).orEmpty()
        // Страница может перезагрузиться, а processIntent зовётся на каждой загрузке:
        // карточка должна открыться один раз
        intent.action = Intent.ACTION_MAIN
        intent.data = null
        intent.removeExtra(SearchManager.EXTRA_DATA_KEY)
        sid ?: return
        val info = try {
            JSONObject(extra)
        } catch (e: JSONException) {
            JSONObject().put("media_type", extra)
        }
        val type = info.optString("media_type")
        if (type !in listOf("movie", "tv")) return
        val card = JSONObject().apply {
            put("id", sid)
            put("media_type", type)
            put("title", info.optString("title"))
            put("poster", info.optString("poster"))
        }
        openCardOverHome(card.toString())
    }

    /** Экран поиска TorrStream с запросом [query] — как будто его ввели в строку и нажали «Поиск». */
    private fun openWebSearch(query: String) {
        val q = JSONObject.quote(query).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        val opener = "(function(q){" +
                "var readyTries=0,rowsTries=0;" +
                "function ready(){return window.HomeScreen&&window.Nav&&window.AppState&&" +
                "typeof window.showSearchResults==='function'&&typeof window.searchTorrents==='function';}" +
                "function open(){" +
                "if(!ready()){if(++readyTries<150)setTimeout(open,200);return;}" +
                // Ждём ряды главной: на неё вернёт «Назад» из поиска
                "var st=HomeScreen.state;" +
                "if(st&&!st.built&&++rowsTries<75){setTimeout(open,200);return;}" +
                "var input=document.getElementById('search-query');" +
                "if(!input)return;" +
                "if(AppState.currentScreen!=='search'){" +
                // Карточку под поиском закрываем: «Назад» из поиска ведёт на главную
                "if(AppState.currentScreen!=='home'){" +
                "if(typeof window.hideDetailView==='function')window.hideDetailView();" +
                "HomeScreen.show({restoreFocus:false});}" +
                "Nav.reset('home');" +
                "if(typeof HomeScreen.stopTrailer==='function')HomeScreen.stopTrailer();}" +
                // Свободный поиск: снимаем замок и контекст карточки каталога
                "if(typeof window.setSearchLocked==='function')window.setSearchLocked(false);" +
                "if(typeof window.clearCatalogSearchContext==='function')window.clearCatalogSearchContext();" +
                "input.value=q;" +
                "if(AppState.currentScreen!=='search')window.showSearchResults({focusQuery:false});" +
                "window.searchTorrents(q);" +
                "}" +
                "open();" +
                "})"
        logDebug("openWebSearch $query")
        runVoidJsFunc(opener, q)
    }

    private fun handleContinueWatch(intent: Intent, delay: Long = 0) {
        val activityJson = intent.getStringExtra("lampaActivity") ?: return
        val startPlayback = intent.getBooleanExtra("android.intent.extra.START_PLAYBACK", false)
        // processIntent зовётся на каждой загрузке страницы: без этого перезагрузка
        // снова открывала бы карточку и запускала плеер
        intent.removeExtra("continueWatch")
        intent.removeExtra("lampaActivity")
        intent.removeExtra("android.intent.extra.START_PLAYBACK")
        lifecycleScope.launch {
            if (isValidJson(activityJson)) {
                // Карточка открывается поверх «Главной»; плеер, если его просят, встаёт
                // сверху, и после выхода из него человек оказывается в карточке
                getCardFromActivity(activityJson)?.let { card ->
                    val state = playerStateManager.findStateByCard(card)
                    continueWatchCardJson(card, state)?.let { openCardOverHome(it) }
                }
                delay(delay) // need to sure content loaded and activity stored
                if (startPlayback) {
                    val card = getCardFromActivity(activityJson) ?: return@launch
                    val state = playerStateManager.findStateByCard(card) ?: return@launch
                    // val matchingStates = playerStateManager.findMatchingStates(activityJson)
                    // playerStateManager.debugKeyMatching(activityJson)
                    when {
                        state.currentItem != null -> { // matchingStates.isNotEmpty()
                            // val state = matchingStates.maxByOrNull { it.lastUpdated }!!
                            val currentItem = state.playlist.getOrNull(state.currentIndex)
                            val playJsonObj = playerStateManager.getStateJson(state).apply {
                                // Set title
                                currentItem?.title?.takeIf { it.isNotEmpty() }?.let { title ->
                                    if (!has("title")) put("title", title)
                                }
                                // Apply current item's timeline to root
                                currentItem?.timeline?.let { timeline ->
                                    put("timeline", JSONObject().apply {
                                        put("hash", timeline.hash)
                                        put("time", timeline.time)
                                        put("duration", timeline.duration)
                                        put("percent", timeline.percent)
                                        timeline.profile?.let { put("profile", it) }
                                    })
                                    // Also ensure the current position is set
                                    put("position", timeline.time.toLong())
                                }
                                // Player-specific flag
                                put("from_state", true)
                            }
                            // logDebug("playJsonObj ${playJsonObj.toString(2)}")
                            runPlayer(playJsonObj, "", activityJson)
                        }

                        else -> {
                            logDebug("No matching state found for card")
                        }
                    }
                }
            }
        }
    }

    private val TMDB_ID_PREFIX = Regex("""^\[\d+]\s*""")
    private val TORRENT_HASH = Regex("""^[0-9a-fA-F]{40}$""")

    /**
     * Карточка для «Продолжить просмотр»: хеш раздачи (откроется карточка торрента, как
     * из «Моих торрентов») и, про запас, id TMDB — на случай, если раздачу из TorrServer
     * уже удалили. У записей без привязки к TMDB (трейлер, раздача без карточки) id —
     * адрес потока, его не передаём.
     */
    private fun continueWatchCardJson(
        card: LampaCard,
        state: PlayerStateManager.PlaybackState?
    ): String? {
        val item = state?.currentItem
        // timeline.hash = «<хеш раздачи>_<номер файла>»; запасной путь — link= в адресе потока
        val hash = listOfNotNull(
            item?.timeline?.hash?.substringBefore('_'),
            (item?.url ?: state?.currentUrl)?.let { Uri.parse(it).getQueryParameter("link") }
        ).firstOrNull { TORRENT_HASH.matches(it) }
        val id = card.id?.takeIf { it.toLongOrNull() != null }
        if (hash == null && id == null) return null
        return JSONObject().apply {
            hash?.let { put("hash", it.lowercase()) }
            id?.let { put("id", it) }
            put("media_type", if (card.type == "tv") "tv" else "movie")
            // Веб подписывает запуск плеера как «[1377237] Курьер» — в карточке id лишний
            put("title", (card.title ?: card.name ?: "").replace(TMDB_ID_PREFIX, ""))
            put("poster", card.img ?: "")
        }.toString()
    }

    // Helper function to check card match
    private fun cardMatchesState(
        card: LampaCard,
        state: PlayerStateManager.PlaybackState
    ): Boolean {
        return (state.extras[LAMPA_CARD_KEY] as? String)?.let { storedJson ->
            getJson(storedJson, LampaCard::class.java)?.let { storedCard ->
                storedCard.id == card.id ||
                        (storedCard.title == card.title && storedCard.release_year == card.release_year)
            }
        } == true
    }

    // Helper function to handle opening a card
    private fun handleOpenCard(
        intent: Intent?,
        sid: String,
        mediaType: String,
        source: String,
        delay: Long = 0
    ) { // Change intID to String
        val cardJson = intent?.getStringExtra(LAMPA_CARD_KEY)
            ?: "{id: '$sid', source: '$source'}" // Use String id in JSON
        lifecycleScope.launch {
            openLampaContent(
                "{id: '$sid', method: '$mediaType', source: '$source', component: 'full', card: $cardJson}",
                delay
            )
        }
    }

    /**
     * Открывает карточку поверх «Главной»: стек переходов начинается с главной, и «Назад»
     * из карточки ведёт на неё. С хешем раздачи — карточка торрента (showDetail из
     * torrents.js, как из «Моих торрентов»), без него или если раздачи в TorrServer уже
     * нет — карточка TMDB, как её открывает ряд главной (openHomeItem в home.js).
     * Веб-интерфейс на холодном старте ещё грузится, поэтому скрипт сам ждёт, пока
     * появятся HomeScreen/Nav, соберутся ряды главной и придёт список торрентов.
     */
    private fun openCardOverHome(cardJson: String) {
        val card = try {
            JSONObject(cardJson)
        } catch (e: JSONException) {
            Log.w(TAG, "openCardOverHome: bad JSON $cardJson")
            return
        }
        val id = card.optString("id").takeIf { it.isNotBlank() }
        val hash = card.optString("hash").takeIf { TORRENT_HASH.matches(it) }
        if (id == null && hash == null) return
        // Пересобираем объект из известных полей: extra мог прислать кто угодно, а в
        // страницу уходит только то, что JSONObject сам экранировал
        val safe = JSONObject().apply {
            put("id", id ?: "")
            put("hash", hash?.lowercase() ?: "")
            put("media_type", card.optString("media_type").ifBlank { "movie" })
            put("title", card.optString("title"))
            put("poster", card.optString("poster"))
        }.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        val opener = "(function(c){" +
                "var readyTries=0,rowsTries=0,listTries=0;" +
                "function ready(){return window.HomeScreen&&window.Nav&&window.AppState&&" +
                "typeof window.showCatalogDetail==='function'&&" +
                "(!c.hash||typeof window.showDetail==='function');}" +
                "function findTorrent(){var l=AppState.torrents||[];" +
                "for(var i=0;i<l.length;i++)if(l[i].hash&&l[i].hash.toLowerCase()===c.hash)return l[i];" +
                "return null;}" +
                "function openTmdb(){if(!c.id)return;" +
                "var item={id:c.id,media_type:c.media_type,title:c.title,name:c.title," +
                "poster_path:c.poster||null,torrent:[{name:c.title}]};" +
                "Nav.push('detail',Nav.detailData(item,0));" +
                "AppState.catalogIndex=0;AppState.androidBackCatalog=item;" +
                "AppState.catalogPu=null;AppState.openInRow=true;" +
                "window.showCatalogDetail(item,0,null);}" +
                // showDetail сам кладёт запись 'torrent-detail' в стек переходов
                "function openTorrent(t){window.showDetail(t);}" +
                "function open(){" +
                "if(!ready()){if(++readyTries<150)setTimeout(open,200);return;}" +
                // Ждём ряды главной (до ~15 с): на неё и вернёт «Назад»
                "var st=HomeScreen.state;" +
                "if(st&&!st.built&&++rowsTries<75){setTimeout(open,200);return;}" +
                // Список торрентов app.js грузит при старте (loadTorrents), ждём и его
                "if(c.hash&&!AppState.torrentsLoaded&&++listTries<75){setTimeout(open,200);return;}" +
                "try{if(AppState.currentScreen==='search'&&typeof hideSearchResults==='function')" +
                "hideSearchResults({returnTo:'home'});}catch(e){}" +
                "if(AppState.currentScreen!=='home'&&AppState.currentScreen!=='detail')" +
                "HomeScreen.show({restoreFocus:false});" +
                "Nav.reset('home');" +
                "if(typeof HomeScreen.stopTrailer==='function')HomeScreen.stopTrailer();" +
                "if(!c.hash)return openTmdb();" +
                "var t=findTorrent();if(t)return openTorrent(t);" +
                // Раздачу могли добавить после загрузки списка — перечитываем его один раз
                "if(typeof window.refreshTorrentsList!=='function')return openTmdb();" +
                "window.refreshTorrentsList().then(function(){var t2=findTorrent();" +
                "if(t2)openTorrent(t2);else openTmdb();},openTmdb);" +
                "}" +
                "open();" +
                "})"
        logDebug("openCardOverHome $safe")
        runVoidJsFunc(opener, safe)
    }

    /**
     * Выбор каналов на главном экране Android TV. Отмеченные — те, что лаунчер сейчас
     * показывает. Новые отметки уходят системе вопросом «Показать канал?» (сама включить
     * канал программа не может), снятые — удаляют канал, пока его не отметят снова.
     */
    private fun showChannelsDialog() {
        if (Channels.isGoogleTv) {
            showGoogleTvChannelDialog()
            return
        }
        lifecycleScope.launch {
            val browsable = withContext(Dispatchers.IO) {
                try { Channels.browsableChannels() } catch (e: Exception) { emptySet() }
            }
            val defs = Channels.DEFS
            val checked = BooleanArray(defs.size) { defs[it].key in browsable }
            val initial = checked.copyOf()
            val dialog = AlertDialog.Builder(this@MainActivity).apply {
                setTitle(R.string.tv_channels_title)
                setMultiChoiceItems(defs.map { it.name }.toTypedArray(), checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                setPositiveButton(android.R.string.ok) { _, _ ->
                    val enable = defs.indices.filter { checked[it] && !initial[it] }.map { defs[it].key }
                    val disable = defs.indices.filter { !checked[it] && initial[it] }.map { defs[it].key }
                    applyChannelSelection(enable, disable)
                }
                setNegativeButton(android.R.string.cancel, null)
                setOnDismissListener {
                    isMenuVisible = false
                    showFab(true)
                }
            }.create()
            showFullScreenDialog(dialog)
            isMenuVisible = true
        }
    }

    /**
     * Google TV показывает от приложения один канал, поэтому здесь выбирают не каналы, а
     * категории, которые в этот канал сложить (до [Channels.GTV_MAX_KEYS]). Спрашивать систему
     * ни о чём не нужно — канал уже на экране, меняется только его содержимое.
     */
    private fun showGoogleTvChannelDialog() {
        val defs = Channels.DEFS
        val selected = Channels.googleTvKeys().toSet()
        val checked = BooleanArray(defs.size) { defs[it].key in selected }
        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(this).apply {
            setTitle(getString(R.string.tv_channels_gtv_title, Channels.GTV_MAX_KEYS))
            setMultiChoiceItems(defs.map { it.name }.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked && checked.count { it } >= Channels.GTV_MAX_KEYS) {
                    // Одиннадцатую не даём: снимаем отметку обратно
                    dialog.listView.setItemChecked(which, false)
                    App.toast(getString(R.string.tv_channels_gtv_limit, Channels.GTV_MAX_KEYS))
                    return@setMultiChoiceItems
                }
                checked[which] = isChecked
            }
            setPositiveButton(android.R.string.ok) { _, _ ->
                val keys = defs.indices.filter { checked[it] }.map { defs[it].key }
                lifecycleScope.launch(Dispatchers.IO) {
                    Channels.setGoogleTvKeys(keys)
                    Channels.invalidate()
                    Scheduler.forceUpdate()
                }
            }
            setNegativeButton(android.R.string.cancel, null)
            setOnDismissListener {
                isMenuVisible = false
                showFab(true)
            }
        }.create()
        showFullScreenDialog(dialog)
        isMenuVisible = true
    }

    private fun applyChannelSelection(enable: List<String>, disable: List<String>) {
        if (enable.isEmpty() && disable.isEmpty()) return
        lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) {
                disable.forEach { key ->
                    Channels.setDisabled(key, true)
                    Channels.deleteChannel(key)
                }
                enable.mapNotNull { key ->
                    Channels.setDisabled(key, false)
                    Channels.ensureChannel(key)
                }
            }
            // Карточки новых каналов подтянутся, пока пользователь отвечает системе
            Channels.invalidate()
            Scheduler.forceUpdate()
            pendingBrowsableChannels.clear()
            pendingBrowsableChannels.addAll(ids)
            requestNextChannelBrowsable()
        }
    }

    private fun requestNextChannelBrowsable() {
        val channelId = pendingBrowsableChannels.removeFirstOrNull() ?: return
        val intent = Intent(TvContractCompat.ACTION_REQUEST_CHANNEL_BROWSABLE)
            .putExtra(TvContractCompat.EXTRA_CHANNEL_ID, channelId)
        try {
            channelBrowsableLauncher.launch(intent)
        } catch (e: Exception) {
            // Лаунчер не умеет спрашивать — канал включается в его настройках
            Log.w(TAG, "ACTION_REQUEST_CHANNEL_BROWSABLE не поддерживается", e)
            pendingBrowsableChannels.clear()
            App.toast(R.string.tv_channels_enable_in_launcher)
        }
    }

    private suspend fun openLampaContent(json: String, delay: Long = 0) {
        runVoidJsFunc("window.start_deep_link = ", json)
        delay(delay)
        runVoidJsFunc("Lampa.Controller.toContent", "")
        runVoidJsFunc("Lampa.Activity.push", json)
        // TODO: Clear back stack after deep link
        // browser?.clearHistory()
    }

    private fun showMenuDialog() {
        // Define menu items
        val menuItems = mutableListOf(
            MenuItem(
                title = if (isTvContentProviderAvailable) {
                    getString(R.string.update_chan_title)
                } else if (isAndroidTV) {
                    getString(R.string.update_home_title)
                } else {
                    getString(R.string.close_menu_title)
                },
                action = "updateOrClose",
                icon = if (isAndroidTV) R.drawable.round_refresh_24 else R.drawable.round_close_24
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Channels.isSupported) menuItems += MenuItem(
            title = getString(R.string.tv_channels_title),
            action = "showChannelsDialog",
            icon = R.drawable.round_link_24
        )
        if (BuildConfig.enableUpdate) menuItems += MenuItem(
            title = getString(R.string.update_check_title),
            action = "checkForUpdates",
            icon = R.drawable.round_system_update_24
        )
        menuItems += listOf(
            // Размер — в самом пункте: видно, есть ли что чистить, ещё до нажатия
            MenuItem(
                title = getString(
                    R.string.image_cache_clear_title,
                    Formatter.formatShortFileSize(this, ImageCache.sizeBytes())
                ),
                action = "clearImageCache",
                icon = R.drawable.round_delete_24
            ),
            MenuItem(
                title = getString(R.string.webview_engine_menu),
                action = "showWebViewEngineDialog",
                icon = R.drawable.ic_player_settings
            ),
            MenuItem(
                title = getString(R.string.back_key_menu),
                action = "showBackKeyDialog",
                icon = R.drawable.round_exit_to_app_24
            ),
            MenuItem(
                title = getString(R.string.change_url_title),
                action = "showUrlInputDialog",
                icon = R.drawable.round_link_24
            ),
            MenuItem(
                title = getString(R.string.exit),
                action = "appExit",
                icon = R.drawable.round_exit_to_app_24
            )
        )
        // «Завершить работу» — всегда первым пунктом. Не на ТВ первым был «Закрыть
        // меню» — он уходит в конец; на ТВ «Обновить каналы» просто сдвигается вниз
        menuItems.add(0, menuItems.removeAt(menuItems.size - 1))
        if (!isAndroidTV) menuItems.add(menuItems.removeAt(1))

        // Set up the adapter
        val adapter = ImgArrayAdapter(
            this,
            menuItems.map { it.title }.toList(),
            menuItems.map { it.icon }.toList()
        )

        // Configure the dialog
        val dialog = AlertDialog.Builder(this).apply {
            setTitle(getString(R.string.menu_title))
            setAdapter(adapter) { dialog, which ->
                dialog.dismiss()
                when (menuItems[which].action) {
                    "updateOrClose" -> {
                        if (isAndroidTV) {
                            updateChannelsNow()
                        }
                    }

                    "checkForUpdates" -> checkForUpdatesNow()

                    "showChannelsDialog" -> showChannelsDialog()

                    "showWebViewEngineDialog" -> showWebViewEngineDialog()

                    "clearImageCache" -> clearImageCache()

                    "showBackKeyDialog" -> showBackKeyDialog()

                    "showUrlInputDialog" -> {
                        App.toast(R.string.change_note)
                        showUrlInputDialog()
                    }

                    "appExit" -> appExit()
                }
            }
            // Set dismiss listener
            setOnDismissListener {
                isMenuVisible = false
                showFab(true)
            }
        }.create()
        // Show full screen dialog
        showFullScreenDialog(dialog)
        isMenuVisible = true
    }

    /**
     * «Кнопка „Назад“ на пульте»: ждём нажатия и запоминаем кнопку (RemoteKeys). Для пультов,
     * у которых RETURN шлёт код, не похожий на «Назад». Код показываем — чтобы его можно было
     * добавить в RemoteKeys.BACK_CODES для всех.
     *
     * Стрелки и ОК не перехватываем — ими выбирают кнопки окна; системная «Назад» закрывает окно.
     */
    private fun showBackKeyDialog() {
        fun current(): String = RemoteKeys.describeCustom(this)
            ?.let { getString(R.string.back_key_current, it) }
            ?: getString(R.string.back_key_none)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.back_key_title)
            .setMessage(getString(R.string.back_key_prompt) + "\n\n" + current())
            .setPositiveButton(R.string.back_key_done, null)
            .setNeutralButton(R.string.back_key_reset) { _, _ ->
                RemoteKeys.clearCustom(this)
                App.toast(R.string.back_key_cleared)
            }
            .create()
        showFullScreenDialog(dialog)
        dialog.setOnKeyListener { d, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return@setOnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            val alert = d as AlertDialog
            val text = RemoteKeys.describe(event)
            val message = when {
                // Стрелки и ОК — навигация по окну; громкость — системе
                RemoteKeys.isReserved(keyCode) -> when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
                    KeyEvent.KEYCODE_VOLUME_MUTE -> return@setOnKeyListener false
                    else -> getString(R.string.back_key_reserved, text)
                }

                RemoteKeys.isBack(this, event) -> getString(R.string.back_key_already, text)

                else -> {
                    RemoteKeys.saveCustom(this, event)
                    getString(R.string.back_key_saved, text)
                }
            }
            alert.setMessage(getString(R.string.back_key_prompt) + "\n\n" + message)
            true
        }
    }

    /**
     * «Движок WebView»: системный, установленный пакет-провайдер или скачанный из каталога
     * (browser/WebViewEngine). Новый выбор вступает в силу после перезапуска приложения.
     */
    private fun showWebViewEngineDialog() {
        App.toast(R.string.webview_engine_loading, false)
        lifecycleScope.launch {
            val (catalog, online) = try {
                WebViewEngine.loadCatalog(this@MainActivity)
            } catch (e: Exception) {
                Log.e(TAG, "WebView engine catalog", e)
                emptyList<WebViewEngine.CatalogEntry>() to false
            }
            if (!online) App.toast(R.string.webview_engine_catalog_offline, false)
            val installed = withContext(Dispatchers.IO) {
                WebViewEngine.installedEngines(this@MainActivity)
            }
            val current = WebViewEngine.selection(this@MainActivity)

            val labels = mutableListOf<String>()
            val choices = mutableListOf<() -> Unit>()
            var checked = 0

            labels += getString(
                R.string.webview_engine_system,
                WebViewEngine.systemEngineLabel(this@MainActivity)
            )
            choices += { applyWebViewEngine(WebViewEngine.Selection(WebViewEngine.KIND_SYSTEM)) }

            installed.forEach { engine ->
                if (current.kind == WebViewEngine.KIND_PACKAGE && current.packageName == engine.packageName)
                    checked = labels.size
                labels += getString(R.string.webview_engine_installed, engine.label)
                choices += {
                    applyWebViewEngine(
                        WebViewEngine.Selection(
                            WebViewEngine.KIND_PACKAGE,
                            packageName = engine.packageName,
                            label = engine.label
                        )
                    )
                }
            }

            catalog.forEach { entry ->
                if (current.kind == WebViewEngine.KIND_FILE && current.fileId == entry.id)
                    checked = labels.size
                val downloaded = WebViewEngine.isDownloaded(this@MainActivity, entry)
                labels += getString(
                    if (downloaded) R.string.webview_engine_downloaded
                    else R.string.webview_engine_download,
                    entry.label
                )
                val selection = WebViewEngine.Selection(
                    WebViewEngine.KIND_FILE,
                    fileId = entry.id,
                    label = entry.label
                )
                choices += {
                    if (downloaded) applyWebViewEngine(selection)
                    else downloadWebViewEngine(entry, selection)
                }
            }

            // Что работает прямо сейчас — по User-Agent, там настоящая версия Chromium
            val running = Regex("Chrome/([\\d.]+)")
                .find(browser?.getUserAgentString().orEmpty())?.groupValues?.get(1)
                ?: "?"
            val dialog = AlertDialog.Builder(this@MainActivity).apply {
                setTitle(getString(R.string.webview_engine_title, running))
                setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                    d.dismiss()
                    if (which != checked) choices[which]()
                }
                setNegativeButton(android.R.string.cancel, null)
                setNeutralButton(R.string.webview_engine_clear) { _, _ ->
                    lifecycleScope.launch {
                        val freed = withContext(Dispatchers.IO) {
                            WebViewEngine.deleteDownloads(this@MainActivity)
                        }
                        App.toast(getString(R.string.webview_engine_cleared, freed))
                    }
                }
                setOnDismissListener {
                    isMenuVisible = false
                    showFab(true)
                }
            }.create()
            showFullScreenDialog(dialog)
            isMenuVisible = true
        }
    }

    private fun downloadWebViewEngine(
        entry: WebViewEngine.CatalogEntry,
        selection: WebViewEngine.Selection
    ) {
        val pad = dp2px(this, 24f)
        val status = TextView(this).apply {
            text = getString(R.string.webview_engine_downloading, entry.label, 0)
        }
        val bar = LinearProgressIndicator(this).apply {
            max = 100
            setPadding(0, pad / 2, 0, 0)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(status)
            addView(bar)
        }
        lateinit var job: kotlinx.coroutines.Job
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.webview_engine_menu)
            .setView(content)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> job.cancel() }
            .create()
        showFullScreenDialog(dialog)
        job = lifecycleScope.launch {
            try {
                WebViewEngine.download(this@MainActivity, entry) { prc ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (prc < 0) {
                            status.text = getString(R.string.webview_engine_unpacking, entry.label)
                            bar.isIndeterminate = true
                        } else {
                            status.text = getString(R.string.webview_engine_downloading, entry.label, prc)
                            bar.setProgressCompat(prc, true)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "WebView engine download", e)
                App.toast(getString(R.string.webview_engine_download_failed, e.message ?: e.javaClass.simpleName))
                return@launch
            } finally {
                dialog.dismiss()
            }
            applyWebViewEngine(selection)
        }
    }

    /**
     * Запоминает движок и предлагает перезапуск: в работающем процессе его не сменить.
     * Данные страницы выгружаются сразу (WebDataMigration) — новый движок загрузит их при
     * запуске; перед перезапуском — ещё раз, чтобы попали и последние изменения.
     */
    private fun applyWebViewEngine(selection: WebViewEngine.Selection) {
        WebDataMigration.export(this, browser, WebViewEngine.runningKey) { ok ->
            if (!ok) Log.w(TAG, "WebView data export failed, the new engine starts with its own data")
            WebViewEngine.select(this, selection)
            showWebViewEngineRestartDialog(selection)
        }
    }

    private fun showWebViewEngineRestartDialog(selection: WebViewEngine.Selection) {
        val name = selection.label.ifEmpty { getString(R.string.webview_engine_system_short) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.webview_engine_restart_title)
            .setMessage(getString(R.string.webview_engine_restart_message, name))
            .setPositiveButton(R.string.webview_engine_restart) { _, _ ->
                WebDataMigration.export(this, browser, WebViewEngine.runningKey) {
                    WebViewEngine.restartApp(this)
                }
            }
            .setNegativeButton(R.string.webview_engine_later, null)
            .create()
        showFullScreenDialog(dialog)
    }

    /** Меню → «Очистить кэш постеров»: картинки TMDB на диске (browser/ImageCache). */
    private fun clearImageCache() {
        lifecycleScope.launch {
            val freed = withContext(Dispatchers.IO) { ImageCache.clear() }
            App.toast(
                if (freed > 0) getString(
                    R.string.image_cache_cleared,
                    Formatter.formatShortFileSize(this@MainActivity, freed)
                ) else getString(R.string.image_cache_empty)
            )
        }
    }

    /** «Обновить каналы» из меню: раньше молчал, и не было понятно, сработало ли. */
    private fun updateChannelsNow() {
        App.toast(R.string.tv_channels_updating, false)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                Scheduler.updateContent(sync = false, force = true)
            }
            App.toast(
                when (result) {
                    true -> R.string.tv_channels_updated
                    false -> R.string.tv_channels_update_failed
                    null -> R.string.tv_channels_update_busy
                }
            )
        }
    }

    /**
     * «Проверка обновлений» из меню. Есть новая версия — тот же экран, что при запуске;
     * нет — говорим об этом (сам экран в этом случае молча закрывается).
     */
    private fun checkForUpdatesNow() {
        App.toast(R.string.update_checking, false)
        lifecycleScope.launch {
            when (withContext(Dispatchers.IO) { Updater.checkOrNull() }) {
                true -> startActivity(Intent(this@MainActivity, UpdateActivity::class.java))
                false -> App.toast(getString(R.string.update_latest, BuildConfig.VERSION_NAME))
                null -> App.toast(R.string.update_check_failed)
            }
        }
    }

    fun showUrlInputDialog(msg: String = "") {
        val mainActivity = this
        urlAdapter = UrlAdapter(mainActivity)
        val inputManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager

        @SuppressLint("InflateParams")
        // Inflate the dialog view
        val view = layoutInflater.inflate(R.layout.dialog_input_url, null, false)
        val tilt = view.findViewById<TextInputLayout>(R.id.tiltLampaUrl)
        val input = view.findViewById<AutoCompleteTV>(R.id.etLampaUrl)

        // Build the dialog
        val builder = AlertDialog.Builder(mainActivity).apply {
            setTitle(R.string.input_url_title)
            setView(view)
            setPositiveButton(R.string.save) { _, _ -> handleSaveButtonClick(input) }
            setNegativeButton(R.string.cancel) { di, _ -> handleCancelButtonClick(di) }
            setNeutralButton(R.string.migrate) { _, _ -> } // Override later
        }

        // Show the dialog
        val dialog = builder.create()
            .apply {
                window?.apply {
                    // top position (no keyboard overlap)
                    attributes = attributes.apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        verticalMargin = 0.1F
                    }
                    // Automatically show the keyboard
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
                }
            }

        showFullScreenDialog(dialog)

        // Set up the input field
        setupInputField(input, tilt, msg, dialog, inputManager)

        // Set up the migrate button
        dialog.getButton(BUTTON_NEUTRAL).setOnClickListener {
            handleMigrateButtonClick(dialog)
        }
    }

    // Helper function to set up the input field
    private fun setupInputField(
        input: AutoCompleteTV?,
        tilt: TextInputLayout?,
        msg: String,
        dialog: AlertDialog?,
        inputManager: InputMethodManager
    ) {
        input?.apply {
            setText(LAMPA_URL.ifEmpty { "http://torrstream.online" })
            if (msg.isNotEmpty()) {
                tilt?.isErrorEnabled = true
                tilt?.error = msg
            }
            setAdapter(urlAdapter)
            // Handle popup and overlayed buttons visibility
            onPopupVisibilityChanged = { isOverlay ->
                try {
                    dialog?.apply {
                        if (isOverlay) {
                            getButton(BUTTON_NEUTRAL)?.visibility = View.INVISIBLE
                            getButton(BUTTON_NEGATIVE)?.visibility = View.INVISIBLE
                        } else {
                            getButton(BUTTON_NEUTRAL)?.visibility = View.VISIBLE
                            getButton(BUTTON_NEGATIVE)?.visibility = View.VISIBLE
                        }
                    }
                } catch (_: Exception) {
                }
            }
            // Common setup for all API levels
            setOnItemClickListener { _, _, _, _ ->
                try {
                    dialog?.getButton(BUTTON_POSITIVE)?.requestFocus()
                } catch (_: Exception) {
                }
            }

            setOnKeyListener { view, keyCode, event ->
                try {
                    when {
                        // Handle ENTER key
                        keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP -> {
                            if (isPopupShowing) {
                                dismissDropDown()
                            }
                            if (isAmazonDev)
                                inputManager.showSoftInput(this, 0)
                            else
                                inputManager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            true
                        }
                        // Handle BACK key
                        keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP -> {
                            if (!isPopupShowing) {
                                showDropDown()
                            }
                            inputManager.hideSoftInputFromWindow(view.windowToken, 0)
                            true
                        }
                        // For other keys or action phases
                        else -> false
                    }
                } catch (_: Exception) {
                    false
                }
            }

            setOnEditorActionListener { _, actionId, _ ->
                try {
                    when (actionId) {
                        EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_DONE -> {
                            inputManager.hideSoftInputFromWindow(windowToken, 0)
                            dialog?.getButton(BUTTON_POSITIVE)?.requestFocus()
                            true
                        }

                        else -> false
                    }
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    // Helper function to handle the save button click
    private fun handleSaveButtonClick(input: AutoCompleteTV?) {
        LAMPA_URL = input?.text.toString()
        if (isValidUrl(LAMPA_URL)) {
            Log.d(TAG, "URL '$LAMPA_URL' is valid")
            if (appUrl != LAMPA_URL) {
                appUrl = LAMPA_URL
                addUrlHistory(LAMPA_URL)
                browser?.loadUrl(LAMPA_URL)
                App.toast(R.string.change_url_press_back)
            } else {
                browser?.loadUrl(LAMPA_URL) // Reload current URL
            }
        } else {
            Log.d(TAG, "URL '$LAMPA_URL' is invalid")
            App.toast(R.string.invalid_url)
            showUrlInputDialog()
        }
        // hideSystemUI()
    }

    // Helper function to handle the cancel button click
    private fun handleCancelButtonClick(dialog: DialogInterface) {
        dialog.cancel()
        if (LAMPA_URL.isEmpty() && appUrl.isEmpty()) {
            appExit()
        } else {
            LAMPA_URL = appUrl
            // hideSystemUI()
        }
    }

    private fun addProgressIndicatorToDialog(dialog: AlertDialog) {
        // Access the dialog's root view
        val rootView = dialog.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
        // Create a LinearProgressIndicator
        progressIndicator = LinearProgressIndicator(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isIndeterminate = true // Set to indeterminate mode
            trackCornerRadius = dp2px(dialog.context, 2.0F)
            trackThickness = dp2px(dialog.context, 4.0F)
            visibility = LinearProgressIndicator.VISIBLE // Make it visible by default
        }
        // Add the progress indicator to the dialog's layout
        if (rootView is LinearLayout) {
            // rootView.addView(progressIndicator) // Add at the bottom
            rootView.addView(progressIndicator, 0) // Add at the top of the layout
        } else {
            // If the root view is not a LinearLayout, wrap it in a new LinearLayout
            val newLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            // Remove the rootView from its current parent (if it has one)
            (rootView?.parent as? ViewGroup)?.removeView(rootView)
            // Add the progress indicator and the existing rootView to the new layout
            newLayout.addView(progressIndicator) // Add to top
            newLayout.addView(rootView)
            // Set the new layout as the dialog's content view
            dialog.window?.setContentView(newLayout)
        }
    }

    // Function to control the visibility of the progress indicator
    private fun setProgressIndicatorVisibility(isVisible: Boolean) {
        if (::progressIndicator.isInitialized) {
            progressIndicator.visibility =
                if (isVisible) LinearProgressIndicator.VISIBLE else LinearProgressIndicator.GONE
        }
    }

    private fun handleMigrateButtonClick(dialog: AlertDialog) {
        // Add a LinearProgressIndicator to the dialog
        addProgressIndicatorToDialog(dialog)
        // Show the migrate progress
        setProgressIndicatorVisibility(true)
        lifecycleScope.launch {
            dumpStorage { callback ->
                setProgressIndicatorVisibility(false) // Hide the progress indicator
                if (callback.contains(JS_SUCCESS, true)) { // .trim().removeSurrounding("\"")
                    Log.d(TAG, "handleMigrateButtonClick: dumpStorage completed - $callback")
                    this@MainActivity.migrate = true
                    val input = dialog.findViewById<AutoCompleteTV>(R.id.etLampaUrl)
                    handleSaveButtonClick(input)
                    dialog.dismiss()
                } else {
                    Log.e(TAG, "handleMigrateButtonClick: dumpStorage failed - $callback")
                    // try use backup on Error
                    if (loadFromBackup(Prefs.STORAGE_PREFERENCES)) {
                        Log.d(TAG, "handleMigrateButtonClick: do migrate from backup")
                        this@MainActivity.migrate = true
                        val input = dialog.findViewById<AutoCompleteTV>(R.id.etLampaUrl)
                        handleSaveButtonClick(input)
                        dialog.dismiss()
                    } else App.toast(R.string.settings_migrate_fail)
                }
            }
        }
    }

    // Helper function to validate URLs
    private fun isValidUrl(url: String): Boolean {
        return URL_PATTERN.matcher(url).matches()
    }

    fun appExit() {
        browser?.apply {
            clearCache(true)
            destroy()
        }
        finishAffinity() // exitProcess(1)
    }

    fun setPlayerPackage(packageName: String, isIPTV: Boolean) {
        SELECTED_PLAYER = packageName.lowercase(Locale.getDefault())
        if (isIPTV)
            tvPlayer = SELECTED_PLAYER!!
        else
            appPlayer = SELECTED_PLAYER!!
    }

    @SuppressLint("InflateParams")
    fun runPlayer(jsonObject: JSONObject) {
        logDebug("runPlayer(jsonObject) - add lampaActivity to params")
        runPlayer(jsonObject, "", lampaActivity)
    }

    fun displaySpeechRecognizer() {
        if (VERSION.SDK_INT < 18) {
            if (!SpeechRecognizer.isRecognitionAvailable(baseContext)) {
                logDebug("SpeechRecognizer not available!")
            } else {
                logDebug("SpeechRecognizer available!")
            }
            // Create an intent that can start the Speech Recognizer activity
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            // This starts the activity and populates the intent with the speech text.
            try {
                speechLauncher.launch(intent)
            } catch (_: Exception) {
                App.toast(R.string.not_found_speech, false)
            }
        } else {
            verifyMicPermissions(this)

            var dialog: AlertDialog? = null
            val view = layoutInflater.inflate(R.layout.dialog_search, null, false)
            val etSearch = view.findViewById<AppCompatEditText?>(R.id.etSearchQuery)
            val btnVoice = view.findViewById<AppCompatImageButton?>(R.id.btnVoiceSearch)
            val inputManager =
                getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager

            etSearch?.apply {
                setOnClickListener {
                    if (isAmazonDev)
                        inputManager?.showSoftInput(this, 0)
                    else
                        inputManager?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                }
                imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            }?.setOnEditorActionListener(TextView.OnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    dialog?.getButton(BUTTON_POSITIVE)?.performClick()
                    return@OnEditorActionListener true
                }
                false
            })

            btnVoice?.apply {
                val context = this.context
                if (!hasMicPermissions(context)) {
                    this.isEnabled = false
                    etSearch?.requestFocus()
                } else {
                    this.isEnabled = true
                }
                setOnClickListener {
                    val dots = view.findViewById<LinearLayout>(R.id.searchDots)
                    val progress = view.findViewById<SpeechProgressView>(R.id.progress)
                    val heights = intArrayOf(40, 56, 38, 55, 35)
                    progress.setBarMaxHeightsInDp(heights)
                    if (hasMicPermissions(context)) {
                        etSearch?.hint = context.getString(R.string.search_voice_hint)
                        btnVoice.visibility = View.GONE
                        dots?.visibility = View.VISIBLE
                    } else {
                        App.toast(R.string.search_requires_record_audio)
                        btnVoice.visibility = View.VISIBLE
                        dots?.visibility = View.GONE
                        etSearch?.hint = context.getString(R.string.search_is_empty)
                        etSearch?.requestFocus()
                    }
                    // start Speech
                    startSpeech(
                        getString(R.string.search_voice_hint),
                        progress
                    ) { result, final, success ->
                        etSearch?.hint = ""
                        etSearch?.setText(result)
                        if (final) {
                            btnVoice.visibility = View.VISIBLE
                            dots?.visibility = View.GONE
                        }
                        if (final && success) {
                            dialog?.getButton(BUTTON_POSITIVE)?.requestFocus() //.performClick()
                        }
                    }
                }
            }

            dialog = AlertDialog.Builder(this)
                .setView(view)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    dialog?.dismiss()
                    val query = etSearch.text.toString()
                    if (query.isNotEmpty()) {
                        runVoidJsFunc(
                            "window.voiceResult",
                            "'" + query.replace("'", "\\'") + "'"
                        )
                    } else { // notify user
                        App.toast(R.string.search_is_empty)
                    }
                }
                .create()
                .apply {
                    window?.apply {
                        // top position (no keyboard overlap)
                        attributes = attributes.apply {
                            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                            verticalMargin = 0.1F
                        }
                    }
                }
            // show fullscreen dialog
            showFullScreenDialog(dialog)
            // run voice search
            btnVoice?.performClick()
        }
    }

    @Suppress("DEPRECATION")
    private fun showFullScreenDialog(dialog: AlertDialog?) {
        dialog?.apply {
            // Set the dialog to be not focusable initially
            window?.setFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            )
            if (VERSION.SDK_INT < Build.VERSION_CODES.R) {
                // Use systemUiVisibility for older APIs
                window?.decorView?.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or if (VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                } else {
                    0
                })
                // make navbar translucent
                if (VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    window?.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
                }
            }
            // Кнопка-псевдоним «Назад» закрывает окно, как системная (см. dispatchKeyEvent).
            // Окно назначения кнопки ставит свой обработчик поверх этого.
            setOnKeyListener { d, _, event ->
                RemoteKeys.toBack(this@MainActivity, event)
                    ?.let { (d as android.app.Dialog).dispatchKeyEvent(it) } ?: false
            }
            // Show the dialog
            show()
            // Ensure the window is ready before accessing WindowInsetsController
            window?.decorView?.let { decorView ->
                if (VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // Use WindowInsetsController for API 30+
                    decorView.viewTreeObserver.addOnWindowAttachListener(object :
                        ViewTreeObserver.OnWindowAttachListener {
                        override fun onWindowAttached() {
                            // Window is attached, now it's safe to access WindowInsetsController
                            decorView.windowInsetsController?.let { controller ->
                                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                                controller.systemBarsBehavior =
                                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                            }
                            // Remove the listener to avoid memory leaks
                            decorView.viewTreeObserver.removeOnWindowAttachListener(this)
                        }

                        override fun onWindowDetached() {
                            // No-op
                        }
                    })
                }
            }
            // Clear the not focusable flag after the dialog is shown
            window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    private fun startSpeech(
        msg: String,
        progress: SpeechProgressView,
        onSpeech: (result: String, final: Boolean, success: Boolean) -> Unit
    ): Boolean {
        val context = this.baseContext
        if (hasMicPermissions(context)) {
            try {
                // you must have android.permission.RECORD_AUDIO granted at this point
                Speech.init(context, packageName)?.apply {
                    val languageToLocaleMap = mapOf(
                        "ru" to "ru-RU",
                        "en" to "en-US",
                        "be" to "be-BY",
                        "uk" to "uk-UA",
                        "zh" to "zh-CN",
                        "bg" to "bg-BG",
                        "pt" to "pt-PT",
                        "cs" to "cs-CZ"
                    )
                    val langParts = appLang.split("-")
                    val langTag = if (langParts.size >= 2) {
                        "${langParts[0]}-${langParts[1]}"
                    } else {
                        languageToLocaleMap[langParts[0]] ?: appLang
                    }
                    // Optional IETF language tag (as defined by BCP 47), for example "en-US" required for
                    // https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_LANGUAGE
                    // so Locale with Country must be provided (en_US ru_RU etc)
                    val locale = if (langTag.split("-").size >= 2) Locale(
                        langTag.split("-")[0],
                        langTag.split("-")[1]
                    ) else if (langTag.isNotEmpty()) Locale(langTag) else Locale.getDefault()
                    logDebug("appLang = $appLang")
                    logDebug("langTag = $langTag")
                    logDebug("locale = $locale")
                    setLocale(locale)
                    startListening(progress, object : SpeechDelegate {
                        private var success = true
                        override fun onStartOfSpeech() {
                            Log.i("speech", "speech recognition is now active. $msg")
                        }

                        override fun onSpeechRmsChanged(value: Float) {
                            //Log.d("speech", "rms is now: $value")
                        }

                        override fun onSpeechPartialResults(results: List<String>) {
                            val str = StringBuilder()
                            for (res in results) {
                                str.append(res).append(" ")
                            }
                            Log.i(
                                "speech",
                                "partial result: " + str.toString().trim { it <= ' ' })
                            onSpeech(str.toString().trim { it <= ' ' }, false, success)
                        }

                        override fun onSpeechResult(res: String) {
                            Log.i("speech", "result: $res")
                            if (res.isEmpty())
                                success = false
                            onSpeech(res, true, success)
                        }
                    })
                }
                if (BuildConfig.DEBUG)
                    Logger.setLogLevel(Logger.LogLevel.DEBUG)
                return true
            } catch (_: SpeechRecognitionNotAvailable) {
                Log.e("speech", "Speech recognition is not available on this device!")
                App.toast(R.string.search_no_voice_recognizer)
                // You can prompt the user if he wants to install Google App to have
                // speech recognition, and then you can simply call:
                SpeechUtil.redirectUserToGoogleAppOnPlayStore(context)
                // to redirect the user to the Google App page on Play Store
            } catch (_: GoogleVoiceTypingDisabledException) {
                Log.e("speech", "Google voice typing must be enabled!")
            }
        }
        return false
    }

    // ── Голосовой ввод в строку поиска (веб: app.js, setupVoiceSearch) ──
    // Слушает SpeechRecognizer прямо в приложении, без системного окна:
    // промежуточный текст сразу появляется в строке. События уходят в
    // window.onAndroidVoiceSearch(event, text): listening / partial / result /
    // cancel / error. Нет разрешения на микрофон или службы распознавания —
    // системное окно RecognizerIntent.

    fun startVoiceSearch() {
        if (hasMicPermissions(this)) listenVoiceSearch()
        else micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    /**
     * Хватит слушать: строка получит то, что успели разобрать. Движок
     * отбрасывает стоп раньше чем через 1,2 с после старта — тогда повторяем.
     */
    fun stopVoiceSearch(retry: Boolean = true) {
        val speech = try {
            Speech.getInstance()
        } catch (_: Exception) {
            null
        }
        if (speech == null || !speech.isListening) {
            voiceSearchEvent("cancel")
            return
        }
        speech.stopListening()
        if (retry && speech.isListening) lifecycleScope.launch {
            delay(1300)
            if (speech.isListening) speech.stopListening()
        }
    }

    private fun isVoiceSearchListening() = try {
        Speech.getInstance().isListening
    } catch (_: Exception) {
        false
    }

    /** Движок распознавания, который помнит код последней ошибки. */
    private class VoiceSearchEngine : BaseSpeechRecognitionEngine() {
        @Volatile
        var lastError = 0

        override fun onError(code: Int) {
            lastError = code
            super.onError(code)
        }
    }

    private var voiceEngine: VoiceSearchEngine? = null

    private fun voiceSpeech(): Speech {
        val existing = try {
            Speech.getInstance()
        } catch (_: IllegalStateException) {
            null
        }
        if (existing != null) return existing
        val engine = VoiceSearchEngine()
        voiceEngine = engine
        return Speech.init(baseContext, packageName, DummyOnInitListener(), engine, BaseTextToSpeechEngine())
    }

    /**
     * Почему распознавание закончилось ничем. Движок на любой ошибке отдаёт
     * пустой итог, а «не разобрал речь» и «нет связи со службой» — разные
     * вещи: во втором случае повторять бесполезно. null — просто не разобрал.
     */
    private fun voiceSearchErrorText(code: Int): String? = when (code) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER -> getString(R.string.voice_search_error_network)
        SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            getString(R.string.voice_search_error_mic)
        else -> null
    }

    private fun listenVoiceSearch() {
        val speech = try {
            voiceSpeech()
        } catch (e: Exception) {
            Log.e("speech", "Speech init failed", e)
            null
        }
        if (speech == null) {
            recognizeVoiceSearchByIntent()
            return
        }
        if (speech.isListening) return
        speech.setLocale(voiceSearchLocale())
        voiceEngine?.lastError = 0
        try {
            speech.startListening(object : SpeechDelegate {
                override fun onStartOfSpeech() = voiceSearchEvent("listening")

                override fun onSpeechRmsChanged(value: Float) {}

                override fun onSpeechPartialResults(results: List<String>) =
                    voiceSearchEvent("partial", results.joinToString(" ").trim())

                override fun onSpeechResult(result: String) {
                    val error = voiceEngine?.lastError ?: 0
                    val errorText = if (result.isBlank()) voiceSearchErrorText(error) else null
                    if (errorText != null) voiceSearchEvent("error", errorText)
                    else voiceSearchEvent("result", result.trim())
                }
            })
        } catch (_: SpeechRecognitionNotAvailable) {
            recognizeVoiceSearchByIntent()
            return
        } catch (_: GoogleVoiceTypingDisabledException) {
            recognizeVoiceSearchByIntent()
            return
        }
        // Движок молча отбивает старт чаще раза в 1,2 с — кнопку отпускаем
        if (!speech.isListening) voiceSearchEvent("cancel")
    }

    private fun recognizeVoiceSearchByIntent() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceSearchLocale().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.search_voice_hint))
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        try {
            voiceSearchByIntent = true
            speechLauncher.launch(intent)
        } catch (_: Exception) {
            voiceSearchByIntent = false
            voiceSearchEvent("error", getString(R.string.search_no_voice_recognizer))
        }
    }

    /**
     * Язык распознавания. Интерфейс русский, и названия ищутся по-русски,
     * поэтому русский — кроме устройств на украинском, белорусском и казахском.
     */
    private fun voiceSearchLocale(): Locale = when (Locale.getDefault().language) {
        "uk" -> Locale("uk", "UA")
        "be" -> Locale("be", "BY")
        "kk" -> Locale("kk", "KZ")
        else -> Locale("ru", "RU")
    }

    // Колбэки движка приходят и из его таймера, а WebView — только из UI-потока
    private fun voiceSearchEvent(event: String, text: String = "") = runOnUiThread {
        runVoidJsFunc(
            "window.onAndroidVoiceSearch",
            JSONObject.quote(event) + ", " + JSONObject.quote(text)
        )
    }

    private fun showFab(show: Boolean = true) {
        val fab: FloatingActionButton? = findViewById(R.id.fab)
        if (show && !isTvBox) {
            fab?.show()
            lifecycleScope.launch {
                delay(15000)
                fab?.hide()
            }
        } else
            fab?.hide()
    }

    private fun setupFab() { // FAB
        val fab: FloatingActionButton? = findViewById(R.id.fab)
        fab?.apply {
            setImageDrawable(
                AppCompatResources.getDrawable(
                    context,
                    R.drawable.lampa_logo_round
                )
            )
            customSize = dp2px(context, 32f)
            setMaxImageSize(dp2px(context, 30f))
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    R.color.lampa_background
                )
            )
            setOnClickListener {
                showMenuDialog()
                showFab(false)
            }
        }
        if (!isMenuVisible) {
            showFab(true)
        }
    }

    fun runVoidJsFunc(funcName: String, params: String) {
        if (browserInitComplete && loaderDismissed) {
            logDebug("runVoidJsFunc $funcName")
            val js = ("(function(){"
                    + "try {"
                    + funcName + "(" + params + ");"
                    + "return '${JS_SUCCESS}';"
                    + "} catch (e) {"
                    + "return '${JS_FAILURE}: ' + e.message;"
                    + "}"
                    + "})();")
            browser?.evaluateJavascript(
                js
            ) { r: String ->
                Log.i(
                    "runVoidJsFunc",
                    "$funcName($params) Result $r"
                )
            }
        } else {
            logDebug("runVoidJsFunc add to delayedVoidJsFunc $funcName")
            delayedVoidJsFunc.add(listOf(funcName, params))
        }
    }

    /**
     *  AI roxxx
     */

    @SuppressLint("InflateParams")
    fun runPlayer(jsonObject: JSONObject, launchPlayer: String = "", activity: String? = null) {
        try {
            val playActivity = activity?.takeIf { it.isNotEmpty() } ?: lampaActivity
            val videoUrl = jsonObject.optString("url").takeIf { it.isNotBlank() } ?: run {
                App.toast(R.string.invalid_url, true)
                return
            }

            // Pre-compute frequently used values
            val isIPTV = jsonObject.optBoolean("iptv", false)
            val isLIVE = jsonObject.optBoolean("need_check_live_stream", false)
            val isContinueWatch = jsonObject.optBoolean("from_state", false)
            // Nothing chosen yet (fresh install) means the built-in player: the app is meant to
            // work on its own, without the user having to install a separate player first.
            val selectedPlayer = launchPlayer.takeIf { it.isNotBlank() }
                ?: (if (isIPTV || isLIVE) tvPlayer else appPlayer)?.takeIf { it.isNotBlank() }
                ?: INTERNAL_PLAYER
            val videoTitle =
                jsonObject.optString("title", if (isIPTV) "LAMPA TV" else "LAMPA video")
            val card = getCardFromActivity(playActivity)

            // Headers handling
            var headers = prepareHeaders(jsonObject)

            val state = if (isContinueWatch && card != null) {
                // Get most recent state for card
                playerStateManager.findStateByCard(card)?.also {
                    headers = getHeadersFromState(it) ?: headers
                }
            } else {
                // Create new state
                val queue = try {
                    when {
                        // auto_next=false (веб: «Переключать серии автоматически» выключено):
                        // встроенный плеер список серий получает, но сам их не листает;
                        // внешним этого не сказать — им одна серия
                        jsonObject.has("playlist") && playerAutoNext &&
                                (jsonObject.optBoolean("auto_next", true) ||
                                        selectedPlayer.equals(INTERNAL_PLAYER, true)) ->
                            playerStateManager.convertJsonToPlaylist(jsonObject.getJSONArray("playlist"))

                        else -> listOf(playerStateManager.convertJsonToPlaylistItem(jsonObject))
                    }
                } catch (e: Exception) {
                    logDebug("Error converting playlist: ${e.message}")
                    listOf(playerStateManager.convertJsonToPlaylistItem(jsonObject))
                }
                // Запускаемого файла в списке нет — список чужой (веб прислал серии прошлого
                // сериала): играем то, что просили, а не первую серию из него
                val foundIndex = queue.indexOfFirst { it.url == videoUrl }
                val playlist = if (foundIndex >= 0) queue
                else listOf(playerStateManager.convertJsonToPlaylistItem(jsonObject))
                // safe start index
                val currentIndex = foundIndex.coerceAtLeast(0)
                // fill required extras
                val extras = mutableMapOf<String, Any>().apply {
                    put("isIPTV", isIPTV)
                    put("isLIVE", isLIVE)
                    // NOTE: it used in PlayerStateManager for state match
                    activity?.let { put("lampaActivity", it) }
                    // Store headers as raw string array to extras
                    headers?.let { put("headers_array", it.asList()) }
                    // Series name without the episode, for players that show the episode themselves
                    jsonObject.optString("title_base").takeIf { it.isNotBlank() }
                        ?.let { put(EXTRA_TITLE_BASE, it) }
                    jsonObject.optString("title_logo").takeIf { it.startsWith("http") }
                        ?.let { put(EXTRA_TITLE_LOGO, it) }
                    jsonObject.optString("title_name").takeIf { it.isNotBlank() }
                        ?.let { put(EXTRA_TITLE_NAME, it) }
                    jsonObject.optString("background").takeIf { it.startsWith("http") }
                        ?.let { put(EXTRA_BACKGROUND, it) }
                    // tmdb_id — id раздачи у веба; id — у запуска из поиска (только цифры:
                    // у карточек CUB/KP там бывают «KP_123»)
                    (jsonObject.optString("tmdb_id").takeIf { id -> id.isNotEmpty() && id.all { it.isDigit() } }
                        ?: jsonObject.optString("id").takeIf { id -> id.isNotEmpty() && id.all { it.isDigit() } })
                        ?.let { put(EXTRA_TMDB_ID, it) }
                }
                // save new state
                playerStateManager.saveState(
                    activityJson = playActivity,
                    playlist = playlist,
                    currentIndex = currentIndex,
                    currentUrl = videoUrl,
                    startIndex = currentIndex,
                    extras = extras,
                    card = card
                )
            }
            state?.let { playbackState ->
                // Built-in player: launched explicitly, so it bypasses external player resolution.
                if (selectedPlayer.equals(INTERNAL_PLAYER, true)) {
                    // "title" already has the episode baked in for external players, which cannot
                    // track a playlist. The built-in one advances the queue itself, so it takes
                    // the bare series/season name and appends the current episode as it goes.
                    val baseTitle = jsonObject.optString("title_base")
                        .takeIf { it.isNotBlank() } ?: videoTitle
                    launchInternalPlayer(playbackState, baseTitle, headers, jsonObject)
                    return
                }
                createBaseIntent(playbackState)?.let {
                    // Get available players
                    val availablePlayers =
                        getAvailablePlayers(it).takeIf { it.isNotEmpty() } ?: run {
                            App.toast(R.string.no_player_activity_found, true)
                            return
                        }
                    // Check if selected player exists
                    if (selectedPlayer != null && availablePlayers.any {
                            it.activityInfo.packageName.equals(selectedPlayer, true)
                        }) {
                        // Configure and launch the selected player
                        configurePlayerIntent(
                            it,
                            selectedPlayer,
                            videoTitle,
                            isIPTV,
                            state,
                            headers
                        )
                        // Launch Player
                        launchPlayer(it)
                    } else {
                        // Show player selection dialog
                        showPlayerSelectionDialog(availablePlayers, jsonObject, isIPTV)
                    }
                }
            }
        } catch (e: Exception) {
            logDebug("Unexpected error: ${e.message}")
        }
    }

    /**
     * Reads the web app's clientId straight out of the WebView's localStorage.
     *
     * Progress is stored per client, and that id lives only in the page. Taking it from here
     * rather than from the player payload means the built-in player keeps saving progress even
     * against an older deployment of the web app.
     */
    private fun cacheWebClientId() {
        browser?.evaluateJavascript("localStorage.getItem('clientId')") { raw ->
            val value = raw?.trim()?.removeSurrounding("\"")
                ?.takeIf { it.isNotEmpty() && it != "null" && it != "undefined" }
            if (value != null) {
                webClientId = value
                logDebug("clientId picked up from web storage")
            } else {
                Log.w(TAG, "No clientId in web storage — progress cannot be stored per client")
            }
        }
    }

    /**
     * Цвет фокуса из настроек «Внешнего вида» (localStorage uiCustomizer). Нужен встроенному
     * плееру, чтобы фокус был того же цвета, что и в интерфейсе; новый веб шлёт его сам в
     * focus_color, а этот запас — для веба, выложенного до того.
     */
    private fun cacheWebFocusColor() {
        val js = "(function(){try{return JSON.parse(localStorage.getItem('uiCustomizer')||'{}')" +
                ".focusColor||null}catch(e){return null}})()"
        browser?.evaluateJavascript(js) { raw ->
            webFocusColor = raw?.trim()?.removeSurrounding("\"")
                ?.takeIf { it.startsWith("#") }
        }
    }

    /**
     * Где искать TorrServer для канала «Мои торренты»: свой TorrServer устройства веб держит в
     * localStorage (tsLocalOnly + tsLocalConfig), адрес зрителя без учётной записи — там же
     * (userDataTorrServer), общий — в настройках клиента на сервере.
     */
    private fun cacheWebTorrServer() {
        if (VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val js = "(function(){try{var ls=localStorage;var local=ls.getItem('tsLocalOnly')==='1'?ls.getItem('tsLocalConfig'):" +
                "ls.getItem('authToken')?null:ls.getItem('userDataTorrServer');" +
                "return JSON.stringify({clientId:localStorage.getItem('clientId')," +
                "local:local})}catch(e){return null}})()"
        browser?.evaluateJavascript(js) { raw ->
            val json = try {
                // evaluateJavascript отдаёт строку JSON-литералом: "{\"clientId\":…}"
                JSONObject(JSONTokener(raw ?: return@evaluateJavascript).nextValue() as? String
                    ?: return@evaluateJavascript)
            } catch (e: JSONException) {
                return@evaluateJavascript
            }
            Channels.rememberWebTorrServer(
                json.optString("clientId").takeIf { it.isNotBlank() && it != "null" },
                json.optString("local").takeIf { it.startsWith("{") },
            )
        }
    }

    private fun getHeadersFromState(state: PlayerStateManager.PlaybackState): Array<String>? {
        return (state.extras["headers_array"] as? List<*>)?.filterIsInstance<String>()
            ?.toTypedArray()
    }

    /**
     * Starts the built-in Media3 player. It is fed through the same [resultLauncher] as the
     * external ones, so playback progress comes back the usual way.
     */
    private fun launchInternalPlayer(
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        headers: Array<String>?,
        jsonObject: JSONObject
    ) {
        val currentItem = state.currentItem ?: run {
            App.toast(R.string.invalid_url, true)
            return
        }
        val intent = Intent(this, InternalPlayerActivity::class.java).apply {
            setDataAndType(currentItem.url.toUri(), "video/*")
            putExtra(InternalPlayerActivity.Extras.TITLE, videoTitle)
            headers?.let { putExtra(InternalPlayerActivity.Extras.HEADERS, it) }
            putExtra(InternalPlayerActivity.Extras.AUTO_NEXT, jsonObject.optBoolean("auto_next", true))
            // «Автопропуск заставки и титров»: кнопка пропуска отсчитывает и пропускает сама
            putExtra(InternalPlayerActivity.Extras.AUTO_SKIP, jsonObject.optBoolean("auto_skip", false))

            when {
                playerTimeCode == "continue" -> putExtra(
                    InternalPlayerActivity.Extras.POSITION, getPlaybackPosition(state)
                )
                playerTimeCode == "again" -> putExtra(
                    InternalPlayerActivity.Extras.POSITION, 0L
                )
            }

            // Whole-series queue, so episodes roll on without returning to the web UI.
            if (state.playlist.size > 1) {
                putExtra(
                    InternalPlayerActivity.Extras.PLAYLIST_URLS,
                    state.playlist.map { it.url }.toTypedArray()
                )
                putExtra(
                    InternalPlayerActivity.Extras.PLAYLIST_TITLES,
                    state.playlist.map { it.title ?: videoTitle }.toTypedArray()
                )
                // "Серия 1 - Название" from the web UI; empty string = not known for this item
                if (state.playlist.any { !it.episodeTitle.isNullOrEmpty() }) {
                    putExtra(
                        InternalPlayerActivity.Extras.PLAYLIST_EPISODE_TITLES,
                        state.playlist.map { it.episodeTitle.orEmpty() }.toTypedArray()
                    )
                }
                putExtra(InternalPlayerActivity.Extras.PLAYLIST_INDEX, state.currentIndex)
            }

            currentItem.subtitles?.takeIf { it.isNotEmpty() }?.let { subs ->
                putExtra(
                    InternalPlayerActivity.Extras.SUBS,
                    subs.map { it.url }.toTypedArray()
                )
                putExtra(
                    InternalPlayerActivity.Extras.SUBS_NAME,
                    subs.map { it.label }.toTypedArray()
                )
            }

            // «Онлайн субтитры»: что искать для каждого элемента очереди (как PLAYLIST_URLS),
            // «» — веб не знает, что это за фильм или серия
            val onlineSubs = if (state.playlist.size > 1) state.playlist.map { it.onlineSubs.orEmpty() }
            else listOf(currentItem.onlineSubs.orEmpty())
            if (onlineSubs.any { it.isNotEmpty() }) {
                putExtra(InternalPlayerActivity.Extras.ONLINE_SUBS, onlineSubs.toTypedArray())
            }
            // Заголовок как у веб-плеера: логотип TMDB (без него — название), под ним у
            // сериала «Сезон 1 · Серия 5 · Название» — своя строка у каждого элемента очереди.
            // Старый веб ничего из этого не шлёт — плеер остаётся с прежним текстом
            jsonObject.optString("title_logo").takeIf { it.startsWith("http") }?.let {
                putExtra(InternalPlayerActivity.Extras.TITLE_LOGO, it)
            }
            jsonObject.optString("title_name").takeIf { it.isNotBlank() }?.let {
                putExtra(InternalPlayerActivity.Extras.TITLE_NAME, it)
            }
            val episodeLines = if (state.playlist.size > 1) state.playlist.map { it.episodeLine.orEmpty() }
            else listOf(currentItem.episodeLine.orEmpty())
            if (episodeLines.any { it.isNotEmpty() }) {
                putExtra(InternalPlayerActivity.Extras.EPISODE_LINES, episodeLines.toTypedArray())
            }
            // Прокси онлайн-субтитров: «http://tssubs.torrstream.online», пусто — напрямую
            jsonObject.optString("online_subs_proxy").takeIf { it.startsWith("http") }?.let {
                putExtra(InternalPlayerActivity.Extras.ONLINE_SUBS_PROXY, it)
            }

            // Skip intro/credits: the player queries the API itself per episode.
            jsonObject.optString("skip_api").takeIf { it.isNotBlank() }?.let {
                putExtra(InternalPlayerActivity.Extras.SKIP_API, it)
            }
            jsonObject.optString("tmdb_id").takeIf { it.isNotBlank() && it != "null" }?.let {
                putExtra(InternalPlayerActivity.Extras.TMDB_ID, it)
            }
            jsonObject.optInt("season", 0).takeIf { it > 0 }?.let {
                putExtra(InternalPlayerActivity.Extras.SEASON, it)
            }

            // Periodic timecode saving: without it progress only reaches the server when the
            // player exits cleanly, so a killed process loses the whole session.
            //
            // Both values are derived here when the page does not supply them, so saving does not
            // depend on the deployed version of the web app: the endpoint lives on the same host
            // the page was loaded from, and the clientId is read out of its localStorage.
            val timecodeApi = jsonObject.optString("timecode_api").takeIf { it.isNotBlank() }
                ?: LAMPA_URL.takeIf { it.isNotBlank() }?.trimEnd('/')?.plus("/api/timecode/save")
            timecodeApi?.let { putExtra(InternalPlayerActivity.Extras.TIMECODE_API, it) }

            val clientId = jsonObject.optString("client_id")
                .takeIf { it.isNotBlank() && it != "null" } ?: webClientId
            clientId?.let { putExtra(InternalPlayerActivity.Extras.CLIENT_ID, it) }

            // Без учётной записи позиции и озвучка остаются на устройстве (PlayerLocalData)
            jsonObject.optJSONObject("local_data")?.let {
                putExtra(InternalPlayerActivity.Extras.LOCAL_DATA, it.toString())
            }

            // Отчёты о сбоях плеера (откаты на libVLC и т. п.) — на сервер, с которого открыта
            // страница: по ним чиним встроенный плеер (PlaybackDiagnostics)
            val diagnosticsApi = jsonObject.optString("diagnostics_api").takeIf { it.startsWith("http") }
                ?: Uri.parse(LAMPA_URL.trim()).let { uri ->
                    if (uri.scheme.isNullOrEmpty() || uri.encodedAuthority.isNullOrEmpty()) null
                    else "${uri.scheme}://${uri.encodedAuthority}/api/diagnostics"
                }
            diagnosticsApi?.let { putExtra(InternalPlayerActivity.Extras.DIAGNOSTICS_API, it) }

            // Фокус кнопок плеера — того же цвета, что и в веб-интерфейсе
            val focusColor = jsonObject.optString("focus_color")
                .takeIf { it.startsWith("#") } ?: webFocusColor
            focusColor?.let { putExtra(InternalPlayerActivity.Extras.FOCUS_COLOR, it) }
        }
        launchPlayer(intent)
    }

    private fun createBaseIntent(
        state: PlayerStateManager.PlaybackState,
    ): Intent? {
        state.currentItem?.let { currentItem ->
            val intent = Intent(Intent.ACTION_VIEW).apply {
                data = currentItem.url.toUri()
                setDataAndType(
                    currentItem.url.toUri(),
                    /* if (currentItem.url.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else */
                    "video/*"
                )
                flags = 0 // Clear any default flags
            }
            return intent
        }
        return null
    }

    private fun getAvailablePlayers(intent: Intent): List<ResolveInfo> {
        val results = if (VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } else {
            packageManager.queryIntentActivities(intent, 0) // PackageManager.MATCH_DEFAULT_ONLY
        }
        // MATCH_ALL (and some OEM package managers even under MATCH_DEFAULT_ONLY) can return the
        // same app more than once when it declares several matching intent-filters (very common
        // for video players) — dedupe by package so it isn't listed/shown twice.
        return results
            .filterNot { info -> info.activityInfo.packageName.lowercase() in PLAYERS_BLACKLIST }
            .distinctBy { info -> info.activityInfo.packageName.lowercase() }
    }

    private fun configurePlayerIntent(
        intent: Intent,
        playerPackage: String,
        videoTitle: String,
        isIPTV: Boolean,
        state: PlayerStateManager.PlaybackState,
        headers: Array<String>? = null,
    ) {
        val position = getPlaybackPosition(state)

        when (playerPackage.lowercase()) {
            // UPlayer
            in UPLAYER_PACKAGES -> {
                configureUPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position
                )
            }
            // DDD Video Player
            in DDD_PLAYER_PACKAGES -> {
                configureDddPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    headers = headers
                )
            }
            // Just+ Player
            in JUSTPLUS_PLAYER_PACKAGES -> {
                configureJustPlusPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    headers = headers
                )
            }
            // MX Player
            in MX_PACKAGES -> {
                configureMxPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    headers = headers
                )
            }
            // MPV
            "is.xyz.mpv" -> {
                configureMpvIntent(
                    intent,
                    playerPackage,
                    state = state,
                    position,
                    headers = headers

                )
            }
            // VLC
            "org.videolan.vlc" -> {
                configureVlcIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    // headers = headers
                )
            }
            // Just Player
            "com.brouken.player" -> {
                configureBroukenPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    // headers = headers
                )
            }
            // ViMu
            in VIMU_PACKAGES -> {
                configureViMuIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    isIPTV,
                    headers = headers
                )
            }
            // Exo Variants
            in EXO_PLAYER_PACKAGES -> {
                configureExoPlayerIntent(
                    intent,
                    playerPackage,
                    state = state,
                    videoTitle,
                    position,
                    headers = headers
                )
            }
            // All others
            else -> { // Generic
                intent.setPackage(playerPackage)
                // Common title
                intent.putExtra(Intent.EXTRA_TITLE, videoTitle)
                intent.putExtra("title", videoTitle) // fallback
                // Try to add headers to unknown players as a fallback
                headers?.let { intent.putExtra("headers", it) }
                // App playback position
                when {
                    playerTimeCode == "continue" || playerTimeCode == "again" && position > 0 -> {
                        intent.putExtra("position", position.toInt())
                        // Add precise position if available from state
                        state.currentItem?.timeline?.time?.toLong()?.let {
                            intent.putExtra("precise_position", it)
                        }
                    }
                }
                // Handle quality variants if available
                state.currentItem?.quality?.takeIf { it.isNotEmpty() }?.let { qualities ->
                    intent.putExtra("quality_levels", qualities.keys.toTypedArray())
                    intent.putExtra(
                        "quality_urls",
                        qualities.values.map { it.toUri() }.toTypedArray()
                    )
                }
            }
        }
    }

    private fun prepareHeaders(jsonObject: JSONObject): Array<String>? {
        val headers = mutableListOf<String>()
        var hasHeaders = false

        // Process headers from JSON
        jsonObject.optJSONObject("headers")?.let { headersObj ->
            val keys = headersObj.keys()
            var hasCustomUserAgent = false

            while (keys.hasNext()) {
                val key = keys.next()
                when (key.lowercase(Locale.getDefault())) {
                    "user-agent" -> {
                        headers.add(key)
                        headers.add(headersObj.optString(key))
                        hasCustomUserAgent = true
                        hasHeaders = true
                    }

                    "content-length" -> continue  // Skip
                    else -> {
                        headers.add(key)
                        headers.add(headersObj.optString(key))
                        hasHeaders = true
                    }
                }
            }
            // Add default User-Agent only if not already specified
            if (!hasCustomUserAgent) {
                HttpHelper.userAgent?.let {
                    headers.add("User-Agent")
                    headers.add(it)
                    hasHeaders = true
                }
            }
        } ?: HttpHelper.userAgent?.let {  // No headers object case
            headers.add("User-Agent")
            headers.add(it)
            hasHeaders = true
        }

        return if (hasHeaders) headers.toTypedArray() else null
    }


    private fun getPlaybackPosition(state: PlayerStateManager.PlaybackState): Long {
        return if (playerTimeCode == "continue") {
            state.currentItem?.timeline?.let { timeline ->
                (timeline.time * 1000).toLong()
            } ?: state.currentPosition
        } else {
            0L
        }
    }

    // https://github.com/androidx/media/blob/release/demos/main/src/main/java/androidx/media3/demo/main/IntentUtil.java
    // https://github.com/androidx/media/blob/release/demos/main/src/main/java/androidx/media3/demo/main/PlayerActivity.java
    private fun configureExoPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        headers: Array<String>? = null
    ) {
        intent.apply {
            setPackage(playerPackage)
            putExtra("title", videoTitle)
            // putExtra("secure_uri", true)
            // headers?.let { putExtra("headers", it) }
            // Handle playback position
            when {
                playerTimeCode == "continue" && position > 0 ->
                    putExtra("position", position)

                playerTimeCode == "again" || (playerTimeCode == "continue" && position == 0L) ->
                    putExtra("position", 0L)
            }
            // Handle current video URL
            state.currentItem?.let { currentItem ->
                // Handle subtitles from state
                currentItem.subtitles?.takeIf { it.isNotEmpty() }?.let { subtitles ->
                    if (playerPackage == "com.google.android.exoplayer2.demo") {
                        putExtra(
                            "subtitle_uris", // arrayOf("http://example.com/sub.srt"))
                            subtitles.map { it.url.toUri().toString() }.toTypedArray()
                        )
                        putExtra(
                            "subtitle_labels", // arrayOf("English"))
                            subtitles.mapIndexed { index, item ->
                                item.label.takeIf { it.isNotEmpty() }
                                    ?: "Sub ${
                                        item.language?.uppercase().takeIf { !it.isNullOrEmpty() }
                                            ?: "${index + 1}"
                                    }"
                            }.toTypedArray()
                        )
                    } else { // v3 Subtitles (single track)
                        subtitles.firstOrNull()?.let { sub ->
                            putExtra("subtitle_uri", sub.url)
                            putExtra("subtitle_mime_type", "text/vtt") // Set actual MIME type
                            putExtra("subtitle_language", sub.language ?: "") // N/A
                        }
                    }
                }
            }
            // Handle playlist if available (Old format)
            if (state.playlist.size > 1) {
                if (playerPackage == "com.google.android.exoplayer2.demo") {
                    intent.putExtra(
                        "media_uris", // String[]
                        state.playlist.map { it.url.toUri().toString() }.toTypedArray()
                    )
                    intent.putExtra(
                        "media_titles", // String[]
                        state.playlist.mapIndexed { index, item ->
                            item.title ?: "Video ${index + 1}"
                        }
                            .toTypedArray()
                    )
                    intent.putExtra( // Int
                        "start_index",
                        state.currentIndex.coerceIn(0, state.playlist.size - 1)
                    )
                } else { // v3
                    // Playlist (indexed format)
                    state.playlist.forEachIndexed { index, item ->
                        intent.putExtra("uri_$index", item.url.toUri().toString())
                        intent.putExtra(
                            "title_$index",
                            item.title.takeIf { !it.isNullOrEmpty() } ?: "Video ${index + 1}")
                    }
                }
            }
        }
    }

    private fun configureDddPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        headers: Array<String>? = null
    ) {
        intent.apply {
            setPackage(playerPackage)
            putExtra("title", videoTitle)
            putExtra("return_result", true)

            // Headers
            headers?.let { putExtra("headers", it) }

            // Position
            when {
                playerTimeCode == "continue" && position > 0 ->
                    putExtra("position", position.toInt())
                playerTimeCode == "again" ->
                    putExtra("position", 0)
            }

            // Playlist Logic
            if (state.playlist.size > 1) {
                val urls = ArrayList<Uri>()
                val titles = ArrayList<String>()
                val filenames = ArrayList<String>()
                val thumbnails = ArrayList<String>()
                val subtitlesList = ArrayList<Bundle>()

                state.playlist.forEach { item ->
                    urls.add(item.url.toUri())
                    titles.add(item.title ?: "")
                    filenames.add(item.url.toUri().lastPathSegment ?: "")
                    thumbnails.add(item.thumbnail ?: "")

                    // Per-item subtitles
                    val itemSubsBundle = Bundle()
                    item.subtitles?.takeIf { it.isNotEmpty() }?.let { subs ->
                        val subUris = subs.map { it.url.toUri() }.toTypedArray()
                        val subNames = subs.map { it.label ?: "Sub" }.toTypedArray()
                        itemSubsBundle.putParcelableArray("uris", subUris)
                        itemSubsBundle.putStringArray("names", subNames)
                    }
                    subtitlesList.add(itemSubsBundle)
                }

                state.currentItem?.let { item ->
                    setDataAndType(item.url.toUri(), "video/*")
                }

                // ВАЖНО: Передаем как TypedArray (Parcelable[]), так как IntentUtils использует getParcelableArray
                putExtra("video_list", urls.toTypedArray())
                putStringArrayListExtra("video_list.name", titles)
                putStringArrayListExtra("video_list.filename", filenames)
                putStringArrayListExtra("video_list.thumbnail", thumbnails)
                // ArrayList<Bundle> передается нормально через putParcelableArrayListExtra
                putParcelableArrayListExtra("video_list.subtitles", subtitlesList)

            } else {
                // Single Video Logic
                state.currentItem?.let { item ->
                    setDataAndType(item.url.toUri(), "video/*")
                    putExtra("filename", item.url.toUri().lastPathSegment)
                    putExtra("thumbnail", item.thumbnail ?: "")

                    // Subtitles for single video
                    item.subtitles?.takeIf { it.isNotEmpty() }?.let { subs ->
                        val subUris = subs.map { it.url.toUri() }.toTypedArray()
                        val subNames = subs.map { it.label ?: "Sub" }.toTypedArray()

                        putExtra("subs", subUris)
                        putExtra("subs.name", subNames)
                    }
                }
            }
        }
    }

    // Number of scan lines a quality label denotes (e.g. "1080p" -> 1080, "4K"/"UHD" -> 2160),
    // used to sort quality variants from highest to lowest before they are sent to the player.
    private fun qualityLines(label: String?): Int {
        if (label == null) return 0
        val normalized = label.lowercase(Locale.getDefault())
        if (normalized.contains("4k") || normalized.contains("uhd")) return 2160
        return label.filter { it.isDigit() }.toIntOrNull() ?: 0
    }

    // Just+ Player Playlist API (2.1.1+, the only playlist format since 2.6.3 — `video_list` is no
    // longer read): https://github.com/just-plus-player/just-plus-player/blob/master/docs/PLAYLIST_API.md
    // Everything goes in one `playlist` Bundle; the flat single-video extras (title, position in
    // ms, headers, return_result) stay for older builds and forks that only know the MX-style launch.
    private fun configureJustPlusPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        headers: Array<String>? = null
    ) {
        val card = (state.extras[LAMPA_CARD_KEY] as? String)
            ?.let { getJson(it, LampaCard::class.java) }
        val cardImdbId = card?.imdb_id?.takeIf { it.isNotEmpty() }
        // TMDB id only: CUB/KP cards carry "KP_123" or UUIDs there, which would mislead the player.
        val cardTmdbId = card?.id?.takeIf { id -> id.isNotEmpty() && id.all { it.isDigit() } }
            ?: (state.extras[EXTRA_TMDB_ID] as? String)?.takeIf { id -> id.isNotEmpty() && id.all { it.isDigit() } }
        // Название TMDB, как у Lampa; без него — title_base веба без « · Сезон N» (Just+
        // пишет «Сезон N · Серия N» сам)
        val tmdbName = (state.extras[EXTRA_TITLE_NAME] as? String)?.takeIf { it.isNotBlank() }
        val seriesTitle = tmdbName
            ?: (state.extras[EXTRA_TITLE_BASE] as? String)
                ?.replace(Regex("""\s*·\s*Сезон\s+\d+\s*$"""), "")
                ?.takeIf { it.isNotBlank() }
            ?: (card?.name ?: card?.title)?.takeIf { it.isNotBlank() } ?: videoTitle
        // Логотип вместо названия (Just+ сам вернётся к названию, если он не загрузится)
        val logo = (state.extras[EXTRA_TITLE_LOGO] as? String)?.takeIf { it.startsWith("http") }
        val background = card?.background_image?.takeIf { it.startsWith("http") }
            ?: card?.backdrop_path?.takeIf { it.isNotEmpty() }
                ?.let { TMDB.imageUrl(it).replace("original", "w1280") }
                ?.takeIf { it.startsWith("http") }
            ?: (state.extras[EXTRA_BACKGROUND] as? String)?.takeIf { it.startsWith("http") }

        val startIndex = state.currentIndex.coerceIn(0, (state.playlist.size - 1).coerceAtLeast(0))
        val items = state.playlist.mapIndexed { index, item ->
            Bundle().apply {
                putString("uri", item.url)
                // Фильм: название TMDB, а не имя раздачи с качеством и озвучкой
                if (state.playlist.size == 1) putString("title", tmdbName ?: videoTitle)
                // Серия: своё название TMDB («Зима близко») — номер Just+ допишет сам; без
                // него — подпись веба («Серия 1 - …»), её Just+ прячет, если там только номер
                (item.episodeName ?: item.episodeTitle ?: item.title)
                    ?.takeIf { it.isNotBlank() && it != seriesTitle && (state.playlist.size > 1 || item.episodeName != null) }
                    ?.let { putString("episode_title", it) }
                item.thumbnail?.takeIf { it.startsWith("http") }?.let { putString("thumbnail", it) }
                (item.imdbId ?: cardImdbId)?.let { putString("imdb_id", it) }
                cardTmdbId?.let { putString("tmdb_id", it) }
                item.season?.let { putInt("season", it) }
                item.episode?.let { putInt("episode", it) }
                item.segments?.takeIf { it.isNotBlank() }?.let { putString("segments", it) }

                // Where the item starts: the start item from the resume choice, the others (a jump
                // from the player's episode list) from their own unfinished timeline.
                val startMs = when {
                    playerTimeCode != "continue" -> 0L
                    index == startIndex -> position
                    else -> item.timeline
                        ?.takeIf { it.percent in 1 until VIDEO_COMPLETED_DURATION_MAX_PERCENTAGE }
                        ?.let { (it.time * 1000).toLong() } ?: 0L
                }
                if (startMs > 0) putInt("position_sec", (startMs / 1000).toInt())

                item.quality?.filterValues { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let { q ->
                    val labels = q.keys.sortedByDescending { qualityLines(it) }
                    putParcelableArray("qualities", labels.map { label ->
                        Bundle().apply {
                            putString("label", label)
                            putString("uri", q.getValue(label))
                            if (q.getValue(label) == item.url) putBoolean("selected", true)
                        }
                    }.toTypedArray())
                }

                item.subtitles?.filter { it.url.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let { subs ->
                    putParcelableArray("subtitles", subs.map { sub ->
                        Bundle().apply {
                            putString("uri", sub.url)
                            sub.label.takeIf { it.isNotBlank() }?.let { putString("label", it) }
                            sub.language?.takeIf { it.isNotBlank() }?.let { putString("language", it) }
                        }
                    }.toTypedArray())
                }
            }
        }

        val playlist = Bundle().apply {
            putString("title", seriesTitle)
            logo?.let { putString("logo", it) }
            background?.let { putString("background", it) }
            putInt("start_index", startIndex)
            headers?.let { putStringArray("headers", it) }
            // The resume choice is ours (playerTimeCode): never ask again in the player.
            putBoolean("ask_resume", false)
            putParcelableArray("items", items.toTypedArray())
        }

        intent.apply {
            setPackage(playerPackage)
            state.playlist.getOrNull(startIndex)?.let { setDataAndType(it.url.toUri(), "video/*") }
            putExtra("playlist", playlist)

            // Legacy single-video launch (before 2.1.1 / forks)
            putExtra("title", videoTitle)
            putExtra("return_result", true)
            headers?.let { putExtra("headers", it) }
            when {
                playerTimeCode == "continue" && position > 0 -> putExtra("position", position.toInt())
                playerTimeCode == "again" -> putExtra("position", 0)
            }
        }
    }

    private fun handleJustPlusPlayerResult(intent: Intent, resultCode: Int, videoUrl: String) {
        if (resultCode != RESULT_OK) {
            Log.i(TAG, "Just+: no result [resultCode=$resultCode]")
            return
        }
        val endBy = intent.getStringExtra("end_by")
        val index = intent.getIntExtra("index", -1)
        if (index < 0) {
            // Refused request or closed before anything played
            Log.e(TAG, "Just+: nothing played [endBy=$endBy, error=${intent.getStringExtra("error_message")}]")
            return
        }
        intent.getStringArrayExtra("warnings")?.forEach { Log.w(TAG, "Just+ dropped: $it") }

        val pos = intent.getLongExtra("position_ms", intent.getIntExtra("position_sec", 0) * 1000L)
        val dur = intent.getLongExtra("duration_ms", intent.getIntExtra("duration_sec", 0) * 1000L)
        // The result URI may be a quality variant; resultPlayer matches those to the item too.
        val url = intent.getStringExtra("uri") ?: videoUrl

        when {
            endBy == "completion" -> {
                Log.i(TAG, "Just+: playlist completed [index=$index]")
                resultPlayer(url, pos.toInt(), dur.toInt(), true)
            }
            pos > 0 && dur > 0 -> {
                val ended = pos >= dur || isAfterEndCreditsPosition(pos, dur)
                Log.i(TAG, "Just+: stopped [index=$index, position=$pos, duration=$dur, ended=$ended]")
                resultPlayer(url, pos.toInt(), dur.toInt(), ended)
            }
            else -> Log.i(TAG, "Just+: stopped with no progress [endBy=$endBy]")
        }
    }

    private fun configureMxPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        headers: Array<String>? = null
    ) {
        intent.apply {
            component = ComponentName(
                playerPackage,
                "$playerPackage.ActivityScreen"
            )
            putExtra("title", videoTitle)
            putExtra("sticky", false)
            headers?.let { putExtra("headers", it) }
            // Handle playback position
            when {
                playerTimeCode == "continue" && position > 0 ->
                    putExtra("position", position.toInt())

                playerTimeCode == "again" || (playerTimeCode == "continue" && position == 0L) ->
                    putExtra("position", 1)
            }
            // Handle playlist from state
            if (state.playlist.isNotEmpty()) {
                val urls = state.playlist.map { it.url }
                val titles = state.playlist.mapIndexed { index, item ->
                    item.title ?: "Item ${index + 1}" // Fallback to "Item 1", "Item 2", etc.
                }

                putExtra("video_list", urls.map(Uri::parse).toTypedArray())
                putExtra("video_list.name", titles.toTypedArray())
                putExtra("video_list_is_explicit", true)
            }
            // Handle subtitles from current item
            state.currentItem?.subtitles?.takeIf { it.isNotEmpty() }?.let { subtitles ->
                val subUrls = subtitles.map { it.url }
                val subTitles = subtitles.mapIndexed { index, item ->
                    item.label.takeIf { it.isNotEmpty() } ?: "Sub ${index + 1}"
                }

                putExtra("subs", subUrls.map(Uri::parse).toTypedArray())
                putExtra("subs.name", subTitles.toTypedArray())
            }
            putExtra("return_result", true)
        }
    }

    // VLC Player configuration with state integration
    // https://code.videolan.org/videolan/vlc-android/-/blob/master/application/resources/src/main/java/org/videolan/resources/Constants.kt
    // https://code.videolan.org/videolan/vlc-android/-/blob/master/application/vlc-android/src/org/videolan/vlc/gui/video/VideoPlayerActivity.kt
    private fun configureVlcIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        // headers: Array<String>? = null
    ) {
        intent.apply {
            if (VERSION.SDK_INT > 32) {
                setPackage(playerPackage)
            } else {
                component = ComponentName(
                    playerPackage,
                    "$playerPackage.gui.video.VideoPlayerActivity"
                )
            }
            // Basic video info
            putExtra("title", videoTitle)
            // Headers
            // headers?.let { putExtra("http-headers", it) }
            // Handle playback position
            when {
                playerTimeCode == "continue" && position > 0 -> {
                    putExtra("from_start", false)
                    putExtra("position", position)
                }

                playerTimeCode == "again" || (playerTimeCode == "continue" && position == 0L) -> {
                    putExtra("from_start", true)
                    putExtra("position", 0L)
                }
            }
            // Add duration from current item's timeline if available
            // state.currentItem?.timeline?.duration?.toLong()?.let {
            //    if (it > 0) putExtra("extra_duration", it)
            // }
            // Handle subtitles from state
            // state.currentItem?.subtitles?.firstOrNull()?.let { firstSub ->
            // putExtra("subtitles_location", firstSub.url)
            // For VLC 3.5+ that supports multiple subtitles (this is for local URIs)
            // if (VERSION.SDK_INT >= 30 && state.currentItem?.subtitles?.size!! > 1) {
            //    putExtra(
            //        "subtitles_extra",
            //        state.currentItem?.subtitles?.drop(1)?.map { Uri.parse(it.url).toString() }?.toTypedArray()
            //    )
            // }
            // }
        }
    }

    // MPV Player configuration with state integration
    // https://github.com/pepeloni-away/mpv-android/blob/2b28598fd9f5ba8fd54652e3aee54b1b05ef936c/app/src/main/java/is/xyz/mpv/MPVActivity.kt#L966-L990
    private fun configureMpvIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        position: Long,
        headers: Array<String>? = null
    ) {
        intent.apply {
            setPackage(playerPackage)
            // Handle headers with MPV's required format
            headers?.let {
                val headerString = it.toList()
                    .chunked(2)
                    .joinToString("\r\n") { (k, v) -> "$k: $v" }
                putExtra("headers", headerString)
            }
            // Handle playback position
            when {
                playerTimeCode == "continue" && position > 0 ->
                    putExtra("position", position.toInt())

                playerTimeCode == "again" || (playerTimeCode == "continue" && position == 0L) ->
                    putExtra("position", 1)
            }
            // Handle subtitles from state
            state.currentItem?.subtitles?.takeIf { it.isNotEmpty() }?.let { subs ->
                // MPV can handle multiple subtitle tracks
                putExtra("subs", subs.map { it.url.toUri() }.toTypedArray()) // Parcelable[]
                // Add language information if available
                subs.mapNotNull { it.language }.takeIf { it.isNotEmpty() }?.let { langs ->
                    putExtra("subs_langs", langs.toTypedArray())
                }
            }
        }
    }

    private fun configureViMuIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        isIPTV: Boolean,
        headers: Array<String>? = null
    ) {
        val vimuVersion = getAppVersion(this, playerPackage)?.versionNumber ?: 0L
        logDebug("ViMu ($playerPackage) version $vimuVersion")
        intent.apply {
            setPackage(playerPackage)
            headers?.let { putExtra("headers", it) }
            // Handle playlist
            when {
                state.playlist.size > 1 -> {
                    state.currentItem?.url?.let { url ->
                        setDataAndType(url.toUri(), "application/vnd.gtvbox.filelist")
                        configureViMuPlaylist(this, state, vimuVersion)
                    }
                }

                !state.playlist.isEmpty() -> {
                    configureSingleViMuItem(this, state, videoTitle, isIPTV)
                }
            }
            // Handle playback position
            when (playerTimeCode) {
                "continue", "again" -> {
                    putExtra("position", position.toInt())
                    putExtra("startfrom", position.toInt())
                }

                "ask" -> {
                    putExtra("forcedirect", true)
                    putExtra("forceresume", true)
                }
            }
        }
    }

    private fun configureViMuPlaylist(
        intent: Intent,
        state: PlayerStateManager.PlaybackState,
        vimuVersion: Long
    ) {
        val urls = state.playlist.map { it.url.toUri().toString() }
        val titles = state.playlist.mapIndexed { index, item ->
            item.title ?: "Item ${index + 1}" // Fallback to "Item 1", "Item 2", etc.
        }
        val safeIndex = state.currentIndex.coerceIn(0, urls.size - 1)

        if (vimuVersion >= 799L) { // 7.99+ version
            intent.apply {
                putStringArrayListExtra("asusfilelist", ArrayList(urls))
                putStringArrayListExtra("asusnamelist", ArrayList(titles))
                putExtra("startindex", safeIndex)
            }
        } else { // Legacy version
            intent.apply {
                putStringArrayListExtra(
                    "asusfilelist",
                    ArrayList(urls.subList(safeIndex, urls.size))
                )
                putStringArrayListExtra(
                    "asusnamelist",
                    ArrayList(titles.subList(safeIndex, urls.size))
                )
            }
        }
    }

    private fun configureSingleViMuItem(
        intent: Intent,
        state: PlayerStateManager.PlaybackState,
        fallbackTitle: String,
        isIPTV: Boolean
    ) {
        state.currentItem?.let { currentItem ->
            intent.apply {
                putExtra("forcename", currentItem.title ?: fallbackTitle)
                currentItem.subtitles?.takeIf { it.isNotEmpty() }?.let { subtitles ->
                    putStringArrayListExtra(
                        "asussrtlist",
                        subtitles.map { it.url.toUri().toString() }.toCollection(ArrayList())
                    )
                }
                if (isIPTV) {
                    putExtra("forcelive", true)
                } else {
                    removeExtra("forcelive")
                }
            }
        }
    }

    private fun configureBroukenPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long,
        // headers: Array<String>? = null,
        additionalExtras: Bundle? = null
    ) {
        intent.apply {
            setPackage(playerPackage)
            putExtra("title", videoTitle)
            // headers?.let { putExtra("headers", it) }
            // Handle playback position
            when {
                playerTimeCode == "continue" || playerTimeCode == "again" -> {
                    putExtra("position", position.toInt())
                }
            }
            // Handle current media item
            state.currentItem?.let { currentItem ->
                // Handle subtitles from state
                currentItem.subtitles?.takeIf { it.isNotEmpty() }?.let { subtitles ->
                    putExtra(
                        "subs",
                        subtitles.map { it.url.toUri() }.toTypedArray()
                    ) // Parcelable[]
                    putExtra("subs.name", subtitles.mapIndexed { index, item -> // String[]
                        item.label.takeIf { it.isNotEmpty() } ?: "Sub ${index + 1}"
                    }.toTypedArray())
                    // Add language codes if available
                    // subtitles.mapNotNull { it.language }.takeIf { it.isNotEmpty() }?.let { langs ->
                    //    putExtra("subs.lang", langs.toTypedArray())
                    // }
                }
            }
            // Additional custom extras
            additionalExtras?.let { putExtras(it) }
            // Common Brouken player flags
            putExtra("return_result", true)
        }
    }

    private fun configureUPlayerIntent(
        intent: Intent,
        playerPackage: String,
        state: PlayerStateManager.PlaybackState,
        videoTitle: String,
        position: Long
    ) {
        intent.apply {
            setPackage(playerPackage)
            putExtra("title", videoTitle)
            // Handle resume/restart
            when (playerTimeCode) {
                "continue", "again" -> putExtra("resume", position)
            }
            // Check for multi-quality streams or playlist
            val hasQualityVariants = state.currentItem?.quality?.isNotEmpty() == true
            val hasPlaylist = state.playlist.size > 1
            // Handle playlists or multi-quality streams
            if (hasQualityVariants || hasPlaylist) {
                configureUPlayerPlaylist(this, videoTitle, state)
            } else {
                // Single video fallback
                state.currentItem?.let { currentItem ->
                    putExtra("video", currentItem.url)
                }
            }
        }
    }

    private fun configureUPlayerPlaylist(
        intent: Intent,
        videoTitle: String,
        state: PlayerStateManager.PlaybackState
    ) {
        // Handle quality variants from current item
        state.currentItem?.quality?.let { qualityMap ->
            if (qualityMap.isNotEmpty()) {
                intent.apply {
                    // Set Title
                    putStringArrayListExtra("titleList", arrayListOf(videoTitle))
                    // Add Quality
                    putStringArrayListExtra("videoGroupList", ArrayList(qualityMap.keys))
                    qualityMap.forEach { (key, url) ->
                        putStringArrayListExtra(key, arrayListOf(url))
                    }
                    // Find and set current index
                    val qualityIndex = qualityMap.values.indexOfFirst { url ->
                        url == state.currentItem?.url
                    }.takeIf { it != -1 } ?: 0
                    putExtra("groupPosition", qualityIndex)
                }
                return
            }
        }
        // Fallback to normal playlist handling
        if (state.playlist.size > 1) {
            // Get first item's hash from state
            val firstHash = state.playlist.firstOrNull()?.timeline?.hash ?: "0"
            if (firstHash != "0") {
                intent.putExtra("playlistTitle", firstHash)
            }

            val urls = ArrayList<String>()
            val titles = ArrayList<String>()

            state.playlist.forEach { item ->
                urls.add(item.url.toUri().toString())
                titles.add(item.title ?: "Item ${state.playlist.indexOf(item) + 1}")
            }

            intent.apply {
                putStringArrayListExtra("videoList", urls)
                putStringArrayListExtra("titleList", titles)
                putExtra("playlistPosition", state.currentIndex)
            }
        }
    }

    private fun launchPlayer(intent: Intent) {
        try {
            debugLogIntentData(TAG, intent)
            resultLauncher.launch(intent)
        } catch (e: Exception) {
            logDebug("Failed to launch player: ${e.message}")
            App.toast(R.string.no_launch_player, true)
        }
    }

    /**
     * Lets the user pick and persist a default external player without starting playback
     * (e.g. from the web settings screen's "Default player" row).
     */
    fun showChoosePlayerDialog() {
        val probeIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType("https://example.com/video.mp4".toUri(), "video/*")
        }
        val availablePlayers = withInternalPlayer(getAvailablePlayers(probeIntent))
        if (availablePlayers.isEmpty()) {
            App.toast(R.string.no_player_activity_found, true)
            return
        }
        val listAdapter = AppListAdapter(this, availablePlayers)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.select_player)
            .setAdapter(listAdapter) { d, which ->
                setPlayerPackage(listAdapter.getItemPackage(which), false)
                d.dismiss()
            }
            .create()
        showFullScreenDialog(dialog)
        dialog.listView.requestFocus()
    }

    /**
     * Puts the built-in player at the head of a chooser list. It has no intent-filter (it is not
     * offered to other apps), so it never turns up in [getAvailablePlayers] and is added by hand.
     */
    private fun withInternalPlayer(externalPlayers: List<ResolveInfo>): List<ResolveInfo> {
        val internal = try {
            packageManager.resolveActivity(Intent(this, InternalPlayerActivity::class.java), 0)
        } catch (e: Exception) {
            logDebug("Cannot resolve built-in player: ${e.message}")
            null
        }
        return listOfNotNull(internal) + externalPlayers
    }

    private fun showPlayerSelectionDialog(
        players: List<ResolveInfo>,
        jsonObject: JSONObject,
        isIPTV: Boolean
    ) {
        val mainActivity = this
        val listAdapter = AppListAdapter(mainActivity, withInternalPlayer(players))
        val playerChooser = AlertDialog.Builder(mainActivity)

        @SuppressLint("InflateParams")
        val appTitleView = LayoutInflater.from(mainActivity).inflate(R.layout.app_list_title, null)
        val switch = appTitleView.findViewById<SwitchCompat>(R.id.useDefault)
        playerChooser.setCustomTitle(appTitleView)

        playerChooser.setAdapter(listAdapter) { dialog, which ->
            val setDefaultPlayer = switch.isChecked
            val selectedPlayer = listAdapter.getItemPackage(which)

            if (setDefaultPlayer) {
                setPlayerPackage(selectedPlayer, isIPTV)
            }

            dialog.dismiss()
            runPlayer(jsonObject, selectedPlayer)
        }

        val playerChooserDialog = playerChooser.create()
        showFullScreenDialog(playerChooserDialog)
        playerChooserDialog.listView.requestFocus()
    }

    /**
     * Processes playback results and updates the player state accordingly.
     *
     * This function handles:
     * 1. Identifying the current playing item in the playlist
     * 2. Updating its playback position and completion status
     * 3. Marking previous items as completed (if auto-next is enabled)
     * 4. Sending timeline updates to the UI
     * 5. Sending updates to WatchNext channel on Android TV
     * 6. Clearing state when playback ends
     *
     * @param endedVideoUrl The URL of the video that ended playback (may be blank/null for current item)
     * @param positionMillis The current playback position in milliseconds
     * @param durationMillis The total duration of the media in milliseconds
     * @param ended Boolean indicating whether playback has fully completed
     *
     */
    private fun resultPlayer(
        endedVideoUrl: String,
        positionMillis: Int,
        durationMillis: Int,
        ended: Boolean
    ) {
        // Skip invalid updates where position and duration are 0 but playback hasn't ended
        if (!ended && positionMillis == 0 && durationMillis == 0) {
            logDebug("Skipping invalid update - zero position/duration for non-ended playback")
            return
        }
        lifecycleScope.launch {
            // Get current state and resolve which video URL we're processing
            val currentState = playerStateManager.getState(lampaActivity)
            val videoUrl = endedVideoUrl.takeUnless { it.isBlank() || it == "null" }
                ?: currentState.currentUrl
                ?: return@launch  // Exit if no valid URL found
            // Find and update the current playlist item
            val (updatedPlaylist, foundIndex) = updateCurrentPlaylistItem(
                currentState.playlist,
                videoUrl,
                positionMillis,
                durationMillis,
                ended
            ) ?: return@launch  // Exit if current item not found
            // Persist the updated state
            playerStateManager.saveState(
                activityJson = lampaActivity,
                playlist = updatedPlaylist,
                currentIndex = foundIndex,
                currentUrl = videoUrl,
                currentPosition = positionMillis.toLong(),
                startIndex = currentState.startIndex, // Maintain original starting point
                extras = currentState.extras // Don't loose extras
            )
            // Handle automatic marking of previous items as complete
            if (playerAutoNext) {
                updatePreviousItemsCompletion(
                    updatedPlaylist,
                    currentState.startIndex,
                    foundIndex
                )
            }
            // Notify UI of current item's timeline update
            updatedPlaylist[foundIndex].timeline?.let { timeline ->
                runVoidJsFunc(
                    "Lampa.Timeline.update",
                    playerStateManager.convertTimelineToJsonString(timeline)
                )
            }
            // Update PlayNext (must finish before clearState)
            // Critical section - ensure ordering
            if (ended) {
                val updateJob = launch(Dispatchers.Default) {
                    updatePlayNext(true) // Runs in background
                }
                updateJob.join() // Wait for completion before clearing state
                playerStateManager.clearState(lampaActivity)
            } else {
                launch(Dispatchers.Default) {
                    updatePlayNext(false) // Fire-and-forget for non-ended case
                }
            }
        }
    }

    /**
     * Updates the current playing item in the playlist and returns the modified playlist with found index
     */
    private fun updateCurrentPlaylistItem(
        playlist: List<PlayerStateManager.PlaylistItem>,
        videoUrl: String,
        positionMillis: Int,
        durationMillis: Int,
        ended: Boolean
    ): Pair<MutableList<PlayerStateManager.PlaylistItem>, Int>? {
        val updatedPlaylist = playlist.toMutableList()
        val foundIndex =
            updatedPlaylist.indexOfFirst { isCurrentPlaybackItem(it, videoUrl) }.takeIf { it >= 0 }
                ?: return null

        updatedPlaylist[foundIndex] = createUpdatedPlaylistItem(
            item = updatedPlaylist[foundIndex],
            positionMillis = positionMillis,
            durationMillis = durationMillis,
            ended = ended
        )

        return updatedPlaylist to foundIndex
    }

    /**
     * Marks items as completed from startIndex to currentIndex-1 (excludes current item)
     * and sends timeline updates for each marked item
     */
    private fun updatePreviousItemsCompletion(
        playlist: MutableList<PlayerStateManager.PlaylistItem>,
        startIndex: Int,
        currentIndex: Int
    ) {
        getCompletionRange(startIndex, currentIndex, playlist.lastIndex).forEach { index ->
            playlist[index] = createCompletedPlaylistItem(playlist[index])

            playlist[index].timeline?.let { timeline ->
                runVoidJsFunc(
                    "Lampa.Timeline.update",
                    playerStateManager.convertTimelineToJsonString(timeline)
                )
                logDebug("Marked item $index as completed (100%)")
            }
        }
    }

    /**
     * Creates a range of indices to mark as completed (startIndex to currentIndex-1)
     */
    private fun getCompletionRange(
        startIndex: Int,
        currentIndex: Int,
        lastValidIndex: Int
    ): IntRange {
        val safeStart = startIndex.coerceIn(0, lastValidIndex)
        val safeEnd = currentIndex.coerceIn(0, lastValidIndex)

        return if (safeStart <= safeEnd) {
            safeStart until safeEnd  // Excludes currentIndex
        } else {
            safeEnd + 1..safeStart   // Reverse range, excludes currentIndex
        }
    }

    /**
     * Creates a new playlist item with updated timeline
     */
    private fun createUpdatedPlaylistItem(
        item: PlayerStateManager.PlaylistItem,
        positionMillis: Int,
        durationMillis: Int,
        ended: Boolean
    ): PlayerStateManager.PlaylistItem {
        val percent = if (durationMillis > 0) (positionMillis * 100 / durationMillis) else 100
        return item.copy(
            timeline = PlayerStateManager.PlaylistItem.Timeline(
                hash = item.timeline?.hash ?: "0",
                time = if (ended) 0.0 else positionMillis / 1000.0,
                duration = if (ended) 0.0 else durationMillis / 1000.0,
                percent = if (ended) 100 else percent
            )
        )
    }

    /**
     * Creates a playlist item marked as 100% completed
     */
    private fun createCompletedPlaylistItem(item: PlayerStateManager.PlaylistItem): PlayerStateManager.PlaylistItem {
        return item.copy(
            timeline = PlayerStateManager.PlaylistItem.Timeline(
                hash = item.timeline?.hash ?: "0",
                time = 0.0, // item.timeline?.duration ?: 0.0,
                duration = 0.0, // item.timeline?.duration ?: 0.0,
                percent = 100
            )
        )
    }

    /**
     * Determines if a playlist item matches the currently playing video URL.
     */
    private fun isCurrentPlaybackItem(
        item: PlayerStateManager.PlaylistItem,
        videoUrl: String
    ): Boolean {
        val normalizedInputUrl = videoUrl.toUri().toString()

        return item.url.toUri().toString() == normalizedInputUrl ||
                item.quality?.values?.any { qualityUrl ->
                    qualityUrl.isNotEmpty() && qualityUrl.toUri()
                        .toString() == normalizedInputUrl
                } == true
    }

    private fun getCardFromActivity(activityJson: String?): LampaCard? {
        return try {
            JSONObject(activityJson ?: return null)
                .optJSONObject("movie")
                ?.let { movieObj ->
                    getJson(movieObj.toString(), LampaCard::class.java)?.apply {
                        fixCard()
                    }
                }
        } catch (e: JSONException) {
            logDebug("Invalid activity JSON: ${e.message}")
            null
        }
    }

    /**
     * Updates Watch Next on Android TV.
     */
    private suspend fun updatePlayNext(ended: Boolean) = withContext(Dispatchers.Default) {
        if (!isTvContentProviderAvailable) return@withContext
        try {
            val card = getCardFromActivity(lampaActivity) ?: return@withContext
            // Get current playback state
            // val state = playerStateManager.getState(lampaActivity)
            // Get state by matching card (must be added with saveState!)
            val state = playerStateManager.findStateByCard(card) ?: return@withContext
            // playerStateManager.debugKeyMatching(lampaActivity)
            when {
                ended -> { // Case 1: Playback ended - remove from Continue Watching
                    logDebug("PlayNext: remove ${card.id} and clearState [ended]")
                    WatchNext.removeContinueWatch(state)
                }
                // Case 2: Valid ongoing playback - update Continue Watching
                state.currentItem != null && !state.isEnded -> {
                    logDebug("PlayNext: Updating ${card.id}")
                    WatchNext.addLastPlayed(card, state)
                }

                else -> { // Case 3: No valid state - just log
                    logDebug("PlayNext: No valid playback state for ${card.id}")
                }
            }
        } catch (e: Exception) {
            logDebug("Error in updatePlayNext: ${e.javaClass.simpleName} - ${e.message}")
        }
    }
}
