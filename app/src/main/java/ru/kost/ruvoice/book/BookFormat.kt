package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.File
import java.io.RandomAccessFile

/** Что мы читаем. ZIP - архив с книгами ([BookFormats.list]), GZ - одна сжатая книга ([BookZip.gunzip]), MHT - html внутри письма ([Mht]), OTHER - не читаем. */
enum class BookFormat { FB2, EPUB, TXT, MD, HTML, MHT, DOCX, ODT, RTF, DOC, MOBI, PDB, FB3, PDF, ZIP, GZ, OTHER }

/**
 * Формат файла по содержимому. Имя - только подсказка там, где байты молчат: Telegram отдает fb2 как .txt, под .doc лежит
 * rtf, а чужой формат, принятый за txt, незрячий услышит как поток мусора.
 */
object BookFormats {
    /** [title] - как назвать формат человеку ("PDF"). У файла, который просто не похож на текст, это расширение или пусто. */
    class Detected(val format: BookFormat, val title: String = format.name.lowercase(), internal val known: Boolean = true) {
        /** Ошибка для экрана, null - формат читаем. */
        fun refusal(): BookError? = if (format != BookFormat.OTHER) null else BookError(if (title == KFX_DRM) BookError.Reason.DRM else BookError.Reason.UNSUPPORTED, title)
    }
    /** Книга в архиве. [path] - ключ для [open]: путь записи, у вложенного архива "внутренний.zip!/книга.fb2". */
    class Item(val path: String, val format: BookFormat, val size: Long)

    /** [skipped] - что в архиве есть, но не прочесть: пароль, чужой формат, порча. */
    class Books(val items: List<Item>, val skipped: List<BookError>)

    /** Умеет ли этот телефон PDF ([PdfService.supported]). Нет - это чужой формат: в библиотеку и в список архива он не попадает. */
    @Volatile internal var pdf = PdfService.supported

    private const val HEAD = 1 shl 16
    private const val KFX_DRM = "KFX DRM"
    private const val INTO = "!/"

    fun detect(file: File, name: String = file.name): Detected {
        val head = file.inputStream().use { i -> val b = ByteArray(HEAD); var n = 0; while (n < b.size) { val k = i.read(b, n, b.size - n); if (k < 0) break; n += k }; b.copyOf(n) }
        return if (isZip(head)) BookZip(file).use(::detect) else sniff(head, name) { streams(file) }
    }

    fun detect(bytes: ByteArray, name: String): Detected = if (isZip(bytes)) BookZip(bytes).use(::detect) else sniff(bytes.copyOf(minOf(bytes.size, HEAD)), name) { streams { p, n -> if (p + n > bytes.size) null else bytes.copyOfRange(p.toInt(), p.toInt() + n) } }

    /** Архив: готовая книга (epub, docx, odt, fb3), набор картинок или просто архив с файлами. */
    fun detect(zip: BookZip): Detected {
        fun text(path: String) = zip.find(path)?.let { zip.head(it, HEAD) }?.let { String(it, Charsets.ISO_8859_1) } ?: ""
        val names = zip.entries.map { it.name.lowercase() }.filter(::visible); val exts = names.map(::ext).toSet()
        val mime = text("mimetype").trim()
        if (mime == "application/epub+zip" || zip.find("META-INF/container.xml") != null || "opf" in exts && "epub" !in exts && exts.any { it in htmlExt }) return Detected(BookFormat.EPUB)
        val office = "application/vnd.oasis.opendocument."
        if (mime.startsWith(office)) return if (mime.startsWith("${office}text")) Detected(BookFormat.ODT) else other(if ("spreadsheet" in mime) "ods" else if ("presentation" in mime) "odp" else "odf")
        val types = text("[Content_Types].xml")
        if (wordRe.containsMatchIn(types) || zip.find("word/document.xml") != null) return Detected(BookFormat.DOCX)
        if ("FictionBook3" in text("_rels/.rels") || zip.find("fb3/body.xml") != null) return Detected(BookFormat.FB3)
        if ("spreadsheetml" in types) return other("xlsx")
        if ("presentationml" in types) return other("pptx")
        if ("opendocument.text" in text("META-INF/manifest.xml") && zip.find("content.xml") != null) return Detected(BookFormat.ODT)
        val rest = names.filter { ext(it) !in junkExt }
        return if (rest.isNotEmpty() && rest.all { ext(it) in imageExt }) other("cbz") else Detected(BookFormat.ZIP)
    }

    /** Книги архива по порядку, вложенные архивы до двух уровней. Мелкий текст рядом с книгой (readme) не книга.
     *  Прерывается через Thread.interrupt ([InterruptedException]).
     *  Нет ни одной - [BookError]: пароль, формат не читаем (в архиве один pdf), файл поврежден, велик или книг нет. */
    fun list(zip: BookZip): Books {
        val w = Walk(); walk(zip, "", 2, w)
        val real = w.items.any { it.format !in plain }
        val all = if (real) w.items.filter { it.format !in plain || it.size !in 0..8192 } else w.items
        // PDF рядом с единственной книгой - почти всегда она же, и текст там хуже; к тому же по этому архиву уже может стоять место
        val books = all.filter { it.format != BookFormat.PDF }.takeIf { it.size == 1 } ?: all
        if (books.isNotEmpty()) return Books(books, w.skipped)
        throw w.skipped.firstOrNull { it.reason == BookError.Reason.PASSWORD } ?: w.skipped.firstOrNull() ?: BookError(if (zip.damaged) BookError.Reason.DAMAGED else BookError.Reason.NO_BOOK_IN_ARCHIVE)
    }

    /** [left] - сколько еще байтов разжать на весь обход: архив из одних бомб не должен держать экран вечно. */
    private class Walk { val items = ArrayList<Item>(); val skipped = ArrayList<BookError>(); var left = 2L shl 30 }

    private fun walk(zip: BookZip, prefix: String, depth: Int, w: Walk) {
        for (e in zip.entries) {
            checkStop()   // человек закрыл книгу, а записей 60 тысяч
            val low = e.name.lowercase(); val x = ext(low); val path = prefix + e.name
            if (!visible(low) || x in imageExt || x in junkExt || x in partExt) continue
            zip.problem(e)?.let { w.skipped += it }
            if (w.left <= 0) { w.skipped += BookError(BookError.Reason.TOO_BIG, path); return }
            var head = zip.head(e, if (x == "fb2") 4096 else HEAD) ?: continue
            if (x == "fb2" && head.size == 4096 && !isZip(head) && sniff(head, e.name) { null }.format != BookFormat.FB2) head = zip.head(e, HEAD) ?: continue
            w.left -= head.size + 16384; if (head.isEmpty()) continue   // и сама запись не бесплатна
            if (!isZip(head)) {
                val d = sniff(head, e.name) { if (x in oleExt) null else unpacked(w, e) { zip.temp(e).let { f -> try { w.left -= f.length(); streams(f) } finally { f.delete() } } } }
                if (d.format == BookFormat.GZ) w.skipped += BookError(BookError.Reason.UNSUPPORTED, "gz") else if (d.format != BookFormat.OTHER) w.items += Item(path, d.format, e.size) else if (d.known) w.skipped += d.refusal()!!
                continue
            }
            // epub, docx и другие книги-архивы узнаем без распаковки, если имя согласно с байтами
            val book = zipBooks[x]; if (book != null) { w.items += Item(path, book, e.size); continue }
            if (depth > 0) unpacked(w, e) {
                zip.nested(e).use { z ->
                    w.left -= z.length; val d = detect(z)
                    if (d.format == BookFormat.ZIP) { if (z.damaged) w.skipped += BookError(BookError.Reason.DAMAGED, path); walk(z, path + INTO, depth - 1, w) }
                    else if (d.format == BookFormat.OTHER) w.skipped += d.refusal()!! else w.items += Item(path, d.format, e.size)
                }
            }
        }
    }
    private inline fun <T> unpacked(w: Walk, e: BookZip.Entry, f: () -> T): T? = try { f() } catch (x: BookError) {
        val big = x.reason == BookError.Reason.TOO_BIG; if (big) w.left -= BookZip.LIMIT   // до предела его уже распаковали
        w.skipped += if (big) BookError(x.reason, e.name) else x; null
    }
    private val oleExt = setOf("doc", "dot", "docx", "xls", "xlsx", "ppt", "pptx", "msg", "db")

    /** Запись по [Item.path]: архивы от внешнего до того, где она лежит, и она сама. Вложенные закрывает тот, кто просил. */
    fun find(zip: BookZip, path: String): Pair<List<BookZip>, BookZip.Entry> {
        zip.find(path)?.let { return listOf(zip) to it }
        var cut = path.indexOf(INTO)
        while (cut >= 0) {
            zip.find(path.substring(0, cut))?.let { e ->
                val z = zip.nested(e)
                return try { find(z, path.substring(cut + INTO.length)).let { (zips, x) -> listOf(zip) + zips to x } } catch (x: Throwable) { z.close(); throw x }
            }
            cut = path.indexOf(INTO, cut + 1)
        }
        throw BookError(BookError.Reason.NO_BOOK_IN_ARCHIVE, path)
    }

    /** Книги архива, который сам лежит в архиве под именем [path]. */
    internal fun inside(path: String, b: Books) = Books(b.items.map { Item(path + INTO + it.path, it.format, it.size) }, b.skipped)

    /** Зашифрован ли текст epub. Запутанные шрифты (IDPF, Adobe) и зашифрованные картинки чтению не мешают. */
    fun epubDrm(zip: BookZip): Boolean {
        val x = zip.find("META-INF/encryption.xml")?.let { zip.head(it, 1 shl 22) }?.let { String(it) } ?: return false
        fun attr(d: String, tag: String, name: String): String { val a = d.indexOf(tag); val e = if (a < 0) -1 else d.indexOf('>', a); return if (e < 0) "" else Book.attr(d.substring(a, e), name) ?: "" }
        return x.split("EncryptedData>").any { d ->
            val alg = attr(d, "EncryptionMethod", "Algorithm"); val uri = attr(d, "CipherReference", "URI")
            alg.isNotEmpty() && "embedding" !in alg && "pdf/enc#RC" !in alg && (uri.isEmpty() || ext(uri.lowercase()) in htmlExt + "xml" + "opf")
        }
    }

    // ---------- имена ----------

    internal fun ext(name: String) = name.substringAfterLast('/').substringAfterLast('.', "")
    internal fun visible(low: String) = !low.startsWith("__macosx/") && low.substringAfterLast('/').let { !it.startsWith(".") && it != "thumbs.db" && it != "desktop.ini" }
    private val htmlExt = setOf("xhtml", "html", "htm")
    private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "tif", "tiff")
    private val junkExt = setOf("nfo", "diz", "url", "lnk", "sfv", "db", "ini", "m3u")
    /** Части книги, сами книгами не бывают. */
    private val partExt = setOf("css", "js", "ttf", "otf", "woff", "woff2", "opf", "ncx")
    private val plain = setOf(BookFormat.TXT, BookFormat.HTML, BookFormat.MD)
    private val zipBooks = mapOf("epub" to BookFormat.EPUB, "docx" to BookFormat.DOCX, "odt" to BookFormat.ODT, "fb3" to BookFormat.FB3)
    private val wordRe = Regex("""(wordprocessingml\.(document|template)|ms-word\.(document|template)\.macroEnabled)\.main""")

    // ---------- один файл ----------

    private fun other(title: String) = Detected(BookFormat.OTHER, title)

    /** Подпись zip в первых байтах: перед ней бывает BOM. */
    internal fun isZip(b: ByteArray): Boolean {
        for (i in 0..minOf(8, b.size - 4)) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte() && (b[i + 2] + 1 == b[i + 3].toInt()) && b[i + 2] in 3..7) return true
        return false
    }

    /** Подписи в начале файла, запись в ISO-8859-1. */
    private val signs = listOf("AT&TFORM" to "DjVu", "Rar!\u001A\u0007" to "RAR", "7z\u00BC\u00AF\u0027\u001C" to "7z", "ITSF\u0003" to "CHM", "ITOLITLS" to "LIT", "CONT\u0002\u0000" to "KFX",
        "\u00EADRMION\u00EE" to KFX_DRM, "L\u0000R\u0000F\u0000" to "LRF", "!!8-Bit!!" to "TCR", "TPZ0" to "Topaz", "BZh91AY&SY" to "bz2", "\u00FD7zXZ\u0000" to "xz", "ID3\u0002" to "mp3", "ID3\u0003" to "mp3", "ID3\u0004" to "mp3",
        "OggS\u0000" to "ogg", "fLaC\u0000" to "flac", "\u0089PNG" to "png", "\u00FF\u00D8\u00FF" to "jpg", "GIF87a" to "gif", "GIF89a" to "gif")
    private val palm = mapOf("DataPlkr" to "Plucker", "PNRdPPrs" to "eReader", "PNPdPPrs" to "eReader", "SDocSilX" to "iSilo", "ToGoToGo" to "iSilo")
    private val block = Regex("""</?(p|br|div|h[1-6]|table|pre|center|dd)\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val page = Regex("""<(!doctype\s+html|html|head|body|title)\b""", RegexOption.IGNORE_CASE)
    private val htmlTags = "html head body title meta link style p br div span h1 h2 h3 h4 h5 h6 table pre center dl ul ol section article main blockquote a b i em strong font".split(' ').toSet()
    private val fb2Re = Regex("""<(\w+:)?FictionBook\b""")

    /** [b] - начало файла до 64 КБ, [ole] - имена потоков контейнера Word, null - узнавать дорого. */
    private fun sniff(b: ByteArray, name: String, ole: () -> Set<String>?): Detected {
        val x = ext(name.lowercase()); val raw = String(b, 0, minOf(b.size, 1100), Charsets.ISO_8859_1)
        // раньше подписей: файлы PalmDB начинаются с названия книги, а оно бывает любым ("GIF89a")
        val type = if (raw.length >= 68) raw.substring(60, 68) else ""
        if (type == "BOOKMOBI") return Detected(BookFormat.MOBI)
        if (type == "TEXtREAd" || type == "zTXTGPlm") return Detected(BookFormat.PDB)
        palm[type]?.let { return other(it) }
        signs.firstOrNull { raw.startsWith(it.first) }?.let { return other(it.second) }
        if (raw.indexOf("%PDF-").let { it in 0..1024 }) return if (pdf) Detected(BookFormat.PDF) else other("PDF")
        if (raw.startsWith("\u001F\u008B\u0008")) return Detected(BookFormat.GZ)
        if (raw.startsWith("\u00D0\u00CF\u0011\u00E0")) return word(ole(), x)
        if (raw.length > 262 && raw.startsWith("ustar", 257)) return other("tar")

        val d = BookCharset.decode(b); val s = d.text; val start = s.trimStart { it <= ' ' || it == '\uFEFF' }.take(2000)
        if (start.startsWith("{\\rt")) return Detected(BookFormat.RTF)
        val tag = start.startsWith("<")
        if (fb2Re.containsMatchIn(if (tag) s else s.take(2000)) || tag && "<title-info" in s) return Detected(BookFormat.FB2)
        val root = if (tag) root(s) else ""; val local = root.substringAfter(':').lowercase()
        if (tag) when {
            local == "svg" -> return other("svg")
            root == "office:document" -> return other(Regex("opendocument\\.(spreadsheet|presentation|graphics)").find(s)?.let { mapOf("s" to "fods", "p" to "fodp", "g" to "fodg")[it.groupValues[1].take(1)] } ?: "fodt")
            local == "worddocument" -> return other("Word 2003 XML")
            root == "pkg:package" -> return other("Word XML")
            start.startsWith("<?xml") && local.isNotEmpty() && local !in htmlTags -> return other("XML ${local.take(20)}")
        }
        // больше 5 % управляющих знаков - не текст
        if (d.controls * 20 > s.length) return if (x == "pdb" || x == "prc") Detected(BookFormat.PDB) else Detected(BookFormat.OTHER, if (x.length in 1..5 && x.all { it in 'a'..'z' || it in '0'..'9' } && x != "txt") x else "", false)
        if ("MIME-Version:" in start && "multipart/related" in start) return Detected(BookFormat.MHT)
        val blocks = block.findAll(s).take(5).count()
        if (tag && (blocks > 0 || page.containsMatchIn(s) || start.startsWith("<?xml")) || blocks >= 5 || blocks > 0 && x in htmlExt) return Detected(BookFormat.HTML)
        return Detected(if (x == "md" || x == "markdown") BookFormat.MD else BookFormat.TXT)
    }

    /** Имя корневого тега: после объявлений, комментариев и doctype. */
    private fun root(s: String): String {
        var i = 0
        while (true) {
            i = s.indexOf('<', i); if (i < 0) return ""
            i = if (s.startsWith("<!--", i)) s.indexOf("-->", i + 4) else if (s.startsWith("<?", i)) s.indexOf("?>", i + 2)
                else if (s.startsWith("<!", i)) { val e = s.indexOf('>', i); val q = s.indexOf('[', i); if (q in 0 until e) s.indexOf("]>", q).let { if (it < 0) it else it + 1 } else e }
                else { var e = i + 1; while (e < s.length && (s[e].isLetterOrDigit() || s[e] in ":_-.")) e++; return s.substring(i + 1, e) }
            if (i < 0) return ""
        }
    }

    /** Контейнер старого Word: чей он, видно по именам потоков в корне. */
    private fun word(names: Set<String>?, x: String): Detected {
        fun has(n: String) = names != null && n in names
        return when {
            has("worddocument") -> Detected(BookFormat.DOC)
            has("encryptedpackage") -> if (x.startsWith("xls") || x.startsWith("ppt")) other(x) else Detected(BookFormat.DOCX)   // под паролем, разборщик скажет сам
            has("workbook") || has("book") -> other("xls")
            has("powerpoint document") -> other("ppt")
            x == "doc" || x == "dot" -> Detected(BookFormat.DOC)
            x == "docx" -> Detected(BookFormat.DOCX)
            else -> other(x)
        }
    }

    private fun streams(f: File): Set<String> = RandomAccessFile(f, "r").use { r -> streams { p, n -> if (p + n > r.length()) null else ByteArray(n).also { r.seek(p); r.readFully(it) } } }

    /** Имена строчными в корне контейнера OLE. Из файла читаются только каталог и нужные куски таблицы секторов, от его размера память не зависит. */
    private fun streams(at: (Long, Int) -> ByteArray?): Set<String> {
        fun num(b: ByteArray, i: Int) = (b[i].toInt() and 255) or (b[i + 1].toInt() and 255 shl 8) or (b[i + 2].toInt() and 255 shl 16) or (b[i + 3].toInt() shl 24)
        val h = at(0, 512) ?: return emptySet(); val size = if (h[30].toInt() == 12) 4096 else 512; val n = size / 4
        fun sector(s: Int) = if (s < 0) null else at((s + 1L) * size, size)
        /** Следующий сектор цепочки. Первые 109 кусков таблицы названы в заголовке, остальные в своей цепочке. */
        fun after(s: Int): Int {
            val k = s / n; if (k < 109) return sector(num(h, 76 + k * 4))?.let { num(it, s % n * 4) } ?: -1
            var d = num(h, 68); repeat((k - 109) / (n - 1)) { d = sector(d)?.let { num(it, size - 4) } ?: return -1 }
            return sector(d)?.let { sector(num(it, (k - 109) % (n - 1) * 4)) }?.let { num(it, s % n * 4) } ?: -1
        }
        val dir = java.io.ByteArrayOutputStream(); var s = num(h, 48)
        while (dir.size() < 1 shl 19) { dir.write(sector(s) ?: break); s = after(s) }
        val b = dir.toByteArray(); val count = b.size / 128; val out = HashSet<String>(); val seen = HashSet<Int>(); val todo = ArrayList<Int>()
        if (count > 0) todo += num(b, 76)   // дети корня; у вложенных документов такие же имена потоков
        while (todo.isNotEmpty()) {
            val i = todo.removeAt(todo.size - 1); if (i !in 0 until count || !seen.add(i)) continue
            val len = (b[i * 128 + 64].toInt() and 255) - 2; if (len in 2..62) out += String(b, i * 128, len, Charsets.UTF_16LE).lowercase()
            todo += num(b, i * 128 + 68); todo += num(b, i * 128 + 72)
        }
        return out
    }
}
