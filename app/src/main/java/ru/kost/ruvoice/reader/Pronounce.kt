package ru.kost.ruvoice.reader

import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.text.Replacements

/** Поправка произношения слова или фразы из книги, решения без Android. [range] - от начала первого слова до конца последнего
 * в тексте абзаца [para]. [marked] - места слов, вместо которых подойдет любое ("старый * замок"). */
class Pronounce(val para: Para, val range: IntRange, marked: Set<Int> = emptySet()) {
    enum class Scope { /** Только это место книги. */ PARA, /** Все такие места этой книги. */ BOOK, /** Во всех книгах. */ ALL }

    private val all by lazy { WORD.findAll(para.text).map { it.range }.toList() }
    private val words by lazy { all.filter { it.first >= range.first && it.last <= range.last } }
    /** Слова, как их знают словари: без значков ударения и мягких переносов, дефис обычный. */
    val parts: List<String> by lazy { words.map { clean(para.text.substring(it)) } }
    /** Места слов в абзаце: по ним выбранное ударение переживает смену фразы. */
    val starts: List<Int> get() = words.map { it.first }
    /** Слово или вся фраза: между словами пробел или запятая с пробелом, сколько бы их ни стояло в книге. */
    val word: String by lazy { say(parts) }

    /** Места звездочек. Хотя бы одно слово остается словом: одни звездочки подошли бы к любой фразе. */
    val stars: Set<Int> by lazy { (marked intersect starts.toSet()).takeIf { it.size < words.size }.orEmpty() }
    fun starred(i: Int) = words[i].first in stars
    fun canStar(i: Int) = starred(i) || stars.size + 1 < words.size
    /** Слово [i] - звездочкой, а звездочка - снова словом. */
    fun star(i: Int) = Pronounce(para, range, words[i].first.let { if (it in stars) stars - it else stars + it })
    /** Какой фразу ищут в книге и списках: строчными, со звездочками. */
    val key: String by lazy { say(parts.mapIndexed { i, w -> if (starred(i)) "*" else w }).lowercase() }
    /** Чтение [say] для этого места: вместо звездочек - слова книги, теми же правилами, что в словаре. */
    fun fill(say: String): String {
        if (stars.isEmpty()) return say
        val own = parts.filterIndexed { i, _ -> starred(i) }.iterator()
        return Replacements.implicitStars(key, say).map { if (it == '*' && own.hasNext()) own.next() else it.toString() }.joinToString("")
    }

    /** Фраза, в которой слова читаются как [said]; пустое не читается. */
    fun say(said: List<String>): String = said.foldIndexed("") { i, s, w -> if (w.isEmpty()) s else if (s.isEmpty()) w else s + gap(words[i - 1], words[i]) + w }

    private fun between(a: IntRange, b: IntRange) = para.text.substring(a.last + 1, b.first)
    private fun gap(a: IntRange, b: IntRange) = if (',' in between(a, b)) ", " else " "

    /** Сосед справа ([after]) или слева: только через пробел или запятую, дальше уже другое предложение. Сосед из фразы, которую
     * уже правили, приходит вместе с ней, а если это слово убрали из нее здесь же - один. null - нет или фраза стала бы длиннее [MAX] слов. */
    fun next(after: Boolean, edits: List<ParaEdit> = emptyList()): Pronounce? {
        val w = all.getOrNull(if (after) all.indexOf(words.last()) + 1 else all.indexOf(words.first()) - 1) ?: return null
        if (!GAP.matches(if (after) between(words.last(), w) else between(w, words.first()))) return null
        return Pronounce(para, w).over(edits - here(edits).toSet()).takeIf { it.words.size + words.size <= MAX }
    }
    /** Вместе с соседом. */
    operator fun plus(o: Pronounce) = Pronounce(para, minOf(range.first, o.range.first)..maxOf(range.last, o.range.last), stars + o.stars)
    /** Без крайнего слова; единственное не убирается. */
    fun without(after: Boolean): Pronounce? = if (words.size < 2) null else if (after) Pronounce(para, range.first..words[words.size - 2].last, stars) else Pronounce(para, words[1].first..range.last, stars)
    /** Вместе с прежней правкой, внутри которой это слово. */
    fun over(edits: List<ParaEdit>): Pronounce = here(edits).fold(this) { p, e -> Pronounce(para, minOf(p.range.first, e.from)..maxOf(p.range.last, minOf(e.to, para.text.length) - 1), p.stars) }

    /** Слово [i] с ударением на гласной [vowel] (место в слове). */
    fun stressed(vowel: Int, i: Int = 0) = parts[i].replaceRange(vowel, vowel, "+")

    /** Что записать: замена места в книге или, со [scope] BOOK, всех таких мест. */
    fun edit(say: String, scope: Scope = Scope.PARA) = if (scope == Scope.BOOK) ParaEdit(ParaEdit.BOOK, 0, 0, say, key) else place(fill(say))
    /** Замена этого места ровно на [text]. */
    internal fun place(text: String) = ParaEdit(para.start, range.first, range.last + 1, text, para.text.substring(range))
    /** То же, когда [say] записано для всей книги. */
    private fun ofWhole(say: String) = place(cased(fill(say)))

    /** Чтение [say], записанное с другого места книги: регистр здешний, по нему конвейер видит начало предложения. */
    private fun cased(say: String): String {
        if (say.replace("+", "").equals(word, true)) { var k = 0; return say.map { if (it == '+') it else word[k++] }.joinToString("") }
        val i = say.indexOfFirst { it != '+' }
        return if (i < 0 || !word[0].isUpperCase()) say else say.replaceRange(i, i + 1, say[i].uppercase())
    }

    /** Прежние правки этого места. */
    fun here(edits: List<ParaEdit>) = edits.filter { it.paraStart == para.start && it.fits(para.text) && it.to > range.first && it.from <= range.last }

    /** Как слова читаются по прежним правкам; null - слово не правили или его чтение от фразы не отделить. */
    fun read(edits: List<ParaEdit>): List<String?> {
        val known = here(edits).flatMap { split(it).orEmpty() }.toMap()
        return words.map { known[it] }
    }
    /** Чтение правки [e] по словам, что стоят в ее границах; null - на слова не делится ("крепость" вместо "старый замок"). */
    private fun split(e: ParaEdit): List<Pair<IntRange, String>>? {
        val at = all.filter { it.first >= e.from && it.last < e.to }
        if (at.size == 1 || e.replacement.isBlank()) return at.map { it to e.replacement }
        val said = e.replacement.split(GAP)
        return at.zip(said).takeIf { said.size == at.size && it.all { (w, s) -> s.replace("+", "").equals(clean(para.text.substring(w)), true) } }
    }
    /** Как здесь читается по прежним правкам; слова без правки - как в книге. */
    fun said(edits: List<ParaEdit>): String {
        val read = read(edits)
        return here(edits).singleOrNull()?.takeIf { inside(it) && read.all { w -> w == null } }?.replacement ?: say(parts.indices.map { read[it] ?: parts[it] })
    }
    private fun inside(e: ParaEdit) = e.from >= range.first && e.to <= range.last + 1

    /** Правки книги, когда на этом месте встают [new]: прежние уходят, а от фразы, которая шире, остаток живет своей правкой. */
    fun put(edits: List<ParaEdit>, new: List<ParaEdit>): List<ParaEdit> {
        val old = here(at(para, edits))
        val rest = old.filter { !inside(it) }.flatMap { e ->
            split(e).orEmpty().partition { it.first.first < range.first }.toList().map { side -> side.filter { (w, _) -> w.last < range.first || w.first > range.last } }
                .filter { side -> side.isNotEmpty() && side.any { (w, s) -> s != clean(para.text.substring(w)) } }
                .map { side -> Pronounce(para, side.first().first.first..side.last().first.last).let { q -> q.edit(q.say(side.map { it.second })) }.let { if (e.word.isEmpty()) it.copy(word = "") else it } }
        }
        return edits - old.toSet() + rest + new
    }
    /** Правки книги после "Сохранить"; со [scope] ALL - без тех, что заглушили бы здесь новую строку списка. */
    fun save(edits: List<ParaEdit>, say: String, scope: Scope): List<ParaEdit> {
        if (scope == Scope.PARA) return put(edits, listOf(edit(say)))
        val got = put(edits.filterNot { it.whole && it.word == key }, emptyList()) + (if (scope == Scope.BOOK) listOf(edit(say, scope)) else emptyList())
        // фраза или слово из нее уже правлены на всю книгу: там они нужны, а здесь новое закрепляется своей правкой
        val now = here(at(para, got))
        return if (if (scope == Scope.BOOK) now.singleOrNull()?.let { it == ofWhole(say) } == true else now.isEmpty()) got else got + if (scope == Scope.BOOK) ofWhole(say) else edit(say)
    }
    /** Правки книги без той, что здесь действует: своей у этого места, а если ее нет - на всю книгу. */
    fun remove(edits: List<ParaEdit>): List<ParaEdit> = here(edits).ifEmpty {
        val all = acting(para, edits); val now = here(all.map { it.second }); val keys = all.filter { it.second in now }.map { it.first.word }
        edits.filter { it.whole && it.word in keys }
    }.let { edits - it.toSet() }

    /** Правка всей книги, что действует ровно здесь: фраза с ее звездочками и как она записана. */
    fun ofBook(edits: List<ParaEdit>): Pair<Pronounce, String>? = acting(para, edits).firstOrNull { (e, here) -> e.whole && here.from == range.first && here.to == range.last + 1 }
        ?.let { (e, _) -> Pronounce(para, range, clean(e.word).split(GAP).mapIndexedNotNullTo(HashSet()) { i, w -> starts.getOrNull(i)?.takeIf { w == "*" } }) to e.replacement }

    /** Прежняя правка шире этого места, которую [put] не поделит: с записью она пропадет вся. */
    fun lost(edits: List<ParaEdit>): ParaEdit? = here(edits).firstOrNull { !inside(it) && split(it) == null }

    /** Строка в свой список: [say] - как читать, пусто - не читать. Ударение на одно слово идет в ударения, остальное -
     * в замены; слово с апострофом тоже: словарь ударений русского языка его не ищет. */
    fun line(say: String): Pair<Dicts.Kind, String> = line(key, say)

    companion object {
        /** То же для слова или фразы [key] строчными. */
        fun line(key: String, say: String): Pair<Dicts.Kind, String> {
            val stress = stressOnly(key, say); val v = value(key, say)
            return if (stress && ' ' !in key && '\'' !in key) Dicts.Kind.STRESS to "$key $v" else Dicts.Kind.REPLACE to DictLines.formatReplace(key, v, false)
        }
        private fun stressOnly(key: String, say: String) = '+' in say && say.replace("+", "").lowercase() == key
        /** Замена для [key]. Одни ударения - строчными: регистр тогда берется из текста (Replacements.stressOnly). */
        fun value(key: String, say: String): String = if (stressOnly(key, say)) say.lowercase() else say
        /** Больше слов во фразу не взять. */
        const val MAX = 6
        /** Слово книги: с дефисом и апострофом целиком, мягкий перенос его не рвет. Без буквы (одинокий перенос или ударение) - не слово. */
        val WORD = Regex("\u00AD*\\p{L}[\\p{L}\\p{M}\u00AD]*(?:[-'\u2019]\u00AD*\\p{L}[\\p{L}\\p{M}\u00AD]*)*")
        private val GAP = Regex(",?[\\s\\p{Z}]+")
        /** Слово или звездочка в поле замены. */
        private val SAID = Regex("[^\\s\\p{Z},]+")
        internal fun clean(s: String) = Pipeline.twinLetters(s).filter { it != '\u0301' && it != '\u00AD' }.replace('\u2019', '\'')
        /** Слова текста [t], какими их ищет [at]. */
        fun words(t: String): Set<String> = WORD.findAll(t).mapTo(HashSet()) { clean(it.value).lowercase() }

        /** Правки [edits], которые действуют в абзаце [para]: свои и на всю книгу, каждая на своих местах. Своя сильнее, из остальных
         * сильнее та, где больше слов. */
        fun at(para: Para, edits: List<ParaEdit>): List<ParaEdit> = acting(para, edits).map { it.second }
        /** То же вместе с тем, откуда правка взялась. При равном числе слов сильнее та, где меньше звездочек. */
        private fun acting(para: Para, edits: List<ParaEdit>): List<Pair<ParaEdit, ParaEdit>> {
            val own = edits.filter { it.paraStart == para.start && it.fits(para.text) }.map { it to it }; val whole = edits.filter { it.whole }
            if (whole.isEmpty()) return own
            val all = WORD.findAll(para.text).map { it.range }.toList(); val low = all.map { clean(para.text.substring(it)).lowercase() }; val out = own.toMutableList()
            for ((e, key) in whole.map { it to clean(it.word).split(GAP) }.sortedWith(compareByDescending<Pair<ParaEdit, List<String>>> { it.second.size }.thenBy { (_, k) -> k.count { it == "*" } })) for (i in 0..all.size - key.size) {
                if (key[0] != "*" && low[i] != key[0] || (1 until key.size).any { !GAP.matches(para.text.substring(all[i + it - 1].last + 1, all[i + it].first)) }) continue
                val p = phrase(para, all.subList(i, i + key.size), key.indices.filter { key[it] == "*" })
                if (p.key.equals(clean(e.word), true) && out.none { (_, o) -> o.from <= p.range.last && o.to > p.range.first }) out += e to p.ofWhole(e.replacement)
            }
            return out
        }

        /** Фраза из слов [ws], [stars] - какие по счету звездочкой. */
        internal fun phrase(para: Para, ws: List<IntRange>, stars: List<Int>) = Pronounce(para, ws.first().first..ws.last().last, stars.mapTo(HashSet()) { ws[it].first })
        /** Слова, которые задевает [r], если между ними только пробел или запятая. */
        fun phrase(para: Para, r: IntRange): Pronounce? = WORD.findAll(para.text).map { it.range }.filter { it.last >= r.first && it.first <= r.last }.toList()
            .takeIf { ws -> ws.isNotEmpty() && ws.zipWithNext().all { (a, b) -> GAP.matches(para.text.substring(a.last + 1, b.first)) } }?.let { phrase(para, it, emptyList()) }

        /** Слово, на которое показали: [at] - место в тексте абзаца, конец слова тоже считается. */
        fun wordAt(text: String, at: Int): IntRange? = WORD.findAll(text).firstOrNull { at in it.range.first..it.range.last + 1 }?.range

        /** Гласная под единственным ударением, если [said] - то же слово [word]; иначе null: чипом такое не показать. */
        fun vowel(said: String, word: String): Int? = said.indexOf('+').takeIf { it >= 0 && it == said.lastIndexOf('+') && said.replace("+", "").equals(word, true) }

        /** Из текста поля - чтение [said] крайнего слова, если его там не трогали. */
        fun shrink(text: String, said: String, after: Boolean): String {
            val t = text.trim(); fun edge(c: Char?) = c == null || !c.isLetterOrDigit() && c != '+'
            return if (said.isEmpty()) text
                else if (after && t.endsWith(said) && edge(t.getOrNull(t.length - said.length - 1))) t.dropLast(said.length).trimEnd(' ', ',')
                else if (!after && t.startsWith(said) && edge(t.getOrNull(said.length))) t.drop(said.length).trimStart(' ', ',')
                else text
        }
    }

    /** Из текста поля - крайнее слово: каким его читала прежняя правка или само. */
    fun shrink(text: String, after: Boolean, edits: List<ParaEdit>): String {
        val i = if (after) parts.lastIndex else 0
        return listOfNotNull("*".takeIf { starred(i) }, read(edits)[i], parts[i]).firstNotNullOfOrNull { said -> shrink(text, said, after).takeIf { it != text } } ?: text
    }
    /** Текст поля, когда слово [i] станет звездочкой ([star]) или снова словом. Не найти его там - прежний. */
    fun swapped(text: String, i: Int): String {
        fun shown(k: Int) = if (starred(k)) "*" else parts[k]
        fun same(s: String) = s.replace("+", "").equals(shown(i), true)
        val said = SAID.findAll(text).toList()
        val at = (if (said.size == parts.size) said[i] else {
            val there = said.filter { same(it.value) }; val here = parts.indices.filter { same(shown(it)) }
            if (there.size == here.size) there[here.indexOf(i)] else null
        }) ?: return text
        return text.replaceRange(at.range, if (starred(i)) parts[i] else "*")
    }
    /** К тексту поля [text] - чтение соседа [o], который встал с этой стороны. */
    fun grow(text: String, o: Pronounce, said: String, after: Boolean): String {
        if (said.isEmpty()) return text
        if (text.isBlank()) return said
        return if (after) text.trimEnd() + gap(words.last(), o.words.first()) + said else said + gap(o.words.last(), words.first()) + text.trimStart()
    }
}

/** Включенные списки так, как их сложит книга ([ru.kost.ruvoice.DictCache.replacements]), но только строки, которые могут задеть
 * абзац слова или фразы [p]: прозвучит ли здесь новая строка. [replace] - имя списка и строки по порядку чтения, [into] среди них;
 * [into] - куда ляжет строка; [stress] - свои списки ударений после того, куда ляжет ударение; [user] - слова, о которых пользователь сказал сам; [edits] - правки книги. */
class PronounceCheck(private val p: Pronounce, doc: BookDoc, edits: List<ParaEdit>, private val user: Set<String>,
                     replace: List<Pair<String, List<String>>>, stress: List<Pair<String, List<String>>>, private val into: String = Dicts.MAIN) {
    private val key = p.key
    /** Абзац, где это слово (фраза) осталось одно: такие же рядом закрыты и ответ не путают. */
    private val text: String
    /** Он же без самого слова: что в нем нашлось, прозвучит не здесь. */
    private val rest: String
    private val replace: List<Pair<String, List<String>>>
    private val later: String?

    init {
        val same = Pronounce.WORD.findAll(p.para.text).map { it.range }.toList().windowed(p.parts.size) { Pronounce.phrase(p.para, it, p.parts.indices.filter(p::starred)) }
            .filter { (it.range.last < p.range.first || it.range.first > p.range.last) && it.key == p.key }
        val others = same.fold(p.put(edits, emptyList())) { l, o -> l.filter { it !in o.here(l) } + o.place("ъ".repeat(o.word.length)) }
        fun built(l: List<ParaEdit>) = TtsTexts.build(p.para, 0, doc, false, l, "", "", "").text
        text = built(others); rest = built(others + p.place("ъ".repeat(p.word.length)))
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
        val stood = if (p.stars.isEmpty()) probe else p.word.lowercase(); val said = p.fill(say)
        val lines = replace.flatMap { (n, l) -> (if (n == Dicts.SYSTEM) l.filter { DictCache.keeps(it, all) } else l) + (if (n == into) listOfNotNull(mine) else emptyList()) }
        val rules = Replacements.parse(lines); val out = marks(rules.apply(text))
        val apart = marks(rules.apply(rest))
        fun here(w: String) = count(out, w) > count(apart, w)
        if (MARK in out || said.isNotEmpty() && here(said)) return null
        if (!replaces && here(key)) return later?.takeIf { !DictLines.parseStress(it)?.second.equals(say, true) }
        if (!has(marks(text), stood)) return ""
        return lines.filter { it != mine }.sortedByDescending { Replacements.split(it)?.first?.length ?: 0 }
            .firstOrNull { !has(marks(Replacements.parse(listOf(it)).apply(text)), stood) }?.let { Replacements.split(it)?.first } ?: probe
    }

    private fun has(t: String, w: String) = count(t, w) > 0
    private fun count(t: String, w: String) = Regex("(?<![\\p{L}\\d+])" + Regex.escape(w) + "(?![\\p{L}\\d+])", RegexOption.IGNORE_CASE).findAll(t.replace('\u2019', '\'').replace('\u00A0', ' ')).count()
    /** Ударение, которое поставил автор книги, - как "+". */
    private fun marks(t: String) = t.replace(Regex("(\\p{L})\u0301"), "+$1")

    private companion object {
        const val MARK = "\uE000"
        val TOKEN = Regex("[\\p{L}\\d]+")
    }
}
