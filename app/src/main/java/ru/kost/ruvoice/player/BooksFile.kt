package ru.kost.ruvoice.player

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.book.BookParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/** Файл мест и закладок для другого телефона: записи о книгах без самих книг, настройки плеера и вида страницы. Отдельно
 * от экспорта настроек: тот выкладывают на форумы, а здесь названия книг и слова из них. */
class BooksFile(val books: List<BookEntry>, private val player: Map<String, Any>, private val reading: Map<String, Any>) {
    val hasPrefs get() = player.isNotEmpty() || reading.isNotEmpty()

    /** Настройки из файла поверх здешних. [tempo] false - открыта книга, и темп сейчас ее. */
    fun applyPrefs(ctx: Context, tempo: Boolean) {
        put(ctx.getSharedPreferences("player", Context.MODE_PRIVATE), if (tempo) player else player - "tempo")
        // своего шрифта на этом телефоне может не быть
        put(ctx.getSharedPreferences("reading", Context.MODE_PRIVATE), reading.filter { (k, v) -> k != "typeface" || '/' !in v as String || File(v).exists() })
    }

    companion object {
        private const val APP = "ruvoice-books"
        private const val VERSION = 1
        private const val MAX_BYTES = 16 shl 20
        /** Присланный или вставленный текст: файла, к которому привязать место, на другом телефоне не будет. */
        private val OWN_TEXT = Regex("file:.*/books/text-[0-9a-f]{40}\\.txt")

        fun build(books: List<BookEntry>, player: Map<String, *>, reading: Map<String, *>): String = JSONObject()
            .put("app", APP).put("version", VERSION).put("parser", BookParser.VERSION)
            .put("books", JSONArray(books.filter { it.content.isNotEmpty() && !OWN_TEXT.matches(it.uri) }.map { BookStore.toJson(it) }))
            .put("player", JSONObject(known(PLAYER, player::get))).put("reading", JSONObject(known(READING, reading::get))).toString()

        fun build(ctx: Context): String = build(PlayerService.store(ctx).all(),
            ctx.getSharedPreferences("player", Context.MODE_PRIVATE).all, ctx.getSharedPreferences("reading", Context.MODE_PRIVATE).all)

        /** Не наш или битый файл - [UserError]; битые записи среди целых пропускаются. */
        fun parse(text: String): BooksFile {
            val o = try { JSONObject(text) } catch (e: JSONException) { throw alien() }
            val list = o.optJSONArray("books")
            val version = o.optInt("version")
            if (o.optString("app") != APP || version < 1) throw alien()
            if (version > VERSION) throw UserError("файл мест версии $version", R.string.books_load_newer)
            if (list == null) throw alien()
            val books = (0 until list.length()).mapNotNull { try { BookStore.fromJson(list.getJSONObject(it)) } catch (e: Exception) { null } }
            if (list.length() > 0 && books.isEmpty()) throw alien()
            fun prefs(name: String, keys: Map<String, (Any) -> Any?>) = o.optJSONObject(name)?.let { known(keys, it::opt) }.orEmpty()
            return BooksFile(books.filter { it.content.isNotEmpty() }, prefs("player", PLAYER), prefs("reading", READING))
        }

        /** Выбрать могли и фильм: столько мест и закладок не бывает, дальше [MAX_BYTES] не читать. */
        fun read(i: InputStream): BooksFile {
            val out = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
            while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > MAX_BYTES) throw alien() }
            return parse(out.toString("UTF-8"))
        }

        private fun alien() = UserError("не файл мест и закладок", R.string.books_load_bad)

        private fun known(keys: Map<String, (Any) -> Any?>, value: (String) -> Any?): Map<String, Any> =
            keys.entries.mapNotNull { (k, take) -> value(k)?.let(take)?.let { k to it } }.toMap()

        private fun put(p: SharedPreferences, values: Map<String, Any>) = p.edit().run {
            for ((k, v) in values) when (v) {
                is Boolean -> putBoolean(k, v); is Int -> putInt(k, v); is Float -> putFloat(k, v); is String -> putString(k, v)
            }
            apply()
        }

        // Ключи PlayerPrefs и ReadingPrefs с типами: 1.0 json пишет как 1, а Int на месте Float уронил бы чтение настройки.
        // Границы те же, что на экране настроек; ReadingPrefs зажимает сам.
        private fun num(lo: Float = -1e6f, hi: Float = 1e6f) = { v: Any -> (v as? Number)?.toFloat()?.takeUnless { it.isNaN() }?.coerceIn(lo, hi) }
        private fun int(lo: Int = -1_000_000, hi: Int = 1_000_000) = { v: Any -> (v as? Number)?.toInt()?.coerceIn(lo, hi) }
        private val bool = { v: Any -> v as? Boolean }
        private val str = { v: Any -> v as? String }
        internal val PLAYER: Map<String, (Any) -> Any?> = mapOf(
            "voice" to str, "tempo" to num(0.5f, 3f), "skipShort" to int(1, 20), "skipLong" to int(1, 50), "footnotes" to bool, "highlightWord" to bool,
            "timerMinutes" to int(-1, 24 * 60), "timerEveryStart" to bool, "timerWarning" to int(0, 2), "timerPause" to bool,
            "motion" to bool, "motionThreshold" to num(0.2f, 20f), "motionMode" to int(0, 1), "motionVibrate" to bool,
            "resumeFromAsleep" to bool, "illustrationArtwork" to bool, "asleepBack" to int(0, 10))
        internal val READING: Map<String, (Any) -> Any?> = mapOf(
            "fontSizeSp" to num(), "typeface" to str, "lineSpacing" to num(), "paraSpacingEm" to num(), "marginDp" to int(), "marginTopDp" to int(),
            "marginBottomDp" to int(), "redLineEm" to num(), "justify" to bool, "bold" to bool, "widows" to bool, "hyphenation" to str,
            "theme" to str, "dayTheme" to str, "nightTheme" to str, "highlight" to bool, "highlightColor" to int(), "brightness" to num(),
            "orientation" to str, "keepScreenOn" to str, "volumeKeysTurnPages" to bool, "dimImagesAtNight" to bool, "tapZonesMirrored" to bool)
    }
}
