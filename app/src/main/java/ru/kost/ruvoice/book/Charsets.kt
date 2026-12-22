package ru.kost.ruvoice.book

import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.Charset

/**
 * Кодировка текста книги по самим байтам (docs/research/formats.md, раздел 5). Объявленная в файле - только подсказка:
 * заголовки врут, а байты UTF-8 случайно не складываются. Таблицы свои: имена однобайтных кодировок на Android и JVM разные.
 */
object BookCharset {
    /** [charset] - имя из [NAMES], объявленное чужое имя или "UTF-8+windows-1251" у файла, склеенного из кусков.
     *  [bad] - сколько мест не прочлось (в тексте там U+FFFD). */
    class Decoded(val text: String, val charset: String, val bad: Int, internal val controls: Int)

    private const val U8 = "UTF-8"
    private const val LE = "UTF-16LE"
    private const val BE = "UTF-16BE"
    private const val LATIN = "windows-1252"

    /** Символы 0x80-0xFF. koi8 с украинскими буквами и ў из KOI8-RU: русские буквы у всех koi8 на одних местах. */
    private val tables: Map<String, String> = linkedMapOf(
        "windows-1251" to "ЂЃ‚ѓ„…†‡€‰Љ‹ЊЌЋЏђ‘’“”•–—\uFFFD™љ›њќћџ\u00A0ЎўЈ¤Ґ¦§Ё©Є«¬\u00AD®Ї°±Ііґµ¶·ё№є»јЅѕї" +
            "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдежзийклмнопрстуфхцчшщъыьэюя",
        "KOI8-U" to "─│┌┐└┘├┤┬┴┼▀▄█▌▐░▒▓⌠■∙√≈≤≥\u00A0⌡°²·÷═║╒ёє╔ії╗╘╙╚╛ґў╞╟╠╡ЁЄ╣ІЇ╦╧╨╩╪ҐЎ©" +
            "юабцдефгхийклмнопярстужвьызшэщчъЮАБЦДЕФГХИЙКЛМНОПЯРСТУЖВЬЫЗШЭЩЧЪ",
        "IBM866" to "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдежзийклмноп░▒▓│┤╡╢╖╕╣║╗╝╜╛┐" +
            "└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀рстуфхцчшщъыьэюяЁёЄєЇїЎў°∙·√№¤■\u00A0",
        "x-mac-cyrillic" to "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ†°Ґ£§•¶І®©™Ђђ≠Ѓѓ∞±≤≥іµґЈЄєЇїЉљЊњ" +
            "јЅ¬√ƒ≈∆«»…\u00A0ЋћЌќѕ–—“”‘’÷„ЎўЏџ№Ёёяабвгдежзийклмнопрстуфхцчшщъыьэю€",
        "ISO-8859-5" to String(CharArray(32) { (0x80 + it).toChar() }) + "\u00A0ЁЂЃЄЅІЇЈЉЊЋЌ\u00ADЎЏАБВГДЕЖЗИЙКЛМНОП" +
            "РСТУФХЦЧШЩЪЫЬЭЮЯабвгдежзийклмнопрстуфхцчшщъыьэюя№ёђѓєѕіїјљњћќ§ўџ",
        LATIN to "€\uFFFD‚ƒ„…†‡ˆ‰Š‹Œ\uFFFDŽ\uFFFD\uFFFD‘’“”•–—˜™š›œ\uFFFDžŸ\u00A0¡¢£¤¥¦§¨©ª«¬\u00AD®¯°±²³´µ¶·¸¹º»¼½¾¿" +
            "ÀÁÂÃÄÅÆÇÈÉÊËÌÍÎÏÐÑÒÓÔÕÖ×ØÙÚÛÜÝÞßàáâãäåæçèéêëìíîïðñòóôõö÷øùúûüýþÿ")

    /** Что можно выбрать руками ([decode], forced). */
    val NAMES: List<String> = listOf(U8, LE, BE) + tables.keys

    /** Частота буквы в русском, %; украинские и белорусские с малым весом. */
    private val freq = HashMap<Char, Float>().apply {
        val f = floatArrayOf(10.97f, 8.45f, 8.01f, 7.35f, 6.70f, 6.26f, 5.47f, 4.73f, 4.54f, 4.40f, 3.49f, 3.21f, 2.98f, 2.81f, 2.62f, 2.01f, 1.90f,
            1.74f, 1.70f, 1.65f, 1.59f, 1.44f, 1.21f, .97f, .94f, .73f, .64f, .48f, .36f, .32f, .26f, .04f, .04f)
        "оеаинтсрвлкмдпуяыьгзбчйхжшюцщэфъё".forEachIndexed { i, c -> put(c, f[i]) }
        put('і', 3f); put('ї', .5f); put('є', .4f); put('ґ', .05f); put('ў', .8f)
    }

    private class Scorer(val name: String, table: String) {
        val points = FloatArray(128) { i -> freq[table[i].lowercaseChar()] ?: if (table[i] in "«»—–…№„“”’‘•·§©°±\u00A0") 1f else -8f }
        /** 1 - строчная буква, 2 - заглавная. */
        val case = ByteArray(128) { i -> table[i].let { if (!it.isLetter()) 0 else if (it.isLowerCase()) 1 else 2 } }

        /** Средний балл на старший байт в трех окнах: начало, середина, три четверти. */
        fun score(b: ByteArray, zones: List<IntRange>): Float {
            var s = 0f; var n = 0
            for (z in zones) {
                var lower = false
                for (i in z) {
                    val c = b[i].toInt()
                    if (c >= 0) { lower = false; continue }
                    val k = c and 127; n++; s += points[k]
                    if (lower && case[k].toInt() == 2) s -= 12f   // заглавная сразу после строчной: таблица не та
                    lower = case[k].toInt() == 1
                }
            }
            return if (n == 0) 0f else s / n
        }
    }
    private val scorers by lazy { tables.filterKeys { it != LATIN }.map { (n, t) -> Scorer(n, t) } }

    /** Кодировка известна, текст читается потоком: большой txt целиком в память не влезает. */
    class Source internal constructor(private val b: ByteArray, private val parts: List<Part>) {
        val charset: String = parts.map { it.name }.distinct().sortedBy { it != U8 }.joinToString("+")
        /** Сколько мест не прочлось, считают читатели из [reader]. */
        internal var bad = 0
        /** Сколько управляющих знаков убрано: у двоичного файла их много. */
        internal var controls = 0
        internal val size get() = b.size
        internal val chars: Long = parts.sumOf { p -> if (p.name == U8) { var n = 0L; for (i in p.from until p.to) if (b[i].toInt() and 0xC0 != 0x80) n++; n } else if (p.name == LE || p.name == BE) (p.to - p.from) / 2L else (p.to - p.from).toLong() }

        /** Управляющих знаков в тексте нет: NUL и VT - перевод строки, остальные выброшены. FF остается, для txt это граница страницы. */
        fun reader(): Reader = object : Reader() {
            private var i = 0; private var cur: Reader? = null
            override fun close() {}
            override fun read(c: CharArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    val r = cur ?: if (i < parts.size) parts[i++].reader(b).also { cur = it } else return -1
                    val n = r.read(c, off, len); if (n < 0) { cur = null; continue }
                    var k = off
                    for (j in off until off + n) {
                        val x = c[j]; if (x == '\uFFFD') bad++
                        if (x < ' ' && x != '\n' && x != '\t' && x != '\r' && x != '\u000C') { controls++; if (x == '\u0000' || x == '\u000B') c[k++] = '\n' } else if (x < '\uFFFE') c[k++] = x
                    }
                    if (k > off) return k - off
                }
            }
        }
    }

    /** Кусок файла в одной кодировке. */
    internal class Part(val from: Int, val to: Int, val name: String) {
        fun reader(b: ByteArray): Reader {
            val t = tables[name] ?: return InputStreamReader(ByteArrayInputStream(b, from, to - from), Charset.forName(name))
            return object : Reader() {
                private var p = from
                override fun close() {}
                override fun read(c: CharArray, off: Int, len: Int): Int {
                    if (p >= to) return -1
                    val n = minOf(len, to - p)
                    for (i in 0 until n) { val x = b[p + i].toInt(); c[off + i] = if (x >= 0) x.toChar() else t[x and 127] }
                    p += n; return n
                }
            }
        }
    }

    // ---------- решение ----------

    /** Текст файла целиком, для fb2 и html. [BookError] TOO_BIG, если он не поместится в память. */
    fun decode(bytes: ByteArray, declared: String? = null, forced: String? = null): Decoded {
        val s = open(bytes, declared, forced)
        fits(s, 4)   // знаки по два байта, и строка из StringBuilder - вторая копия
        try {
            val sb = StringBuilder(s.chars.toInt()); val r = s.reader(); val c = CharArray(s.chars.coerceIn(1, 1L shl 16).toInt())   // имен в архиве бывает 60 тысяч, по 128 КБ на каждое дорого
            while (true) { val n = r.read(c, 0, c.size); if (n < 0) break; sb.append(c, 0, n) }
            return Decoded(sb.toString(), s.charset, s.bad, s.controls)
        } catch (e: OutOfMemoryError) { throw BookError(BookError.Reason.TOO_BIG, "txt") }
    }

    /** Нужно [perChar] байтов на знак сверх самого файла. Лучше отказать, чем уронить вместе с книгой и озвучку. */
    internal fun fits(s: Source, perChar: Int) { if (s.size + s.chars * perChar > Runtime.getRuntime().maxMemory()) throw BookError(BookError.Reason.TOO_BIG, "txt") }

    /** Кодировка файла. [declared] - что написано в файле ([declared]), [forced] - что выбрал человек, тогда ничего не угадываем. */
    fun open(bytes: ByteArray, declared: String? = null, forced: String? = null): Source = Source(bytes, parts(bytes, declared, forced?.let { known(it) ?: it.takeIf(::supported) }))

    private fun parts(bytes: ByteArray, declared: String?, forced: String?): List<Part> {
        if (forced != null) return read(bytes, forced)
        if (starts(bytes, 0xFF, 0xFE)) return read(bytes, LE)
        if (starts(bytes, 0xFE, 0xFF)) return read(bytes, BE)
        utf16(bytes)?.let { return read(bytes, it) }
        val from = if (starts(bytes, 0xEF, 0xBB, 0xBF)) 3 else 0
        val all = Utf8Count().also { it.run(bytes, from, bytes.size) }
        val most = all.bad == 0 || all.good >= 3 && all.good > all.bad * 4
        if (most && !hasForeignLine(bytes, from, all)) return listOf(Part(from, bytes.size, U8))
        // Кириллицы в UTF-8 почти нет: верные последовательности сложились из букв однобайтной кодировки.
        if (!most && all.cyr < 3) return listOf(Part(from, bytes.size, single(bytes, from, declared)))
        return byLines(bytes, from, all, declared)
    }

    private fun starts(b: ByteArray, vararg sig: Int) = b.size >= sig.size && sig.indices.all { b[it] == sig[it].toByte() }

    /** UTF-16 без метки: у русского и латиницы старший байт почти всегда 0 или 4 (0x20 у тире и кавычек), младший - какой угодно. */
    private fun utf16(b: ByteArray): String? {
        val n = minOf(b.size, 4096) and 1.inv()
        if (n < 16) return null
        val hits = IntArray(2); val sure = IntArray(2)
        for (i in 0 until n) { val c = b[i].toInt(); if (c == 0 || c == 4) sure[i and 1]++; if (c == 0 || c == 4 || c == 0x20) hits[i and 1]++ }
        val half = n / 2f
        fun high(k: Int) = hits[k] > half * .9f && sure[k] > half * .5f && hits[1 - k] < half * .5f
        return if (high(1)) LE else if (high(0)) BE else null
    }

    /** Верные и битые многобайтные последовательности UTF-8 (строго: без лишней длины и суррогатов). */
    private class Utf8Count {
        var good = 0; var bad = 0
        /** Верные пары кириллицы. */
        var cyr = 0
        fun run(b: ByteArray, from: Int, to: Int) {
            good = 0; bad = 0; cyr = 0; var i = from
            while (i < to) {
                val c = b[i].toInt()
                if (c >= 0) { i++; continue }
                val n = size(b, i, c and 255, to)
                if (n > 0) { good++; if (c and 255 in 0xD0..0xD4) cyr++; i += n } else { bad++; i++ }
            }
        }
        private fun size(b: ByteArray, i: Int, c: Int, to: Int): Int {
            val n = if (c in 0xC2..0xDF) 2 else if (c in 0xE0..0xEF) 3 else if (c in 0xF0..0xF4) 4 else return 0
            if (i + n > to) return 0
            for (k in 1 until n) if (b[i + k].toInt() and 0xC0 != 0x80) return 0
            val d = b[i + 1].toInt() and 255
            return if (c == 0xE0 && d < 0xA0 || c == 0xED && d > 0x9F || c == 0xF0 && d < 0x90 || c == 0xF4 && d > 0x8F) 0 else n
        }
    }

    private inline fun lines(b: ByteArray, from: Int, f: (Int, Int) -> Unit) {
        var a = from
        while (a < b.size) { var e = a; while (e < b.size && b[e] != '\n'.code.toByte()) e++; if (e < b.size) e++; f(a, e); a = e }
    }

    private fun foreign(c: Utf8Count) = c.bad >= 3 && c.good * 4 < c.bad

    private fun hasForeignLine(b: ByteArray, from: Int, all: Utf8Count): Boolean {
        if (all.bad < 3) return false
        val c = Utf8Count(); lines(b, from) { x, y -> c.run(b, x, y); if (foreign(c)) return true }
        return false
    }

    /** Файл склеен из кусков UTF-8 и однобайтной кодировки: решаем по строкам, спорную строку - по большинству файла. */
    private fun byLines(b: ByteArray, from: Int, all: Utf8Count, declared: String?): List<Part> {
        val c = Utf8Count(); val most = all.good > all.bad; val rest = java.io.ByteArrayOutputStream(); val cuts = ArrayList<Int>(); var u8 = false
        // cuts: границы кусков, четные - UTF-8, нечетные - однобайтные
        lines(b, from) { x, y ->
            c.run(b, x, y)
            if (c.good == 0 && c.bad == 0) { if (cuts.size % 2 == 0 && cuts.isNotEmpty()) rest.write(b, x, y - x); return@lines }
            val single = if (foreign(c)) true else if (c.cyr >= 3 && c.good > c.bad * 4) false else !most
            if (single == (cuts.size % 2 == 0)) cuts += x
            if (single) rest.write(b, x, y - x) else u8 = true
        }
        if (!u8) return listOf(Part(from, b.size, single(b, from, declared)))
        if (rest.size() == 0) return listOf(Part(from, b.size, U8))
        val name = single(rest.toByteArray(), 0, declared); var a = from
        return (cuts + b.size).mapIndexed { i, e -> Part(a, e, if (i % 2 == 0) U8 else name).also { a = e } }.filter { it.to > it.from }
    }

    /** Однобайтная кодировка (или чужая объявленная) для байтов, которые не UTF-8. */
    private fun single(b: ByteArray, from: Int, declared: String?): String {
        val said = declared?.let(::known)
        var hi = 0; var pairs = 0; var latin = 0; var prev = false
        for (i in from until b.size) {
            val c = b[i].toInt()
            if (c < 0) { hi++; if (prev) pairs++; prev = true } else { prev = false; if (c or 32 in 97..122) latin++ }
        }
        val z = zones(b, from); var best = scorers[0]; var top = -100f; var hint = -100f
        for (s in scorers) { val v = s.score(b, z); if (v > top) { top = v; best = s }; if (s.name == said) hint = v }
        // Объявлена кодировка не из наших (cp1250, GBK): верим, если на русский байты не похожи.
        if (declared != null && said == null && top < 4f && supported(declared)) return declared
        if (hi * 4 < latin && pairs * 10 < hi * 3) return LATIN
        // Чем меньше букв, тем меньше верим баллам: одна буква не говорит ничего. Без подсказки спорное уходит в cp1251.
        if (said == null) hint = scorers[0].score(b, z)
        return if (hint > top - (if (said != null) .05f + 20f / hi else if (hi < 5) 6f / hi else 0f)) said ?: scorers[0].name else best.name
    }

    /** Три окна по 16 КБ, каждое с первого старшего байта: начало бывает английским предисловием. */
    private fun zones(b: ByteArray, from: Int): List<IntRange> {
        val size = 16384; val n = b.size - from
        if (n <= size * 3) return listOf(from until b.size)
        var free = from
        return listOf(0, n / 2, n / 4 * 3).map { at ->
            var a = maxOf(from + at, free); while (a < b.size && b[a] >= 0) a++
            free = minOf(b.size, a + size); a until free
        }
    }

    /** Одна кодировка на весь файл, метка в начале не текст. */
    private fun read(b: ByteArray, name: String): List<Part> {
        val mark = if (name == U8 && starts(b, 0xEF, 0xBB, 0xBF)) 3 else if (name == LE && starts(b, 0xFF, 0xFE) || name == BE && starts(b, 0xFE, 0xFF)) 2 else 0
        return listOf(Part(mark, b.size, name))
    }

    // ---------- имена ----------

    private fun supported(name: String) = try { Charset.isSupported(name) } catch (e: IllegalArgumentException) { false }

    /** Имя из [NAMES] по любому написанию ("cp1251", "win-1251", "koi8r"), null - не наша. */
    private fun known(name: String): String? {
        val n = name.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        return when {
            n.startsWith("utf8") -> U8
            n == "utf16be" -> BE
            n.startsWith("utf16") || n == "unicode" -> LE
            n.endsWith("1251") -> "windows-1251"
            n.startsWith("koi8") || n == "cskoi8r" -> "KOI8-U"
            n.endsWith("866") -> "IBM866"
            "maccyr" in n || "macukr" in n || n == "mac" -> "x-mac-cyrillic"
            n.endsWith("88595") -> "ISO-8859-5"
            n.endsWith("1252") || n.endsWith("88591") || n.endsWith("885915") || n.endsWith("ascii") || n == "latin1" -> LATIN
            else -> null
        }
    }

    private val xmlRe = Regex("""^[^<]{0,8}<\?xml[^>]*?\sencoding\s*=\s*["']([\w.:-]+)""")
    private val metaRe = Regex("""<meta\b[^>]*?\bcharset\s*=\s*["']?\s*([\w.:-]+)""", RegexOption.IGNORE_CASE)

    /** Кодировка, которую называет сам файл: заголовок xml или meta у html. */
    fun declared(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, 16384), Charsets.ISO_8859_1)
        return (xmlRe.find(head) ?: metaRe.find(head))?.groupValues?.get(1)
    }
}
