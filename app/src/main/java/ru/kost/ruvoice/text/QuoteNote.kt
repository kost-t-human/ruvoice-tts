package ru.kost.ruvoice.text

/**
 * Правило quote_note: «кавычки открываются» и «кавычки закрываются» там, где они стоят (просьба с 4pda, 24.12.2026).
 *
 * Слова ставим внутрь кавычек, а сами знаки остаются по краям: по ним Pipeline узнаёт прямую речь. Вопрос и восклицание в
 * кавычках отделяем точкой, чтобы интонация досталась им, а не пояснению.
 */
object QuoteNote {
    private const val STOP = ".!?…"
    /** Эти скобки слово заменяет совсем: иначе «<» прозвучит еще и как «меньше». */
    private const val DROPPED = "{}<>⟨⟩〈〉"
    internal enum class Side { OPEN, CLOSE }

    /** Пустое [open] или [close] - об этой кавычке молчать. */
    fun apply(text: String, open: String, close: String): String {
        if (open.isBlank() && close.isBlank() || text.none { it in "«»„“”\"" } || text.none { it.isLetterOrDigit() }) return text
        return note(text, sides(text), open, close)
    }

    /** Слова [open] и [close] у знаков [sides]: место знака - какой он и где его пара (-1 - нет). */
    internal fun note(text: String, sides: Map<Int, Pair<Side, Int>>, open: String, close: String): String {
        val out = StringBuilder()
        for ((i, c) in text.withIndex()) when (sides[i]?.first) {
            Side.OPEN -> if (open.isBlank()) out.append(c) else {
                val c = if (c in DROPPED) "" else c
                if (out.trimEnd().lastOrNull()?.isLetterOrDigit() == true) { out.setLength(out.trimEnd().length); out.append(", ") }
                val end = sides.getValue(i).second
                val phrase = end < 0 || text.substring(i + 1, end).trimEnd().lastOrNull()?.let { it in STOP } == true
                out.append(c).append(open).append(if (phrase) ". " else ", ")
            }
            Side.CLOSE -> if (close.isBlank()) out.append(c) else {
                val c = if (c in DROPPED) "" else c
                val last = out.trimEnd().lastOrNull(); val phrase = last != null && last in STOP
                out.append(if (phrase) " " + close.replaceFirstChar { it.uppercaseChar() } else if (last != null && last in ",;:–—-") " $close" else ", $close").append(c)
                val next = text.substring(i + 1).trimStart().firstOrNull()
                if (next != null && (next.isLetterOrDigit() || next in "«„(")) out.append(if (phrase && next.isUpperCase()) '.' else ',')
            }
            null -> out.append(c)
        }
        return out.toString()
    }

    /** Место кавычки - какая она и где ее пара (-1 - нет). Прямая и «“» бывают с обеих сторон: видно по соседям. */
    internal fun sides(t: String): Map<Int, Pair<Side, Int>> {
        val out = LinkedHashMap<Int, Pair<Side, Int>>(); val open = ArrayList<Int>()
        for ((i, c) in t.withIndex()) {
            val side = when (c) {
                '«', '„' -> Side.OPEN
                '»' -> Side.CLOSE
                '"', '“', '”' -> {
                    val prev = t.getOrNull(i - 1); val next = t.getOrNull(i + 1)
                    val before = prev == null || prev.isWhitespace() || prev in "([{«„“—–-/"
                    val after = next != null && !next.isWhitespace() && next !in ".,;:!?…)]}»"
                    when {
                        prev?.isLetterOrDigit() == true && next?.isLetterOrDigit() == true -> null   // «об"явление»
                        c == '"' && open.isEmpty() && prev?.isDigit() == true -> null                // дюймы и секунды: 15,6"
                        before && after -> Side.OPEN
                        before && open.isEmpty() -> if (next == null) null else Side.OPEN
                        else -> Side.CLOSE
                    }
                }
                else -> null
            } ?: continue
            if (side == Side.OPEN) { open += i; out[i] = side to -1 }
            else { open.removeLastOrNull()?.let { out[it] = Side.OPEN to i }; out[i] = side to -1 }
        }
        return out
    }
}
