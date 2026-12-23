package ru.kost.ruvoice

import ru.kost.ruvoice.book.BookCharset
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.BookZip

/**
 * Текст книги для сбора имён (вкладка «Проверка», кнопка «Имена из книги»): txt как есть, fb2 — тело без
 * сносок и картинок, epub (и fb2.zip) — главы из архива подряд. Нужны только слова, не вёрстка, поэтому теги режутся
 * регэкспом без XML-парсера; абзац — строка.
 */
object Book {
    fun text(bytes: ByteArray): String {
        if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) return zip(bytes)
        val s = decode(bytes)
        return if ("<FictionBook" in s.take(2000)) fb2(s) else s
    }

    private fun fb2(s: String) = strip(s.replace(fb2Skip, ""))

    /**
     * Кодировка по содержимому, запись в файле — подсказка ([BookCharset]). Управляющие символы, запрещённые в XML,
     * там же и выбрасываются: в текстах, вытащенных из чужих форматов, их бывают сотни, и fb2 с ними не открывает ни
     * одна читалка. NUL там обычно разделяет записи — он становится переводом строки, чтобы соседние куски не слиплись
     * в одно слово; граница страницы (FF) здесь тоже перевод строки.
     */
    fun decode(bytes: ByteArray): String = BookCharset.decode(bytes, BookCharset.declared(bytes)).text.replace('\u000C', '\n')

    /** epub — главы по spine из .opf: в архиве файлы часто лежат не по порядку чтения, и книга собиралась вперемешку
     * (жалоба 15.12.2026, «первые главы в конце»). Без .opf и для fb2.zip — порядок архива. */
    private fun zip(bytes: ByteArray): String = buildString {
        val files = BookZip(bytes).use { zipEntries(it) }
        val order = spine(files) ?: files.keys.toList()
        for (name in order) {
            val b = files[name] ?: files.entries.firstOrNull { it.key.equals(name, true) }?.value ?: continue
            when (name.lowercase().substringAfterLast('.')) {
                "xhtml", "html", "htm" -> append(strip(decode(b))).append('\n')
                "fb2" -> append(fb2(decode(b))).append('\n')
            }
        }
    }

    /** Файлы архива с расширением из [exts] в порядке архива. */
    internal fun zipEntries(zip: BookZip, exts: Set<String> = bookExts): LinkedHashMap<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        for (e in zip.entries) if (e.name.lowercase().substringAfterLast('.') in exts) files[e.name] = zip.read(e)
        return files
    }
    internal val bookExts = setOf("xhtml", "html", "htm", "fb2", "opf", "ncx")

    /** Имена файлов архива в порядке spine первого .opf; null — opf нет или spine пуст. */
    internal fun spine(files: Map<String, ByteArray>): List<String>? {
        val (opfName, opfBytes) = files.entries.firstOrNull { it.key.lowercase().endsWith(".opf") } ?: return null
        val opf = decode(opfBytes)
        val dir = opfName.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val hrefs = itemRe.findAll(opf).mapNotNull { m ->
            val id = attr(m.value, "id"); val href = attr(m.value, "href")
            if (id != null && href != null) id to href else null
        }.toMap()
        val order = itemrefRe.findAll(opf).mapNotNull { attr(it.value, "idref")?.let(hrefs::get) }
            .map { href -> normalize(dir + BookParser.urlDecode(BookParser.unent(href).substringBefore('#'))) }.toList()
        return order.takeIf { it.isNotEmpty() }
    }

    private val attrRes = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    /** Значение до своей кавычки: в "Don't" апостроф его не обрывает. */
    internal fun attr(tag: String, name: String): String? {
        if (name !in tag) return null
        val m = (attrRes[name] ?: Regex("\\s$name\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')").also { attrRes[name] = it }).find(tag) ?: return null
        return (m.groups[1] ?: m.groups[2])!!.value
    }
    /** «OEBPS/text/../ch1.xhtml» → «OEBPS/ch1.xhtml». */
    internal fun normalize(path: String): String {
        val out = ArrayList<String>()
        for (p in path.split('/')) when (p) { "", "." -> {}; ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1); else -> out += p }
        return out.joinToString("/")
    }
    private val itemRe = Regex("<(?:\\w+:)?item\\b[^>]*>")
    private val itemrefRe = Regex("<(?:\\w+:)?itemref\\b[^>]*>")

    fun strip(html: String): String = html.replace(skipRe, "").replace(breakRe, "\n").replace(tagRe, "")
        .replace(entityRe) { m -> entity(m.groupValues[1]) ?: m.value }

    /** «#1103», «#x44f», «mdash» → символ; неизвестная сущность — null. */
    fun entity(e: String): String? = when {
        e.startsWith("#x", true) -> char(e.drop(2).toIntOrNull(16))
        e.startsWith("#") -> char(e.drop(1).toIntOrNull())
        else -> entities[e]
    }
    /** Номер вне Unicode, половина суррогатной пары и управляющий знак — пусто: чужой файл не должен уронить разбор.
     *  128–159 — это знаки windows-1252, так велит стандарт html: в старых книгах тире пишут как &#151;. */
    private fun char(n: Int?): String? = if (n == null) null else if (n in 128..159) String(byteArrayOf(n.toByte()), charset("windows-1252")).filter { !it.isISOControl() && it != '\uFFFD' } else if (n > 0x10FFFF || n in 0xD800..0xDFFF || n < 32 && n !in 9..10 && n != 13) "" else String(Character.toChars(n))

    private val fb2Skip = Regex("<(description|binary|body name=\"(notes|comments)\")[\\s\\S]*?</(description|binary|body)>")
    private val skipRe = Regex("<(head|style|script)\\b[\\s\\S]*?</\\1>|<!--[\\s\\S]*?-->", RegexOption.IGNORE_CASE)
    private val breakRe = Regex("</(p|v|div|h[1-6]|li|title|subtitle|text-author|tr)>|<br\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val tagRe = Regex("<[^>]+>")
    val entityRe = Regex("&(#[xX]?[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);")
    /** Имена HTML для U+00A1-U+00FF по порядку. */
    private val latin = ("iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest " +
        "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig " +
        "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml")
        .split(' ').withIndex().associate { (i, n) -> n to (0xA1 + i).toChar().toString() } - "shy"
    /** Греческие буквы по порядку с U+0391: "Alpha" это заглавная, "alpha" строчная. */
    private val greek = "alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigmaf sigma tau upsilon phi chi psi omega".split(' ').withIndex()
        .flatMap { (i, n) -> listOf(n to (0x3B1 + i).toChar().toString(), n.replaceFirstChar(Char::uppercase) to (0x391 + i).toChar().toString()) }.toMap() - "Sigmaf"
    private val entities = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "mdash" to "—", "ndash" to "–", "laquo" to "«", "raquo" to "»", "hellip" to "…", "shy" to "",
        "ldquo" to "“", "rdquo" to "”", "bdquo" to "„", "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "bull" to "•", "euro" to "€", "trade" to "™", "minus" to "−",
        "ensp" to " ", "emsp" to " ", "thinsp" to " ", "zwnj" to "", "zwj" to "",
        "prime" to "′", "Prime" to "″", "infin" to "∞", "larr" to "←", "uarr" to "↑", "rarr" to "→", "darr" to "↓", "ne" to "≠", "le" to "≤", "ge" to "≥", "asymp" to "≈", "sum" to "∑", "radic" to "√",
        "permil" to "‰", "dagger" to "†", "Dagger" to "‡", "lsaquo" to "‹", "rsaquo" to "›", "tilde" to "˜", "circ" to "ˆ", "OElig" to "Œ", "oelig" to "œ", "Scaron" to "Š", "scaron" to "š", "Yuml" to "Ÿ") + latin + greek
}
