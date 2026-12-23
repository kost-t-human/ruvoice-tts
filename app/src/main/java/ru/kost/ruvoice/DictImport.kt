package ru.kost.ruvoice

import java.io.ByteArrayOutputStream
import java.io.InputStream
import ru.kost.ruvoice.text.Replacements

/** Что выйдет, если импортировать файл списком [kind]: сколько строк понято [good], выключено [off], не понято [bad] и первые из
 * непонятных - номер в файле и начало строки. Комментарии и пустые не в счет. */
class DictPreview(val kind: Dicts.Kind, val good: Int, val off: Int, val bad: Int, val first: List<Pair<Int, String>>) {
    val fits get() = good + off
}

/** Просмотр чужого словаря до записи, без Android. */
object DictImport {
    /** Больше примеров непонятного не показать. */
    const val SHOWN = 5
    private const val WIDTH = 80
    /** Системный список на 100 тысяч слов - 4 МБ. Выбрать могли и фильм. */
    private const val MAX_BYTES = 16 shl 20

    fun read(i: InputStream): ByteArray {
        val out = ByteArrayOutputStream(); val b = ByteArray(1 shl 16)
        while (true) { val n = i.read(b); if (n < 0) return out.toByteArray(); out.write(b, 0, n); if (out.size() > MAX_BYTES) throw UserError("словарь больше $MAX_BYTES байт", R.string.book_err_too_big) }
    }

    fun preview(text: String, kind: Dicts.Kind): DictPreview {
        var good = 0; var off = 0; var bad = 0; val first = ArrayList<Pair<Int, String>>()
        text.lineSequence().forEachIndexed { i, raw ->
            val l = Dicts.importLine(raw, kind)
            if (l.startsWith(Dicts.OFF) && clear(l.removePrefix(Dicts.OFF), kind)) off++
            else if (clear(l, kind)) good++
            else if (raw.isNotBlank() && !raw.trimStart().startsWith("#")) {
                bad++
                if (first.size < SHOWN) first += i + 1 to raw.trim().let { s -> s.take(WIDTH).map { if (it.isISOControl()) ' ' else it }.joinToString("") + if (s.length > WIDTH) "…" else "" }
            }
        }
        return DictPreview(kind, good, off, bad, first)
    }

    /** Файл [text] строками списка [kind]. Непонятное ударение, по которому чтение заменило бы слово другим, записано выключенным. */
    fun written(text: String, kind: Dicts.Kind): String = Dicts.importText(text, kind).let { t ->
        if (kind == Dicts.Kind.REPLACE) t else t.lineSequence().joinToString("\n") { if (DictLines.parseStress(it) != null && !clear(it, kind)) Dicts.OFF + it else it }
    }

    /** Понимает ли строку [l] чтение: ее же разборщик, но и то, что он взял бы из нее не то ("злой дух = злой д+ух" в ударениях - "злой" как
     * "дух") или молча пропустил (битое регулярное выражение), - непонятное. */
    private fun clear(l: String, kind: Dicts.Kind): Boolean {
        if ('\u0000' in l) return false   // не текст
        if (kind == Dicts.Kind.REPLACE) {
            val (key, value, regex) = DictLines.parseReplace(l) ?: return false
            return !regex || Replacements.patternError(key) == null && Replacements.replacementError(key, value) == null
        }
        val (word, said) = DictLines.parseStress(l) ?: return false
        if (word.none { it.isLetter() } || said.none { it.isLetter() }) return false
        return plain(word) == plain(said) || '=' !in l && l.split(' ', '\t').count { it.isNotBlank() } == 2
    }
    private fun plain(w: String) = w.lowercase().filter { it != '+' }.replace('ё', 'е').replace('э', 'е')
}
