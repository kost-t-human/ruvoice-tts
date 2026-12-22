package ru.kost.ruvoice.book

import ru.kost.ruvoice.text.Normalizer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/** Разобранная книга. [damaged] - файл обрезан или испорчен, здесь то, что прочлось; пропасть могла и одна картинка. */
class OpenedBook(val doc: BookDoc, val damaged: Boolean)

/** В архиве несколько книг, выбирает человек. Выбранную достает [BookOpen.extract], дальше это обычный файл. */
class BookChoice(val books: BookFormats.Books) : Exception("книг в архиве: ${books.items.size}")

/**
 * Вход для книги любого формата: файл -> [BookFormats] -> разборщик -> [BookDoc]. Формат по содержимому, [name] нужен
 * там, где байты молчат, и как название книги без своего. Картинки открытой книги отдает [BookImageSource] по тому же файлу.
 * Только в фоне. tmp - каталог времянок, тот же, что у BookImageSource.
 */
object BookOpen {
    /** Слово из словаря форм. Пока словари не загружены, переносы склеиваются только по словам самой книги. */
    private val words: (String) -> Boolean = { w -> (Normalizer.morph?.tags(w) ?: 0) != 0 }

    /** [BookChoice] - книг в архиве несколько. [BookError] - не открыть, причина в reason. [charset] - кодировку txt и html выбрал
     *  человек, имя из [BookCharset.NAMES]. */
    fun open(file: File, name: String = file.name, tmp: File? = null, charset: String? = null, isWord: (String) -> Boolean = words): OpenedBook {
        val b = read(file, name, tmp, charset, isWord)
        if (b.doc.chapters.none { c -> c.paras.any { p -> p.text.any(Char::isLetterOrDigit) } }) throw BookError(if (b.damaged) BookError.Reason.DAMAGED else BookError.Reason.EMPTY)
        return b
    }

    /** Как [open], но книга без слов не ошибка. */
    internal fun read(file: File, name: String, tmp: File?, charset: String?, isWord: (String) -> Boolean): OpenedBook = safe {
        place(file, name, tmp).use { p ->
            var bad = false
            val doc = when (p.format) {
                BookFormat.EPUB -> BookZip(p.file, tmp = tmp).use { z -> if (BookFormats.epubDrm(z)) throw BookError(BookError.Reason.DRM, "epub"); BookParser.epub(z, isWord).also { bad = z.damaged } }
                BookFormat.FB2 -> BookParser.fb2(p.file, p.zip, isWord).also { bad = !closed(p.file) }
                BookFormat.TXT, BookFormat.MD -> BookParser.txt(TxtBook.parse(BookCharset.open(p.file.readBytes(), forced = charset), p.format == BookFormat.MD, isWord), p.title)
                else -> converter(p, charset)!!.use { c -> val h = c.convert(); bad = h.damaged; BookParser.html(h, c::image, isWord) }
            }
            OpenedBook(if (doc.title.isBlank()) doc.copy(title = p.title) else doc, bad || p.damaged)
        }
    }

    /** Есть ли в конце fb2 его закрывающий тег: без него файл недокачан. */
    private fun closed(f: File) = RandomAccessFile(f, "r").use { r ->
        val b = ByteArray(minOf(r.length(), 4096L).toInt()); r.seek(r.length() - b.size); r.readFully(b)
        "FictionBook>" in String(b, Charsets.ISO_8859_1).replace("\u0000", "")   // в UTF-16 через один
    }

    /** Книга [path] из архива [file] отдельным файлом [to]. */
    fun extract(file: File, path: String, to: File, tmp: File? = null) = safe<Unit> {
        BookZip(file, tmp = tmp).use { z -> BookFormats.open(z, path) { inner, e -> BookZip.toFile(to) { inner.copy(e, it) } } }
    }

    internal fun converter(p: BookPlace, charset: String? = null): HtmlConverter? = when (p.format) {
        BookFormat.DOC -> Doc(p.file)
        BookFormat.DOCX -> Docx(p.file)
        BookFormat.ODT -> Odt(p.file)
        BookFormat.RTF -> Rtf(p.file)
        BookFormat.FB3 -> Fb3(p.file)
        BookFormat.MOBI, BookFormat.PDB -> PdbBook(p.file)
        BookFormat.HTML -> HtmlFile(p.file, charset)
        else -> null
    }

    /** Снимает обертки: gz и архив с одной книгой. */
    internal fun place(file: File, name: String, tmp: File?, inGz: Boolean = false): BookPlace {
        val d = BookFormats.detect(file, name); d.refusal()?.let { throw it }
        if (d.format == BookFormat.GZ) {
            if (inGz) throw BookError(BookError.Reason.UNSUPPORTED, "gz")
            var cut = false
            val f = BookZip.toTemp(tmp) { o -> cut = file.inputStream().use { BookZip.gunzip(it, o) } }
            return try { place(f, name.removeSuffix(".gz"), tmp, true).also { it.temps += f; it.torn = cut } } catch (e: Throwable) { f.delete(); throw e }
        }
        if (d.format != BookFormat.ZIP) return BookPlace(d.format, file, name)
        val zip = BookZip(file, tmp = tmp)
        try {
            val books = BookFormats.list(zip); val book = books.items.singleOrNull() ?: throw BookChoice(books)
            val f = BookFormats.open(zip, book.path) { z, e -> z.temp(e) }
            return BookPlace(book.format, f, book.path, zip).also { it.temps += f }
        } catch (e: Throwable) { zip.close(); throw e }
    }

    /** Единственное место, где чужой файл перестает быть опасен: нехватка памяти, битые данные и любая ошибка разбора - [BookError]. */
    private inline fun <T> safe(f: () -> T): T = try { f() }
        catch (e: OutOfMemoryError) { throw BookError(BookError.Reason.TOO_BIG, "memory") }
        catch (e: StackOverflowError) { throw BookError(BookError.Reason.DAMAGED, "stack") }
        catch (e: IOException) { throw BookError(BookError.Reason.DAMAGED, "$e", e) }
        catch (e: RuntimeException) { throw BookError(BookError.Reason.DAMAGED, "$e", e) }
}

/** Файл с самой книгой: исходный или распакованная времянка. [zip] - архив вокруг нее, картинки fb2 бывают рядом с ним. */
internal class BookPlace(val format: BookFormat, val file: File, name: String, val zip: BookZip? = null) : Closeable {
    val temps = ArrayList<File>(); var torn = false
    val title = name.substringAfterLast('/').substringBeforeLast('.')
    val damaged get() = torn || zip?.damaged == true
    override fun close() { zip?.close(); temps.forEach { it.delete() } }
}

/**
 * Отдельная страница html. Картинки читаются только из самой страницы ("data:"): в модель идет ключ "data/N", номер по
 * порядку. Соседних файлов у страницы из чужого приложения нет, от них остаются описания.
 */
internal class HtmlFile(private val file: File, private val charset: String? = null) : HtmlConverter {
    private val pics by lazy { file.inputStream().use { cuts(it, null, "data:image/", ',', "\"'>") } }

    override fun convert(): HtmlBook {
        val keep = ByteArrayOutputStream(); file.inputStream().use { cuts(it, keep, "data:image/", ',', "\"'>") }
        val b = keep.toByteArray(); val raw = BookCharset.decode(b, BookCharset.declared(b), charset).text
        var n = 0; val s = dataRe.replace(raw) { "data/${n++}" }
        fun one(re: Regex) = re.find(s.take(1 shl 16))?.groupValues?.get(1) ?: ""
        return HtmlBook(preRe.replace(BookParser.junkRe.replace(s, "")) { pre(it.groupValues[1]) }, BookParser.plain(one(titleRe)).replace(spaces, " "), lang = one(langRe).lowercase())
    }

    /** Старые библиотеки держат книгу в одном <pre>, нарезанном на строки: это txt. Короткий <pre> остается как есть. */
    private fun pre(s: String): String {
        if (s.length < 3000) return s
        val out = StringBuilder(); val text = StringBuilder()
        fun flush() { for (p in TxtBook.parse(text.toString())) out.append(when (p.kind) { TxtKind.SCENE -> "<hr>"; TxtKind.TITLE -> "<h2>${p.text}</h2>"; else -> "<p>${p.text}</p>" }); text.setLength(0) }
        for (t in BookParser.tokenize(s)) if (!t.startsWith("<")) text.append(t) else if (BookParser.nameOf(t).let { it in BookParser.blockTags || it == "img" }) { flush(); out.append(t) }
        flush()
        return out.toString()
    }

    override fun image(key: String): ByteArray? {
        val c = key.removePrefix("data/").takeIf { it != key }?.toIntOrNull()?.let(pics::getOrNull)?.takeIf { ";base64" in it.head && it.last - it.first < MAX } ?: return null
        return RandomAccessFile(file, "r").use { c.base64(it) }
    }
    override fun close() {}

    private companion object {
        /** Картинка до 16 МБ в base64. */
        const val MAX = 22 shl 20
        val dataRe = Regex("data:image/[^,\"'<>]*,")
        val titleRe = Regex("<title\\b[^>]*>([^<]*)", RegexOption.IGNORE_CASE)
        val langRe = Regex("<html\\b[^>]*\\blang\\s*=\\s*[\"']?([a-zA-Z]{2})\\b", RegexOption.IGNORE_CASE)
        val preRe = Regex("<pre\\b[^>]*>([\\s\\S]*?)(?:</pre>|\\z)", RegexOption.IGNORE_CASE)
        val spaces = Regex("\\s+")
    }
}

/** Вырезанный из файла кусок: байты [first] до [last], не включая его. [head] - текст перед ним, запись в ISO-8859-1. */
internal class Cut(val head: String, val first: Long, val last: Long) {
    fun base64(f: RandomAccessFile, limit: Int = Int.MAX_VALUE): ByteArray? {
        val b = ByteArray(minOf(last - first, limit.toLong()).toInt()); f.seek(first); f.readFully(b)
        return BookParser.base64(b, 0, b.size)
    }
}

/** Картинки внутри текста (90 % файла) в память не берем: одним проходом находим места за [start]...[to] и до знака из [stop].
 *  [keep] получает файл без них, начало и конец каждого места остаются. */
internal fun cuts(input: InputStream, keep: OutputStream?, start: String, to: Char, stop: String): List<Cut> {
    val out = ArrayList<Cut>(); val b = ByteArray(1 shl 16); val ends = BooleanArray(256).also { for (c in stop) it[c.code] = true }
    val sign = start.toByteArray(); val head = StringBuilder(); var hit = 0; var pos = 0L; var from = -1L   // from >= 0 - сейчас внутри куска
    while (true) {
        val n = input.read(b); if (n < 0) break
        var text = 0   // отсюда блок еще не отдан в keep
        for (i in 0 until n) {
            val c = b[i]
            if (from >= 0) { if (ends[c.toInt() and 255]) { out += Cut(head.toString(), from, pos + i); from = -1; head.setLength(0); text = i } else continue }
            if (head.isNotEmpty()) {
                head.append((c.toInt() and 255).toChar())
                if (c == to.code.toByte()) { keep?.write(b, text, i + 1 - text); from = pos + i + 1; text = n } else if (head.length > 1000) head.setLength(0)
            } else if (c == sign[hit]) { if (++hit == sign.size) { hit = 0; head.append(start) } } else hit = if (c == sign[0]) 1 else 0
        }
        if (from < 0) keep?.write(b, text, n - text)
        pos += n
    }
    if (from >= 0) out += Cut(head.toString(), from, pos)   // файл оборван на картинке
    return out
}
