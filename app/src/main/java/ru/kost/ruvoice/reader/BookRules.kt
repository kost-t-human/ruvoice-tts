package ru.kost.ruvoice.reader

import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.player.BookEntry
import java.util.Calendar
import java.util.TimeZone

/** Список последних книг: решения без Android. */
object BookRules {
    enum class Day { TODAY, YESTERDAY, EARLIER }

    /** 0..100, null - длина книги неизвестна. Начатая не меньше 1, 100 не бывает: конец говорит [finished]. */
    fun percent(e: BookEntry): Int? = when {
        e.length <= 0 -> null
        e.position <= 0 -> 0
        else -> (100L * e.position / e.length).toInt().coerceIn(1, 99)
    }

    /** Место в последних строках: у дочитанной книги это начало последнего предложения. */
    fun finished(e: BookEntry): Boolean = e.length > 0 && e.position > 0 && e.length - e.position <= 300

    /** Открывать ли книгу [e] по значку вместо списка: дочитанную и ту, до которой не дотянуться ([lost]), - нет. */
    fun resumes(e: BookEntry?, lost: (uri: String) -> Boolean): Boolean = e != null && !finished(e) && !lost(e.uri)

    /** Как назвать книги архива с путями [paths]: имя файла, а если такое же у другой - путь целиком. */
    fun names(paths: List<String>): List<String> {
        val short = paths.map { it.substringAfterLast('/') }; val count = short.groupingBy { it }.eachCount()
        return paths.indices.map { if (count[short[it]] == 1) short[it] else paths[it] }
    }

    fun day(at: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): Day {
        fun days(t: Long) = Calendar.getInstance(zone).run { timeInMillis = t; get(Calendar.YEAR) to get(Calendar.DAY_OF_YEAR) }
        val yesterday = Calendar.getInstance(zone).run { timeInMillis = now; add(Calendar.DAY_OF_YEAR, -1); timeInMillis }
        return when { at >= now || days(at) == days(now) -> Day.TODAY; days(at) == days(yesterday) -> Day.YESTERDAY; else -> Day.EARLIER }
    }

    /** Файл [path] (канонический) из внутренней папки приложения [pkg], кроме копий книг [books]: присланная извне ссылка
     * на него прочлась бы с нашими правами. */
    fun inside(path: String, pkg: String, books: String): Boolean = path.startsWith("/data/") && "/$pkg/" in path && !path.startsWith("$books/")

    /** Книгу не открыть: права на uri или на папку, из которой он взят, больше нет ([granted] - uri с постоянным правом) или пропала копия. Удаленный файл с
     * действующим правом виден только при открытии. */
    fun lost(uri: String, granted: Set<String>, exists: (path: String) -> Boolean): Boolean =
        if (uri.startsWith("file:")) !exists(java.net.URI(uri).path) else uri !in granted && LibRules.tree(uri).let { it == null || it !in granted }
}
