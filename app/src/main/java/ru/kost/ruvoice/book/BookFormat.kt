package ru.kost.ruvoice.book

import java.io.File

/** Что мы читаем. ZIP - архив с книгами ([BookFormats.list]), GZ - одна сжатая книга ([BookZip.gunzip]), OTHER - не читаем. */
enum class BookFormat { FB2, EPUB, TXT, MD, HTML, DOCX, ODT, RTF, DOC, MOBI, PDB, FB3, ZIP, GZ, OTHER }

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

    private const val HEAD = 1 shl 16
    private const val KFX_DRM = "KFX DRM"
    private const val INTO = "!/"

    fun detect(file: File, name: String = file.name): Detected {
        val head = file.inputStream().use { i -> val b = ByteArray(HEAD); var n = 0; while (n < b.size) { val k = i.read(b, n, b.size - n); if (k < 0) break; n += k }; b.copyOf(n) }
        return if (isZip(head)) BookZip(file).use(::detect) else sniff(head, name) { file.readBytes() }
    }

    fun detect(bytes: ByteArray, name: String): Detected = if (isZip(bytes)) BookZip(bytes).use(::detect) else sniff(bytes.copyOf(minOf(bytes.size, HEAD)), name) { bytes }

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
     *  Нет ни одной - [BookError]: пароль, формат не читаем (в архиве один pdf), файл поврежден или книг нет. */
    fun list(zip: BookZip): List<Item> {
        val out = ArrayList<Item>(); val refused = ArrayList<Detected>()
        walk(zip, "", 2, out, refused)
        val real = out.any { it.format !in plain }
        val books = if (real) out.filter { it.format !in plain || it.size > 8192 } else out
        if (books.isNotEmpty()) return books
        if (zip.entries.any { it.encrypted }) throw BookError(BookError.Reason.PASSWORD, "zip")
        refused.firstOrNull { it.known }?.let { throw it.refusal()!! }
        throw BookError(if (zip.damaged) BookError.Reason.DAMAGED else BookError.Reason.NO_BOOK_IN_ARCHIVE)
    }

    private fun walk(zip: BookZip, prefix: String, depth: Int, out: MutableList<Item>, refused: MutableList<Detected>) {
        for (e in zip.entries) {
            val low = e.name.lowercase(); val x = ext(low)
            if (!visible(low) || x in imageExt || x in junkExt || x in partExt || e.encrypted) continue
            zip.problem(e)?.let { refused += other(it.detail) }
            val head = zip.head(e, HEAD) ?: continue; if (head.isEmpty()) continue
            // epub, docx и другие книги-архивы узнаем без распаковки, если имя согласно с байтами
            val byName = if (isZip(head)) zipBooks[x] else null
            if (byName != null) { out += Item(prefix + e.name, byName, e.size); continue }
            if (!isZip(head)) { val d = sniff(head, e.name) { zip.head(e, 1 shl 26) ?: head }; if (d.format == BookFormat.OTHER) refused += d else if (d.format != BookFormat.GZ) out += Item(prefix + e.name, d.format, e.size); continue }
            if (depth == 0) continue
            try {
                zip.nested(e).use { z ->
                    val d = detect(z)
                    if (d.format == BookFormat.ZIP) walk(z, prefix + e.name + INTO, depth - 1, out, refused) else if (d.format == BookFormat.OTHER) refused += d else out += Item(prefix + e.name, d.format, e.size)
                }
            } catch (err: BookError) { refused += other(err.detail) }
        }
    }

    /** Запись по [Item.path]: сам архив, где она лежит, и она. Вложенные архивы закрываются после [f]. */
    fun <T> open(zip: BookZip, path: String, f: (BookZip, BookZip.Entry) -> T): T {
        zip.find(path)?.let { return f(zip, it) }
        var cut = path.indexOf(INTO)
        while (cut >= 0) { zip.find(path.substring(0, cut))?.let { e -> return zip.nested(e).use { open(it, path.substring(cut + INTO.length), f) } }; cut = path.indexOf(INTO, cut + 1) }
        throw BookError(BookError.Reason.NO_BOOK_IN_ARCHIVE, path)
    }

    /** Зашифрован ли текст epub. Запутанные шрифты (IDPF, Adobe) и зашифрованные картинки чтению не мешают. */
    fun epubDrm(zip: BookZip): Boolean {
        val x = zip.find("META-INF/encryption.xml")?.let { zip.head(it, 1 shl 22) }?.let { String(it) } ?: return false
        return x.split("EncryptedData>").any { d ->
            val alg = algRe.find(d)?.groupValues?.get(1) ?: ""; val uri = uriRe.find(d)?.groupValues?.get(1) ?: ""
            alg.isNotEmpty() && "embedding" !in alg && "pdf/enc#RC" !in alg && (uri.isEmpty() || ext(uri.lowercase()) in htmlExt + "xml" + "opf")
        }
    }
    private val algRe = Regex("""EncryptionMethod\b[^>]*\bAlgorithm\s*=\s*["']([^"']*)""")
    private val uriRe = Regex("""CipherReference\b[^>]*\bURI\s*=\s*["']([^"']*)""")

    // ---------- имена ----------

    private fun ext(name: String) = name.substringAfterLast('/').substringAfterLast('.', "")
    private fun visible(low: String) = !low.startsWith("__macosx/") && low.substringAfterLast('/').let { !it.startsWith(".") && it != "thumbs.db" && it != "desktop.ini" }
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
    private fun isZip(b: ByteArray): Boolean {
        for (i in 0..minOf(8, b.size - 4)) if (b[i] == 'P'.code.toByte() && b[i + 1] == 'K'.code.toByte() && (b[i + 2] + 1 == b[i + 3].toInt()) && b[i + 2] in 3..7) return true
        return false
    }

    /** Подписи в начале файла, запись в ISO-8859-1. */
    private val signs = listOf("AT&TFORM" to "DjVu", "Rar!\u001A\u0007" to "RAR", "7z\u00BC\u00AF\u0027\u001C" to "7z", "ITSF\u0003" to "CHM", "ITOLITLS" to "LIT", "CONT\u0002\u0000" to "KFX",
        "\u00EADRMION\u00EE" to KFX_DRM, "L\u0000R\u0000F\u0000" to "LRF", "!!8-Bit!!" to "TCR", "TPZ0" to "Topaz", "BZh91AY&SY" to "bz2", "\u00FD7zXZ\u0000" to "xz", "ID3\u0002" to "mp3", "ID3\u0003" to "mp3", "ID3\u0004" to "mp3",
        "OggS\u0000" to "ogg", "fLaC\u0000" to "flac", "\u0089PNG" to "png", "\u00FF\u00D8\u00FF" to "jpg", "GIF87a" to "gif", "GIF89a" to "gif")
    private val palm = mapOf("DataPlkr" to "Plucker", "PNRdPPrs" to "eReader", "PNPdPPrs" to "eReader", "zTXTGPlm" to "zTXT", "SDocSilX" to "iSilo", "ToGoToGo" to "iSilo")
    private val block = Regex("""</?(p|br|div|h[1-6]|table|pre|center|dd)\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val page = Regex("""<(!doctype\s+html|html|head|body|title)\b""", RegexOption.IGNORE_CASE)
    private val fb2Re = Regex("""<(\w+:)?FictionBook\b""")

    /** [b] - начало файла до 64 КБ, [full] - файл целиком (нужен только контейнеру Word). */
    private fun sniff(b: ByteArray, name: String, full: () -> ByteArray): Detected {
        val x = ext(name.lowercase()); val raw = String(b, 0, minOf(b.size, 1100), Charsets.ISO_8859_1)
        signs.firstOrNull { raw.startsWith(it.first) }?.let { return other(it.second) }
        if (raw.indexOf("%PDF-").let { it in 0..1024 }) return other("PDF")
        if (raw.startsWith("\u001F\u008B\u0008")) return Detected(BookFormat.GZ)
        if (raw.startsWith("\u00D0\u00CF\u0011\u00E0")) return word(full(), x)
        if (raw.length > 262 && raw.startsWith("ustar", 257)) return other("tar")
        val type = if (raw.length >= 68) raw.substring(60, 68) else ""
        if (type == "BOOKMOBI") return Detected(BookFormat.MOBI)
        if (type == "TEXtREAd") return Detected(BookFormat.PDB)
        palm[type]?.let { return other(it) }

        val s = BookCharset.decode(b).text; val start = s.trimStart { it <= ' ' || it == '\uFEFF' }.take(2000)
        if (start.startsWith("{\\rt")) return Detected(BookFormat.RTF)
        val tag = start.startsWith("<")
        if (fb2Re.containsMatchIn(if (tag) s else s.take(2000)) || tag && "<title-info" in s) return Detected(BookFormat.FB2)
        if (tag && start.startsWith("<svg")) return other("svg")
        if (binary(s)) return if (x == "pdb" || x == "prc") Detected(BookFormat.PDB) else Detected(BookFormat.OTHER, if (x.length in 1..5 && x.all { it in 'a'..'z' || it in '0'..'9' } && x != "txt") x else "", false)
        if ("MIME-Version:" in start && "multipart/related" in start) return other("mht")
        val blocks = block.findAll(s).take(5).count()
        if (tag && (blocks > 0 || page.containsMatchIn(s) || start.startsWith("<?xml")) || blocks >= 5 || blocks > 0 && x in htmlExt) return Detected(BookFormat.HTML)
        return Detected(if (x == "md" || x == "markdown") BookFormat.MD else BookFormat.TXT)
    }

    /** Больше 5 % управляющих знаков - не текст. */
    private fun binary(s: String) = s.count { it < ' ' && it !in "\t\n\r\u000C\u000B" || it == '\u007F' } * 20 > s.length

    /** Контейнер старого Word: чей он, видно по именам потоков внутри. */
    private fun word(b: ByteArray, x: String): Detected {
        fun has(n: String) = indexOf(b, n.toByteArray(Charsets.UTF_16LE)) >= 0
        return when {
            has("WordDocument") -> Detected(BookFormat.DOC)
            has("EncryptedPackage") -> if (x.startsWith("xls") || x.startsWith("ppt")) other(x) else Detected(BookFormat.DOCX)   // под паролем, разборщик скажет сам
            has("Workbook") -> other("xls")
            has("PowerPoint Document") -> other("ppt")
            x == "doc" || x == "dot" -> Detected(BookFormat.DOC)
            else -> other(x)
        }
    }

    private fun indexOf(b: ByteArray, p: ByteArray): Int {
        for (i in 0..b.size - p.size) if (b[i] == p[0]) { var k = 1; while (k < p.size && b[i + k] == p[k]) k++; if (k == p.size) return i }
        return -1
    }
}
