package ru.kost.ruvoice.text

/**
 * Правило bracket_note: «скобка открывается» и «скобка закрывается», чтобы на слух было понятно, что это дополнение к тексту
 * (просьба 27.12.2026). Молчит о скобках, внутри которых нет слова: номера «(3)», формулы, сноски «[12]», смайлики; о
 * приклеенных к слову - «друг(и)», «(не)возможно»; о скобке без пары и в ссылке. Слова встают как у кавычек ([QuoteNote.note]).
 * О каких скобках говорить, выбирают отдельно ([Rules.brackets]). Угловой скобкой не считается знак сравнения, стрелка и тег.
 */
object BracketNote {
    private val wordRe = Regex("""\p{L}\p{M}*(?:\+[аеёиоуыэюяіїєў])?\p{L}|\p{L}\+[аеёиоуыэюяіїєў]""", RegexOption.IGNORE_CASE)
    /** Ссылка вместе со скобками внутри нее; закрывающая за ссылкой - уже не ее. */
    private val linkRe = Regex("""(?:https?://|www\.)[^\s()\[\]]*(?:\([^\s()]*\)[^\s()\[\]]*)*""", RegexOption.IGNORE_CASE)
    /** Перед скобкой номер строки: «а именно: 1) дом, 2) сад». */
    private val itemRe = Regex("""\s(?:\d{1,2}|\p{L})$""")

    private const val OPENS = "([{<⟨〈"
    private const val CLOSES = ")]}>⟩〉"
    /** Внутри угловых скобок тег или адрес почты, а не слова. */
    private val tagRe = Regex("""/?[a-z][a-z0-9]*(?:\s[^<>]*=[^<>]*)?\s?/?|\S+@\S+""", RegexOption.IGNORE_CASE)

    /** [kinds] - открывающие скобки, о которых говорить. */
    fun apply(text: String, open: String, close: String, kinds: String = "(["): String =
        if (open.isBlank() && close.isBlank()) text else sides(text, kinds).let { if (it.isEmpty()) text else QuoteNote.note(text, it, open, close) }

    /** Место скобки - какая она и где ее пара. Маркеры {pause:N} и {prosody} - не скобки. */
    internal fun sides(source: String, kinds: String): Map<Int, Pair<QuoteNote.Side, Int>> {
        if (source.none { it in kinds }) return emptyMap()
        val text = Marks.blank(source)
        val sides = LinkedHashMap<Int, Pair<QuoteNote.Side, Int>>(); val stack = ArrayList<Int>()
        /** «<» и «>» у текста вплотную; «a < b», «->», «<=» и вторая из «<<» - другое. */
        fun angle(i: Int) = when (text[i]) {
            '<' -> text.getOrNull(i + 1).let { it != null && !it.isWhitespace() && it !in "<-=" }
            '>' -> text.getOrNull(i - 1).let { it != null && !it.isWhitespace() && it !in ">-=" }
            else -> true
        }
        val links = linkRe.findAll(text).map { it.range }.toList()
        fun face(i: Int) = (if (text.getOrNull(i - 1) == '-') i - 2 else i - 1).let { text.getOrNull(it) in listOf(':', ';', '=') }
        val marks = text.indices.filter { i -> (text[i] in kinds || CLOSES.indexOf(text[i]).let { it >= 0 && OPENS[it] in kinds }) && angle(i) && !face(i) && links.none { i in it } }
        fun item(i: Int) = text[i] == ')' && itemRe.containsMatchIn(text.substring(maxOf(0, i - 3), i))
        /** Сколько скобок закроется дальше места [i] без своей открывающей; номера не в счет. */
        fun owed(i: Int): Int { var n = 0; var depth = 0; for (j in marks) if (j > i) { if (text[j] == '(') depth++ else if (text[j] == ')' && !item(j)) { if (depth > 0) depth-- else n++ } }; return n }
        for (i in marks) {
            val c = text[i]
            if (c in OPENS) { stack += i; continue }
            if (item(i) && owed(i) >= stack.count { text[it] == '(' }) continue
            val at = stack.indexOfLast { text[it] == OPENS[CLOSES.indexOf(c)] }; if (at < 0) continue
            val from = stack[at]; while (stack.size > at) stack.removeAt(stack.lastIndex)
            if (from > 0 && text[from - 1].isLetterOrDigit() || text.getOrNull(i + 1)?.isLetterOrDigit() == true || !wordRe.containsMatchIn(text.substring(from + 1, i)) || c == '>' && tagRe.matches(text.substring(from + 1, i))) continue
            sides[from] = QuoteNote.Side.OPEN to i; sides[i] = QuoteNote.Side.CLOSE to -1
        }
        return sides
    }
}
