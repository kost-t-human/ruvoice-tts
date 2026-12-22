package ru.kost.ruvoice.library

import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.book.BookHead
import ru.kost.ruvoice.player.PlayerRules
import java.text.NumberFormat
import java.util.Locale

/** Папка, которую выбрал человек: [tree] - uri из системного окна ("content://X/tree/Y"), [id] - ее номер у провайдера.
 * [lost] - последний обход до нее не дотянулся: вынута карта, папку переименовали, право отозвано. */
data class LibFolder(val tree: String, val id: String, val name: String, val lost: Boolean = false)

/** Файл книги в папке [tree]: [id] - его номер у провайдера, [dir] - путь от выбранной папки, "" - лежит прямо в ней. По [size]
 * и [time] видно, что файл не менялся (-1 - неизвестно). [read] - название в файле искали, "" - его там нет. [series] "" - книга
 * сама по себе, [number] - место в серии, бывает 0 и 2.5; null - серия без номеров или номер не число. [added] - когда книга
 * появилась в библиотеке, 0 - раньше, чем это стали записывать. */
data class LibBook(val tree: String, val id: String, val dir: String, val name: String, val size: Long, val time: Long,
                   val title: String = "", val author: String = "", val read: Boolean = false, val series: String = "", val number: Double? = null, val added: Long = 0) {
    val label get() = title.ifBlank { PlayerRules.stem(name) }
    /** Тот же файл, через какую бы папку до него ни дошли. */
    val file get() = LibRules.file(LibRules.authority(tree), id)
}

/** Как разложены книги. */
enum class LibBy { FOLDERS, SERIES, AUTHORS }
enum class LibSort { NAME, AUTHOR, ADDED }
enum class LibStage { NEW, STARTED, FINISHED }

/** Что с книгой: у начатой [percent] прочитано (null - неизвестно) и [left] минут слушать дальше (0 - неизвестно). */
data class LibState(val stage: LibStage = LibStage.NEW, val percent: Int? = null, val left: Int = 0)

/** Где в библиотеке стоят: папка [dir] внутри выбранной [tree]. [tree] "" - список выбранных папок. У серий и авторов ([by])
 * [tree] всегда "", а [dir] - стопка книг ([LibRules.stack]), "" - все стопки. */
data class LibPlace(val tree: String, val dir: String = "", val by: LibBy = LibBy.FOLDERS)

/** Строка на экране: папка или стопка ([folder]) или книга ([book]) и что с ней ([state]).
 * [where] - чем отличить от соседних: имя файла у одноименных, путь в поиске. */
data class LibRow(val key: String, val title: String, val author: String = "", val folder: LibPlace? = null, val count: Int = 0,
                  val lost: Boolean = false, val book: LibBook? = null, val state: LibState = LibState(), val where: String = "")

/** Что нашел обход папки. [failed] - подпапки, которые не прочлись, [lost] - не прочлась и сама папка. */
class LibFound(val books: List<LibBook>, val failed: List<String> = emptyList(), val lost: Boolean = false)

class LibIndex(val folders: List<LibFolder> = emptyList(), val books: List<LibBook> = emptyList()) {
    /** Обход папки [tree] кончился. Файл с прежними размером и временем заново не читается; что лежало там, куда обход не
     * дотянулся, остается. */
    fun merge(tree: String, found: LibFound, now: Long = System.currentTimeMillis()): LibIndex {
        val marked = folders.map { if (it.tree == tree) it.copy(lost = found.lost) else it }
        if (found.lost) return LibIndex(marked, books)
        val old = books.associateBy { it.file }
        val new = found.books.map { b -> old[b.file].let { if (it != null && it.size == b.size && it.time == b.time) it.copy(tree = b.tree, dir = b.dir, name = b.name) else b.copy(added = it?.added ?: now) } }
        val seen = new.mapTo(HashSet()) { it.file }
        val kept = if (found.failed.isEmpty()) emptyList() else books.filter { b -> b.tree == tree && b.file !in seen && found.failed.any { LibRules.under(b.dir, it) } }
        return LibIndex(marked, books.filter { it.tree != tree } + new + kept)
    }

    /** Названия, авторы и серии из файлов, по [LibBook.file]; null - в файле их нет. */
    fun titled(heads: Map<String, BookHead.Head?>) = LibIndex(folders, books.map { b ->
        val k = b.file
        if (k !in heads) b else heads[k].let { b.copy(title = it?.title.orEmpty().trim(), author = it?.author.orEmpty().trim(), read = true, series = it?.series.orEmpty().trim(), number = it?.number) }
    })

    /** Выбранная раньше папка, в которой лежит папка [id] того же провайдера, или она сама. */
    fun holder(tree: String, id: String): LibFolder? = folders.firstOrNull { LibRules.authority(it.tree) == LibRules.authority(tree) && LibRules.inside(id, it.id) }

    /** Новая папка или она же снова; выбранные раньше, которые лежат внутри нее, она забирает вместе с книгами. */
    fun add(f: LibFolder): LibIndex {
        val inner = folders.filter { LibRules.authority(it.tree) == LibRules.authority(f.tree) && LibRules.inside(it.id, f.id) }.associateBy { it.tree }
        return LibIndex(folders - inner.values.toSet() + f, books.map { b ->
            val i = inner[b.tree] ?: return@map b
            b.copy(tree = f.tree, dir = listOf(i.id.substring(f.id.length).trimStart('/'), b.dir).filter { it.isNotEmpty() }.joinToString("/"))
        })
    }

    fun remove(tree: String) = LibIndex(folders.filter { it.tree != tree }, books.filter { it.tree != tree })

    // --- что показать ---

    /** С чего начинается библиотека: список папок, а когда она одна - сразу книги в ней. */
    val top get() = LibPlace(folders.singleOrNull()?.tree.orEmpty())
    /** Куда ведет "назад"; null - выше некуда. */
    fun up(p: LibPlace): LibPlace? = if (p.by != LibBy.FOLDERS) p.copy(dir = "").takeIf { it != p } else if (p.dir.isNotEmpty()) p.copy(dir = p.dir.substringBeforeLast('/', "")) else top.takeIf { it != p }
    /** [p] или ближайшая папка над ней, где еще что то есть: пока стояли, ее могли убрать. */
    fun settle(p: LibPlace): LibPlace {
        if (p.by != LibBy.FOLDERS) return if (p.dir.isEmpty() || books.any { LibRules.stack(it, p.by) == p.dir }) p else p.copy(dir = "")
        if (folders.none { it.tree == p.tree }) return top
        var at = p
        while (at.dir.isNotEmpty() && books.none { it.tree == at.tree && LibRules.under(it.dir, at.dir) }) at = at.copy(dir = at.dir.substringBeforeLast('/', ""))
        return at
    }
    fun name(p: LibPlace): String = when {
        p.by == LibBy.FOLDERS -> p.dir.substringAfterLast('/').ifEmpty { folders.firstOrNull { it.tree == p.tree }?.name.orEmpty() }
        p.dir.isEmpty() -> ""
        else -> books.firstOrNull { LibRules.stack(it, p.by) == p.dir }?.let { if (p.by == LibBy.SERIES) it.series else it.author }.orEmpty()
    }

    /** Строки папки или стопки [p]: папки по названиям, потом книги. [read] - что с книгой. */
    fun rows(p: LibPlace, read: (LibBook) -> LibState, sort: LibSort = LibSort.NAME): List<LibRow> {
        if (p.by != LibBy.FOLDERS) return stacks(p, read, sort)
        if (p.tree.isEmpty()) {
            val n = books.groupBy { it.tree }
            return piles(folders.map { LibRow(it.tree, it.name, folder = LibPlace(it.tree), count = n[it.tree].orEmpty().size, lost = it.lost) to n[it.tree].orEmpty() }, sort) { it.title }
        }
        val dirs = HashMap<String, ArrayList<LibBook>>(); val here = ArrayList<LibBook>()
        for (b in books) if (b.tree == p.tree) {
            if (b.dir == p.dir) here += b
            else if (LibRules.under(b.dir, p.dir)) dirs.getOrPut(b.dir.substring(if (p.dir.isEmpty()) 0 else p.dir.length + 1).substringBefore('/')) { ArrayList() } += b
        }
        return piles(dirs.map { (d, all) -> LibRow("$d/", d, folder = p.copy(dir = if (p.dir.isEmpty()) d else "${p.dir}/$d"), count = all.size) to all }, sort) { it.title } + lines(sorted(here, sort), read)
    }

    /** Серии или авторы, за ними книги, у которых стопки нет: одинокая книга серии стоит сама по себе. */
    private fun stacks(p: LibPlace, read: (LibBook) -> LibState, sort: LibSort): List<LibRow> {
        val series = p.by == LibBy.SERIES; val all = books.groupBy { LibRules.stack(it, p.by) }
        if (p.dir.isNotEmpty()) return all[p.dir].orEmpty().let { lines(if (series) LibRules.inSeries(it) else sorted(it, sort), read) }
        val (piles, alone) = all.entries.partition { (k, v) -> k.isNotEmpty() && (!series || v.size > 1) }
        return piles(piles.map { (k, v) -> LibRow("$k/", if (series) v[0].series else v[0].author, folder = p.copy(dir = k), count = v.size) to v }, sort) { if (series) it.title else LibRules.surname(it.title) } +
            lines(sorted(alone.flatMap { it.value }, sort), read)
    }

    /** Папки и стопки по названиям; для "недавно добавленных" выше та, куда книга пришла позже. */
    private fun piles(l: List<Pair<LibRow, List<LibBook>>>, sort: LibSort, name: (LibRow) -> String): List<LibRow> =
        l.natural { name(it.first) }.let { s -> if (sort == LibSort.ADDED) s.sortedByDescending { (_, b) -> b.maxOfOrNull { it.added } ?: 0 } else s }.map { it.first }

    /** Книги всей библиотеки, где в названии, авторе, серии или имени файла есть все слова [query]. */
    fun search(query: String, read: (LibBook) -> LibState, sort: LibSort = LibSort.NAME): List<LibRow> {
        val words = LibRules.plain(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val names = folders.associate { it.tree to it.name }
        return lines(sorted(books.filter { b -> val hay = LibRules.plain("${b.title} ${b.author} ${b.series} ${b.name}"); words.all { it in hay } }, sort), read) { listOf(names[it.tree].orEmpty(), it.dir).filter { s -> s.isNotEmpty() }.joinToString("/") }
    }

    private fun sorted(list: List<LibBook>, sort: LibSort): List<LibBook> = list.sortedBy { it.name }.natural { it.label }.let { l -> when (sort) {
        LibSort.NAME -> l
        LibSort.AUTHOR -> l.natural { LibRules.surname(it.author) }.sortedBy { it.author.isBlank() }
        LibSort.ADDED -> l.sortedByDescending { it.added }
    } }

    private fun lines(list: List<LibBook>, read: (LibBook) -> LibState, where: (LibBook) -> String = { "" }): List<LibRow> {
        val same = list.groupingBy { it.label to it.author }.eachCount()
        return list.map { b -> LibRow(b.tree + "\n" + b.id, b.label, b.author, book = b, state = read(b), where = where(b).ifEmpty { if (same[b.label to b.author]!! > 1) b.name else "" }) }
    }

    // --- файл ---

    /** Построчно: 20 000 книг json разбирал бы секунды. */
    fun text(): String = buildString {
        fun line(vararg f: String) { f.forEachIndexed { i, s -> if (i > 0) append('\t'); append(LibRules.escape(s)) }; append('\n') }
        line(HEAD, "$VERSION", "$HEADS")
        for (f in folders) {
            line("F", f.tree, f.id, f.name, if (f.lost) "1" else "")
            var dir: String? = null
            for (b in books) if (b.tree == f.tree) {
                if (b.dir != dir) { dir = b.dir; line("D", b.dir) }
                line("B", b.id, b.name, "${b.size}", "${b.time}", if (b.read) "1" else "", b.title, b.author, b.series, b.number?.toString().orEmpty(), "${b.added}")
            }
        }
    }

    companion object {
        private const val HEAD = "ruvoice-library"
        private const val VERSION = 1
        /** Какие форматы и поля умеет BookHead. Научился новым - прибавить, и названия прочтутся заново. */
        const val HEADS = 3

        /** Не наш или более новый файл - null, битые строки пропускаются. */
        fun parse(lines: Sequence<String>): LibIndex? {
            var tree: String? = null; var dir = ""; var heads = false; var first = true
            val folders = ArrayList<LibFolder>(); val books = ArrayList<LibBook>()
            for (l in lines) {
                val f = l.split('\t').map(LibRules::unescape)
                if (first) { if (f[0] != HEAD || f.getOrNull(1) != "$VERSION") return null; heads = f.getOrNull(2) == "$HEADS"; first = false; continue }
                when {
                    f[0] == "F" && f.size == 5 -> { folders += LibFolder(f[1], f[2], f[3], f[4] == "1"); tree = f[1]; dir = "" }
                    f[0] == "D" && f.size == 2 -> dir = f[1]
                    // 8 полей писала версия, которая серий и дня появления не знала
                    f[0] == "B" && (f.size == 8 || f.size == 11) && tree != null -> {
                        val read = heads && f[5] == "1"
                        // не toDoubleOrNull: он проверяет строку регулярным выражением, на тысячах книг это заметно
                        val number = f.getOrNull(9)?.ifEmpty { null }?.let { try { it.toDouble() } catch (e: NumberFormatException) { null } }
                        books += LibBook(tree, f[1], dir, f[2], f[3].toLongOrNull() ?: -1, f[4].toLongOrNull() ?: -1, f[6], f[7], read, f.getOrElse(8) { "" }, number, f.getOrNull(10)?.toLongOrNull() ?: 0)
                    }
                }
            }
            return if (first) null else LibIndex(folders, books)
        }
    }
}

private inline fun <T> List<T>.natural(name: (T) -> String): List<T> = map { PlayerRules.pieces(name(it)) to it }.sortedWith { a, b -> PlayerRules.compare(a.first, b.first) }.map { it.second }

object LibRules {
    /** Больше книг в библиотеку не берется, глубже вложенные папки не смотрятся. */
    const val MAX = 20_000
    const val DEPTH = 32

    /** Что открывает BookOpen, PDF - не на всяком телефоне. Архивы - с книгой внутри: gz с другим именем это tar и журналы. */
    private val EXT = setOf("fb2", "epub", "txt", "md", "html", "htm", "xhtml", "docx", "docm", "dotx", "dotm", "odt", "rtf", "doc", "mobi", "azw", "azw3", "prc", "pdb", "fb3", "fbz", "zip")
    fun isBook(name: String, size: Long): Boolean {
        if (name.startsWith(".") || size == 0L) return false
        val low = name.lowercase(); val at = low.lastIndexOf('.')
        return at > 0 && (low.substring(at + 1) in EXT || BookFormats.pdf && low.endsWith(".pdf") || low.endsWith(".gz") && low.dropLast(3).substringAfterLast('.', "") in EXT)
    }

    fun authority(uri: String) = uri.substringAfter("://").substringBefore('/')
    fun file(authority: String, id: String) = "$authority\n$id"

    /** Лежит ли [id] в папке [parent] или это она сама. Номер документа у файлов - путь: "primary:Books/Лем", корень "1A2B-3C4D:".
     * ponytail: у "Загрузок" номера бывают без пути ("msd:123"), вложенная папка оттуда добавится второй раз; узнать ее можно
     * только запросом DocumentsContract.findDocumentPath (Android 8+). */
    fun inside(id: String, parent: String) = id == parent || id.startsWith(if (parent.endsWith(":") || parent.endsWith("/")) parent else "$parent/")
    fun under(dir: String, parent: String) = parent.isEmpty() || inside(dir, parent)

    /** uri выбранной папки, если [uri] - документ внутри нее ("content://X/tree/Y/document/Z"). Своего права у такого документа
     * нет, читают его по праву на папку. */
    fun tree(uri: String): String? = IN_TREE.find(uri)?.value
    private val IN_TREE = Regex("^content://[^/]+/tree/[^/]+(?=/document/[^/]+$)")

    /** Книги одной серии, как их читают: по номеру, с одним номером по названию, без номера последние. */
    fun inSeries(books: List<LibBook>): List<LibBook> = books.natural { it.label }.sortedWith(compareBy(nullsLast()) { it.number })
    /** В какой стопке книга: серия или автор без оглядки на регистр, "ё" и пробелы; "" - ни в какой. */
    fun stack(b: LibBook, by: LibBy) = plain(if (by == LibBy.SERIES) b.series else b.author).trim()
    /** Автор для порядка по фамилии: в файлах она стоит последней, а перед запятой - первой. */
    fun surname(author: String) = if (',' in author) author else "${author.trim().substringAfterLast(' ')} $author"
    /** Номер в серии, как его пишут: "12", "2,5". */
    fun number(n: Double, locale: Locale): String = NumberFormat.getInstance(locale).apply { isGroupingUsed = false }.format(n)

    /** Регулярное выражение - только где есть что сжимать: зовется на каждую книгу при каждом показе серий и авторов. */
    fun plain(s: String) = s.lowercase().replace('ё', 'е').let { if ("  " in it || it.any { c -> c != ' ' && c.isWhitespace() }) it.replace(SPACES, " ") else it }
    private val SPACES = Regex("\\s+")

    /** Новый порядок строк [want] так, чтобы те, что уже на экране ([shown]), не менялись местами: названия дочитываются, пока
     * по списку ведут пальцем. Новая строка встает за той, за которой она в [want]. */
    fun <T> calm(shown: List<T>, want: List<T>, key: (T) -> String): List<T> {
        val had = shown.mapTo(HashSet(), key); if (had.isEmpty()) return want
        val at = want.associateBy(key); val after = HashMap<String?, ArrayList<T>>(); var last: String? = null
        for (w in want) if (key(w) in had) last = key(w) else after.getOrPut(last) { ArrayList() } += w
        return after[null].orEmpty() + shown.mapNotNull { at[key(it)] }.flatMap { listOf(it) + after[key(it)].orEmpty() }
    }

    fun escape(s: String) = if (s.none { it < ' ' || it == '\\' }) s else s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")
    fun unescape(s: String) = if ('\\' !in s) s else ESC.replace(s) { when (it.value[1]) { 't' -> "\t"; 'n' -> "\n"; 'r' -> "\r"; else -> it.value.substring(1) } }
    private val ESC = Regex("\\\\.")
}
