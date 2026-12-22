package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.Para

/** Ударение, которое автор поставил в имени один раз ("Дюпуаза́"), - на всю книгу. Слова из словарей отсеивает SynthJob:
 * там знак передает выговор героя ("Васька́") или различает "за́мок" и "замо́к" в одном месте. */
object NameStress {
    private const val ACUTE = '\u0301'
    private const val VOWELS = "аеёиоуыэюя"
    private val markedRe = Regex("[А-Яа-яЁё]+\u0301[А-Яа-яЁё\u0301]*")
    /** Знаков больше - ударения стоят во всей книге, и разносить нечего. */
    private const val MAX = 3000

    /** Слово строчными без знака -> оно же с "+" перед ударной. Только слова, которые в книге всегда с заглавной, размечены одинаково и сразу, при первом появлении. */
    fun find(paras: List<Para>): Map<String, String> {
        val out = HashMap<String, String>(); val bad = HashSet<String>(); var n = 0
        for (p in paras) if (ACUTE in p.text) for (m in markedRe.findAll(p.text)) {
            if (++n > MAX) return emptyMap()
            val w = m.value; val at = w.indexOf(ACUTE); val bare = w.replace("$ACUTE", ""); val low = bare.lowercase()
            val said = low.substring(0, at - 1) + "+" + low.substring(at - 1)
            val name = w.length == bare.length + 1 && low[at - 1] in VOWELS && bare[0].isUpperCase() && bare.drop(1).all { it.isLowerCase() } && low.count { it in VOWELS } > 1 &&
                !said.endsWith("к+а")   // "Витька\u0301": от "Витёк", а рядом есть "Витька"
            if (!name || out.getOrPut(low) { said } != said) bad += low
        }
        out -= bad
        if (out.isEmpty()) return out
        // встретилось и строчными - не имя; впервые названо без знака - знак дальше передает чей-то выговор ("Пашка́!")
        val met = HashSet<String>()
        for (p in paras) {
            if (out.isEmpty()) break
            val t = p.text; var i = 0
            while (i < t.length) {
                if (!t[i].isLetter()) { i++; continue }
                val s = i; while (i < t.length && (t[i].isLetter() || t[i] == ACUTE)) i++
                val w = t.substring(s, i)
                if (w[0].isLowerCase()) out.remove(w)
                else { val low = w.lowercase().replace("$ACUTE", ""); if (low in out && met.add(low) && ACUTE !in w) out.remove(low) }
            }
        }
        return out
    }

    /** Словарь [dict], а под ним - ударения из книги для слов, которых не знает никто. Только поиск: size и перебор - одного [dict]. */
    class Under(private val names: Map<String, String>, private val dict: Map<String, String>) : Map<String, String> by dict {
        override fun get(key: String) = dict[key] ?: names[key]
        override fun containsKey(key: String) = dict.containsKey(key) || names.containsKey(key)
        override fun isEmpty() = dict.isEmpty() && names.isEmpty()
    }
}
