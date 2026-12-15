package my.torrstream.app.helpers

import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.google.gson.Gson
import my.torrstream.app.App
import my.torrstream.app.BuildConfig
import my.torrstream.app.tmdb.TMDB
import java.util.Locale
import androidx.core.content.edit

object Prefs {

    // Constants for SharedPreferences keys
    const val APP_PREFERENCES = "settings"
    const val STORAGE_PREFERENCES = "storage"
    private const val APP_LAST_PLAYED = "last_played"
    private const val APP_URL = "url"
    private const val APP_URL_HISTORY = "lampa_history"
    private const val APP_PLAYER = "player"
    private const val IPTV_PLAYER = "iptv_player"
    private const val LAMPA_SOURCE = "source"
    private const val APP_LANG = "lang"
    private const val TMDB_API_KEY = "tmdb_api_url"
    private const val TMDB_IMG_KEY = "tmdb_image_url"
    private const val MIGRATE_KEY = "migrate"
    private const val PLAYER_CLOCK_KEY = "player_clock"
    private const val PLAYER_BUFFER_KEY = "player_buffer_mb"
    private const val PLAYER_DECODER_KEY = "player_decoder"
    private const val PLAYER_ENGINE_KEY = "player_engine"
    private const val PLAYER_AUDIO_KEY = "player_audio"
    private const val PLAYER_AUDIO_DECODER_KEY = "player_audio_decoder"
    private const val PLAYER_NIGHT_MODE_KEY = "player_night_mode"
    private const val PLAYER_SUBTITLE_SIZE_KEY = "player_subtitle_size"
    private const val PLAYER_CHAPTERS_KEY = "player_chapters_enabled"
    private const val PLAYER_TEXTURE_VIEW_KEY = "player_texture_view"
    private const val PLAYER_OK_PAUSES_KEY = "player_ok_pauses"
    private const val PLAYER_AUTO_TEXTURE_KEY = "player_auto_texture_view"
    private const val PLAYER_DISPLAY_WIDTH_KEY = "player_display_width"
    private const val PLAYER_DISPLAY_HEIGHT_KEY = "player_display_height"
    private const val BACK_HOLD_EXIT_KEY = "back_hold_exit"
    private const val BACK_DOUBLE_EXIT_KEY = "back_double_exit"

    /** Hardware first, software picked up whenever hardware cannot handle the track. */
    const val DECODER_COMBINED = 0
    /** Platform decoders only — no software fallback, no bundled extensions. */
    const val DECODER_HARDWARE = 1
    /** Software decoders preferred, for formats the device's hardware handles badly. */
    const val DECODER_SOFTWARE = 2

    /** Движок встроенного плеера: ExoPlayer с переходом на libVLC, когда он не справился. */
    const val ENGINE_AUTO = 0
    /** Всегда libVLC. */
    const val ENGINE_VLC = 1

    /**
     * Вывод звука встроенного плеера. PCM — приставка сама декодирует AC3/E-AC3/DTS: звук есть
     * всегда, в том числе с саундбаром по ARC/оптике, который молчит на битстриме, заявленном
     * телевизором. По умолчанию, как у Kodi и VLC.
     */
    const val AUDIO_PCM = 0
    /** Битстрим на ресивер, если устройство (HDMI, «объёмный звук» в системе) его заявляет. */
    const val AUDIO_AUTO = 1
    /** Битстрим AC3/E-AC3/DTS всегда, даже если устройство о поддержке не сообщает. */
    const val AUDIO_PASSTHROUGH = 2

    /** Декодер звука встроенного плеера: декодер устройства, FFmpeg — если тот не справился. */
    const val AUDIO_DECODER_AUTO = 0
    /**
     * Звук всегда декодирует FFmpeg, видео — как задано «Декодером». Для устройств, чей
     * аппаратный декодер звука молча отдаёт тишину: «программный» режим целиком спасал звук,
     * но и видео уводил на процессор.
     */
    const val AUDIO_DECODER_FFMPEG = 1

    /**
     * Размер субтитров встроенного плеера — те же пять уровней, что у веб-плеера
     * (player.js: SUBTITLE_SIZES): множитель к обычному размеру движка.
     */
    val PLAYER_SUBTITLE_SCALES = floatArrayOf(0.7f, 0.85f, 1f, 1.3f, 1.6f)
    const val PLAYER_SUBTITLE_SIZE_DEFAULT = 2

    /** Buffer sizes offered in the built-in player's settings, in megabytes. */
    val PLAYER_BUFFER_OPTIONS = intArrayOf(30, 50, 80, 120, 160, 200)
    const val PLAYER_BUFFER_DEFAULT_MB = 50

    // Extension properties for SharedPreferences
    val Context.appPrefs: SharedPreferences
        get() = getSharedPreferences(APP_PREFERENCES, MODE_PRIVATE)

    val Context.storagePrefs: SharedPreferences
        get() = getSharedPreferences(STORAGE_PREFERENCES, MODE_PRIVATE)

    val Context.lastPlayedPrefs: SharedPreferences
        get() = getSharedPreferences(APP_LAST_PLAYED, MODE_PRIVATE)

    val Context.defPrefs: SharedPreferences
        get() = PreferenceManager.getDefaultSharedPreferences(this)

    // Extension properties for app settings
    var Context.appUrl: String
        get() = appPrefs.getString(APP_URL, BuildConfig.defaultAppUrl) ?: ""
        set(url) = appPrefs.edit { putString(APP_URL, url) }

    var Context.appPlayer: String?
        get() = appPrefs.getString(APP_PLAYER, "")
        set(player) = appPrefs.edit { putString(APP_PLAYER, player) }

    var Context.tvPlayer: String?
        get() = appPrefs.getString(IPTV_PLAYER, "")
        set(player) = appPrefs.edit { putString(IPTV_PLAYER, player) }

    var Context.lampaSource: String
        get() = appPrefs.getString(LAMPA_SOURCE, "tmdb") ?: "tmdb"
        set(source) = appPrefs.edit {putString(LAMPA_SOURCE, source) }

    var Context.appLang: String
        get() = appPrefs.getString(APP_LANG, Locale.getDefault().language)
            ?: Locale.getDefault().language
        set(lang) = appPrefs.edit { putString(APP_LANG, lang) }

    var Context.tmdbApiUrl: String
        get() = appPrefs.getString(TMDB_API_KEY, TMDB.APIURL) ?: TMDB.APIURL
        set(url) = appPrefs.edit {putString(TMDB_API_KEY, url) }

    var Context.tmdbImgUrl: String
        get() = appPrefs.getString(TMDB_IMG_KEY, TMDB.IMGURL) ?: TMDB.IMGURL
        set(url) = appPrefs.edit {putString(TMDB_IMG_KEY, url) }

    /** Built-in player: overlay clock in the top corner. */
    /**
     * Удержание «Назад»: выход из приложения (true) или меню приложения (false, как было).
     * Переключатель — в «Об устройстве» веб-интерфейса (AndroidJS.setBackHoldExit).
     */
    var Context.backHoldExit: Boolean
        get() = appPrefs.getBoolean(BACK_HOLD_EXIT_KEY, false)
        set(value) = appPrefs.edit { putBoolean(BACK_HOLD_EXIT_KEY, value) }

    /**
     * Двойное «Назад» на главной веб-интерфейса — выход. Ловит его страница (config.js:
     * rootBackPress): только она знает, что «Назад» вести уже некуда, и выходит через
     * AndroidJS.appExit. С удержанием взаимоисключающе — см. [backExitMode].
     */
    var Context.backDoubleExit: Boolean
        get() = appPrefs.getBoolean(BACK_DOUBLE_EXIT_KEY, false)
        set(value) = appPrefs.edit { putBoolean(BACK_DOUBLE_EXIT_KEY, value) }

    /**
     * Выход по «Назад» одним выбором из трёх («Прочее» веб-интерфейса): "off", "hold"
     * (удержание) или "double" (двойное нажатие). Включаешь одно — другое выключается.
     */
    var Context.backExitMode: String
        get() = when {
            backHoldExit -> "hold"
            backDoubleExit -> "double"
            else -> "off"
        }
        set(mode) = appPrefs.edit {
            putBoolean(BACK_HOLD_EXIT_KEY, mode == "hold")
            putBoolean(BACK_DOUBLE_EXIT_KEY, mode == "double")
        }

    var Context.playerShowClock: Boolean
        get() = appPrefs.getBoolean(PLAYER_CLOCK_KEY, true)
        set(value) = appPrefs.edit { putBoolean(PLAYER_CLOCK_KEY, value) }

    /** Built-in player: show embedded chapters on the timeline and in the chapter list. */
    var Context.playerChaptersEnabled: Boolean
        get() = appPrefs.getBoolean(PLAYER_CHAPTERS_KEY, true)
        set(value) = appPrefs.edit { putBoolean(PLAYER_CHAPTERS_KEY, value) }

    /** Built-in player: render through TextureView instead of SurfaceView. */
    var Context.playerTextureView: Boolean
        get() = appPrefs.getBoolean(PLAYER_TEXTURE_VIEW_KEY, false)
        set(value) = appPrefs.edit { putBoolean(PLAYER_TEXTURE_VIEW_KEY, value) }

    /** Built-in player: automatically choose SurfaceView/TextureView from the display resolution. */
    var Context.playerAutoTextureView: Boolean
        get() = appPrefs.getBoolean(PLAYER_AUTO_TEXTURE_KEY, false)
        set(value) = appPrefs.edit { putBoolean(PLAYER_AUTO_TEXTURE_KEY, value) }

    /** Last detected maximum physical display mode, stored so the player can reuse it. */
    var Context.playerDisplayWidth: Int
        get() = appPrefs.getInt(PLAYER_DISPLAY_WIDTH_KEY, 0)
        set(value) = appPrefs.edit { putInt(PLAYER_DISPLAY_WIDTH_KEY, value) }

    var Context.playerDisplayHeight: Int
        get() = appPrefs.getInt(PLAYER_DISPLAY_HEIGHT_KEY, 0)
        set(value) = appPrefs.edit { putInt(PLAYER_DISPLAY_HEIGHT_KEY, value) }

    /** Built-in player: use OK as play/pause while the HUD is hidden. */
    var Context.playerOkPauses: Boolean
        get() = appPrefs.getBoolean(PLAYER_OK_PAUSES_KEY, false)
        set(value) = appPrefs.edit { putBoolean(PLAYER_OK_PAUSES_KEY, value) }

    /** Built-in player: which decoders to use — one of the DECODER_* constants. */
    var Context.playerDecoderMode: Int
        get() = appPrefs.getInt(PLAYER_DECODER_KEY, DECODER_COMBINED)
        set(value) = appPrefs.edit { putInt(PLAYER_DECODER_KEY, value) }

    /** Built-in player: which engine plays — one of the ENGINE_* constants. */
    var Context.playerEngine: Int
        get() = appPrefs.getInt(PLAYER_ENGINE_KEY, ENGINE_AUTO)
        set(value) = appPrefs.edit { putInt(PLAYER_ENGINE_KEY, value) }

    /** Встроенный плеер: как выводить звук — одна из констант AUDIO_*. */
    var Context.playerAudioMode: Int
        get() = appPrefs.getInt(PLAYER_AUDIO_KEY, AUDIO_PCM)
        set(value) = appPrefs.edit { putInt(PLAYER_AUDIO_KEY, value) }

    /** Встроенный плеер: чем декодировать звук — одна из констант AUDIO_DECODER_*. */
    var Context.playerAudioDecoder: Int
        get() = appPrefs.getInt(PLAYER_AUDIO_DECODER_KEY, AUDIO_DECODER_AUTO)
        set(value) = appPrefs.edit { putInt(PLAYER_AUDIO_DECODER_KEY, value) }

    /** Встроенный плеер: ночной режим звука — NightMode.OFF / GENTLE / STRONG. */
    var Context.playerNightMode: Int
        get() = appPrefs.getInt(PLAYER_NIGHT_MODE_KEY, 0).coerceIn(0, 2)
        set(value) = appPrefs.edit { putInt(PLAYER_NIGHT_MODE_KEY, value) }

    /** Встроенный плеер: уровень размера субтитров — индекс в PLAYER_SUBTITLE_SCALES. */
    var Context.playerSubtitleSize: Int
        get() = appPrefs.getInt(PLAYER_SUBTITLE_SIZE_KEY, PLAYER_SUBTITLE_SIZE_DEFAULT)
            .takeIf { it in PLAYER_SUBTITLE_SCALES.indices } ?: PLAYER_SUBTITLE_SIZE_DEFAULT
        set(value) = appPrefs.edit { putInt(PLAYER_SUBTITLE_SIZE_KEY, value) }

    /** Встроенный плеер: размер упреждающего буфера (кольца вне кучи), МБ. */
    var Context.playerBufferMb: Int
        get() = appPrefs.getInt(PLAYER_BUFFER_KEY, PLAYER_BUFFER_DEFAULT_MB)
        set(value) = appPrefs.edit { putInt(PLAYER_BUFFER_KEY, value) }

    val Context.firstRun: Boolean
        get() {
            val lastRunVersion = defPrefs.getString("last_run_version", "")
            val isFirstRun = BuildConfig.VERSION_NAME != lastRunVersion
            if (isFirstRun) defPrefs.edit {putString("last_run_version", BuildConfig.VERSION_NAME)
            }
            return isFirstRun
        }

    /**
     * A property to get or set the migration status in SharedPreferences.
     * - `true`: Migration is enabled.
     * - `false`: Migration is disabled or not set.
     */
    var Context.migrate: Boolean
        get() = defPrefs.getBoolean(MIGRATE_KEY, false) // Default to false if key doesn't exist
        set(enabled) {
            defPrefs.edit().apply {
                if (enabled) {
                    putBoolean(MIGRATE_KEY, true)
                } else {
                    remove(MIGRATE_KEY)
                }
                apply() // Save changes asynchronously
            }
        }

    // Data class to represent URL history entries
    data class InputHistory(
        val input: String,
        val timestamp: Long
    )

    // Extension property to get URL history
    val Context.urlHistory: List<String>
        get() {
            val json = defPrefs.getString(APP_URL_HISTORY, "[]")
            return parseUrlHistory(json)
                .sortedByDescending { it.timestamp } // Sort by timestamp in descending order
                .map { it.input } // Extract the URL strings
        }

    // Extension function to add a URL to history
    fun Context.addUrlHistory(url: String) {
        val history = parseUrlHistory(defPrefs.getString(APP_URL_HISTORY, "[]"))
            .filter { it.input != url } // Remove duplicates
            .toMutableList()
        history.add(InputHistory(url, System.currentTimeMillis())) // Add new entry
        saveUrlHistory(history)
    }

    // Extension function to remove a URL from history
    fun Context.remUrlHistory(url: String) {
        val history = parseUrlHistory(defPrefs.getString(APP_URL_HISTORY, "[]"))
            .filter { it.input != url } // Remove the specified URL
        saveUrlHistory(history)
    }

    // Extension function to clear URL history
    fun Context.clearUrlHistory() {
        saveUrlHistory(emptyList())
    }

    // Helper function to parse URL history from JSON
    private fun parseUrlHistory(json: String?): List<InputHistory> {
        return try {
            Gson().fromJson(json, Array<InputHistory>::class.java)?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList() // Return an empty list if parsing fails
        }
    }

    // Helper function to save URL history to SharedPreferences
    private fun Context.saveUrlHistory(history: List<InputHistory>) {
        val json = Gson().toJson(history)
        defPrefs.edit {
            putString(APP_URL_HISTORY, json)
        }
    }

    // Generic function to get preferences
    @Suppress("UNCHECKED_CAST")
    fun <T> get(name: String, def: T): T {
        return try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(App.context)
            prefs.all[name] as? T ?: def
        } catch (_: Exception) {
            def
        }
    }
}