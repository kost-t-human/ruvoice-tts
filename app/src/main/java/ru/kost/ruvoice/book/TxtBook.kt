package ru.kost.ruvoice.book

import java.io.Reader

/** Вид абзаца txt. TITLE - начало главы, SCENE - смена сцены, текст пустой. */
enum class TxtKind { TEXT, TITLE, POEM, SCENE }

/** [level] - вложенность заголовка с нуля, бывает только у markdown. */
class TxtPara(val kind: TxtKind, val text: String, val level: Int = 0)

/**
 * Сырой txt -> абзацы. Файл бывает нарезан на строки по 60-80 знаков, с отступами или пустыми строками между абзацами, с
 * переносами слов, номерами страниц и колонтитулами: вслух все это слышно. Правила смотрят на файл целиком (ширина строк,
 * где стоят отступы), а не на одну строку. Где уверенности нет, текст остается как был.
 */
object TxtBook {
    /** [isWord] - есть ли слово (строчными) в словаре: перенос в слове склеивается, только если слитное слово нашлось в книге или в нем. */
    fun parse(text: String, markdown: Boolean = false, isWord: (String) -> Boolean = { false }): List<TxtPara> = parse(text.reader(), markdown, isWord)

    /** То же прямо из файла: текст целиком в памяти не лежит. [BookError] TOO_BIG, если не поместятся и абзацы. */
    fun parse(src: BookCharset.Source, markdown: Boolean = false, isWord: (String) -> Boolean = { false }): List<TxtPara> {
        BookCharset.fits(src, 4)
        // много коротких строк тяжелее своих знаков, заранее этого не видно
        return try { parse(src.reader(), markdown, isWord) } catch (e: OutOfMemoryError) { throw BookError(BookError.Reason.TOO_BIG, "txt") }
    }

    private fun parse(r: Reader, markdown: Boolean, isWord: (String) -> Boolean): List<TxtPara> {
        val lines = split(r); despace(lines, isWord)
        if (markdown) return Markdown(lines).parse()
        dropPages(lines)
        lines.removeAll { it.gone }
        return if (lines.isEmpty()) emptyList() else Paragraphs(lines, isWord).build()
    }

    // ---------- строки ----------

    /** Непустая строка. [len] - длина с отступом, [gap] - пустых строк перед ней, [page] - перед ней граница страницы. */
    internal class Line(var s: String, val indent: Int, var gap: Int, var page: Boolean) {
        val len = indent + s.length
        /** Номер страницы или колонтитул. */
        var gone = false
        /** Два пробела в конце: перенос строки в markdown. */
        var hard = false
        val last: Char get() = s[s.length - 1]
    }

    private const val SHY = '\u00AD'
    private fun space(c: Char) = c <= ' ' || c == '\u00A0' || c == '\u3000' || c in '\u2000'..'\u200A' || c == '\u202F'
    private fun junk(c: Char) = c == SHY || c == '\u200B' || c == '\uFEFF' || c == '\u2060' || c < ' ' && c != '\t' || c == '\u00AC' || c in '\uFF10'..'\uFF5A' || c == '\uFFFE' || c == '\uFFFF'

    private fun ends(c: Char) = c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' || c == '\u0000' || c == '\u2028' || c == '\u2029' || c == '\u0085'

    private fun split(r: Reader): MutableList<Line> {
        val out = ArrayList<Line>(); var gap = 0; var page = false
        var b = CharArray(1 shl 16); var a = 0; var n = 0; var eof = false   // текущая строка начинается в a, прочитано до n
        fun more(): Boolean {
            if (eof) return false
            if (a > 0) { System.arraycopy(b, a, b, 0, n - a); n -= a; a = 0 } else if (n == b.size) b = b.copyOf(n * 2)
            val k = r.read(b, n, b.size - n); if (k < 0) eof = true else n += k
            return k >= 0
        }
        while (a < n || more()) {
            if (out.size and 1023 == 0) checkStop()
            var len = 0; var dirty = false
            while (a + len < n || more()) { val c = b[a + len]; if (ends(c)) break; if (junk(c)) dirty = true; len++ }
            val end = if (a + len < n) b[a + len] else '\n'; val last = a + len >= n
            val s = if (dirty) clean(b, a, a + len).toCharArray() else null; val src = s ?: b; var x = if (s != null) 0 else a; var y = s?.size ?: (a + len); var indent = 0; val full = y
            while (x < y && space(src[x])) { indent += if (src[x] == '\t') 4 else 1; x++ }
            while (y > x && space(src[y - 1])) y--
            if (x < y) { out += Line(String(src, x, y - x), indent, if (out.isEmpty()) 0 else gap, page).also { it.hard = full - y >= 2 }; gap = 0; page = false } else if (end != '\u000C') gap++
            if (end == '\u000C') page = true
            a += len; if (last) break
            if (end == '\r' && (a + 1 < n || more()) && a + 1 < n && b[a + 1] == '\n') a++
            a++
        }
        return out
    }

    /** Без невидимых и управляющих знаков; знак переноса остается только последним в строке: он про склейку со следующей. */
    private fun clean(t: CharArray, a: Int, b: Int): String {
        val sb = StringBuilder(b - a); var end = b; while (end > a && space(t[end - 1])) end--
        for (i in a until end) {
            val c = t[i]
            if (c == '\u00AC') { val l = i > a && t[i - 1].isLetter(); if (l && i == end - 1) sb.append(SHY) else if (!(l && i + 1 < end && t[i + 1].isLetter())) sb.append(c) }
            else if (c == SHY) { if (i == end - 1 && sb.isNotEmpty() && sb.last().isLetter()) sb.append(c) }
            else if (c in '\uFF10'..'\uFF5A') sb.append(if (c.isLetterOrDigit()) c - 0xFEE0 else c)
            else if (!junk(c)) sb.append(c)
        }
        return sb.toString()
    }

    // ---------- разрядка ----------

    /** "п р и м е р" -> "пример". От четырех одиночных букв через один пробел. Слова в разрядке должны стоять через два пробела,
     *  но бывают и через один ("Н а м о р е"), тогда их делят слова самой книги. Длинный ряд, который не разделился, не трогаем. */
    private fun despace(ls: List<Line>, isWord: (String) -> Boolean) {
        val words by lazy { HashSet<String>().also { set -> for (l in ls) { var a = -1; val s = l.s; for (i in 0..s.length) if (i < s.length && s[i].isLetter()) { if (a < 0) a = i } else if (a >= 0) { if (i - a in 2..24) set += s.substring(a, i).lowercase(); a = -1 } } } }
        for (l in ls) {
            val s = l.s; var sb: StringBuilder? = null; var i = 0; var from = 0
            while (i + 6 < s.length) {
                if (!(space(s[i + 1]) && s[i].isLetter() && (i == 0 || !s[i - 1].isLetterOrDigit()))) { i++; continue }
                var e = i   // последняя буква ряда
                while (e + 2 < s.length && space(s[e + 1]) && s[e + 2].isLetter() && (e + 3 == s.length || !s[e + 3].isLetterOrDigit()) && !(s[e].isLowerCase() && s[e + 2].isUpperCase())) e += 2
                if (spaced(s, i, e)) {
                    val w = String(CharArray((e - i) / 2 + 1) { s[i + it * 2] })
                    solid(w) { it in words || isWord(it) }?.let { t -> val out = sb ?: StringBuilder().also { sb = it }; out.append(s, from, i).append(t); from = e + 1 }
                }
                i = maxOf(e, i + 1)
            }
            sb?.let { l.s = oneSpace(it.append(s, from, s.length).toString()) }
        }
    }

    private fun solid(w: String, known: (String) -> Boolean): String? {
        val low = w.lowercase(); if (w.length <= 24 && known(low)) return w
        if (w.length <= 300) {
            // самое крупное деление на известные слова
            val best = IntArray(w.length + 1) { -1 }; val back = IntArray(w.length + 1); best[0] = 0
            for (e in 1..w.length) for (a in maxOf(0, e - 24) until e) {
                val v = if (best[a] < 0) -1 else best[a] + (e - a) * (e - a)
                if (v > best[e] && (if (e - a == 1) low[a] in "авикосуя" else known(low.substring(a, e)))) { best[e] = v; back[e] = a }
            }
            val cuts = if (best[w.length] > 0) generateSequence(w.length) { back[it] }.takeWhile { it > 0 }.toList().asReversed() else emptyList()   // концы слов
            // из одних коротких слов ("с о ва") складывается что угодно; "Улава" - скорее имя, чем "у лава"
            val real = cuts.indices.any { cuts[it] - (if (it > 0) cuts[it - 1] else 0) >= 3 } && !(w.length <= 14 && w[0].isUpperCase() && w[1].isLowerCase() && cuts[0] == 1)
            if (real) { val sb = StringBuilder(w); for (n in cuts.size - 2 downTo 0) sb.insert(cuts[n], ' '); return sb.toString() }
        }
        headWords.firstOrNull { low.startsWith(it) && low.length > it.length + 2 }?.let { return w.substring(0, it.length) + " " + w.substring(it.length) }
        return w.takeIf { it.length <= 14 }
    }
    private val headWords = listOf("глава", "часть", "книга")

    private fun spaced(s: String, a: Int, b: Int): Boolean {
        if (b - a < 6) return false
        var row = true; var small = true; var upper = true; var lower = true   // подряд по алфавиту или одинаковые; одни слова из буквы; регистр
        for (k in a..b step 2) {
            val c = s[k]
            if (k > a && c - s[k - 2] !in 0..1) row = false
            if (c !in "аикосувжябАИКОСУВЖЯБiIaA") small = false
            if (k > a) { if (c.isLowerCase()) upper = false else lower = false }
        }
        // "а в б г" - ответы теста вразбивку, а не слово
        val abc = (a..b step 2).map { s[it].lowercaseChar() }.sorted(); if (abc[0] == 'а' && abc.indices.all { abc[it] == 'а' + it }) return false
        return !row && (upper && s[a].isUpperCase() || lower && !small)
    }

    internal fun oneSpace(s: String): String {
        if ("  " !in s) return s
        val sb = StringBuilder(s.length); for (c in s) if (c != ' ' || sb.isEmpty() || sb.last() != ' ') sb.append(c)
        return sb.toString()
    }

    // ---------- номера страниц и колонтитулы ----------

    /** Число строки из одного номера ("12", "- 12 -", "[12]", "стр. 12"), -1 - не номер. */
    private fun number(s: String): Int {
        if (s.length > 12) return -1
        val t = s.trim { it in " -–—[]().*•|~" }.removePrefix("стр").removePrefix("Стр").removePrefix("с.").trimStart('.', ' ')
        return if (t.length in 1..4 && t.all { it in '0'..'9' }) t.toInt() else -1
    }

    /**
     * Номера страниц и колонтитулы помечаются [Line.gone]. Голое число опасно: в сотнях книг так стоят номера глав. Поэтому
     * нужны все признаки сразу: номера растут, стоят редко и не меньше трети их рвет фразу пополам.
     */
    private fun dropPages(ls: List<Line>) {
        // ключ колонтитула -> его строки; у "Война и мир 57" ключ без числа, само число в nums
        val nums = IntArray(ls.size) { -1 }; val groups = HashMap<String, MutableList<Int>>()
        // сначала грубый счет повторов по хешу: в большой книге список на каждую строку занял бы десятки мегабайт
        val seen = ByteArray(1 shl 20); fun slot(s: String) = s.hashCode().let { it xor (it ushr 15) } and seen.size - 1
        for (l in ls) if (l.s.length <= 80) slot(l.s).let { if (seen[it] < 4) seen[it]++ }
        for ((i, l) in ls.withIndex()) {
            if (l.s.length > 80) continue
            val n = number(l.s)
            if (n >= 0) { nums[i] = n; groups.getOrPut("") { ArrayList() } += i; continue }
            if (!l.s.any { it.isLetter() } || l.s.startsWith("—")) continue
            if (seen[slot(l.s)] >= 4 && !lowStart(l.s)) groups.getOrPut(l.s) { ArrayList() } += i   // со строчной - хвост слова: "ска-" + "зал:"
            val a = l.s.takeWhile { it in '0'..'9' }; val b = l.s.takeLastWhile { it in '0'..'9' }; val d = if (a.isNotEmpty()) a else b
            if (d.length !in 1..4 || a.length == l.s.length) continue
            val rest = (if (a.isNotEmpty()) l.s.drop(a.length) else l.s.dropLast(b.length)); val key = rest.trim(' ', '.', '—', '-', '|')
            if (key.length < 3 || rest == key) continue
            nums[i] = d.toInt(); groups.getOrPut("$key\u0000") { ArrayList() } += i
        }
        val cand = groups.filter { it.value.size >= 4 }; if (cand.isEmpty()) return
        val maybe = BooleanArray(ls.size); for (g in cand.values) for (i in g) maybe[i] = true
        // ближайший настоящий текст до и после, сколько знаков книги до строки
        val prev = IntArray(ls.size); val next = IntArray(ls.size); val pos = IntArray(ls.size); var k = -1; var sum = 0
        for (i in ls.indices) { prev[i] = k; pos[i] = sum; sum += ls[i].s.length; if (!maybe[i]) k = i }
        k = -1; for (i in ls.indices.reversed()) { next[i] = k; if (!maybe[i]) k = i }
        fun cuts(i: Int): Boolean { val p = prev[i]; val q = next[i]; return p >= 0 && q >= 0 && !ended(ls[p].s) && ls[p].last !in ":;" && (lowStart(ls[q].s) || hyphenEnd(ls[p].s)) }
        fun byNumber(i: Int) = i > 0 && ls[i - 1].gone || i + 1 < ls.size && ls[i + 1].gone || ls[i].page
        fun noise(g: List<Int>): Boolean {
            if (g.size < 4 || g.count(::cuts) * 3 < g.size) return false
            return (1 until g.size).map { pos[g[it]] - pos[g[it - 1]] }.sorted()[(g.size - 1) / 2] >= 500
        }
        for ((key, g) in cand) if (key.isEmpty() || key.endsWith("\u0000")) for (c in chains(g, nums)) if (noise(c)) for (i in c) ls[i].gone = true
        // Повтор строки без числа ("Технические характеристики" у каждого танка) - колонтитул, только если он рядом с номером
        // страницы или рвет длинную строку. Сам заголовок, с которого он списан, стоит на своем месте и фразу не рвет.
        val heads = cand.filter { (key, g) -> key.isNotEmpty() && !key.endsWith("\u0000") && noise(g) && (g.count(::byNumber) * 2 > g.size || g.count { cuts(it) && ls[prev[it]].len >= 40 } * 3 >= g.size) }
        val near = heads.values.map { g -> g.filterIndexed { n, i -> n > 0 || cuts(i) || byNumber(i) } }
        for (g in near) for (i in g) ls[i].gone = true
        var cut = false
        for (l in ls) if (l.gone) cut = true else { if (cut) { l.page = true; l.gap = 0 }; cut = false }
    }

    /** Ряды растущих чисел с шагом до 3 (страница без номера, четные и нечетные отдельно), от четырех членов. */
    private fun chains(g: List<Int>, nums: IntArray): List<List<Int>> {
        val end = HashMap<Int, ArrayList<Int>>(); val out = ArrayList<List<Int>>()
        for (i in g) {
            val v = nums[i]; val at = (1..3).firstOrNull { end.containsKey(v - it) }
            val c = if (at == null) ArrayList() else end.remove(v - at)!!
            c += i; end.put(v, c)?.let { out += it }
        }
        return (out + end.values).filter { it.size >= 4 }
    }

    // ---------- знаки ----------

    private const val CLOSERS = "»”\"')]"
    /** Фраза закончена: точка, вопрос, многоточие, в том числе перед кавычкой или скобкой. */
    internal fun ended(s: String): Boolean { var i = s.length - 1; while (i > 0 && s[i] in CLOSERS) i--; return s[i] in ".!?…" }
    internal fun lowStart(s: String): Boolean { var i = 0; while (i < s.length - 1 && s[i] in "«“\"([„") i++; return s[i].isLowerCase() }
    /** "сло-": буква или цифра перед дефисом. */
    internal fun hyphenEnd(s: String) = s.length > 1 && (s.last() == '-' || s.last() == '\u2010' || s.last() == SHY) && s[s.length - 2].isLetterOrDigit()
    internal fun isDash(s: String) = s[0] == '—' || s[0] == '–' || s[0] == '-' && s.length > 1 && s[1] == ' '

    /** Строка-разделитель: звездочки и украшения либо не меньше трех одинаковых линий. Одно тире, "..." и "!!!" - текст. */
    internal fun isScene(s: String): Boolean {
        if (s.length > 120 || s == "•") return false
        var star = false; var bars = 0
        for (c in s) if (c in "*∗⁎✱✲✳★☆⁂♦◊❖•") star = true else if (c in "—–-=_~+#") bars++ else if (!space(c) && c != '|') return false
        return star || bars >= 3
    }

    // ---------- абзацы ----------

    /** Ширина нарезки: [w] знаков (0 - абзац на строку), [slack] - на сколько строки недобирают до нее. */
    private class Wrap(val w: Int, val slack: Int)

    private class Paragraphs(private val ls: List<Line>, isWord: (String) -> Boolean) {
        private val hyphens = Hyphens(isWord)
        private val none = Wrap(0, 0)
        private val low = BooleanArray(ls.size) { lowStart(ls[it].s) && !isItem(ls[it].s) }
        private val open = BooleanArray(ls.size) { !ended(ls[it].s) }
        private val scene = BooleanArray(ls.size) { isScene(ls[it].s) }
        private val head = Array(ls.size) { if (scene[it]) null else headWord(ls[it].s) }
        private val zones = zones()
        private val wrapped = zones.any { it.w > 0 }
        private val loose = loose()
        /** Наименьший частый отступ строк; больше его - начало абзаца. Самый частый не годится: в диалогах с отступа начинается почти все. */
        private val base: Int
        /** Реплики в этом файле всегда отделены пустой строкой или отступом. */
        private val dashMarked: Boolean

        init {
            val tab = HashMap<Int, Int>(); for (l in ls) tab.merge1(l.indent)
            base = tab.filter { it.value * 10 >= ls.size }.keys.minOrNull() ?: tab.maxByOrNull { it.value }?.key ?: 0
            if (wrapped) {
                // пустая строка после каждой строки - не граница абзаца
                val g = (1 until ls.size).filter { sure(it) && zone(it).w > 0 }.map { ls[it].gap }.sorted()
                val extra = if (g.size < 5) 0 else g[g.size / 2]
                if (extra > 0) for (l in ls) l.gap = maxOf(0, l.gap - extra)
            }
            var all = 0; var marked = 0
            for (i in 1 until ls.size) if (isDash(ls[i].s) && !open[i - 1]) { all++; if (ls[i].gap > 0 || ls[i].indent > base) marked++ }
            dashMarked = all >= 5 && marked * 5 >= all * 4
        }
        private fun HashMap<Int, Int>.merge1(k: Int) { put(k, (get(k) ?: 0) + 1) }

        private fun zone(i: Int) = zones[i / ZONE]
        /** Строка [i] точно продолжает прошлую: та без конца фразы, эта со строчной. */
        private fun sure(i: Int) = low[i] && open[i - 1] && !scene[i - 1] && ls[i - 1].last !in ":;"
        private fun first(i: Int): Int { val s = ls[i].s; val e = s.indexOf(' '); return if (e < 0) s.length else e }

        /** Файл бывает склеен из разных: ширина своя у каждых 300 строк, если она там видна, иначе общая. */
        private fun zones(): List<Wrap> {
            val all = wrap(0, ls.size); val n = (ls.size + ZONE - 1) / ZONE
            if (n == 1) return listOf(all)
            return (0 until n).map { z ->
                val a = z * ZONE; val b = minOf(ls.size, a + ZONE); val own = if (b - a < 100) none else wrap(a, b)
                if (own.w > 0) own else if (all.w > 0 && (a until b).count { ls[it].len > all.w * 5 / 4 } * 4 > b - a) none else all
            }
        }

        /** Нарезка видна по строкам, которые точно продолжаются: они упираются в одну ширину, следующее слово не влезло бы. */
        private fun wrap(a: Int, b: Int): Wrap {
            val n = b - a; if (n < 8) return none
            val w = IntArray(n) { ls[a + it].len }.also { it.sort() }[((n - 1) * 0.98).toInt()]
            if (w !in 30..200) return none
            val rest = ArrayList<Int>(); for (i in a + 1 until b) if (sure(i)) rest += w - (ls[i - 1].len + 1 + first(i))
            if (rest.size < maxOf(4, n / 12) || rest.count { it <= w / 10 } * 10 < rest.size * 7) return none
            rest.sort()
            return Wrap(w, (rest[(rest.size - 1) * 9 / 10] + 1).coerceIn(0, w * 15 / 100))
        }

        /** Прошлая строка упирается в ширину: слово отсюда туда не влезло бы. */
        private fun full(i: Int): Boolean { val z = zone(i); val p = ls[i - 1]; return p.len + 1 + first(i) > z.w - z.slack && p.len <= z.w * 5 / 4 }

        /**
         * Склейки без ширины: фраза оборвана, следующая строка со строчной. Одна такая - порванный абзац. Несколько подряд - словарь
         * или стихи без точек, их не трогаем, если только строки не нарезаны ровно в этом месте.
         */
        private fun loose(): BooleanArray {
            val out = BooleanArray(ls.size)
            for (i in 1 until ls.size) {
                val p = ls[i - 1]; val q = ls[i]; val w = zone(i).w
                out[i] = q.gap == 0 && low[i] && open[i - 1] && !scene[i - 1] && head[i - 1] == null && (if (w == 0) q.s[0].isLetter() && !q.s.startsWith("http") && p.len >= 40 && p.last !in ":;»\"" else p.len >= w / 2 && p.last !in ":;" && !full(i))
            }
            var a = 1
            while (a < ls.size) {
                if (!out[a]) { a++; continue }
                var b = a; var max = 0; while (b < ls.size && out[b]) { max = maxOf(max, ls[b - 1].len); b++ }
                if (b - a > 1 && !(a until b).all { ls[it - 1].len + 1 + first(it) > max * 9 / 10 })
                    // строка длиннее 120 знаков - не стих, а без тире после первых слов и не статья словаря: проза, порванная дважды
                    for (i in a until b) out[i] = b - a <= 3 && ls[i - 1].len > 120 && ls[i].s.take(60).let { " — " !in it && " – " !in it && " - " !in it }
                a = b
            }
            // граница страницы сама объясняет разрыв
            for (i in 1 until ls.size) if (ls[i].page && ls[i].gap == 0 && low[i] && open[i - 1] && ls[i].s[0].isLetter() && ls[i - 1].last !in ":;»\"") out[i] = true
            return out
        }

        /** Склеить строку [i] с прошлой? */
        private fun joins(i: Int): Boolean {
            val p = ls[i - 1]; val q = ls[i]; val z = zone(i); val go = low[i] && open[i - 1]
            if (scene[i] || scene[i - 1] || head[i] != null && !open[i - 1] || head[i - 1] != null && !low[i]) return false
            if (q.gap == 0 && hyphenEnd(p.s) && q.s[0].isLetterOrDigit() && (z.w > 0 || p.last == SHY || low[i] || sameKind(p.s[p.s.length - 2], q.s))) return true
            if (z.w == 0) return loose[i]
            val full = full(i)
            if (q.gap > 0) return go && full && p.last !in ":;"
            if (low[i]) return full || loose[i]
            if (!full) return false
            if (q.indent > base) return false
            if (isDash(q.s)) return open[i - 1] || lowStart(q.s.trimStart('—', '–', '-', ' ').ifEmpty { "—" }) || dashMarked
            return !(isItem(q.s) && p.last in ".;:")
        }

        /** "1941-" + "1945", "ПРОДОЛ-" + "ЖЕНИЕ". */
        private fun sameKind(c: Char, q: String) = c.isDigit() && q[0].isDigit() || c.isUpperCase() && q.length > 1 && q[0].isUpperCase() && q[1].isUpperCase()

        fun build(): List<TxtPara> {
            val join = BooleanArray(ls.size); val broken = BooleanArray(ls.size)   // broken: со стыком-переносом
            checkStop()
            for (i in 1 until ls.size) if (joins(i)) {
                join[i] = true
                if (hyphenEnd(ls[i - 1].s) && ls[i].s[0].isLetterOrDigit()) { broken[i] = true; if (ls[i - 1].last != SHY) hyphens.ask(tailWord(ls[i - 1].s), headOf(ls[i].s)) }
            }
            hyphens.scan(ls.asSequence().map { it.s })
            val starts = ls.indices.filter { !join[it] }; val heads = heads(starts, join)
            val out = ArrayList<TxtPara>(starts.size); val lines = ArrayList<Int>(starts.size)   // номер строки у абзаца из одной строки, иначе -1
            val sb = StringBuilder()
            for ((n, a) in starts.withIndex()) {
                val b = if (n + 1 < starts.size) starts[n + 1] else ls.size
                if (scene[a]) { if (out.lastOrNull()?.kind != TxtKind.SCENE) { out += TxtPara(TxtKind.SCENE, ""); lines += -1 }; continue }
                if (b == a + 1 && ls[a].last != SHY) { out += TxtPara(if (a in heads) TxtKind.TITLE else TxtKind.TEXT, if (zone(a).w > 0) oneSpace(ls[a].s) else ls[a].s); lines += a; continue }
                sb.setLength(0)
                for (i in a until b) {
                    val s = ls[i].s
                    if (broken[i]) {
                        val c = sb.last(); val g = if (c == SHY) "" else hyphens.glue(tailWord(ls[i - 1].s), headOf(s))
                        if (c == SHY || g != "-") sb.setLength(sb.length - 1); sb.append(if (g == "-") "" else g)
                    } else if (i > a) sb.append(' ')
                    sb.append(s)
                }
                if (sb[sb.length - 1] == SHY) sb.setLength(sb.length - 1)
                val t = sb.toString().let { if (zone(a).w > 0) oneSpace(it) else it }
                out += TxtPara(if (a in heads) TxtKind.TITLE else TxtKind.TEXT, t); lines += if (b == a + 1) a else -1
                if (b > a + 1) for (i in a until b) ls[i].s = ""   // строки ушли в абзац, большой книге их память нужна
            }
            return poems(out, lines)
        }

        /** Начала глав: строка сама себе абзац, и таких не меньше двух. Оглавление (заголовки подряд) главами не считается. */
        private fun heads(starts: List<Int>, join: BooleanArray): Set<Int> {
            // одна кириллическая "Х" - глава 10, если в книге есть другие римские числа
            if (head.count { it == "" } >= 2) for (i in ls.indices) if (ls[i].s == "Х" || ls[i].s == "Х.") head[i] = ""
            val at = starts.indices.filter { n -> val i = starts[n]; head[i] != null && (i + 1 == ls.size || !join[i + 1]) }
            if (at.size < 2) return emptySet()
            fun name(n: Int) = ls[starts[at[n]]].s.lowercase().replace(leaderRe, "").trimEnd('.', ' ')
            val later = HashSet<String>(); val again = BooleanArray(at.size)
            for (n in at.indices.reversed()) again[n] = !later.add(name(n))
            val bad = BooleanArray(at.size); var a = 0
            while (a < at.size) {
                // заголовки без текста между ними
                var b = a; while (b + 1 < at.size && at[b + 1] == at[b] + 1) b++
                val seen = HashSet<String>(); var from = b + 1; while (from > a && seen.add(head[starts[at[from - 1]]]!!)) from--
                if (from > a) {
                    val before = (a until from).map(::name).toSet(); val real = from - a < 2 || (from..b).all { name(it) in before }
                    for (n in a until (if (real) from else b + 1)) bad[n] = true
                }
                a = b + 1
            }
            // оглавление с названиями между заголовками: каждый повторится ниже, до следующего не больше двух строк
            a = 0
            while (a < at.size) {
                var b = a; while (b < at.size && again[b] && b + 1 < at.size && at[b + 1] - at[b] <= 3) b++
                if (b - a >= 3) for (n in a until b) bad[n] = true
                a = b + 1
            }
            val good = at.indices.filter { !bad[it] }; return if (good.size < 2) emptySet() else good.map { starts[at[it]] }.toSet()
        }

        /** Стихи: от четырех коротких строк подряд с заглавной, где строка часто обрывается без точки и часть их с запятой. */
        private fun poems(ps: MutableList<TxtPara>, lines: List<Int>): List<TxtPara> {
            fun fits(n: Int): Boolean {
                val i = lines[n]; if (i < 0 || ps[n].kind != TxtKind.TEXT) return false
                val s = ls[i].s; val w = zone(i).w
                return s.length in 6..60 && (w == 0 || s.length < w * 4 / 5) && !isDash(s) && s[0] !in '0'..'9' && ' ' in s && !isItem(s)
            }
            var a = 0
            while (a < ps.size) {
                // строфы через пустую строку - один стих, а одиночные строки между пустыми - проза
                var b = a
                while (b < ps.size && fits(b)) {
                    var e = b + 1; while (e < ps.size && fits(e) && ls[lines[e]].gap == 0) e++
                    if (e == b + 1 && (b > a || e < ps.size && fits(e))) break
                    b = e
                }
                val n = b - a
                if (n >= 4) {
                    val ss = ps.subList(a, b).map { it.text }; val soft = ss.count { !ended(it) && it.last() != ':' }; val comma = ss.count { it.last() in ",;—" }
                    if (ss.count { !it[0].isLowerCase() } * 4 >= n * 3 && soft * 5 >= n * 2 && comma * 5 >= n && comma < n) for (k in a until b) ps[k] = TxtPara(TxtKind.POEM, ps[k].text)
                }
                a = maxOf(b, a + 1)
            }
            return ps
        }
    }
    private const val ZONE = 300
    /** "Глава 1 ..... 25" в оглавлении. */
    private val leaderRe = Regex("[ .…]{3,}[0-9]{1,4}$")

    /** Буквы до дефиса в конце строки и первые буквы следующей. */
    private fun tailWord(s: String): String { val e = s.length - 1; var a = e; while (a > 0 && s[a - 1].isLetterOrDigit()) a--; return s.substring(a, e) }
    private fun headOf(s: String): String { var e = 0; while (e < s.length && s[e].isLetterOrDigit()) e++; return s.substring(0, e) }

    /** Пункт списка: "1.", "2)", "а)". */
    private fun isItem(s: String): Boolean {
        var i = 0; while (i < s.length && i < 4 && s[i].isLetterOrDigit()) i++
        return i in 1..3 && i + 1 < s.length && s[i + 1] == ' ' && (s[i] == ')' || s[i] == '.' && s[0] in '0'..'9')
    }

    // ---------- главы ----------

    private const val ORDINAL = "(?:(?:двадцать|тридцать|сорок|пятьдесят) )?(?:перв|втор|трет|четв[её]рт|пят|шест|седьм|восьм|девят|десят|[а-я]+надцат|двадцат|тридцат|сороков|пятидесят)(?:ая|ья|ый|ой|ий)"
    private val headRe = Regex("(глава|часть|книга|том|розділ|частина|раздзел|частка|chapter|part|book|volume)\\s+(?:[0-9]{1,4}|[ivxlcіхс]{1,8}|$ORDINAL|one|two|three|four|five|six|seven|eight|nine|ten)(?![\\p{L}\\p{N}])(.*)")
    private val soloRe = Regex("(пролог|эпилог|епілог|эпілог|prologue|epilogue)[.:]?")
    private val romanRe = Regex("(?=[IVXLC])C{0,3}(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})\\.?")
    private const val HEAD_STARTS = "гчктрп" + "эеcpbv"

    /** Слово заголовка главы ("глава", "пролог", "" у римского числа), null - строка не заголовок. После номера годится знак с
     *  названием или название с заглавной без точки: "Глава 2 солдат ушла в лес." - текст. */
    internal fun headWord(l: String): String? {
        if (l.length > 80 || !l[0].isUpperCase()) return null
        if (l.length <= 9 && isRoman(l)) return ""
        if (l[0].lowercaseChar() !in HEAD_STARTS) return null
        val s = l.lowercase()
        soloRe.matchEntire(s)?.let { return it.groupValues[1] }
        val m = headRe.matchEntire(s) ?: return null; val rest = l.takeLast(m.groupValues[2].length); val name = rest.trimStart()
        if (name.isEmpty()) return m.groupValues[1]
        val c = name[0]; val word = name.trimStart { !it.isLetterOrDigit() }
        val ok = if (c in ".:)—–-") !(word.isNotEmpty() && word[0].isLowerCase() && ended(l)) else (c.isUpperCase() || c in "«\"") && l.last() !in ".,;"
        return if (ok && l.last() !in ",;") m.groupValues[1] else null
    }

    private val afterNumberRe = Regex("^(?:[.,-][0-9]+)*[\\s\u00A0.:,)\u2014\u2013-]*[\\s\u00A0]")
    private val romanLike = Regex("[ivxlcіхс]+")

    /** Место пробела между номером и названием в заголовке "Глава 4. Хозяйка острова": с названия на странице начинается новая
     *  строка. null - номера или названия нет, "Книга 3 царств" и "Том С. Есенина" тоже целы. */
    internal fun headSplit(l: String): Int? {
        val m = headRe.matchEntire(l.lowercase()) ?: return null
        val rest = l.takeLast(m.groupValues[2].length); val number = l.dropLast(rest.length).drop(m.groupValues[1].length).trim()
        if (romanLike.matches(number.lowercase()) && !isRoman(number.uppercase())) return null
        val gap = afterNumberRe.find(rest)?.value ?: return null; val name = rest.drop(gap.length)
        val ok = name.any(Char::isLetterOrDigit) && (gap.trimEnd().lastOrNull().let { it != null && !it.isDigit() } || name[0].isUpperCase() || name[0] in "«\"“„")
        return if (ok) l.length - name.length - 1 else null
    }

    /** Римское число, в том числе кириллицей ("ХII"). Одна С, L или Х кириллицей - скорее буква. */
    private fun isRoman(l: String): Boolean {
        val r = l.replace('Х', 'X').replace('І', 'I').replace('С', 'C')
        return romanRe.matches(r) && (r.any { it in "IV" } || r == l && r.trimEnd('.') !in setOf("C", "L", "CC", "CCC") || r.length > 1 && 'X' in r)
    }
}

/**
 * Дефис на месте переноса слова: "по- вести" -> "повести", а "кто-то" остается. Слитное слово берется, только если оно
 * встречается в книге или его знает [isWord]. Порядок: [ask] про каждую пару, один [scan] по книге, потом [glue].
 */
internal class Hyphens(private val isWord: (String) -> Boolean) {
    private val wanted = HashSet<String>(); private val found = HashMap<String, Int>()
    private val mask = BooleanArray(1 shl 16)   // чтобы не строить строку на каждое слово книги

    fun ask(a: String, b: String) { val x = a.lowercase(); val y = b.lowercase(); for (w in arrayOf(x + y, "$x-$y")) if (wanted.add(w)) mask[w.hashCode() and 0xFFFF] = true }

    fun scan(texts: Sequence<String>) {
        if (wanted.isEmpty()) return
        for (s in texts) {
            var i = 0
            while (i < s.length) {
                if (!s[i].isLetter()) { i++; continue }
                val a = i; var part = i; var h = 0; var ph = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == '-' && i + 1 < s.length && s[i + 1].isLetter()) { hit(s, part, i, ph); h = h * 31 + '-'.code; ph = 0; part = i + 1 }
                    else if (c.isLetter()) { val k = low(c).code; h = h * 31 + k; ph = ph * 31 + k } else break
                    i++
                }
                hit(s, part, i, ph); if (part != a) hit(s, a, i, h)
            }
        }
    }
    private fun low(c: Char) = if (c in 'а'..'я') c else if (c in 'А'..'Я') c + 32 else c.lowercaseChar()
    private fun hit(s: String, a: Int, b: Int, h: Int) { if (mask[h and 0xFFFF]) s.substring(a, b).lowercase().let { if (it in wanted) found[it] = (found[it] ?: 0) + 1 } }

    /** Что поставить между частями: "" - слово целиком, "-" - дефис на месте, "- " - дефис и пробел ("двух- и трехэтажный"). */
    fun glue(a: String, b: String): String {
        val x = a.lowercase(); val y = b.lowercase()
        val whole = found[x + y] ?: 0; val cut = found["$x-$y"] ?: 0
        if (y == "и" || y == "или" && whole == 0 && !isWord(x + y)) return "- "   // но "устро-или" - слово
        if (x.isEmpty() || y.isEmpty() || !x.last().isLetter() || !y[0].isLetter()) return "-"
        if (b[0].isUpperCase() && a.last().isLowerCase()) return "-"
        if (y in particles && x in pronouns || x == "из" && (y == "за" || y == "под")) return "-"
        return if (whole > cut || cut == 0 && isWord(x + y)) "" else "-"   // в книге бывает случайное "бы-ло" при сотне "было"
    }

    companion object {
        private val particles = setOf("то", "либо", "нибудь", "таки", "ка")
        private val pronouns = ("кто что кого чего кому чему кем чем ком чём где куда откуда когда как какой какая какое какие какого каком какому каким какую каких какими " +
            "какою чей чья чьё чье чьи чьего чьей чьим чьих зачем почему отчего сколько все всё так то").split(' ').toSet()

        /** Переносы, застрявшие внутри абзацев fb2 и epub ("по- вести"): номер абзаца -> места "- ", которые надо вырезать. */
        fun inside(paras: List<String>, isWord: (String) -> Boolean): Map<Int, List<IntRange>> {
            val h = Hyphens(isWord); val spots = LinkedHashMap<Int, MutableList<IntRange>>()
            fun word(s: String, at: Int): Pair<String, String> { var a = at; while (a > 0 && s[a - 1].isLetter()) a--; var e = at + 2; while (e < s.length && s[e].isLetter()) e++; return s.substring(a, at) to s.substring(at + 2, e) }
            for ((n, s) in paras.withIndex()) {
                var i = s.indexOf("- ", 1)
                while (i > 0) { if (s[i - 1].isLetter() && i + 2 < s.length && s[i + 2].isLowerCase()) { spots.getOrPut(n) { ArrayList() } += i..i + 1; word(s, i).let { (a, b) -> h.ask(a, b) } }; i = s.indexOf("- ", i + 2) }
            }
            if (spots.isEmpty()) return emptyMap()
            h.scan(paras.asSequence())
            return spots.mapValues { (n, r) -> r.filter { x -> word(paras[n], x.first).let { (a, b) -> h.glue(a, b) } == "" } }.filterValues { it.isNotEmpty() }
        }
    }
}

/** Простая разметка markdown: заголовки, списки, цитаты, таблицы, код; знаки выделения снимаются. */
internal class Markdown(private val ls: List<TxtBook.Line>) {
    private val out = ArrayList<TxtPara>(); private val cur = StringBuilder()

    private fun flush() { if (cur.isNotEmpty()) { add(TxtKind.TEXT, cur.toString()); cur.setLength(0) } }
    private fun add(kind: TxtKind, s: String, level: Int = 0) { val t = inline(s); if (t.isNotEmpty()) out += TxtPara(kind, t, level) }

    fun parse(): List<TxtPara> {
        var fence = false; var i = 0
        if (ls.isNotEmpty() && ls[0].s == "---") { val e = (1 until ls.size).firstOrNull { ls[it].s == "---" }; if (e != null && (1 until e).all { ':' in ls[it].s || ls[it].s.startsWith("-") }) i = e + 1 }   // шапка файла
        while (i < ls.size) {
            val l = ls[i++]; var s = l.s
            if (s.startsWith("```") && '`' !in s.trimStart('`') || s.startsWith("~~~")) { flush(); fence = !fence; continue }
            if (fence) { out += TxtPara(TxtKind.TEXT, s); continue }
            if (cur.isNotEmpty() && l.gap == 0 && s.length >= 2 && (s.all { it == '=' } || s.all { it == '-' })) { val t = cur.toString(); cur.setLength(0); add(TxtKind.TITLE, t, if (s[0] == '=') 0 else 1); continue }
            if (l.gap > 0) flush()
            if (TxtBook.isScene(s) && '|' !in s) { flush(); if (out.lastOrNull()?.kind != TxtKind.SCENE) out += TxtPara(TxtKind.SCENE, ""); continue }
            val h = s.takeWhile { it == '#' }.length
            if (h in 1..6 && s.length > h && s[h] == ' ') { flush(); add(TxtKind.TITLE, s.drop(h).trim().trimEnd('#').trim(), h - 1); continue }
            if (s[0] == '|') {
                flush(); val cells = s.trim('|').split('|').map { it.trim() }
                if (!cells.all { c -> c.isNotEmpty() && c.all { it in "-: " } }) add(TxtKind.TEXT, cells.filter { it.isNotEmpty() }.joinToString(", "))
                continue
            }
            while (s.startsWith(">")) s = s.drop(1).trimStart()
            if (s.isEmpty()) { flush(); continue }
            if (s.length > 1 && s[0] in "-*+" && s[1] == ' ') { flush(); s = s.drop(2).trimStart() } else if (itemRe.find(s) != null) flush()
            if (cur.isNotEmpty()) cur.append(' '); cur.append(s); if (l.hard) flush()
        }
        flush()
        return out
    }

    private fun inline(s: String): String {
        var t = s
        if ('\\' in t) t = escRe.replace(t) { (PRIVATE + it.groupValues[1][0].code).toChar().toString() }   // экранированный знак не разметка
        if ('[' in t) t = linkRe.replace(imageRe.replace(t, "$1"), "$1")
        if ('`' in t) t = codeRe.replace(t, "$1")
        if ('*' in t || '_' in t || '~' in t) t = wordRe.replace(starRe.replace(starRe.replace(t, "$2"), "$2"), "$2")
        return (if (t.any { it.code in PRIVATE..PRIVATE + 127 }) String(CharArray(t.length) { i -> t[i].let { if (it.code in PRIVATE..PRIVATE + 127) (it.code - PRIVATE).toChar() else it } }) else t).trim()
    }
    private companion object {
        const val PRIVATE = 0xE000
        val itemRe = Regex("^[0-9]{1,3}[.)] ")
        val escRe = Regex("""\\([!-/:-@\[-`{-~])""")
        val imageRe = Regex("""!\[([^\]\[]*)]\([^()\s]*(?:\s+"[^"]*")?\)""")
        val linkRe = Regex("""\[([^\]\[]+)](?:\([^()]*\)|\[[^\]\[]*])""")
        val codeRe = Regex("(?<!`)`+([^`]+)`+")
        val starRe = Regex("""(\*{1,3}|~~)(?=\S)([^*~]*[^*~\s])\1""")
        val wordRe = Regex("""(?<![\p{L}\p{N}])(_{1,3})(?=\S)([^_]*[^_\s])\1(?![\p{L}\p{N}])""")
    }
}
