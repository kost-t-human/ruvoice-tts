package ru.kost.ruvoice.book

import org.xml.sax.Attributes
import java.io.File

/**
 * OpenDocument Text (odt, ott). Читается текст, заголовки по уровню структуры, номера списков и глав, таблицы, надписи, сноски и
 * картинки на своих местах. Не читаются удаленное в правках, примечания, колонтитулы (они в styles.xml), скрытый текст и разделы.
 * ponytail: формулы и диаграммы - только картинка, которую положил редактор; плоский fodt не поддержан.
 */
internal class Odt(file: File) : HtmlConverter {
    private class St(val parent: String?) {
        var outline: Int? = null; var bold: Boolean? = null; var italic: Boolean? = null; var hidden: Boolean? = null; var vert: Int? = null
    }
    private val zip = OfficeZip(file); private val budget = Budget(); private val out = HtmlWriter(budget)
    private val styles = HashMap<String, St>()              // "семейство имя": имена стилей текста и таблиц совпадают
    private val lists = HashMap<String, HashMap<Int, ListLevel>>()

    override fun image(key: String, limit: Int): ByteArray? = zip.image(key, limit)
    override fun close() = zip.close()

    override fun convert(): HtmlBook {
        // Просто поиск слова: OpenOffice 2 ставил сюда DOCTYPE, а разбор xml его не принимает.
        val head = ByteArray(1 shl 20); var got = 0
        zip.open("META-INF/manifest.xml")?.use { i -> while (got < head.size) { val k = i.read(head, got, head.size - got); if (k < 0) break; got += k } }
        if ("encryption-data" in String(head, 0, got, Charsets.ISO_8859_1)) throw BookError(BookError.Reason.PASSWORD, "odt")
        val ok = (walk("styles.xml", Content()) != false) and (walk("content.xml", Content()) == true)
        val (title, author, lang) = about()
        return out.finish(title, author, lang, zip.damaged || !ok)
    }

    fun names(): Pair<String, String> = zip.brief(::about)
    /** Название, автор, язык. */
    private fun about(): Triple<String, String, String> {
        var title = ""; var author = ""; var first = ""; var lang = ""
        walk("meta.xml", object : XmlWalker() {
            val sb = StringBuilder()
            override fun open(uri: String, name: String, a: Attributes): Boolean { sb.setLength(0); return true }
            override fun text(s: String) { if (sb.length < 1000) sb.append(s) }
            override fun close(uri: String, name: String) { when (name) { "title" -> title = "$sb"; "initial-creator" -> first = "$sb"; "creator" -> author = "$sb"; "language" -> lang = "$sb" } }
        })
        return Triple(title, first.ifBlank { author }, lang)
    }

    private fun walk(part: String, w: XmlWalker): Boolean? = zip.open(part)?.let(w::parse)

    private inline fun <T : Any> find(family: String, name: String?, f: (String, St) -> T?): T? {
        var k = name; var guard = 0
        while (k != null && guard++ < 30) { val s = styles["$family $k"] ?: return null; f(k, s)?.let { return it }; k = s.parent }
        return null
    }

    /** plain - заголовок без номера, restart - с него счет начинается заново. */
    private class Pa(val style: String?, val level: Int, val plain: Boolean, val restart: Boolean, val start: Int?) { var hidden = false }
    /** depth - сколько абзацев было открыто снаружи: абзацы надписей и сносок внутри пункта номера не получают. */
    private class Lst(val style: String?, val counter: ListCounter, val depth: Int) { var item = false; var start: Int? = null }
    private class Frame { val images = ArrayList<String>(); var title = ""; var desc = ""; var math: String? = null }

    /** content.xml и styles.xml: в обоих нужны стили, текст только из office:text. */
    private inner class Content : XmlWalker() {
        private var st: St? = null; private var family = ""; private var listStyle: HashMap<Int, ListLevel>? = null
        private var body = false
        private val paras = ArrayList<Pa>()
        private val spans = ArrayList<String?>(); private val frames = ArrayList<Frame>(); private val open = ArrayList<Lst>()
        private val outline = ListCounter(); private val byId = HashMap<String, ListCounter>(); private val byStyle = HashMap<String, ListCounter>()
        private var desc: StringBuilder? = null; private var notes = 0
        private val skipped = setOf("master-styles", "tracked-changes", "annotation", "annotation-end", "ruby-text", "note-citation", "hidden-text", "forms", "event-listeners",
            "binary-data", "sequence-decls", "variable-decls", "user-field-decls", "dde-connection-decls", "covered-table-cell", "change-info", "script", "scripts")

        override fun open(uri: String, name: String, a: Attributes): Boolean {
            if (name in skipped || name.endsWith("-source")) return false
            if (!body) { if (name == "text") body = uri.endsWith(":office:1.0") else styleTag(name, a); return true }
            when (name) {
                "p", "h" -> if (uri.endsWith(":text:1.0")) {
                    val s = a.v("style-name"); out.startPara()
                    // у документа, сохраненного из html, уровня в стиле нет, есть только имя
                    fun named(n: String) = if (n == "Title") 1 else headRe.matchEntire(n)?.groupValues?.get(1)?.toInt()
                    paras += Pa(s, if (name == "h") a.v("outline-level")?.toIntOrNull() ?: 1 else find("paragraph", s) { n, x -> x.outline ?: named(n) } ?: 0,
                        a.v("is-list-header") == "true", a.v("restart-numbering") == "true", a.v("start-value")?.toIntOrNull())
                }
                "hidden-paragraph" -> if (a.v("is-hidden") == "true") paras.lastOrNull()?.hidden = true
                "span", "a" -> spans += if (name == "span") a.v("style-name") else null
                "s" -> say(" ")
                "tab" -> say(" ")
                "line-break" -> if (!hidden()) out.br()
                "section" -> if (a.v("display").let { it == "none" || it == "condition" && a.v("is-hidden") == "true" }) return false
                "table" -> if (uri.endsWith(":table:1.0")) out.tableStart()
                "table-row" -> out.rowStart()
                "table-cell" -> out.cellStart()
                "note" -> { val k = "n${notes++}"; if (hidden()) return false; out.noteRef(k, a.v("note-class") == "endnote"); out.noteStart(k) }
                "list" -> {
                    val s = a.v("style-name") ?: open.lastOrNull()?.style
                    // Вложенный список ведет номера вместе с внешним, продолжение - вместе с тем, на который указывает.
                    val c = (if (open.isNotEmpty()) open.last().counter else a.v("continue-list")?.let(byId::get) ?: if (a.v("continue-numbering") == "true") s?.let(byStyle::get) else null) ?: ListCounter()
                    a.v("id")?.let { budget.mem(80 + it.length); byId[it] = c }; if (s != null) byStyle[s] = c
                    open += Lst(s, c, paras.size)
                }
                "list-item" -> open.lastOrNull()?.let { it.item = true; it.start = a.v("start-value")?.toIntOrNull() }
                "frame" -> frames += Frame()
                "object" -> frames.lastOrNull()?.let { f -> a.v("href")?.removePrefix("./")?.trimEnd('/')?.takeIf { it.isNotEmpty() && "://" !in it }?.let { h ->
                    val r = MathMl.Reader(); walk("$h/content.xml", r); if (r.found) f.math = r.line() } }
                "image" -> frames.lastOrNull()?.let { f -> val href = a.v("href") ?: ""; budget.mem(30 + href.length); f.images += if ("://" in href) "" else href.removePrefix("./") }
                "title", "desc" -> if (uri.contains(":svg-")) { if (frames.isEmpty()) return false; desc = StringBuilder() }
            }
            return true
        }

        private fun styleTag(name: String, a: Attributes) {
            when (name) {
                "style", "list-style", "list-level-style-number", "outline-level-style", "list-level-style-bullet", "list-level-style-image" -> budget.mem(60 + (a.v("name")?.length ?: 0) + (a.v("parent-style-name")?.length ?: 0))
            }
            when (name) {
                "style", "default-style" -> {
                    family = a.v("family") ?: ""
                    st = St(a.v("parent-style-name")).also { it.outline = a.v("default-outline-level")?.toIntOrNull(); if (name == "style") styles["$family ${a.v("name")}"] = it }
                }
                "text-properties" -> st?.let { s ->
                    a.v("font-weight")?.let { s.bold = it == "bold" || (it.toIntOrNull() ?: 0) >= 600 }
                    a.v("font-style")?.let { s.italic = it != "normal" }
                    a.v("display")?.let { s.hidden = it == "none" }
                    a.v("text-position")?.let { s.vert = if (it.startsWith("sub") || it.startsWith("-")) HtmlWriter.SUB else if (it.startsWith("super") || (it.substringBefore('%').toIntOrNull() ?: 0) > 0) HtmlWriter.SUP else 0 }
                }
                "list-style" -> listStyle = HashMap<Int, ListLevel>().also { lists[a.v("name") ?: ""] = it }
                "outline-style" -> listStyle = HashMap<Int, ListLevel>().also { lists[OUTLINE] = it }
                "list-level-style-number", "outline-level-style", "list-level-style-bullet", "list-level-style-image" -> {
                    val l = a.v("level")?.toIntOrNull() ?: 1; val f = a.v("num-format") ?: ""
                    val fmt = if (name.endsWith("bullet") || name.endsWith("image")) "bullet" else when {
                        f.isEmpty() -> "none"
                        f == "a" -> "lowerLetter"; f == "A" -> "upperLetter"; f == "i" -> "lowerRoman"; f == "I" -> "upperRoman"
                        f[0] in "аa" && f.length > 1 -> "russianLower"; f[0] in "АA" && f.length > 1 -> "russianUpper"
                        else -> "decimal"
                    }
                    val shown = a.v("display-levels")?.toIntOrNull()?.coerceIn(1, 9) ?: 1
                    val text = a.v("num-list-format")?.replace(Regex("%(\\d)%"), "%$1")
                        ?: ((a.v("num-prefix") ?: "") + (maxOf(1, l - shown + 1)..l).joinToString(".") { "%$it" } + (a.v("num-suffix") ?: ""))
                    listStyle?.put(l - 1, ListLevel(a.v("start-value")?.toIntOrNull() ?: 1, fmt, if (fmt == "none") "" else text))
                }
            }
        }

        override fun close(uri: String, name: String) {
            if (!body) return
            when (name) {
                "text" -> if (uri.endsWith(":office:1.0")) body = false
                "p", "h" -> if (uri.endsWith(":text:1.0") && paras.isNotEmpty()) {
                    val p = paras.removeAt(paras.size - 1)
                    if (p.hidden) { out.dropPara(); return }
                    var label = ""; val l = open.lastOrNull()?.takeIf { it.depth == paras.size }; val item = l?.item == true
                    if (item) {
                        l!!.item = false; val n = open.size - 1
                        l.start?.let { l.counter.restart(n, it) }
                        val levels = lists[l.style ?: ""]
                        label = l.counter.next(n) { levels?.get(it) }
                    } else if (name == "h" && l == null && !p.plain) {
                        val levels = lists[OUTLINE]; val n = p.level - 1
                        if (p.restart || p.start != null) outline.restart(n, p.start ?: levels?.get(n)?.start ?: 1)
                        label = outline.next(n) { levels?.get(it) }
                    }
                    out.endPara(p.level, label, item)
                }
                "span", "a" -> spans.removeLastOrNull()
                "table" -> if (uri.endsWith(":table:1.0")) out.tableEnd()
                "table-row" -> out.rowEnd()
                "table-cell" -> out.cellEnd()
                "note" -> out.noteEnd()
                "list" -> open.removeLastOrNull()
                "title" -> { desc?.let { frames.lastOrNull()?.title = "$it" }; desc = null }
                "desc" -> { desc?.let { frames.lastOrNull()?.desc = "$it" }; desc = null }
                // Описание стоит после картинки, поэтому она выводится на закрытии рамки. Вторая картинка рамки - та же в другом формате.
                "frame" -> frames.removeLastOrNull()?.let { fr ->
                    val m = fr.math; if (m != null) say(m)   // картинка рядом - снимок той же формулы
                    else if (fr.images.isNotEmpty() && !hidden()) out.img(srcKey(fr.images.firstOrNull { RASTER.containsMatchIn(it) } ?: fr.images[0]), fr.desc.ifBlank { fr.title }.ifBlank { null })
                }
            }
        }

        private fun hidden(): Boolean {
            budget.work(1 + spans.size)
            return spans.any { s -> find("text", s) { _, x -> x.hidden } == true } || find("paragraph", paras.lastOrNull()?.style) { _, x -> x.hidden } == true
        }

        private fun say(s: String) {
            if (paras.isEmpty() || hidden()) return
            var f = 0
            fun <T : Any> get(g: (St) -> T?): T? = spans.asReversed().firstNotNullOfOrNull { n -> find("text", n) { _, x -> g(x) } } ?: find("paragraph", paras.last().style) { _, x -> g(x) }
            if (paras.last().level == 0) { if (get { it.bold } == true) f = f or HtmlWriter.BOLD; if (get { it.italic } == true) f = f or HtmlWriter.ITALIC }
            out.text(s, f or (get { it.vert } ?: 0))
        }

        override fun text(s: String) {
            val d = desc
            if (d != null) { if (d.length < 8000) d.append(cut(s, 8000)) } else if (body) say(s)
        }
    }
    private companion object {
        const val OUTLINE = "\u0000outline"
        val headRe = Regex("Heading_20_([1-6])")
        val RASTER = Regex("\\.(png|jpe?g|gif|bmp|webp)$", RegexOption.IGNORE_CASE)
    }
}
