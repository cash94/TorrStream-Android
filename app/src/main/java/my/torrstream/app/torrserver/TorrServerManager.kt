package my.torrstream.app.torrserver

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import my.torrstream.app.App
import my.torrstream.app.net.HttpHelper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Свой TorrServer внутри приложения: скачать официальную сборку под Android с GitHub
 * (YouROK/TorrServer, файлы TorrServer-android-<abi>), запустить и держать в фоне
 * ([TorrServerService]). Веб управляет им через AndroidJS (tsLocal*), адрес — тот же
 * http://localhost:8090, что у переключателя «TorrServer на этом устройстве».
 *
 * Скачанный файл запускаем из памяти приложения — это разрешено, пока targetSdk < 29
 * (у нас 28); с 29 такое запрещено (W^X), и бинарник пришлось бы вшивать в APK.
 *
 * Версия закреплена — [PINNED_TAG], последний MatriX. С ноября 2026 апстрим выпускает
 * ветку Silo с другим API, с которой веб не работает, поэтому releases/latest не берём.
 * Уже скачанную не-MatriX версию (Silo) приложение при запуске само меняет на
 * [PINNED_TAG] — см. [autostartIfNeeded].
 *
 * Свою копию не запускаем, если порт 8090 уже отвечает: у пользователя может работать
 * TorrServe или другой TorrServer — две копии на одном порту не уживутся.
 *
 * MonoServer (TorrServer на C#, отдельное приложение online.torrstream.monoserver из
 * github.com/cash94/MonoServer) на Android слушает 8099, чтобы не мешать TorrServer на
 * 8090. Отличаем его по GET /api/info ({"name":"MonoServer", …}; у TorrServer такого
 * нет). Работает MonoServer — «TorrServer на этом устройстве» указывает на него
 * (адрес — поле url статуса), свою копию тогда не запускаем.
 */
object TorrServerManager {
    private const val TAG = "TorrServer"
    const val PORT = 8090
    /** Порт MonoServer для Android (online.torrstream.monoserver: Env.DEFAULT_PORT) */
    const val MONO_PORT = 8099
    const val MONO_PACKAGE = "online.torrstream.monoserver"
    /** Закреплённая версия TorrServer: последний MatriX (Silo несовместим с API MatriX) */
    const val PINNED_TAG = "MatriX.150"
    private const val DOWNLOAD_BASE = "https://github.com/YouROK/TorrServer/releases/download/$PINNED_TAG/"
    private const val PREFS = "torrserver"
    private const val PREF_VERSION = "version"
    private const val PREF_AUTOSTART = "autostart"
    /** Порт сервера, который отвечал последним, — чтобы адрес не скакал, пока все молчат */
    private const val PREF_ACTIVE_PORT = "active_port"
    /** Статус порта старше этого — перепроверяем при следующем запросе статуса */
    private const val CHECK_TTL_MS = 2000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs get() = App.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val client: OkHttpClient by lazy {
        HttpHelper.getOkHttpClient(HttpHelper.DEFAULT_CONNECTION_TIMEOUT).newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    /** Короткий клиент для проверки порта: сервер на этом же устройстве отвечает сразу */
    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(HttpHelper.USER_AGENT_INTERCEPTOR)
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val dir: File get() = File(App.context.filesDir, "torrserver")
    val binary: File get() = File(dir, "TorrServer")
    val dataDir: File get() = File(dir, "data")
    val logFile: File get() = File(dir, "torrserver.log")

    // Состояние для веба. Пишется в фоне, читается из потока JavaBridge
    @Volatile var downloading = false; private set
    @Volatile var progress = 0; private set
    @Volatile var error: String? = null; private set
    @Volatile var portVersion: String? = null; private set   // ответ /echo, null — порт молчит
    @Volatile var monoVersion: String? = null; private set   // версия MonoServer на 8099, null — молчит
    @Volatile private var monoStartingAt = 0L                 // когда открыли приложение MonoServer
    private val monoStarting get() = monoStartingAt != 0L && System.currentTimeMillis() - monoStartingAt < 20_000
    @Volatile private var portCheckedAt = 0L
    /** Версия, до которой веб предлагает «Обновить», — всегда закреплённая */
    @Volatile var latestVersion: String? = PINNED_TAG; private set
    private val checking = AtomicBoolean(false)

    /** Сборка TorrServer под процессор устройства или null, если такой нет */
    val assetSuffix: String?
        get() = Build.SUPPORTED_ABIS.firstNotNullOfOrNull {
            when (it) {
                "arm64-v8a" -> "android-arm64"
                "armeabi-v7a" -> "android-arm7"
                "x86_64" -> "android-amd64"
                "x86" -> "android-386"
                else -> null
            }
        }

    val isInstalled: Boolean get() = binary.isFile && binary.length() > 0
    val installedVersion: String? get() = prefs.getString(PREF_VERSION, null)?.takeIf { isInstalled }
    var autostart: Boolean
        get() = prefs.getBoolean(PREF_AUTOSTART, false)
        set(value) = prefs.edit { putBoolean(PREF_AUTOSTART, value) }

    /** Работает ли TorrServer, запущенный нами (а не чужой на том же порту) */
    val isOwnRunning: Boolean get() = TorrServerService.isProcessAlive

    /** Установлено ли приложение MonoServer (targetSdk 28 — видимость пакетов не ограничена) */
    val isMonoInstalled: Boolean
        get() = try {
            App.context.packageManager.getPackageInfo(MONO_PACKAGE, 0)
            true
        } catch (e: Exception) {
            false
        }

    /**
     * Порт сервера для «TorrServer на этом устройстве»: свой — 8090; иначе MonoServer
     * на 8099, если отвечает; иначе тот, кто на 8090. Не отвечает никто — последний
     * отвечавший (без него — 8099, если MonoServer установлен).
     */
    private val activePort: Int
        get() = when {
            isOwnRunning -> PORT
            monoVersion != null || monoStarting -> MONO_PORT
            portVersion != null -> PORT
            else -> prefs.getInt(PREF_ACTIVE_PORT, 0).takeIf { it == PORT || it == MONO_PORT }
                ?: if (isMonoInstalled) MONO_PORT else PORT
        }

    // ==================== СТАТУС ====================

    /**
     * Снимок для веба. Сеть здесь не трогаем: методы AndroidJS вызываются синхронно,
     * и JS ждал бы ответа. Устаревший статус порта лишь заказывает перепроверку.
     */
    fun statusJson(): String {
        if (System.currentTimeMillis() - portCheckedAt > CHECK_TTL_MS) refreshPortAsync()
        val port = activePort
        val monoInstalled = isMonoInstalled
        // Что отвечает по адресу url: MonoServer на 8099 или на 8090 (порт сменили в его
        // настройках — тогда его выдаёт /echo «MatriX… (MonoServer x)»), иначе TorrServer
        val echoMono = portVersion?.let { MONO_ECHO.find(it)?.groupValues?.get(1) }
        val server = when {
            port == MONO_PORT -> "monoserver"
            echoMono != null && !isOwnRunning -> "monoserver"
            else -> "torrserver"
        }
        val runningVersion = if (port == MONO_PORT) monoVersion else (echoMono ?: portVersion)
        return JSONObject().apply {
            put("supported", assetSuffix != null)
            put("installed", isInstalled)
            put("version", installedVersion ?: JSONObject.NULL)
            put("latest", latestVersion ?: JSONObject.NULL)
            put("downloading", downloading)
            put("progress", progress)
            put("error", error ?: JSONObject.NULL)
            put("running", runningVersion != null)
            put("runningVersion", runningVersion ?: JSONObject.NULL)
            put("own", isOwnRunning && port == PORT)
            put("autostart", autostart)
            put("port", port)
            put("url", "http://localhost:$port")
            put("server", server)
            put("monoInstalled", monoInstalled)
            put("starting", monoStarting && monoVersion == null)
        }.toString()
    }

    fun refreshPortAsync() {
        if (!checking.compareAndSet(false, true)) return
        scope.launch {
            try { checkPort() } finally { checking.set(false) }
        }
    }

    /**
     * Ответ /echo на localhost:8090 — версия работающего TorrServer или null.
     * Заодно — работает ли MonoServer на 8099 (monoVersion).
     */
    fun checkPort(): String? {
        val version = try {
            probeClient.newCall(Request.Builder().url("http://127.0.0.1:$PORT/echo").build())
                .execute().use { resp ->
                    if (resp.isSuccessful) resp.body()?.string()?.trim()?.take(60)?.ifEmpty { "?" } else null
                }
        } catch (e: IOException) {
            null
        }
        portVersion = version
        monoVersion = checkMono()
        if (isOwnRunning || monoVersion != null || version != null) {
            val port = activePort
            if (prefs.getInt(PREF_ACTIVE_PORT, 0) != port) prefs.edit { putInt(PREF_ACTIVE_PORT, port) }
        }
        portCheckedAt = System.currentTimeMillis()
        return version
    }

    /** Версия MonoServer на localhost:8099 по GET /api/info или null (молчит или это не он) */
    private fun checkMono(): String? = try {
        probeClient.newCall(Request.Builder().url("http://127.0.0.1:$MONO_PORT/api/info").build())
            .execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val info = JSONObject(resp.body()?.string() ?: return@use null)
                if (info.optString("name") != "MonoServer") null
                else info.optString("version").ifEmpty { "?" }
            }
    } catch (e: Exception) {
        null   // IOException — порт молчит, JSONException — там не MonoServer
    }

    /** Версия из /echo MonoServer: «MatriX.136 (MonoServer 1.0.35)» */
    private val MONO_ECHO = Regex("""\(MonoServer ([^)]+)\)""")

    // ==================== УСТАНОВКА ====================

    /** Закреплённый релиз и ссылка на файл под это устройство (GitHub API не нужен) */
    private fun pinnedRelease(): Pair<String, String> {
        val suffix = assetSuffix ?: throw IOException("Процессор устройства не поддерживается")
        return PINNED_TAG to DOWNLOAD_BASE + "TorrServer-$suffix"
    }

    /** Совместимая ли версия: веб работает только с API MatriX (Silo — другой) */
    private fun isMatrix(version: String?) = version?.startsWith("MatriX.") == true

    /** «Проверить обновление»: версия закреплена — сеть не нужна */
    fun checkLatestAsync() {
        latestVersion = PINNED_TAG
    }

    /**
     * Скачивает закреплённую версию ([PINNED_TAG]) и, если всё прошло, запускает. Своя копия на время
     * замены файла останавливается — работающий бинарник не перезаписать.
     */
    fun installAsync(startAfter: Boolean = true) {
        if (downloading) return
        downloading = true
        progress = 0
        error = null
        scope.launch {
            try {
                val (tag, url) = pinnedRelease()
                dir.mkdirs()
                val tmp = File(dir, "TorrServer.download")
                client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Загрузка: HTTP ${resp.code()}")
                    val body = resp.body() ?: throw IOException("Пустой ответ")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) progress = (done * 100 / total).toInt()
                            }
                        }
                    }
                }
                val wasOwn = isOwnRunning
                if (wasOwn) {
                    TorrServerService.stop(App.context)
                    delay(1500)
                }
                if (binary.exists()) binary.delete()
                if (!tmp.renameTo(binary)) throw IOException("Не удалось сохранить файл")
                if (!binary.setExecutable(true, false)) throw IOException("Файл нельзя запустить")
                prefs.edit { putString(PREF_VERSION, tag) }
                progress = 100
                Log.i(TAG, "Установлен TorrServer $tag")
                if (startAfter || wasOwn) startIfFree()
            } catch (e: Exception) {
                Log.e(TAG, "install failed", e)
                error = e.message ?: e.javaClass.simpleName
            } finally {
                downloading = false
            }
        }
    }

    // ==================== ЗАПУСК ====================

    /**
     * Запускает свою копию, если порт свободен. Порт занят чужим TorrServer — ничего не
     * делаем: он и будет работать на localhost:8090.
     */
    fun startIfFree() {
        scope.launch {
            error = null
            if (!isInstalled) { error = "TorrServer не установлен"; return@launch }
            autostart = true
            if (isOwnRunning) return@launch
            if (checkPort() != null || monoVersion != null) {
                Log.i(TAG, "Уже работает ${portVersion ?: "MonoServer $monoVersion"} — свою копию не запускаем")
                return@launch
            }
            TorrServerService.start(App.context)
            // Даём серверу подняться и обновляем статус для веба
            repeat(10) {
                delay(1000)
                if (checkPort() != null) return@launch
            }
            if (!isOwnRunning) error = "TorrServer не запустился — см. журнал"
        }
    }

    /**
     * Кнопка «Запустить»: стоит MonoServer — открываем его приложение (сервер он поднимает
     * при открытии, если в нём не выключено «запускать сервер при открытии»; его служба
     * снаружи недоступна), иначе — свою копию.
     */
    fun start() {
        if (isMonoInstalled && monoVersion == null && !isOwnRunning) {
            scope.launch {
                error = null
                if (checkPort() != null || monoVersion != null) return@launch
                val intent = App.context.packageManager.getLaunchIntentForPackage(MONO_PACKAGE)
                if (intent == null) { error = "MonoServer не открывается"; return@launch }
                try {
                    App.context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    error = e.message ?: "MonoServer не открывается"
                    return@launch
                }
                monoStartingAt = System.currentTimeMillis()
                try {
                    repeat(15) {
                        delay(1000)
                        checkPort()
                        if (monoVersion != null) return@launch
                    }
                    error = "MonoServer не ответил на порту $MONO_PORT — запустите сервер в его приложении"
                } finally {
                    monoStartingAt = 0L
                }
            }
            return
        }
        startIfFree()
    }

    fun stop() {
        autostart = false
        TorrServerService.stop(App.context)
        scope.launch {
            delay(1000)
            checkPort()
        }
    }

    /**
     * Запуск приложения: подняли сервер в прошлый раз — поднимаем снова. Скачан не MatriX
     * (Silo из releases/latest старых версий приложения) — сначала меняем его на
     * [PINNED_TAG]; installAsync сам остановит свою копию и запустит новую.
     */
    fun autostartIfNeeded() {
        // MonoServer поднимается сам (его автозапуск), своя копия рядом не нужна
        val wantStart = autostart && !isMonoInstalled
        if (isInstalled && !isMatrix(installedVersion)) {
            Log.i(TAG, "Установлен TorrServer ${installedVersion ?: "?"} — меняю на $PINNED_TAG")
            installAsync(startAfter = wantStart)
            return
        }
        if (wantStart && isInstalled) startIfFree()
        // Своя копия уже работает (служба пережила закрытие приложения): сверяем по /echo,
        // что это MatriX, — версия в настройках могла разойтись с файлом
        if (isOwnRunning) scope.launch {
            val running = checkPort()
            if (running != null && isOwnRunning && !isMatrix(running)) {
                Log.i(TAG, "Работает TorrServer $running — меняю на $PINNED_TAG")
                installAsync(startAfter = true)
            }
        }
    }

    fun deleteBinary() {
        stop()
        scope.launch {
            delay(1500)
            binary.delete()
            prefs.edit { remove(PREF_VERSION) }
        }
    }
}
