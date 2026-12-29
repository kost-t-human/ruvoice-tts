package ru.kost.ruvoice.text

/** Японские смайлики из знаков: "(ಥ﹏ಥ)", "(^_^)", "¯\_(ツ)_/¯" (просьба 29.12.2026). На странице их не рвет перенос строки, а
 * правило kaomoji говорит их словом. Обычные скобки ("(1–2)", "(см. ниже)", "(...)") - не они. */
object Kaomoji {
    private val ANY = Regex("""[ヽヾ╰╭ᕙᕦ┌└┬┴┻━─¯\\_/٩ლԅ凸ヘ＼]*[(（ʕ]([^()（）ʕʔ\n]{1,20})[)）ʔ][ﾉノ╯╮╭╰ᕗᕤ┐┘┌└/¯\\_۶ლ︵┻━┬┴─彡✧づつっ]*(?:\s?[┻┬][━─]+[┻┬])?""")
    private const val FACE = "^><•°●◕﹏▽□∀≧≦ಠಥツ・･´`｀¬╯╥◡ʖ¯￣≖◔∇ﾟ╰ಡ◠‿｡˘︶╬益皿◉⊙ᴗᴥ"
    private val WORD = Regex("""[\dA-Za-zА-Яа-яЁё]{2}|\d""")
    private val LETTER = Regex("""[A-Za-zА-Яа-яЁё&&[^oOоОuUwWvTТДд]]""")
    /** Одинаковые глаза по бокам рта. */
    private val PAIR = Regex("""(\S)_+\1|[oOоО]_[oOоО]|([^\p{L}\s])\s?[ω▽□∀益皿ДдロヮᴥᴗoOоО]\s?\2""")

    private fun face(t: String) = t == "ツ" || !WORD.containsMatchIn(t) && (PAIR.containsMatchIn(t) || t.count { it in FACE } >= 2 && !LETTER.containsMatchIn(t))

    fun find(s: String): List<IntRange> = if (s.none { it == '(' || it == '（' || it == 'ʕ' }) emptyList()
        else ANY.findAll(s).filter { face(it.groupValues[1]) }.map { it.range }.toList()

    /** Смайлики словами. */
    fun speak(s: String): String {
        val all = find(s); if (all.isEmpty()) return s
        val out = StringBuilder(); var at = 0
        for (r in all) {
            out.append(s, at, r.first); while (out.isNotEmpty() && out.last().isWhitespace()) out.setLength(out.length - 1)
            if (out.isNotEmpty()) out.append(if (out.last() in ".,!?…;:") " " else ", ")
            out.append(mood(s.substring(r))); at = r.last + 1
            val next = s.drop(at).trimStart().firstOrNull() ?: continue
            if (next.isLetterOrDigit() || next in "«\"(—–") out.append(",")
        }
        return out.append(s, at, s.length).toString()
    }

    /** Все, что говорит [mood]: этих слов в книге нет. */
    val WORDS = listOf("плачет", "переворачивает стол", "пожимает плечами", "улыбается", "недоволен", "удивляется", "смайлик")

    private fun mood(t: String): String {
        fun has(any: String) = t.any { it in any }
        return when {
            has("ಥ╥") || Regex("[TТ;；]_*[ω﹏]?_*[TТ;；]").containsMatchIn(t) -> WORDS[0]
            has("┻┬") -> WORDS[1]
            has("ツ") && has("¯") -> WORDS[2]
            has("^◕◡‿▽∀ω◠ᴗᴥツヮ︶") -> WORDS[3]
            has("ಠ><≖¬益皿`｀Дд") -> WORDS[4]
            has("oOоО⊙◉") -> WORDS[5]
            else -> WORDS[6]
        }
    }
}
