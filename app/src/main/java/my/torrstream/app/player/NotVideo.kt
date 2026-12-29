package my.torrstream.app.player

import my.torrstream.app.net.HttpHelper
import java.net.HttpURLConnection
import java.net.URL

/**
 * Файл раздачи — вовсе не видео: программа вместо фильма (поддельные раздачи) или служебный файл
 * диска Blu-ray. Видно по первым байтам; без этого плеер трижды переоткрывал такой файл, шёл в libVLC
 * и закрывался с кодом ошибки (9 отчётов 1.1.49–1.1.52).
 */
object NotVideo {

    enum class Kind { PROGRAM, ARCHIVE, DISC_SERVICE }

    private val SIGNATURES = listOf(
        "MZ" to Kind.PROGRAM,
        "\u007fELF" to Kind.PROGRAM,
        "PK\u0003\u0004" to Kind.ARCHIVE,
        "Rar!" to Kind.ARCHIVE,
        "7z\u00bc\u00af" to Kind.ARCHIVE,
        // index.bdmv, MovieObject.bdmv, *.clpi, *.mpls, *.bdjo
        "INDX0" to Kind.DISC_SERVICE,
        "MOBJ0" to Kind.DISC_SERVICE,
        "HDMV0" to Kind.DISC_SERVICE,
        "MPLS0" to Kind.DISC_SERVICE,
        "BDJO0" to Kind.DISC_SERVICE,
    )

    fun detect(head: ByteArray): Kind? {
        val text = String(head, Charsets.ISO_8859_1)
        return SIGNATURES.firstOrNull { text.startsWith(it.first) }?.second
    }

    /** Спросить у сервера начало файла. null — видео, непонятно что или не ответил. Не в главном потоке. */
    fun probe(url: String, headers: Map<String, String>): Kind? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                HttpHelper.applyDeviceHeaders(this)
                connectTimeout = 4_000
                readTimeout = 4_000
                setRequestProperty("Range", "bytes=0-15")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            if (connection.responseCode !in 200..299) return null
            val head = ByteArray(16)
            var filled = 0
            connection.inputStream.use { input ->
                while (filled < head.size) {
                    val n = input.read(head, filled, head.size - filled)
                    if (n < 0) break
                    filled += n
                }
            }
            detect(head.copyOf(filled))
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
