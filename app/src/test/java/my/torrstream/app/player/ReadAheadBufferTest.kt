package my.torrstream.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

class ReadAheadBufferTest {

    private class HeapRing(override val capacity: Int) : RingMemory {
        val bytes = ByteArray(capacity)
        override fun write(index: Int, src: ByteArray, offset: Int, length: Int) =
            System.arraycopy(src, offset, bytes, index, length)

        override fun read(index: Int, dst: ByteArray, offset: Int, length: Int) =
            System.arraycopy(bytes, index, dst, offset, length)

        override fun release() = Unit
    }

    private class FatalException : IOException("404")

    /** Сервер: байт x файла — pattern(x); рвёт соединения, отдаёт короткими кусками. */
    private class FakeServer(
        val total: Long,
        seed: Long,
        val failEvery: Int = 0,
        val fatalAfterOpens: Int = Int.MAX_VALUE,
    ) {
        private val random = Random(seed)
        val opens = AtomicInteger()

        fun open(from: Long): ReadAheadUpstream {
            if (opens.incrementAndGet() > fatalAfterOpens) throw FatalException()
            return object : ReadAheadUpstream {
                var pos = from
                var reads = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos >= total) return -1
                    reads++
                    val r = synchronized(random) { random.nextInt(100) }
                    if (failEvery > 0 && reads % failEvery == 0) {
                        if (r < 50) throw IOException("reset") else return -1 // обрыв или ранний конец
                    }
                    val n = minOf(length.toLong(), total - pos, 1L + synchronized(random) { random.nextInt(70_000) }).toInt()
                    for (i in 0 until n) buffer[offset + i] = pattern(pos + i)
                    pos += n
                    return n
                }

                override fun close() = Unit
            }
        }
    }

    private fun pool(capacity: Int) = ReadAheadPool({ HeapRing(capacity) })

    private fun ReadAheadPool.adopt(server: FakeServer, key: String = "file", at: Long = 0) =
        adopt(key, server.total, at, server.open(at), server::open, { it is FatalException })!!

    private fun readAll(s: ReadAheadSession, r: ReadAheadSession.Reader, until: Long, seed: Long = 1) {
        val random = Random(seed)
        val buf = ByteArray(300_000)
        while (r.position < until) {
            val want = minOf(1 + random.nextInt(buf.size).toLong(), until - r.position).toInt()
            val from = r.position
            val n = s.read(r, buf, 0, want)
            assertTrue("read at $from returned $n", n > 0)
            for (i in 0 until n) if (buf[i] != pattern(from + i)) throw AssertionError("byte ${from + i} is wrong")
        }
    }

    @Test
    fun streamsWholeFileThroughSmallRingDespiteFaults() {
        val server = FakeServer(total = 40L * 1024 * 1024 + 123, seed = 7, failEvery = 150)
        val pool = pool(4 * 1024 * 1024)
        val (s, r) = pool.adopt(server)
        readAll(s, r, server.total)
        assertEquals(ReadAheadSession.END, s.read(r, ByteArray(10), 0, 10))
        assertTrue("reconnected", s.stats().reconnects > 0)
        pool.release()
    }

    @Test
    fun neverRunsFurtherAheadThanTheRing() {
        val capacity = 2 * 1024 * 1024
        val server = FakeServer(total = 30L * 1024 * 1024, seed = 3)
        val pool = pool(capacity)
        val (s, r) = pool.adopt(server)
        Thread.sleep(150)
        val stats = s.stats()
        assertTrue("filled: ${stats.aheadBytes}", stats.aheadBytes > capacity / 2)
        assertTrue("bounded: ${stats.aheadBytes} > ${stats.aheadLimit}", stats.aheadBytes <= stats.aheadLimit)
        // Читатель стоит — буфер полон и не растёт
        Thread.sleep(100)
        assertEquals(stats.aheadBytes, s.stats().aheadBytes)
        readAll(s, r, server.total)
        pool.release()
    }

    @Test
    fun reopensInsideWindowAndRefusesOutside() {
        val capacity = 4 * 1024 * 1024
        val server = FakeServer(total = 20L * 1024 * 1024, seed = 11)
        val pool = pool(capacity)
        val (s, r) = pool.adopt(server, at = 1000)
        readAll(s, r, 3_000_000)
        s.detach(r)
        Thread.sleep(100)
        // Назад в запас позади, вперёд в скачанное, чуть дальше скачанного — из кольца
        for (pos in longArrayOf(2_600_000, 2_900_000, 3_500_000)) {
            val (s2, r2) = pool.attach("file", pos) ?: throw AssertionError("not attached at $pos")
            readAll(s2, r2, pos + 100_000, seed = pos)
            s2.detach(r2)
        }
        assertNull("before window", pool.attach("file", 1000))
        assertNull("far ahead", pool.attach("file", 3_000_000 + capacity + ReadAheadSession.ATTACH_SLACK + 1))
        assertNull("other file", pool.attach("other", 3_000_000))
        // Немного позади окна — дочитать до него, а не переносить; далеко или впереди — переносить
        assertTrue(!pool.shouldRelocate("file", 1_500_000))
        assertTrue(pool.shouldRelocate("file", 40_000_000))
        assertTrue("far behind", pool.shouldRelocate("file", -10_000_000))
        assertTrue(pool.shouldRelocate("other", 3_000_000))
        pool.release()
    }

    @Test
    fun keepsConnectionAliveWhilePausedWithFullRing() {
        // Сервер (или прокси) закрывает соединение, из которого не читали дольше 50 мс
        val server = FakeServer(total = 30L * 1024 * 1024, seed = 11)
        val open = { from: Long ->
            val up = server.open(from)
            object : ReadAheadUpstream {
                var last = System.nanoTime()
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (System.nanoTime() - last > 50_000_000L) return -1
                    return up.read(buffer, offset, length).also { last = System.nanoTime() }
                }

                override fun close() = up.close()
            }
        }
        val pool = ReadAheadPool({ HeapRing(2 * 1024 * 1024) }, keepAliveMs = 100)
        val (s, r) = pool.adopt("file", server.total, 0, open(0), open, { false })!!
        readAll(s, r, 100_000)
        // Читатель стоит (пауза): дождаться полного кольца
        var stats = s.stats()
        for (i in 0 until 100) {
            if (stats.aheadBytes >= stats.aheadLimit) break
            Thread.sleep(20)
            stats = s.stats()
        }
        assertEquals(stats.aheadLimit, stats.aheadBytes)
        // Без чтений на паузе обрыв заметили бы только после неё; с ними — переподключение сейчас
        val opens = server.opens.get()
        Thread.sleep(1500)
        assertTrue("reconnected while paused: ${server.opens.get()} > $opens", server.opens.get() > opens)
        // Дочитанное на паузе не затёрло непрочитанное
        readAll(s, r, server.total)
        pool.release()
    }

    @Test
    fun pausesWhileReadingPastTheRing() {
        val server = FakeServer(total = 50L * 1024 * 1024, seed = 5)
        val pool = pool(8 * 1024 * 1024)
        val (s, r) = pool.adopt(server)
        readAll(s, r, 100_000)
        val paused = pool.passthroughOpened("file")
        s.detach(r)
        Thread.sleep(50)
        val before = s.stats().aheadBytes
        Thread.sleep(150)
        assertEquals("paused", s.stats().state)
        assertEquals(before, s.stats().aheadBytes)
        pool.passthroughClosed(paused)
        Thread.sleep(100)
        assertTrue(s.stats().aheadBytes > before)
        pool.release()
    }

    @Test
    fun waitingReaderLeavesWhenSessionCloses() {
        val server = object {
            val total = 10L * 1024 * 1024
        }
        val pool = pool(1024 * 1024)
        val stall = object : ReadAheadUpstream {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                Thread.sleep(10_000)
                return 0
            }

            override fun close() = Unit
        }
        val (s, r) = pool.adopt("file", server.total, 0, stall, { stall }, { false })!!
        var result = 0
        val t = Thread { result = s.read(r, ByteArray(100), 0, 100) }
        t.start()
        Thread.sleep(100)
        pool.invalidate()
        t.join(2000)
        assertEquals(ReadAheadSession.GONE, result)
    }

    @Test
    fun newFileClosesOldSession() {
        val a = FakeServer(total = 20L * 1024 * 1024, seed = 1)
        val b = FakeServer(total = 20L * 1024 * 1024, seed = 2)
        val pool = pool(2 * 1024 * 1024)
        val (sa, ra) = pool.adopt(a, key = "a")
        readAll(sa, ra, 500_000)
        val (sb, rb) = pool.adopt(b, key = "b")
        assertEquals(ReadAheadSession.GONE, sa.read(ra, ByteArray(10), 0, 10))
        readAll(sb, rb, 5_000_000)
        assertNull(pool.attach("a", 500_000))
        pool.release()
    }

    @Test
    fun fatalErrorHandsBackAfterBufferedData() {
        // Первое соединение рвётся сразу после пары кусков, переоткрытие — 404
        val server = FakeServer(total = 20L * 1024 * 1024, seed = 9, failEvery = 3, fatalAfterOpens = 1)
        val pool = pool(4 * 1024 * 1024)
        val (s, r) = pool.adopt(server)
        Thread.sleep(ReadAheadSession.FIRST_BACKOFF_MS + 300)
        assertEquals("failed", s.stats().state)
        val buf = ByteArray(64 * 1024)
        var n: Int
        do {
            n = s.read(r, buf, 0, buf.size)
        } while (n > 0)
        assertEquals(ReadAheadSession.GONE, n)
        assertNull(pool.attach("file", r.position))
        pool.release()
    }

    companion object {
        fun pattern(x: Long): Byte = ((x * 31) xor (x ushr 9) xor (x ushr 17)).toByte()
    }
}
