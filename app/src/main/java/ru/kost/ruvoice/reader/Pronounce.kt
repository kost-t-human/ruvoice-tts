package ru.kost.ruvoice.reader

import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.text.Replacements

/** Поправка произношения слова из книги, решения без Android. [range] - слово в тексте абзаца [para]. */
class Pronounce(val para: Para, val range: IntRange) {
    enum class Scope { /** Только это место книги. */ PARA, /** Слово вместе с соседним, во всех книгах. */ PAIR, /** Во всех книгах. */ ALL }

    /** Слово, как его знают словари: без значков ударения и мягких переносов, дефис обычный. */
    val word: String = clean(para.text.substring(range))
    /** Соседнее слово с разделителем: "замок| на" - справа, "старый |замок" - слева, если справа нет. */
    private val after: String = Regex("^(,?)\\s+").find(para.text.substring(range.last + 1))?.let { gap ->
        WORD.find(para.text, range.last + 1 + gap.value.length)?.takeIf { it.range.first == range.last + 1 + gap.value.length }?.let { gap.groupValues[1] + " " + clean(it.value).lowercase() }
    }.orEmpty()
    private val before: String = if (after.isNotEmpty()) "" else WORD.findAll(para.text.substring(0, range.first)).lastOrNull()?.let { m ->
        Regex("(,?)\\s+").matchEntire(para.text.substring(m.range.last + 1, range.first))?.let { clean(m.value).lowercase() + it.groupValues[1] + " " }
    }.orEmpty()
    /** Сочетание для подписи и ключа; null - соседа в этом предложении нет. */
    val pair: String? = (before + word.lowercase() + after).takeIf { before.isNotEmpty() || after.isNotEmpty() }

    /** Слово с ударением на гласной [vowel] (место в [word]). */
    fun stressed(vowel: Int) = word.substring(0, vowel) + "+" + word.substring(vowel)

    /** Что записать: замена места в книге. */
    fun edit(say: String) = ParaEdit(para.start, range.first, range.last + 1, say)

    /** Строка в свой список: [say] - как читать, пусто - не читать. Ударение на слово целиком идет в ударения, остальное -
     * в замены. */
    fun line(scope: Scope, say: String): Pair<Dicts.Kind, String> {
        val key = word.lowercase()
        val stress = '+' in say && say.replace("+", "").lowercase() == key
        val v = if (stress) say.lowercase() else say
        return when {
            scope == Scope.PAIR -> Dicts.Kind.REPLACE to DictLines.formatReplace(pair!!, if (v.isEmpty()) (before + after).trim(' ', ',') else before + v + after, false)
            stress -> Dicts.Kind.STRESS to "$key $v"
            else -> Dicts.Kind.REPLACE to DictLines.formatReplace(key, v, false)
        }
    }

    companion object {
        /** Слово книги: с дефисом и апострофом целиком. */
        val WORD = Regex("[\\p{L}\\p{M}]+(?:[-'\u2019][\\p{L}\\p{M}]+)*")
        private fun clean(s: String) = s.filter { it != '\u0301' && it != '\u00AD' }.replace('\u2019', '\'')

        /** Слово, на которое показали: [at] - место в тексте абзаца, конец слова тоже считается. */
        fun wordAt(text: String, at: Int): IntRange? = WORD.findAll(text).firstOrNull { at in it.range.first..it.range.last + 1 }?.range

        /** Правки книги вместе с [e]: прежние на этом же месте уходят. */
        fun with(edits: List<ParaEdit>, e: ParaEdit): List<ParaEdit> = edits.filter { it.paraStart != e.paraStart || it.to <= e.from || it.from >= e.to } + e

        /** Чей список не даст услышать строку [line] из "Основного"; null - ничей. [stress], [replace] - включенные свои списки по
         * порядку чтения, вместе с "Основным": при одном слове побеждает поздний, а замены слова идут раньше ударений. */
        fun blocker(kind: Dicts.Kind, line: String, stress: List<Pair<String, List<String>>>, replace: List<Pair<String, List<String>>>): String? {
            fun later(l: List<Pair<String, List<String>>>) = l.drop(l.indexOfFirst { it.first == Dicts.MAIN } + 1)
            if (kind == Dicts.Kind.REPLACE) {
                val (k, v) = Replacements.split(line) ?: return null
                return later(replace).firstOrNull { (_, lines) -> lines.any { l -> Replacements.split(l)?.let { it.first.equals(k, true) && it.second != v } == true } }?.first
            }
            val (w, v) = DictLines.parseStress(line) ?: return null
            return replace.firstOrNull { (_, lines) -> lines.any { Replacements.split(it)?.first?.removePrefix("$").equals(w, true) } }?.first
                ?: later(stress).firstOrNull { (_, lines) -> lines.any { l -> DictLines.parseStress(l)?.let { it.first.equals(w, true) && !it.second.equals(v, true) } == true } }?.first
        }
    }
}
