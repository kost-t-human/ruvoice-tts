package ru.kost.ruvoice.text

/**
 * Правило bracket_note: «скобка открывается» и «скобка закрывается», чтобы на слух было понятно, что это дополнение к тексту
 * (просьба 27.12.2026). Молчит о скобках, внутри которых нет слова: номера «(3)», формулы, сноски «[12]», смайлики; о
 * приклеенных к слову - «друг(и)», «f(x)»; о скобке без пары. Слова встают как у кавычек ([QuoteNote.note]).
 */
object BracketNote {
    private val wordRe = Regex("""\p{L}\p{M}*\+?\p{L}""")

    fun apply(text: String, open: String, close: String): String {
        if (open.isBlank() && close.isBlank() || text.none { it in "([" }) return text
        val sides = LinkedHashMap<Int, Pair<QuoteNote.Side, Int>>(); val stack = ArrayList<Int>()
        for ((i, c) in text.withIndex()) {
            if (c in "([") { stack += i; continue }
            if (c !in ")]") continue
            val at = stack.indexOfLast { text[it] == if (c == ')') '(' else '[' }; if (at < 0) continue
            val from = stack[at]; while (stack.size > at) stack.removeAt(stack.lastIndex)
            if (from > 0 && text[from - 1].isLetterOrDigit() || !wordRe.containsMatchIn(text.substring(from + 1, i))) continue
            sides[from] = QuoteNote.Side.OPEN to i; sides[i] = QuoteNote.Side.CLOSE to -1
        }
        return if (sides.isEmpty()) text else QuoteNote.note(text, sides, open, close)
    }
}
