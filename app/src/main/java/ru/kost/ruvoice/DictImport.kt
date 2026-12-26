package ru.kost.ruvoice

import java.io.ByteArrayOutputStream
import java.io.InputStream
import ru.kost.ruvoice.text.Replacements

/** Что выйдет, если импортировать файл списком [kind]: сколько строк понято [good], выключено [off], не понято [bad] и первые из
 * непонятных - номер в файле и начало строки. Комментарии и пустые не в счет. */
class DictPreview(val kind: Dicts.Kind, val good: Int, val off: Int, val bad: Int, val first: List<Pair<Int, String>>) {
    val fits get() = good + off
}

/** Чужой словарь против своего списка: [add] - строки, которых в своем нет, [same] - сколько таких же, [rivals] - где свое чтение другое,
 * [bad] - непонятные, в свой список они не идут. */
class DictMerge(val add: List<String>, val same: Int, val rivals: List<Rival>, val bad: Int) {
    /** Своя строка [mine] с номером [at] и строка файла [file] с тем же ключом. Свою могли и выключить. */
    class Rival(val at: Int, val mine: String, val file: String)

    /** Свой список [was] вместе с файлом; из [rivals] взято чтение файла у [take] (номера), его строка встает на место своей. */
    fun text(was: String, take: Set<Int>): String {
        val l = was.split('\n').toMutableList()
        for (i in take) l[rivals[i].at] = rivals[i].file
        val t = l.joinToString("\n")
        return if (add.isEmpty()) t else t + (if (t.isEmpty() || t.endsWith("\n")) "" else "\n") + add.joinToString("") { it + "\n" }
    }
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

    /** Что даст файл [text], если добавить его в свой список [mine]. Действует нижняя из строк с одним ключом, включенная - раньше
     * выключенной. Регулярные выражения не сравнить: лишними считаются только точные копии. */
    fun merge(mine: String, text: String, kind: Dicts.Kind): DictMerge {
        class Line(val at: Int, val text: String, val value: String, val on: Boolean)
        val own = HashMap<String, Line>(); val whole = HashSet<String>()
        fun HashMap<String, Line>.take(at: Int, l: String): Boolean {
            val body = l.removePrefix(Dicts.OFF); val on = body.length == l.length
            val (key, value) = DictClean.entry(kind, body) ?: return false
            if (on || get(key)?.on != true) put(key, Line(at, l, value, on))
            return true
        }
        mine.split('\n').forEachIndexed { i, raw -> val l = raw.trim(); if (!own.take(i, l)) whole += l.removePrefix(Dicts.OFF) }
        val file = HashMap<String, Line>(); val add = java.util.TreeMap<Int, String>(); val rivals = ArrayList<DictMerge.Rival>(); var same = 0; var bad = 0
        text.lineSequence().forEachIndexed { i, raw ->
            val l = Dicts.importLine(raw, kind).trim()
            if (l.isEmpty() || l.startsWith("#") && !l.startsWith("##") && !l.startsWith(Dicts.OFF)) return@forEachIndexed
            val body = l.removePrefix(Dicts.OFF)
            if (!clear(body, kind)) bad++ else if (!file.take(i, l)) { if (whole.add(body)) add[i] = l else same++ }
        }
        for ((key, f) in file.entries.sortedBy { it.value.at }) {
            val m = own[key]
            if (m == null) add[f.at] = f.text
            else if (m.value == f.value && (m.on || !f.on)) same++
            else if (f.on) rivals += DictMerge.Rival(m.at, m.text, f.text)
        }
        return DictMerge(add.values.toList(), same, rivals, bad)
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
