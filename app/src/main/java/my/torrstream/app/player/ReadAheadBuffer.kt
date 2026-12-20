package my.torrstream.app.player

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Упреждающий буфер потока: свой поток качает файл с TorrServer без пауз в кольцо в памяти вне
 * кучи Java, а ExoPlayer читает уже оттуда.
 *
 * Зачем. Буфер самого ExoPlayer живёт в куче Java (на ТВ это 200 МБ — секунд 14 UHD-ремукса), и
 * пока он полон, ExoPlayer не читает вовсе; читает он ещё и рывками — после каждого мегабайта ждёт
 * разрешения от потока воспроизведения, а разбор MKV идёт на том же потоке, что и загрузка. Когда
 * раздача отдаёт впритык к битрейту (180-гигабайтный ремукс: нужно 14 МБ/с, сервер даёт 15 с
 * провалами до 6), такой подушки не хватает: показ фризит, а буфер потом набирается минутами.
 * Здесь загрузка от плеера отвязана, и подушка — сотни мегабайт сверх его собственной.
 *
 * Только данные и потоки, без Android и Media3 — проверяется тестом на JVM. Подключение к Media3 —
 * [ReadAheadDataSource], память — [RingMemories].
 */

/** Кольцевая память фиксированного размера. Доступ — только под замком сессии. */
interface RingMemory {
    val capacity: Int
    fun write(index: Int, src: ByteArray, offset: Int, length: Int)
    fun read(index: Int, dst: ByteArray, offset: Int, length: Int)
    fun release()
}

/** Открытое соединение с сервером. read: -1 — конец. */
interface ReadAheadUpstream {
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/** Что показать в ХУДе и диагностике. */
data class ReadAheadStats(
    val key: String,
    val total: Long,
    val capacity: Int,
    /** Сколько скачано впереди того, что уже забрал плеер. */
    val aheadBytes: Long,
    /** Сколько можно держать впереди (без запаса позади). */
    val aheadLimit: Long,
    /** Позиция самого отстающего читателя и конец скачанного — байты файла. */
    val floor: Long,
    val end: Long,
    val bytesPerSecond: Long,
    val reconnects: Int,
    val state: String,
    /** Сколько читателей плеера сейчас в окне; 0 — плеер читает мимо кольца (или никто не читает). */
    val readers: Int,
)

/**
 * Одно кольцо на плеер: держит не больше одного потока (сессии) за раз. Переживает пересборку
 * плеера (смена декодера, откат звука) — в ту же точку тогда открываемся из памяти мгновенно.
 */
class ReadAheadPool(
    private val memoryProvider: () -> RingMemory?,
    private val keepAliveMs: Long = ReadAheadSession.KEEPALIVE_MS,
    private val log: (String) -> Unit = {},
) {
    private var memory: RingMemory? = null
    private var memoryFailed = false
    private var session: ReadAheadSession? = null

    /** Сессия, в окне которой лежит [position] файла [key], — с читателем на этой позиции. */
    @Synchronized
    fun attach(key: String, position: Long, logMiss: Boolean = true): Pair<ReadAheadSession, ReadAheadSession.Reader>? {
        val s = session?.takeIf { it.key == key } ?: return null
        val reader = s.attach(position) ?: run {
            if (logMiss) log("miss at $position, ${s.window()}")
            return null
        }
        return s to reader
    }

    /**
     * Читают напрямую с [position]: переносить ли окно сюда. Нет, если читатель немного позади
     * окна (перемотали назад на десяток секунд — ExoPlayer прочитанное уже выбросил) и вот-вот в
     * него войдёт: тогда скачанное впереди пригодится, а не пропадёт.
     */
    @Synchronized
    fun shouldRelocate(key: String, position: Long): Boolean =
        session?.takeIf { it.key == key }?.shouldRelocate(position) ?: true

    /**
     * Читатель прочёл с сервера достаточно подряд — дальше поток качает сессия: соединение
     * [upstream] (стоит на [position]) переходит к ней, прежняя сессия закрывается.
     */
    @Synchronized
    fun adopt(
        key: String,
        total: Long,
        position: Long,
        upstream: ReadAheadUpstream,
        reopen: (Long) -> ReadAheadUpstream,
        isFatal: (Throwable) -> Boolean,
        meta: Any? = null,
    ): Pair<ReadAheadSession, ReadAheadSession.Reader>? {
        val mem = memory ?: if (memoryFailed) null else memoryProvider().also {
            memory = it
            memoryFailed = it == null
            if (it != null) log("ring ${it.capacity / MB} MB allocated")
        }
        if (mem == null) return null
        session?.close()
        val s = ReadAheadSession(key, total, position, mem, upstream, reopen, isFatal, meta, log, keepAliveMs)
        val reader = s.attach(position) ?: return null.also { session = null }
        session = s
        s.start()
        log("adopted $key at $position of $total")
        return s to reader
    }

    /** Чтение мимо кольца открыто/закрыто: пока оно идёт, а в кольце никто не читает — не качать. */
    @Synchronized
    fun passthroughOpened(key: String): ReadAheadSession? =
        session?.takeIf { it.key == key }?.also { it.passthrough(+1) }

    fun passthroughClosed(s: ReadAheadSession?) {
        s?.passthrough(-1)
    }

    @Synchronized
    fun stats(): ReadAheadStats? = session?.stats()

    /** Данные в кольце могли быть испорчены (перезапуск из-за мусора в потоке) — не отдавать их. */
    @Synchronized
    fun invalidate() {
        session?.close()
        session = null
    }

    /** Плеер ушёл — память отдать. */
    @Synchronized
    fun release() {
        invalidate()
        memory?.release()
        memory = null
        memoryFailed = false
    }

    companion object {
        const val MB = 1024 * 1024
    }
}

/**
 * Окно файла [start, end) в кольце: байт файла x лежит в ячейке x % capacity. Поток загрузки
 * дописывает в конец, пока впереди самого отстающего читателя меньше capacity - backKeep; позади
 * держит backKeep — на повторные чтения разборщика и короткие перемотки назад.
 */
class ReadAheadSession internal constructor(
    val key: String,
    val total: Long,
    position: Long,
    private val memory: RingMemory,
    upstream: ReadAheadUpstream,
    private val reopen: (Long) -> ReadAheadUpstream,
    private val isFatal: (Throwable) -> Boolean,
    /** Адаптеру: адрес после переадресаций и заголовки ответа. */
    val meta: Any?,
    private val log: (String) -> Unit,
    keepAliveMs: Long = KEEPALIVE_MS,
) {
    private val keepAliveNanos = TimeUnit.MILLISECONDS.toNanos(keepAliveMs)
    class Reader internal constructor(@Volatile var position: Long)

    /** Соединение потока загрузки; трогает только он (stats смотрит, есть ли). */
    @Volatile
    private var upstream: ReadAheadUpstream? = upstream
    private val capacity = memory.capacity
    private val backKeep = minOf(capacity / 4, MAX_BACK_KEEP).toLong()
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var start = position
    private var end = position
    private val readers = ArrayList<Reader>(2)
    /** Позиция последнего ушедшего читателя — пока никого нет, окно меряется от неё. */
    private var lastFloor = position
    private var passthroughs = 0
    @Volatile
    private var closed = false
    private var failed = false
    private var reconnects = 0
    private var thread: Thread? = null

    // Скорость: отсчёты (время, скачано) раз в секунду
    private val rateTimes = LongArray(RATE_SAMPLES)
    private val rateBytes = LongArray(RATE_SAMPLES)
    private var rateCount = 0
    private var downloaded = 0L

    internal fun start() {
        thread = Thread(::run, "ReadAhead").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    /** Читатель на [position], если она в окне или вот-вот в него войдёт. */
    internal fun attach(position: Long): Reader? = lock.withLock {
        if (closed || failed || position >= total) return null
        if (position < start || position > end + ATTACH_SLACK) return null
        Reader(position).also {
            readers += it
            changed.signalAll()
        }
    }

    internal fun shouldRelocate(position: Long): Boolean = lock.withLock {
        closed || failed || position > end + ATTACH_SLACK || position < start - capacity
    }

    fun detach(reader: Reader) = lock.withLock {
        if (readers.remove(reader)) {
            lastFloor = reader.position
            changed.signalAll()
        }
    }

    internal fun passthrough(delta: Int) = lock.withLock {
        passthroughs = (passthroughs + delta).coerceAtLeast(0)
        changed.signalAll()
    }

    /**
     * Прочитать с позиции читателя. -1 — конец файла, [GONE] — сессии больше нет (закрыта,
     * сломалась, место уже затёрто): читать мимо кольца. Ждёт данных сколько угодно — как и
     * плеер ждёт раздачу; прерывание потока (отмена загрузки в Media3) — InterruptedIOException.
     */
    fun read(reader: Reader, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        lock.withLock {
            val pos = reader.position
            while (true) {
                if (closed || pos < start) return GONE
                if (pos < end) break
                if (end >= total) return END
                if (failed) return GONE
                try {
                    changed.await()
                } catch (e: InterruptedException) {
                    throw InterruptedIOException("read-ahead wait interrupted")
                }
            }
            val index = (pos % capacity).toInt()
            val n = minOf(length.toLong(), end - pos, (capacity - index).toLong()).toInt()
            memory.read(index, buffer, offset, n)
            reader.position = pos + n
            changed.signalAll()
            return n
        }
    }

    fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            readers.clear()
            changed.signalAll()
        }
        thread?.interrupt()
    }

    internal fun window(): String = lock.withLock {
        "window [$start, $end) of $total, readers ${readers.size}, closed $closed, failed $failed"
    }

    fun stats(): ReadAheadStats = lock.withLock {
        // Поток загрузки может висеть в чтении с сервера — тогда сам отсчётов не берёт, и в
        // скорости осталась бы последняя ненулевая
        sampleRate()
        val floor = floor()
        val state = when {
            closed -> "closed"
            failed -> "failed"
            end >= total -> "complete"
            readers.isEmpty() && passthroughs > 0 -> "paused"
            upstream == null -> "connecting"
            else -> "loading"
        }
        ReadAheadStats(
            key = key,
            total = total,
            capacity = capacity,
            // Дочитанное на паузе (KEEPALIVE) может чуть превысить предел — в ХУДе это 100 %
            aheadBytes = (end - floor).coerceIn(0, minOf(capacity - backKeep, total - floor).coerceAtLeast(1)),
            aheadLimit = minOf(capacity - backKeep, total - floor).coerceAtLeast(1),
            floor = floor,
            end = end,
            bytesPerSecond = rate(),
            reconnects = reconnects,
            state = state,
            readers = readers.size,
        )
    }

    private fun floor(): Long = readers.minOfOrNull { it.position } ?: lastFloor

    private fun rate(): Long {
        if (rateCount < 2) return 0
        val last = (rateCount - 1) % RATE_SAMPLES
        val first = if (rateCount > RATE_SAMPLES) rateCount % RATE_SAMPLES else 0
        val dt = rateTimes[last] - rateTimes[first]
        return if (dt <= 0) 0 else (rateBytes[last] - rateBytes[first]) * 1_000_000_000L / dt
    }

    private fun sampleRate() {
        val now = System.nanoTime()
        val prev = if (rateCount > 0) rateTimes[(rateCount - 1) % RATE_SAMPLES] else 0L
        if (rateCount > 0 && now - prev < 1_000_000_000L) return
        rateTimes[rateCount % RATE_SAMPLES] = now
        rateBytes[rateCount % RATE_SAMPLES] = downloaded
        rateCount++
    }

    private fun run() {
        val chunk = ByteArray(CHUNK)
        var backoffMs = FIRST_BACKOFF_MS
        try {
            while (true) {
                val want = waitForRoom()
                if (want <= 0) return

                val up = upstream ?: try {
                    val position = lock.withLock { end }
                    reopen(position).also {
                        lock.withLock { reconnects++ }
                        upstream = it
                    }
                } catch (e: Throwable) {
                    if (e is InterruptedException || e is InterruptedIOException) return
                    if (isFatal(e) || e !is IOException) return fail(e)
                    log("reopen failed: $e, retry in $backoffMs ms")
                    if (!pause(backoffMs)) return
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    continue
                }

                val n = try {
                    up.read(chunk, 0, want)
                } catch (e: Throwable) {
                    if (closed) return
                    closeQuietly(up)
                    upstream = null
                    if (e !is IOException) return fail(e)
                    log("read failed at $end: $e")
                    if (!pause(backoffMs)) return
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    continue
                }
                if (n < 0) {
                    // Сервер закрыл раньше конца файла — переоткрыть с места
                    closeQuietly(up)
                    upstream = null
                    log("early end at $end of $total")
                    if (!pause(backoffMs)) return
                    continue
                }
                if (n == 0) continue
                backoffMs = FIRST_BACKOFF_MS
                lock.withLock {
                    if (closed) return
                    val index = (end % capacity).toInt()
                    memory.write(index, chunk, 0, n)
                    end += n
                    downloaded += n
                    start = maxOf(start, end - capacity)
                    sampleRate()
                    changed.signalAll()
                }
            }
        } catch (_: InterruptedException) {
            // закрыли
        } finally {
            upstream?.let(::closeQuietly)
            upstream = null
            lock.withLock { changed.signalAll() }
        }
    }

    /**
     * Сколько можно дописать, не затирая непрочитанное и запас позади; 0 — всё (закрыли или файл
     * скачан до конца). Пока места нет или читают мимо кольца — ждёт.
     */
    private fun waitForRoom(): Int = lock.withLock {
        val stalledAt = System.nanoTime()
        while (!closed && end < total) {
            val pausedByPassthrough = readers.isEmpty() && passthroughs > 0
            val room = floor() - backKeep + capacity - end
            if (!pausedByPassthrough && room > 0) {
                val index = (end % capacity).toInt()
                return minOf(room, (capacity - index).toLong(), total - end, CHUNK.toLong()).toInt()
            }
            // Кольцо полно (пауза): соединение без чтения сервер или прокси со временем рвут, а
            // мёртвое заметили бы только после паузы — когда кольцо уже доедено. Раз в
            // keepAliveMs дочитываем немного за счёт половины запаса позади: читатель на сервере
            // жив, обрыв переподключится ещё на паузе
            if (!pausedByPassthrough && System.nanoTime() - stalledAt >= keepAliveNanos &&
                room + backKeep / 2 >= KEEPALIVE_BYTES
            ) {
                val index = (end % capacity).toInt()
                return minOf(KEEPALIVE_BYTES.toLong(), (capacity - index).toLong(), total - end).toInt()
            }
            sampleRate()
            // С таймаутом — чтобы скорость в ХУДе падала до нуля, пока стоим
            changed.awaitNanos(minOf(1_000_000_000L, keepAliveNanos))
        }
        0
    }

    /** Подождать перед повтором; false — сессию закрыли. */
    private fun pause(ms: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(ms)
        while (!closed && left > 0) left = changed.awaitNanos(left)
        !closed
    }

    private fun fail(e: Throwable) {
        log("failed: $e")
        lock.withLock {
            failed = true
            changed.signalAll()
        }
    }

    private fun closeQuietly(up: ReadAheadUpstream) {
        try {
            up.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val GONE = -2
        const val END = -1
        const val CHUNK = 256 * 1024
        /** Открытие чуть впереди скачанного — подождать, а не идти мимо кольца. */
        const val ATTACH_SLACK = 16L * 1024 * 1024
        /** Перемотка назад на десяток секунд — из памяти: ExoPlayer прочитанное не хранит. */
        const val MAX_BACK_KEEP = 64 * 1024 * 1024
        const val FIRST_BACKOFF_MS = 500L
        const val MAX_BACKOFF_MS = 5_000L
        /** Пауза с полным кольцом: раз в столько дочитать [KEEPALIVE_BYTES], чтобы соединение жило. */
        const val KEEPALIVE_MS = 20_000L
        const val KEEPALIVE_BYTES = 64 * 1024
        private const val RATE_SAMPLES = 6
    }
}
