package ru.kost.ruvoice.text

/** Regex без учета регистра для этого пакета, вместо обычного конструктора с теми же аргументами. До Android 15 (ICU 74) класс с `\p{L}` под
 * IGNORE_CASE собирается миллисекунды: ICU замыкает по регистру все буквы Unicode. У самого `\p{L}` регистра нет, поэтому
 * он и класс с ним стоят в `(?-i:)`; остальной шаблон прежний. На Normalizer это 246 мс против 35 (ICU 72, компьютер). */
@Suppress("FunctionName")
internal fun Regex(pattern: String, option: RegexOption): Regex = Regex(if (option == RegexOption.IGNORE_CASE) letters(pattern) else pattern, setOf(option))

internal fun letters(p: String): String {
    if (LETTER !in p) return p
    val out = StringBuilder(p.length + 64); var i = 0
    while (i < p.length) {
        val from = i; var plain = true
        when {
            p.startsWith(LETTER, i) -> { i += LETTER.length; plain = false }
            p.startsWith("\\Q", i) -> i = p.indexOf("\\E", i).let { if (it < 0) p.length else it + 2 }
            p[i] == '\\' -> i = minOf(i + 2, p.length)
            p[i] == '[' -> {
                var depth = 0; var nested = false
                do {
                    when (p[i]) {
                        '\\' -> i++
                        '[' -> { if (depth++ > 0) nested = true; if (p.getOrNull(i + 1) == '^') i++; if (p.getOrNull(i + 1) == ']') i++ }
                        ']' -> depth--
                    }
                    i++
                } while (depth > 0 && i < p.length)
                // рядом \p{Lu} или вложенный класс - регистр там что то значит
                i = minOf(i, p.length); val set = p.substring(from, i); plain = LETTER !in set || nested || "\\p{Lu}" in set || "\\p{Ll}" in set
            }
            else -> i++
        }
        if (plain) { out.append(p, from, i); continue }
        // повтор внутрь: повтор группы, а не класса, ICU крутит через стек
        if (i < p.length && p[i] in "*+?") i++ else if (p.getOrNull(i) == '{') p.indexOf('}', i).let { if (it > 0) i = it + 1 }
        if (i > from && i < p.length && p[i] in "?+" && p[i - 1] in "*+?}" && !(p[i - 1] == '}' && p.startsWith(LETTER, i - LETTER.length))) i++
        out.append("(?-i:").append(p, from, i).append(')')
    }
    return out.toString()
}
private const val LETTER = "\\p{L}"
