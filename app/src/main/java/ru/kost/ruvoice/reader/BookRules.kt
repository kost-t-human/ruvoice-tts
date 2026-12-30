package ru.kost.ruvoice.reader

import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.LibSeen
import ru.kost.ruvoice.library.LibStage
import ru.kost.ruvoice.library.LibState
import ru.kost.ruvoice.player.BookEntry
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToInt

/** Список последних книг: решения без Android. */
object BookRules {
    enum class Day { TODAY, YESTERDAY, EARLIER }

    /** Выбрано [picked], касаются книги [uri]. */
    fun pick(picked: Set<String>, uri: String): Set<String> = if (uri in picked) picked - uri else picked + uri
    /** "Выбрать все": только видимые [shown], а выбранные раньше остаются, хоть их и закрыл фильтр. Видимые выбраны все - снять их. */
    fun pickAll(picked: Set<String>, shown: List<String>): Set<String> = if (allPicked(picked, shown)) picked - shown.toSet() else picked + shown
    fun allPicked(picked: Set<String>, shown: List<String>) = shown.isNotEmpty() && picked.containsAll(shown)

    /** 0..100, null - длина книги неизвестна. Начатая не меньше 1, 100 не бывает: конец говорит [finished]. */
    fun percent(e: BookEntry): Int? = when {
        e.length <= 0 -> null
        place(e) <= 0 -> 0
        else -> (100L * place(e) / e.length).toInt().coerceIn(1, 99)
    }
    /** Докуда дочитали голосом или, если потом читали молча, глазами. */
    private fun place(e: BookEntry) = if (e.view > 0) e.view else e.position

    /** Место в последних строках: у книги, дошедшей до конца, это начало последнего предложения. */
    fun atEnd(e: BookEntry): Boolean = e.length > 0 && e.position > 0 && e.length - e.position <= TAIL
    const val TAIL = 300
    /** Дошла до конца или отмечена человеком: после конца бывают примечания и реклама. */
    fun finished(e: BookEntry): Boolean = e.finishedAt > 0 || atEnd(e)
    fun stage(e: BookEntry): LibStage = if (finished(e)) LibStage.FINISHED else if (place(e) > 0) LibStage.STARTED else LibStage.NEW

    /** Сколько минут слушать до конца, до десяти: точнее не угадать. [perMin] - знаков в минуту на темпе 1 (PlayerPrefs.bookPerMin).
     * 0 - книгу не слушали, дослушали или длина неизвестна. */
    fun left(e: BookEntry, perMin: Int): Int = if (e.length <= 0 || e.tempo <= 0 || stage(e) != LibStage.STARTED) 0
        else ((e.length - place(e)) / (perMin * e.tempo) / 10).roundToInt().coerceAtLeast(1) * 10
    /** Запись с темпом, на котором книга пойдет: [shared] - общий, PlayerPrefs.sharedTempo. */
    fun paced(e: BookEntry, shared: Float?): BookEntry = if (shared == null || e.tempo <= 0) e else e.copy(tempo = shared)
    fun state(e: BookEntry, perMin: Int): LibState = stage(e).let { if (it == LibStage.STARTED) LibState(it, percent(e), left(e, perMin)) else LibState(it) }
    /** Запись для показа, порядка и фильтра. [tempo] - на каком пойдет книга, которую еще не слушали. Дочитанную слушать дальше
     * нечего, поэтому сколько осталось, у нее неизвестно. */
    fun seen(e: BookEntry, perMin: Int, tempo: Float): LibSeen = state(e, perMin).let { s ->
        val done = s.stage == LibStage.FINISHED; val known = e.length > 0
        LibSeen(s, e.openedAt, e.length, if (done) 1.0 else if (known) place(e).toDouble() / e.length else null,
            if (done || !known) null else (e.length - place(e)) / (if (e.tempo > 0) e.tempo else tempo).toDouble(), e.bookmarks.isNotEmpty(), e.edits.isNotEmpty())
    }

    /** Открывать ли книгу [e] по значку вместо списка: дочитанную и ту, до которой не дотянуться ([lost]), - нет. */
    fun resumes(e: BookEntry?, lost: (uri: String) -> Boolean): Boolean = e != null && !finished(e) && !lost(e.uri)

    /** Как назвать книги архива с путями [paths]: имя файла, а если такое же у другой - путь целиком. */
    fun names(paths: List<String>): List<String> {
        val short = paths.map { it.substringAfterLast('/') }; val count = short.groupingBy { it }.eachCount()
        return paths.indices.map { if (count[short[it]] == 1) short[it] else paths[it] }
    }

    /** Чем отличить в списке книги с одним названием и автором, по uri; у остальных - ничего. [about] - формат, папка и когда
     * открывали, "" - неизвестно. Берется самое короткое, что в группе у всех разное. */
    fun twins(books: List<BookEntry>, about: (BookEntry) -> List<String>): Map<String, String> {
        fun plain(s: String) = s.lowercase().replace('ё', 'е').filterNot { it.isWhitespace() }
        return books.groupBy { plain(it.title) to plain(it.author) }.values.filter { it.size > 1 }.flatMap { same ->
            val all = same.map(about)
            val ways = listOf(listOf(0), listOf(1), listOf(0, 1), listOf(0, 1, 2)).map { way -> all.map { a -> way.map(a::get).filter { it.isNotEmpty() }.joinToString(", ") } }
            same.map { it.uri }.zip(ways.firstOrNull { w -> w.all { it.isNotEmpty() } && w.distinct().size == w.size } ?: ways.last())
        }.toMap()
    }
    /** Формат по имени файла: "FB2" у "Книга.fb2.zip", "ZIP" у архива, про который больше ничего не известно; "" - непонятно. */
    fun format(name: String): String = name.lowercase().let { n -> n.removeSuffix(".zip").removeSuffix(".gz").substringAfterLast('.', "").takeIf(LibRules::known) ?: if (n.endsWith(".zip")) "zip" else "" }.uppercase()
    /** Папка документа [id]: "Лем" у "primary:Books/Лем/a.fb2"; "" - файл в корне или номер без пути. */
    fun folder(id: String): String = id.substringAfter(':').substringBeforeLast('/', "").substringAfterLast('/')

    fun day(at: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): Day {
        fun days(t: Long) = Calendar.getInstance(zone).run { timeInMillis = t; get(Calendar.YEAR) to get(Calendar.DAY_OF_YEAR) }
        val yesterday = Calendar.getInstance(zone).run { timeInMillis = now; add(Calendar.DAY_OF_YEAR, -1); timeInMillis }
        return when { at >= now || days(at) == days(now) -> Day.TODAY; days(at) == days(yesterday) -> Day.YESTERDAY; else -> Day.EARLIER }
    }

    /** Описание без пустых строк: иные сайты отбивают ими каждый абзац по нескольку раз. */
    fun tight(about: String): String = about.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    /** Файл [path] (канонический) из внутренней папки приложения [pkg], кроме копий книг [books]: присланная извне ссылка
     * на него прочлась бы с нашими правами. */
    fun inside(path: String, pkg: String, books: String): Boolean = path.startsWith("/data/") && "/$pkg/" in path && !path.startsWith("$books/")

    /** Книгу не открыть: права на uri или на папку, из которой он взят, больше нет ([granted] - uri с постоянным правом) или пропала копия. Удаленный файл с
     * действующим правом виден только при открытии. */
    fun lost(uri: String, granted: Set<String>, exists: (path: String) -> Boolean): Boolean =
        if (uri.startsWith("file:")) !exists(java.net.URI(uri).path) else uri !in granted && LibRules.tree(uri).let { it == null || it !in granted }
}
