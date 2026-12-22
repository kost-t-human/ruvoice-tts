package ru.kost.ruvoice.reader

import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.text.Replacements

/** Поправка произношения слова из книги, решения без Android. [range] - слово в тексте абзаца [para]. */
class Pronounce(val para: Para, val range: IntRange) {
    enum class Scope { /** Только это место книги. */ PARA, /** Слово вместе с соседним, во всех книгах. */ PAIR, /** Во всех книгах. */ ALL }

    /** Слово, как его знают словари: без значков ударения и мягких переносов, дефис обычный. */
    val word: String = clean(para.text.substring(range))
    /** Соседнее слово с разделителем, как в книге: "замок| на" - справа, "старый |замок" - слева, если справа нет. */
    private val after: String = Regex("^(,?)\\s+").find(para.text.substring(range.last + 1))?.let { gap ->
        WORD.find(para.text, range.last + 1 + gap.value.length)?.takeIf { it.range.first == range.last + 1 + gap.value.length }?.let { gap.groupValues[1] + " " + clean(it.value) }
    }.orEmpty()
    private val before: String = if (after.isNotEmpty()) "" else WORD.findAll(para.text.substring(0, range.first)).lastOrNull()?.let { m ->
        Regex("(,?)\\s+").matchEntire(para.text.substring(m.range.last + 1, range.first))?.let { clean(m.value) + it.groupValues[1] + " " }
    }.orEmpty()
    /** Сочетание для подписи и ключа; null - соседа в этом предложении нет. */
    val pair: String? = (before + word + after).lowercase().takeIf { before.isNotEmpty() || after.isNotEmpty() }

    /** Слово с ударением на гласной [vowel] (место в [word]). */
    fun stressed(vowel: Int) = word.substring(0, vowel) + "+" + word.substring(vowel)

    /** Что записать: замена места в книге. */
    fun edit(say: String) = ParaEdit(para.start, range.first, range.last + 1, say, para.text.substring(range))

    /** Прежние правки этого места. */
    fun here(edits: List<ParaEdit>) = edits.filter { it.paraStart == para.start && it.fits(para.text) && it.to > range.first && it.from <= range.last }

    /** Строка в свой список: [say] - как читать, пусто - не читать. Ударение на слово целиком идет в ударения, остальное -
     * в замены; слово с апострофом тоже: словарь ударений русского языка его не ищет. */
    fun line(scope: Scope, say: String): Pair<Dicts.Kind, String> {
        val key = word.lowercase()
        val stress = '+' in say && say.replace("+", "").lowercase() == key
        val v = if (stress) say.lowercase() else say
        return when {
            // одни ударения - строчными: регистр тогда берется из текста (Replacements.stressOnly)
            scope == Scope.PAIR -> Dicts.Kind.REPLACE to DictLines.formatReplace(pair ?: key, if (v.isEmpty()) (before + after).trim(' ', ',') else if (stress) (before + v + after).lowercase() else before + v + after, false)
            stress && '\'' !in key -> Dicts.Kind.STRESS to "$key $v"
            else -> Dicts.Kind.REPLACE to DictLines.formatReplace(key, v, false)
        }
    }

    companion object {
        /** Слово книги: с дефисом и апострофом целиком, мягкий перенос его не рвет. Без буквы (одинокий перенос или ударение) - не слово. */
        val WORD = Regex("\u00AD*\\p{L}[\\p{L}\\p{M}\u00AD]*(?:[-'\u2019]\u00AD*\\p{L}[\\p{L}\\p{M}\u00AD]*)*")
        private fun clean(s: String) = s.filter { it != '\u0301' && it != '\u00AD' }.replace('\u2019', '\'')

        /** Слово, на которое показали: [at] - место в тексте абзаца, конец слова тоже считается. */
        fun wordAt(text: String, at: Int): IntRange? = WORD.findAll(text).firstOrNull { at in it.range.first..it.range.last + 1 }?.range
    }
}

/** Включенные списки так, как их сложит книга ([ru.kost.ruvoice.DictCache.replacements]), но только строки, которые могут задеть
 * абзац слова [p]: прозвучит ли здесь новая строка. [replace] - имя списка и строки по порядку чтения, "Основной" среди них;
 * [stress] - свои списки ударений после "Основного"; [user] - слова, о которых пользователь сказал сам; [edits] - правки книги. */
class PronounceCheck(private val p: Pronounce, doc: BookDoc, edits: List<ParaEdit>, private val user: Set<String>,
                     replace: List<Pair<String, List<String>>>, stress: List<Pair<String, List<String>>>) {
    private val key = p.word.lowercase()
    /** Абзац, где это слово осталось одно: такие же рядом закрыты и ответ не путают. */
    private val text: String
    private val replace: List<Pair<String, List<String>>>
    private val later: String?

    init {
        val same = Pronounce.WORD.findAll(p.para.text).map { Pronounce(p.para, it.range) }.filter { it.range != p.range && it.word.equals(p.word, true) }
        val taken = p.here(edits)
        val others = same.fold(edits.filter { it !in taken }) { l, o -> l.filter { it !in o.here(l) } + o.edit("ъ".repeat(o.word.length)) }
        text = TtsTexts.build(p.para, 0, doc, false, others, "", "", "").text
        val words = TOKEN.findAll(text.lowercase()).mapTo(HashSet()) { it.value }
        this.replace = replace.map { (n, lines) -> n to lines.filter { l ->
            Replacements.split(l)?.first?.let { k -> k.startsWith("~") || '*' in k || TOKEN.findAll(k.lowercase()).all { it.value in words } } == true } }
        later = stress.flatMap { it.second }.lastOrNull { DictLines.parseStress(it)?.first.equals(key, true) }
    }

    /** Что здесь прозвучит вместо строки [line]: ключ сильнейшего правила; null - прозвучит [say], как просили. */
    fun blocker(kind: Dicts.Kind, line: String, say: String): String? {
        val replaces = kind == Dicts.Kind.REPLACE
        val probe = if (replaces) Replacements.split(line)?.first ?: return null else key
        val all = DictCache.oneWord(probe)?.let { user + it } ?: user
        val mine = if (replaces) "$probe = $MARK" else null
        val lines = replace.flatMap { (n, l) -> (if (n == Dicts.SYSTEM) l.filter { DictCache.keeps(it, all) } else l) + (if (n == Dicts.MAIN) listOfNotNull(mine) else emptyList()) }
        val out = marks(Replacements.parse(lines).apply(text))
        if (MARK in out || say.isNotEmpty() && has(out, say)) return null
        if (!replaces && has(out, key)) return later?.takeIf { !DictLines.parseStress(it)?.second.equals(say, true) }
        if (!has(marks(text), probe)) return ""
        return lines.filter { it != mine }.sortedByDescending { Replacements.split(it)?.first?.length ?: 0 }
            .firstOrNull { !has(marks(Replacements.parse(listOf(it)).apply(text)), probe) }?.let { Replacements.split(it)?.first } ?: probe
    }

    private fun has(t: String, w: String) = Regex("(?<![\\p{L}\\d+])" + Regex.escape(w) + "(?![\\p{L}\\d+])", RegexOption.IGNORE_CASE).containsMatchIn(t.replace('\u2019', '\'').replace('\u00A0', ' '))
    /** Ударение, которое поставил автор книги, - как "+". */
    private fun marks(t: String) = t.replace(Regex("(\\p{L})\u0301"), "+$1")

    private companion object {
        const val MARK = "\uE000"
        val TOKEN = Regex("[\\p{L}\\d]+")
    }
}
