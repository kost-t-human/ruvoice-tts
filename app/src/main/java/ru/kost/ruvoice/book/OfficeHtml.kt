package ru.kost.ruvoice.book

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import ru.kost.ruvoice.Book
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// Общее для офисных разборщиков (Docx, Odt, Rtf, Doc): сборка html, номера списков, zip и xml, типы картинок.

/** Дальше читать нельзя (предел размера или вложенности): отдается то, что уже собрано. */
internal class OfficeLimit : RuntimeException("предел размера книги")

/**
 * Расход на одну книгу, общий для разборщика и [HtmlWriter]. [mem] - память в знаках по два байта: текст, разметка, ключи, описания,
 * номера, ячейки, стили. "Война и мир" это 3 млн, больше предела не помещается в память слабого телефона. [work] - шаги, которые
 * файл может заставить повторять: скрытый текст, куски, вложенность. Кончилось то или другое - [OfficeLimit].
 */
internal class Budget(private var memory: Long = 24_000_000, private var steps: Long = 200_000_000) {
    fun mem(n: Int) { memory -= n; if (memory < 0) throw OfficeLimit() }
    fun work(n: Int) { checkStop(); steps -= n; if (steps < 0) throw OfficeLimit() }
}

/** Подписи, описания и имена длиннее нескольких сотен знаков - это порча или вредный файл. */
internal fun cut(s: String, n: Int): String = if (s.length <= n) s else s.substring(0, if (s[n - 1].isHighSurrogate()) n - 1 else n)

/** Поля документа: идет ли сейчас код хоть одного открытого поля. Ответ и каждое действие не зависят от числа открытых. */
internal class Fields(private val budget: Budget) {
    private val codes = ArrayList<Int>(); private var depth = 0   // глубина полей, где еще идет код
    val inCode get() = codes.isNotEmpty()
    fun begin() { budget.mem(10); codes += depth++ }
    fun separate() { if (inCode && codes.last() == depth - 1) codes.removeAt(codes.size - 1) }
    fun end() { separate(); if (depth > 0) depth-- }
    /** Код поля не длиннее абзаца, иначе оборванное поле съест книгу. */
    fun paraEnd() = codes.clear()
}

/**
 * Собирает html из абзацев. Картинка, сноска и надпись стоят там, где встретились; абзацы надписи (текст внутри фигуры) идут после
 * абзаца, к которому она привязана. Незакрытые ячейки, сноски и абзацы обрезанного файла закрывает [finish].
 */
internal class HtmlWriter(private val budget: Budget) {
    companion object {
        const val BOLD = 1; const val ITALIC = 2; const val SUP = 4; const val SUB = 8
        private const val HEAD = "<html><body>"
        private const val LABEL = 200; private const val NAME = 500
        /** Описание картинки слышит слепой, поэтому запас большой, а режется оно по границе слова. */
        private const val ALT = 2000
        /** Описание, какое его стоит читать. null - нет его или это имя файла, номер, приписка редактора; "" - украшение. */
        fun altText(s: String?): String? {
            if (s.isNullOrEmpty()) return s
            // Приписка редактора стоит в конце, поэтому сначала снимается она, потом режется длина.
            val a = cut(s, ALT * 4).replace(autoAlt, "").trim()
            if (a.isEmpty() || fileAlt.matches(a) || stubAlt.matches(a)) return null
            if (a.length <= ALT) return a
            val c = cut(a, ALT); val end = if (a[c.length].isWhitespace()) -1 else c.indexOfLast { it.isWhitespace() }
            return (if (end > 0) c.substring(0, end) else c).trim()
        }
        /** Место абзаца в памяти, пока он ждет в ячейке, сноске или надписи. */
        private const val BLOCK = 40
        private const val CELL_TEXT = 400
        private val styles = listOf(BOLD to "strong", ITALIC to "em", SUP to "sup", SUB to "sub")
        // Имя файла или номер вместо описания: "C:\Рис\карта.jpg", "Рисунок 3", "Picture 2", "Объект1".
        private val fileAlt = Regex("[^\n]*\\.(jpe?g|png|gif|webp|svg|bmp|wmf|emf|tiff?)", RegexOption.IGNORE_CASE)
        private val stubAlt = Regex("(рис|рисунок|картинка|изображение|объект|графический объект|image|img|picture|pic|graphics?|figure|object|frame)[ _.-]?\\d*", RegexOption.IGNORE_CASE)
        private val autoAlt = Regex("(Автоматически созданное описание|Description automatically generated|AI-generated content may be incorrect\\.?|Контент, созданный искусственным интеллектом, может быть неверным\\.?)\\s*$")
    }
    /** BOX - абзац в абзаце, TABLE_BOX - таблица в абзаце, SHAPE - явная надпись: их текст встает после внешнего абзаца. */
    private enum class Kind { MAIN, BOX, TABLE_BOX, SHAPE, CELL, NOTE }
    /** tag "" - готовая разметка без обертки. */
    private class Block(val tag: String, val html: String, val len: Int)
    private class Table { val html = StringBuilder(); var row: ArrayList<List<Block>>? = null }
    private class Flow(val kind: Kind, val key: String = "") {
        val blocks = ArrayList<Block>(); val cur = StringBuilder(); val after = ArrayList<Block>()
        var len = 0; var objs = 0; var style = 0; var open = false; var table: Table? = null
    }

    private val out = StringBuilder(HEAD); private var inList = false
    private val flows = arrayListOf(Flow(Kind.MAIN))
    private val f get() = flows.last()
    private val noteIds = LinkedHashMap<String, String>(); private val noteHtml = HashMap<String, String>()
    private var feet = 0; private var ends = 0
    /** Открыт ли абзац (для форматов, где картинка бывает вне абзаца). */
    val inPara get() = f.open

    // ---------- абзац ----------

    /** Абзац внутри открытого абзаца - это надпись: ее текст встанет после. */
    fun startPara() { checkStop(); if (f.open) push(Kind.BOX); f.open = true }

    /** Мягкий перенос и невидимые знаки выбрасываются, неразрывный дефис становится обычным. */
    fun text(s: String, style: Int = 0) {
        val f = f; budget.mem(s.length)
        if (style != f.style && s.isNotBlank()) { budget.mem(styles.sumOf { (bit, tag) -> if (style and bit != 0) tag.length * 2 + 5 else 0 }); restyle(style) }
        for (c in s) when {
            c == '&' -> { budget.mem(4); f.cur.append("&amp;"); f.len++ }
            c == '<' -> { budget.mem(3); f.cur.append("&lt;"); f.len++ }
            c == '>' -> { budget.mem(3); f.cur.append("&gt;"); f.len++ }
            c == '\u2011' -> { f.cur.append('-'); f.len++ }
            c == '\u00AD' || c == '\uFEFF' || c in '\u200B'..'\u200D' || c >= '\uFFFE' -> {}
            c < ' ' || c in '\u007F'..'\u009F' -> if (c == '\t' || c == '\n' || c == '\r') { if (f.len + f.objs > 0) f.cur.append(' ') }
            c.isWhitespace() -> if (f.len + f.objs > 0) f.cur.append(c)
            else -> { f.cur.append(c); f.len++ }
        }
    }

    private fun restyle(s: Int) {
        val f = f; if (f.style == s) return
        // Пробел на краю выделения остается снаружи, иначе выделение не совпадет со словом.
        val tail = f.style != 0 && f.cur.isNotEmpty() && f.cur.last() == ' '
        if (tail) f.cur.setLength(f.cur.length - 1)
        for ((bit, tag) in styles.asReversed()) if (f.style and bit != 0) f.cur.append("</").append(tag).append('>')
        if (tail) f.cur.append(' ')
        for ((bit, tag) in styles) if (s and bit != 0) f.cur.append('<').append(tag).append('>')
        f.style = s
    }

    fun br() { budget.mem(5); if (f.len + f.objs > 0) f.cur.append("<br/>") }

    /** key "" - картинка есть, показать нечего. alt null - описания нет, "" - украшение. */
    fun img(key: String, alt: String?) {
        val a = altText(alt)
        budget.mem(30 + key.length + (a?.length ?: 0)); restyle(0); f.objs++
        f.cur.append("<img src=\"").append(attr(key)).append('"')
        if (a != null) f.cur.append(" alt=\"").append(attr(a)).append('"')
        f.cur.append("/>")
    }

    /** Конец абзаца. level 1..9 - заголовок; label - номер пункта; item - пункт списка. Пустой абзац пропадает. */
    fun endPara(level: Int = 0, label: String = "", item: Boolean = false) {
        val l = cut(label.trim(), LABEL)
        if (f.len + f.objs > 0) budget.mem(l.length + if (flows.size > 1) BLOCK else 10)
        closePara(level, l, item)
        if (f.kind == Kind.BOX) attach(pop())
    }

    /** Абзац, который оказался скрытым, вместе с его надписями. */
    fun dropPara() { f.cur.setLength(0); f.len = 0; f.objs = 0; f.style = 0; f.after.clear(); endPara() }

    private fun closePara(level: Int = 0, label: String = "", item: Boolean = false) {
        val f = f; restyle(0)
        if (f.len + f.objs > 0) {
            val tag = if (level > 0 && f.len > 0) "h${minOf(level, 6)}" else if (item) "li" else "p"
            val l = if (label.isEmpty() || f.len == 0) "" else esc(label) + " "
            add(Block(tag, l + f.cur, f.len + l.length))
        }
        f.cur.setLength(0); f.len = 0; f.objs = 0; f.open = false
        f.after.forEach(::add); f.after.clear()
    }

    /** Абзац кончился, а текст продолжается в следующем (буквица в рамке, удаленный знак абзаца). */
    fun joinPara() { f.open = false }

    fun hr() { budget.mem(BLOCK); if (f.len + f.objs == 0) add(Block("", "<hr/>", 0)) }

    // ---------- надписи ----------

    /** Явная надпись для форматов без вложенных абзацев (rtf, doc). */
    fun boxStart() = push(Kind.SHAPE)
    fun boxEnd() = end(Kind.SHAPE)

    // ---------- таблицы ----------

    val inTable get() = f.table != null
    fun tableStart() {
        if (f.open) push(Kind.TABLE_BOX) else if (f.cur.isNotEmpty()) endPara()
        f.table = Table()
    }
    fun rowStart() { f.table?.row = ArrayList() }
    fun cellStart() { if (f.table != null) { budget.mem(16); if (f.table?.row == null) rowStart(); push(Kind.CELL) } }
    fun cellEnd() = end(Kind.CELL)

    fun rowEnd() {
        val t = f.table ?: return; val row = t.row ?: return; t.row = null
        if (row.all { it.isEmpty() }) return
        when {
            // Таблица для верстки: в ячейке целый текст или заголовки, читается обычными абзацами. Стоит первой: заголовок
            // из таблицы в ячейке развернет и внешнюю.
            row.any { c -> c.any { it.tag.startsWith("h") || it.tag.isEmpty() } || c.size > 1 && c.sumOf { it.len } > CELL_TEXT } -> { flushTable(t); row.forEach { c -> c.forEach(::add) } }
            // Таблица в ячейке: строка становится абзацем этой ячейки.
            f.kind == Kind.CELL -> add(Block("p", row.filter { it.isNotEmpty() }.joinToString(", ") { c -> c.joinToString("<br/>") { it.html } }, row.sumOf { c -> c.sumOf { it.len } }))
            else -> {
                t.html.append("<tr>"); for (c in row) t.html.append("<td>").append(c.joinToString("<br/>") { it.html }).append("</td>")
                t.html.append("</tr>")
            }
        }
    }

    fun tableEnd() {
        val t = f.table ?: return; rowEnd(); flushTable(t); f.table = null
        if (f.kind == Kind.TABLE_BOX) end(Kind.TABLE_BOX)
    }
    private fun flushTable(t: Table) { if (t.html.isNotEmpty()) add(Block("", "<table>${t.html}</table>", 1)); t.html.setLength(0) }

    // ---------- сноски ----------

    /** Метка сноски [key]; номер свой у сносок и у концевых. */
    fun noteRef(key: String, end: Boolean = false, label: String? = null) {
        budget.mem(150); val id = noteIds.getOrPut(key) { if (end) "e${++ends}" else "n${++feet}" }
        restyle(0); f.objs++
        f.cur.append("<a epub:type=\"noteref\" href=\"#").append(id).append("\">").append(esc(label?.trim()?.ifEmpty { null } ?: id.substring(1))).append("</a>")
    }
    fun noteStart(key: String) { budget.mem(BLOCK + key.length); push(Kind.NOTE, key) }
    fun noteEnd() = end(Kind.NOTE)
    fun hasNote(key: String) = key in noteHtml

    // ---------- вывод ----------

    /** Часть документа кончилась (или оборвалась): все открытое в ней закрывается, следующая пишется с чистого места. */
    fun closeAll() = unwind(Kind.MAIN)

    private var done = false
    fun finish(title: String, author: String, lang: String, damaged: Boolean): HtmlBook {
        check(!done) { "convert() зовется один раз" }; done = true   // второй проход дописал бы книгу еще раз
        closeAll()
        list(false)
        if (out.length == HEAD.length) throw BookError(if (damaged) BookError.Reason.DAMAGED else BookError.Reason.EMPTY)
        for ((key, id) in noteIds) out.append("<aside epub:type=\"footnote\" id=\"").append(id).append("\">").append(noteHtml[key] ?: "").append("</aside>\n")
        return HtmlBook(out.append("</body></html>").toString(), cut(title.trim(), NAME), cut(author.trim(), NAME), cut(lang.trim(), 20).substringBefore('-').lowercase(), damaged = damaged)
    }

    private fun push(k: Kind, key: String = "") { if (flows.size > 200) throw OfficeLimit(); flows += Flow(k, key) }
    private fun pop() = flows.removeAt(flows.size - 1)

    /** Закрывает все, что открыто глубже слоя [k] и в нем самом; слой остается верхним. */
    private fun unwind(k: Kind) {
        while (true) {
            closePara()
            f.table?.let { rowEnd(); flushTable(it); f.table = null }
            if (f.kind == k) return
            attach(pop())
        }
    }
    private fun end(k: Kind) { if (flows.any { it.kind == k }) { unwind(k); attach(pop()) } }
    private fun attach(x: Flow) {
        when (x.kind) {
            Kind.CELL -> f.table?.row?.add(x.blocks)
            Kind.NOTE -> noteHtml[x.key] = StringBuilder().also { sb -> x.blocks.forEach { wrap(it, sb) } }.toString()
            else -> f.after += x.blocks
        }
    }

    private fun add(b: Block) {
        if (flows.size > 1) { f.blocks += b; return }
        list(b.tag == "li"); wrap(b, out)
    }
    private fun list(on: Boolean) { if (on != inList) { out.append(if (on) "<ul>" else "</ul>\n"); inList = on } }
    private fun wrap(b: Block, sb: StringBuilder) {
        if (b.tag.isEmpty()) sb.append(b.html) else sb.append('<').append(b.tag).append('>').append(b.html).append("</").append(b.tag).append('>')
        sb.append('\n')
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun attr(s: String) = esc(s).replace("\"", "&quot;").replace(Regex("[\\x00-\\x1F]+"), " ")
}

// ---------- номера списков ----------

/** Уровень списка: fmt как в docx (decimal, lowerLetter, russianLower, bullet...), text - образец "%1.%2)".
 *  after - сколько верхних уровней сбрасывают счет этого: null все, 0 ни один. */
internal class ListLevel(val start: Int, val fmt: String, text: String, val legal: Boolean = false, val after: Int? = null) { val text = cut(text, 200) }

/** Счетчики одного списка. */
internal class ListCounter {
    private val n = IntArray(10) { UNSET }
    fun restart(level: Int, value: Int) { n[level.coerceIn(0, 9)] = value - 1; for (i in level.coerceIn(0, 9) + 1..9) n[i] = UNSET }
    fun next(level: Int, levels: (Int) -> ListLevel?): String {
        val l = level.coerceIn(0, 9); val lv = levels(l) ?: return ""
        n[l] = if (n[l] == UNSET) lv.start else n[l] + 1
        for (i in l + 1..9) if (l < (levels(i)?.after ?: i)) n[i] = UNSET
        // Пропущенный верхний уровень считается начатым: после "2.a.I" идет "2.b".
        for (i in 0 until l) if (n[i] == UNSET) levels(i)?.let { n[i] = it.start }
        if (lv.fmt == "bullet" || lv.fmt == "none" && '%' !in lv.text) return ""
        val sb = StringBuilder(); var i = 0
        while (i < lv.text.length) {
            val c = lv.text[i]; val d = lv.text.getOrNull(i + 1)
            if (c == '%' && d != null && d in '1'..'9') {
                val k = d - '1'; val kl = levels(k)
                if (kl != null && kl.fmt != "bullet") sb.append(number(if (n[k] == UNSET) kl.start else n[k], if (lv.legal) "decimal" else kl.fmt))
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }
    companion object {
        private const val UNSET = Int.MIN_VALUE
        private const val RUS = "абвгдежзиклмнопрстуфхцчшщэюя"
        fun number(n: Int, fmt: String): String = when (fmt) {
            "none" -> ""
            "decimalZero" -> if (n in 0..9) "0$n" else "$n"
            "lowerLetter" -> letters(n, "abcdefghijklmnopqrstuvwxyz")
            "upperLetter" -> letters(n, "abcdefghijklmnopqrstuvwxyz").uppercase()
            "russianLower" -> letters(n, RUS)
            "russianUpper" -> letters(n, RUS).uppercase()
            "lowerRoman" -> roman(n).lowercase()
            "upperRoman" -> roman(n)
            else -> "$n"
        }
        private fun letters(n: Int, abc: String) = if (n !in 1..500) "$n" else abc[(n - 1) % abc.length].toString().repeat((n - 1) / abc.length + 1)
        private fun roman(n: Int): String {
            if (n !in 1..3999) return "$n"
            var k = n; val sb = StringBuilder()
            for ((v, s) in listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"))
                while (k >= v) { sb.append(s); k -= v }
            return sb.toString()
        }
    }
}

// ---------- xml ----------

/** Обход xml без DTD и внешних сущностей. [open] вернул false - элемент пропускается со всем содержимым, [close] не зовется. */
internal abstract class XmlWalker : DefaultHandler2() {
    private var skip = 0; private var depth = 0; private var seen = 0
    abstract fun open(uri: String, name: String, a: Attributes): Boolean
    open fun close(uri: String, name: String) {}
    open fun text(s: String) {}

    final override fun startElement(uri: String, localName: String, qName: String?, a: Attributes) {
        if (++depth > 2000) throw OfficeLimit(); if (++seen and 1023 == 0) checkStop()
        if (skip > 0) skip++ else if (!open(uri, localName, a)) skip = 1
    }
    final override fun endElement(uri: String, localName: String, qName: String?) { depth--; if (skip > 0) skip-- else close(uri, localName) }
    final override fun characters(ch: CharArray, start: Int, length: Int) { if (skip == 0) text(String(ch, start, length)) }
    // В офисных файлах DTD не бывает, а сущности в ней раздувают текст в миллиарды раз.
    final override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw SAXException("DTD")
    final override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?) = InputSource("".reader())
    final override fun resolveEntity(publicId: String?, systemId: String?) = InputSource("".reader())

    /** false - xml оборван или испорчен, все до места поломки уже отдано. */
    fun parse(input: InputStream): Boolean = try {
        depth = 0; skip = 0
        val r = javax.xml.parsers.SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        r.contentHandler = this; r.entityResolver = this; r.errorHandler = this
        r.setProperty("http://xml.org/sax/properties/lexical-handler", this)
        input.use { r.parse(InputSource(TokenLimit(it))) }
        true
    } catch (e: SAXException) { false } catch (e: IOException) { false } catch (e: OfficeLimit) { false }

    override fun fatalError(e: org.xml.sax.SAXParseException) = throw e

    /** Тег с атрибутами, примечание и команду разборщик xml держит в памяти целиком. Больше 8 МБ без нового "<" - дальше не читаем. */
    private class TokenLimit(i: InputStream) : java.io.FilterInputStream(i) {
        private var run = 0; private var last = 0; private var till = 0   // till - чем кончится примечание или команда: "<" внутри них не в счет
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 1) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (run > 8 shl 20) return -1
            val n = `in`.read(b, off, len)
            for (i in off until off + n) {
                val c = b[i].toInt(); run++
                if (c == 0) continue   // UTF-16
                last = last shl 8 or (c and 255)
                if (till != 0) { if (last and (if (till == 0x3F3E) 0xFFFF else 0xFFFFFF) == till) till = 0 }
                else if (c == '<'.code) run = 0
                else if (last == 0x3C212D2D) { till = 0x2D2D3E; last = 0 }   // <!--  -->
                else if (last and 0xFFFF == 0x3C3F) { till = 0x3F3E; last = 0 }   // <?  ?>
            }
            return n
        }
    }
}

/** Атрибут по имени без префикса. */
internal fun Attributes.v(name: String): String? { for (i in 0 until length) if (getLocalName(i) == name) return getValue(i); return null }

// ---------- zip ----------

/** Записи docx, odt и fb3. Обрезанный архив (нет оглавления в конце) читается подряд; оборванная запись отдает начало. */
internal class OfficeZip(private val file: File, private val norm: (String) -> String = ::plain) : Closeable {
    companion object {
        const val MAX_PART = 300L shl 20; const val MAX_IMAGE = 64 shl 20; private const val MAX_NAMES = 100_000; private const val HEAD = 16
        /** С Android 14 имя записи с "/" в начале - ошибка архива, а такие docx бывают. Путями на диске имена у нас не становятся. */
        init { if (android.os.Build.VERSION.SDK_INT >= 34) dalvik.system.ZipPathValidator.clearCallback() }
        private fun plain(n: String) = Book.normalize(n.trimEnd('\u0000').replace('\\', '/')).lowercase()
    }
    /** Что то прочиталось не до конца. */
    var damaged = false; private set
    private var torn = false; private var part = MAX_PART
    /** Кодировку имен архиву говорят с Android 7; на компьютере в тестах версия 0. */
    private val charsets = android.os.Build.VERSION.SDK_INT !in 1..23
    /** Название и автор: распаковывается немного. Прочитанное не до конца описание не в счет, в нем может не быть автора. */
    fun brief(about: () -> Triple<String, String, String>): Pair<String, String> { scanLeft = 64L shl 20; part = 4L shl 20; val (title, author) = about(); return if (torn) "" to "" else title to author }
    private val names = HashMap<String, String>()
    // имя записи не в UTF-8 (перепаковали архиватором) система узнает, только дойдя до него: тогда имена байтами, само содержимое то же
    private val zip: ZipFile? = opened { ZipFile(file) } ?: if (charsets) opened { ZipFile(file, Charsets.ISO_8859_1) } else null
    private fun opened(open: () -> ZipFile): ZipFile? {
        val z = try { open() } catch (e: IOException) { return null } catch (e: IllegalArgumentException) { return null }
        names.clear()
        return try { list(z, names); z } catch (e: IllegalArgumentException) { z.close(); null }
    }
    private fun list(z: ZipFile, m: HashMap<String, String>) { z.entries().asSequence().take(MAX_NAMES).filter { !it.isDirectory }.forEach { m.getOrPut(norm(it.name)) { it.name } } }

    init { if (zip == null) damaged = true }

    fun open(name: String): InputStream? {
        // Проценты в пути ставит и сам Word, и srcKey, поэтому раскодирование бывает двойным.
        var n = name
        for (i in 0..2) { exact(norm(n))?.let { return it }; val d = decode(n); if (d == n) break; n = d }
        return null
    }

    /** Запись, имя которой уже приведено к виду [norm]. */
    fun exact(n: String): InputStream? = find(n)?.let { Soft(it) }
    fun has(n: String) = if (zip != null) n in names else n in heads
    /** Первые байты записи: по ним узнают картинку. */
    fun head(n: String): ByteArray? = if (zip == null) heads[n] else exact(n)?.use { i -> val b = ByteArray(HEAD); var k = 0; while (k < HEAD) { val r = i.read(b, k, HEAD - k); if (r < 0) break; k += r }; b.copyOf(k) }

    private fun find(n: String): InputStream? = try {
        if (zip != null) names[n]?.let { zip.getInputStream(zip.getEntry(it)) } else scan(n)
    } catch (e: IOException) { damaged = true; null }

    private var scanned: Set<String>? = null   // имена обрезанного архива, если он уже пройден до конца
    /** Имена и первые байты всего, что нашлось в обрезанном архиве: один проход вместо прохода на каждую картинку. */
    private val heads: Map<String, ByteArray> by lazy(LazyThreadSafetyMode.NONE) { HashMap<String, ByteArray>().also { h -> try { scan(null, h)?.close() } catch (e: IOException) {} } }
    private var latin = false                  // имя не в UTF-8 уже встретилось
    private var scanLeft = 1L shl 30           // сколько еще можно распаковать, пропуская чужие записи
    /** Поиск записи подряд. Пропущенное тоже распаковывается, поэтому у пропуска свой предел: на один проход и на все вместе. */
    private fun scan(n: String?, heads: HashMap<String, ByteArray>? = null): InputStream? {
        if (n != null && scanned?.contains(n) == false) return null
        val z = file.inputStream().buffered().let { if (latin) ZipInputStream(it, Charsets.ISO_8859_1) else ZipInputStream(it) }; val seen = HashSet<String>(); val buf = ByteArray(1 shl 16)
        var left = minOf(MAX_PART, scanLeft)
        try {
            while (seen.size < MAX_NAMES) {
                val e = z.nextEntry ?: break; val name = norm(e.name)
                if (name == n) return z
                val first = seen.add(name); if (first && !e.isDirectory) heads?.put(name, ByteArray(0))
                while (true) {
                    checkStop(); val k = z.read(buf); if (k < 0) break
                    if (first && heads != null) heads[name]?.let { if (it.size < HEAD) heads[name] = it + buf.copyOf(minOf(k, HEAD - it.size)) }
                    left -= k; scanLeft -= k; if (left < 0) { z.close(); return null }
                }
            }
        } catch (e: IOException) {} catch (e: IllegalArgumentException) {
            if (!latin && charsets) { latin = true; z.close(); heads?.clear(); return scan(n, heads) }
        } catch (e: InterruptedException) { z.close(); throw e }
        scanned = seen; z.close(); return null
    }

    private fun decode(s: String) = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** Картинка целиком или null, если Android такую не покажет (wmf, emf, tiff). */
    fun image(key: String, limit: Int): ByteArray? {
        val s = open(key) ?: return null
        return s.use { i -> readImage(i, limit) }
    }

    override fun close() { zip?.close() }

    /** Ошибка чтения - это конец данных: разборщик получит все, что было до нее. Заодно предел на распакованный размер. */
    private inner class Soft(private val s: InputStream) : InputStream() {
        private var left = part
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 1) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) { damaged = true; torn = true; return -1 }
            return try { s.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it } } catch (e: IOException) { damaged = true; torn = true; left = 0; -1 }
        }
        override fun close() = try { s.close() } catch (e: IOException) {}
    }
}

/** Путь в архиве как значение src: разборщик epub раскодирует проценты сам. Путей длиннее 1000 знаков не бывает. */
internal fun srcKey(path: String): String = if (path.length > 1000) "" else buildString {
    for (c in path) if (c in "%+&\"'<>#") append('%').append("%02X".format(c.code)) else append(c)
}

// ---------- картинки ----------

/** Байты одной картинки. Предел проверяется до каждой записи, поэтому он общий для всех кусков, из которых картинка собрана. */
internal class ImageBytes : java.io.ByteArrayOutputStream() {
    override fun write(b: Int) { room(1); super.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) { room(len); super.write(b, off, len) }
    private fun room(n: Int) { if (n > OfficeZip.MAX_IMAGE - count) throw OfficeLimit() }
}

/** Читает картинку, не больше [limit] байт, если по первым байтам это тип, который умеет BitmapFactory. */
internal fun readImage(i: InputStream, limit: Int = Int.MAX_VALUE): ByteArray? {
    val head = ByteArray(12); var n = 0
    while (n < head.size) { val k = i.read(head, n, head.size - n); if (k < 0) break; n += k }
    if (n < head.size || !isImage(head, 0)) return null
    val out = ImageBytes(); out.write(head, 0, n); val buf = ByteArray(1 shl 16)
    try { while (out.size() < limit) { val k = i.read(buf, 0, minOf(buf.size, limit - out.size())); if (k < 0) break; out.write(buf, 0, k) } } catch (e: OfficeLimit) { return null }
    return out.toByteArray()
}

/** PNG, JPEG, GIF, BMP, WebP с места [at]. */
internal fun isImage(b: ByteArray, at: Int): Boolean {
    if (at < 0 || at + 12 > b.size) return false
    fun s(o: Int, n: Int) = String(b, at + o, n, Charsets.ISO_8859_1)
    return s(0, 4) == "\u0089PNG" || s(0, 3) == "\u00FF\u00D8\u00FF" || s(0, 4) == "GIF8" || s(0, 2) == "BM" && s(6, 4) == "\u0000\u0000\u0000\u0000" || s(0, 4) == "RIFF" && s(8, 4) == "WEBP"
}

/** Картинка DIB (BMP без заголовка файла) из rtf и doc: дописывает заголовок. */
internal fun dibToBmp(d: ByteArray): ByteArray? {
    if (d.size < 40) return null
    fun u(o: Int, n: Int) = (0 until n).fold(0L) { a, i -> a or ((d[o + i].toLong() and 255) shl (8 * i)) }
    val head = u(0, 4); if (head !in 40..124) return null
    val bits = u(14, 2).toInt(); val used = u(32, 4)
    val colors = if (used in 1..256) used else if (bits <= 8) 1L shl bits else 0L
    val pixels = 14 + head + colors * 4 + if (head == 40L && u(16, 4) == 3L) 12 else 0
    if (pixels > d.size + 14) return null
    val h = java.nio.ByteBuffer.allocate(14 + d.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    h.put('B'.code.toByte()).put('M'.code.toByte()).putInt(14 + d.size).putInt(0).putInt(pixels.toInt()).put(d)
    return h.array()
}
