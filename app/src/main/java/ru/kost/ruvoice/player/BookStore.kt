package ru.kost.ruvoice.player

import android.annotation.SuppressLint
import ru.kost.ruvoice.text.Signs
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.IdentityHashMap

/** Отметка бодрствования: где звучало чтение, когда трогали плеер. [stir] - телефон только шевельнулся: человек ворочался. */
data class AwakeMark(val offset: Int, val at: Long, val stir: Boolean = false)
/** Правка "в этом абзаце": символы [from, to) абзаца, начинающегося с paraStart, читаются как replacement. [word] - что в книге
 * стояло на этом месте, "" - не записано. */
data class ParaEdit(val paraStart: Int, val from: Int, val to: Int, val replacement: String, val word: String = "") {
    /** Другая версия разбора сдвинула текст - на месте [from] уже не то слово, и правка молчит. */
    fun fits(paraText: String) = word.isEmpty() || paraText.startsWith(word, from)
    /** Правка "только в этой книге": каждое место, где стоит [word] (строчными), их находит [ru.kost.ruvoice.reader.Pronounce.at]. */
    val whole get() = paraStart == BOOK
    /** Одна ли это правка: как читать - не в счет. */
    val key get() = if (replacement.isEmpty()) this else copy(replacement = "")
    companion object {
        /** Вместо paraStart у правки всей книги. */
        const val BOOK = -1
        /** Вместо [word], когда разбор сменился, а слово не записано: сверить нечем, правка хранится и молчит. */
        const val UNKNOWN = "\u0000"
    }
}
data class BookEntry(
    val uri: String, val title: String, val author: String, val position: Int, val openedAt: Long,
    val marks: List<AwakeMark>, val slept: IntRange?, val stoppedByTimer: Boolean, val edits: List<ParaEdit>,
    /** Когда чтение встало (обычные часы), 0 - еще не вставало. */
    val pausedAt: Long = 0,
    /** Хеш файла книги, к которой относятся место, метки и правки. */
    val content: String = "",
    /** Длина книги (BookDoc.length) для процента в списке, 0 - запись старой версии. */
    val length: Int = 0,
    /** Недавние места, старые первыми: откуда прыгали и где остановил таймер. */
    val places: List<Place> = emptyList(),
    /** Закладки в порядке, как ставили. */
    val bookmarks: List<Place> = emptyList(),
    /** Место последнего запуска чтения человеком, до отмотки после паузы. */
    val sessionStart: Place? = null,
    /** Где в последний раз завели таймер сна, сами или он завелся по настройке. Продление и встряхивание место не меняют. */
    val timerAt: Place? = null,
    /** Чтение шло, когда запись сделана: осталось true - процесс умер во время чтения. */
    val playing: Boolean = false,
    /** Страница, до которой молчащую книгу дочитали глазами: место ее начала; -1 - там же, где голос. Запуск голоса стирает. */
    val view: Int = -1,
    /** Темп, на котором слушали эту книгу; 0 - еще не слушали или запись старой версии. */
    val tempo: Float = 0f,
    /** Пачка файлов, выбранных вместе: у них одно имя, читаются подряд по [order]. "" - книга сама по себе. */
    val queue: String = "",
    val order: Int = 0,
    /** BookParser.VERSION, по разбору которой записаны все места; 0 - неизвестно. Другая - [PlayerRules.rebase]. */
    val parser: Int = 0,
    /** Свой голос книги; "" - голос книг из настроек плеера ([PlayerRules.voice]). */
    val voice: String = "",
    /** Когда книга дочитана: дошла до конца или ее отметил человек; 0 - нет. Начало чтения сначала стирает. Отмеченная, но ни разу
     * не открытая - запись без места, [openedAt] у нее 0. */
    val finishedAt: Long = 0,
    /** Сколько страниц вышло, когда книгу сверстали целиком, и для какого вида страницы ([pagesFor]); 0 - еще не верстали.
     * Только для этого телефона. */
    val pages: Int = 0,
    val pagesFor: Int = 0,
    /** Когда место последний раз сменили чтением, листанием или переходом; открытие его не меняет. 0 - запись старой версии
     * или книгу не начинали, см. [PlayerRules.readAt]. */
    val readAt: Long = 0,
    /** На сколько был заведен таймер сна, который остановил чтение: минуты, -1 до конца главы, 0 - остановил не он или таймер уже сняли. */
    val timer: Int = 0,
    /** Что в этой книге не читать вслух. */
    val skips: List<SkipRule> = emptyList(),
    /** Снятые закладки и когда сняли ([PlayerRules.unmark]): без этого закладку вернул бы файл другого телефона из общей папки. */
    val removed: List<Place> = emptyList(),
    /** Когда человек снял отметку "дочитана", 0 - не снимал: отметка старше этого с другого телефона не берется. */
    val unfinishedAt: Long = 0,
    /** Приметное место рядом с тем, где читают ([PlayerRules.anchor]): по его словам книгу без автора узнают, когда файл дописали. */
    val anchor: Place? = null,
    /** Как в этой книге читать "10:10", математику и ходы партий; без выбора - настройки плеера. */
    val signs: Signs = Signs(),
    /** Взять правки из прошлого тома серии уже предлагали: дальше только пункт меню. */
    val offered: Boolean = false,
    /** Заголовок, по образцу которого человек разделил книгу на главы ([ru.kost.ruvoice.book.HeadLike]); "" - главы как в файле. */
    val heads: String = "",
    /** Когда человек менял правки и "не читать" и что из них снял ([Fixes.at]); ставит [BookStore.update]. */
    val editsAt: Map<ParaEdit, Long> = emptyMap(),
    val skipsAt: Map<SkipRule, Long> = emptyMap(),
    /** Заметка человека о книге целиком и когда ее правили. */
    val note: String = "", val noteAt: Long = 0,
    /** Когда книгу начали читать и сколько мс она звучала; 0 - неизвестно, это записывают с версии 1.2.5. */
    val startedAt: Long = 0, val heardMs: Long = 0,
) {
    fun edits() = Fixes(edits.associateBy { it.key }, editsAt)
    fun skips() = Fixes(skips.associateWith { it }, skipsAt)
}
/** Место в книге: начало предложения, когда записано (обычные часы) и первые слова. У закладки - и заметка человека, [noteAt] - когда ее
 * правили, 0 - никогда. Прежняя версия этих двух в файле не видит. */
data class Place(val offset: Int, val at: Long, val words: String, val note: String = "", val noteAt: Long = 0) {
    companion object { const val MAX_NOTE = 500; /** Заметка о книге: сюда пишут и пересказ. */ const val MAX_ABOUT = 5000 }
}

/** Последние книги одним json-файлом; запись атомарна (tmp + rename). Блокировка общая для всех экземпляров
 * на один файл в процессе. Битая запись пропускается, остальные живут; файл, который не json, читается как пустой.
 * Перед первой перезаписью и такой файл, и файл с битой записью сохраняется как <файл>.bak, а если диск файла не отдал, он не перезаписывается. [keep] - разобранный
 * список остается в памяти, пока файл не сменился ([stamp]); пишется все равно сразу. */
class BookStore(private val file: File, private val keep: Boolean = false) {
    private val lock = locks.getOrPut(file.canonicalPath) { Memory() }
    /** Замок файла, он же разобранный список и какой это был файл. */
    private class Memory { var kept: Kept? = null; var stamp: Any? = null
        /** Записи прошлого сохранения текстом: место пишется раз в полминуты, и меняется одна книга из всех. */
        var texts = IdentityHashMap<BookEntry, String>() }

    /** [gone] - хеши убранных книг и когда убрали: общая папка ([PlacesFolder]) их не вернет. В файле это еще один элемент массива, прежняя
     * версия пропускает его как битую запись. */
    private class Kept(val books: List<BookEntry> = emptyList(), val gone: Map<String, Long> = emptyMap(), /** Часть записей не разобралась. */ val torn: Boolean = false)

    fun all(): List<BookEntry> = synchronized(lock) { load()?.books.orEmpty().sortedByDescending { it.openedAt } }
    /** Книга, которую продолжать, когда ее не назвали: последняя, кроме загруженных с другого телефона, у которых файла еще нет,
     * и отмеченных дочитанными без открытия. [but] не открылась: не она и не соседи по ее пачке, их еще не читали. */
    fun last(but: String? = null): BookEntry? = all().let { l ->
        val pack = l.firstOrNull { it.uri == but }?.queue.orEmpty()
        l.firstOrNull { !it.uri.startsWith(PlayerRules.LOST) && it.openedAt > 0 && it.uri != but && (pack.isEmpty() || it.queue != pack) }
    }
    fun get(uri: String): BookEntry? = synchronized(lock) { load()?.books?.firstOrNull { it.uri == uri } }
    fun put(e: BookEntry) = edit { l -> l.filter { it.uri != e.uri } + e }
    /** Прочесть и записать под одним замком: плеер меняет место, экран книги правки. Нет такой книги - ничего. */
    fun update(uri: String, now: Long = System.currentTimeMillis(), change: (BookEntry) -> BookEntry) = edit { l -> l.firstOrNull { it.uri == uri }?.let { e -> l.filter { it.uri != uri } + PlayerRules.timed(e, change(e), now) } ?: l }
    /** То же для книги, открытой как [open]: записи нет - заводится ([PlayerRules.change]). */
    fun update(open: BookEntry, change: (BookEntry) -> BookEntry) = edit { PlayerRules.change(it, open) { e -> PlayerRules.timed(e, change(e), System.currentTimeMillis()) } }
    /** Человек убрал книгу из списка. */
    fun remove(uri: String, now: Long = System.currentTimeMillis()) = remove(setOf(uri), now)
    /** То же с несколькими, одной записью: пропадут все или, если место на диске кончилось, ни одна. */
    fun remove(uris: Set<String>, now: Long = System.currentTimeMillis()) = rewrite(whole = true) { k ->
        val (out, stay) = k.books.partition { it.uri in uris }
        if (out.isEmpty()) k else Kept(stay, gone(k, out, now))
    }
    private fun gone(k: Kept, out: List<BookEntry>, now: Long) = (k.gone + out.filter { it.content.isNotEmpty() }.associate { it.content to maxOf(now, PlayerRules.touchedAt(it)) }).let { g ->
        if (g.size <= MAX_GONE) g else g.entries.sortedBy { it.value }.takeLast(MAX_GONE).associate { it.key to it.value } }
    /** Открыли файл ([PlayerRules.open]). Запись перешла на новую версию книги - прежняя версия из файла другого телефона второй книгой не вернется. */
    fun opened(now: Long = System.currentTimeMillis(), change: (List<BookEntry>) -> PlayerRules.Opening) = rewrite { k -> change(k.books).let { Kept(it.all, gone(k, listOfNotNull(it.moved), now)) } }
    /** Сменить весь список: один разбор файла и одна запись; тот же самый список не пишется. */
    fun edit(change: (List<BookEntry>) -> List<BookEntry>) = rewrite { k -> change(k.books).let { if (it === k.books) k else Kept(it, k.gone) } }
    /** [whole] - непрочитанный список не меняется, а бросает: за его записью следом удаляют и сам файл книги. */
    private fun rewrite(whole: Boolean = false, change: (Kept) -> Kept) = synchronized(lock) {
        val read = open(); if (whole && read == null) throw IOException("список книг не разобрался")
        val old = read ?: Kept(); val new = change(old)
        if (new !== old) save(new, bad = read?.torn ?: true)
    }
    /** Влить записи с другого телефона ([PlayerRules.merge]); сколько записей добавилось и сменилось. [auto] - из общей папки, а не
     * рукой: убранное остается убранным, а у книги [open], которая открыта в плеере, место не меняется. */
    fun merge(list: List<BookEntry>, auto: Boolean = false, open: String? = null): Int {
        var n = 0
        rewrite { k ->
            val new = PlayerRules.merge(k.books, list, auto = if (auto) PlayerRules.Auto(k.gone, open) else null)
            n = (new - k.books.toSet()).size; if (n > 0) Kept(new, k.gone) else k
        }
        return n
    }
    /** Каким здешним книгам (uri) [merge] сменит то, что плеер держит у себя. Недавние места, закладки и отметку "дочитана" он не держит. */
    fun touched(list: List<BookEntry>): Set<String> {
        val old = all()
        return old.zip(PlayerRules.merge(old, list)).filter { (a, b) -> a != b.copy(places = a.places, bookmarks = a.bookmarks, finishedAt = a.finishedAt, removed = a.removed, unfinishedAt = a.unfinishedAt, offered = a.offered, editsAt = a.editsAt, skipsAt = a.skipsAt, note = a.note, noteAt = a.noteAt, startedAt = a.startedAt, heardMs = a.heardMs) }.mapTo(HashSet()) { it.first.uri }
    }

    /** Какой файл лежит под именем: после каждой записи он новый. null - файла нет или узнать нельзя (Android до 8). */
    @SuppressLint("NewApi")
    private fun stamp(f: File): Any? = if (!keep) null else runCatching { Files.readAttributes(f.toPath(), BasicFileAttributes::class.java).run { listOf(fileKey(), lastModifiedTime(), size()) } }.getOrNull()
    private fun remember(k: Kept?, stamp: Any?) { lock.stamp = stamp.takeIf { k != null }; lock.kept = k.takeIf { stamp != null } }

    private fun load(): Kept? = try { open() } catch (e: IOException) { null }
    /** Диск не отдал файл - бросает: это не пустой список, и писать поверх нельзя. */
    private fun open(): Kept? {
        val stamp = stamp(file)   // до чтения: сменят между ними - в следующий раз прочтем снова
        return if (stamp != null && stamp == lock.stamp) lock.kept else read().also { remember(it, stamp) }
    }

    /** null: файл есть, но не json-массив или ни одна запись не разобралась. Нет файла: пусто. */
    private fun read(): Kept? {
        if (!file.exists()) return Kept()
        val text = file.readText(Charsets.UTF_8)
        val a = try { JSONArray(text) } catch (e: Exception) { return null }
        var torn = false
        val gone = HashMap<String, Long>()
        val list = (0 until a.length()).mapNotNull { try {
            val o = a.getJSONObject(it); val g = o.optJSONObject(GONE)
            if (g == null) fromJson(o) else { for (k in g.keys()) gone[k] = g.getLong(k); null }
        } catch (e: Exception) { torn = true; null } }
        return if (a.length() > 0 && list.isEmpty() && gone.isEmpty()) null else Kept(list, gone, torn) // записи есть, но ни одна не разобралась (формат новее)
    }

    /** [bad]: прежний файл не разобрался. */
    private fun save(k: Kept, bad: Boolean) {
        file.parentFile?.mkdirs()
        if (bad) file.copyTo(File(file.path + ".bak"), overwrite = true)
        val tmp = File(file.path + ".tmp")   // имя одно: после смерти процесса следующая запись его же и займет
        try {
            val gone = if (k.gone.isEmpty()) emptyList() else listOf(JSONObject().put(GONE, JSONObject(k.gone)))
            // sync раньше rename: выключился телефон - под именем списка мог бы оказаться пустой файл
            val texts = IdentityHashMap<BookEntry, String>(k.books.size * 2)
            for (e in k.books) texts[e] = lock.texts[e] ?: toJson(e).toString()
            FileOutputStream(tmp).use { it.write((k.books.map { e -> texts[e] } + gone).joinToString(",", "[", "]").toByteArray()); it.fd.sync() }
            if (keep) lock.texts = texts
            val stamp = stamp(tmp)   // под именем списка его уже могли бы сменить
            if (!tmp.renameTo(file)) throw IOException("rename ${tmp.path}")
            remember(k, stamp)
        } catch (e: Exception) { tmp.delete(); throw e }
    }

    internal companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Memory>()
        private const val GONE = "gone"
        /** Срока у убранных нет: в файле другого телефона книга лежит, пока ее не уберут и там. */
        private const val MAX_GONE = 5000

        fun toJson(e: BookEntry): JSONObject = JSONObject()
            .put("uri", e.uri).put("title", e.title).put("author", e.author).put("position", e.position)
            .put("openedAt", e.openedAt).put("stoppedByTimer", e.stoppedByTimer).put("pausedAt", e.pausedAt).put("content", e.content).put("length", e.length).put("view", e.view).put("tempo", e.tempo.toDouble())
            .put("marks", JSONArray(e.marks.map { JSONArray().put(it.offset).put(it.at).put(it.stir) }))
            .put("slept", e.slept?.let { JSONArray().put(it.first).put(it.last) } ?: JSONObject.NULL)
            .put("edits", JSONArray(e.edits.map { JSONArray().put(it.paraStart).put(it.from).put(it.to).put(it.replacement).put(it.word) }))
            .put("places", JSONArray(e.places.map(::toJson))).put("bookmarks", JSONArray(e.bookmarks.map(::toJson)))
            .put("sessionStart", e.sessionStart?.let(::toJson) ?: JSONObject.NULL).put("playing", e.playing).put("queue", e.queue).put("order", e.order).put("parser", e.parser).put("voice", e.voice).put("finishedAt", e.finishedAt)
            .put("pages", e.pages).put("pagesFor", e.pagesFor).put("readAt", e.readAt).put("timer", e.timer)
            .put("skips", JSONArray(e.skips.map(::text)))
            .apply { if (e.noteAt > 0) put("note", e.note).put("noteAt", e.noteAt); if (e.startedAt > 0) put("startedAt", e.startedAt); if (e.heardMs > 0) put("heardMs", e.heardMs)
                if (e.removed.isNotEmpty()) put("removed", JSONArray(e.removed.map(::toJson))); if (e.unfinishedAt > 0) put("unfinishedAt", e.unfinishedAt); e.anchor?.let { put("anchor", toJson(it)) }; e.timerAt?.let { put("timerAt", toJson(it)) }; if (e.signs != Signs()) put("signs", JSONArray(listOf(e.signs.pair, e.signs.math, e.signs.chess))); if (e.signs.chess == Signs.CHESS_OFF) put("noChess", true); if (e.offered) put("offered", true); if (e.heads.isNotEmpty()) put("heads", e.heads)
                if (e.editsAt.isNotEmpty()) put("editsAt", JSONArray(e.editsAt.map { (k, t) -> JSONArray().put(k.paraStart).put(k.from).put(k.to).put(k.word).put(t) })); if (e.skipsAt.isNotEmpty()) put("skipsAt", JSONArray(e.skipsAt.map { (k, t) -> JSONArray().put(text(k)).put(t) })) }
        private fun toJson(p: Place) = JSONArray().put(p.offset).put(p.at).put(p.words).apply { if (p.note.isNotEmpty() || p.noteAt > 0) put(p.note).put(p.noteAt) }
        private fun place(a: JSONArray, now: Long) = Place(a.getInt(0), a.getLong(1).coerceAtMost(now), a.getString(2), (a.opt(3) as? String).orEmpty().take(Place.MAX_NOTE), a.optLong(4).coerceIn(0, now)).takeIf { it.offset >= 0 }
        private fun places(a: JSONArray?, now: Long) = if (a == null) emptyList() else (0 until a.length()).mapNotNull { place(a.getJSONArray(it), now) }

        /** Мест раньше начала книги не бывает, их экран не переживет; время открытия из будущего (часы другого телефона) - [now]: иначе
         * такая запись навсегда осталась бы последней. То, по чему решают, чье позже, - как в файле ([Fixes.time]). */
        fun fromJson(o: JSONObject, now: Long = System.currentTimeMillis()) = BookEntry(
            o.getString("uri"), o.getString("title"), o.getString("author"), o.getInt("position").coerceAtLeast(0), o.getLong("openedAt").coerceAtMost(now),
            o.getJSONArray("marks").let { a -> List(a.length()) { a.getJSONArray(it).let { m -> AwakeMark(m.getInt(0), m.getLong(1).coerceAtMost(now), m.optBoolean(2)) } } }.filter { it.offset >= 0 },
            o.optJSONArray("slept")?.let { it.getInt(0)..it.getInt(1) }?.takeIf { it.first in 0..it.last },
            o.getBoolean("stoppedByTimer"),
            o.getJSONArray("edits").let { a ->
                List(a.length()) { a.getJSONArray(it).let { r -> ParaEdit(r.getInt(0), r.getInt(1), r.getInt(2), r.getString(3), r.optString(4)) } }
            }.filter { (it.paraStart >= 0 || it.whole && it.word.isNotEmpty()) && it.from in 0..it.to },
            o.optLong("pausedAt", 0).coerceAtMost(now), o.optString("content"),
            places = places(o.optJSONArray("places"), now), bookmarks = places(o.optJSONArray("bookmarks"), Fixes.MAX),
            length = o.optInt("length", 0).coerceAtLeast(0),
            sessionStart = o.optJSONArray("sessionStart")?.let { place(it, now) }, playing = o.optBoolean("playing"), view = o.optInt("view", -1).coerceAtLeast(-1),
            tempo = o.optDouble("tempo", 0.0).toFloat().takeIf { it in 0.5f..PlayerRules.MAX_TEMPO } ?: 0f,
            queue = o.optString("queue"), order = o.optInt("order", 0), parser = o.optInt("parser", 0), voice = o.optString("voice"),
            finishedAt = Fixes.time(o.optLong("finishedAt")),
            pages = o.optInt("pages").coerceAtLeast(0), pagesFor = o.optInt("pagesFor"), readAt = Fixes.time(o.optLong("readAt")),
            timer = o.optInt("timer").takeIf { it in -PlayerRules.MAX_CHAPTERS..24 * 60 || it == PlayerRules.TO_MARK } ?: 0,
            skips = o.optJSONArray("skips")?.let { a -> List(a.length()) { a.optString(it) }.mapNotNull(::skip) }.orEmpty(),
            removed = places(o.optJSONArray("removed"), Fixes.MAX), unfinishedAt = Fixes.time(o.optLong("unfinishedAt")),
            anchor = o.optJSONArray("anchor")?.let { place(it, now) }, timerAt = o.optJSONArray("timerAt")?.let { place(it, now) },
            // раньше знали одно: ходы шахматной книги не читать; прежние версии видят это и сейчас
            signs = o.optJSONArray("signs")?.let { Signs.of(it.optInt(0), it.optInt(1), it.optInt(2)) } ?: Signs(chess = if (o.optBoolean("noChess")) Signs.CHESS_OFF else 0),
            offered = o.optBoolean("offered"), heads = o.optString("heads"),
            editsAt = times(o.optJSONArray("editsAt"), 4) { ParaEdit(it.getInt(0), it.getInt(1), it.getInt(2), "", it.getString(3)) }, skipsAt = times(o.optJSONArray("skipsAt"), 1) { skip(it.getString(0)) },
            note = o.optString("note").take(Place.MAX_ABOUT), noteAt = Fixes.time(o.optLong("noteAt")), startedAt = o.optLong("startedAt").coerceIn(0, now), heardMs = o.optLong("heardMs").coerceAtLeast(0),
        ).let { e ->
            // старая запись без readAt с телефона, чьи часы спешат: обрезанное время было бы новым при каждом чтении файла
            val at = PlayerRules.readAt(e.copy(openedAt = o.getLong("openedAt"), pausedAt = o.optLong("pausedAt", 0)))
            if (e.readAt == 0L && at > now) e.copy(readAt = Fixes.time(at)) else e
        }
        /** Время правок: оно в строке [at]-м. Битая строка пропускается одна: книга с местом важнее. */
        private fun <K : Any> times(a: JSONArray?, at: Int, key: (JSONArray) -> K?): Map<K, Long> = (0 until (a?.length() ?: 0)).mapNotNull {
            try { val r = a!!.getJSONArray(it); val t = Fixes.time(r.getLong(at)); if (t > 0) key(r)?.let { k -> k to t } else null } catch (e: JSONException) { null } }.toMap()
        private fun text(r: SkipRule) = when (r) { is SkipRule.Line -> "=" + r.text; is SkipRule.Brackets -> if (r.square) "[" else "(" }
        /** Правило неизвестного вида (файл новой версии) - пропустить. */
        private fun skip(s: String): SkipRule? = when { s == "(" -> SkipRule.Brackets(false); s == "[" -> SkipRule.Brackets(true); s.startsWith("=") && s.drop(1).isNotBlank() -> SkipRule.Line(s.drop(1)); else -> null }
    }
}
