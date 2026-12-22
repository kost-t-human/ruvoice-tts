package ru.kost.ruvoice.book

import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.PrintWriter
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Замеры разбора текста на настоящих файлах, в обычном прогоне пропускаются. Переменные окружения:
 *  RUVOICE_TEXT_LIB - папки с txt в UTF-8, абзац на строку, через двоеточие; RUVOICE_TEXT_OUT - папка для таблиц;
 *  RUVOICE_TEXT_HTML - папка с html; RUVOICE_TEXT_FILES - папка с образцами форматов; RUVOICE_TEXT_N - сколько книг в txtUntouched. */
class TextProbeTest {
    private val out by lazy { File(env("RUVOICE_TEXT_OUT")) }
    private fun env(name: String) = System.getenv(name).also { assumeTrue("нет $name", it != null) }!!
    private fun books(n: Int, seed: Int = 7): List<File> =
        env("RUVOICE_TEXT_LIB").split(':').flatMap { File(it).listFiles()!!.filter { f -> f.extension == "txt" }.sorted() }.shuffled(java.util.Random(seed.toLong())).take(n)
    private fun report(name: String, f: (PrintWriter) -> Unit) = File(out, name).printWriter().use(f)
    private inline fun ms(f: () -> Unit): Double { val t = System.nanoTime(); f(); return (System.nanoTime() - t) / 1e6 }

    private val encodings = listOf("windows-1251", "KOI8-U", "IBM866", "x-MacCyrillic", "ISO-8859-5", "UTF-8", "UTF-16LE", "UTF-16BE")
    private fun encode(s: String, e: String): ByteArray {
        val b = Charset.forName(e).newEncoder().onUnmappableCharacter(CodingErrorAction.IGNORE).onMalformedInput(CodingErrorAction.IGNORE).encode(CharBuffer.wrap(s))
        return ByteArray(b.remaining()).also(b::get)
    }

    /** Та же схема, что у прототипа (det.py): книга, три обрезка каждой длины, восемь кодировок. */
    @Test fun charsets() = report("charsets.txt") { w ->
        val texts = books(300).map { java.text.Normalizer.normalize(it.readText(), java.text.Normalizer.Form.NFC) }.filter { it.length > 40000 }
        val rnd = java.util.Random(7)
        w.println("книг ${texts.size}\nдлина\tпроб\tошибок\t%\tошибок при 5+ русских буквах\tчто на что")
        for (len in listOf(20, 40, 80, 200, 1000, 4000, 16000)) {
            var n = 0; var wrong = 0; var real = 0; val what = HashMap<String, Int>()
            for (s in texts) repeat(3) {
                val i = rnd.nextInt(s.length - len); val x = s.substring(i, i + len); val cyr = x.count { it in 'а'..'я' } >= 5
                for (e in encodings) {
                    val b = encode(x, e); if (b.size < 8) continue
                    n++; val d = BookCharset.decode(b)
                    if (d.text.trim() != String(b, Charset.forName(e)).trim()) { wrong++; if (cyr) real++; what.merge("$e->${d.charset}", 1, Int::plus) }
                }
            }
            w.println("$len\t$n\t$wrong\t${"%.3f".format(100.0 * wrong / n)}\t$real\t${what.entries.sortedByDescending { it.value }.take(5)}")
        }
        // целые книги, заголовок молчит и врет; время
        var bytes = 0L; var time = 0.0; var wrong = 0; var n = 0
        for (s in texts) for (e in encodings) for (said in listOf(null, "windows-1251", "utf-8", "koi8-r")) {
            val b = encode(s, e); val want = String(b, Charset.forName(e)); var got = ""
            time += ms { got = BookCharset.decode(b, said).text }; bytes += b.size; n++
            if (got != want) { wrong++; if (wrong < 20) w.println("целиком: $e, объявлено $said") }
        }
        w.println("целые книги: $n проб, ошибок $wrong, ${"%.0f".format(bytes / 1e6 / (time / 1000))} МБ/с")
    }

    @Test fun htmlPages() = report("html.txt") { w ->
        val seen = HashMap<String, Int>(); var differ = 0
        val strict = charset("windows-1251")
        File(env("RUVOICE_TEXT_HTML")).listFiles()!!.sorted().forEach { f ->
            val b = f.readBytes(); val d = BookCharset.decode(b); val e = BookCharset.declared(b)
            seen.merge("байты ${d.charset}, объявлено $e", 1, Int::plus)
            if (e != null && d.text != strict.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE).decode(ByteBuffer.wrap(b)).toString()) { differ++; if (differ < 10) w.println(f.name) }
        }
        w.println("$seen, текст отличается от объявленной кодировки: $differ")
    }

    // ---------- txt ----------

    private fun clean(f: File) = f.readText().split('\n').map { TxtBook.oneSpace(it.replace('\u00A0', ' ').trim()) }.filter { it.isNotEmpty() }
    private val vowels = "аеёиоуыэюя"
    /** Места переноса по школьному правилу: в обеих частях гласная и не меньше двух букв. */
    private fun breaks(w: String): List<Int> = (2..w.length - 2).filter { i -> w[i - 1].isLetter() && w[i].isLetter() && w[i] !in "ьъй" && w.substring(0, i).any { it in vowels } && w.substring(i).any { it in vowels } && !(w[i - 1] !in vowels && w[i] in vowels) }

    /** Как портим: ширина, отступ, пустые строки между абзацами и строками, переносы, рваный край, строк на странице, колонтитул. */
    private class Damage(val name: String, val w: Int = 72, val indent: Int = 0, val blank: Int = 0, val every: Int = 0, val hyphen: Boolean = false, val ragged: Int = 0, val page: Int = 0, val header: Boolean = false)

    private fun damage(ps: List<String>, d: Damage, r: java.util.Random): String {
        val ls = ArrayList<String>()
        for (p in ps) {
            var cur = StringBuilder(" ".repeat(d.indent)); var empty = true; var w = d.w - if (d.ragged > 0) r.nextInt(d.ragged) else 0
            fun end() { ls += cur.toString(); repeat(d.every) { ls += "" }; cur = StringBuilder(); empty = true; w = d.w - if (d.ragged > 0) r.nextInt(d.ragged) else 0 }
            for (x in p.split(' ')) {
                var word = x
                if (!empty && cur.length + 1 + word.length > w) {
                    val room = w - cur.length - 2; val k = if (d.hyphen) breaks(word.trimEnd { !it.isLetter() }).lastOrNull { it <= room } else null
                    if (k != null && '-' !in word && word[0].isLetter()) { cur.append(' ').append(word, 0, k).append('-'); word = word.substring(k) }
                    end()
                }
                if (!empty) cur.append(' '); cur.append(word); empty = false
            }
            end(); repeat(d.blank) { ls += "" }
        }
        if (d.page == 0) return ls.joinToString("\n")
        val sb = StringBuilder()
        for ((n, c) in ls.chunked(d.page).withIndex()) { if (d.header) sb.append(if (n % 2 == 0) "НАЗВАНИЕ КНИГИ" else "Автор Книги").append('\n'); for (l in c) sb.append(l).append('\n'); sb.append(if (d.header) "${n + 1}\n" else "- ${n + 1} -\n") }
        return sb.toString()
    }

    private val damages = listOf(Damage("60, пустые строки", 60, blank = 1), Damage("80, пустые строки", 80, blank = 1), Damage("72, отступ 3", indent = 3), Damage("72, без примет"), Damage("72, пустая после каждой строки", every = 1, blank = 1),
        Damage("рваный край, отступ", indent = 4, ragged = 8), Damage("рваный край, пустые", blank = 1, ragged = 8), Damage("переносы, отступ", 64, indent = 3, hyphen = true), Damage("переносы, пустые", 64, blank = 1, hyphen = true),
        Damage("номера страниц, отступ", indent = 3, page = 38), Damage("номера страниц, пустые", blank = 1, page = 38), Damage("номера и колонтитулы, отступ, переносы", 64, indent = 3, hyphen = true, page = 38, header = true), Damage("номера, без примет", page = 38))

    /** Сколько абзацев вернулось точь в точь: прежняя склейка (BookParser.txtJoin), новая, новая со словарем из слов других книг. */
    @Test fun txtRestored() = report("txt.txt") { w ->
        val files = books(120, 11); val dict = HashSet<String>(); val spoil = HashMap<String, Int>(); val left = HashMap<String, Int>()
        // словарь приложения: формы морфологии, ударения, омографы
        val app = ru.kost.ruvoice.SileroData(File("src/main/assets/silero/silero_ru.json").readText()); val morph = ru.kost.ruvoice.text.Morph.open(File("src/main/assets/morph.bin"))
        fun inApp(x: String) = morph.tags(x) != 0 || x in app.exceptions || x in app.homodict
        for (f in books(700, 5) - files.toSet()) Regex("[а-яё]{3,}").findAll(f.readText().lowercase()).forEach { dict += it.value }
        val texts = files.map(::clean)
        w.println("книг ${files.size}, абзацев ${texts.sumOf { it.size }}, словарь ${dict.size}\nпорча\tпрежняя %\tновая %\tсо словарем %\tсо словарем приложения %\tслов с лишним дефисом\tслов испорчено")
        val miss = PrintWriter(File(out, "txt-miss.txt"))
        for (d in damages) {
            val hit = IntArray(4); var all = 0; var dash = 0; var spoiled = 0
            for ((n, ps) in texts.withIndex()) {
                val s = damage(ps, d, java.util.Random(n.toLong())); val want = ps.groupingBy { it }.eachCount(); all += ps.size
                fun hits(got: List<String>): Int { val g = got.groupingBy { it }.eachCount(); return want.entries.sumOf { (k, c) -> minOf(c, g[k] ?: 0) } }
                hit[0] += hits(BookParser.txtJoin(s.lines()).map { TxtBook.oneSpace(it) }); hit[1] += hits(TxtBook.parse(s).map { it.text })
                val got = TxtBook.parse(s) { it in dict }.map { it.text }; hit[2] += hits(got)
                hit[3] += hits(TxtBook.parse(s, isWord = ::inApp).map { it.text })
                if (n < 12) { val g = got.toSet(); ps.filter { it !in g && it.any(Char::isLetter) }.take(4).forEach { p -> miss.println("[${d.name}] ${files[n].name}\n  - ${p.take(300)}\n  + ${got.filter { x -> x.take(20) == p.take(20) }.take(1).joinToString { it.take(300) }}") } }
                if (d.hyphen) { val a = ps.flatMap { it.split(' ') }.groupingBy { it }.eachCount(); val b = got.flatMap { it.split(' ') }.groupingBy { it }.eachCount(); for ((k, c) in b) { val x = c - (a[k] ?: 0); if (x > 0) if ('-' in k) { dash += x; left.merge(k, x, Int::plus) } else { spoiled += x; spoil.merge(k, x, Int::plus) } } }
            }
            w.println("${d.name}\t${hit.joinToString("\t") { "%.2f".format(100.0 * it / all) }}\t$dash\t$spoiled")
        }
        for (m in listOf(spoil, left)) miss.println(m.entries.sortedByDescending { it.value }.filterIndexed { i, _ -> i < 60 || i % 40 == 0 }.take(200).joinToString(" ") { "${it.key}=${it.value}" })
        miss.close()
    }

    /** Чистые файлы: что изменилось, с примерами для просмотра глазами. */
    @Test fun txtUntouched() = report("untouched.txt") { w ->
        var paras = 0; var time = 0.0; var chars = 0L; val n = HashMap<String, Int>(); val shown = HashMap<String, Int>()
        fun note(what: String, f: File, s: String) { n.merge(what, 1, Int::plus); if (shown.merge(what, 1, Int::plus)!! <= (if (what == "склеено") 1_000_000 else 60)) w.println("$what\t${f.name.take(30)}\t${s.take(260)}") }
        for (f in books(System.getenv("RUVOICE_TEXT_N")?.toInt() ?: 1500, 3)) {
            val t = f.readText(); val want = t.split('\n').map { it.trim { c -> c <= ' ' || c == '\u00A0' } }.filter { it.isNotEmpty() }; var got = emptyList<TxtPara>()
            time += ms { got = TxtBook.parse(t) }; chars += t.length; paras += want.size
            var i = 0; var stanza = 0
            for (p in got) {
                if (p.kind == TxtKind.TITLE) note("глава", f, p.text)
                if (p.kind == TxtKind.POEM) { if (stanza++ == 0) note("стихи", f, p.text + " / " + want.getOrElse(i + 1) { "" }) } else stanza = 0
                if (p.kind == TxtKind.SCENE) { while (i < want.size && TxtBook.isScene(want[i])) i++; n.merge("сцена", 1, Int::plus); continue }
                if (i < want.size && want[i] == p.text) { i++; continue }
                val from = i; val key = p.text.filter { it.isLetterOrDigit() }; val sb = StringBuilder()
                while (i < want.size && sb.length < key.length) { sb.append(want[i].filter { it.isLetterOrDigit() }); i++ }
                val src = want.subList(from, i).joinToString(" | ")
                note(if (sb.toString() != key) "СБИЛОСЬ" else if (i - from > 1) "склеено" else if (razr.containsMatchIn(src)) "разрядка" else "знаки", f, "$src => ${p.text}".let { if (it.length > 250 && i - from > 1) want[from].takeLast(110) + " | " + want[from + 1].take(110) else it })
                if (sb.toString() != key) break
            }
        }
        w.println("абзацев $paras, ${"%.1f".format(chars / 1e6)} млн знаков, ${"%.1f".format(chars / 1e3 / time)} млн знаков/с, $n")
    }

    private val razr = Regex("(?:\\p{L}[ \u00A0]){3}\\p{L}")
    @Test fun txtSpeed() = report("speed.txt") { w ->
        val ps = books(12, 9).flatMap(::clean); val part = ArrayList<String>(); var len = 0; for (p in ps) { if (len > 5_000_000) break; part += p; len += p.length }
        for ((name, s) in listOf("абзац на строку" to part.joinToString("\n"), "72 с отступом, переносами, колонтитулами" to damage(part, Damage("", 72, 3, hyphen = true, page = 38, header = true), java.util.Random(1)))) {
            val b = s.toByteArray(charset("windows-1251")); var d = ""; var ps2 = 0
            repeat(6) { i -> val a = ms { d = BookCharset.decode(b).text }; val t = ms { ps2 = TxtBook.parse(d).size }; if (i == 0 || i == 5) w.println("$name: ${b.size / 1000} КБ, проход ${i + 1}: кодировка ${"%.0f".format(a)} мс, разбор ${"%.0f".format(t)} мс, абзацев $ps2") }
        }
    }

    /** Формат, кодировка и книги архива у каждого образца; txt разбирается в файл рядом. */
    @Test fun samples() = report("samples.txt") { w ->
        File(env("RUVOICE_TEXT_FILES")).walk().filter { it.isFile }.sorted().forEach { f ->
            var d: BookFormats.Detected? = null; val t = ms { d = BookFormats.detect(f) }
            val more = try { when (d!!.format) {
                BookFormat.ZIP -> BookZip(f).use { z -> BookFormats.list(z).items.joinToString { "${it.path}=${it.format}" } + if (z.damaged) " ПОВРЕЖДЕН" else "" }
                BookFormat.TXT -> BookCharset.decode(f.readBytes()).let { x -> File(out, f.name + ".parsed").writeText(TxtBook.parse(x.text).joinToString("\n") { "${it.kind}\t${it.text}" }); "${x.charset}, битых ${x.bad}" }
                BookFormat.HTML, BookFormat.FB2 -> f.readBytes().let { b -> val x = BookCharset.decode(b, BookCharset.declared(b)); "${x.charset}, объявлено ${BookCharset.declared(b)}, битых ${x.bad}" }
                BookFormat.EPUB -> BookZip(f).use { "drm ${BookFormats.epubDrm(it)}" + if (it.damaged) " ПОВРЕЖДЕН" else "" }
                else -> "" } } catch (e: BookError) { "${e.reason} ${e.detail}" }
            w.println("${f.name}\t${d!!.format}\t${d!!.title}\t$more\t${"%.0f".format(t)} мс")
        }
    }

    @Before fun dirs() { if (System.getenv("RUVOICE_TEXT_OUT") != null) out.mkdirs() }
}
