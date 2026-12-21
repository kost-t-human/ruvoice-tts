package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book

object BookParser {
    const val MAX_PARA = 2000
    const val MAX_CHAPTER = 60_000

    fun parse(bytes: ByteArray, fileName: String): BookDoc {
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        // ponytail: epub разбирается в следующей задаче плана; пока zip читается только как fb2.zip
        val data = if (isZip) Book.zipEntries(bytes).entries.firstOrNull { it.key.lowercase().endsWith(".fb2") }?.value
            ?: throw IllegalArgumentException("В архиве нет fb2") else bytes
        val s = Book.decode(data)
        return if ("<FictionBook" in s.take(2000) || fileName.lowercase().endsWith(".fb2")) fb2(s) else txt(s, fileName)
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

    // ---------- fb2 ----------

    private val tokRe = Regex("<[^>]+>|[^<]+")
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
            val w = Fb2Walker(tokRe.findAll(m.groupValues[2]).map { it.value }.toList(), named)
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
