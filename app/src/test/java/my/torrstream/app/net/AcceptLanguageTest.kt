package my.torrstream.app.net

import org.junit.Assert.assertEquals
import org.junit.Test

/** Язык должен совпадать с тем, что шлёт WebView: по нему сервер узнаёт то же устройство. */
class AcceptLanguageTest {

    private fun header(vararg tags: String) = HttpHelper.acceptLanguage(tags.toList(), true)

    @Test
    fun likeWebView() {
        assertEquals("en-US,en;q=0.9", header("en-US"))
        assertEquals("ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7", header("ru-RU"))
        assertEquals("ru-RU,ru;q=0.9,en-GB;q=0.8,en-US;q=0.7,en;q=0.6", header("ru-RU", "en-GB"))
        assertEquals("ru,en-US;q=0.9,en;q=0.8", header("ru"))
    }

    /** Chrome 66–71 базовый язык не добавляли. */
    @Test
    fun likeOldWebView() {
        assertEquals("ru-RU,en-US;q=0.9", HttpHelper.acceptLanguage(listOf("ru-RU"), false))
    }
}
