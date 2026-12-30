package my.torrstream.app.player

import android.content.Context
import org.json.JSONObject

/**
 * Позиции и озвучка, выбранные во встроенном плеере, — у зрителя без учётной записи: на
 * сервер они не уходят. Страница под плеером стоит на паузе, поэтому он пишет сюда, а она
 * забирает записи, когда оживёт (AndroidJS.takePlayerData → user-data.js). Процесс убили
 * посреди фильма — записи дождутся следующего запуска.
 */
object PlayerLocalData {

    private const val FILE = "player_local_data"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun put(context: Context, kind: String, hash: String, fileId: Int, fill: JSONObject.() -> Unit) {
        val row = JSONObject().put("hash", hash).put("fileId", fileId.toString()).put("at", System.currentTimeMillis())
        row.fill()
        synchronized(this) { prefs(context).edit().putString("$kind|${hash}_$fileId", row.toString()).commit() }
    }

    fun saveTimecode(context: Context, hash: String, fileId: Int, timeSec: Int, durationSec: Int) =
        put(context, "timecode", hash, fileId) { put("timecode", timeSec).put("duration", durationSec) }

    fun saveAudio(context: Context, hash: String, fileId: Int, track: Int) =
        put(context, "audio", hash, fileId) { put("audioTrack", track) }

    /** Озвучка, выбранная в плеере и ещё не забранная страницей */
    fun audio(context: Context, hash: String, fileId: Int): Int? =
        prefs(context).getString("audio|${hash}_$fileId", null)?.let { JSONObject(it).optInt("audioTrack", -1) }?.takeIf { it >= 0 }

    /** Все записи одним массивом JSON; отданное стирается. Пусто — "" */
    fun take(context: Context): String = synchronized(this) {
        val rows = prefs(context).all.values.filterIsInstance<String>()
        if (rows.isEmpty()) return ""
        prefs(context).edit().clear().commit()
        rows.joinToString(",", "[", "]")
    }
}
