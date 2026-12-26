package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Splitter
import ru.kost.ruvoice.text.TextLayer

object Sentences {
    private const val OPENERS = "—–-«„“([\u201C"

    /**
     * Начала предложений абзаца в исходном тексте, первое 0; их ровно столько, сколько предложений у [Splitter.sentences].
     * Splitter переписывает знаки (многоточие, тире, пробел после точки), но буквы и цифры не меняет, поэтому
     * выравнивание идет по ним: у предложения считаются буквы и цифры, в исходном тексте отсчитывается столько же,
     * началом следующего служит следующая буква или цифра, сдвинутая влево на открывающие знаки ("—", "«", "(", "\"").
     * Предложение без букв и цифр ("…") начинается с первого непробельного знака после конца прошлого.
     * Если исходный текст кончился раньше (не должно быть), оставшиеся начала равны последнему.
     * [tidy]: предложения как без лишних пробелов книги ([Spaces]), места в исходном тексте.
     */
    fun starts(paraText: String, rules: Rules, layer: TextLayer, tidy: Boolean = false): IntArray {
        if (tidy) {
            val s = Spaces.hide(paraText); val at = s.indices.filter { s[it] != Spaces.HIDDEN }
            if (at.size < s.length) return starts(paraText.slice(at), rules, layer).map { at[it] }.toIntArray()
        }
        val t = paraText.replace('\t', ' ')   // ячейки таблицы, как в TtsText
        val parts = Splitter.sentences(t, rules, null, layer)
        val out = IntArray(parts.size)
        var cur = 0 // позиция сразу после последней учтенной буквы или цифры
        for ((k, s) in parts.withIndex()) {
            val n = s.count { it.isLetterOrDigit() }
            var from = cur
            if (k > 0) {
                var p = cur
                if (n > 0) {
                    while (p < t.length && !t[p].isLetterOrDigit()) p++
                    from = p
                    // назад по открывающим знакам, но не левее конца прошлого предложения
                    var j = p
                    while (j > cur) {
                        val c = t[j - 1]
                        val opener = c in OPENERS || c == '"' && (j - 1 == 0 || t[j - 2].isWhitespace())
                        if (opener || c.isWhitespace() && j >= 2 && t[j - 2] in OPENERS) j-- else break
                    }
                    while (j < p && t[j].isWhitespace()) j++
                    out[k] = if (p >= t.length) maxOf(out[k - 1], t.length - 1).coerceAtLeast(0) else j
                } else {
                    // без букв: пропустить хвост знаков прошлого предложения и пробелы
                    while (p < t.length && !t[p].isWhitespace()) p++
                    while (p < t.length && t[p].isWhitespace()) p++
                    out[k] = p.coerceAtMost(maxOf(t.length - 1, 0))
                    from = p
                    while (from < t.length && !t[from].isWhitespace() && !t[from].isLetterOrDigit()) from++
                }
            }
            // пройти n букв и цифр от from
            var left = n; var i = from
            while (left > 0 && i < t.length) { if (t[i].isLetterOrDigit()) left--; i++ }
            cur = i
            if (n == 0) cur = maxOf(cur, from)
        }
        return out
    }
}
