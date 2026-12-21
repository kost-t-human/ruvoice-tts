package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.util.zip.ZipFile

/**
 * Fb3: zip, где части находят только по связям: `_rels/.rels` ведет к описанию, оно к тексту, текст к картинкам. Имена частей бывают
 * с процентами, кириллицей и в другом регистре, поэтому сравниваются в приведенном виде ([canon]), он же ключ картинки.
 */
internal class Fb3(private val file: File) : HtmlConverter {
    private val lazyZip = lazy(LazyThreadSafetyMode.NONE) { ZipFile(file) }
    private val names: Map<String, String> by lazy(LazyThreadSafetyMode.NONE) { HashMap<String, String>().also { m -> for (e in lazyZip.value.entries()) if (!e.isDirectory) canon(e.name).let { k -> if (k !in m) m[k] = e.name } } }
    private val shown = HashMap<String, Boolean>()
    private var damaged = false

    private class Rel(val id: String, val type: String, val to: String)
    private class Xml(val b: ByteArray, val n: Int, val dec: (Int, Int) -> String)

    override fun convert(): HtmlBook = try {
        val root = rels(""); val desc = root.firstOrNull { it.type == "book" }?.to?.takeIf { it in names }
        // Связи потеряны, а текст на обычном месте: читается он.
        val body = desc?.let(::rels)?.firstOrNull { it.type == "body" }?.to?.takeIf { it in names } ?: "fb3/body.xml".takeIf { it in names } ?: throw BookError(BookError.Reason.DAMAGED, "fb3")
        val (title, author, lang) = about(desc ?: "fb3/description.xml")
        val x = xml(body, PDB_TEXT_MAX) ?: throw BookError(BookError.Reason.DAMAGED, "fb3"); val w = Walker(x, body)
        val toc = w.run()
        if (w.out.chars == 0 && w.out.images == 0) throw BookError(if (damaged) BookError.Reason.DAMAGED else BookError.Reason.EMPTY, "fb3")
        HtmlBook(w.html, title, author, lang, cover(root, body), damaged, toc)
    } catch (e: IOException) { throw BookError(BookError.Reason.DAMAGED, "fb3", e) } catch (e: IllegalArgumentException) { throw BookError(BookError.Reason.DAMAGED, "fb3", e) }

    /** Связь с миниатюрой; у файлов без нее - картинка текста с именем cover. */
    private fun cover(root: List<Rel>, body: String) = root.firstOrNull { it.type == "thumbnail" }?.to?.takeIf(::picture)
        ?: rels(body).firstOrNull { it.type == "image" && it.to.substringAfterLast('/').startsWith("cover") }?.to?.takeIf(::picture)

    override fun image(key: String): ByteArray? = try { canon(key).takeIf(::picture)?.let { read(it, MAX_IMAGE + 1) }?.takeIf { it.n <= MAX_IMAGE }?.let { it.a.copyOf(it.n) } } catch (e: IOException) { null } catch (e: IllegalArgumentException) { null }
    override fun close() { if (lazyZip.isInitialized()) lazyZip.value.close() }

    // ---------- части ----------

    private fun canon(path: String): String {
        val s = path.replace('\\', '/')   // "+" в пути это плюс, а URLDecoder сделал бы из него пробел
        return Book.normalize(if ('%' in s) runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s) else s).lowercase()
    }

    /** Не больше [max] байт части; оборванная часть отдает начало. */
    private fun read(name: String, max: Int): Bytes? {
        val z = lazyZip.value; val e = names[name]?.let(z::getEntry) ?: return null
        val out = Bytes(); val buf = ByteArray(1 shl 16)
        try { z.getInputStream(e).use { i -> while (out.n < max) { val k = i.read(buf, 0, minOf(buf.size, max - out.n)); if (k < 0) break; out.put(buf, 0, k) } } } catch (e: IOException) { damaged = true }
        return out
    }

    private fun picture(name: String): Boolean = shown.getOrPut(name) { read(name, 16)?.let { MobiPart.isPicture(it.a.copyOf(it.n)) } ?: false }

    private fun xml(name: String, max: Int): Xml? {
        val r = read(name, max) ?: return null; if (r.n >= max) damaged = true
        if (r.n > 2 && (r.a.u16(0) == 0xFEFF || r.a.u16(0) == 0xFFFE)) return String(r.a, 0, r.n, Charsets.UTF_16).toByteArray().let { b -> Xml(b, b.size) { x, y -> String(b, x, y - x, Charsets.UTF_8) } }
        val cs = encRe.find(String(r.a, 0, minOf(r.n, 200), Charsets.ISO_8859_1))?.let { m -> runCatching { Charset.forName(m.groupValues[1]) }.getOrNull() }?.takeIf { it.name().startsWith("UTF-16").not() } ?: Charsets.UTF_8
        val b = r.a; return Xml(b, r.n) { x, y -> String(b, x, y - x, cs) }
    }

    /** Связи части [part] ("" - всего файла), пути от корня. */
    private fun rels(part: String): List<Rel> {
        val dir = part.substringBeforeLast('/', ""); val x = xml(canon("$dir/_rels/${part.substringAfterLast('/')}.rels"), 4 shl 20) ?: return emptyList(); val out = ArrayList<Rel>()
        MarkupScan(x.b, x.n, x.dec).run({ _, _, _ -> }) { _, e, t ->
            if (!t.close && t.name.substringAfter(':') == "relationship") { val to = HtmlOut.plain(t["target"] ?: ""); out += Rel(t["id"] ?: "", (t["type"] ?: "").substringAfterLast('/').lowercase(), canon(if (to.startsWith("/")) to else "$dir/$to")) }
            e
        }
        return out
    }

    /** Название, авторы, язык из описания. */
    private fun about(name: String): Triple<String, String, String> {
        val x = xml(name, 4 shl 20) ?: return Triple("", "", ""); val path = ArrayList<String>(); val got = HashMap<String, StringBuilder>()
        var title = ""; var lang = ""; val authors = ArrayList<String>(); var author = false
        MarkupScan(x.b, x.n, x.dec).run({ a, e, _ -> got.getOrPut(path.drop(1).joinToString("/")) { StringBuilder() }.append(x.dec(a, e)) }) { _, e, t ->
            val n = t.name.substringAfter(':')
            if (!t.close) {
                if (!t.empty) path += n
                if (n == "subject") { author = t["link"] == "author"; got.clear() }
            } else {
                fun v(k: String) = HtmlOut.label(got[k]?.toString() ?: "")
                when (path.drop(1).joinToString("/")) {
                    "title" -> title = v("title/main")
                    "lang" -> lang = v("lang").substringBefore('-').lowercase()
                    "fb3-relations/subject" -> if (author) { val s = "fb3-relations/subject"; v("$s/title/main").ifEmpty { listOf("first-name", "middle-name", "last-name").map { v("$s/$it") }.filter { it.isNotEmpty() }.joinToString(" ") }.takeIf { it.isNotEmpty() }?.let { authors += it } }
                }
                val i = path.lastIndexOf(n); if (i >= 0) while (path.size > i) path.removeAt(path.size - 1)
            }
            if (path.size > 100) x.n else e
        }
        return Triple(title, authors.joinToString(", "), lang)
    }

    // ---------- текст ----------

    private inner class Walker(private val x: Xml, private val part: String) {
        val out = HtmlOut(x.n); var html = ""; private set
        private val pics by lazy(LazyThreadSafetyMode.NONE) { rels(part).associate { it.id to it.to } }
        private val dir = part.substringBeforeLast('/', "")
        private val stack = ArrayList<String>(); private val refs = HashSet<String>(); private val ids = HashSet<String>(); private val noted = HashSet<String>(); private val bodies = LinkedHashSet<String>()
        private val toc = ArrayList<TocEntry>(); private val title = StringBuilder()
        private var depth = 0; private var titled = 0; private var notes = 0
        private var note = ""; private var empty = false   // открытая метка сноски без своего номера

        fun run(): String {
            // Куда ведут ссылки: лишние id в html не нужны, а ссылка в никуда остается просто текстом.
            MarkupScan(x.b, x.n, x.dec).run({ _, _, _ -> }) { _, e, t ->
                if (!t.close) { val n = t.name.substringAfter(':')
                    t["id"]?.let { ids += it; if (n == "notebody") bodies += it }
                    if (n == "note") t["href"]?.removePrefix("#")?.let { noted += it } else if (n == "a") t["href"]?.takeIf { it.startsWith("#") }?.let { refs += it.substring(1) } }
                e
            }
            try { walk() } catch (e: HtmlLimit) { damaged = true }
            html = out.finish()
            return HtmlOut.nav(toc.filter { it.id in out.placed })
        }

        private fun inside(n: String) = n in stack
        private fun cell() = stack.lastIndexOf("td").coerceAtLeast(stack.lastIndexOf("th")) > stack.lastIndexOf("table")
        /** Чей это заголовок: section, notes, notebody, fb3-body или блок внутри главы. */
        private fun owner() = stack.getOrElse(stack.lastIndexOf("title") - 1) { "" }

        private fun walk() {
            val scan = MarkupScan(x.b, x.n, x.dec)
            scan.run({ a, e, cdata -> x.dec(a, e).let { if (cdata) it.replace("&", "&amp;") else it }.let { s ->
                if (s.isNotBlank()) empty = false
                if (inside("title")) { if (!inside("note")) title.append(s); if (!heard()) return@run }
                out.text(s)
            } }) { a, e, t ->
                val n = t.name.substringAfter(':')
                if (!t.close && !t.empty && n in dropped) return@run scan.after(t.name, e).let { if (it > 0) it else e }
                // Номер сноски уже стоит в метке, а настоящий заголовок сноски это ее первый абзац.
                if (n == "title" && !t.close && !t.empty && inside("notebody")) scan.after(t.name, e).let { if (it > 0 && HtmlOut.label(x.dec(e, it)).length in 1..5) return@run it }
                if (t.close) { end(n); val i = stack.lastIndexOf(n); if (i >= 0) while (stack.size > i) { if (stack.removeAt(stack.size - 1) == "section") depth-- } }
                else { if (!t.empty && stack.size < 200) { stack += n; if (n == "section") depth++ }; begin(n, t); if (t.empty) end(n) }
                e
            }
        }

        /** Название раздела сносок не читается; но если на примечания никто не ссылается, это обычный текст с заголовком. */
        private fun heard() = owner() != "notes" || bodies.any { it !in noted }

        private fun begin(n: String, t: Tag) {
            t["id"]?.let { if (it in refs && n != "notebody") out.mark(it) }
            when (n) {
                "title" -> { title.setLength(0); if (heard() && owner().let { it == "section" || it == "notes" }) out.mark("s${++titled}") }
                "p", "subtitle" -> if (inside("title")) { title.append(' '); if (heard()) out.para(when (owner()) { "fb3-body" -> "h1"; "section" -> "h${minOf(depth + 1, 6)}"; "notes" -> "h2"; "notebody" -> "p"; else -> "h6" }) }
                    else if (!cell()) out.para(if (n == "p") "p" else "h6")
                "epigraph", "blockquote", "annotation" -> out.open("blockquote")
                "ul", "ol", "li", "table", "tr", "td", "th" -> out.open(n)
                "div", "poem", "stanza", "pre", "section", "subscription", "marker" -> out.open("div")
                "notebody" -> t["id"]?.let { if (it in noted) { out.mark(it); out.open("aside", " epub:type=\"footnote\"") } else out.open("div") }
                "br" -> { title.append(' '); out.br() }
                "strong", "em", "sup", "sub" -> out.inline(n)
                "a" -> out.inline("a", t["href"]?.takeIf { it.startsWith("#") && it.substring(1) in ids }?.let { " href=\"${it.replace("\"", "&quot;")}\"" } ?: return)
                "note" -> { notes++; empty = true; note = t["href"]?.removePrefix("#")?.takeIf { it in bodies } ?: ""
                    if (note.isNotEmpty()) out.inline("a", " epub:type=\"noteref\" href=\"#${note.replace("\"", "&quot;")}\"") }
                "img" -> img(t)
            }
        }

        private fun end(n: String) {
            when (n) {
                "title" -> if (heard() && owner().let { it == "section" || it == "notes" }) HtmlOut.label(title.toString()).let { if (it.isNotEmpty()) toc += TocEntry(it, "s$titled", maxOf(0, depth - 1)) }
                "p", "subtitle" -> if (cell() && !inside("title")) out.br() else out.endPara()
                "epigraph", "blockquote", "annotation" -> out.close("blockquote")
                "ul", "ol", "li", "table", "tr", "td", "th" -> out.close(n)
                "div", "poem", "stanza", "pre", "section", "subscription", "marker" -> out.close("div")
                "notebody" -> { out.close("aside"); out.endPara() }
                "strong", "em", "sup", "sub" -> out.endInline(n)
                "a" -> out.endInline("a")
                "note" -> { if (empty && note.isNotEmpty()) out.text("$notes"); empty = false; if (note.isNotEmpty()) out.endInline("a") }
            }
        }

        private fun img(t: Tag) {
            if (inside("title") && !heard()) return
            val src = HtmlOut.plain(t["src"] ?: ""); val path = pics[src] ?: canon(if (src.startsWith("/")) src else "$dir/$src").takeIf { it in names } ?: canon(src)
            // Значок у врезки без описания это украшение.
            val alt = t["alt"] ?: if (inside("marker")) "" else null
            if (picture(path)) out.img(path.map { if (it in "%+&\"'<>#") "%%%02X".format(it.code) else it.toString() }.joinToString(""), alt)
            else if (path in names || !alt.isNullOrBlank()) out.img("", alt)
        }
    }

    private companion object {
        const val MAX_IMAGE = 64 shl 20
        val encRe = Regex("encoding\\s*=\\s*[\"']([\\w.:-]+)")
        val dropped = setOf("fb3-relations", "fb3-classification")
    }
}
