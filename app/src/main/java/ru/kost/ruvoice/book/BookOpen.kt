package ru.kost.ruvoice.book

import android.content.Context
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.text.Normalizer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/** Разобранная книга. [damaged] - файл обрезан или испорчен, здесь то, что прочлось; пропасть могла и одна картинка.
 *  [gap] - скольких глав из скольких в файле нет, null - все на месте.
 *  [draft] - словари аппки не загрузились, переносы не склеены, или разбор PDF оборвался: читать можно, в кеш класть нельзя. */
class OpenedBook(val doc: BookDoc, val damaged: Boolean, val draft: Boolean = false, val gap: Pair<Int, Int>? = null)

/** Словаря форм нет. Не RuntimeException: разборщики принимают их за порчу файла. */
internal class NoWords(cause: Throwable?) : Exception("словари не загрузились", cause)

/** В архиве несколько книг, выбирает человек. Выбранную достает [BookOpen.extract], дальше это обычный файл. */
class BookChoice(val books: BookFormats.Books) : Exception("книг в архиве: ${books.items.size}")

/**
 * Вход для книги любого формата: файл -> [BookFormats] -> разборщик -> [BookDoc]. Формат по содержимому, [name] нужен
 * там, где байты молчат, и как название книги без своего. Картинки открытой книги отдает [BookImageSource] по тому же файлу.
 * Только в фоне. tmp - каталог времянок, тот же, что у BookImageSource.
 */
object BookOpen {
    /** Слово из словаря форм, по нему склеиваются переносы ("по- вести"). Спрашивают только о книге с переносами, и тогда разбор
     *  ждет загрузки словарей: иначе текст и места в нем зависели бы от того, успели ли они. */
    fun words(ctx: Context): (String) -> Boolean {
        val morph by lazy(LazyThreadSafetyMode.NONE) {
            // Своим потоком: на прерванном FileChannel.map не работает, и словари легли бы в кучу (22 МБ) до конца процесса.
            var why: Throwable? = null
            Thread({ try { SileroModels.data(ctx) } catch (e: Throwable) { why = e } }, "book-words").apply { start() }.join()
            Normalizer.morph ?: throw NoWords(why)
        }
        return { w -> morph.tags(w) != 0 }
    }

    /** Страницы PDF силами системы, для [open]. */
    fun pdf(ctx: Context): (File) -> List<String?> = { PdfService.read(ctx, it) }
    private val noPdf: (File) -> List<String?> = { throw BookError(BookError.Reason.UNSUPPORTED, "PDF") }

    /** [isWord] - [words]. [BookChoice] - книг в архиве несколько. [BookError] - не открыть, причина в reason. Прерывается через
     *  Thread.interrupt ([InterruptedException]). [charset] - кодировку txt и html выбрал человек, имя из [BookCharset.NAMES].
     *  [pdf] - кто достает страницы PDF ([BookOpen.pdf]). */
    fun open(file: File, name: String, isWord: (String) -> Boolean, tmp: File? = null, charset: String? = null, pdf: (File) -> List<String?> = noPdf): OpenedBook {
        val b = try { read(file, name, tmp, charset, pdf, isWord) } catch (e: NoWords) { read(file, name, tmp, charset, pdf) { false }.let { OpenedBook(it.doc, it.damaged, draft = true, gap = it.gap) } }
        if (b.doc.chapters.none { c -> c.paras.any { p -> p.text.any(Char::isLetterOrDigit) } } && b.doc.images.values.all { it.spokenAlt().isEmpty() }) throw BookError(if (b.damaged) BookError.Reason.DAMAGED else if (b.gap != null) BookError.Reason.NO_CHAPTERS else BookError.Reason.EMPTY)
        return b
    }

    /** Как [open], но книга без слов не ошибка. */
    internal fun read(file: File, name: String, tmp: File?, charset: String?, pdf: (File) -> List<String?> = noPdf, isWord: (String) -> Boolean): OpenedBook = safe {
        place(file, name, tmp).use { p ->
            var bad = false; var cut = false; var gap: Pair<Int, Int>? = null
            val doc = when (p.format) {
                BookFormat.EPUB -> BookZip(p.file, tmp = tmp).use { z -> if (BookFormats.epubDrm(z)) throw BookError(BookError.Reason.DRM, "epub"); BookParser.epub(z, { lost, of -> gap = lost to of }, isWord).also { bad = z.damaged } }
                BookFormat.FB2 -> BookParser.fb2(p.file, p.zip, isWord).also { bad = !closed(p.file) }
                BookFormat.TXT, BookFormat.MD -> BookParser.txt(TxtBook.parse(BookCharset.open(p.file.readBytes(), forced = charset), p.format == BookFormat.MD, isWord), p.title)
                BookFormat.PDF -> { val pages = pdf(p.file); bad = null in pages; cut = (pages as? PdfService.Companion.Pages)?.cut == true; BookParser.txt(TxtBook.parse(PdfText.text(pages, isWord), isWord = isWord), p.title) }
                else -> converter(p, charset)!!.use { c -> val h = c.convert(); bad = h.damaged; BookParser.html(h, { k, n -> c.image(k, n) }, isWord) }
            }
            OpenedBook(if (doc.title.isBlank()) doc.copy(title = p.title) else doc, bad || p.damaged, draft = cut, gap = gap)
        }
    }

    /** PDF, у которого есть и начало, и конец. */
    fun wholePdf(f: File) = RandomAccessFile(f, "r").use { r ->
        fun part(from: Long) = ByteArray(minOf(r.length(), 1024L).toInt()).let { r.seek(from); r.readFully(it); String(it, Charsets.ISO_8859_1) }
        // после маркера ничего: у дописанного файла (правки сохраняют в конец) маркер прежней редакции есть и посередине
        "%PDF-" in part(0) && part(maxOf(0, r.length() - 1024)).trimEnd { it <= ' ' }.endsWith("%%EOF")
    }

    /** Есть ли в конце fb2 его закрывающий тег: без него файл недокачан. Хвост из нулей (файл добит до блока) не в счет. */
    private fun closed(f: File) = RandomAccessFile(f, "r").use { r ->
        var to = r.length(); var b: ByteArray
        do { b = ByteArray(minOf(to, 4096L).toInt()); to -= b.size; r.seek(to); r.readFully(b) } while (to > 0 && b.all { it.toInt() == 0 })
        if (to > 0) { val a = ByteArray(minOf(to, 100L).toInt()); r.seek(to - a.size); r.readFully(a); b = a + b }   // тег на стыке кусков
        closeRe.containsMatchIn(String(b, Charsets.ISO_8859_1).replace("\u0000", ""))   // в UTF-16 через один
    }
    private val closeRe = Regex("</(\\w+:)?FictionBook\\s*>")

    /** Книга [path] из архива [file] отдельным файлом [to]. Прежний [to] заменяется, только когда новый записан целиком, времянка
     *  рядом с ним ("book*.tmp"). true - запись или один из архивов вокруг нее испорчены,
     *  достали что прочлось. */
    fun extract(file: File, path: String, to: File, tmp: File? = null): Boolean = safe {
        if (BookFormats.detect(file, file.name).format == BookFormat.GZ) {
            var cut = false; val f = BookZip.toTemp(tmp) { o -> cut = file.inputStream().use { BookZip.gunzip(it, o) } }
            return try { extract(f, path, to, tmp) || cut } finally { f.delete() }
        }
        BookZip(file, tmp = tmp).use { z ->
            val (zips, e) = BookFormats.find(z, path)
            try {
                val part = BookZip.temp("book", ".tmp", to.absoluteFile.parentFile); BookZip.toFile(part) { zips.last().copy(e, it) }
                if (!part.renameTo(to)) { part.delete(); throw IOException("rename ${to.name}") }
                zips.any { it.damaged }
            } finally { zips.drop(1).forEach { it.close() } }
        }
    }

    /** Книги [paths] архива [file] по очереди: [f] получает номер, архив, где она лежит, и запись, а если ее не достать - null. Вложенный
     *  архив распаковывается один раз на все свои книги подряд. */
    fun each(file: File, paths: List<String>, tmp: File?, f: (Int, Pair<BookZip, BookZip.Entry>?) -> Unit): Unit = safe {
        if (BookFormats.detect(file, file.name).format == BookFormat.GZ) {
            val g = BookZip.toTemp(tmp) { o -> file.inputStream().use { BookZip.gunzip(it, o) } }
            return try { each(g, paths, tmp, f) } finally { g.delete() }
        }
        BookZip(file, tmp = tmp).use { z ->
            var zips = listOf(z); var at: String? = null   // at - начало пути всех книг архива zips.last()
            try {
                paths.forEachIndexed { i, p ->
                    val near = at?.takeIf { p.startsWith(it) }?.let { zips.last().find(p.removePrefix(it)) }
                    val e = near ?: try {
                        zips.drop(1).forEach { it.close() }; zips = listOf(z); at = null
                        val (all, x) = BookFormats.find(z, p); zips = all; if (all.size > 1 && p.endsWith(x.name)) at = p.removeSuffix(x.name)
                        x
                    } catch (e: BookError) { if (e.reason == BookError.Reason.NO_SPACE) throw e; null }
                    f(i, e?.let { zips.last() to it })
                }
            } finally { zips.drop(1).forEach { it.close() } }
        }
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

    /** Снимает обертки: gz и архив с одной книгой, не больше [depth]. */
    internal fun place(file: File, name: String, tmp: File?, depth: Int = 3): BookPlace {
        val d = BookFormats.detect(file, name); d.refusal()?.let { throw it }
        if (d.format == BookFormat.GZ) {
            if (depth < 3) throw BookError(BookError.Reason.UNSUPPORTED, "gz")
            var cut = false
            val f = BookZip.toTemp(tmp) { o -> cut = file.inputStream().use { BookZip.gunzip(it, o) } }
            return try { place(f, name.removeSuffix(".gz"), tmp, depth - 1).also { it.temps += f; it.torn = it.torn || cut } } catch (e: Throwable) { f.delete(); throw e }
        }
        if (d.format == BookFormat.MHT) {
            var cut = false
            val f = BookZip.toTemp(tmp) { o -> cut = file.inputStream().use { Mht.html(it, o) } }
            return BookPlace(BookFormat.HTML, f, name).also { it.temps += f; it.torn = cut }
        }
        if (d.format != BookFormat.ZIP) return BookPlace(d.format, file, name)
        val zip = BookZip(file, tmp = tmp); var zips = listOf(zip); var temp: File? = null
        try {
            val books = BookFormats.list(zip); val book = books.items.singleOrNull() ?: throw BookChoice(books)
            val (all, e) = BookFormats.find(zip, book.path); zips = all
            val f = all.last().temp(e); temp = f; val torn = all.any { it.damaged }
            // список верит расширению, а в "Книга.epub" бывает еще один архив с fb2
            val fmt = BookFormats.detect(f, book.path).format
            if (fmt == BookFormat.ZIP && depth > 0 || fmt == BookFormat.MHT) {
                val p = try { place(f, book.path, tmp, depth - 1) } catch (x: BookChoice) { throw BookChoice(BookFormats.inside(book.path, x.books)) }
                all.forEach { it.close() }; p.temps += f; p.torn = p.torn || torn
                return p
            }
            all.dropLast(1).forEach { it.close() }   // картинки fb2 лежат рядом с ней, внешние архивы больше не нужны
            return BookPlace(if (fmt == BookFormat.ZIP || fmt == BookFormat.GZ || fmt == BookFormat.OTHER) book.format else fmt, f, book.path, all.last()).also { it.temps += f; it.torn = torn }
        } catch (e: Throwable) { zips.forEach { it.close() }; temp?.delete(); throw e }
    }

    /** Единственное место, где чужой файл перестает быть опасен: нехватка памяти, битые данные и любая ошибка разбора - [BookError]. */
    private inline fun <T> safe(f: () -> T): T = try { f() }
        catch (e: OutOfMemoryError) { throw BookError(BookError.Reason.TOO_BIG, "memory") }
        catch (e: StackOverflowError) { throw BookError(BookError.Reason.DAMAGED, "stack") }
        catch (e: IOException) { throw BookError(BookError.Reason.DAMAGED, "$e", e) }
        catch (e: RuntimeException) { throw BookError(BookError.Reason.DAMAGED, "$e", e) }
}

/** Файл с самой книгой: исходный или распакованная времянка. [zip] - архив, где она лежит: картинки fb2 бывают рядом с ней. */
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
    private val pics by lazy { cut(null) }
    private fun cut(keep: OutputStream?) = file.inputStream().use { cuts(it, keep, "data:image/", ',', "\"'><", " \t\r\n") }

    /** Дальше ее чистит тот же [HtmlCleaner], что и mobi: <IMG SRC=a.gif ALT=Дом>, абзацы из одних <br>. */
    override fun convert(): HtmlBook {
        val keep = ByteArrayOutputStream(); cut(keep)
        val b = keep.toByteArray(); val raw = BookCharset.decode(b, BookCharset.declared(b), charset).text
        var n = 0; val s = dataRe.replace(raw) { "data/${n++}" }
        fun one(re: Regex) = re.find(s.take(1 shl 16))?.groupValues?.get(1) ?: ""
        // тегов <del> после чистки уже нет: вычеркнутое убирает tokenize до нее. <pre> бывает и в тексте скрипта
        val u = pre(BookParser.noJunk(s, scripts).let { if (it.contains("</del", true)) BookParser.tokenize(it).joinToString("") else it }).toByteArray()
        val r = HtmlCleaner(u, u.size, { a, e -> String(u, a, e - a) }, { -1 }, { t -> (t["src"] ?: t["data-src"] ?: t["href"] ?: "").let { if (it.startsWith("data:") || it.length > 2000) "" else it } }).run()
        return HtmlBook(r.html, BookParser.plain(one(titleRe)).replace(spaces, " "), lang = BookParser.langCode(one(langRe)).let { if (it == "en" && russian(r.html)) "" else it }, damaged = r.cut, toc = r.toc)
    }

    /** Русская книга на странице, у которой от шаблона осталось lang="en". */
    private fun russian(html: String): Boolean {
        var tag = false; var ru = 0; var en = 0
        for (i in 0 until minOf(html.length, 1 shl 18)) { val c = html[i]; if (c == '<') tag = true else if (c == '>') tag = false else if (!tag) { if (c in 'а'..'я') ru++ else if (c in 'a'..'z') en++ } }
        return ru > en
    }

    /** Старые библиотеки держат книгу в одном <pre>, нарезанном на строки: это txt. Короткий <pre> остается как есть. */
    private fun pre(s: String): String {
        val out = StringBuilder(); var i = 0
        while (true) {
            val a = preRe.find(s, i)?.range?.last?.plus(1) ?: break; val e = preEndRe.find(s, a)?.range?.first ?: s.length
            out.append(s, i, a); if (e - a < 3000) out.append(s, a, e) else lines(s.substring(a, e), out); i = e
        }
        return out.append(s, i, s.length).toString()
    }
    private fun lines(s: String, out: StringBuilder) {
        val text = StringBuilder()
        fun flush() { for (p in TxtBook.parse(text.toString())) out.append(when (p.kind) { TxtKind.SCENE -> "<hr>"; TxtKind.TITLE -> "<h2>${p.text}</h2>"; else -> "<p>${p.text}</p>" }); text.setLength(0) }
        val toks = BookParser.tokenize(s)
        for ((i, t) in toks.withIndex()) {
            val name = if (t.startsWith("<")) BookParser.nameOf(t) else null
            if (!t.startsWith("<")) text.append(t) else if (name in BookParser.blockTags || name == "img") { flush(); out.append(t) }
            else if (name == "br" && toks.getOrNull(i + 1)?.trimStart(' ')?.firstOrNull().let { it != '\n' && it != '\r' }) text.append('\n')
        }
        flush()
    }

    override fun image(key: String, limit: Int): ByteArray? {
        val c = key.removePrefix("data/").takeIf { it != key }?.toIntOrNull()?.let(pics::getOrNull)?.takeIf { ";base64" in it.head && it.last - it.first < MAX } ?: return null
        return RandomAccessFile(file, "r").use { c.base64(it, minOf(limit, MAX) / 3 * 4) }
    }
    override fun close() {}

    private companion object {
        /** Картинка до 16 МБ в base64. */
        const val MAX = 22 shl 20
        /** То же место, что находит [cuts]: номера картинок обязаны совпасть. */
        val dataRe = Regex("data:image/[^,\"'<> \\t\\r\\n]{0,989},")
        val titleRe = Regex("<title\\b[^>]*>([^<]*)", RegexOption.IGNORE_CASE)
        val langRe = Regex("<html\\b[^>]*\\blang\\s*=\\s*[\"']?([a-zA-Z]{2,3})(?![a-zA-Z])", RegexOption.IGNORE_CASE)
        val preRe = Regex("<pre\\b[^<>]*>", RegexOption.IGNORE_CASE); val preEndRe = Regex("</pre>", RegexOption.IGNORE_CASE)
        val spaces = Regex("\\s+"); val scripts = listOf("style", "script")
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
 *  [keep] получает файл без них, начало и конец каждого места остаются. Если до [to] встретился знак из [stop] или [bad], это не
 *  картинка, а слова о ней. Нужное место нашлось ([enough]) - дальше файл не читается. */
internal fun cuts(input: InputStream, keep: OutputStream?, start: String, to: Char, stop: String, bad: String = "", enough: (Cut) -> Boolean = { false }): List<Cut> {
    val out = ArrayList<Cut>(); val b = ByteArray(1 shl 16); val ends = BooleanArray(256).also { for (c in stop) it[c.code] = true }; val breaks = ends.copyOf().also { for (c in bad) it[c.code] = true; it[to.code] = false }
    val sign = start.toByteArray(); val head = StringBuilder(); var hit = 0; var pos = 0L; var from = -1L   // from >= 0 - сейчас внутри куска
    while (true) {
        checkStop(); val n = input.read(b); if (n < 0) break
        var text = 0   // отсюда блок еще не отдан в keep
        for (i in 0 until n) {
            val c = b[i]
            if (from >= 0) { if (ends[c.toInt() and 255]) { out += Cut(head.toString(), from, pos + i); if (enough(out.last())) return out; from = -1; head.setLength(0); text = i } else continue }
            if (head.isNotEmpty() && breaks[c.toInt() and 255]) head.setLength(0)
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
