package my.torrstream.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Источник Media3 поверх [ReadAheadPool].
 *
 * Каждое открытие сначала идёт на сервер напрямую, как раньше. Если файл большой и читается подряд
 * ([TAKEOVER_BYTES]), соединение уходит потоку загрузки пула, а плеер дальше читает из кольца.
 * Так короткие прыжки разборщика (индекс MKV в хвосте файла, заголовок) кольцо не трогают, а
 * открытие внутри уже скачанного (возврат из хвоста, перемотка на пару секунд, пересборка плеера)
 * отдаётся из памяти сразу. Перемотка за окно — снова напрямую, а загрузка старого окна на это
 * время встаёт, чтобы не отнимать раздачу; прочли там [TAKEOVER_BYTES] — окно переезжает сюда.
 */
@OptIn(UnstableApi::class)
class ReadAheadDataSource private constructor(
    private val pool: ReadAheadPool,
    private val upstreamFactory: DataSource.Factory,
) : DataSource {

    class Factory(private val pool: ReadAheadPool, private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = ReadAheadDataSource(pool, upstream)
    }

    private class Meta(val uri: Uri?, val headers: Map<String, List<String>>)

    private val listeners = ArrayList<TransferListener>(2)
    private var spec: DataSpec? = null
    private var key = ""

    // Напрямую
    private var direct: DataSource? = null
    private var directSpec: DataSpec? = null
    private var directRead = 0L
    /** Длина файла, если этот запрос может уйти в кольцо; иначе UNSET. */
    private var directTotal = C.LENGTH_UNSET.toLong()
    private var pausedSession: ReadAheadSession? = null
    private var nextRingCheck = 0L

    // Из кольца
    private var session: ReadAheadSession? = null
    private var reader: ReadAheadSession.Reader? = null
    private var bytesRemaining = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        key = dataSpec.uri.toString()
        pool.attach(key, dataSpec.position)?.let { (s, r) ->
            session = s
            reader = r
            val left = s.total - dataSpec.position
            bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) left else minOf(dataSpec.length, left)
            return bytesRemaining
        }
        return openDirect(dataSpec)
    }

    private fun openDirect(dataSpec: DataSpec): Long {
        val up = upstreamFactory.createDataSource()
        listeners.forEach(up::addTransferListener)
        val paused = pool.passthroughOpened(key)
        val length = try {
            up.open(dataSpec)
        } catch (e: IOException) {
            closeQuietly(up)
            pool.passthroughClosed(paused)
            throw e
        }
        direct = up
        directSpec = dataSpec
        directRead = 0
        nextRingCheck = dataSpec.position + RING_CHECK_BYTES
        pausedSession = paused
        val unset = C.LENGTH_UNSET.toLong()
        directTotal = if (dataSpec.length == unset && length != unset && dataSpec.position + length >= MIN_TOTAL_BYTES) {
            dataSpec.position + length
        } else unset
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val s = session
        if (s != null) {
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            val r = reader!!
            val n = s.read(r, buffer, offset, minOf(length.toLong(), bytesRemaining).toInt())
            if (n == ReadAheadSession.GONE) {
                android.util.Log.d("ReadAhead", "gone at ${r.position}")
                // Окно закрыли (другой файл, перезапуск) — дочитать напрямую с того же места
                val position = r.position
                s.detach(r)
                session = null
                reader = null
                val sp = spec!!
                val rest = sp.buildUpon()
                    .setPosition(position)
                    .setLength(if (sp.length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else bytesRemaining)
                    .build()
                openDirect(rest)
                return readDirect(buffer, offset, length)
            }
            if (n > 0) bytesRemaining -= n
            return n
        }
        return readDirect(buffer, offset, length)
    }

    private fun readDirect(buffer: ByteArray, offset: Int, length: Int): Int {
        val up = direct ?: throw IOException("read-ahead source is not open")
        val n = up.read(buffer, offset, length)
        if (n > 0) {
            directRead += n
            val position = directSpec!!.position + directRead
            if (directTotal != C.LENGTH_UNSET.toLong() && position >= nextRingCheck) {
                nextRingCheck = position + RING_CHECK_BYTES
                if (!joinRing(up, position) && directRead >= TAKEOVER_BYTES && pool.shouldRelocate(key, position)) {
                    handOver(up)
                }
            }
        }
        return n
    }

    /** Дочитали напрямую до окна (перемотка назад) — дальше из кольца, соединение закрыть. */
    private fun joinRing(up: DataSource, position: Long): Boolean {
        val (s, r) = pool.attach(key, position, logMiss = false) ?: return false
        closeQuietly(up)
        pool.passthroughClosed(pausedSession)
        pausedSession = null
        direct = null
        directSpec = null
        session = s
        reader = r
        bytesRemaining = s.total - position
        return true
    }

    /** Читают подряд большой файл — соединение отдаём потоку загрузки. */
    private fun handOver(up: DataSource) {
        val sp = directSpec!!
        val total = directTotal
        val position = sp.position + directRead
        if (position >= total) return
        val adopted = pool.adopt(
            key = key,
            total = total,
            position = position,
            upstream = up.asUpstream(),
            reopen = { from -> reopen(sp, from) },
            isFatal = ::isFatal,
            meta = Meta(up.uri, up.responseHeaders),
        ) ?: run {
            directTotal = C.LENGTH_UNSET.toLong() // памяти нет — дальше напрямую
            return
        }
        pool.passthroughClosed(pausedSession)
        pausedSession = null
        direct = null
        directSpec = null
        session = adopted.first
        reader = adopted.second
        bytesRemaining = total - position
    }

    private fun reopen(base: DataSpec, from: Long): ReadAheadUpstream {
        val up = upstreamFactory.createDataSource()
        try {
            up.open(base.buildUpon().setPosition(from).setLength(C.LENGTH_UNSET.toLong()).build())
        } catch (e: IOException) {
            closeQuietly(up)
            throw e
        }
        return up.asUpstream()
    }

    override fun getUri(): Uri? = when {
        session != null -> (session?.meta as? Meta)?.uri ?: spec?.uri
        else -> direct?.uri
    }

    override fun getResponseHeaders(): Map<String, List<String>> = when {
        session != null -> (session?.meta as? Meta)?.headers.orEmpty()
        else -> direct?.responseHeaders.orEmpty()
    }

    override fun close() {
        session?.let { s -> reader?.let(s::detach) }
        session = null
        reader = null
        val up = direct
        direct = null
        directSpec = null
        val paused = pausedSession
        pausedSession = null
        try {
            up?.close()
        } finally {
            pool.passthroughClosed(paused)
            spec = null
        }
    }

    private companion object {
        /** Меньше — не фильм: субтитры, картинки, отрезки HLS. */
        const val MIN_TOTAL_BYTES = 256L * 1024 * 1024
        /** Столько подряд — уже показ, а не прыжок разборщика за индексом. */
        const val TAKEOVER_BYTES = 8L * 1024 * 1024
        /** Как часто читающий напрямую проверяет, не дошёл ли до окна. */
        const val RING_CHECK_BYTES = 512L * 1024

        fun isFatal(e: Throwable) =
            e is HttpDataSource.InvalidResponseCodeException && e.responseCode in 400..499 ||
                    e is HttpDataSource.InvalidContentTypeException

        fun closeQuietly(up: DataSource) {
            try {
                up.close()
            } catch (_: IOException) {
            }
        }

        fun DataSource.asUpstream() = object : ReadAheadUpstream {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                this@asUpstream.read(buffer, offset, length).let { if (it == C.RESULT_END_OF_INPUT) -1 else it }

            override fun close() = this@asUpstream.close()
        }
    }
}
