package ru.kost.ruvoice.book

import ru.kost.ruvoice.Book
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

object BookParser {
    /** Поднимать при любом изменении вывода разбора (кэш BookCache со старой версией отбрасывается). */
    const val VERSION = 24
    const val MAX_PARA = 2000
    const val MAX_CHAPTER = 60_000
    /** Обложка больше не берется: она в памяти все время, пока открыта книга. */
    internal const val MAX_COVER = 8 shl 20

    /** Книга из памяти, для тестов: дальше все тот же [BookOpen], только книга без слов не ошибка. */
    fun parse(bytes: ByteArray, fileName: String): BookDoc {
        val f = BookZip.toTemp(null) { it.write(bytes) }
        return try { BookOpen.read(f, fileName, null, null) { false }.doc } finally { f.delete() }
    }

    /** Картинки fb2 (base64 в <binary>, до 90 % файла) остаются на диске. [zip] - архив, где лежала книга: картинки бывают рядом файлами. */
    internal fun fb2(file: File, zip: BookZip?, isWord: (String) -> Boolean): BookDoc {
        val bins = LinkedHashMap<String, Cut>()
        return RandomAccessFile(file, "r").use { f ->
            fun head(c: Cut, n: Int) = c.base64(f, n)?.let(ImageHead::size)
            fb2(Book.decode(cutOut(file, bins)), isWord) { cover -> Pics(bins.keys.map { "#$it" } + pictures(zip),
                { k -> if (k[0] != '#') zipSize(zip, k) else bins[k.drop(1)]?.let { head(it, 4000) ?: head(it, ImageHead.LIMIT * 4 / 3) } },
                { k -> if (k[0] != '#') zipBytes(zip, k) else bins[k.drop(1)]?.takeIf { it.last - it.first < MAX_COVER / 3 * 4 }?.base64(f) }, cover) }
        }
    }

    /** Файл без картинок, их места - в [bins]. Своей функцией: буфер больше самого текста и до конца разбора не нужен. */
    private fun cutOut(file: File, bins: MutableMap<String, Cut>): ByteArray { val keep = ByteArrayOutputStream(); file.inputStream().use { bins += fb2Binaries(it, keep) }; return keep.toByteArray() }

    /** Места base64 всех <binary> по id; [keep] получает файл без них. */
    internal fun fb2Binaries(input: InputStream, keep: OutputStream?): Map<String, Cut> = cuts(input, keep, "<binary", '>', "<").mapNotNull { c -> binId(c)?.let { it to c } }.toMap()
    private fun binId(c: Cut) = idRe.find(c.head)?.let { m -> m.groupValues[1].let { s -> if (s.all { it < '\u0080' }) s else Book.decode(s.toByteArray(Charsets.ISO_8859_1)) } }   // "рис1.jpg" в кодировке книги

    /** Обложка, названная в описании fb2: файл читается до нее, в память идет только она. */
    internal fun fb2Cover(src: BookBytes): ByteArray? {
        var k = 16 shl 10; var b = src.part(0, k)
        while (b.size == k && k < 256 shl 10 && "</description>" !in String(b, Charsets.ISO_8859_1)) { k *= 4; b = src.part(0, k) }
        val key = coverKey(tag(noPrefix(Book.decode(b)), "title-info") ?: return null)?.drop(1) ?: return null
        fun mine(c: Cut) = binId(c).equals(key, ignoreCase = true)
        val c = cuts(src.stream(), null, "<binary", '>', "<", enough = ::mine).lastOrNull()?.takeIf { mine(it) && it.last - it.first < MAX_COVER / 3 * 4 } ?: return null
        return src.part(c.first, (c.last - c.first).toInt()).let { base64(it, 0, it.size) }
    }
    /** То же у epub: читаются опись книги и сама картинка. */
    internal fun epubCover(zip: BookZip): ByteArray? {
        val e = zip.entries.firstOrNull { it.name.lowercase().endsWith(".opf") } ?: return null; val opf = zip.head(e, 2 shl 20)?.let(Book::decode) ?: return null
        return epubCover(itemTagRe.findAll(opf).map { it.value }.toList(), opf, dirOf(e.name), zip)?.let { zipBytes(zip, it) }
    }

    /** Мельче - украшение, вместо обложки не годится. */
    internal fun large(head: ByteArray) = ImageHead.size(head).let { it != null && minOf(it.first, it.second) >= 100 }
    private val picRefRe = Regex("(?:href|src)\\s*=\\s*[\"']([^\"']+)")

    /** Первая крупная картинка текста fb2. */
    internal fun fb2First(src: BookBytes): ByteArray? {
        val keys = cuts(src.stream(), null, "<image", '>', "<") { false }.mapNotNull { picRefRe.find(it.head)?.groupValues?.get(1)?.removePrefix("#") }.distinct().take(FIRST); if (keys.isEmpty()) return null
        val bins = HashMap<String, Cut>(); for ((id, c) in fb2Binaries(src.stream(), null)) bins.putIfAbsent(id.lowercase(), c)
        fun bytes(c: Cut, n: Long) = src.part(c.first, minOf(c.last - c.first, n).toInt()).let { base64(it, 0, it.size) }
        return keys.asSequence().mapNotNull { k -> bins[(if (k.all { it < '\u0080' }) k else Book.decode(k.toByteArray(Charsets.ISO_8859_1))).lowercase()] }.filter { it.last - it.first < MAX_COVER / 3 * 4 }
            .firstOrNull { c -> bytes(c, ImageHead.LIMIT.toLong())?.let(::large) == true }?.let { bytes(it, Long.MAX_VALUE) }
    }
    /** То же у epub: страницы по порядку чтения, пока картинка не найдется. */
    internal fun epubFirst(zip: BookZip): ByteArray? {
        val e = zip.entries.firstOrNull { it.name.lowercase().endsWith(".opf") } ?: return null; val opf = zip.head(e, 2 shl 20)?.let(Book::decode) ?: return null
        val items = itemTagRe.findAll(opf).associate { Book.attr(it.value, "id") to Book.attr(it.value, "href") }
        fun path(dir: String, href: String) = Book.normalize(dir + urlDecode(entities(href.substringBefore('#'))))
        return itemRefRe.findAll(opf).mapNotNull { items[Book.attr(it.value, "idref")] }.map { path(dirOf(e.name), it) }.distinct().flatMap { page ->
            checkStop(); val html = zip.find(page)?.let { zip.head(it, 1 shl 20) }?.let(Book::decode).orEmpty()
            imgTagRe.findAll(html).mapNotNull { picRefRe.find(it.value)?.groupValues?.get(1) }.map { path(dirOf(page), it) }
        }.take(FIRST).firstOrNull { p -> zip.find(p)?.let { zip.head(it, ImageHead.LIMIT) }?.let(::large) == true }?.let { zipBytes(zip, it) }
    }
    private val itemRefRe = Regex("<(?:\\w+:)?itemref\\b[^>]*>"); private val imgTagRe = Regex("<(?:\\w+:)?(?:img|image)\\b[^>]*>", RegexOption.IGNORE_CASE)
    /** Сколько первых картинок смотреть: дальше обложку уже не ищут. */
    internal const val FIRST = 50

    private fun pictures(zip: BookZip?): List<String> = zip?.entries?.map { it.name }?.filter(::beside)?.map(Book::normalize) ?: emptyList()
    private fun beside(name: String) = name.lowercase().substringAfterLast('.') !in Book.bookExts
    private fun zipSize(zip: BookZip?, path: String) = zip?.find(path)?.let { zip.head(it, ImageHead.LIMIT) }?.let(ImageHead::size)
    /** Файл архива; больше [MAX_COVER] - null, без разжимания целиком. */
    private fun zipBytes(zip: BookZip?, path: String) = zip?.find(path)?.let { zip.head(it, MAX_COVER + 1) }?.takeIf { it.size in 1..MAX_COVER }

    internal fun txt(src: List<TxtPara>, title: String): BookDoc {
        val paras = ArrayList<Para>(); val heads = ArrayList<TocPoint>(); val at = ArrayList<Int>()
        for (p in src) {
            if (p.kind == TxtKind.TITLE && p.level < 3) { at += paras.size; heads += TocPoint(p.text.removeSuffix("."), "", null, p.level) }
            if (p.kind == TxtKind.SCENE) paras += SCENE else paras += splitPara(ParaKind.valueOf(p.kind.name), p.text, emptyList(), emptyList())
        }
        return assemble(title, "", "ru", byHeads(paras, at, heads, title) ?: listOf(Chapter(heads.singleOrNull()?.title ?: "", paras)), emptyMap())
    }

    // ---------- общее ----------

    private val SCENE = Para(ParaKind.SCENE, "", emptyList(), emptyList(), 0)
    /** Строка только из звездочек и украшений или не меньше трех тире. Одно тире - пустая ячейка или реплика. */
    private val sceneRe = Regex("(?=.*[*∗⁎✱✲✳★☆⁂♦◊❖~•])[\\s\u00A0*∗⁎✱✲✳★☆⁂♦◊❖~•=—–\\-]+|(?:[\\s\u00A0]*[—–\\-]){3,}\\s*")
    private fun isScene(s: String) = s.length <= 100 && s.none { it.isLetterOrDigit() } && sceneRe.matches(s)

    /** Широкие цифры и латиница ("１９４５", "ＡＢ") -> обычные: `\d` на Android их видит, на JVM нет. Невидимые знаки (мягкий перенос)
     *  выпадают: слово с ними не найти ни словарю, ни поиску. */
    private fun wide(s: String): String {
        if (s.none { it in '\uFF10'..'\uFF5A' || unseen(it) }) return s
        val sb = StringBuilder(s.length)
        for (c in s) if (c in '\uFF10'..'\uFF5A' && c.isLetterOrDigit()) sb.append(c - 0xFEE0) else if (!unseen(c)) sb.append(c)
        return sb.toString()
    }
    private fun unseen(c: Char) = c == '\u00AD' || c == '\u200B' || c == '\u2060' || c == '\uFEFF'

    /** Без стрелки возврата в конце: "↩" не бывает текстом нигде, "↑" - только в сноске ("рост 40 % ↑"). */
    private fun noArrow(s: String, note: Boolean) =
        if (s.isEmpty() || s.last() !in "↩↑⤴↵\uFE0E\uFE0F") s else s.replace(if (note) arrowsRe else arrowRe, "")
    private val arrowRe = Regex("(?:\\s*[↩↵][\uFE0E\uFE0F]?)+$")
    private val arrowsRe = Regex("(?:\\s*[↩↵↑⤴][\uFE0E\uFE0F]?)+$")

    /** Режет абзац длиннее MAX_PARA по последнему ". " / "! " / "? " / "… " до лимита; стили и сноски едут со сдвигом. */
    internal fun splitPara(kind: ParaKind, text: String, styles: List<StyleSpan>, notes: List<NoteRef>): List<Para> {
        val out = ArrayList<Para>()
        var a = 0
        while (true) {
            val rest = text.length - a
            var b = text.length; var next = text.length
            if (rest > MAX_PARA) {
                val w = text.substring(a, a + MAX_PARA)   // искать только в куске: чего в тексте нет, искалось бы каждый раз до его начала
                val cut = listOf(". ", "! ", "? ", "… ").maxOf { w.lastIndexOf(it) }
                if (cut > 0) { b = a + cut + 1; next = b + 1 }
                else { val sp = w.lastIndexOf(' '); if (sp > 0) { b = a + sp; next = b + 1 } else { b = a + MAX_PARA; next = b } }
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

    internal fun splitChapter(c: Chapter): List<Chapter> {
        val parts = ArrayList<MutableList<Para>>(); var size = 0
        for (p in c.paras) {
            if (parts.isEmpty() || size + p.text.length + 1 > MAX_CHAPTER) { parts.add(ArrayList()); size = 0 }
            parts.last() += p; size += p.text.length + 1
        }
        if (parts.size <= 1) return listOf(c)
        return parts.mapIndexed { i, ps -> c.copy(paras = ps, part = i > 0) }
    }

    /** Картинки книги: ключи, размер по заголовку файла, байты, ключ обложки. */
    private class Pics(names: Collection<String>, val size: (String) -> Pair<Int, Int>?, val bytes: (String) -> ByteArray?, cover: String?) {
        private val names = names.toHashSet(); private val lower by lazy { names.associateBy { it.lowercase() } }
        /** Ключ, под которым картинка лежит: регистр в ссылке бывает другим, а у fb2 - файл рядом в архиве. */
        fun key(k: String): String = if (k in names || k.isEmpty() || k.startsWith("data:")) k
            else k.lowercase().let { lower[it] ?: lower[it.removePrefix("#")] } ?: k
        val cover = cover?.let(::key)
    }

    /** Что бывает до текста книги: имя, автор, эпиграф. "Глава 1" - уже текст. */
    private val frontKinds = setOf(ParaKind.TITLE, ParaKind.AUTHOR, ParaKind.EPIGRAPH, ParaKind.SCENE)
    private fun words(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** Что из картинок не звучит: украшения (мельче 48 px, частый повтор одного файла), обложка в начале текста, alt, который
     *  повторяет подпись рядом. Второе значение - ключ обложки, найденной в тексте, если своей у книги нет. */
    private fun silence(paras: List<Para>, refs: List<ImageRef>, pics: Pics, needCover: Boolean): Pair<List<ImageRef>, String?> {
        val keyed = refs.map { r -> pics.key(r.key).let { if (it == r.key) r else r.copy(key = it) } }
        val count = keyed.groupingBy { it.key }.eachCount(); val sizes = HashMap<String, Pair<Int, Int>?>()
        val out = ArrayList<ImageRef>(); var ri = 0; var front = true; var found: String? = null   // front - до текста книги
        // Соседи картинки, которые не картинки: next ищется раз на всю галерею, слова соседа считаются один раз.
        var prev = -1; var next = -1; val texts = HashMap<Int, String>()
        fun said(i: Int) = paras.getOrNull(i)?.let { p -> texts.getOrPut(i) { words(p.text) } }
        for ((i, p) in paras.withIndex()) {
            if (p.kind != ParaKind.IMAGE) {
                prev = i
                if (p.kind !in frontKinds || p.kind == ParaKind.TITLE && TxtBook.headWord(p.text) != null) front = false
                continue
            }
            var r = keyed[ri++]
            if (r.alt.isNotEmpty()) {
                if (next < i) { next = i + 1; while (next < paras.size && paras[next].kind == ParaKind.IMAGE) next++ }
                if (words(r.alt).let { w -> w.isNotEmpty() && (said(prev) == w || said(next) == w) }) r = r.copy(alt = "")
            }
            if (r.key.isNotEmpty()) {
                val size by lazy(LazyThreadSafetyMode.NONE) { sizes.getOrPut(r.key) { pics.size(r.key) } }; val n = count.getValue(r.key); val mute = r.spokenAlt().isEmpty()
                val ornament = mute && (n > 5 || size.let { it != null && it.first < 48 && it.second < 48 }) || n > 5 && size.let { it != null && it.second < 120 }
                if (ornament || front && r.key == pics.cover && mute) r = r.copy(decorative = true)
                if (needCover && front && found == null && !r.decorative && size.let { it != null && minOf(it.first, it.second) >= 250 }) found = r.key
            }
            out += r
        }
        return out to found
    }

    /** Вырезает переносы, застрявшие в абзацах ("по- вести"); стили и сноски сдвигаются. */
    private fun unbreak(chapters: List<Chapter>, pages: List<PageMark>, isWord: (String) -> Boolean): List<Chapter> {
        val cuts = Hyphens.inside(chapters.flatMap { c -> c.paras.map { it.text } }, isWord); var n = 0
        val marks = if (cuts.isEmpty()) emptyMap() else pages.groupBy { it.para }
        return if (cuts.isEmpty()) chapters else chapters.map { c -> c.copy(paras = c.paras.map { p ->
            val k = n++; val rs = cuts[k] ?: return@map p
            fun to(x: Int) = x - rs.sumOf { r -> (minOf(x, r.last + 1) - r.first).coerceAtLeast(0) }
            marks[k]?.forEach { it.at = to(it.at) }
            val sb = StringBuilder(); var a = 0; for (r in rs) { sb.append(p.text, a, r.first); a = r.last + 1 }
            p.copy(text = sb.append(p.text, a, p.text.length).toString(), styles = p.styles.map { it.copy(start = to(it.start), end = to(it.end)) }, notes = p.notes.map { it.copy(at = to(it.at)) })
        }) }
    }

    private fun assemble(title: String, author: String, lang: String, src: List<Chapter>, notes: Map<String, List<Para>>, refs: List<ImageRef> = emptyList(), pics: Pics? = null, isWord: ((String) -> Boolean)? = null, pages: List<PageMark> = emptyList()): BookDoc {
        val chapters = if (isWord == null) src else unbreak(src, pages, isWord)
        val own = pics?.cover?.let(pics.bytes)
        val (shown, found) = if (pics == null || refs.isEmpty()) refs to null else silence(chapters.flatMap { it.paras }, refs, pics, own == null)
        var off = 0; var ri = 0; val images = LinkedHashMap<Int, ImageRef>()
        val chs = chapters.flatMap(::splitChapter).map { c -> c.copy(paras = c.paras.map { p -> p.copy(start = off).also { if (p.kind == ParaKind.IMAGE) images[off] = shown[ri++]; off += p.text.length + 1 } }) }
        return BookDoc(title, author, langCode(lang).ifEmpty { "ru" }, chs, notes, own ?: found?.let { pics!!.bytes(it) }, images, printed(pages, chs)).let(HeadLike::auto)
    }

    /** Места страниц в готовой книге: на первом знаке страницы, а не на пробеле перед ним и не в хвосте прошлого абзаца. */
    private fun printed(pages: List<PageMark>, chapters: List<Chapter>): List<PrintPage> {
        val paras = if (pages.isEmpty()) return emptyList() else chapters.flatMap { it.paras }
        return pages.mapNotNull { m ->
            val p = paras.getOrNull(m.para) ?: return@mapNotNull null
            var at = m.at; while (at < p.text.length && p.text[at] == ' ') at++
            (if (at == 0 || at < p.text.length) p.start + at else paras.getOrNull(m.para + 1)?.start)?.let { PrintPage(m.label!!, it) }
        }.sortedBy { it.offset }.distinct()
    }

    // ---------- epub ----------

    /** Имя страницы у форматов без файлов внутри: ссылки "#id" в тексте и в оглавлении ведут в нее. */
    private const val PAGE = "book.html"
    private val htmlExt = setOf("xhtml", "html", "htm")
    /** Без head, style, script и комментариев; незакрытое остается. Чего нет до конца файла, второй раз не ищется, иначе файл из
     *  одних "<!--" разбирался бы часами. */
    internal fun noJunk(s: String, tags: List<String> = junk): String {
        val sb = StringBuilder(s.length); val missing = HashSet<String>(); var from = 0; var i = s.indexOf('<')
        while (i >= 0) {
            val end = if (s.startsWith("<!--", i)) "-->" else tags.firstOrNull { s.startsWith(it, i + 1, true) && s.getOrNull(i + 1 + it.length).let { c -> c == null || !c.isLetterOrDigit() && c != '_' } }?.let { "</$it>" }
            val e = if (end == null || end in missing) -1 else s.indexOf(end, i + 4, true).also { if (it < 0) missing += end }
            if (e >= 0) { sb.append(s, from, i); from = e + end!!.length }
            i = s.indexOf('<', maxOf(from, i + 1))
        }
        return if (from == 0) s else sb.append(s, from, s.length).toString()
    }
    private val junk = listOf("head", "style", "script")
    internal val noteTypeRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*(footnote|endnote|rearnote)", RegexOption.IGNORE_CASE)
    internal val wrapRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*(footnotes|endnotes|rearnotes)", RegexOption.IGNORE_CASE)
    internal val norefRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*noteref", RegexOption.IGNORE_CASE)
    private val itemTagRe = Regex("<(?:\\w+:)?item\\b[^>]*>")
    private val pageRe = Regex("(epub:type|role)\\s*=\\s*[\"'][^\"']*pagebreak", RegexOption.IGNORE_CASE)
    private val quotedRe = Regex("\"[^\"]*\"|'[^']*'")
    private val hiddenRe = Regex("\\shidden(?=[\\s=/>])", RegexOption.IGNORE_CASE)
    private fun isHidden(t: String) = "hidden" in t && hiddenRe.containsMatchIn(t.replace(quotedRe, "\"\""))
    private val metaCoverRe = Regex("<(?:\\w+:)?meta\\b[^>]*>")
    private val idRe = Regex("\\bid\\s*=\\s*[\"']([^\"']*)")
    private val aOpenRe = Regex("<a\\b[^<>]*>", RegexOption.IGNORE_CASE)
    private val noteBlocks = setOf("div", "p", "li", "aside", "section")
    internal val blockTags = noteBlocks + setOf("h1", "h2", "h3", "h4", "h5", "h6", "dl", "dt", "dd", "ul", "ol", "table", "tr", "td", "th",
        "blockquote", "body", "article", "header", "footer", "main", "nav", "figure", "figcaption", "pre", "hr", "v", "title", "subtitle", "text-author")
    private val voidTags = setOf("br", "hr", "img", "wbr", "input", "col", "link", "meta")

    internal fun dirOf(path: String) = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    internal fun urlDecode(s: String) = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** Имя тега в нижнем регистре; "!DOCTYPE" и подобное - null. */
    internal fun nameOf(t: String): String? {
        val a = if (t.startsWith("</")) 2 else 1; var b = a
        while (b < t.length && (t[b].isLetterOrDigit() || t[b] in ":_.-")) b++
        return if (b == a) null else t.substring(a, b).lowercase()
    }

    private val anyIdRe = Regex("[\\s:]id\\s*=\\s*[\"']([^\"']*)")
    private val aNameRe = Regex("\\sname\\s*=\\s*[\"']([^\"']*)")
    /** id места: атрибут id, у ссылки и старый name. */
    internal fun idOf(t: String, name: String): String? =
        (anyIdRe.find(t) ?: if (name == "a") aNameRe.find(t) else null)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

    /** Теги и текст по порядку, парный закрывающий тег каждого: все пары находятся одним проходом. */
    internal class Tokens : ArrayList<String>() {
        val ends: IntArray by lazy(LazyThreadSafetyMode.NONE) {
            val out = IntArray(size) { -1 }; val open = HashMap<String, ArrayList<Int>>()
            for ((i, t) in withIndex()) {
                val name = if (t.startsWith("<")) nameOf(t) ?: continue else continue
                if (t.startsWith("</")) open[name]?.let { if (it.isNotEmpty()) out[it.removeAt(it.size - 1)] = i }
                else if (t.endsWith("/>") || name in voidTags) out[i] = i
                else open.getOrPut(name) { ArrayList() } += i
            }
            out
        }
    }
    /** Номер токена, который закрывает тег [i]: сам [i] у тега без содержимого, -1 - пары нет. */
    internal fun elemEnd(toks: Tokens, i: Int): Int = toks.ends[i]

    /** Первые знаки текста сразу за токеном [i], без разметки и не дальше блока. */
    private fun peek(toks: List<String>, i: Int): String {
        val sb = StringBuilder(); var j = i + 1
        while (j < toks.size && sb.trimStart().length < 4) { val t = toks[j++]; if (!t.startsWith("<")) sb.append(t) else if (nameOf(t) in blockTags) break }
        return unent(sb.toString())
    }

    /** Ключ сноски "файл#id" (путь в архиве): одинаковые fn1 из разных глав не затирают друг друга. "#id" - текущий файл. */
    internal fun noteKey(file: String, href: String): String? {
        if ('#' !in href) return null
        val path = href.substringBefore('#')
        return (if (path.isEmpty()) file else Book.normalize(dirOf(file) + urlDecode(path))) + "#" + href.substringAfter('#')
    }

    /** [gap] - скольких глав из скольких в архиве нет: книгу нарезали, а список глав в ней остался полный. */
    internal fun epub(zip: BookZip, gap: (Int, Int) -> Unit = { _, _ -> }, isWord: (String) -> Boolean): BookDoc {
        val files = Book.zipEntries(zip)
        val opfName = files.keys.firstOrNull { it.lowercase().endsWith(".opf") } ?: ""   // оборванный архив бывает и без него
        val opf = files[opfName]?.let(Book::decode) ?: ""
        val items = itemTagRe.findAll(opf).map { it.value }.toList()
        // Оглавление EPUB3 (properties="nav") в spine - не глава.
        val navs = items.filter { Book.attr(it, "properties")?.split(' ')?.contains("nav") == true }
            .mapNotNull { Book.attr(it, "href") }.map { Book.normalize(dirOf(opfName) + urlDecode(it.substringBefore('#'))) }.toSet()
        // имя главы в opf бывает в другом регистре, чем в архиве, а расширение - xml: без opf такие файлы служебные
        val spine = Book.spine(files); val pageExt = if (spine != null) htmlExt + "xml" else htmlExt
        val names = (spine ?: files.keys.toList()).distinct().filter { it.lowercase().substringAfterLast('.') in pageExt && Book.normalize(it) !in navs }
        names.count { it !in files && zip.find(it) == null }.let { if (it > 0) gap(it, names.size) }
        val high = HashSet<String>()
        for (e in zip.entries) if (e.name.endsWith(".css", true)) (try { zip.head(e, 1 shl 20) } catch (x: BookError) { null })?.let { raisedClasses(Book.decode(it), high) }
        val htmls = names.mapNotNull { n -> (files[n] ?: zip.find(n)?.let(zip::read))?.let { b ->
            val s = Book.decode(b); for (m in styleRe.findAll(s.substringBefore("<body"))) raisedClasses(m.groupValues[1], high)
            n to noJunk(s)
        } }
        val pics = Pics(pictures(zip), { k -> if (k.startsWith("data:")) dataBytes(k, ImageHead.LIMIT)?.let(ImageHead::size) else zipSize(zip, k) },
            { k -> if (!k.startsWith("data:")) zipBytes(zip, k) else if (k.length > MAX_COVER / 3 * 4) null else dataBytes(k, k.length) }, epubCover(items, opf, dirOf(opfName), zip))
        val (title, author) = epubNames(opf)
        val (tocs, lists) = tocs(zip, files, items, dirOf(opfName), navs)
        return pages(htmls, tocs, title, author, dc(opf, "language"), pics, isWord, lists, high)
    }
    private fun dc(opf: String, n: String) = tag(opf, "dc:$n")?.let(::plain) ?: ""
    /** Название, автор и серия из opf, пусто - нет. */
    internal fun epubNames(opf: String): BookHead.Head {
        val metas = opfMetaRe.findAll(opf).map { it.groupValues[1] to it.groupValues[2] }.toList()
        fun named(n: String) = metas.firstOrNull { Book.attr(it.first, "name") == n }?.let { Book.attr(it.first, "content") }
        fun head(series: String, number: String?) = BookHead.Head(dc(opf, "title"), dc(opf, "creator"), series, seriesNumber(number), about(tag(opf, "dc:description")))
        seriesName(named("calibre:series")).let { if (it.isNotEmpty()) return head(it, named("calibre:series_index")) }
        // epub 3: набор ("Все романы") книга называет так же, как серию, их различает collection-type
        fun refined(m: Pair<String, String>, p: String) = Book.attr(m.first, "id")?.let { id -> metas.firstOrNull { Book.attr(it.first, "refines") == "#$id" && Book.attr(it.first, "property") == p }?.second?.trim() }
        val all = metas.filter { Book.attr(it.first, "property") == "belongs-to-collection" && it.second.isNotBlank() }
        val series = all.filter { refined(it, "collection-type") == "series" }
        val c = series.firstOrNull { seriesNumber(refined(it, "group-position")) != null } ?: series.firstOrNull() ?: all.firstOrNull() ?: return head("", null)
        return head(seriesName(c.second), refined(c, "group-position"))
    }
    private val opfMetaRe = Regex("<(?:\\w+:)?meta\\b([^<>]*)>([^<]*)")

    /** Код языка, каким его знают голоса и переносы: "uk-UA", "uk_UA" и "ukr" - это "uk". "und" (так пишет Calibre), "mul" и "zxx" - язык не назван. */
    internal fun langCode(s: String) = s.trim().lowercase().substringBefore('-').substringBefore('_').let { iso3[it] ?: it }
    private val iso3 = mapOf("rus" to "ru", "bel" to "be", "ukr" to "uk", "eng" to "en", "und" to "", "mul" to "", "zxx" to "")

    /** Книга чужого формата ([HtmlConverter]), [image] - байты картинки по ключу. */
    internal fun html(b: HtmlBook, image: (String, Int) -> ByteArray?, isWord: (String) -> Boolean): BookDoc {
        // Картинка, которую не прочесть, стоит только своего размера, а не книги.
        fun get(k: String, limit: Int) = try { image(k, limit) } catch (e: OutOfMemoryError) { null } catch (e: java.io.IOException) { null } catch (e: RuntimeException) { null } catch (e: BookError) { null }
        return pages(listOf(PAGE to b.html), if (b.toc.isEmpty()) emptyList() else listOf(EpubToc.nav(PAGE, b.toc)), b.title, b.author, b.lang,
            Pics(emptyList(), { checkStop(); get(it, ImageHead.LIMIT)?.let(ImageHead::size) }, { k -> get(k, MAX_COVER + 1)?.takeIf { it.size <= MAX_COVER } }, b.coverKey), isWord)
    }

    /** [htmls] - страницы книги по порядку, имя и html; [tocs] - оглавления, [lists] - списки страниц бумажного издания, по порядку доверия. */
    private fun pages(htmls: List<Pair<String, String>>, tocs: List<List<TocPoint>>, title: String, author: String, lang: String, pics: Pics, isWord: (String) -> Boolean, lists: List<List<TocPoint>> = emptyList(), high: Set<String> = emptySet()): BookDoc {
        // Цели всех noteref книги: у InDesign сноска - <div id="footnote-069"> без epub:type, ее узнаем только по ссылке.
        val targets = HashSet<String>()
        for ((name, html) in htmls) for (m in aOpenRe.findAll(html))
            if (norefRe.containsMatchIn(m.value)) hrefRe.find(m.value)?.groupValues?.get(1)?.let { noteKey(name, it) }?.let(targets::add)
        val tocIds = tocs.flatten().map { it.key }.toSet()
        val pageIds = lists.flatten().filter { it.id != null }.associate { it.key to it.title }; val pages = ArrayList<PageMark>()
        val marks = EpubNotes.find(htmls, targets, tocIds)
        val glossary = ArrayList<Term>()
        val byFile = ArrayList<Chapter>(); val notes = LinkedHashMap<String, List<Para>>(); val refs = ArrayList<ImageRef>()
        val starts = HashMap<String, Int>(); val anchors = HashMap<String, Int?>(); val heads = ArrayList<Int>(); val levels = ArrayList<Int>(); var count = 0   // файл и "файл#id" -> номер абзаца книги
        for ((name, html) in htmls) {
            checkStop(); val toks = tokenize(html); raise(toks, high)
            if (html.contains("glossary", true)) glossary += Glossary.find(toks)
            var w = EpubWalker(name, targets, toks, marks[name], tocIds, pageIds)
            w.run()
            // Блок попал в сноски только по id из noteref, а в файле есть настоящий текст: это ссылка на абзац главы, не сноска. Без целей.
            if (w.idOnly > 0 && (w.headInIdNote || w.bigIdNote || w.textAfterIdNote)) { w = EpubWalker(name, emptySet(), toks, marks[name], tocIds, pageIds); w.run() }
            notes.putAll(w.notes)
            // Файл сносок с одним заголовком ("Примечания редакции") главой не считаем.
            if (w.paras.isEmpty() || w.notes.isNotEmpty() && w.paras.all { it.kind == ParaKind.TITLE || it.kind == ParaKind.SCENE }) continue
            starts[name] = count; for ((id, at) in w.anchors) anchors["$name#$id"] = if (at < w.paras.size) count + at else null   // null - якорь за концом файла, глава следующего файла не его
            for ((i, level) in w.heads) { heads += count + i; levels += level }
            for (m in w.pages) { m.para = count + minOf(m.para, w.paras.size); pages += m }
            byFile += Chapter(w.title ?: "", w.paras); refs += w.refs; count += w.paras.size
        }
        // список страниц важнее номеров в самих метках: их пишут не везде и не всегда так, как на бумаге
        val places = HashMap<String, PageMark>(); for (m in pages) if (m.key != null) places.getOrPut(m.key) { m }
        val printed = lists.map { l -> l.filter { it.title.isNotEmpty() }.mapNotNull { p ->
            if (p.id == null) starts[p.file]?.let { PageMark(null, p.title, it, 0) } else places[p.key]?.let { PageMark(null, p.title, it.para, it.at) }
        } }.firstOrNull { it.isNotEmpty() } ?: pages.filter { it.label != null }
        val chapters = tocs.firstNotNullOfOrNull { cut(byFile, it, starts, anchors, title) }
            ?: byFile.singleOrNull()?.paras?.let { ps -> byHeads(ps, heads, heads.indices.map { TocPoint(ps[heads[it]].text, "", null, levels[it]) }, title) } ?: byFile
        return assemble(title, author, lang, chapters, notes, refs, pics, isWord, printed).let { if (glossary.isEmpty()) it else it.copy(glossary = Glossary.fit(glossary)) }
    }

    /** Оглавления книги и ее списки страниц по порядку доверия: nav.xhtml, потом toc.ncx. */
    private fun tocs(zip: BookZip, files: Map<String, ByteArray>, items: List<String>, dir: String, navs: Set<String>): Pair<List<List<TocPoint>>, List<List<TocPoint>>> {
        fun read(path: String) = files[zip.find(path)?.name]?.let { noJunk(Book.decode(it)) }
        val ncx = items.firstOrNull { "dtbncx" in it }?.let { Book.attr(it, "href") }?.let { Book.normalize(dir + urlDecode(it)) }
            ?: files.keys.firstOrNull { it.lowercase().endsWith(".ncx") }?.let(Book::normalize)
        val nav = navs.mapNotNull { f -> read(f)?.let { f to it } }; val old = listOfNotNull(ncx?.let { f -> read(f)?.let { f to it } })
        val lists = nav.map { (f, s) -> EpubToc.navPages(f, s) } + old.map { (f, s) -> EpubToc.ncx(f, s, "pagetarget") }
        return nav.map { (f, s) -> EpubToc.nav(f, s) } + old.map { (f, s) -> EpubToc.ncx(f, s) } to
            lists.map { l -> l.map { TocPoint(EpubToc.pageLabel(it.title), it.file, it.id, 0) } }
    }

    /** Главы по оглавлению: книга режется на абзацах, куда ведут пункты. null - живых пунктов меньше двух. Текст до первого
     *  пункта - глава с именем книги, файл без своего пункта остается в предыдущей главе. */
    private fun cut(byFile: List<Chapter>, toc: List<TocPoint>, starts: Map<String, Int>, anchors: Map<String, Int?>, book: String): List<Chapter>? {
        val paras = byFile.flatMap { it.paras }
        val exact = toc.map { p -> if (p.id == null) starts[p.file] else anchors["${p.file}#${p.id}"] }
        val alive = toc.indices.filter { exact[it] != null }.map { toc[it].file }.toSet()
        // Такого id в файле нет: читалки открывают файл с начала, но только если на него не ведет живой пункт.
        val at = toc.mapIndexedNotNull { i, p -> (exact[i] ?: starts[p.file].takeIf { p.file !in alive && "${p.file}#${p.id}" !in anchors })?.takeIf { it < paras.size }?.let { it to p } }
            .groupBy({ it.first }, { it.second }).toSortedMap()
        // Два пункта на сорок файлов со своими заголовками хуже, чем "файл = глава".
        if (at.size < 2 || at.size * 4 < byFile.count { it.title.isNotEmpty() }) return null
        return slice(paras, at, book)
    }

    /** Главы по заголовкам: [at] - номера абзацев, [heads] - названия. Название книги прямо перед первой главой своей главой не
     *  становится. null - глав меньше двух. */
    private fun byHeads(paras: List<Para>, at: List<Int>, heads: List<TocPoint>, book: String): List<Chapter>? {
        val same = at.size > 1 && words(heads[0].title) == words(book) && (at[0] until at[1]).all { paras[it].kind == ParaKind.TITLE }
        val out = java.util.TreeMap<Int, List<TocPoint>>(); for (k in at.indices) if (k > 0 || !same) out[if (same && k == 1) at[0] else at[k]] = listOf(heads[k])
        return if (out.size < 2) null else slice(paras, out, book)
    }

    /** Режет книгу на абзацах [at], пункты - названия и уровень главы. Глава без названия получает первые слова; короткие
     *  безымянные подряд (mobi без оглавления, где глава - страница) сливаются. */
    private fun slice(paras: List<Para>, at: java.util.SortedMap<Int, out List<TocPoint>>, book: String): List<Chapter> {
        val from = at.keys.toList(); val out = ArrayList<Chapter>(); var bare = 0   // bare - длина прошлой главы, если она безымянная
        if (from[0] > 0) out += Chapter(book, paras.subList(0, from[0]))
        for ((i, a) in from.withIndex()) {
            val ps = paras.subList(a, from.getOrElse(i + 1) { paras.size }); val points = at.getValue(a)
            // Часть и ее первая глава на одном абзаце: в названии оба имени.
            val names = points.asSequence().map { it.title }.distinct().take(20).toList().let { l -> l.filter { t -> l.none { it != t && t in it } } }.take(3)
            val title = names.withIndex().joinToString(". ") { (k, t) -> if (k < names.size - 1) t.trimEnd('.') else t }
                .ifEmpty { ps.firstOrNull { it.kind == ParaKind.TITLE }?.text ?: "" }
            if (title.isEmpty() && bare in 1..3000) out[out.size - 1] = out.last().let { it.copy(paras = it.paras + ps) }
            else { bare = 0; out += Chapter(title.ifEmpty { opening(ps) ?: "${out.size + 1}" }, ps, points[0].level) }
            bare = if (title.isEmpty()) bare + 1 + ps.sumOf { it.text.length } else 0
        }
        return out
    }

    private fun opening(ps: List<Para>): String? = ps.firstOrNull { p -> p.text.any(Char::isLetterOrDigit) }?.text?.let { if (it.length <= 40) it else it.take(41).substringBeforeLast(' ').take(40).trimEnd(',', '.', ':', ';', ' ') + "…" }

    /** `<meta name="cover" content="id">` -> item манифеста -> путь файла; запасной вариант EPUB3 properties="cover-image". */
    private fun epubCover(items: List<String>, opf: String, dir: String, zip: BookZip): String? {
        val id = metaCoverRe.findAll(opf).firstNotNullOfOrNull { m -> if (Book.attr(m.value, "name") == "cover") Book.attr(m.value, "content") else null }
        fun path(item: String) = Book.attr(item, "href")?.let { Book.normalize(dir + urlDecode(entities(it.substringBefore('#')))) }?.takeIf { p -> zip.find(p)?.let { beside(it.name) } == true }   // бывает id страницы cover.xhtml
        return items.firstOrNull { id != null && Book.attr(it, "id") == id }?.let(::path)
            ?: items.firstOrNull { Book.attr(it, "properties")?.contains("cover-image") == true }?.let(::path)
    }

    /** file - путь файла в архиве, targets - ключи "файл#id" всех noteref книги, tokens - весь файл, marks - его сноски без
     *  epub:type, tocIds - места из оглавления, "файл#id" или "файл", pageIds - места и номера из списков страниц. */
    private class EpubWalker(private val file: String, private val targets: Set<String>, private val tokens: Tokens,
                             private val marks: NoteMarks?, private val tocIds: Set<String>, private val pageIds: Map<String, String>) {
        /** Начала страниц бумажного издания. */
        val pages = ArrayList<PageMark>()
        private val inPages = ArrayList<PageMark>()           // они же в открытом абзаце
        val paras = ArrayList<Para>(); val refs = ArrayList<ImageRef>()
        /** Заголовки h1-h3: номер абзаца и вложенность с нуля. */
        val heads = ArrayList<Pair<Int, Int>>()
        /** id из tocIds -> номер абзаца. */
        val anchors = HashMap<String, Int>()
        private val inPara = ArrayList<Pair<String, Int>>()   // якоря открытого абзаца: id и сколько текста было до него
        private var blockEnd = -1                             // последний токен сноски из marks, -1 - сейчас не она
        private var blockLead = -1                            // до этого токена в ней обратные ссылки, их текст не нужен
        private var hr = false                                // последний SCENE пришел от <hr>
        val notes = LinkedHashMap<String, MutableList<Para>>()
        var title: String? = null
        var idOnly = 0; var headInIdNote = false; var bigIdNote = false; var textAfterIdNote = false   // признаки главы, принятой за сноску: заголовок внутри, длиннее 3000, текст файла после нее
        private var noteLen = 0
        private var curIdOnly = false
        private var wrapId: String? = null; private var wrapDepth = 0
        private var pb: ParaBuilder? = null; private var kind = ParaKind.TEXT; private var lvl = 0
        private val pics = ArrayList<ImageRef>()              // картинки внутри открытого абзаца: встанут за ним, фразу не рвут
        private var quote = 0; private var noteId: String? = null
        private var noteTag = ""; private var noteDepth = 0

        private fun start(k: ParaKind, level: Int = 0): ParaBuilder { flush(); kind = k; lvl = level; return ParaBuilder().also { pb = it } }

        private fun flush() {
            val b = pb ?: return; pb = null
            val id = noteId; val text = noArrow(b.sb.toString(), id != null)
            if (text.isNotEmpty() && id == null && kind == ParaKind.TITLE && hr && paras.lastOrNull()?.kind == ParaKind.SCENE) {   // линия перед заголовком - украшение
                paras.removeAt(paras.size - 1); hr = false
                for (e in anchors.entries) if (e.value > paras.size) e.setValue(paras.size)
                for (m in pages) if (m.para > paras.size) m.para = paras.size
            }
            val first = paras.size
            // точка после формулы картинкой: строка из одной точки не нужна
            val lone = id == null && text.length == 1 && text[0] in ".,;:" && (pics.isNotEmpty() || paras.lastOrNull()?.kind == ParaKind.IMAGE)
            if (text.isNotEmpty() && !lone) add(text, b, id)
            // якорь в хвосте абзаца стоит перед следующим, а в хвосте заголовка - у самого заголовка
            if (id == null) for ((a, at) in inPara) anchors[a] = if (at >= text.length && kind != ParaKind.TITLE) paras.size else first
            if (inPages.isNotEmpty()) {
                var c = 0; val cuts = paras.subList(first, paras.size).map { q -> text.indexOf(q.text, c).also { c = it + q.text.length } }   // длинный абзац разрезан: место - в своем куске
                for (m in inPages) { val k = cuts.indexOfLast { it <= m.at }; if (k < 0) m.at = 0 else m.at -= cuts[k]; m.para = first + maxOf(k, 0) }
                pages += inPages; inPages.clear()
            }
            inPara.clear()
            pics.forEach(::show); pics.clear()
        }

        private fun show(r: ImageRef) { paras += Para(ParaKind.IMAGE, "", emptyList(), emptyList(), 0); refs += r }

        private fun textStart() = start(if (quote > 0) ParaKind.CITE else ParaKind.TEXT)

        /** Картинка из тега [t] токенов [i]..[end]. В сноске картинке места нет, остается подпись или слово, а стрелка возврата молчит. */
        private fun image(i: Int, src: String?, alt: String, t: String, end: Int = i) {
            val r = ImageRef(src?.let { if (it.startsWith("data:")) it else Book.normalize(dirOf(file) + urlDecode(entities(it.substringBefore('#')))) } ?: "", alt, muteRe.containsMatchIn(t))
            if (noteId != null) { if (!r.decorative && (r.spokenAlt().isNotEmpty() || !inLink(pb))) (pb ?: textStart()).text(" ${noteAlt(r)} "); return }
            val b = pb
            if (b == null || b.sb.isEmpty()) { anchor(t, "img"); show(r); return }
            if (kind == ParaKind.TITLE || !byBreak(i, end)) { anchor(t, "img"); pics += r; return }
            // Начало или конец строки с <br>: это не середина фразы, абзац делится, начертание продолжается во второй части.
            val open = b.open.toList(); val k = kind; val l = lvl
            for (o in open.asReversed()) b.close(o.tag)
            flush(); anchor(t, "img"); show(r)
            start(k, l).open += open.map { Open(it.tag, it.style, it.href, it.local) }
        }

        /** Перед токеном [i] или после [end] стоит <br>. */
        private fun byBreak(i: Int, end: Int): Boolean {
            fun br(from: Int, step: Int): Boolean {
                var j = from + step
                while (j in tokens.indices && Math.abs(j - from) < 50) { val t = tokens[j]; if (if (t.startsWith("<")) nameOf(t) == "br" else t.isNotBlank()) return t.startsWith("<"); if (nameOf(t) in blockTags) return false; j += step }
                return false
            }
            return br(i, -1) || br(end, 1)
        }

        /** Картинки внутри <svg> (обертка вокруг растра, частый случай обложки) или сам рисунок заглушкой с подписью, затем слова из <text>. */
        private fun svg(i: Int, end: Int) {
            val t = tokens[i]; val inner = (i + 1 until end).filter { tokens[it].startsWith("<") && !tokens[it].startsWith("</") }
            fun child(n: String) = inner.firstOrNull { nameOf(tokens[it])?.substringAfter(':') == n && !tokens[it].endsWith("/>") }?.let { a -> tokens.subList(a + 1, end).takeWhile { !it.startsWith("<") }.joinToString("") }
            val alt = sequenceOf(Book.attr(t, "aria-label"), child("title"), child("desc")).map { unent(it ?: "").trim() }.firstOrNull { it.isNotEmpty() } ?: ""
            val imgs = inner.filter { nameOf(tokens[it])?.substringAfter(':') == "image" }
            for (k in imgs) image(i, hrefRe.find(tokens[k])?.groupValues?.get(1), if (k == imgs[0]) alt else "", t, end)
            if (imgs.isEmpty()) image(i, null, alt, if (alt.isEmpty() && iconRe.findAll(t).count() == 2) "$t aria-hidden=\"true\"" else t, end)
            var j = i; val words = StringBuilder()
            while (++j < end) if (nameOf(tokens[j])?.substringAfter(':') == "text" && !tokens[j].startsWith("</")) {
                val e = elemEnd(tokens, j); while (++j < e) if (!tokens[j].startsWith("<")) words.append(tokens[j]) else if (spanRe.containsMatchIn(tokens[j])) words.append(' ')
                words.append(' ')
            }
            if (words.isNotBlank()) pb.let { b -> (b ?: textStart()).text(" ${unent(words.toString())}"); if (b == null) flush() }
        }

        private fun scene() { if (paras.lastOrNull()?.kind != ParaKind.SCENE) { paras += SCENE; hr = false } }

        /** Тег [i] - номер бумажной страницы: так и сказано или на него ведет список страниц, а внутри только этот номер. */
        private fun pageNumber(i: Int, t: String, name: String): Boolean {
            if ("pagebreak" in t && pageRe.containsMatchIn(t)) return true
            if (pageIds.isEmpty() || name in blockTags) return false
            val key = "$file#" + (idOf(t, name) ?: return false); val label = pageIds[key]
            return !label.isNullOrEmpty() && key !in tocIds && pageLabel(i) == label
        }
        /** Номер из текста элемента [i]; пусто - там не номер. */
        private fun pageLabel(i: Int): String {
            val sb = StringBuilder(); for (j in i..elemEnd(tokens, i)) { if (!tokens[j].startsWith("<")) sb.append(tokens[j]); if (sb.length > 100) return "" }
            return EpubToc.pageLabel(unent(sb.toString())).takeIf { it.length <= 20 }.orEmpty()
        }
        private fun page(t: String, name: String, label: String?, at: Int = paras.size) {
            if (noteId != null || pageIds.isEmpty() && label.isNullOrEmpty()) return
            val key = if (pageIds.isEmpty()) null else idOf(t, name)?.let { "$file#$it" }?.takeIf { it in pageIds }
            if (key == null && label.isNullOrEmpty()) return
            val len = pb?.sb?.length ?: 0
            (if (len == 0) pages else inPages) += PageMark(key, label?.ifEmpty { null }, at, len)
        }

        private fun anchor(t: String, name: String, at: Int = paras.size, label: String? = null) {
            page(t, name, label, at)
            if (noteId != null || tocIds.isEmpty()) return
            val id = idOf(t, name)?.takeIf { "$file#$it" in tocIds && it !in anchors } ?: return
            // ponytail: якорь посреди абзаца начинает главу с начала абзаца; понадобится точнее - резать абзац
            val len = pb?.sb?.length ?: 0
            if (len == 0) anchors[id] = at else inPara += id to len
        }

        private fun endBlock() {
            flush(); val id = noteId; noteId = null; blockEnd = -1
            // номер сноски отдельным абзацем не нужен, как и заголовок сноски fb2
            notes[id]?.let { if (it.size > 1 && EpubNotes.mark(it[0].text) != null) it.removeAt(0) }
        }

        private fun add(text: String, b: ParaBuilder, id: String?) {
            if (id != null) { if (curIdOnly) { noteLen += text.length; if (noteLen > 3000) bigIdNote = true }; notes.getOrPut(id) { ArrayList() } += splitPara(ParaKind.TEXT, text, b.spans, b.notes); return }
            if (b.notes.isEmpty() && isScene(text)) { scene(); return }
            if (kind != ParaKind.TITLE && idOnly > 0) textAfterIdNote = true
            if (kind == ParaKind.TITLE && lvl in 1..3) { heads += paras.size to lvl - 1; if (title == null) title = text }
            paras += splitPara(kind, text, b.spans.sortedBy { it.start }, b.notes)
        }

        fun run() {
            walk()
            flush()
            if (blockEnd >= 0) endBlock()
            // линия в конце файла отделяет сноски или следующий файл, а не сцену
            if (hr && paras.lastOrNull()?.kind == ParaKind.SCENE) paras.removeAt(paras.size - 1)
        }

        private fun walk() {
            var i = tokens.indexOfFirst { it.startsWith("<body") }; tokens.getOrNull(i)?.let { anchor(it, "body") }; var hidden = -1   // hidden - последний токен спрятанного элемента
            while (++i < tokens.size) {
                if (i and 1023 == 0) checkStop()
                val t = tokens[i]
                if (blockEnd in 0 until i) endBlock()
                if (noteId == null) marks?.blocks?.get(i)?.let { flush(); noteId = it.key; blockEnd = it.end; blockLead = it.lead }
                if (!t.startsWith("<")) {
                    if (i <= hidden && noteId == null || i <= blockLead) continue
                    if (pb == null && t.isBlank()) continue
                    (pb ?: textStart()).text(unent(t))
                    continue
                }
                val name = nameOf(t) ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                if (!closing && pageNumber(i, t, name)) {
                    val said = (Book.attr(t, "title") ?: Book.attr(t, "aria-label"))?.takeIf { it.isNotBlank() }
                    anchor(t, name, label = said?.let { EpubToc.pageLabel(unent(it)) } ?: pageLabel(i)); i = maxOf(i, elemEnd(tokens, i)); continue
                }
                if (!closing && i > hidden && isHidden(t)) hidden = maxOf(i, elemEnd(tokens, i))
                // Сноска - блок с id, на который ведет noteref, или <aside epub:type="footnote">; конец - парный закрывающий тег.
                // Спрятанное не читается, кроме сносок внутри: всплывающие сноски прячут как раз атрибутом hidden.
                if (!selfClosing && name in noteBlocks && blockEnd < 0) {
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
                if (i <= hidden && noteId == null) continue
                when (name) {
                    "td", "th" -> if (!closing) pb?.cell(Book.attr(t, TABS)?.toIntOrNull() ?: 1)
                    "sup" -> if (closing) pb?.supClose(peek(tokens, i)) else if (!selfClosing) pb?.supOpen()
                    "sub" -> if (closing) pb?.supClose(peek(tokens, i), sub = true) else if (!selfClosing) pb?.supOpen()
                    "hr" -> if (noteId == null && !closing) { flush(); anchor(t, name); if (paras.lastOrNull()?.kind.let { it != null && it != ParaKind.TITLE && it != ParaKind.SCENE }) { scene(); hr = true } }
                    "p", "div", "li", "dt", "dd", "tr", "figure", "figcaption" -> if (closing) flush() else if (!selfClosing) textStart()
                    "h1", "h2", "h3", "h4", "h5", "h6" -> if (closing) flush() else { if (noteId != null && curIdOnly) headInIdNote = true; start(ParaKind.TITLE, name[1] - '0') }
                    "blockquote" -> { flush(); if (closing) quote = maxOf(0, quote - 1) else quote++ }
                    "br" -> pb?.text(" ")
                    "aside" -> flush()
                    // Буквица картинкой (alt из одной буквы, дальше строчная) - буква слова.
                    "img" -> if (altOf(t).let { it.length == 1 && it[0].isLetter() } && peek(tokens, i).trimStart().firstOrNull()?.isLowerCase() == true) {
                        anchor(t, name)
                        (pb ?: textStart()).text(altOf(t))
                    } else if (!closing) image(i, Book.attr(t, "src") ?: Book.attr(t, "data-src"), altOf(t), t)
                    "svg", "svg:svg" -> if (!closing) elemEnd(tokens, i).let { if (it > i) { svg(i, it); i = it } }
                    "image", "svg:image" -> if (!closing) image(i, hrefRe.find(t)?.groupValues?.get(1), "", t)   // <svg> без пары
                    "embed" -> Book.attr(t, "src")?.let { if (picRe.containsMatchIn(it.substringBefore('#')) || Book.attr(t, "type")?.startsWith("image/") == true) image(i, it, altOf(t), t) }
                    // Рисунок в <object>: если внутри есть запасной <img>, читается он
                    "object" -> if (!closing) {
                        val data = Book.attr(t, "data"); val end = maxOf(i, elemEnd(tokens, i))   // без пары - один тег
                        if (data != null && (picRe.containsMatchIn(data.substringBefore('#')) || Book.attr(t, "type")?.startsWith("image/") == true) &&
                            (i..end).none { tokens[it].startsWith("<img") }) {
                            image(i, data, unent(tokens.subList(i + 1, maxOf(end, i + 1)).filter { !it.startsWith("<") }.joinToString("")).trim().replace(spacesRe, " "), t, end); i = end
                        }
                    }
                    "em", "i", "strong", "b" -> {
                        val b = pb ?: if (closing) null else textStart()
                        if (b != null) { if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, if (name == "strong" || name == "b") Style.BOLD else Style.ITALIC, null) }
                    }
                    "a" -> {
                        val b = pb ?: if (closing) null else textStart()
                        if (b != null) {
                            if (closing) b.close(name)
                            else if (!selfClosing) b.open += Open(name, null, marks?.refs?.get(i) ?: hrefRe.find(t)?.groupValues?.get(1)?.takeIf { norefRe.containsMatchIn(t) }?.let { noteKey(file, it) }, hrefRe.find(t)?.value?.contains('#') == true)
                        }
                    }
                }
                if (!closing && name != "img" && name != "hr") anchor(t, name)
            }
        }
    }

    // ---------- fb2 ----------

    /** Теги и текст между ними. Regex "<[^>]+>|[^<]+" на Android (ICU) разбирает 500 КБ за 14 с, цикл по indexOf - мгновенно.
     *  Вычеркнутого правкой (`<del>` с парой) среди токенов нет вместе с картинками и ссылками. `<s>` и `<strike>` остаются: зачеркнутое на виду - прием. */
    internal fun tokenize(s: String, from: Int = 0, to: Int = s.length): Tokens {
        val out = Tokens(); val dels = ArrayList<Int>(); var i = from
        while (i < to) {
            if (out.size and 1023 == 0) checkStop()
            if (s.startsWith("<!--", i)) { val e = s.indexOf("-->", i + 4); i = if (e < 0) to else e + 3; continue }
            if (s.startsWith("<![CDATA[", i)) {   // текст как есть; угловая скобка в нем - не тег
                val e = s.indexOf("]]>", i + 9).let { if (it < 0 || it > to) to else it }
                if (e > i + 9) out += s.substring(i + 9, e).replace("&", "&amp;").replace("<", "&lt;")
                i = minOf(e + 3, to); continue
            }
            if (s[i] != '<' || !opens(s, i)) {   // "<" перед пробелом, цифрой или русской буквой - знак в тексте, а не тег
                var j = s.indexOf('<', i + 1); while (j in 0 until to && !opens(s, j)) j = s.indexOf('<', j + 1); if (j < 0 || j > to) j = to
                out += s.substring(i, j).let { if ('<' in it) it.replace("<", "&lt;") else it }; i = j; continue
            }
            val j = tagEnd(s, i, to); val t = s.substring(i, j); i = j
            val del = (t.startsWith("<del", true) || t.startsWith("</del", true)) && nameOf(t) == "del"
            if (del && t[1] == '/') { if (dels.isNotEmpty()) out.subList(dels.removeAt(dels.size - 1), out.size).clear(); continue }
            if (del && !t.endsWith("/>")) dels += out.size
            out += t
        }
        return out
    }
    private val styleRe = Regex("<style\\b[^>]*>(.*?)</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val cssCommentRe = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val cssRuleRe = Regex("([^{}]+)\\{([^{}]*)\\}")
    /** Поднято над строкой: словом, на положительную долю или смещением вверх. */
    private const val HIGH = "vertical-align\\s*:\\s*(?:super|\\+?0*[1-9.][\\d.]*\\s*(?:em|ex|rem|%|px|pt))|font-variant-position\\s*:\\s*super|(?<![-\\w])top\\s*:\\s*-\\s*[\\d.]*[1-9]"
    private val highRe = Regex(HIGH, RegexOption.IGNORE_CASE)
    private val lastClassRe = Regex("^[^\\s>+~]*\\.([\\w-]+)$")
    /** Классы, которым стили книги велят стоять над строкой: InDesign и Calibre пишут степень `<span class="char-style-override-5">`. */
    internal fun raisedClasses(css: String, to: MutableSet<String>) {
        if (!highRe.containsMatchIn(css)) return
        for (m in cssRuleRe.findAll(css.replace(cssCommentRe, ""))) if (highRe.containsMatchIn(m.groupValues[2]))
            for (x in m.groupValues[1].split(',')) lastClassRe.find(x.trim().substringAfterLast(' '))?.let { to += it.groupValues[1] }
    }
    private val plainInline = setOf("span", "em", "i", "b", "strong", "small", "font")
    private val highNames = setOf("sup", "super", "superscript"); private val lowNames = setOf("sub", "subscript")
    /** Приводит разметку к той, что знает обход: надстрочное без `<sup>` (стиль, класс из [high], MathML) - в `<sup>`, иначе "5" и "3" слипались
     *  в 53, а абзацы в ячейках таблицы - в одну строку на ряд, иначе таблица рассыпалась списком. */
    private fun raise(t: Tokens, high: Set<String>) {
        var down = IntArray(COLUMNS)
        for (i in t.indices) {
            val s = t[i]; if (s.length < 4 || s[0] != '<' || s[1] == '/' || s.endsWith("/>")) continue
            when (val name = nameOf(s)) {
                in plainInline -> {
                    val names = Book.attr(s, "class")?.split(' ').orEmpty(); fun named(set: Set<String>) = names.any { it.lowercase().substringBefore('-') in set }
                    val up = Book.attr(s, "style")?.let(highRe::containsMatchIn) == true || names.any { it in high } || named(highNames)
                    // показатель и номер сноски короткие; больше - это просто поднятая строка
                    if (up || named(lowNames)) { val end = elemEnd(t, i); if (end > i && end - i < 12 && (i + 1 until end).sumOf { if (t[it][0] == '<') 0 else t[it].trim().length } in 1..16) { t[i] = if (up) "<sup>" else "<sub>"; t[end] = if (up) "</sup>" else "</sub>" } }
                }
                "math", "m:math", "mml:math" -> {
                    val end = elemEnd(t, i); if (end <= i) continue
                    val line = MathMl.line(t.subList(i, end + 1), ::nameOf, ::unent)
                    for (k in i..end) t[k] = GAP
                    if (line.isNotEmpty()) t[i] = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                }
                "table" -> down = IntArray(COLUMNS)
                "tr" -> row(t, i, elemEnd(t, i), down)
                else -> if (name == null) continue
            }
        }
    }
    /** Ряд таблицы с данными: ячеек несколько, все короткие. Верстка таблицей (глава в ячейке, картинки, списки) остается как есть.
     *  [down] - сколько рядов еще занимает столбец ячейка сверху (rowspan). */
    private fun row(t: Tokens, from: Int, to: Int, down: IntArray) {
        if (to < 0) return
        var cells = 0; var chars = 0; var texts = 0; var cards = 0; var most = 0; var here = 0   // ячейки из нескольких абзацев: карточки, а не данные
        for (k in from + 1 until to) if (t[k][0] != '<') { val n = t[k].trim().length; chars += n; here += n; most = maxOf(most, here); if (n > 0 && texts == 0) texts = 1 } else if (!t[k].startsWith("</")) when (nameOf(t[k])) {
            "td", "th" -> { cells++; texts = 0; here = 0 }
            "p", "div" -> if (texts == 1) { texts = 2; cards++ }
            "h1", "h2", "h3", "h4", "h5", "h6", "table", "tr", "img", "image", "svg", "li", "blockquote", "hr" -> return
        }
        if (cards > 1) { if (cells > 1 && most <= 150) cards(t, from, to); return }
        if (cells < 2 || chars > 600) return
        var col = 0; var was = -1
        fun over() { while (col < COLUMNS && down[col] > 0) down[col++]-- }
        for (k in from + 1 until to) if (nameOf(t[k]).let { it == "td" || it == "th" } && !t[k].startsWith("</")) {
            over(); val s = t[k]; fun of(a: String) = Book.attr(s, a)?.trim()?.toIntOrNull()?.coerceIn(1, COLUMNS) ?: 1
            t[k] = "<td $TABS=\"${col - was}\"" + (if (s.endsWith("/>")) "/>" else ">"); was = col
            val rows = of("rowspan"); repeat(of("colspan")) { if (col < COLUMNS) down[col] = rows - 1; col++ }
        }
        while (col < COLUMNS) { if (down[col] > 0) down[col]--; col++ }
        for (k in from + 1 until to) if (t[k][0] == '<') { val n = nameOf(t[k]); if (n == "p" || n == "div") t[k] = if (t[k].startsWith("</")) "<br/>" else "<span" + t[k].substring(1 + n.length) }
    }
    /** Ряд карточек: каждая - один абзац, ее строки через запятую ("Мощность, +1 Биология (Колода А)"). Построчно они сыпались списком. */
    private fun cards(t: Tokens, from: Int, to: Int) {
        var first = -1; var last = -1; var said = -1; var cut = false
        for (k in from + 1 until to) {
            val s = t[k]
            if (s[0] != '<') {
                val x = s.trim(); if (x.isEmpty()) continue
                if (cut && said >= 0) { t[k] = " " + s.trimStart(); if (x[0] !in "(," && !x[0].isLowerCase()) t[said] = t[said].trimEnd().let { if (it.last() in ".,;:!?…-") it else "$it," } }
                said = k; cut = false; continue
            }
            when (nameOf(s)) {
                "td", "th" -> { first = -1; last = -1; said = -1; cut = false }
                // от абзацев ячейки остаются первый открывающий тег и последний закрывающий
                "p", "div" -> { cut = true; if (s.startsWith("</")) { if (last >= 0) t[last] = GAP; last = k } else if (first < 0) first = k else t[k] = GAP }
            }
        }
    }
    private const val GAP = "<wbr/>"; private const val TABS = "data-tabs"; private const val COLUMNS = 64
    private fun opens(s: String, i: Int) = i + 1 < s.length && s[i + 1].let { it in 'a'..'z' || it in 'A'..'Z' || it == '!' || it == '?' || it == '/' }
    /** Конец тега с места [i]: ">" в кавычках атрибута его не кончает. Кавычка без пары или с "<" внутри - порча, тогда по первой ">". */
    private fun tagEnd(s: String, i: Int, to: Int): Int {
        val first = s.indexOf('>', i).let { if (it < 0 || it >= to) return to else it }
        var k = i
        while (k < to) {
            val c = s[k]; if (c == '>') return k + 1; if (c == '<' && k > i) return first + 1
            k = if ((c == '"' || c == '\'') && s[k - 1].let { it == '=' || it.isWhitespace() }) {
                var e = k + 1; while (e < to && s[e] != c && s[e] != '<') e++
                if (e >= to || s[e] == '<') return first + 1 else e + 1
            } else k + 1
        }
        return first + 1
    }
    internal val hrefRe = Regex("href\\s*=\\s*[\"']([^\"']*)[\"']")

    private val tagStripRe = Regex("<[^>]+>")
    private val noteLinkRe = Regex("\\btype\\s*=\\s*[\"']note")
    private val noteLabelRe = Regex("[\\[({].{1,5}[\\])}]|[*∗†‡§]+")
    private val nameAttrRe = Regex("\\bname\\s*=")
    private fun altOf(t: String) = unent(Book.attr(t, "alt")?.takeIf { it.isNotBlank() } ?: Book.attr(t, "title") ?: "").trim()
    private fun inLink(b: ParaBuilder?) = b != null && b.open.any { it.local }
    /** Картинка внутри сноски словами: на странице и вслух. */
    private fun noteAlt(r: ImageRef) = r.spokenAlt().ifEmpty { "Иллюстрация" }
    /** Байты картинки "data:...;base64,...": не больше [limit] знаков base64. */
    internal fun dataBytes(key: String, limit: Int): ByteArray? {
        val a = key.indexOf(";base64,").let { if (it < 0) return null else it + 8 }
        return key.substring(a, minOf(key.length.toLong(), a.toLong() + limit).toInt()).toByteArray().let { base64(it, 0, it.size) }
    }
    private fun entities(t: String) = if (t.indexOf('&') < 0) t else Book.entityRe.replace(t) { Book.entity(it.groupValues[1]) ?: it.value }
    internal fun unent(t: String) = wide(entities(t))
    /** Украшение по словам самой книги. Одного alt="" мало: конвертеры ставят его всем картинкам подряд. */
    private val muteRe = Regex("\\srole\\s*=\\s*[\"'](presentation|none)|\\saria-hidden\\s*=\\s*[\"']true", RegexOption.IGNORE_CASE)
    private val iconRe = Regex("\\s(width|height)\\s*=\\s*[\"'][0-4]?[0-9](\\.[0-9]+)?(px)?[\"']")
    private val picRe = Regex("\\.(jpe?g|png|gif|webp|bmp|svg)$", RegexOption.IGNORE_CASE)
    private val spanRe = Regex("<(\\w+:)?tspan\\b.*\\s(x|y|dy)\\s*=")   // новая строка надписи
    private val spacesRe = Regex("\\s+")
    // после последнего ">" тегов нет, а искать их там долго
    internal fun plain(s: String) = (s.lastIndexOf('>') + 1).let { unent(s.substring(0, it).replace(tagStripRe, "") + s.substring(it)) }.trim()
    /** Содержимое первого элемента [name]. */
    private fun tag(s: String, name: String): String? {
        var i = -1
        while (true) {
            i = s.indexOf("<$name", i + 1); if (i < 0) return null
            val c = s.getOrNull(i + 1 + name.length) ?: return null; if (c.isLetterOrDigit() || c == '_') continue   // имя длиннее
            val a = s.indexOf('>', i) + 1; val e = if (a > 0) s.indexOf("</$name>", a) else -1
            return if (e < 0) null else s.substring(a, e)
        }
    }

    /** Тела fb2: атрибуты и место содержимого. Последнее без закрывающего тега читается до конца: файл недокачан. */
    private fun bodies(s: String): List<Pair<String, IntRange>> {
        val out = ArrayList<Pair<String, IntRange>>(); var i = 0
        while (true) {
            i = s.indexOf("<body", i); if (i < 0) return out
            val a = s.indexOf('>', i); if (a < 0) return out
            if (s[i + 5].isLetter()) { i = a; continue }
            val e = s.indexOf("</body>", a).let { if (it < 0) s.length else it }
            out += s.substring(i + 5, a) to (a + 1 until e); i = e
        }
    }
    private val prefixRe = Regex("<(\\w+):FictionBook\\b")

    private fun fb2(xml: String, isWord: (String) -> Boolean, pics: (String?) -> Pics): BookDoc {
        val s = noPrefix(xml); val info = tag(s, "title-info") ?: ""; val (title, author) = infoNames(info)
        val lang = tag(info, "lang")?.let(::plain) ?: ""
        val chapters = ArrayList<Chapter>(); val refs = ArrayList<ImageRef>()
        val notes = LinkedHashMap<String, List<Para>>(); val marked = HashSet<String>()
        // Первый body всегда текст (бывает <body name="Название книги">), именованные после него - сноски, безымянные складываются.
        for ((i, m) in bodies(s).withIndex()) {
            val named = i > 0 && nameAttrRe.containsMatchIn(m.first)
            val w = Fb2Walker(tokenize(s, m.second.first, m.second.last + 1), named)
            w.run()
            if (named) notes.putAll(w.notes) else { chapters += w.chapters; refs += w.refs; marked += w.marked }
        }
        // Ссылка без сноски, без type="note" и без скобок - ссылка на раздел: "1.2" в ней текст.
        fun live(r: NoteRef) = r.id in notes || r.id in marked || noteLabelRe.matches(r.label)
        for ((i, c) in chapters.withIndex()) if (c.paras.any { p -> !p.notes.all(::live) })
            chapters[i] = c.copy(paras = c.paras.map { p -> if (p.notes.all(::live)) p else p.copy(notes = p.notes.filter(::live)) })
        return assemble(title, author, lang, chapters, notes, refs, pics(coverKey(info)), isWord)
    }
    private fun coverKey(info: String) = tag(info, "coverpage")?.let { hrefRe.find(it)?.groupValues?.get(1)?.let(::binKey) }
    private fun noPrefix(xml: String) = prefixRe.find(xml.take(2000))?.groupValues?.get(1)?.let { p -> xml.replace("<$p:", "<").replace("</$p:", "</") } ?: xml
    private fun infoNames(info: String) = (tag(info, "book-title")?.let(::plain) ?: "") to
        (tag(info, "author")?.let { a -> listOf("first-name", "middle-name", "last-name").mapNotNull { tag(a, it)?.let(::plain) }.filter { it.isNotEmpty() }.joinToString(" ") } ?: "")
    /** Название, автор и серия fb2, хватает его начала до конца description. */
    internal fun fb2Names(xml: String): BookHead.Head {
        val info = tag(noPrefix(xml), "title-info") ?: ""; val (title, author) = infoNames(info)
        // серий бывает несколько, и цикл без номера («Вселенная…») стоит раньше серии, где книга пронумерована: берется первая
        // с номером, а нет такой - просто первая. Издательская лежит в publish-info
        val all = seqRe.findAll(info).map { it.value }.filter { seriesName(Book.attr(it, "name")).isNotEmpty() }.toList()
        val seq = all.firstOrNull { seriesNumber(Book.attr(it, "number")) != null } ?: all.firstOrNull()
        return BookHead.Head(title, author, seriesName(seq?.let { Book.attr(it, "name") }), seriesNumber(seq?.let { Book.attr(it, "number") }), about(tag(info, "annotation")))
    }
    /** Описание книги абзацами. У epub разметка в нем бывает записана знаками (&lt;p&gt;) или лежит в CDATA. */
    private fun about(s: String?): String {
        val t = s?.replace("<![CDATA[", "")?.replace("]]>", "") ?: return ""
        return (if (hiddenTagRe.containsMatchIn(t)) entities(t) else t).split(lineRe).map { plain(it).replace(gapsRe, " ") }.filter { it.isNotBlank() }.joinToString("\n")
    }
    private val hiddenTagRe = Regex("&lt;/?[a-zA-Z]+[^<>]*?&gt;")
    private val lineRe = Regex("\\n|</?(?:p|div|br|li|ul|ol|h[1-6]|v|stanza|subtitle|empty-line|tr|blockquote)\\b[^<>]*>", RegexOption.IGNORE_CASE)
    private val gapsRe = Regex("[ \\t\\r\u00A0]+")
    private val seqRe = Regex("<sequence\\b[^<>]*>")
    private fun seriesName(s: String?) = s?.let(::plain)?.replace(spacesRe, " ").orEmpty()
    private val seriesNumberRe = Regex("[0-9]{1,9}([.,][0-9]{1,9})?")
    /** "12", "2.0", "2,5"; не число - null. */
    private fun seriesNumber(s: String?): Double? = s?.trim()?.takeIf(seriesNumberRe::matches)?.replace(',', '.')?.toDouble()
    private fun binKey(href: String) = "#" + entities(href).removePrefix("#")

    private val b64 = IntArray(128) { -1 }.also { t -> "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".forEachIndexed { i, c -> t[c.code] = i } }

    internal fun base64(b: ByteArray, from: Int, to: Int): ByteArray? {
        val out = ByteArray((to - from).coerceAtLeast(0) / 4 * 3 + 3); var n = 0; var acc = 0; var bits = 0
        for (i in from until to) {
            val c = b[i].toInt(); val v = if (c < 0) -1 else b64[c]
            if (v < 0) continue
            acc = ((acc shl 6) or v) and 0xFFFFFF; bits += 6
            if (bits >= 8) { bits -= 8; out[n++] = (acc shr bits).toByte() }
        }
        return if (n == 0) null else out.copyOf(n)
    }

    /** [local] - ссылка внутрь книги: картинка в ней - стрелка возврата. */
    private class Open(val tag: String, val style: Style?, val href: String?, val local: Boolean = false) { var start = -1 }

    private val supNoteRe = Regex("[0-9]+|[*∗†‡§]+")   // не \d: на Android он ловит и арабские цифры
    private val supMinusRe = Regex("[\\-−–]\\s?[0-9]+")
    private val fracRe = Regex("\\s*[/⁄∕]\\s*[0-9].*", RegexOption.DOT_MATCHES_ALL)
    private fun superscript(s: String) = s.filter { !it.isWhitespace() }.map { if (it.isDigit()) "⁰¹²³⁴⁵⁶⁷⁸⁹"[it - '0'] else if (it == 'n') 'ⁿ' else if (it == '+') '⁺' else '⁻' }.joinToString("")
    private val supNRe = Regex("(?:[\\-−–]\\s?)?n(?:\\s?[+\\-−–]\\s?[0-9]+)?")   // "2<sup>n+1</sup>"

    private val lawRe = Regex("(?<!\\p{L})(?:[Сс]т\\.|[Чч]\\.|[Пп]\\.|(?:[Сс]тать|СТАТЬ|[Пп]ункт|ПУНКТ)\\p{L}*(?!\\p{L})|(?:[Чч]аст(?:ь|и|ью|ей|ям|ях|ями)|ЧАСТ(?:Ь|И|ЬЮ|ЕЙ))(?!\\p{L})|УК(?!\\p{L}))")
    private val units = setOf("мм", "см", "дм", "км", "mm", "cm", "dm", "km")
    private val datesRe = Regex("[0-9\\s\\-−–]*")
    private val clockPreRe = Regex("(?<!\\p{L})(?:в|к|ко|до|с|от|около|после|на)$", RegexOption.IGNORE_CASE)
    /** "(1+x)": в скобках формула, а не слова и не годы жизни. */
    private fun formula(p: String) = p.dropLast(1).substringAfterLast('(', "").let { s -> s.any { it in "+-−=*/·" } && !datesRe.matches(s) && !s.contains(Regex("\\p{L}{4}")) }

    /** Чем заменить `<sup>` с числом или знаком сноски после текста [pre]: "" - номер сноски, его не читаем; "²" - степень;
     *  null - оставить как есть. Правила сверены с надстрочными библиотеки (376 книг): после слова от четырех букв, года и
     *  знака конца фразы это сноска, после 1-3 букв ("м", "км") и короткого числа - степень. */
    private val scriptRe = Regex("(?=.*[a-zA-Zα-ω])[a-zA-Zα-ω0-9+\\-−–()/·*., ]{1,16}"); private val lonerRe = Regex("(?:^|[^\\p{L}'’])(?:[a-zA-Z]?[a-zα-ω]|[A-Z])$")
    private val bigRe = Regex("(?:^|[^\\p{L}])(?:log|lim|max|min|sup|inf)$|[∑∏∫⋃⋂]$")
    /** Индекс и показатель русским словом: "m<sub>в</sub>", "2<sup>уровень</sup>". */
    private val cyrScriptRe = Regex("[а-яё]{1,12}(?:\\s?[+−–-]\\s?[0-9]+)?")
    private val productRe = Regex("(?:^|[^\\p{L}'’])[a-zA-Zα-ω]{1,3}$")
    private val notPowerRe = Regex("th|st|nd|rd|TM|SM|R|C|[a-e*]", RegexOption.IGNORE_CASE)
    /** Показатель и индекс буквами: "e<sup>ix</sup>" - "e^(ix)", "x<sub>i</sub>" - "xᵢ". Только у буквы или их произведения ("Ae"), показатель - еще у числа и скобки. */
    private fun letterScript(pre: String, t: String, spaced: Boolean, sub: Boolean, next: String): String? {
        // "P<sub>2</sub>" - "P₂", а "H<sub>2</sub>O" и "CO<sub>2</sub>" читаются как были
        if (sub && !spaced && t.length < 4 && t.all { it in '0'..'9' } && (bigRe.containsMatchIn(pre) || lonerRe.containsMatchIn(pre) && next.firstOrNull()?.isLetter() != true)) return MathMl.low(t)
        if (!spaced && cyrScriptRe.matches(t) && (if (sub) pre.last().let { it in 'a'..'z' || it in 'A'..'Z' } && lonerRe.containsMatchIn(pre) else t.length > 3 && pre.last().isDigit() && pre.takeLast(24).any { it in "=×·*+" }))
            return if (sub) MathMl.low(t) else MathMl.up(t)
        if (spaced || pre.isEmpty() || !scriptRe.matches(t)) return null
        val letter = lonerRe.containsMatchIn(pre) || sub && bigRe.containsMatchIn(pre)
        if (!letter && (sub || !(pre.last().isDigit() || productRe.containsMatchIn(pre) || pre.last() == ')' && formula(pre)) || notPowerRe.matches(t))) return null
        if (!sub && (t == "TM" || t == "R" || t == "th")) return null
        return if (sub) MathMl.low(t) else if (supNRe.matches(t)) superscript(t) else MathMl.up(t)
    }
    private fun supText(pre: String, t: String, spaced: Boolean, next: String): String? {
        val p = pre.trimEnd(); val minus = supMinusRe.matches(t)
        if (p.isNotEmpty() && t.length > 2 && t[0] in "[{" && EpubNotes.mark(t) != null) return ""   // "[2]" бывает только сноской
        if (p.isNotEmpty() && !spaced && supNRe.matches(t) && (p.last().isDigit() || p.last() == ')' || p.takeLastWhile { it.isLetter() }.length in 1..2)) return superscript(t)
        if (p.isEmpty() || !minus && !supNoteRe.matches(t)) return null
        val num = t[0].isDigit(); val end = p.last()
        // "12<sup>1</sup>/2": дробь, а не номер
        if (num && (spaced || end.isDigit()) && fracRe.matches(next)) return if (spaced) null else " $t"
        if (spaced && next.firstOrNull()?.isLetter() == true) return null   // изотоп: "и <sup>18</sup>O"
        val bare = if (end == ')') p.dropLast(1) else p
        val w = bare.takeLastWhile { it.isLetter() }; val word = w.length
        val d = bare.takeLastWhile { it in '0'..'9' }; val digits = d.length; val n = d.toIntOrNull() ?: 0
        val power = t == "2" || t == "3"
        val clock = next.trimStart().firstOrNull().let { it == null || it !in "=×+" } && digits in 1..2 && n <= 24 && t.length == 2 && bare.dropLast(digits).lastOrNull().let { it == null || it !in ",.·×" && !it.isLetter() } &&
            (t == "00" || t[1] in "05" && t < "60" && n != 2 && n != 10 && (t == "30" || clockPreRe.containsMatchIn(bare.dropLast(digits).trimEnd())))   // "3<sup>10</sup>" - степень, "в 3<sup>10</sup>" - время
        return when {
            minus -> if (!spaced && end != ')' && (word in 1..3 || digits in 1..3)) superscript(t) else null
            end in ".,!?…»”\":;]}" || word >= 4 -> ""
            digits >= 4 -> if (power && !spaced && n !in 1100..2100) superscript(t) else ""   // 1000², а "в 1941²" - сноска у года
            end == ')' -> if (power && word + digits > 0 || num && t != "1" && formula(p)) superscript(t) else ""
            word == 0 && digits == 0 || !num || spaced -> null
            t == "1" && !lawRe.containsMatchIn(p.takeLast(60)) -> ""   // степени 1 не бывает, а "ст. 264¹ УК" - своя статья
            clock -> ":$t"                       // 9<sup>30</sup> - время
            word in 2..3 && !power && !(t.length == 1 && w in units) -> ""
            else -> superscript(t)
        }
    }

    private class ParaBuilder {
        val sb = StringBuilder(); var sp = false
        val spans = ArrayList<StyleSpan>(); val notes = ArrayList<NoteRef>(); val open = ArrayList<Open>()
        private var cells = 0; private val sups = ArrayList<Pair<Int, Boolean>>(); private var glue = false
        fun text(s: String) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (isSpace(c)) { sp = true; i++; continue }
                var j = i + 1; while (j < s.length && !isSpace(s[j])) j++   // слово целиком: книга - миллион символов
                if (glue && c in ".,!?…;:)»") sp = false
                glue = false
                if (cells > 0) { if (sb.isEmpty()) cells-- else if (sb.last() !in ".,;:!?…") sb.append(','); repeat(cells) { sb.append('\t') } } else if (sp && sb.isNotEmpty()) sb.append(' ')
                for (o in open) if (o.start < 0) o.start = sb.length
                cells = 0; sp = false; sb.append(s, i, j); i = j
            }
        }
        private fun isSpace(c: Char) = c == ' ' || c !in 'а'..'я' && c.isWhitespace()
        /** Началась ячейка таблицы, на [n] столбцов правее прошлой: перед ее текстом будет запятая, если в строке уже что-то есть, и по
         *  табуляции на столбец. Голосу табуляция - пробел, на странице по ней равняются столбцы (reader/TableRows). */
        fun cell(n: Int = 1) { cells += n }

        fun supOpen() { sups += sb.length to sp }
        /** [next] - текст сразу за </sup>. Надстрочное внутри ссылки на сноску остается меткой. */
        fun supClose(next: String, sub: Boolean = false) {
            val (a, supSp) = sups.removeLastOrNull() ?: return
            if ( a >= sb.length || open.any { it.href != null } || notes.any { it.at > a }) return
            val pre = sb.substring(maxOf(0, a - 80), a); val t = sb.substring(a).trim()
            val r = letterScript(pre, t, supSp, sub, next)?.let { if (!it.endsWith(MathMl.END)) it else it.dropLast(1) + if (next.firstOrNull()?.isLetterOrDigit() == true) " " else "" } ?: (if (sub) null else supText(sb.substring(0, a), t, supSp, next)) ?: return
            sb.setLength(a)
            // номер выпал: пробелы вокруг него не должны оторвать следующий знак ("своими» 22 ." -> "своими».")
            if (r.isEmpty()) { sp = sp || supSp; glue = true }
            for (o in open) if (o.start >= a) o.start = if (r.isEmpty()) -1 else a
            spans.removeAll { it.start >= a }
            for (i in spans.indices) if (spans[i].end > a) spans[i] = spans[i].copy(end = a)
            sb.append(r)
        }
        fun close(name: String) {
            val i = open.indexOfLast { it.tag == name }; if (i < 0) return
            val o = open.removeAt(i)
            if (o.start < 0 || sb.length <= o.start) return
            if (o.style != null) spans += StyleSpan(o.start, sb.length, o.style)
            if (o.href != null) notes += NoteRef(sb.length, o.href, sb.substring(o.start, sb.length))
        }
    }

    private class Fb2Walker(private val tokens: Tokens, private val notesMode: Boolean) {
        val chapters = ArrayList<Chapter>(); val refs = ArrayList<ImageRef>()
        val marked = HashSet<String>()   // id из ссылок type="note"
        val notes = LinkedHashMap<String, MutableList<Para>>()
        private val containers = ArrayList<String>()
        private val sections = ArrayList<String?>()
        private var cur = ArrayList<Para>(); private val curTitle = ArrayList<String>(); private var level = 0
        private var pb: ParaBuilder? = null; private var pbTag = ""; private var pbAt = 0
        private val pics = ArrayList<ImageRef>()   // картинки внутри открытого абзаца: встанут за ним, фразу не рвут

        /** Вместо тега у абзаца из текста, который стоит без <p>; кончается перед любым блоком [blocks]. */
        private val BARE = "#"
        private val blocks = setOf("section", "title", "epigraph", "poem", "stanza", "cite", "p", "v", "subtitle", "text-author", "table", "tr", "td", "th", "empty-line", "date", "annotation")

        private fun show(r: ImageRef) { refs += r; cur += Para(ParaKind.IMAGE, "", emptyList(), emptyList(), 0) }

        private fun flush() {
            if (cur.isNotEmpty() || curTitle.isNotEmpty()) chapters += Chapter(curTitle.joinToString(" "), cur, level)
            cur = ArrayList(); curTitle.clear(); level = sections.size
        }

        private fun emit(kind: ParaKind, raw: String, styles: List<StyleSpan>, nt: List<NoteRef>) {
            val text = noArrow(raw, notesMode)
            if (text.isEmpty()) return
            if (notesMode) {
                if (containers.contains("title")) return
                val id = sections.lastOrNull { it != null } ?: return
                notes.getOrPut(id) { ArrayList() } += splitPara(ParaKind.TEXT, text, styles, nt)
                return
            }
            if (kind == ParaKind.TITLE && containers == listOf("title") && curTitle.sumOf { it.length } < 300) curTitle += text   // незакрытый <title> забрал бы весь раздел
            if (nt.isEmpty() && isScene(text)) { if (cur.lastOrNull()?.kind != ParaKind.SCENE) cur += SCENE; return }
            cur += splitPara(kind, text, styles.sortedBy { it.start }, nt)
        }

        /** Конец открытого абзаца: по своему тегу или там, где он уже не может продолжаться (нет </tr>, </p>). */
        private fun endPara() {
            val b = pb ?: return; pb = null
            val kind = when (pbTag) {
                "subtitle" -> ParaKind.SUBTITLE
                "text-author" -> ParaKind.AUTHOR
                else -> when (containers.lastOrNull()) { "title" -> ParaKind.TITLE; "epigraph" -> ParaKind.EPIGRAPH; "poem" -> ParaKind.POEM; "cite" -> ParaKind.CITE; else -> ParaKind.TEXT }
            }
            emit(kind, b.sb.toString(), b.spans, b.notes)
            pics.forEach(::show); pics.clear()
        }

        private fun nextIsTitle(i: Int): Boolean {
            var j = i + 1
            while (j < tokens.size && !tokens[j].startsWith("<") && tokens[j].isBlank()) j++
            return j < tokens.size && tokens[j].startsWith("<title")
        }

        fun run() {
            for ((i, t) in tokens.withIndex()) {
                if (i and 1023 == 0) checkStop()
                if (!t.startsWith("<")) {
                    // текст прямо в разделе или заголовке, без <p>: абзац до следующего блока
                    if (pb == null && (sections.isNotEmpty() || containers.isNotEmpty()) && t.any(Char::isLetterOrDigit)) { pb = ParaBuilder(); pbTag = BARE; pbAt = i }
                    pb?.text(unent(t)); continue
                }
                val name = nameOf(t) ?: continue
                val closing = t.startsWith("</"); val selfClosing = t.endsWith("/>")
                if (pbTag == BARE && name in blocks) endPara()
                if (name == "section" || pbTag == "tr" && (name == "table" || name == "tr" && !closing)) endPara()
                if (name == "section") containers.clear()   // незакрытый заголовок или цитата дальше раздела не идут
                when (name) {
                    "section" -> if (closing) { if (sections.isNotEmpty()) sections.removeAt(sections.size - 1) } else {
                        if (!notesMode && (sections.isEmpty() || nextIsTitle(i))) { flush() }
                        if (!selfClosing) sections += idRe.find(t)?.groupValues?.get(1)
                    }
                    "title", "epigraph", "poem", "cite" -> if (!selfClosing) {
                        if (closing) { val k = containers.lastIndexOf(name); if (k >= 0) containers.subList(k, containers.size).clear() } else containers += name
                    }
                    // строка таблицы - один абзац, ячейки через запятую; td без tr - абзац сам по себе
                    "p", "v", "subtitle", "text-author", "td", "th", "tr" -> if (pb != null && pbTag == "tr" && name != "tr") {
                        if (!closing) pb?.run { if (name == "p") text(" ") else cell() }
                    } else if (closing) {
                        // закрылся вложенный абзац, наш еще идет
                        if (pbTag == name) { if (elemEnd(tokens, pbAt) > i) pb?.text(" ") else endPara() }
                    } else if (!selfClosing) {
                        if (pb != null && pbTag == name && elemEnd(tokens, pbAt) < 0) endPara()   // прежний абзац не закрыт вовсе
                        if (pb == null) { pb = ParaBuilder(); pbTag = name; pbAt = i } else if (pbTag == name) pb?.text(" ")
                    }
                    "br" -> pb?.text(" ")
                    "sup" -> if (closing) pb?.supClose(peek(tokens, i)) else if (!selfClosing) pb?.supOpen()
                    "sub" -> if (closing) pb?.supClose(peek(tokens, i), sub = true) else if (!selfClosing) pb?.supOpen()
                    "emphasis", "em", "i", "strong", "b" -> pb?.let { b ->
                        if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, if (name in setOf("strong", "b")) Style.BOLD else Style.ITALIC, null)
                    }
                    "a" -> pb?.let { b ->
                        if (closing) b.close(name) else if (!selfClosing) b.open += Open(name, null, hrefRe.find(t)?.groupValues?.get(1)?.takeIf { it.startsWith("#") }?.drop(1)?.also { if (noteLinkRe.containsMatchIn(t)) marked += it }, hrefRe.find(t)?.value?.contains('#') == true)
                    }
                    "image" -> if (!closing) {
                        val r = ImageRef(hrefRe.find(t)?.groupValues?.get(1)?.let(::binKey) ?: "", altOf(t))
                        if (notesMode) { val b = pb; if (r.spokenAlt().isEmpty() && inLink(b)) Unit else if (b != null) b.text(" ${noteAlt(r)} ") else emit(ParaKind.TEXT, noteAlt(r), emptyList(), emptyList()) }   // в сноске картинке места нет, остается подпись или слово
                        else if (pb?.sb?.isEmpty() != false) show(r) else pics += r
                    }
                }
            }
            endPara()
            if (!notesMode) flush()
        }
    }
}
