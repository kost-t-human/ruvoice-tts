package ru.kost.ruvoice.reader

import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.text.WordForms

/** Другой падеж слова, которое поправили: [word] - как стоит в книге, [said] - как читать, [n] - сколько раз он в ней. [doubt] - почему не отмечен
 * сразу, null - отмечен. */
class OtherForm(val word: String, val said: String, val n: Int, val doubt: Doubt? = null) {
    enum class Doubt { /** Ударение в этом падеже может быть на другом слоге. */ STRESS, /** Так же пишется другое слово, или само оно читается по-разному. */ OTHER, /** Его уже правили. */ OWN }

    private val key get() = word.lowercase()
    /** Строка для всех книг. Где так же пишется другое слово, правится только с заглавной буквы: "$Марка". */
    fun line(): Pair<Dicts.Kind, String> = if (doubt == Doubt.OTHER && word[0].isUpperCase()) Dicts.Kind.REPLACE to DictLines.formatReplace("$$word", said, false)
        else if (said.replace("+", "").equals(word, true)) Dicts.Kind.STRESS to "$key ${said.lowercase()}" else Dicts.Kind.REPLACE to DictLines.formatReplace(key, said, false)

    companion object {
        /** Правки книги [edits], когда вместе со словом записаны [forms]: на всю книгу или, в список для всех книг, - без тех, что заглушили бы его. */
        fun save(edits: List<ParaEdit>, forms: List<OtherForm>, scope: Pronounce.Scope): List<ParaEdit> {
            val keys = forms.mapTo(HashSet()) { it.key }
            return edits.filterNot { it.whole && it.word in keys } + (if (scope == Pronounce.Scope.BOOK) forms.map { ParaEdit(ParaEdit.BOOK, 0, 0, it.said, it.key) } else emptyList())
        }
    }
}

/** Какие падежи слова предложить поправить вместе с ним, решения без Android. */
object OtherForms {
    /** Слово книги: сколько раз и сколько из них строчными. */
    class Seen(var all: Int = 0, var low: Int = 0)
    /** Как слово само по себе читается сейчас. [own] - о нем есть своя строка, [listed] - ударение из словаря, а не угадано, [homo] - решают соседи. */
    class Now(val said: String?, val own: Boolean = false, val listed: Boolean = false, val homo: Boolean = false)

    /** Слова книги с началом [prefix], строчными; null - [stop]. */
    fun seen(paras: Sequence<Para>, prefix: String, stop: () -> Boolean = { false }): Map<String, Seen>? {
        val out = HashMap<String, Seen>()
        for (p in paras) {
            if (stop()) return null
            val t = p.text
            if ('\u00AD' !in t && '\u0301' !in t && !t.contains(prefix, true)) continue
            for (w in Pronounce.WORD.findAll(t)) { val s = Pronounce.clean(w.value); if (s.startsWith(prefix, true)) out.getOrPut(s.lowercase()) { Seen() }.let { it.all++; if (s[0].isLowerCase()) it.low++ } }
        }
        return out
    }

    /** Падежи слова [p], которое станет читаться [say]. [book] - правка на одну книгу: тех, которых в ней нет, не надо. [edits] - ее прежние правки,
     * [known] - есть ли слово в таблице склонений, [verb] - похоже ли на глагол, [now] - как слова читаются (null - бросили). Того, что и так
     * читается верно, в ответе нет. */
    fun find(p: Pronounce, say: String, book: Boolean, edits: List<ParaEdit>, seen: Map<String, Seen>, known: (String) -> Boolean, verb: (String) -> Boolean, now: (List<String>) -> Map<String, Now>?): List<OtherForm>? {
        val word = p.word.lowercase(); val stress = '+' in say && say.replace("+", "").equals(word, true)
        if (say.isEmpty() || p.parts.size != 1) return emptyList()
        // с заглавной везде - имя: о нем словари знают не все; остальные слова склоняются и читаются, как там записано
        val name = p.word[0].isUpperCase() && (seen[word]?.low ?: 0) == 0; val inTable = known(word)
        if (!name && !inTable && verb(word)) return emptyList()
        fun shown(w: String) = if (!name) w else w.split('-').zip(p.word.split('-')) { a, b -> if (b[0].isUpperCase()) a.replaceFirstChar(Char::uppercaseChar) else a }.joinToString("-")
        val forms = (if (stress) WordForms.of(word, say.lowercase()) { it in seen } else WordForms.replaced(word, say, { it in seen }, known))
            .filter { it.word in seen || !book && it.sure && (!inTable || known(it.word)) }
        if (forms.isEmpty()) return emptyList()
        val reads = now(listOf(p.word) + forms.map { shown(it.word) }) ?: return null
        val old = reads[p.word]?.said?.indexOf('+') ?: -1
        return forms.mapNotNull { f ->
            val w = shown(f.word); val r = reads[w] ?: return@mapNotNull null; val s = seen[f.word]
            val said = if (stress && name) { var k = 0; f.said.map { if (it == '+') it else w[k++].let { c -> if (c.isUpperCase()) it.uppercaseChar() else it } }.joinToString("") } else f.said
            // твердое "э" на месте "е" движок ставит сам
            fun same(a: String?) = a != null && if (stress) a.replace('э', 'е').equals(said.replace('э', 'е'), true) else (if ('+' in said) a else a.replace("+", "")).equals(said, true)
            if (same(r.said) && !r.homo) return@mapNotNull null
            // прежнее ударение на той же букве: ошибка у них общая. У слова из таблицы - только на основе: "рек+и" и "рек+у" рядом с "р+еки" верны
            val alike = old >= 0 && r.said?.indexOf('+') == old && (name || !inTable || old < WordForms.prefix(word).length)
            val mine = edits.firstOrNull { it.whole && it.word == f.word }
            if (book && same(mine?.replacement)) return@mapNotNull null
            val doubt = when {
                r.own || mine != null && !same(mine.replacement) -> OtherForm.Doubt.OWN
                r.homo || name && s != null && s.low > 0 || !inTable && known(f.word) -> OtherForm.Doubt.OTHER
                stress && !alike && !name && inTable -> return@mapNotNull null   // "рек+а" и "р+еки": так и есть в словаре
                stress && !alike && r.listed -> OtherForm.Doubt.OTHER
                !f.sure -> OtherForm.Doubt.STRESS
                else -> null
            }
            OtherForm(w, said, s?.all ?: 0, doubt)
        }.sortedWith(compareBy<OtherForm> { it.doubt != null }.thenByDescending { it.n })
    }
}
