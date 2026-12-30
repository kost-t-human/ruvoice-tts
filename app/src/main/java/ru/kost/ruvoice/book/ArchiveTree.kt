package ru.kost.ruvoice.book

/** Папки архива по путям его книг (BookFormats.Item.path). Вложенный архив - тоже папка, а если книга в нем одна ("Мост.fb2.zip"),
 * то просто книга. Общая для всех книг папка не показывается: [root] - откуда начинать. */
class ArchiveTree(paths: List<String>) {
    private val alone = paths.mapNotNull { p -> p.lastIndexOf(INTO).takeIf { it >= 0 }?.let { p.substring(0, it) } }.groupingBy { it }.eachCount()
    /** Папка каждой книги и ее имя. */
    private val dirs = paths.map { p ->
        val cut = p.lastIndexOf(INTO)
        // один на архив: сам архив папкой не считается, но книга в папке внутри него в ней и остается
        val single = cut >= 0 && NESTED.containsMatchIn(p.substring(0, cut + 1)) && alone[p.substring(0, cut)] == 1 && '/' !in p.substring(cut + INTO.length)
        val parts = (if (single) p.substring(0, cut).substringBeforeLast('/', "") else p.substringBeforeLast('/', "")).split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        parts.map { if (NESTED.containsMatchIn(it)) it.dropLast(1) else it }
    }
    val names = paths.map { it.substringAfterLast('/') }
    val root: List<String> = dirs.reduceOrNull { a, b -> a.zip(b).takeWhile { (x, y) -> x == y }.map { it.first } } ?: emptyList()
    val flat = dirs.all { it.size == root.size }

    fun dir(i: Int) = dirs[i]
    /** Номера всех книг в папке [dir] и глубже. */
    fun under(dir: List<String>): List<Int> = dirs.indices.filter { dirs[it].size >= dir.size && dirs[it].subList(0, dir.size) == dir }
    /** Номера книг прямо в [dir]. */
    fun books(dir: List<String>): List<Int> = dirs.indices.filter { dirs[it] == dir }
    /** Папки прямо в [dir] и сколько в каждой книг. */
    fun folders(dir: List<String>): Map<String, Int> = under(dir).filter { dirs[it].size > dir.size }.groupingBy { dirs[it][dir.size] }.eachCount()

    /** Куда положить книгу [i], распаковывая папку [dir]: папки и имя, какие примет память телефона. */
    fun target(i: Int, dir: List<String>): List<String> = (dirs[i].drop(dir.size) + names[i]).map(::clean)

    companion object {
        private const val INTO = "!/"
        private val NESTED = Regex("\\.[A-Za-z0-9]{2,5}!$")
        private val BAD = Regex("[\\\\/:*?\"<>|\\x00-\\x1f\\x7f]")
        /** Имя файла или папки без запретных знаков и не длиннее 200 байтов: предел у памяти телефона 255, запас на " (2)" и времянку. */
        fun clean(name: String): String {
            val s = name.replace(BAD, "_").trim().trimEnd('.').ifEmpty { "_" }
            val ext = s.substringAfterLast('.', "").let { if (it.length in 1..5 && it.length < s.length - 1) ".$it" else "" }
            var body = s.removeSuffix(ext)
            while ((body + ext).toByteArray().size > 200) body = body.dropLast(if (body.last().isLowSurrogate()) 2 else 1)
            return body + ext
        }
    }
}
