package ru.kost.ruvoice

import ru.kost.ruvoice.text.Replacements

/**
 * Чистый разбор/форматирование строк user_stress.txt и user_replace.txt для табличных
 * редакторов настроек (см. Prefs.userDict / Replacements.parse — тот же формат файлов,
 * здесь только для UI: список записей и диалоги редактирования).
 */
object DictLines {
    // «і» — для белорусских слов в общем словаре ударений, в русских её нет
    private const val VOWELS = BookAccent.VOWELS

    /** «слово вариант» → (слово, вариант); пустые, #-строки и строки без второго слова — null.
     * Без Regex: системный словарь — 100 тыс. строк, split по «\s+» стоил секунды первой фразе после запуска.
     * Пробел — как \s в Java: ASCII-пробел, \t, \n, \u000B, \f, \r. */
    fun parseStress(line: String): Pair<String, String>? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#")) return null
        fun space(c: Char) = c == ' ' || c in '\t'..'\r'
        var i = 0; while (i < t.length && !space(t[i])) i++
        if (i == t.length) return null
        var j = i; while (space(t[j])) j++
        var k = j; while (k < t.length && !space(t[k])) k++
        return t.substring(0, i) to t.substring(j, k)
    }

    /** Строка для сохранения: слово с «+» перед гласной по индексу символа, обе части lowercase. */
    fun formatStress(word: String, vowelIndex: Int): String {
        val w = word.lowercase()
        val variant = w.substring(0, vowelIndex) + "+" + w.substring(vowelIndex)
        return "$w $variant"
    }

    /** То же для слова, которое правят в строке [was]. Ударение прежнее - и строка прежняя: в ней бывает "ё" вместо "е" слова и второе ударение,
     * в чипах их не видно. Сменилось - "ё" остается. */
    fun formatStress(word: String, vowelIndex: Int, was: String?): String {
        val v = was?.let(::parseStress)?.takeIf { it.first.equals(word, ignoreCase = true) }?.second ?: return formatStress(word, vowelIndex)
        if (v.indexOf('+') == vowelIndex) return was
        val bare = v.replace("+", "").takeIf { it.length == word.length } ?: return formatStress(word, vowelIndex)
        return word.lowercase() + " " + bare.substring(0, vowelIndex) + "+" + bare.substring(vowelIndex)
    }

    /** Позиции (индексы символов) гласных букв в слове — по ним строятся чипы диалога. */
    fun vowelPositions(word: String): List<Int> = word.indices.filter { word[it].lowercaseChar() in VOWELS }

    /** Выбор ударения в чипе: (номер слога, всего слогов, ударная буква) — чтобы «моло́ко» и «молоко́»
     * различались не только значком ударения: номер слога TalkBack скажет любым голосом. */
    fun syllable(word: String, pos: Int): Triple<Int, Int, Char> {
        val all = vowelPositions(word)
        return Triple(all.indexOf(pos) + 1, all.size, word[pos].lowercaseChar())
    }

    /** Границы русского, белорусского («і», «ў») или украинского («є», «ї», «ґ») слова (буквы и «+») вокруг позиции курсора
     * в свободном тексте замены; null, если курсор не касается слова. Курсор на границе прилипает к слову слева. */
    fun wordRangeAt(text: String, cursor: Int): IntRange? {
        fun isW(i: Int) = i in text.indices && (text[i].lowercaseChar() in 'а'..'я' || text[i] == 'ё' || text[i] == '+' || text[i].lowercaseChar() in "іўєїґ")
        var start = cursor.coerceIn(0, text.length)
        if (!isW(start) && !isW(start - 1)) return null
        while (isW(start - 1)) start--
        var end = start
        while (isW(end)) end++
        return start until end
    }

    /** Слово из [range] получает «+» перед гласной по индексу [vowelPos] внутри слова без «+»;
     * прежний «+» в этом слове убирается, null — просто снять ударение. */
    fun setWordStress(text: String, range: IntRange, vowelPos: Int?): String {
        val bare = text.substring(range).replace("+", "")
        val word = if (vowelPos == null) bare else bare.substring(0, vowelPos) + "+" + bare.substring(vowelPos)
        return text.replaceRange(range, word)
    }

    /** Звездочка-маска в ключе или замене: вместо выделенного [from]..[to], а курсор внутри слова - вместо слова целиком. Рядом со
     * словом она приписывается к нему (`прочита*`). Новый текст, место курсора и слово, которое она заменила целиком. */
    fun star(text: String, from: Int, to: Int): Triple<String, Int, String?> {
        val word = if (from < to) wordRangeAt(text, from)?.takeIf { it.first == from && it.last == to - 1 }
            else wordRangeAt(text, from)?.takeIf { it.first < from && from <= it.last }
        val r = word ?: (from until to)
        return Triple(text.replaceRange(r.first, r.last + 1, "*"), r.first + 1, word?.let { text.substring(it).replace("+", "") })
    }
    /** Слово [word], которое в ключе [key] стояло с места [at], в замене [value] - тоже звездочкой: иначе вместо любого слова прочлось бы одно.
     * Повторов в ключе и замене не поровну - не угадать, какой из них, замена прежняя. */
    fun starWord(value: String, key: String, at: Int, word: String): String {
        fun same(t: String) = t.indices.mapNotNull { i -> wordRangeAt(t, i)?.takeIf { it.first == i && t.substring(it).replace("+", "").equals(word, true) } }
        val inKey = same(key); val inValue = same(value)
        return if (inKey.size == inValue.size) inValue.getOrNull(inKey.indexOfFirst { it.first == at })?.let { value.replaceRange(it, "*") } ?: value else value
    }

    /** «твор+ог» → «творо́г»: «+» убирается, следующая за ним гласная получает
     * комбинируемое ударение U+0301. Без «+» слово возвращается как есть. Лишние «+» после
     * первого (не должны появляться в норме) молча вырезаются, а не превращаются в текст. */
    fun accentDisplay(variant: String): String {
        val i = variant.indexOf('+')
        if (i < 0 || i + 1 >= variant.length) return variant.replace("+", "")
        return variant.substring(0, i) + variant[i + 1] + '́' + variant.substring(i + 2).replace("+", "")
    }

    /** «[~]ключ = замена» → (ключ без «~», замена, regex?); пустые, #-строки и строки без «=» — null. */
    fun parseReplace(line: String): Triple<String, String, Boolean>? {
        val (rawKey, value) = Replacements.split(line) ?: return null
        val isRegex = rawKey.startsWith("~")
        val key = rawKey.removePrefix("~")
        if (key.isEmpty()) return null
        return Triple(key, value, isRegex)
    }

    /** Regex, в котором нет « = », и в конце « =» тоже: по нему строку списка режут на ключ и замену. */
    private fun uncut(regex: String) = Regex(" =(?= |$)").replace(regex) { m ->
        // внутри \Q...\E обратная черта - просто знак
        val quoted = regex.lastIndexOf("\\Q", m.range.first).let { it >= 0 && regex.lastIndexOf("\\E", m.range.first) < it }
        if (quoted) " \\E\\=\\Q" else " \\="
    }
    /** Строка для сохранения: «~ключ = замена» при regex, иначе «ключ = замена»; «#» в начале ключа удваивается, иначе это комментарий,
     * а « = » внутри regex экранируется ([uncut]). */
    fun formatReplace(key: String, value: String, isRegex: Boolean): String {
        val k = if (isRegex) "~" + uncut(key) else if (key.startsWith("#") && !key.startsWith("##")) "#$key" else key
        return "$k = $value"
    }
}
