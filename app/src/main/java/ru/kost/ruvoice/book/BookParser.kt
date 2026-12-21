package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book

object BookParser {
    /** Поднимать при любом изменении вывода разбора (кэш BookCache со старой версией отбрасывается). */
    const val VERSION = 4
    const val MAX_PARA = 2000
    const val MAX_CHAPTER = 60_000

    fun parse(bytes: ByteArray, fileName: String): BookDoc {
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (isZip) {
            val files = Book.zipEntries(bytes)
            if (files.keys.any { it.lowercase().endsWith(".opf") }) return epub(files, bytes)
            val fb = files.entries.firstOrNull { it.key.lowercase().endsWith(".fb2") }?.value ?: throw IllegalArgumentException("В архиве нет ни epub, ни fb2")
            return fb2Bytes(fb)
        }
        return if ("<FictionBook" in String(bytes, 0, minOf(bytes.size, 2000), Charsets.ISO_8859_1)) fb2Bytes(bytes) else txt(Book.decode(bytes), fileName)
    }

    /** <binary> (base64 картинок, у книги до 90 % размера) не декодируем и не токенизируем: вырезаем из байтов, обложку берем отдельно. */
    private fun fb2Bytes(b: ByteArray): BookDoc {
        val keep = java.io.ByteArrayOutputStream(b.size); val bins = fb2Binaries(b, keep)
        return fb2(Book.decode(keep.toByteArray())) { id -> bins[id]?.let { base64(b, it.first, it.last + 1) } }
    }

    /** Диапазоны base64 всех <binary> по id; если дан keep, в него пишутся байты файла без бинарников. */
    private fun fb2Binaries(b: ByteArray, keep: java.io.ByteArrayOutputStream?): Map<String, IntRange> {
        val open = "<binary".toByteArray(); val close = "</binary>".toByteArray(); val bins = HashMap<String, IntRange>()
        var pos = 0
        while (true) {
            val a = indexOf(b, open, pos)
            if (a < 0) break
            val gt = indexOf(b, ">".toByteArray(), a); val e = if (gt < 0) -1 else indexOf(b, close, gt)
            if (e < 0) break
            keep?.write(b, pos, a - pos)
            idRe.find(String(b, a, gt - a, Charsets.ISO_8859_1))?.let { bins[it.groupValues[1]] = (gt + 1) until e }
            pos = e + close.size
        }
        keep?.write(b, pos, b.size - pos)
        return bins
    }

    /** Байты картинки книги (весь файл книги в book): fb2 и fb2.zip по "#id", epub по пути файла. */
    internal fun imageBytes(book: ByteArray, ref: ImageRef): ByteArray? {
        val zipped = book.size > 4 && book[0] == 'P'.code.toByte() && book[1] == 'K'.code.toByte()
        if (ref.key.startsWith("#")) {
            val fb = if (!zipped) book else Book.readZip(book) { z -> generateSequence { z.nextEntry }.firstOrNull { it.name.lowercase().trimEnd('\u0000').endsWith(".fb2") }?.let { z.readBytes() } } ?: return null
            return fb2Binaries(fb, null)[ref.key.substring(1)]?.let { base64(fb, it.first, it.last + 1) }
        }
        return if (zipped) readEntry(book, ref.key) else null
    }

    private fun readEntry(zipBytes: ByteArray, path: String): ByteArray? =
        Book.readZip(zipBytes) { z -> generateSequence { z.nextEntry }.firstOrNull { Book.normalize(it.name) == path }?.let { z.readBytes().takeIf { it.isNotEmpty() } } }

    private fun indexOf(b: ByteArray, p: ByteArray, from: Int): Int {
        var i = from
        while (i <= b.size - p.size) {
            if (b[i] == p[0]) { var k = 1; while (k < p.size && b[i + k] == p[k]) k++; if (k == p.size) return i }
            i++
        }
        return -1
    }

    private fun txt(s: String, fileName: String): BookDoc {
        val lines = txtJoin(s.lines())
        val paras = lines.flatMap { splitPara(ParaKind.TEXT, it, emptyList(), emptyList()) }
        return assemble(fileName.substringAfterLast('/').substringBeforeLast('.'), "", "ru", listOf(Chapter("", paras)), emptyMap(), null)
    }

    private fun isDash(l: String) = l.isNotEmpty() && (l[0] == '—' || l[0] == '–' || l[0] == '-' && l.length > 1 && l[1] == ' ')

    /** Ширина жесткого переноса файла (90-й перцентиль длин строк внутри абзацев) или null, если файл так не нарезан. */
    internal fun wrapWidth(raw: List<String>): Int? {
        val ls = raw.map { it.trimEnd() }
        val len = (0 until ls.size - 1).filter { ls[it].isNotEmpty() && ls[it + 1].isNotEmpty() }.map { ls[it].length }.sorted()
        if (len.size < 30) return null
        val w = len[((len.size - 1) * 0.9).toInt()]
        return w.takeIf { it in 50..100 && len.count { l -> l in (w - 10)..w } >= len.size * 0.7 }
    }

    /** Склейка строк txt в абзацы. С профилем жесткого переноса клеятся длинные строки, без него строка со строчной буквы после строки не короче 40 без знака конца. */
    internal fun txtJoin(raw: List<String>): List<String> {
        val w = wrapWidth(raw)
        val out = ArrayList<String>(); val cur = StringBuilder(); var lastLen = 0
        for (line in raw) {
            val l = line.trim()
            if (l.isEmpty()) { if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }; continue }
            if (cur.isNotEmpty()) {
                val join = !isDash(l) && if (w != null) lastLen >= w - 10 else lastLen >= 40 && l[0].isLowerCase() && cur.last() !in ".!?…:;»\""
                if (!join) { out += cur.toString(); cur.setLength(0) } else cur.append(' ')
            }
            cur.append(l); lastLen = line.trimEnd().length
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    // ---------- общее ----------

    /** Режет абзац длиннее MAX_PARA по последнему ". " / "! " / "? " / "… " до лимита; стили и сноски едут со сдвигом. */
    internal fun splitPara(kind: ParaKind, text: String, styles: List<StyleSpan>, notes: List<NoteRef>): List<Para> {
        val out = ArrayList<Para>()
        var a = 0
        while (true) {
            val rest = text.length - a
            var b = text.length; var next = text.length
            if (rest > MAX_PARA) {
                val limit = a + MAX_PARA
                var cut = -1
                for (m in listOf(". ", "! ", "? ", "… ")) cut = maxOf(cut, text.lastIndexOf(m, limit - 2).takeIf { it > a } ?: -1)
                if (cut > 0) { b = cut + 1; next = cut + 2 }
                else { val sp = text.lastIndexOf(' ', limit - 1).takeIf { it > a }; if (sp != null) { b = sp; next = sp + 1 } else { b = limit; next = limit } }
            }
            val st = styles.filter { it.end > a && it.start < b }.map { StyleSpan(maxOf(it.start, a) - a, minOf(it.end, b) - a, it.style) }
            val nt = notes.filter { it.at > a && it.at <= b }.map { it.copy(at = it.at - a) }
            out += Para(kind, text.substring(a, b), st, nt, 0)
            while (next < text.length && text[next] == ' ') next++   // двойные пробелы в txt: кусок не начинается с пробела
            if (b >= text.length || next >= text.length) break
            a = next
        }
        return out
    }

    private fun splitChapter(c: Chapter): List<Chapter> {
        val parts = ArrayList<MutableList<Para>>(); var size = 0
        for (p in c.paras) {
            if (parts.isEmpty() || size + p.text.length + 1 > MAX_CHAPTER) { parts.add(ArrayList()); size = 0 }
            parts.last() += p; size += p.text.length + 1
        }
        if (parts.size <= 1) return listOf(c)
        return parts.mapIndexed { i, ps -> Chapter(if (i == 0) c.title else (c.title + " (${i + 1})").trim(), ps) }
    }

    private fun assemble(title: String, author: String, lang: String, chapters: List<Chapter>, notes: Map<String, List<Para>>, cover: ByteArray?, refs: List<ImageRef> = emptyList()): BookDoc {
        var off = 0; var ri = 0; val images = LinkedHashMap<Int, ImageRef>()
        val chs = chapters.flatMap(::splitChapter).map { c -> Chapter(c.title, c.paras.map { p -> p.copy(start = off).also { if (p.kind == ParaKind.IMAGE) images[off] = refs.getOrElse(ri++) { ImageRef("", "") }; off += p.text.length + 1 } }) }
        return BookDoc(title, author, lang, chs, notes, cover, images)
    }

    // ---------- epub ----------

    private val htmlExt = setOf("xhtml", "html", "htm")
    private val junkRe = Regex("<(head|style|script)\\b[\\s\\S]*?</\\1>|<!--[\\s\\S]*?-->", RegexOption.IGNORE_CASE)
    private val noteTypeRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*(footnote|endnote|rearnote)", RegexOption.IGNORE_CASE)
    private val wrapRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*(footnotes|endnotes|rearnotes)", RegexOption.IGNORE_CASE)
    private val norefRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*noteref", RegexOption.IGNORE_CASE)
    private val itemTagRe = Regex("<(?:\\w+:)?item\\b[^>]*>")
    private val bodyOpenRe = Regex("<body\\b[^>]*>")
    private val metaCoverRe = Regex("<(?:\\w+:)?meta\\b[^>]*>")
    private val idRe = Regex("\\bid\\s*=\\s*[\"']([^\"']*)")
    private val srcRe = Regex("\\bsrc\\s*=\\s*[\"']([^\"']*)")
    private val aOpenRe = Regex("<a\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val noteBlocks = setOf("div", "p", "li", "aside", "section")

    private fun dirOf(path: String) = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    private fun urlDecode(s: String) = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** Ключ сноски "файл#id" (путь в архиве): одинаковые fn1 из разных глав не затирают друг друга. "#id" - текущий файл. */
    private fun noteKey(file: String, href: String): String? {
        if ('#' !in href) return null
        val path = href.substringBefore('#')
        return (if (path.isEmpty()) file else Book.normalize(dirOf(file) + urlDecode(path))) + "#" + href.substringAfter('#')
    }

    private fun epub(files: Map<String, ByteArray>, zipBytes: ByteArray): BookDoc {
        val opfName = files.keys.first { it.lowercase().endsWith(".opf") }
        val opf = Book.decode(files.getValue(opfName))
        val items = itemTagRe.findAll(opf).map { it.value }.toList()
        // Оглавление EPUB3 (properties="nav") в spine - не глава.
        val navs = items.filter { Book.attr(it, "properties")?.split(' ')?.contains("nav") == true }
            .mapNotNull { Book.attr(it, "href") }.map { Book.normalize(dirOf(opfName) + urlDecode(it.substringBefore('#'))) }.toSet()
        val htmls = (Book.spine(files) ?: files.keys.toList()).distinct()
            .filter { it.lowercase().substringAfterLast('.') in htmlExt && Book.normalize(it) !in navs }
            .mapNotNull { n -> files[n]?.let { n to junkRe.replace(Book.decode(it), "") } }
        // Цели всех noteref книги: у InDesign сноска - <div id="footnote-069"> без epub:type, ее узнаем только по ссылке.
        val targets = HashSet<String>()
        for ((name, html) in htmls) for (m in aOpenRe.findAll(html))
            if (norefRe.containsMatchIn(m.value)) hrefRe.find(m.value)?.groupValues?.get(1)?.let { noteKey(name, it) }?.let(targets::add)
        val chapters = ArrayList<Chapter>(); val notes = LinkedHashMap<String, List<Para>>(); val refs = ArrayList<ImageRef>()
        for ((name, html) in htmls) {
            val toks = tokenize(html, bodyOpenRe.find(html)?.range?.last?.plus(1) ?: 0)
            var w = EpubWalker(name, targets, toks)
            w.run()
            // Блок попал в сноски только по id из noteref, а в файле есть настоящий текст: это ссылка на абзац главы, не сноска. Без целей.
            if (w.idOnly > 0 && (w.headInIdNote || w.bigIdNote || w.textAfterIdNote)) { w = EpubWalker(name, emptySet(), toks); w.run() }
            notes.putAll(w.notes)
            // Файл сносок с одним заголовком ("Примечания редакции") главой не считаем.
            if (w.paras.isNotEmpty() && !(w.notes.isNotEmpty() && w.paras.all { it.kind == ParaKind.TITLE })) { chapters += Chapter(w.title ?: "", w.paras); refs += w.refs }
        }
        val cover = epubCover(items, opf, dirOf(opfName), zipBytes)
        fun dc(n: String) = tag(opf, "dc:$n")?.let(::plain) ?: ""
        return assemble(dc("title"), dc("creator"), dc("language").substringBefore('-').ifEmpty { "ru" }, chapters, notes, cover, refs)
    }

    /** `<meta name="cover" content="id">` -> item манифеста -> байты файла; запасной вариант EPUB3 properties="cover-image". */
    private fun epubCover(items: List<String>, opf: String, dir: String, zipBytes: ByteArray): ByteArray? {
        val id = metaCoverRe.findAll(opf).firstNotNullOfOrNull { m -> if (Book.attr(m.value, "name") == "cover") Book.attr(m.value, "content") else null }
        val href = items.firstOrNull { id != null && Book.attr(it, "id") == id }?.let { Book.attr(it, "href") }
            ?: items.firstOrNull { Book.attr(it, "properties")?.contains("cover-image") == true }?.let { Book.attr(it, "href") } ?: return null
        val want = Book.normalize(dir + urlDecode(href.substringBefore('#')))
        return readEntry(zipBytes, want)
    }

    /** file - путь файла в архиве, targets - ключи "файл#id" всех noteref книги. */
    private class EpubWalker(private val file: String, private val targets: Set<String>, private val tokens: List<String>) {
        val paras = ArrayList<Para>(); val refs = ArrayList<ImageRef>()
        val notes = LinkedHashMap<String, MutableList<Para>>()
        var title: String? = null
        var idOnly = 0; var headInIdNote = false; var bigIdNote = false; var textAfterIdNote = false   // признаки главы, принятой за сноску: заголовок внутри, длиннее 3000, текст файла после нее
        private var noteLen = 0
        private var curIdOnly = false
        private var wrapId: String? = null; private var wrapDepth = 0
        private var pb: ParaBuilder? = null; private var kind = ParaKind.TEXT; private var lvl = 0
        private var quote = 0; private var noteId: String? = null
        private var noteTag = ""; private var noteDepth = 0

        private fun start(k: ParaKind, level: Int = 0): ParaBuilder { flush(); kind = k; lvl = level; return ParaBuilder().also { pb = it } }

        private fun flush() {
            val b = pb ?: return; pb = null
            val text = b.sb.toString(); if (text.isEmpty()) return
            val id = noteId
            if (id != null) { if (curIdOnly) { noteLen += text.length; if (noteLen > 3000) bigIdNote = true }; notes.getOrPut(id) { ArrayList() } += splitPara(ParaKind.TEXT, text, b.spans, b.notes); return }
            if (kind != ParaKind.TITLE && idOnly > 0) textAfterIdNote = true
            if (kind == ParaKind.TITLE && title == null && lvl in 1..3) title = text
            paras += splitPara(kind, text, b.spans.sortedBy { it.start }, b.notes)
        }

        fun run() {
            for (t in tokens) {
                if (!t.startsWith("<")) {
                    if (pb == null && t.isBlank()) continue
                    (pb ?: start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)).text(unent(t))
                    continue
                }
                val name = nameRe.find(t)?.groupValues?.get(1)?.lowercase() ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                // Сноска - блок с id, на который ведет noteref, или <aside epub:type="footnote">; конец - парный закрывающий тег.
                if (!selfClosing && name in noteBlocks) {
                    val id = idRe.find(t)?.groupValues?.get(1)?.let { "$file#$it" }
                    if (wrapId != null && noteId == wrapId) {
                        // Обертка footnotes: вложенная цель или сноска - своя сноска, остальное остается у обертки.
                        if (!closing && id != null && (id in targets || noteTypeRe.containsMatchIn(t) && !wrapRe.containsMatchIn(t))) {
                            curIdOnly = !noteTypeRe.containsMatchIn(t); if (curIdOnly) idOnly++
                            flush(); noteId = id; noteTag = name; noteDepth = 0; noteLen = 0
                        } else if (name == "aside") {
                            if (!closing) wrapDepth++ else if (wrapDepth-- == 0) { flush(); noteId = null; wrapId = null }
                        }
                    } else if (noteId != null) { if (name == noteTag) { if (!closing) noteDepth++ else if (noteDepth-- == 0) { flush(); noteId = wrapId; curIdOnly = false } } }
                    else if (!closing && id != null && (id in targets || name == "aside" && noteTypeRe.containsMatchIn(t))) {
                        curIdOnly = !noteTypeRe.containsMatchIn(t); if (curIdOnly) idOnly++
                        flush(); noteId = id; noteTag = name; noteDepth = 0; noteLen = 0
                        if (name == "aside" && wrapRe.containsMatchIn(t)) { wrapId = id; wrapDepth = 0 }
                    }
                }
                when (name) {
                    "p", "div", "li", "dt", "dd", "tr" -> if (closing) flush() else if (!selfClosing) start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                    "h1", "h2", "h3", "h4", "h5", "h6" -> if (closing) flush() else { if (noteId != null && curIdOnly) headInIdNote = true; start(ParaKind.TITLE, name[1] - '0') }
                    "blockquote" -> { flush(); if (closing) quote = maxOf(0, quote - 1) else quote++ }
                    "br" -> pb?.text(" ")
                    "aside" -> flush()
                    // Картинка внутри абзаца с текстом пропускается (как в fb2), иначе абзац рвется и теряет курсив.
                    "img" -> if (noteId == null && pb?.sb?.isEmpty() != false) {
                        paras += Para(ParaKind.IMAGE, "", emptyList(), emptyList(), 0)
                        refs += ImageRef(srcRe.find(t)?.groupValues?.get(1)?.let { Book.normalize(dirOf(file) + urlDecode(it)) } ?: "", altOf(t))
                    }
                    "em", "i", "strong", "b" -> {
                        val b = pb ?: if (closing) null else start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                        if (b != null) { if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, if (name == "strong" || name == "b") Style.BOLD else Style.ITALIC, null) }
                    }
                    "a" -> {
                        val b = pb ?: if (closing) null else start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                        if (b != null) {
                            if (closing) b.close(name)
                            else if (!selfClosing) b.open += Open(name, null, hrefRe.find(t)?.groupValues?.get(1)?.takeIf { norefRe.containsMatchIn(t) }?.let { noteKey(file, it) })
                        }
                    }
                }
            }
            flush()
        }
    }

    // ---------- fb2 ----------

    /** Теги и текст между ними. Regex "<[^>]+>|[^<]+" на Android (ICU) разбирает 500 КБ за 14 с, цикл по indexOf - мгновенно. */
    private fun tokenize(s: String, from: Int = 0): List<String> {
        val out = ArrayList<String>(); var i = from
        while (i < s.length) {
            if (s.startsWith("<!--", i)) { val e = s.indexOf("-->", i + 4); i = if (e < 0) s.length else e + 3; continue }
            val j = if (s[i] == '<') s.indexOf('>', i).let { if (it < 0) s.length else it + 1 } else s.indexOf('<', i).let { if (it < 0) s.length else it }
            out += s.substring(i, j); i = j
        }
        return out
    }
    private val nameRe = Regex("^</?([\\w:.-]+)")
    private val hrefRe = Regex("href\\s*=\\s*[\"']([^\"']*)[\"']")
    private val bodyRe = Regex("<body\\b([^>]*)>([\\s\\S]*?)</body>")

    private val tagStripRe = Regex("<[^>]+>")
    private val nameAttrRe = Regex("\\bname\\s*=")
    private fun altOf(t: String) = unent(Book.attr(t, "alt")?.takeIf { it.isNotBlank() } ?: Book.attr(t, "title") ?: "").trim()
    private fun unent(t: String) = if (t.indexOf('&') < 0) t else Book.entityRe.replace(t) { Book.entity(it.groupValues[1]) ?: it.value }
    private fun plain(s: String) = unent(s.replace(tagStripRe, "")).trim()
    private fun tag(s: String, name: String) = Regex("<$name\\b[^>]*>([\\s\\S]*?)</$name>").find(s)?.groupValues?.get(1)

    private fun fb2(s: String, binary: (String) -> ByteArray?): BookDoc {
        val info = tag(s, "title-info") ?: ""
        val author = tag(info, "author")?.let { a -> listOf("first-name", "middle-name", "last-name").mapNotNull { tag(a, it)?.let(::plain) }.filter { it.isNotEmpty() }.joinToString(" ") } ?: ""
        val lang = tag(info, "lang")?.let(::plain)?.takeIf { it.isNotEmpty() } ?: "ru"
        val coverId = tag(info, "coverpage")?.let { hrefRe.find(it)?.groupValues?.get(1)?.removePrefix("#") }
        val cover = coverId?.let(binary)
        val chapters = ArrayList<Chapter>(); val refs = ArrayList<ImageRef>()
        val notes = LinkedHashMap<String, List<Para>>()
        // Первый body всегда текст (бывает <body name="Название книги">), именованные после него - сноски, безымянные складываются.
        for ((i, m) in bodyRe.findAll(s).withIndex()) {
            val named = i > 0 && nameAttrRe.containsMatchIn(m.groupValues[1])
            val w = Fb2Walker(tokenize(m.groupValues[2]), named)
            w.run()
            if (named) notes.putAll(w.notes) else { chapters += w.chapters; refs += w.refs }
        }
        return assemble(tag(info, "book-title")?.let(::plain) ?: "", author, lang, chapters, notes, cover, refs)
    }

    private val b64 = IntArray(128) { -1 }.also { t -> "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".forEachIndexed { i, c -> t[c.code] = i } }

    private fun base64(b: ByteArray, from: Int, to: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(); var acc = 0; var bits = 0
        for (i in from until to) {
            val v = b[i].toInt().takeIf { it in 0..127 }?.let { b64[it] } ?: continue
            if (v < 0) continue
            acc = ((acc shl 6) or v) and 0xFFFFFF; bits += 6
            if (bits >= 8) { bits -= 8; out.write((acc shr bits) and 0xFF) }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private class Open(val tag: String, val style: Style?, val href: String?) { var start = -1 }

    private class ParaBuilder {
        val sb = StringBuilder(); var sp = false
        val spans = ArrayList<StyleSpan>(); val notes = ArrayList<NoteRef>(); val open = ArrayList<Open>()
        fun text(s: String) {
            for (c in s) {
                if (c.isWhitespace()) { sp = true; continue }
                if (sp && sb.isNotEmpty()) sb.append(' ')
                sp = false; sb.append(c)
                for (o in open) if (o.start < 0) o.start = sb.length - 1
            }
        }
        fun close(name: String) {
            val i = open.indexOfLast { it.tag == name }; if (i < 0) return
            val o = open.removeAt(i)
            if (o.start < 0 || sb.length <= o.start) return
            if (o.style != null) spans += StyleSpan(o.start, sb.length, o.style)
            if (o.href != null) notes += NoteRef(sb.length, o.href, sb.substring(o.start, sb.length))
        }
    }

    private class Fb2Walker(private val tokens: List<String>, private val notesMode: Boolean) {
        val chapters = ArrayList<Chapter>(); val refs = ArrayList<ImageRef>()
        val notes = LinkedHashMap<String, MutableList<Para>>()
        private val containers = ArrayList<String>()
        private val sections = ArrayList<String?>()
        private var cur = ArrayList<Para>(); private val curTitle = ArrayList<String>()
        private var pb: ParaBuilder? = null; private var pbTag = ""

        private fun flush() {
            if (cur.isNotEmpty() || curTitle.isNotEmpty()) chapters += Chapter(curTitle.joinToString(" "), cur)
            cur = ArrayList(); curTitle.clear()
        }

        private fun emit(kind: ParaKind, text: String, styles: List<StyleSpan>, nt: List<NoteRef>) {
            if (text.isEmpty() && kind != ParaKind.IMAGE) return
            if (notesMode) {
                if (containers.contains("title")) return
                val id = sections.lastOrNull { it != null } ?: return
                notes.getOrPut(id) { ArrayList() } += splitPara(ParaKind.TEXT, text, styles, nt)
                return
            }
            if (kind == ParaKind.TITLE && containers == listOf("title")) curTitle += text
            cur += splitPara(kind, text, styles.sortedBy { it.start }, nt)
        }

        private fun nextIsTitle(i: Int): Boolean {
            var j = i + 1
            while (j < tokens.size && !tokens[j].startsWith("<") && tokens[j].isBlank()) j++
            return j < tokens.size && tokens[j].startsWith("<title")
        }

        fun run() {
            for ((i, t) in tokens.withIndex()) {
                if (!t.startsWith("<")) { pb?.text(unent(t)); continue }
                val name = nameRe.find(t)?.groupValues?.get(1) ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                when (name) {
                    "section" -> if (closing) { if (sections.isNotEmpty()) sections.removeAt(sections.size - 1) } else {
                        if (!notesMode && (sections.isEmpty() || nextIsTitle(i))) { flush() }
                        if (!selfClosing) sections += idRe.find(t)?.groupValues?.get(1)
                    }
                    "title", "epigraph", "poem", "cite" -> if (!selfClosing) {
                        if (closing) { val k = containers.lastIndexOf(name); if (k >= 0) containers.subList(k, containers.size).clear() } else containers += name
                    }
                    "p", "v", "subtitle", "text-author", "td", "th" -> if (closing) {
                        pb?.takeIf { pbTag == name }?.let { b ->
                            val kind = when {
                                name == "subtitle" -> ParaKind.SUBTITLE
                                name == "text-author" -> ParaKind.AUTHOR
                                else -> when (containers.lastOrNull()) { "title" -> ParaKind.TITLE; "epigraph" -> ParaKind.EPIGRAPH; "poem" -> ParaKind.POEM; "cite" -> ParaKind.CITE; else -> ParaKind.TEXT }
                            }
                            emit(kind, b.sb.toString(), b.spans, b.notes); pb = null
                        }
                    } else if (!selfClosing && pb == null) { pb = ParaBuilder(); pbTag = name }
                    "emphasis", "em", "i", "strong", "b" -> pb?.let { b ->
                        if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, if (name in setOf("strong", "b")) Style.BOLD else Style.ITALIC, null)
                    }
                    "a" -> pb?.let { b ->
                        if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, null, hrefRe.find(t)?.groupValues?.get(1)?.takeIf { it.startsWith("#") }?.drop(1))
                    }
                    "image" -> if (pb == null && !notesMode && !closing) { refs += ImageRef(hrefRe.find(t)?.groupValues?.get(1) ?: "", altOf(t)); emit(ParaKind.IMAGE, "", emptyList(), emptyList()) }
                }
            }
            if (!notesMode) flush()
        }
    }
}
