package ru.kost.ruvoice.player

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.reader.BookAct
import ru.kost.ruvoice.reader.Covers
import ru.kost.ruvoice.reader.FootLine
import ru.kost.ruvoice.reader.FootPart
import ru.kost.ruvoice.reader.FootPlace
import ru.kost.ruvoice.reader.Paper
import ru.kost.ruvoice.reader.EdgeLight
import ru.kost.ruvoice.reader.Fonts
import ru.kost.ruvoice.reader.HeaderPlace
import ru.kost.ruvoice.reader.HIGHLIGHT_COLORS
import ru.kost.ruvoice.reader.HeadPart
import ru.kost.ruvoice.reader.Headings
import ru.kost.ruvoice.reader.HoldText
import ru.kost.ruvoice.reader.Hyphenation
import ru.kost.ruvoice.reader.KeepScreenOn
import ru.kost.ruvoice.reader.MarkOrder
import ru.kost.ruvoice.reader.Marking
import ru.kost.ruvoice.reader.ReaderTheme
import ru.kost.ruvoice.reader.ScreenOrientation
import ru.kost.ruvoice.reader.ScrollFollow
import ru.kost.ruvoice.reader.TapBand
import ru.kost.ruvoice.reader.TapCenter
import ru.kost.ruvoice.reader.TapSides
import ru.kost.ruvoice.reader.TurnLook
import ru.kost.ruvoice.reader.TwoFingers
import ru.kost.ruvoice.reader.VolumeAloud
import ru.kost.ruvoice.text.Signs
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.math.abs

/** Файл мест и закладок для другого телефона: записи о книгах без самих книг, настройки плеера и вида страницы. Отдельно
 * от экспорта настроек: тот выкладывают на форумы, а здесь названия книг и слова из них. Сами настройки есть в обоих. */
class BooksFile(val books: List<BookEntry>, private val player: Map<String, Any>, private val reading: Map<String, Any>,
                /** Свои строки словарей ([OwnLines]): они бывают только в файле общей папки. */ val lines: Map<Dicts.Kind, Fixes<String, String>> = emptyMap()) {
    val hasPrefs get() = player.isNotEmpty() || reading.isNotEmpty()

    /** Настройки из файла поверх здешних. [tempo] false - открыта книга, и темп сейчас ее. */
    fun applyPrefs(ctx: Context, tempo: Boolean) {
        put(ctx.getSharedPreferences("player", Context.MODE_PRIVATE), sound(ChapterSound.dir(ctx)).let { if (tempo) it else it - "tempo" })
        // срок и список могли прийти порознь: в старом файле списка нет
        if ("timerMinutes" in player || "timerTerms" in player) PlayerPrefs(ctx).run { timerMinutes = PlayerRules.nearestTerm(timerMinutes, timerTerms) }
        put(ctx.getSharedPreferences("reading", Context.MODE_PRIVATE), look(Fonts.dir(ctx), Paper.dir(ctx)))
    }

    /** Вид страницы; своего шрифта в [fonts] и картинок в [papers] на этом телефоне может не быть, а путь мимо них не берется никогда. */
    internal fun look(fonts: File, papers: File) = reading.filter { (k, v) -> when (k) {
        "typeface" -> Fonts.known(fonts, v as String) && ('/' !in v || File(v).exists())
        "paperDay", "paperNight" -> v == "" || Paper.file(papers, v as String) != null
        else -> true
    } }

    /** Настройки плеера; самого звука между главами в файле нет, и чужое имя без него ничего не значит. */
    internal fun sound(dir: File) = player.filter { (k, v) -> k != "chapterSound" || v == "" || ChapterSound.chosen(dir, v as String).isNotEmpty() }

    companion object {
        private const val APP = "ruvoice-books"
        private const val VERSION = 1
        private const val MAX_BYTES = 4 shl 20

        // Больше у живых книг не бывает, а чужой файл с миллионом мест остался бы в books.json, который пишется каждые 10 секунд чтения.
        private const val MAX_BOOKS = 5000
        private const val MAX_LIST = 1000
        private const val MAX_TEXT = 500

        private fun limit(e: BookEntry): BookEntry {
            fun places(l: List<Place>, n: Int) = l.takeLast(n).map { it.copy(words = it.words.take(MAX_TEXT)) }
            val edits = e.edits.filter { it.replacement.length <= MAX_TEXT && it.word.length <= MAX_TEXT }.takeLast(MAX_LIST); val skips = e.skips.filter { it !is SkipRule.Line || it.text.length <= MAX_TEXT }.takeLast(MAX_LIST)
            // время без самой правки значило бы, что ее сняли
            fun <K, V> times(all: Fixes<K, V>, kept: Set<K>) = (all.at - (all.set.keys - kept)).toList().takeLast(2 * MAX_LIST).toMap()
            return e.copy(queue = "", order = 0, pages = 0, pagesFor = 0, voice = e.voice.take(MAX_TEXT), heads = e.heads.take(MAX_TEXT), title = e.title.take(MAX_TEXT), author = e.author.take(MAX_TEXT), note = e.note.take(Place.MAX_ABOUT), marks = e.marks.takeLast(MAX_LIST),
                places = places(e.places, PlayerRules.PLACES), bookmarks = places(e.bookmarks, PlayerRules.MAX_MARKS), removed = places(e.removed, MAX_LIST), sessionStart = e.sessionStart?.let { places(listOf(it), 1)[0] }, anchor = e.anchor?.let { places(listOf(it), 1)[0] }, timerAt = e.timerAt?.let { places(listOf(it), 1)[0] },
                edits = edits, editsAt = times(e.edits(), edits.mapTo(HashSet()) { it.key }), skips = skips, skipsAt = times(e.skips(), skips.toSet()))
        }

        /** Без записей, которые не к чему привязать: без хеша и своих текстов, их файла на другом телефоне не будет. Без uri: в нем
         * папки человека, а другому телефону он не нужен. Без пачки: очередь - выбор файлов на этом телефоне, на том ее собирают
         * своим выбором, и узнанные по хешу места в нее попадут. */
        fun build(books: List<BookEntry>, player: Map<String, *>, reading: Map<String, *>, lines: Map<Dicts.Kind, Fixes<String, String>> = emptyMap()): String = JSONObject()
            .put("app", APP).put("version", VERSION).put("parser", BookParser.VERSION)
            .put("books", JSONArray(books.filter { it.content.isNotEmpty() && !OwnText.mine(it.uri) }.map { BookStore.toJson(it.copy(uri = "", queue = "", order = 0, pages = 0, pagesFor = 0)) }))
            .put("player", JSONObject(known(PLAYER, player::get))).put("reading", JSONObject(known(READING, reading::get)))
            .apply { if (lines.isNotEmpty()) put("lines", JSONObject().also { for ((k, f) in lines) it.put(k.dir, OwnLines.json(f)) }) }.toString()

        /** Запись без правок человека: общая папка с выключенными правками. */
        internal fun bare(e: BookEntry) = e.copy(edits = emptyList(), editsAt = emptyMap(), skips = emptyList(), skipsAt = emptyMap(), offered = false)

        fun build(ctx: Context): ByteArray = bytes(build(PlayerService.store(ctx).all(),
            ctx.getSharedPreferences("player", Context.MODE_PRIVATE).all, ctx.getSharedPreferences("reading", Context.MODE_PRIVATE).all))

        /** Отбор в списках книг: в нем бывают авторы, а файл настроек выкладывают на форумы. */
        private val PRIVATE = setOf("libraryFilter", "recentFilter")
        private fun stores(ctx: Context) = listOf(Triple("player", PLAYER - PRIVATE, ctx.getSharedPreferences("player", Context.MODE_PRIVATE)), Triple("reading", READING, ctx.getSharedPreferences("reading", Context.MODE_PRIVATE)))

        /** Настройки плеера и страницы для общего экспорта настроек: без книг и мест. */
        fun settings(ctx: Context) = JSONObject().apply { for ((name, keys, p) in stores(ctx)) put(name, JSONObject(known(keys, p.all::get))) }

        /** Настройки из [settings] вместо здешних: чего в файле нет, то исходное. Своего шрифта и звука, которых на телефоне нет, не брать; [tempo] - как в [applyPrefs]. */
        fun restore(ctx: Context, o: JSONObject, tempo: Boolean = true) {
            val got = stores(ctx).associate { (name, keys, _) -> name to o.optJSONObject(name)?.let { known(keys, it::opt) } }
            val file = BooksFile(emptyList(), got["player"].orEmpty(), got["reading"].orEmpty())
            for ((name, keys, p) in stores(ctx)) if (got[name] != null) (if (name == "player") file.sound(ChapterSound.dir(ctx)) else file.look(Fonts.dir(ctx), Paper.dir(ctx))).let { v -> put(p, (if (tempo) keys else keys - "tempo").mapValues { v[it.key] }) }
        }

        /** Файл, который [read] потом не возьмет, не записывать. */
        internal fun bytes(text: String): ByteArray = text.toByteArray().also { if (it.size > MAX_BYTES) throw UserError("файл мест ${it.size} байт", R.string.books_save_big) }

        /** Не наш или битый файл - [UserError]; битые записи среди целых пропускаются. */
        fun parse(text: String): BooksFile {
            val o = try { JSONObject(text) } catch (e: JSONException) { throw alien() }
            val list = o.optJSONArray("books")
            val version = o.optInt("version")
            if (o.optString("app") != APP || version < 1) throw alien()
            if (version > VERSION) throw UserError("файл мест версии $version", R.string.books_load_newer)
            if (list == null) throw alien()
            val books = (0 until minOf(list.length(), MAX_BOOKS)).mapNotNull { try { limit(BookStore.fromJson(list.getJSONObject(it).apply { if (!has("parser")) put("parser", o.optInt("parser")) })) } catch (e: Exception) { null } }
            if (list.length() > 0 && books.isEmpty()) throw alien()
            fun prefs(name: String, keys: Map<String, (Any) -> Any?>) = o.optJSONObject(name)?.let { known(keys, it::opt) }.orEmpty()
            val once = books.filter { it.content.length in 1..64 }.groupBy { it.content }.values.map { it.maxBy(PlayerRules::readAt) }
            return BooksFile(once, prefs("player", PLAYER), prefs("reading", READING),
                o.optJSONObject("lines")?.let { l -> Dicts.Kind.values().associateWith { OwnLines.parse(it, l.optJSONArray(it.dir)) } }.orEmpty())
        }

        /** Выбрать могли и фильм: столько мест и закладок не бывает, дальше [MAX_BYTES] не читать. */
        fun read(i: InputStream): BooksFile {
            val out = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
            while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > MAX_BYTES) throw alien() }
            return parse(out.toString("UTF-8"))
        }

        private fun alien() = UserError("не файл мест и закладок", R.string.books_load_bad)

        private fun known(keys: Map<String, (Any) -> Any?>, value: (String) -> Any?): Map<String, Any> =
            keys.entries.mapNotNull { (k, take) -> (value(k) ?: RENAMED[k]?.let(value))?.let(take)?.let { k to it } }.toMap()

        /** Ключ и прежний, из которого он вышел: до 1.2.5 цвет и сила подсветки были одни на все темы. Прежний есть и в старых файлах. */
        internal val RENAMED = mapOf("highlightDay" to "highlightColor", "highlightNight" to "highlightColor", "markingDay" to "marking", "markingNight" to "marking")

        /** null - ключ убрать: дальше действует умолчание. */
        internal fun put(p: SharedPreferences, values: Map<String, Any?>) = p.edit().run {
            for ((k, v) in values) when (v) {
                null -> remove(k)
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
        /** Одно из [all]: другого строка настроек не покажет. */
        private fun one(all: List<Number>) = { v: Any -> (v as? Number)?.let { n -> all.firstOrNull { it.toFloat() == n.toFloat() } } }
        private val color = { v: Any -> (v as? Number)?.toInt() }   // непрозрачный цвет - большое отрицательное число
        private val SORT = int(-LibSort.entries.size, LibSort.entries.size - 1)   // LibOrder.code
        /** Границы числа, которое человек вводит сам вместо готовых вариантов. */
        internal val OWN: Map<String, IntRange> = mapOf("pauseBack" to 1..50, "duckPercent" to 5..100, "markBack" to 1..20, "holdMinutes" to 1..720, "backSeconds" to 1..600, "readingSeconds" to 1..600, "imageStop" to 1..600,
            "timerChapterMin" to 1..60, "timerWarnSec" to 5..600, "timerMoreMin" to 1..240, "shakeSec" to 5..3600, "secondPressSec" to 1..120, "asleepBackMin" to 1..120, "leadIn" to 1..5000,
            "aheadMinutes" to 10..1440, "aheadMb" to 10..100_000, "aheadDays" to 1..365, "screenMinutes" to 1..120, "turnMs" to 50..1500, "holdMs" to 150..1500, "room" to 1..100, "softVoice" to 1..20, "paperVeil" to 0..95)
        /** Число из [OWN] или одно из особых [other]. */
        private fun own(k: String, vararg other: Int) = { v: Any -> (v as? Number)?.toInt()?.takeIf { it in OWN.getValue(k) || it in other } }
        internal val PLAYER: Map<String, (Any) -> Any?> = mapOf(
            "voice" to str, "tempo" to num(0.5f, PlayerRules.MAX_TEMPO), "engineTone" to bool, "pauseSentence" to int(0, PlayerPrefs.LONG_PAUSE), "pauseParagraph" to int(0, PlayerPrefs.LONG_PAUSE), "pauseComma" to int(0, PlayerPrefs.MAX_PAUSE), "pauseDash" to int(0, PlayerPrefs.MAX_PAUSE), "pitch" to num(0.5f, 2f),
            "loudness" to num(PlayerPrefs.LOUD_MIN, 3f), "clearVoice" to bool, "room" to own("room", 0), "softVoice" to own("softVoice", 0), "withMusic" to bool, "navigatorPause" to bool, "headset" to str, "headsetMarkSound" to bool, "whereAloud" to bool, "skipShort" to int(1, 20), "skipLong" to int(1, 50), "footnotes" to bool, "highlightWord" to bool,
            "pauseBack" to int(PlayerRules.BACK_MORE, 50), "callResume" to bool, "duckPercent" to int(5, 100), "markBack" to int(0, 20), "markVibrate" to bool, "holdMinutes" to int(1, 720), "noteOpens" to one(listOf(0, 1, 2)), "backCloses" to bool, "otherCloses" to bool, "backSeconds" to int(-1, 600), "backOver" to one(listOf(0, 1, 2)), "returnMin" to one(listOf(0, 1, 5, 15, -1)), "readingSeconds" to own("readingSeconds", -1), "shadeFirst" to str, "shadeSecond" to str, "shadeLine" to str, "sideShort" to str, "sideLong" to str, "panelTimer" to bool,
            "timerMinutes" to int(-PlayerRules.MAX_CHAPTERS, 24 * 60), "timerEveryStart" to bool,
            "timerNight" to bool, "timerNightFrom" to int(0, 23), "timerNightTo" to int(0, 23), "timerSeconds" to bool, "timerWarning" to int(0, 2), "timerChapterMin" to int(0, 60), "pressExtends" to bool, "timerPause" to bool,
            "motion" to bool, "motionThreshold" to num(PlayerRules.NOISE, PlayerRules.MAX_FORCE), "stirThreshold" to num(0f, PlayerRules.MAX_FORCE), "motionMode" to int(0, 1), "motionVibrate" to bool, "faceDownPause" to bool,
            "resumeFromAsleep" to bool, "illustrationArtwork" to bool, "imageStop" to int(-1, 600), "barChapter" to bool, "sayNote" to bool, "keepBooks" to bool, "covers" to bool, "coverSize" to one(Covers.SIZES), "fullTitles" to bool, "aboutLines" to int(0, 5), "aheadMinutes" to int(0, 1440), "aheadMb" to int(0, 100_000), "aheadDays" to int(0, 365), "secondPress" to bool, "secondPressSec" to int(1, 120), "asleepBack" to int(0, 10), "asleepBackMin" to int(0, 120), "charsPerMin" to int(ReadSpeed.MIN, 5000), "libraryBy" to int(0, 3), "librarySort" to SORT,
            "recentSort" to SORT, "keepFilter" to bool, "libraryFilter" to str, "recentFilter" to str,
            "recordKbps" to { v -> (v as? Number)?.toInt()?.takeIf { it in AacFile.KBPS } }, "recordByChapter" to bool, "recordTempo" to bool,
            "openList" to bool, "readShared" to bool, "nextFile" to bool, "nextSeries" to int(PlayerRules.SERIES_OFFER, PlayerRules.SERIES_NEVER),
            "timerTerms" to { v -> (v as? String)?.let(PlayerRules::timerTerms)?.joinToString(",") },
            "tempos" to { v -> (v as? String)?.let(PlayerRules::tempos)?.joinToString(";") }, "tempoStep" to one(PlayerRules.TEMPO_STEPS), "tempoShared" to bool,
            "noteWords" to one(listOf(0, 1, 2)), "noteVoice" to str, "noteTempo" to num(0.5f, 2f), "notePitch" to num(0.5f, 2f), "imageWords" to one(listOf(0, 1, 2, 3)), "skipBrackets" to one(listOf(0, 1, 2, 3)), "signPairs" to one((0..Signs.RATIO).toList()), "signMath" to one((0..Signs.MATH_OFF).toList()), "signChess" to one((0..Signs.CHESS_OFF).toList()), "breakPauses" to one(listOf(0, 1, 2)), "chapterSound" to str, "leadIn" to own("leadIn", -1, 0),
            "timerWarnSec" to own("timerWarnSec"), "timerMoreMin" to own("timerMoreMin"), "timerTouch" to one(listOf(0, 1, 2)), "timerVolume" to bool, "shakeSec" to own("shakeSec"), "timerAgain" to bool)
        internal val READING: Map<String, (Any) -> Any?> = mapOf(
            "fontSizeSp" to num(), "typeface" to str, "lineSpacing" to num(), "paraSpacingEm" to num(), "headGapEm" to num(), "headBreak" to bool, "marginDp" to int(), "marginTopDp" to int(),
            "marginBottomDp" to int(), "redLineEm" to num(), "justify" to bool, "justifyShort" to bool, "bold" to bool, "largeText" to bool, "letterSpacingEm" to num(), "widows" to bool, "hyphenation" to str,
            "theme" to str, "dayTheme" to str, "nightTheme" to str, "highlight" to bool, "highlightDay" to int(), "highlightNight" to int(), "selectDay" to int(), "selectNight" to int(), "brightness" to num(),
            "tapCenter" to str, "tapSides" to str, "tapEdge" to int(3, 4), "tapTop" to str, "tapBottom" to str, "tapBand" to int(3, 5), "holdText" to str, "readFromWord" to bool, "doubleTap" to bool, "holdMs" to own("holdMs", 0), "edgeLight" to str, "edgeThirds" to int(1, 3), "twoFingers" to str, "swipePanel" to bool, "swipeUp" to bool, "scroll" to bool, "scrollFollow" to str, "scrollSmooth" to bool, "scrollWhole" to bool, "turnLook" to str, "turnMs" to own("turnMs"), "turnVoice" to bool, "fullScreen" to bool, "hideHeader" to bool, "headerPlace" to str,
            "markingDay" to str, "markingNight" to str, "markOrder" to str, "searchNear" to bool, "tocFolded" to bool,
            "paperDay" to str, "paperNight" to str, "paperTile" to bool, "paperVeil" to own("paperVeil"),
            "ownBg" to color, "ownText" to color, "ownMark" to color,
            "head" to { v -> (v as? String)?.let(HeadPart::parse)?.let(HeadPart::join) },
            "headSize" to int(12, 26), "headBold" to bool, "headOwn" to bool, "headImage" to bool, "headButtons" to { v -> (v as? String)?.let(BookAct::parse)?.let(BookAct::join) }, "quick" to { v -> (v as? String)?.let(BookAct::parse)?.let(BookAct::join) },
            "footPlace" to str, "footAlways" to bool, "footSize" to int(8, 24), "footPad" to int(0, 16), "footTop" to int(0, 48), "footBottom" to int(0, 48), "footBold" to bool, "footLine" to str, "foot" to { v -> (v as? String)?.let(FootPart::parse)?.let(FootPart::join) },
            "orientation" to str, "keepScreenOn" to str, "screenMinutes" to own("screenMinutes", 0), "autoSpeed" to int(60, 800), "volumeKeysTurnPages" to bool, "volumeKeysAloud" to str, "volumeKeysWithReader" to bool, "dimImagesAtNight" to bool, "pageNotes" to bool, "noteSize" to int(70, 100), "tidySpaces" to bool, "sleptBar" to bool, "markNotes" to bool, "markFixes" to bool, "wordApps" to bool, "spellWord" to bool, "fixScope" to int(0, 3), "panelHidden" to bool, "headings" to str, "pinchFont" to bool, "panelHidden" to bool, "tapZonesMirrored" to bool)

        /** Умолчания: их берут PlayerPrefs и ReadingPrefs, по ним экран настроек видит, что человек менял, и возвращает как было. */
        internal val PLAYER_DEFAULTS: Map<String, Any> = mapOf(
            "voice" to "", "tempo" to 1f, "engineTone" to true, "pauseSentence" to 0, "pauseParagraph" to 300, "pauseComma" to 100, "pauseDash" to 150, "pitch" to 1f,
            "loudness" to 1f, "clearVoice" to false, "room" to 0, "softVoice" to 0, "withMusic" to false, "navigatorPause" to false, "headset" to "", "headsetMarkSound" to true, "whereAloud" to false, "skipShort" to 1, "skipLong" to 10, "footnotes" to true, "highlightWord" to false,
            "pauseBack" to PlayerRules.BACK_AUTO, "callResume" to true, "duckPercent" to 20, "markBack" to 0, "markVibrate" to true, "holdMinutes" to 10, "noteOpens" to 0, "backCloses" to false, "otherCloses" to false, "backSeconds" to 10, "backOver" to 1, "returnMin" to 5, "readingSeconds" to -1, "shadeFirst" to HeadsetAct.MARK.name, "shadeSecond" to HeadsetAct.TIMER.name, "shadeLine" to ShadePart.save(ShadePart.USUAL), "sideShort" to HeadsetAct.FORWARD.name, "sideLong" to HeadsetAct.LONG_FORWARD.name, "panelTimer" to false,
            "timerMinutes" to 30, "timerTerms" to PlayerRules.TIMER_TERMS.joinToString(","), "timerEveryStart" to false,
            "timerNight" to false, "timerNightFrom" to 22, "timerNightTo" to 6, "timerSeconds" to true, "timerWarning" to 2, "timerChapterMin" to 0, "pressExtends" to true, "timerPause" to false,
            "motion" to true, "motionThreshold" to 2.5f, "stirThreshold" to PlayerPrefs.STIR, "motionMode" to 0, "motionVibrate" to true, "faceDownPause" to false,
            "recordKbps" to AacFile.USUAL, "recordByChapter" to false, "recordTempo" to true,
            "openList" to false, "readShared" to false, "nextFile" to true, "nextSeries" to PlayerRules.SERIES_OFFER,
            "resumeFromAsleep" to true, "illustrationArtwork" to true, "imageStop" to 0, "barChapter" to false, "sayNote" to false, "keepBooks" to true, "covers" to true, "coverSize" to 100, "fullTitles" to false, "aboutLines" to 0, "aheadMinutes" to 0, "aheadMb" to 500, "aheadDays" to 7, "secondPress" to false, "secondPressSec" to 10, "asleepBack" to 2, "asleepBackMin" to 0, "charsPerMin" to ReadSpeed.GUESS, "libraryBy" to 0, "librarySort" to LibSort.NAME.ordinal, "recentSort" to LibSort.OPENED.ordinal, "keepFilter" to false, "libraryFilter" to "", "recentFilter" to "",
            "tempos" to PlayerRules.TEMPOS.joinToString(";"), "tempoStep" to 0.05f, "tempoShared" to false,
            "noteWords" to 0, "noteVoice" to "", "noteTempo" to 1f, "notePitch" to 1f, "imageWords" to 0, "skipBrackets" to 0, "signPairs" to 0, "signMath" to 0, "signChess" to 0, "breakPauses" to 1, "chapterSound" to "", "leadIn" to -1,
            "timerWarnSec" to 60, "timerMoreMin" to 10, "timerTouch" to 0, "timerVolume" to true, "shakeSec" to 60, "timerAgain" to false)
        internal val READING_DEFAULTS: Map<String, Any> = mapOf(
            "fontSizeSp" to 20f, "typeface" to "serif", "lineSpacing" to 1.15f, "paraSpacingEm" to 0.3f, "headGapEm" to 0f, "headBreak" to true, "marginDp" to 16, "marginTopDp" to 16,
            "marginBottomDp" to 16, "redLineEm" to 1.5f, "justify" to true, "justifyShort" to false, "bold" to false, "largeText" to false, "letterSpacingEm" to 0f, "widows" to true, "hyphenation" to Hyphenation.NORMAL.name,
            "theme" to ReaderTheme.PAPER.name, "dayTheme" to ReaderTheme.PAPER.name, "nightTheme" to ReaderTheme.BLACK.name, "highlight" to true, "highlightDay" to 0, "highlightNight" to 0, "selectDay" to 0, "selectNight" to 0, "brightness" to -1f,
            "tapCenter" to TapCenter.PLAY.name, "tapSides" to TapSides.TURN.name, "tapEdge" to 3, "tapTop" to TapBand.SAME.name, "tapBottom" to TapBand.REST.name, "tapBand" to 4, "holdText" to HoldText.MENU.name, "readFromWord" to false, "doubleTap" to false, "holdMs" to 0, "edgeLight" to EdgeLight.BOTH.name, "edgeThirds" to 1, "twoFingers" to TwoFingers.NOTHING.name, "textOnly" to false, "swipePanel" to true, "swipeUp" to true, "scroll" to false, "scrollFollow" to ScrollFollow.EDGE.name, "scrollSmooth" to true, "scrollWhole" to false, "turnLook" to TurnLook.NONE.name, "turnMs" to 300, "turnVoice" to true, "fullScreen" to false, "hideHeader" to false, "headerPlace" to HeaderPlace.TOP.name, "headerTold" to false,
            "markingDay" to Marking.NORMAL.name, "markingNight" to Marking.NORMAL.name, "markOrder" to MarkOrder.BOOK.name, "searchNear" to false, "tocFolded" to false,
            "paperDay" to "", "paperNight" to "", "paperTile" to false, "paperVeil" to 70,
            "ownBg" to ReaderTheme.OWN.bg, "ownText" to ReaderTheme.OWN.text, "ownMark" to HIGHLIGHT_COLORS[3],
            "head" to HeadPart.join(listOf(HeadPart.PERCENT, HeadPart.PAGE)),
            "headSize" to 16, "headBold" to false, "headOwn" to false, "headImage" to true, "headButtons" to BookAct.join(listOf(BookAct.VOICE, BookAct.TIMER, BookAct.CONTENTS)),
            "quick" to BookAct.join(listOf(BookAct.VOICE, BookAct.DICT, BookAct.TIMER, BookAct.MARK, BookAct.FIND, BookAct.FONT, BookAct.BRIGHT, BookAct.FULL)),
            "footPlace" to FootPlace.BOTTOM.name, "footAlways" to false, "footSize" to 12, "footPad" to 3, "footTop" to 0, "footBottom" to 0, "footBold" to false, "footLine" to FootLine.PROGRESS.name, "foot" to FootPart.join(listOf(FootPart.TIME, FootPart.BATTERY, FootPart.NAME, FootPart.PAGE)),
            "orientation" to ScreenOrientation.SYSTEM.name, "keepScreenOn" to KeepScreenOn.WHILE_READING.name, "screenMinutes" to 0, "autoSpeed" to 200, "volumeKeysTurnPages" to true, "volumeKeysAloud" to VolumeAloud.VOLUME.name, "volumeKeysWithReader" to false, "dimImagesAtNight" to true, "pageNotes" to false, "noteSize" to 80, "tidySpaces" to false, "sleptBar" to true, "markNotes" to false, "markFixes" to false, "wordApps" to false, "spellWord" to false, "fixScope" to 0, "panelHidden" to false, "headings" to Headings.NORMAL.name, "pinchFont" to false, "panelHidden" to false, "panelTold" to false, "helpTold" to false, "tapAsked" to false, "tapZonesMirrored" to false)

        /** Записанное под [key] значение [v] не то, что по умолчанию; null - не записано ничего. Дробные ползунок пишет не совсем ровно. */
        internal fun changed(key: String, v: Any?): Boolean {
            val usual = PLAYER_DEFAULTS[key] ?: READING_DEFAULTS.getValue(key)
            return v != null && if (v is Float && usual is Float) abs(v - usual) > 1e-4f else v != usual
        }
    }
}
