package my.torrstream.app.player

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.MemoryFile
import android.os.Process
import android.os.SharedMemory
import android.util.Log
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer

/**
 * Память для [ReadAheadPool] — ashmem, а не куча Java.
 *
 * На Android и ByteBuffer.allocateDirect лежит в куче (несдвигаемый byte[]), и упирается в тот же
 * предел largeHeap, что и буфер ExoPlayer. Общая память (SharedMemory, до API 27 — MemoryFile) — нет:
 * страницы выделяются по мере записи и считаются в память процесса, но не в кучу.
 */
object RingMemories {
    private const val TAG = "RingMemories"
    private const val MB = 1024 * 1024
    private const val MIN_BYTES = 16L * MB

    /** Кольцо размером [budgetBytes], но не больше, чем позволяет устройство ([deviceLimitBytes]). */
    fun allocate(context: Context, budgetBytes: Long): RingMemory? {
        var size = minOf(budgetBytes, deviceLimitBytes(context)) / MB * MB
        while (size >= MIN_BYTES) {
            try {
                return create(size.toInt()).also { Log.i(TAG, "read-ahead ring: ${size / MB} MB") }
            } catch (e: Throwable) {
                Log.w(TAG, "ring of ${size / MB} MB not allocated: $e")
                size /= 2
            }
        }
        return null
    }

    /**
     * Не больше восьмой части памяти устройства и трети свободной: ТВ на 2 ГБ — до 256 МБ, на 3 ГБ —
     * до 384 МБ. У 32-битного процесса адресное пространство тесное.
     */
    fun deviceLimitBytes(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        var bytes = minOf(info.totalMem / 8, info.availMem / 3)
        if (am.isLowRamDevice) bytes = minOf(bytes, 96L * MB)
        val max = if (Process.is64Bit()) 768L * MB else 384L * MB
        return minOf(bytes, max)
    }

    private fun create(size: Int): RingMemory =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) SharedRing(size) else AshmemRing(size)

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private class SharedRing(override val capacity: Int) : RingMemory {
        private val shm = SharedMemory.create("torrstream-readahead", capacity)
        private val buffer: ByteBuffer = try {
            shm.mapReadWrite()
        } catch (e: Throwable) {
            shm.close()
            throw e
        }

        override fun write(index: Int, src: ByteArray, offset: Int, length: Int) {
            buffer.position(index)
            buffer.put(src, offset, length)
        }

        override fun read(index: Int, dst: ByteArray, offset: Int, length: Int) {
            buffer.position(index)
            buffer.get(dst, offset, length)
        }

        override fun release() {
            SharedMemory.unmap(buffer)
            shm.close()
        }
    }

    private class AshmemRing(override val capacity: Int) : RingMemory {
        private val file = MemoryFile("torrstream-readahead", capacity)

        override fun write(index: Int, src: ByteArray, offset: Int, length: Int) =
            file.writeBytes(src, offset, index, length)

        override fun read(index: Int, dst: ByteArray, offset: Int, length: Int) {
            file.readBytes(dst, index, offset, length)
        }

        override fun release() = file.close()
    }
}
