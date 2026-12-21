package ru.kost.ruvoice

import java.util.zip.ZipInputStream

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
     * Кодировка из заголовка XML (fb2 часто в cp1251), иначе как у словарей: UTF-8 или cp1251. Управляющие символы,
     * запрещённые в XML (до пробела, кроме табуляции и переводов строк), выбрасываются: в текстах, вытащенных из чужих
     * форматов, их бывают сотни, и fb2 с ними не открывает ни одна читалка. NUL там обычно разделяет записи — он
     * становится переводом строки, чтобы соседние куски не слиплись в одно слово.
     */
    fun decode(bytes: ByteArray): String {
        val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.ISO_8859_1)
        val enc = encRe.find(head)?.groupValues?.get(1)
        val s = try { if (enc != null) String(bytes, charset(enc)) else Dicts.decode(bytes) } catch (e: Exception) { Dicts.decode(bytes) }
        // почти всегда чисто: проверка символов впятеро дешевле регулярки по всей книге
        return if (s.none { it < ' ' && it != '\n' && it != '\r' && it != '\t' || it >= '\uFFFE' }) s else s.replace('\u0000', '\n').replace(controlRe, "")
    }

    /** epub — главы по spine из .opf: в архиве файлы часто лежат не по порядку чтения, и книга собиралась вперемешку
     * (жалоба 15.12.2026, «первые главы в конце»). Без .opf и для fb2.zip — порядок архива. */
    private fun zip(bytes: ByteArray): String = buildString {
        val files = zipEntries(bytes)
        val order = spine(files) ?: files.keys.toList()
        for (name in order) {
            val b = files[name] ?: continue
            when (name.lowercase().substringAfterLast('.')) {
                "xhtml", "html", "htm" -> append(strip(decode(b))).append('\n')
                "fb2" -> append(fb2(decode(b))).append('\n')
            }
        }
    }

    /** Файлы архива с расширением xhtml/html/htm/fb2/opf/ncx в порядке архива. [other] - имя и поток остальных. */
    internal fun zipEntries(bytes: ByteArray, other: (String, java.io.InputStream) -> Unit = { _, _ -> }): LinkedHashMap<String, ByteArray> = readZip(bytes) { zip ->
        val files = LinkedHashMap<String, ByteArray>()
        generateSequence { zip.nextEntry }.forEach { e ->
            val name = e.name.trimEnd('\u0000')   // старые упаковщики пишут NUL в конце имени
            val ext = name.lowercase().substringAfterLast('.')
            if (ext in setOf("xhtml", "html", "htm", "fb2", "opf", "ncx")) files[name] = zip.readBytes()
            else if (!e.isDirectory) other(name, zip)
        }
        files
    }

    /** Имена в старых fb2.zip бывают в CP866 без флага UTF-8: ZipInputStream на них бросает IllegalArgumentException. */
    internal inline fun <T> readZip(bytes: ByteArray, f: (ZipInputStream) -> T): T =
        try { ZipInputStream(bytes.inputStream()).use(f) } catch (e: IllegalArgumentException) { ZipInputStream(bytes.inputStream(), charset("CP866")).use(f) }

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
            .map { href -> java.net.URLDecoder.decode(href.substringBefore('#'), "UTF-8") }
            .map { href -> normalize(dir + href) }.toList()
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
        e.startsWith("#x") -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
        e.startsWith("#") -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) }
        else -> entities[e]
    }

    private val encRe = Regex("encoding=[\"']([^\"']+)")
    private val controlRe = Regex("[\\x01-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")
    private val fb2Skip = Regex("<(description|binary|body name=\"(notes|comments)\")[\\s\\S]*?</(description|binary|body)>")
    private val skipRe = Regex("<(head|style|script)\\b[\\s\\S]*?</\\1>|<!--[\\s\\S]*?-->", RegexOption.IGNORE_CASE)
    private val breakRe = Regex("</(p|v|div|h[1-6]|li|title|subtitle|text-author|tr)>|<br\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val tagRe = Regex("<[^>]+>")
    val entityRe = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
    private val entities = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "mdash" to "—", "ndash" to "–", "laquo" to "«", "raquo" to "»", "hellip" to "…", "shy" to "")
}
