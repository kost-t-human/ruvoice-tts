package ru.kost.ruvoice.reader

import ru.kost.ruvoice.Audit
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Pipeline
import ru.kost.ruvoice.SileroData
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.player.NameStress
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsText
import ru.kost.ruvoice.text.By
import ru.kost.ruvoice.text.Heard
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Marks
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Segment
import ru.kost.ruvoice.text.Splitter
import ru.kost.ruvoice.text.Ssml
import ru.kost.ruvoice.text.Stress
import ru.kost.ruvoice.text.StressModels
import ru.kost.ruvoice.text.TextLayer
import java.io.File

/** Строка списка [list], как она записана в файле. */
data class DictRow(val kind: Dicts.Kind, val list: String, val line: String) {
    val own get() = !Dicts.isSystem(list)

    companion object {
        /** Все строки включенных списков [files] (по порядку чтения) с ключами [keys], сильная первой: при слиянии действует последняя. */
        fun all(kind: Dicts.Kind, files: List<File>, keys: Set<String>, layer: TextLayer, stop: () -> Boolean = { false }): Map<String, List<DictRow>> {
            val out = HashMap<String, ArrayList<DictRow>>()
            if (keys.isNotEmpty()) for (f in files) if (f.exists()) f.useLines { lines ->
                for (line in lines) { if (stop()) break; key(kind, line, layer)?.let { if (it in keys) out.getOrPut(it) { ArrayList() } += DictRow(kind, Dicts.name(f), line) } }
            }
            return out.mapValues { it.value.asReversed().distinct() }
        }
        /** Только действующие из [all]. */
        fun find(kind: Dicts.Kind, files: List<File>, keys: Set<String>, layer: TextLayer, stop: () -> Boolean = { false }): Map<String, DictRow> =
            all(kind, files, keys, layer, stop).mapValues { it.value[0] }
        /** Ключ строки так, как его называет цепочка чтения. */
        private fun key(kind: Dicts.Kind, line: String, layer: TextLayer): String? =
            if (kind == Dicts.Kind.STRESS) DictLines.parseStress(line)?.first?.let { layer.dictWord(it.lowercase()) }
            else Replacements.split(line)?.first?.let(Replacements::ruleKey)
        /** Ключи, по которым чтение найдет в списках слово книги [word]: целиком, потом части через дефис; "ё" - другая буква. У замен и "$" с
         * тем же регистром. */
        fun keys(kind: Dicts.Kind, word: String, layer: TextLayer): List<String> = (listOf(word) + word.split('-')).distinct().flatMap { w ->
            if (kind == Dicts.Kind.STRESS) listOf(layer.dictWord(w.lowercase())) else listOf(Replacements.ruleKey(w), Replacements.ruleKey("$$w"))
        }
    }
}

/** Откуда чтение: правка этой книги, "Не читать такое", скобки во всех книгах, строка списка ([kind] и [key], сама она в [row]), ударение в тексте
 * книги, правила движка, его словарь ударений, нейросеть, английский движок. */
data class Source(val by: Who, val kind: Dicts.Kind? = null, val key: String = "", val row: DictRow? = null) {
    enum class Who { EDIT, SKIP, BRACKETS, ROW, BOOK, RULE, WORDS, NEURAL, ENGLISH }
}
/** [said] - как прозвучит, с "+" перед ударной; "" - промолчит, null - по словам не разобрать. [lists] - строки списков об этом месте,
 * действуют они или нет, сильная первой. */
class Reason(val said: String?, val from: List<Source>, val lists: List<DictRow> = emptyList()) {
    /** То же со строками списков: у источников - действующая, в [lists] - все с их ключами и свои строки обоих видов о словах места [words]
     * (правку могли перебить замена, книга или правило). [files] - включенные списки вида по порядку чтения; каждый читается не больше раза,
     * системный (100 тысяч строк) - только ради ключей источников. Регулярных выражений в [lists] нет: на одном месте работают и разные. */
    fun withRows(words: List<String>, layer: TextLayer, files: (Dicts.Kind) -> List<File>): Reason {
        val rows = HashMap<Pair<Dicts.Kind, String>, List<DictRow>>(); val all = ArrayList<DictRow>()
        for (k in listOf(Dicts.Kind.REPLACE, Dicts.Kind.STRESS)) {   // в этом порядке их применяет чтение
            val acting = from.filter { it.kind == k }.mapTo(LinkedHashSet()) { it.key }
            val keys = acting + words.flatMap { DictRow.keys(k, it, layer) }
            val found = DictRow.all(k, files(k).filter { acting.isNotEmpty() || !Dicts.isSystem(Dicts.name(it)) }, keys, layer)
            for (key in keys) {
                val l = found[key]?.filter { it.own || key in acting } ?: continue
                rows[k to key] = l; if (!key.startsWith("~")) all += l
            }
        }
        return Reason(said, from.map { s -> s.kind?.let { rows[it to s.key]?.firstOrNull() }?.let { s.copy(row = it) } ?: s }, all.distinct().sortedBy { !it.own })
    }
}

/** Что в абзаце изменили списки и правки книги: место в нем ([to] = [from] - внутри вставленной сноски) и ключ строки; без [kind] - правка книги, она в [key] сама. */
class Fix(val from: Int, val to: Int, val kind: Dicts.Kind?, val key: String)

/** Омограф [word] на месте [at] книги, [end] - за ним; [said] - какое чтение выбрал движок (null - не разобрать), [sentence] - его предложение. */
class Homo(val word: String, val at: Int, val end: Int, val said: String?, val sentence: IntRange)

/** Все места слова [word]: [readings] - чтения с числом мест, частые сверху; [places] - по очереди от каждого чтения, чтобы разные стояли рядом. */
class HomoWord(val word: String, val readings: List<Pair<String?, Int>>, val places: List<Homo>) {
    companion object {
        /** Сверху слова, которые в главе читаются и так и так, за ними частые. */
        fun of(all: List<Homo>): List<HomoWord> = all.groupBy { it.word }.map { (w, l) ->
            val by = l.groupBy { it.said }.entries.sortedByDescending { it.value.size }
            HomoWord(w, by.map { it.key to it.value.size }, l.indices.flatMap { i -> by.mapNotNull { it.value.getOrNull(i) } })
        }.sortedWith(compareByDescending<HomoWord> { it.readings.size > 1 }.thenByDescending { it.places.size })
    }
}

/** Сколько раз по книге сработала строка [row] (без нее - правка книги [edit]) и первые места. */
class FixCount(val row: DictRow?, val edit: String, val n: Int, val at: List<Int>)

/** Счет [Fix] по всей книге: на строку - число и несколько мест, текста книги здесь нет. */
class FixTally {
    private class Cell { var n = 0; val at = ArrayList<Int>(2) }
    private val cells = HashMap<Pair<Dicts.Kind?, String>, Cell>()
    fun add(para: Para, fixes: List<Fix>) {
        for (f in fixes) cells.getOrPut(f.kind to f.key) { Cell() }.let { it.n++; if (it.at.size < PLACES) it.at += para.start + f.from }
    }
    /** Частые сверху, поровну - по порядку книги. [rows] - свои строки с такими ключами: системных здесь не считают. */
    fun result(rows: (Dicts.Kind, Set<String>) -> Map<String, DictRow>): List<FixCount> {
        val own = Dicts.Kind.values().associateWith { k -> rows(k, cells.keys.mapNotNullTo(HashSet()) { (kind, key) -> key.takeIf { kind == k } }) }
        return cells.mapNotNull { (k, c) -> val row = k.first?.let { own.getValue(it)[k.second] ?: return@mapNotNull null }; FixCount(row, k.second, c.n, c.at) }
            .sortedWith(compareByDescending<FixCount> { it.n }.thenBy { it.at[0] })
    }
    private companion object { /** Больше примеров не показать. */ const val PLACES = 50 }
}

/** Почему книга читается так, без Android. Идет теми же шагами, что синтез ([Pipeline.plan], [Pipeline.accent]), и спрашивает у них
 * самих, кто сработал: своих правил здесь нет. [dict] и [replacements] - слитые списки книги, [names] - ударения имен из нее же. */
class Why(private val d: SileroData, private val models: StressModels, private val dict: Map<String, String>, private val replacements: Replacements,
          private val rules: Rules, private val layer: TextLayer = Layers.RU, private val allowed: String = d.allowed,
          private val names: Map<String, String> = emptyMap(), private val englishWords: Int = 0) {

    /** Слово текста между пробелами. */
    internal class Token(val from: Int, val to: Int, val key: String)
    internal fun tokens(t: String) = WORD.findAll(Marks.blank(t)).map { Token(it.range.first, it.range.last + 1, key(it.value)) }.toList()
    // твердое "э" и "ъ" вместо апострофа пишет движок: слово то же
    internal fun key(w: String) = Marks.key(w).replace('э', 'е').replace("ъ", "")

    /** Абзацы запроса, как их видят замены, с местом в [t]; null - переносы склеились, и места не найти. */
    private fun parts(t: String): List<Pair<Int, String>>? {
        if (rules.on("ssml") && Ssml.isSsml(t)) return null
        var at = 0
        return Splitter.paragraphs(t, rules, layer).map { p -> val i = t.indexOf(p, at); if (i < 0) return null; at = i + p.length; i to p }
    }

    /** Почему место [from]..[to] абзаца читается так. [tts] - абзац, как его получает синтез, [edits] - правки книги в нем ([Pronounce.at]).
     * Зовет модели: не на главном потоке. */
    fun word(tts: TtsText, edits: List<ParaEdit>, from: Int, to: Int): Reason = word(Reading(tts), edits, from, to)

    /** Абзац [tts] для нескольких [word]: замены, куски и ударения считаются раз на все слова. */
    inner class Reading(internal val tts: TtsText) {
        private val text = Pipeline.wordSpaces(tts.text)
        internal val traced by lazy { parts(text)?.map { (i, p) -> val t = Replacements.Trace(p); val r = replacements.apply(p, t); Traced(i, p, t, r, tokens(r)) } }
        internal val plan by lazy { segments(tts).map { it to tokens(it.text) } }
        private val done = HashMap<Int, Accented>()
        internal fun accented(s: Int) = done.getOrPut(s) { accent(plan[s].first.text, plan[s].second) }
    }
    /** Абзац запроса с места [at]: до замен и после. */
    internal class Traced(val at: Int, val was: String, val trace: Replacements.Trace, val text: String, val all: List<Token>)

    fun word(para: Reading, edits: List<ParaEdit>, from: Int, to: Int): Reason {
        val tts = para.tts
        val edit = edits.filter { it.from < to && it.to > from }
        val a = minOf(from, edit.minOfOrNull { it.from } ?: from); val b = maxOf(to, edit.maxOfOrNull { it.to } ?: to)
        val mine = if (edit.isEmpty()) null else listOf(Source(Source.Who.EDIT))
        val here = tts.text.indices.filter { tts.toSource(it) in a until b }
        if (here.isEmpty()) return Reason("", mine ?: listOf(Source(Source.Who.SKIP)))
        val unknown = Reason(null, mine ?: listOf(Source(Source.Who.RULE)))

        // замены: что стало с местом и какие строки его задели
        val keys = ArrayList<String>(); val at = ArrayList<Int>(); var rows = emptyList<Source>()
        for (t in para.traced ?: return unknown) {
            val trace = t.trace; val r = t.text; val all = t.all
            val x = here.first() - t.at; val y = here.last() + 1 - t.at
            if (x < t.was.length && y > 0) {
                rows = trace.hits.filter { it.from < y && maxOf(it.to, it.from + 1) > x }.map { Source(Source.Who.ROW, Dicts.Kind.REPLACE, it.key) }.distinct()
                val out = trace.out(x, y)
                if (out.none { r[it].isLetterOrDigit() }) return Reason("", mine ?: rows.ifEmpty { listOf(Source(Source.Who.RULE)) })
                all.forEachIndexed { k, t -> if (t.from <= out.last && t.to > out.first && t.key.isNotEmpty()) at += keys.size + k }
            }
            all.mapTo(keys) { it.key }
        }
        val from1 = mine ?: rows.ifEmpty { null }
        val plan = para.plan
        // те же слова в кусках для модели: по счету одинаковых
        val spots = plan.flatMapIndexed { s, (_, l) -> l.indices.map { s to it } }
        val said = ArrayList<String>(); val sources = ArrayList<Source>()
        for (k in at) {
            val same = spots.filter { (s, i) -> plan[s].second[i].key == keys[k] }
            if (same.size != keys.count { it == keys[k] }) return Reason(null, from1 ?: unknown.from)
            val (s, i) = same[keys.subList(0, k).count { it == keys[k] }]
            if (plan[s].first.en) { plan[s].let { (seg, l) -> said += trimmed(seg.text.substring(l[i].from, l[i].to)) }; sources += Source(Source.Who.ENGLISH); continue }
            val acc = para.accented(s)
            val got = acc.at(i)
            if (got.isEmpty()) return Reason(null, from1 ?: unknown.from)
            got.mapTo(said) { trimmed(acc.words[it]) }
            // слово стало другим еще до ударений: число, сокращение
            if (!acc.same(i)) sources += Source(Source.Who.RULE) else got.mapTo(sources) { acc.source(it) }
        }
        if (said.isEmpty()) return unknown
        return Reason(said.joinToString(" "), from1 ?: sources.distinct())
    }

    private fun trimmed(w: String) = w.trim { !it.isLetterOrDigit() && it != '+' }

    /** Кусок после ударений: слова, кто о каком сказал последним и какие из них вышли из слов [src] куска. */
    internal inner class Accented(val words: List<String>, private val by: Map<Int, Source>, src: List<Token>) {
        private val pair = lcs(src.map { it.key }, words.map(::key))
        fun same(i: Int) = pair[i] >= 0
        fun at(i: Int): IntRange = if (pair[i] >= 0) pair[i]..pair[i] else
            (pair.take(i).lastOrNull { it >= 0 } ?: -1) + 1 until (pair.drop(i).firstOrNull { it >= 0 } ?: words.size)
        fun source(j: Int) = by[j] ?: Source(if ('+' in words[j]) Source.Who.BOOK else Source.Who.RULE)
    }

    /** Куски абзаца для модели: замены уже сделаны, паузы - только свои, из списков. */
    internal fun segments(tts: TtsText): List<Segment> = Pipeline.plan(Pipeline.wordSpaces(tts.text), d, 0, 0, replacements, rules, englishWords, layer = layer, allowed = allowed)

    private fun stress(heard: Heard?): Stress {
        val known = if (layer === Layers.RU) names.filterKeys(Audit.known(d, dict).let { k -> { w: String -> !k(w) } }) else emptyMap()
        return Stress(d, models, if (known.isEmpty()) dict else NameStress.Under(known, dict), rules, layer = layer, heard = heard)
    }
    private val silent by lazy { stress(null) }

    /** Слово готового для модели текста: [key] - все, от чего зависит его звук, [show] - то же знаками, какими это пишут в списках. */
    internal class Word(val text: String, val key: String, val show: String = key)

    /** Кусок [s] так, как его получит модель: ударения, выделение и паузы на своих словах. Зовет модели. */
    internal fun ready(s: Segment): List<Word> {
        val pause = if (s.breakMs > 0) listOf(Word("", "{pause:${s.breakMs}}")) else emptyList()
        if (s.en) return WORD.findAll(s.text).map { Word(it.value, "en ${it.value}", it.value) }.toList() + pause
        val marks = Pipeline.marks(s.text, d, silent, rules)
        val text = silent.apply(layer.prepare(marks.text, allowed, rules), marks.text)
        if (text.none { it.isLetterOrDigit() }) return pause
        val m = Marks.Matcher(marks.words.map { it.first }); val used = HashSet<Int>()
        return WORD.findAll(text).map { w ->
            // слово, которое стало другим, - с пометкой того, на котором остановились (как Marks.align)
            val j = m.next(Marks.key(w.value)).let { if (it >= 0) it else minOf(m.pos, marks.words.lastIndex) }
            val k = marks.words[j].second.let { if (used.add(j)) it else it.copy(pauseMs = 0) }
            val show = (if (k.focus > 0) "*${w.value}*" else w.value) + (if (k.pauseMs > 0) " {pause:${k.pauseMs}}" else "")
            Word(w.value, "$k ${s.speech} ${w.value}", show)
        }.toList() + pause
    }

    private var keys = emptySet<String>(); private var plain = emptySet<String>(); private var asked = false
    /** Те же проходы, что у [dictOnly], но со словарем, который замечает вопрос о словах [keys]. */
    private val asking by lazy {
        fun String.yo() = lowercase().replace('ё', 'е')
        Stress(d, models, object : Map<String, String> by dict {
            private fun note(k: String) { if (k.yo() in plain) asked = true }
            override fun get(key: String) = dict[key].also { note(key) }
            override fun containsKey(key: String) = dict.containsKey(key).also { note(key) }
            override fun isEmpty() = false   // пустой словарь ударения не спрашивают
        }, noModels, layer = layer)
    }
    /** Есть ли в куске [s] слово из [about]: только тогда его ударения зависят от их строк. Моделей не зовет. */
    internal fun asks(s: Segment, about: Set<String>): Boolean {
        if (about.isEmpty() || s.en) return false
        if (about !== keys) { keys = about; plain = about.mapTo(HashSet()) { it.lowercase().replace('ё', 'е') } }
        asked = false
        val t = Pipeline.marks(s.text, d, asking, rules).text; asking.apply(layer.prepare(t, allowed, rules), t)
        return asked
    }

    private fun accent(text: String, src: List<Token>): Accented {
        val by = HashMap<Int, Source>()
        val stress = stress(counted { i, who, key ->
            by[i] = when (who) {
                By.DICT -> if (key in dict) Source(Source.Who.ROW, Dicts.Kind.STRESS, key) else Source(Source.Who.BOOK)
                By.RULE -> Source(Source.Who.RULE); By.WORDS -> Source(Source.Who.WORDS); By.NEURAL -> Source(Source.Who.NEURAL)
            }
        })
        return Accented(WORD.findAll(Pipeline.accent(text, d, stress, allowed, rules)).map { it.value }.toList(), by, src)
    }

    /** [Heard] с номером слова вместо места: проходы меняют длину текста, а число слов - нет. */
    private fun counted(f: (Int, By, String) -> Unit): Heard {
        var last: String? = null; var starts = IntArray(0)
        return { text, at, by, key ->
            if (text !== last) { last = text; starts = WORD.findAll(text).map { it.range.first }.toList().toIntArray() }
            f(starts.binarySearch(at).let { if (it >= 0) it else -it - 2 }, by, key)
        }
    }

    private val noModels = listOf("gram", "homo", "yo_text", "accentor", "hard_e").fold(rules) { r, k -> r.with(k, false) }
    private val hits = ArrayList<Pair<Int, String>>()
    /** Один словарь ударений: остальное на то, какие строки сработали, не влияет, а нейросеть на книгу ушла бы на часы. */
    private val dictOnly by lazy {
        Stress(d, models, dict, noModels, layer = layer, heard = counted { i, _, key -> hits += i to key })
    }

    /** Что в абзаце изменили списки и правки книги: те же замены и тот же проход словаря, что при чтении, но без чисел и сокращений словами.
     * Один поток на экземпляр. */
    fun fixes(para: Para, tts: TtsText, edits: List<ParaEdit>): List<Fix> {
        val out = edits.mapTo(ArrayList()) { Fix(it.from, it.to, null, DictLines.formatReplace(Pronounce(para, it.from until it.to).word.lowercase(), it.replacement.lowercase(), false)) }
        val text = Pipeline.wordSpaces(tts.text)
        for ((i, p) in parts(text) ?: return out) {
            fun fix(a: Int, b: Int, kind: Dicts.Kind, key: String) {
                val s = tts.toSource(i + a); val e = tts.toSource(i + maxOf(a, b - 1))
                out += Fix(s, if (b - a > 1 && e == s) s else e + 1, kind, key)
            }
            val trace = Replacements.Trace(p); var r = replacements.apply(p, trace)
            for (h in trace.hits) fix(h.from, h.to, Dicts.Kind.REPLACE, h.key)
            if (dict.isEmpty()) continue
            // знаки той же длины, как их ставит нормализатор: "+" автора и "ъ" вместо апострофа
            r = ACUTE.replace(r, "+$1"); if (layer !== Layers.RU) r = APOSTROPHE.replace(r, "ъ")
            hits.clear(); dictOnly.apply(r)
            if (hits.isEmpty()) continue
            val words = WORD.findAll(r).map { it.range }.toList()
            for ((k, key) in hits) {
                val w = words.getOrNull(k)?.let { w -> (w.first..w.last).filter { r[it].isLetter() } } ?: continue
                fix(trace.from(w.first()), trace.to(w.last()), Dicts.Kind.STRESS, key)
            }
        }
        return out
    }

    /** Места слов абзаца [t], о чтении которых движок решает по соседям: словарь омографов и слова, чью фразу он знает. Ищет в самой книге,
     * до замен: их фраза ставит то же ударение, и слово остается в списке. */
    fun homos(t: String): List<IntRange> {
        if (layer !== Layers.RU) return emptyList()
        val at = t.indices.filter { t[it] != '\u00AD' && t[it] != '\u0301' }
        return dictOnly.tagHomos(String(CharArray(at.size) { t[at[it]] })).map { Pronounce.wordAt(t, at[it.start]) ?: at[it.start]..at[it.end - 1] }.distinct()
    }

    internal companion object {
        private val WORD = Regex("\\S+")
        private val ACUTE = Regex("(\\p{L})[\u0301\u0300]")
        private val APOSTROPHE = Regex("(?<=\\p{L})['\u2019\u02BC`](?=\\p{L})")

        /** Для каждого слова [a] - его пара в [b] (наибольшая общая последовательность), -1 - нет. */
        internal fun lcs(a: List<String>, b: List<String>): IntArray {
            val n = Array(a.size + 1) { IntArray(b.size + 1) }
            for (i in a.indices.reversed()) for (j in b.indices.reversed()) n[i][j] = if (a[i] == b[j]) n[i + 1][j + 1] + 1 else maxOf(n[i + 1][j], n[i][j + 1])
            val out = IntArray(a.size) { -1 }; var i = 0; var j = 0
            while (i < a.size && j < b.size) if (a[i] == b[j]) out[i++] = j++ else if (n[i + 1][j] >= n[i][j + 1]) i++ else j++
            return out
        }
    }
}
