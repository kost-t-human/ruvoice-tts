package ru.kost.ruvoice.book

import org.xml.sax.Attributes
import ru.kost.ruvoice.Book
import java.io.File

/**
 * Word 2007 и новее (docx, docm, dotx). Читается текст, заголовки по стилям и уровню структуры, номера списков, таблицы, надписи,
 * сноски и картинки на своих местах. Не читаются удаленное и перемещенное в правках, коды полей, примечания, колонтитулы, скрытый текст.
 * ponytail: символы шрифтов Symbol и Wingdings (w:sym), вставленные файлы (altChunk) и диаграммы без картинки пропадают; добавить, если пожалуются.
 */
internal class Docx(private val file: File) : HtmlConverter {
    private class Rel(val type: String, val path: String)
    private class St {
        var name = ""; var base: String? = null; var outline: Int? = null; var numId: String? = null; var ilvl: Int? = null
        var bold: Boolean? = null; var italic: Boolean? = null; var hidden: Boolean? = null
    }
    private companion object { const val MANY = 70_000 }   // связей части, больше - порча или вредный файл
    private class Abstract { val levels = HashMap<Int, ListLevel>(); val byStyle = HashMap<String, Int>(); var link: String? = null }
    private class Num(val abstract: String) { val levels = HashMap<Int, ListLevel>(); val starts = HashMap<Int, Int>() }

    private val zip = OfficeZip(file)
    private var ok = true
    private val budget = Budget(); private val out = HtmlWriter(budget)
    private val paraStyles = HashMap<String, St>(); private val charStyles = HashMap<String, St>()
    private val abstracts = HashMap<String, Abstract>(); private val styleLinks = HashMap<String, String>()
    private val nums = HashMap<String, Num>(); private val counters = HashMap<String, ListCounter>()

    override fun image(key: String, limit: Int): ByteArray? = zip.image(key, limit)
    override fun close() = zip.close()

    override fun convert(): HtmlBook {
        // Под паролем Word пишет не zip, а контейнер CFB с одним зашифрованным потоком.
        if (Cfb.isCfb(file)) throw BookError(if (Cfb(file).use { it.has("EncryptedPackage") }) BookError.Reason.PASSWORD else BookError.Reason.UNSUPPORTED, "docx")
        val top = rels("")
        val main = top.values.firstOrNull { it.type == "officeDocument" }?.path ?: "word/document.xml"
        val rels = rels(main); val dir = main.substringBeforeLast('/', "")
        fun part(type: String) = rels.values.firstOrNull { it.type == type }?.path ?: "$dir/$type.xml"
        // Сломанная вспомогательная часть книгу не отменяет: теряется только ее остаток.
        walk(part("styles"), Styles()).let { if (it == false) ok = false }; walk(part("numbering"), Numbering()).let { if (it == false) ok = false }
        for (type in listOf("footnotes", "endnotes")) part(type).let { if (walk(it, Body(rels(it))) == false) ok = false; out.closeAll() }
        if (walk(main, Body(rels)) != true) ok = false
        val (title, author, lang) = about(top)
        return out.finish(title, author, lang, zip.damaged || !ok)
    }

    fun names(): Pair<String, String> = zip.brief { about(rels("")) }
    /** Название, автор, язык. */
    private fun about(top: Map<String, Rel>): Triple<String, String, String> {
        var title = ""; var author = ""; var lang = ""
        walk(top.values.firstOrNull { it.type == "core-properties" }?.path ?: "docProps/core.xml", object : XmlWalker() {
            val sb = StringBuilder()
            override fun open(uri: String, name: String, a: Attributes): Boolean { sb.setLength(0); return true }
            override fun text(s: String) { if (sb.length < 1000) sb.append(s) }
            override fun close(uri: String, name: String) { when (name) { "title" -> title = "$sb"; "creator" -> author = "$sb"; "language" -> lang = "$sb" } }
        })
        return Triple(title, author, lang)
    }

    /** null - такой части нет, false - оборвана. */
    private fun walk(part: String, w: XmlWalker): Boolean? = zip.open(part)?.let(w::parse)

    /** Связи части по Id: тип (последнее слово адреса) и путь в архиве, "" - картинка снаружи документа. */
    private fun rels(part: String): Map<String, Rel> {
        val dir = part.substringBeforeLast('/', ""); val m = LinkedHashMap<String, Rel>()
        walk("$dir/_rels/${part.substringAfterLast('/')}.rels", object : XmlWalker() {
            override fun open(uri: String, name: String, a: Attributes): Boolean {
                val id = a.v("Id"); val t = a.v("Target")
                if (m.size >= MANY) return true
                if (id != null && t != null) budget.mem(80 + id.length + t.length)
                if (id != null && t != null) m[id] = Rel(a.v("Type")?.substringAfterLast('/') ?: "",
                    if (a.v("TargetMode") == "External") "" else Book.normalize(if (t.startsWith("/")) t else "$dir/$t"))
                return true
            }
        })
        return m
    }

    private fun on(a: Attributes) = a.v("val")?.let { it != "0" && it != "false" && it != "off" && it != "none" } ?: true

    // ---------- стили и списки ----------

    private inner class Styles : XmlWalker() {
        var st = St(); var id = ""; var type = ""
        val changes = setOf("pPrChange", "rPrChange", "tblStylePr", "docDefaults", "latentStyles", "tblPr", "tcPr", "trPr")
        override fun open(uri: String, name: String, a: Attributes): Boolean {
            if (name in changes) return false
            when (name) {
                "name", "basedOn", "numId" -> budget.mem(a.v("val")?.length ?: 0)
                "style" -> budget.mem(100 + (a.v("styleId")?.length ?: 0))
            }
            when (name) {
                "style" -> { id = a.v("styleId") ?: ""; type = a.v("type") ?: "paragraph"; st = St() }
                "name" -> st.name = a.v("val")?.lowercase()?.substringBefore(',') ?: ""
                "basedOn" -> st.base = a.v("val")
                "outlineLvl" -> st.outline = a.v("val")?.toIntOrNull()
                "numId" -> st.numId = a.v("val")
                "ilvl" -> st.ilvl = a.v("val")?.toIntOrNull()
                "b" -> st.bold = on(a)
                "i" -> st.italic = on(a)
                "vanish" -> st.hidden = on(a)
            }
            return true
        }
        override fun close(uri: String, name: String) {
            if (name == "style") { if (type == "paragraph") paraStyles[id] = st else if (type == "character") charStyles[id] = st }
        }
    }

    private inline fun <T : Any> find(styles: Map<String, St>, id: String?, f: (String, St) -> T?): T? {
        var k = id; var guard = 0
        while (k != null && guard++ < 30) { val s = styles[k] ?: return null; f(k, s)?.let { return it }; k = s.base }
        return null
    }

    /** Имя встроенного стиля в файле всегда английское ("heading 1"), переводится только его id. */
    private val headRe = Regex("(?:heading|заголовок) ?([1-9])")
    /** 0 - обычный текст. */
    private fun level(style: String?, direct: Int?): Int {
        fun lv(o: Int) = if (o in 0..8) o + 1 else 0
        fun byName(n: String) = if (n == "title" || n == "название") 1 else headRe.matchEntire(n)?.let { it.groupValues[1].toInt() }
        if (direct != null) return lv(direct)
        return find(paraStyles, style) { _, s -> s.outline?.let(::lv) ?: byName(s.name) } ?: style?.takeIf { it !in paraStyles }?.let { byName(it.lowercase()) } ?: 0
    }

    private inner class Numbering : XmlWalker() {
        var abs: Abstract? = null; var absId = ""; var num: Num? = null; var over = 0
        var lvl = -1; var start = 1; var fmt = "decimal"; var text = ""; var legal = false; var after: Int? = null
        override fun open(uri: String, name: String, a: Attributes): Boolean {
            val v = a.v("val")
            when (name) {
                "abstractNum", "num", "lvl" -> budget.mem(60 + (a.v("abstractNumId") ?: a.v("numId") ?: "").length)
                "styleLink", "numStyleLink", "abstractNumId", "pStyle", "startOverride" -> budget.mem(20 + (v?.length ?: 0))
            }
            when (name) {
                "abstractNum" -> { absId = a.v("abstractNumId") ?: ""; abs = Abstract().also { abstracts[absId] = it }; num = null }
                "styleLink" -> if (v != null) styleLinks[v] = absId
                "numStyleLink" -> abs?.link = v
                "num" -> { absId = a.v("numId") ?: ""; abs = null }
                "abstractNumId" -> if (v != null) num = Num(v).also { nums[absId] = it }
                "lvlOverride" -> over = a.v("ilvl")?.toIntOrNull() ?: 0
                "startOverride" -> v?.toIntOrNull()?.let { num?.starts?.put(over, it) }
                "lvl" -> { lvl = a.v("ilvl")?.toIntOrNull() ?: 0; start = 0; fmt = "decimal"; text = ""; legal = false; after = null }
                "start" -> start = v?.toIntOrNull() ?: 1
                "numFmt" -> fmt = v ?: "decimal"
                "lvlText" -> text = v ?: ""
                "lvlRestart" -> after = v?.toIntOrNull()
                "isLgl" -> legal = on(a)
                "pStyle" -> if (v != null) abs?.byStyle?.put(v, lvl)
                "pPr", "rPr" -> return false
            }
            return true
        }
        override fun close(uri: String, name: String) { if (name == "lvl") (num?.levels ?: abs?.levels)?.put(lvl, ListLevel(start, fmt, text, legal, after)) }
    }

    /** Номер пункта ("2.1.") и есть ли список вообще. */
    private fun label(style: String?, numId: String?, ilvl: Int?): Pair<String, Boolean> {
        val id = numId ?: find(paraStyles, style) { _, s -> s.numId } ?: return "" to false
        val n = nums[id] ?: return "" to false
        var absId = n.abstract; var abs = abstracts[absId] ?: return "" to false
        abs.link?.let { l -> styleLinks[l]?.let { k -> abstracts[k]?.let { absId = k; abs = it } } }
        val l = ilvl ?: (if (numId == null) find(paraStyles, style) { k, s -> abs.byStyle[k] ?: s.ilvl } else null) ?: 0
        val c = counters.getOrPut(absId) { ListCounter() }
        n.starts.remove(l)?.let { c.restart(l, it) }   // свое начало действует при первом пункте этого уровня
        return c.next(l) { n.levels[it] ?: abs.levels[it] } to true
    }

    // ---------- текст ----------

    private class Pa { var style: String? = null; var outline: Int? = null; var numId: String? = null; var ilvl: Int? = null; var join = false }
    private class Run { var style: String? = null; var bold: Boolean? = null; var italic: Boolean? = null; var hidden: Boolean? = null; var vert = 0 }
    private class Pic { var alt: String? = null; var own: String? = null; var hidden = false; var count = 0; var chart = false }

    /** Тело документа и файлы сносок. */
    private inner class Body(private val rels: Map<String, Rel>) : XmlWalker() {
        private val paras = ArrayList<Pa>(); private val runs = ArrayList<Run>(); private val pics = ArrayList<Pic>()
        private val fields = Fields(budget)
        private var inPPr = false; private var inText = false; private var ownMark = false; private var math: MathMl? = null
        private val skipped = setOf("del", "moveFrom", "instrText", "delText", "delInstrText", "Fallback", "sectPr", "pPrChange", "rPrChange", "tblPrChange", "tblPrExChange",
            "numberingChange", "rt", "tblPr", "tblGrid", "tcPr", "trPr", "tblPrEx", "rubyPr")

        override fun open(uri: String, name: String, a: Attributes): Boolean {
            val word = "wordprocessingml" in uri; val v = a.v("val")
            if (inPPr) {
                val p = paras.lastOrNull() ?: return false
                when (name) {
                    "pStyle" -> p.style = v
                    "outlineLvl" -> p.outline = v?.toIntOrNull()
                    "ilvl" -> p.ilvl = v?.toIntOrNull()
                    "numId" -> p.numId = v
                    "framePr" -> if (a.v("dropCap").let { it == "drop" || it == "margin" }) p.join = true
                    "del", "moveFrom" -> p.join = true   // удален знак абзаца: текст слит со следующим
                    "numPr", "rPr" -> {}
                    else -> return false
                }
                return true
            }
            if (name in skipped) return false
            math?.let { if (word && name != "ins") return false; it.open(name, v ?: ""); return true }
            if (name == "oMath") { math = MathMl(); return true }
            when (name) {
                "p" -> if (word) { out.startPara(); paras += Pa() }
                "pPr" -> if (word) inPPr = true
                "r" -> runs += Run()
                "rStyle" -> runs.lastOrNull()?.style = v
                "b" -> runs.lastOrNull()?.bold = on(a)
                "i" -> runs.lastOrNull()?.italic = on(a)
                "vanish" -> runs.lastOrNull()?.hidden = on(a)
                "vertAlign" -> runs.lastOrNull()?.vert = when (v) { "superscript" -> HtmlWriter.SUP; "subscript" -> HtmlWriter.SUB; else -> 0 }
                "t" -> inText = word
                "tab", "ptab" -> if (word) say(" ")
                "br", "cr" -> if (word && visible()) { if (a.v("type").let { it == "page" || it == "column" }) out.text(" ") else out.br() }
                "noBreakHyphen" -> say("-")
                "fldChar" -> when (a.v("fldCharType")) {
                    "begin" -> fields.begin()
                    "separate" -> fields.separate()
                    "end" -> fields.end()
                }
                "sym" -> ownMark = false   // своя метка сноски - значок: в тексте ее не будет
                "tbl" -> if (word) out.tableStart()
                "tr" -> if (word) out.rowStart()
                "tc" -> if (word) out.cellStart()
                "footnoteReference", "endnoteReference" -> {
                    val key = name.take(3) + a.v("id")
                    if (visible() && out.hasNote(key)) { ownMark = a.v("customMarkFollows").let { it == "1" || it == "true" }; out.noteRef(key, name[0] == 'e', if (ownMark) "*" else null) }
                }
                "footnote", "endnote" -> { if (a.v("type")?.let { it != "normal" } == true) return false; out.noteStart(name.take(3) + a.v("id")) }
                // ---- картинки
                "drawing", "pict", "object" -> pics += Pic()
                "docPr" -> pics.lastOrNull()?.let { it.alt = a.v("descr")?.ifBlank { null } ?: a.v("title")?.ifBlank { null }; it.hidden = a.v("hidden").let { h -> h == "1" || h == "true" } }
                "cNvPr" -> pics.lastOrNull()?.own = a.v("descr")?.ifBlank { null }
                "decorative" -> if (on(a)) pics.lastOrNull()?.alt = ""
                "graphicData" -> pics.lastOrNull()?.chart = a.v("uri")?.let { it.endsWith("/chart") || it.endsWith("/diagram") } == true
                "blip" -> picture(a.v("embed") ?: a.v("link"))
                "shape", "rect" -> { a.v("alt")?.ifBlank { null }?.let { pics.lastOrNull()?.alt = it }; if (a.v("hr").let { it == "t" || it == "true" }) out.hr() }
                "imagedata" -> picture(a.v("id"))
            }
            return true
        }

        override fun close(uri: String, name: String) {
            val word = "wordprocessingml" in uri
            math?.let { if (name != "oMath") it.close() else { math = null; say(it.line()) }; return }
            when (name) {
                "p" -> if (word) paras.removeLastOrNull()?.let { p ->
                    fields.paraEnd(); ownMark = false
                    if (p.join) out.joinPara() else { val (l, item) = label(p.style, p.numId, p.ilvl); out.endPara(level(p.style, p.outline), l, item) }
                }
                "pPr" -> inPPr = false
                "r" -> runs.removeLastOrNull()
                "t" -> inText = false
                "tbl" -> if (word) out.tableEnd()
                "tr" -> if (word) out.rowEnd()
                "tc" -> if (word) out.cellEnd()
                "footnote", "endnote" -> out.noteEnd()
                "drawing", "pict", "object" -> pics.removeLastOrNull()?.let { if (it.count == 0 && it.chart && !it.hidden && visible()) out.img("", it.alt) }
            }
        }

        private fun picture(rel: String?) {
            val p = pics.lastOrNull() ?: Pic()
            if (!p.hidden && visible()) out.img(rels[rel]?.path?.let(::srcKey) ?: "", if (p.alt == "") "" else p.own ?: p.alt.takeIf { p.count == 0 })
            p.count++
        }

        private fun para() = paras.lastOrNull()?.style
        private fun visible(): Boolean {
            if (fields.inCode) return false
            val r = runs.lastOrNull() ?: return true
            return !(r.hidden ?: find(charStyles, r.style) { _, s -> s.hidden } ?: find(paraStyles, para()) { _, s -> s.hidden } ?: false)
        }

        private fun say(s: String) {
            if (!visible()) return
            // Свой знак сноски стоит в тексте следом за меткой, метка его уже показывает.
            if (ownMark) { ownMark = false; if (s.trim().length <= 3) return }
            val r = runs.lastOrNull(); var st = r?.vert ?: 0
            if (r != null) {
                val head = level(para(), paras.lastOrNull()?.outline) > 0
                if (!head && r.bold ?: find(charStyles, r.style) { _, s2 -> s2.bold } ?: find(paraStyles, para()) { _, s2 -> s2.bold } == true) st = st or HtmlWriter.BOLD
                if (!head && r.italic ?: find(charStyles, r.style) { _, s2 -> s2.italic } ?: find(paraStyles, para()) { _, s2 -> s2.italic } == true) st = st or HtmlWriter.ITALIC
            }
            out.text(s, st)
        }
        override fun text(s: String) { val m = math; if (m != null) m.text(s, keep = true) else if (inText) say(s) }
    }
}
