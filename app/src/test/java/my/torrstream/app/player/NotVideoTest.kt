package my.torrstream.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotVideoTest {

    private fun detect(vararg bytes: Int) = NotVideo.detect(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun recognizesFilesFromTheReports() {
        assertEquals(NotVideo.Kind.PROGRAM, detect(0x4D, 0x5A, 0x90, 0x00, 0x03))
        assertEquals(NotVideo.Kind.ARCHIVE, detect(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C))
        assertEquals(NotVideo.Kind.DISC_SERVICE, NotVideo.detect("BDJO0200".toByteArray()))
        assertEquals(NotVideo.Kind.DISC_SERVICE, NotVideo.detect("HDMV0200".toByteArray()))
    }

    @Test
    fun leavesVideoAndGarbageAlone() {
        assertNull(detect(0x1A, 0x45, 0xDF, 0xA3))                          // MKV
        assertNull(detect(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70))           // MP4
        assertNull(NotVideo.detect("RIFF".toByteArray()))                   // AVI
        assertNull(NotVideo.detect(ByteArray(16)))                          // нули от TorrServer
        assertNull(NotVideo.detect(ByteArray(0)))
    }
}
