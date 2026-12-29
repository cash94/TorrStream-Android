package my.torrstream.app.net

import android.os.LocaleList
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Сервер узнаёт устройство по User-Agent и языку — у запросов приложения они как у страницы. */
@RunWith(AndroidJUnit4::class)
class DeviceHeadersTest {

    @Test
    @SdkSuppress(minSdkVersion = 24)
    fun sameAsTheWebPage() {
        LocaleList.setDefault(LocaleList(Locale.forLanguageTag("ru-RU")))
        val requests = LinkedBlockingQueue<Map<String, String>>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val path = reader.readLine().orEmpty().split(' ').getOrNull(1)
                    val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    if (path == "/") requests.put(headers)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            } catch (_: Exception) {
            }
        }
        val url = "http://127.0.0.1:${server.localPort}/"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            WebView(instrumentation.targetContext).apply {
                HttpHelper.userAgent = settings.userAgentString + " TorrStream_client"
                settings.userAgentString = HttpHelper.userAgent
                loadUrl(url)
            }
        }
        fun next() = requests.poll(20, TimeUnit.SECONDS)!!.filterKeys { it == "user-agent" || it == "accept-language" }

        val page = next()
        HttpHelper.getOkHttpClient(5000).newCall(Request.Builder().url(url).build()).execute().close()
        assertEquals(page, next())
        (URL(url).openConnection() as HttpURLConnection).apply { HttpHelper.applyDeviceHeaders(this) }.responseCode
        assertEquals(page, next())
        server.close()
    }
}
