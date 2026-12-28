package ru.kost.ruvoice

import ru.kost.ruvoice.text.Marks
import ru.kost.ruvoice.text.Rules

/** Текст для чужого движка ("Читать другим движком"): слова, как их прочтет наш конвейер (числа и сокращения словами, "ё", омографы), в обычном
 * написании книги и со знаком ударения, который движок понимает. Знаков, что остаются в тексте, ровно столько, сколько дает нормализация. */
object ForeignText {
    /** Знак ударения [sign] перед ударной гласной или за ней ([after]); пустой - без ударений. */
    data class Sign(val sign: String, val after: Boolean) {
        companion object {
            val PLUS = Sign("+", false); val ACUTE = Sign(BookAccent.ACUTE.toString(), true); val NONE = Sign("", false)
        }
    }

    /** [homo] - знак только в словах, для которых оно истинно; [latin] - латиницу оставить движку как написано; [hardE] - "э" вместо "е", где так читают,
     * [abbr] - сокращения читает сам движок. */
    class Look(val sign: Sign = Sign.PLUS, val homo: ((String) -> Boolean)? = null, val latin: Boolean = false, val hardE: Boolean = false, val abbr: Boolean = false)

    /** Вид текста по настройкам. Омографы известны только русские. */
    fun look(prefs: Prefs, lang: String, d: SileroData) = Look(prefs.fgSign, if (prefs.fgHomo && lang == "ru") BookAccent.homographs(d) else null, prefs.fgLatin, prefs.fgHardE, prefs.fgAbbr)
    /** Правила подготовки для чужого движка: [rules] голоса RuVoice с поправками из его настроек. */
    fun rules(prefs: Prefs, rules: Rules) = rules.with("hard_e", prefs.fgHardE).let { if (prefs.fgAbbr) it.with("spell_cyr", false).with("spell_lat", false) else it }

    private const val QUOTES = "«»\"“”„()[]"
    private const val INSIDE = "-'’+"
    private val wordRe = Regex("\\S+")
    private const val KNOWN = "абвгдеёжзийклмнопрстуфхцчшщъыьэюяіўїєґ"
    private val acuteRe = Regex("([${BookAccent.VOWELS}${BookAccent.VOWELS.uppercase()}])${BookAccent.ACUTE}")
    private val latinRe = Regex("[A-Za-z\\u00C0-\\u024F]+(?:[-'’.&][A-Za-z\\u00C0-\\u024F]+)*")
    private val romanRe = Regex("[IVXLCDM]+")

    /** [src] - текст куска, [accent] - он же через подготовку и ударения (запись с "+", пусто - читать нечего). */
    fun make(src: String, look: Look, accent: (String) -> String): String {
        val text = acuteRe.replace(src.replace("\u00AD", "").replace('\u2011', '-')) { "+" + it.groupValues[1] }
        // раскрытое число или сокращение в начале - с заглавной, как любая фраза
        val upper = text.firstOrNull { it.isLetterOrDigit() }?.let { it.isDigit() || it.isUpperCase() } == true
        fun String.start() = indexOfFirst { it.isLetter() }.let { i -> if (upper && i >= 0) substring(0, i) + this[i].uppercaseChar() + substring(i + 1) else this }
        if (!look.latin) return piece(text, look, accent).start()
        // куски вокруг латиницы готовятся порознь: в общем разборе не понять, какие слова прочтения встали на ее место
        val out = StringBuilder(); var from = 0
        for (m in latinRe.findAll(text)) {
            if (romanRe.matches(m.value)) continue
            out.append(side(text.substring(from, m.range.first), look, accent)); from = m.range.last + 1
            // "5G", "mp3": число станет словом, вплотную оно срослось бы с латиницей. И "GPT-4": без своего слова слева дефис прочелся бы минусом
            if (text.getOrNull(m.range.first - 1)?.isDigit() == true) out.append(' ')
            out.append(m.value); if (text.getOrNull(from) == '-' && text.getOrNull(from + 1)?.isDigit() == true) from++
            if (text.getOrNull(from)?.isDigit() == true) out.append(' ')
        }
        return out.append(side(text.substring(from), look, accent)).toString().trim().start()
    }

    /** Кусок между латиницей: его знаки и пробелы по краям как были (подготовка срезала бы их, как у целой фразы), кавычки и скобки не нужны. */
    private fun side(t: String, look: Look, accent: (String) -> String): String {
        fun edge(c: Char) = c.isWhitespace() || c in ",.;:!?…–—" || c in QUOTES
        fun bare(s: String) = s.filter { it !in QUOTES }
        val lead = t.takeWhile(::edge); if (lead.length == t.length) return bare(t)
        val tail = t.takeLastWhile(::edge)
        return bare(lead) + piece(t.substring(lead.length, t.length - tail.length), look, accent) + bare(tail)
    }

    /** Слово заглавными движок читает по буквам, как сокращение. Прочтение настоящего сокращения к этому времени уже другие слова ("эм вэ дэ"),
     * и регистр книги ему не нужен; когда сокращения отданы движку ([Look.abbr]), строчными идут только три таких слова подряд и больше, и среди них
     * есть длиннее пяти букв ("ГУ МВД РФ" - три сокращения). */
    private fun calm(src: String, look: Look): String {
        val all = wordRe.findAll(src).filter { w -> w.value.any { it.isLetter() } }.toList(); val out = StringBuilder(src)
        // ООО и у нас одно слово: строчными вышел бы вздох
        fun big(w: MatchResult) = w.value != "ООО" && w.value.none { it.isLowerCase() || it.isDigit() } && w.value.all { !it.isLetter() || it.lowercaseChar() in KNOWN }
        var i = 0
        while (i < all.size) {
            var e = i; while (e < all.size && big(all[e])) e++
            // одна буква - еще и просто начало фразы ("Я", "В"), и инициал
            if (e - i >= (if (look.abbr) 3 else 1) && all.subList(i, e).any { w -> w.value.count { it.isLetter() } > (if (look.abbr) 5 else 1) })
                for (w in all.subList(i, e)) out.replace(w.range.first, w.range.last + 1, w.value.lowercase())
            i = maxOf(e, i + 1)
        }
        return out.toString()
    }

    private fun piece(text: String, look: Look, accent: (String) -> String): String {
        val said = accent(text); val src = calm(text, look)
        val toks = wordRe.findAll(said).map { it.value }.toList()
        val at = toks.indices.filter { Marks.key(toks[it]).isNotEmpty() }   // остальное - одни знаки, они идут как есть
        val words = wordRe.findAll(src).filter { Marks.key(it.value).isNotEmpty() }.toList()
        val out = arrayOfNulls<String>(toks.size)
        for (i in toks.indices) if (Marks.key(toks[i]).isEmpty()) out[i] = toks[i]
        fun put(ws: List<MatchResult>, ts: List<Int>) {
            val own = if (ws.isEmpty()) null else spelled(src, ws, ts.map { toks[it] }, look)
            if (own != null) { out[ts[0]] = own; for (i in ts.drop(1)) out[i] = "" }
            else for ((n, i) in ts.withIndex()) out[i] = render(toks[i], look, false).let { w ->
                // заглавная - от слова книги; сокращения и римские числа целиком заглавные, их прочтение остается строчным
                val at = w.indexOfFirst { it.isLetter() }; val own = ws.singleOrNull()?.value.orEmpty()
                if (n == 0 && at >= 0 && own.firstOrNull { it.isLetterOrDigit() }?.isUpperCase() == true && own.any { it.isLowerCase() }) w.substring(0, at) + w[at].uppercaseChar() + w.substring(at + 1) else w }
        }
        var pt = -1; var pw = -1
        for ((ti, wj) in BookAccent.anchors(at.map { Marks.key(toks[it]) }, words.map { Marks.key(it.value) }) + (at.size to words.size)) {
            if (ti > pt + 1) {
                val ts = at.subList(pt + 1, ti)
                // между словами прочтения свой знак - одним куском их не вписать
                put(if (ts.last() - ts.first() == ts.size - 1) words.subList(pw + 1, wj) else emptyList(), ts)
            }
            if (ti < at.size) put(listOf(words[wj]), listOf(at[ti]))
            pt = ti; pw = wj
        }
        return out.filter { !it.isNullOrEmpty() }.joinToString(" ")
    }

    /** Слова книги [ws] с ударениями и "ё" из [toks] и со знаками прочтения по краям; null - прочтено другое слово. */
    private fun spelled(src: String, ws: List<MatchResult>, toks: List<String>, look: Look): String? {
        // старая орфография ("вѣра", "домъ") и чужие буквы: таких слов движок не знает, а прочтение их уже перевело
        if (ws.any { w -> w.value.any { it.isLetter() && it.lowercaseChar() !in KNOWN } || w.value.trimEnd { !it.isLetter() }.endsWith('ъ', ignoreCase = true) }) return null
        // цифра в слове ("Тонера-2", сноска "Мэн»![2]") и знаки внутри ("и/или") - как прочли мы: движок назвал бы их вслух
        if (ws.any { w -> w.value.trim { !it.isLetterOrDigit() }.any { !it.isLetter() && it !in INSIDE } }) return null
        val edits = ArrayList<BookAccent.Edit>()
        if (!BookAccent.transfer(src, ws, toks, edits, look.hardE, null)) return null
        val a = ws.first().let { w -> w.range.first + w.value.indexOfFirst { it.isLetterOrDigit() || it == '+' } }
        val b = ws.last().let { w -> w.range.first + w.value.indexOfLast { it.isLetterOrDigit() } + 1 }
        val body = StringBuilder(); var last = a
        for (e in edits.sortedBy { it.start }) { if (e.start < last || e.end > b) continue; body.append(src, last, e.start).append(e.text); last = e.end }
        body.append(src, last, b)
        val lead = toks.first().takeWhile { !it.isLetterOrDigit() && it != '+' }; val tail = toks.last().takeLastWhile { !it.isLetterOrDigit() }
        // "н+аголову" за "на голову": предлог ударный, и это единственный знак на оба слова
        val fused = toks.size < ws.size
        return lead + body.split(' ', '\u00a0').filter { it.isNotEmpty() }.joinToString(" ") { render(it, look, fused) } + tail
    }

    /** Знаки ударения слова [w] ("+" перед гласной) - в вид [look]. В слове с одной гласной и на "ё" знак лишний, кроме [keep]. */
    private fun render(w: String, look: Look, keep: Boolean): String {
        if ('+' !in w) return w
        return w.split('-').let { parts ->
            val whole = w.count { it.lowercaseChar() in BookAccent.VOWELS } > 1
            parts.joinToString("-") { p ->
                val on = look.sign.sign.isNotEmpty() && (whole || keep) && (look.homo == null || look.homo.invoke(p.filter { it.isLetter() }.lowercase()))
                // "+эс+эсэс+эр": движку хватит последнего
                val s = StringBuilder(); var i = 0; val lastSign = p.lastIndexOf('+')
                while (i < p.length) {
                    val c = p[i]
                    if (c != '+') { s.append(c); i++; continue }
                    val v = p.getOrNull(i + 1)
                    if (v == null || v.lowercaseChar() !in BookAccent.VOWELS) { i++; continue }
                    if (!on || v.lowercaseChar() == 'ё' || i < lastSign) s.append(v) else if (look.sign.after) s.append(v).append(look.sign.sign) else s.append(look.sign.sign).append(v)
                    i += 2
                }
                s
            }
        }
    }
}
