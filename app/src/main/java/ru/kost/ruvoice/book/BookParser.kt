package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book

object BookParser {
    const val MAX_PARA = 2000
    const val MAX_CHAPTER = 60_000

    fun parse(bytes: ByteArray, fileName: String): BookDoc {
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (isZip) {
            val files = Book.zipEntries(bytes)
            if (files.keys.any { it.lowercase().endsWith(".opf") }) return epub(files)
            val fb = files.entries.firstOrNull { it.key.lowercase().endsWith(".fb2") }?.value ?: throw IllegalArgumentException("В архиве нет ни epub, ни fb2")
            return fb2(Book.decode(fb))
        }
        val s = Book.decode(bytes)
        return if ("<FictionBook" in s.take(2000)) fb2(s) else txt(s, fileName)
    }

    private fun txt(s: String, fileName: String): BookDoc {
        val paras = s.lines().map { it.trim() }.filter { it.isNotEmpty() }.flatMap { splitPara(ParaKind.TEXT, it, emptyList(), emptyList()) }
        return assemble(fileName.substringAfterLast('/').substringBeforeLast('.'), "", "ru", listOf(Chapter("", paras)), emptyMap(), null)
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
            if (b >= text.length) break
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

    private fun assemble(title: String, author: String, lang: String, chapters: List<Chapter>, notes: Map<String, List<Para>>, cover: ByteArray?): BookDoc {
        var off = 0
        val chs = chapters.flatMap(::splitChapter).map { c -> Chapter(c.title, c.paras.map { p -> p.copy(start = off).also { off += p.text.length + 1 } }) }
        return BookDoc(title, author, lang, chs, notes, cover)
    }

    // ---------- epub ----------

    private val htmlExt = setOf("xhtml", "html", "htm")
    private val junkRe = Regex("<(head|style|script)\\b[\\s\\S]*?</\\1>|<!--[\\s\\S]*?-->", RegexOption.IGNORE_CASE)
    private val noteTypeRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*(footnote|endnote|rearnote)", RegexOption.IGNORE_CASE)
    private val norefRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*noteref", RegexOption.IGNORE_CASE)
    private val idRe = Regex("\\bid\\s*=\\s*[\"']([^\"']*)")

    private fun epub(files: Map<String, ByteArray>): BookDoc {
        val opf = Book.decode(files.entries.first { it.key.lowercase().endsWith(".opf") }.value)
        val order = (Book.spine(files) ?: files.keys.toList()).distinct()
        val chapters = ArrayList<Chapter>(); val notes = LinkedHashMap<String, List<Para>>()
        for (name in order) {
            if (name.lowercase().substringAfterLast('.') !in htmlExt) continue
            val html = junkRe.replace(Book.decode(files[name] ?: continue), "")
            val w = EpubWalker(tokenize(html, Regex("<body\\b[^>]*>").find(html)?.range?.last?.plus(1) ?: 0))
            w.run()
            notes.putAll(w.notes)
            if (w.paras.isNotEmpty()) chapters += Chapter(w.title ?: "", w.paras)
        }
        fun dc(n: String) = tag(opf, "dc:$n")?.let(::plain) ?: ""
        return assemble(dc("title"), dc("creator"), dc("language").substringBefore('-').ifEmpty { "ru" }, chapters, notes, null)
    }

    private class EpubWalker(private val tokens: List<String>) {
        val paras = ArrayList<Para>()
        val notes = LinkedHashMap<String, MutableList<Para>>()
        var title: String? = null
        private var pb: ParaBuilder? = null; private var kind = ParaKind.TEXT; private var lvl = 0
        private var quote = 0; private var noteId: String? = null
        private val asides = ArrayList<Boolean>()

        private fun start(k: ParaKind, level: Int = 0): ParaBuilder { flush(); kind = k; lvl = level; return ParaBuilder().also { pb = it } }

        private fun flush() {
            val b = pb ?: return; pb = null
            val text = b.sb.toString(); if (text.isEmpty()) return
            val id = noteId
            if (id != null) { notes.getOrPut(id) { ArrayList() } += splitPara(ParaKind.TEXT, text, b.spans, b.notes); return }
            if (kind == ParaKind.TITLE && title == null && lvl in 1..3) title = text
            paras += splitPara(kind, text, b.spans.sortedBy { it.start }, b.notes)
        }

        fun run() {
            for (t in tokens) {
                if (!t.startsWith("<")) {
                    if (pb == null && t.isBlank()) continue
                    (pb ?: start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)).text(Book.entityRe.replace(t) { Book.entity(it.groupValues[1]) ?: it.value })
                    continue
                }
                val name = nameRe.find(t)?.groupValues?.get(1)?.lowercase() ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                when (name) {
                    "p", "div", "li", "dt", "dd", "tr" -> if (closing) flush() else if (!selfClosing) start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                    "h1", "h2", "h3", "h4", "h5", "h6" -> if (closing) flush() else start(ParaKind.TITLE, name[1] - '0')
                    "blockquote" -> { flush(); if (closing) quote = maxOf(0, quote - 1) else quote++ }
                    "br" -> pb?.text(" ")
                    "aside" -> {
                        flush()
                        if (closing) { if (asides.isNotEmpty() && asides.removeAt(asides.size - 1)) noteId = null }
                        else if (!selfClosing) {
                            val note = noteId == null && noteTypeRe.containsMatchIn(t)
                            val id = idRe.find(t)?.groupValues?.get(1)
                            if (note && id != null) noteId = id
                            asides += note && id != null
                        }
                    }
                    "img" -> { flush(); if (noteId == null) paras += Para(ParaKind.IMAGE, "", emptyList(), emptyList(), 0) }
                    "em", "i", "strong", "b" -> {
                        val b = pb ?: if (closing) null else start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                        if (b != null) { if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, if (name == "strong" || name == "b") Style.BOLD else Style.ITALIC, null) }
                    }
                    "a" -> {
                        val b = pb ?: if (closing) null else start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)
                        if (b != null) {
                            if (closing) b.close(name)
                            else if (!selfClosing) b.open += Open(name, null, hrefRe.find(t)?.groupValues?.get(1)?.takeIf { norefRe.containsMatchIn(t) && '#' in it }?.substringAfter('#'))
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
            val j = if (s[i] == '<') s.indexOf('>', i).let { if (it < 0) s.length else it + 1 } else s.indexOf('<', i).let { if (it < 0) s.length else it }
            out += s.substring(i, j); i = j
        }
        return out
    }
    private val nameRe = Regex("^</?([\\w:.-]+)")
    private val hrefRe = Regex("href\\s*=\\s*[\"']([^\"']*)[\"']")
    private val bodyRe = Regex("<body\\b([^>]*)>([\\s\\S]*?)</body>")

    private fun plain(s: String) = Book.entityRe.replace(s.replace(Regex("<[^>]+>"), "")) { Book.entity(it.groupValues[1]) ?: it.value }.trim()
    private fun tag(s: String, name: String) = Regex("<$name\\b[^>]*>([\\s\\S]*?)</$name>").find(s)?.groupValues?.get(1)

    private fun fb2(s: String): BookDoc {
        val info = tag(s, "title-info") ?: ""
        val author = tag(info, "author")?.let { a -> listOf("first-name", "middle-name", "last-name").mapNotNull { tag(a, it)?.let(::plain) }.filter { it.isNotEmpty() }.joinToString(" ") } ?: ""
        val lang = tag(info, "lang")?.let(::plain)?.takeIf { it.isNotEmpty() } ?: "ru"
        val coverId = tag(info, "coverpage")?.let { hrefRe.find(it)?.groupValues?.get(1)?.removePrefix("#") }
        val cover = coverId?.let { id -> Regex("<binary\\b[^>]*\\bid=[\"']${Regex.escape(id)}[\"'][^>]*>([\\s\\S]*?)</binary>").find(s)?.groupValues?.get(1) }
            ?.let { base64(it) }
        var chapters: List<Chapter> = emptyList()
        val notes = LinkedHashMap<String, List<Para>>()
        var main = false
        for (m in bodyRe.findAll(s)) {
            val named = Regex("\\bname\\s*=").containsMatchIn(m.groupValues[1])
            if (!named && main) continue
            val w = Fb2Walker(tokenize(m.groupValues[2]), named)
            w.run()
            if (named) notes.putAll(w.notes) else { main = true; chapters = w.chapters }
        }
        return assemble(tag(info, "book-title")?.let(::plain) ?: "", author, lang, chapters, notes, cover)
    }

    private fun base64(s: String): ByteArray? {
        val tbl = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = java.io.ByteArrayOutputStream(); var acc = 0; var bits = 0
        for (c in s) {
            val v = tbl.indexOf(c); if (v < 0) continue
            acc = (acc shl 6) or v; bits += 6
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
        val chapters = ArrayList<Chapter>()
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
                if (!t.startsWith("<")) { pb?.text(Book.entityRe.replace(t) { Book.entity(it.groupValues[1]) ?: it.value }); continue }
                val name = nameRe.find(t)?.groupValues?.get(1) ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                when (name) {
                    "section" -> if (closing) { if (sections.isNotEmpty()) sections.removeAt(sections.size - 1) } else {
                        if (!notesMode && (sections.isEmpty() || nextIsTitle(i))) { flush() }
                        if (!selfClosing) sections += Regex("\\bid\\s*=\\s*[\"']([^\"']*)").find(t)?.groupValues?.get(1)
                    }
                    "title", "epigraph", "poem", "cite" -> if (!selfClosing) {
                        if (closing) { val k = containers.lastIndexOf(name); if (k >= 0) containers.subList(k, containers.size).clear() } else containers += name
                    }
                    "p", "v", "subtitle", "text-author" -> if (closing) {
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
                    "image" -> if (pb == null && !notesMode && !closing) emit(ParaKind.IMAGE, "", emptyList(), emptyList())
                }
            }
            if (!notesMode) flush()
        }
    }
}
