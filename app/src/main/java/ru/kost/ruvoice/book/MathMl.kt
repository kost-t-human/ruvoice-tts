package ru.kost.ruvoice.book

import org.xml.sax.Attributes

/**
 * Формула (MathML книги и ODT, OMML из DOCX) одной строкой: дробь через "/", степени и индексы знаками Юникода ("x²", "a₁"), корень "√".
 * Голос читает ее потом как любую формулу в тексте ([ru.kost.ruvoice.text.Formula]). Раньше разметка просто выпадала, и "5" со степенью "3"
 * становились 53.
 */
internal class MathMl {
    private class Node(val name: String, val text: String = "") { val kids = ArrayList<Node>() }
    private val root = Node("math"); private val stack = arrayListOf(root); private var deep = 0; private var count = 0

    fun open(name: String, value: String = "") {
        if (stack.size >= 200 || count++ > 20_000) { deep++; return }
        Node(name, value).let { stack.last().kids += it; stack += it }
    }
    fun close() { if (deep > 0) deep-- else if (stack.size > 1) stack.removeAt(stack.size - 1) }
    /** [keep] - пробелы значащие: в Word это сам текст формулы, в MathML - отступы разметки. */
    fun text(s: String, keep: Boolean = false) { if (deep == 0 && (keep || s.isNotBlank())) stack.last().kids += Node("", if (keep) s else s.trim()) }
    fun line() = tidy(say(root))

    private fun say(n: Node): String = when (n.name) {
        "" -> n.text.filter { it !in "\u2061\u2063\u2064\u200B" }.replace('\u2062', ' ')
        in hidden -> ""
        "semantics" -> n.kids.firstOrNull()?.let(::say).orEmpty()
        "mo" -> all(n).trim().let { if (it.isEmpty()) " " else if (it in "()[]{}|!′‖") it else if (it == "," || it == ";") "$it " else " $it " }
        // имя из нескольких букв - функция: "sin x"
        "mi" -> all(n).let { if (it.length > 1) " $it " else it }
        "mtext" -> " ${all(n)} "
        "mspace" -> " "
        "msup" -> kid(n, 0) + up(kid(n, 1))
        "msub", "munder" -> kid(n, 0) + low(kid(n, 1)) + after(n)
        "msubsup", "munderover" -> kid(n, 0) + low(kid(n, 1)) + up(kid(n, 2)) + after(n)
        // черта, стрелка и крышка над буквой голосу не нужны
        "mover" -> kid(n, 0) + after(n)
        "mfrac" -> frac(kid(n, 0), kid(n, 1))
        "msqrt" -> root("", all(n))
        "mroot" -> root(kid(n, 1), kid(n, 0))
        "mfenced" -> "(" + n.kids.joinToString(", ") { say(it).trim() } + ")"
        "mtable", "m", "eqArr" -> n.kids.map { say(it).trim() }.filter { it.isNotEmpty() }.joinToString("; ")
        "mtr", "mlabeledtr", "mr" -> n.kids.map { say(it).trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        // ---- Word
        "t" -> all(n).replace(signRe, " $0 ").let { if (it.length > 1 && it.all(Char::isLetter)) " $it " else it }
        "f" -> frac(part(n, "num"), part(n, "den"))
        "sSup" -> part(n, "e") + up(part(n, "sup"))
        "sSub" -> part(n, "e") + low(part(n, "sub"))
        "sSubSup" -> part(n, "e") + low(part(n, "sub")) + up(part(n, "sup"))
        "limLow" -> part(n, "e") + low(part(n, "lim")) + " "
        "limUpp" -> part(n, "e")
        "rad" -> root(part(n, "deg"), part(n, "e"))
        "nary" -> " " + (prop(n, "chr") ?: "∫") + low(part(n, "sub")) + up(part(n, "sup")) + " " + part(n, "e")
        "d" -> (prop(n, "begChr") ?: "(") + n.kids.filter { it.name == "e" }.joinToString(prop(n, "sepChr") ?: "|") { say(it).trim() } + (prop(n, "endChr") ?: ")")
        "func" -> part(n, "fName") + " " + part(n, "e")
        else -> all(n)
    }
    private fun all(n: Node) = n.kids.joinToString("", transform = ::say)
    private fun kid(n: Node, i: Int) = n.kids.getOrNull(i)?.let(::say).orEmpty().trim()
    private fun part(n: Node, name: String) = n.kids.firstOrNull { it.name == name }?.let(::say).orEmpty().trim()
    private fun prop(n: Node, name: String) = n.kids.firstOrNull { it.name.endsWith("Pr") }?.kids?.firstOrNull { it.name == name }?.text
    /** Предел, сумма, стрелка с подписью - отдельное слово или знак, буква с индексом - нет. */
    private fun after(n: Node) = if (kid(n, 0).let { it.length > 1 || it.firstOrNull()?.isLetter() == false }) " " else ""

    private fun frac(a: String, b: String) = " " + group(a) + "/" + tidy(b).let { if (oneRe.matches(it)) it else group(it).let { g -> if (g == it && !whole(it)) "($it)" else g } } + " "
    private fun root(n: String, x: String) = " " + (if (n.isBlank() || n.trim() == "2") "" else up(n.trim())) + "√" + group(x) + " "

    companion object {
        private const val UP = "0123456789+-−–n()i"; private const val HIGH = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁻⁻ⁿ⁽⁾ⁱ"
        private const val DOWN = "0123456789+-−–naeoxikjmpstv"; private const val LOW = "₀₁₂₃₄₅₆₇₈₉₊₋₋₋ₙₐₑₒₓᵢₖⱼₘₚₛₜᵥ"
        /** Дубль формулы на TeX и другой записи, свойства Word: на экране их нет. */
        private val hidden = setOf("annotation", "annotation-xml", "mphantom", "phant", "naryPr", "dPr", "rPr", "ctrlPr", "sty", "scr")
        private val signRe = Regex("[=≈≠≤≥<>×±+−→∈∉∪∩⊂]")
        /** Знаменатель без скобок: число, буква с индексом. "b/2a" читалось бы как "b/2 · a". */
        private val oneRe = Regex("\\d+(?:[.,]\\d+)?|(?:d)?[\\p{L}\\x{1D400}-\\x{1D7FF}][₀-₉ₙᵢₖⱼₘ⁰¹²³⁴⁵⁶⁷⁸⁹ⁿ′]*|")
        private val spaces = Regex("[\\s\u00A0\u2000-\u200A\u202F\u205F]+")
        private val insideRe = Regex("(?<=[(\\[{]) | (?=[)\\]},;.])")
        /** Знак числа вплотную к нему: "x = −2", а не "x = − 2". */
        private val unaryRe = Regex("(^|[(\\[=≈≠≤≥<>×·,;→] ?)([-−+±]) ")
        private fun tidy(s: String) = s.replace(endRe, " ").replace(END.toString(), "").replace(spaces, " ").trim().replace(insideRe, "").replace(unaryRe, "$1$2")

        private val wordRe = Regex("[\\p{L}\\x{1D400}-\\x{1D7FF}]|\\d+|[\\p{L}]{2,}|[∞*+−]")
        /** Показатель без скобок - только число, буква или слово. */
        private fun script(s: String): String { val t = tidy(s); return if (wordRe.matches(t)) t + END else if (whole(t)) t else "($t)" }
        /** Конец показателя без скобок: перед буквой там нужен пробел, иначе "log_c b" станет "log_cb". */
        const val END = '\u200B'
        private val endRe = Regex("$END+(?=[\\p{L}\\d\\x{1D400}-\\x{1D7FF}])")
        fun up(s: String): String { val t = tight(s); return if (t.isEmpty()) "" else if (t.all { it in "′'*∘°″" }) t.replace('∘', '°') else signs(t, UP, HIGH) ?: ("^" + script(s)) }
        fun low(s: String): String { val t = tight(s); return if (t.isEmpty()) "" else signs(t, DOWN, LOW) ?: ("_" + script(s)) }
        private fun tight(s: String) = s.filter { !it.isWhitespace() }
        private fun signs(s: String, from: String, to: String) = if (s.all { it in from }) s.map { to[from.indexOf(it)] }.joinToString("") else null
        /** В скобки, если внутри действие. */
        private fun group(s: String): String { val t = tidy(s); return if (t.length < 2 || t.none { it in " +-−/=·×" } || whole(t)) t else "($t)" }
        private fun whole(t: String): Boolean { if (t[0] != '(') return false; var d = 0; for ((i, c) in t.withIndex()) { if (c == '(') d++ else if (c == ')' && --d == 0) return i == t.length - 1 }; return false }

        /** Токены от `<math>` до `</math>` включительно. */
        fun line(toks: List<String>, nameOf: (String) -> String?, text: (String) -> String): String {
            val m = MathMl(); val open = ArrayList<String>()
            for (t in toks) {
                if (!t.startsWith("<")) { m.text(text(t)); continue }
                val n = nameOf(t)?.substringAfter(':') ?: continue
                if (t.startsWith("</")) { val k = open.lastIndexOf(n); if (k >= 0) while (open.size > k) { open.removeAt(open.size - 1); m.close() } }
                else { m.open(n); if (t.endsWith("/>")) m.close() else open += n }
            }
            return m.line()
        }
    }

    /** Содержимое формулы из ODT: false в [found] - объект не формула. */
    class Reader : XmlWalker() {
        private val m = MathMl(); private var first = true; var found = false; private set
        override fun open(uri: String, name: String, a: Attributes): Boolean { if (first) { first = false; found = name == "math" }; if (!found) return false; m.open(name); return true }
        override fun close(uri: String, name: String) = m.close()
        override fun text(s: String) = m.text(s)
        fun line() = m.line()
    }
}
