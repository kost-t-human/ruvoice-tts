package ru.kost.ruvoice.text

import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Пользовательский словарь замен: алиасы, ударение с оглядкой на соседние слова, пропуск мусора.
 * Строка «ключ = замена»; пустая замена удаляет ключ из текста.
 * «*» в обычном ключе — маска: буквы/цифры/дефис, в том числе ничего; для границ слова
 * считается буквой («прочита*» — слово с таким началом, «*ходить» — с таким концом, одна «*» —
 * любое слово). «*» в замене подставляет то, что захватила такая же по счёту «*» ключа; замена
 * без «*» подменяет только буквы ключа, захват «*» остаётся на месте («туник* = тун+ик» читает
 * «тун+ика») — так у Говорилки и Демагога; см. implicitStars. Пустая замена удаляет всё совпадение.
 * «,» в обычном ключе матчит запятую с любым числом пробелов после — словари Демагога пишут
 * её без пробела. «$» в начале ключа — совпадение с учётом регистра («$Ворон» — только имя);
 * «$$» и «##» в начале — просто «$» и «#». Это и есть формат Демагога, конвертер не нужен.
 * Ключ, начинающийся с «~», — Java-regex (без автоматических границ слова), его замена
 * подставляется как есть (работают $1, $2); битый regex молча пропускается. Регистр
 * игнорируется, внутри regex это отключается через «(?-i)».
 * Один и тот же ключ дважды — действует последняя строка.
 * Замена «{skip}» равносильна пустой. Маркер «{pause:N}» в замене превращается в паузу
 * N мс — его уже разбирает Pipeline.plan, здесь это просто часть подставляемого текста.
 *
 * Рассчитано на десятки тысяч правил: Regex при разборе не компилируется вовсе (кроме «~»),
 * правила индексируются по якорному слову ключа, и на текст пробуются только те, все слова
 * которых в нём есть. Ключ без маски ищется indexOf-ом; с маской — regex, скомпилированный
 * при первом применении и запускаемый только в окне вокруг якорного слова.
 */
class Replacements private constructor(private val rules: List<Rule>, private val index: Map<String, IntArray>,
                                       private val always: IntArray) {
    /** key — lowercase ключ без «~» (для правила с «$» — как написан). value: LITERAL — текст как есть, WILD — текст с «*» на месте
     * захваченного, REGEX — строка замены Java. tokens — слова ключа не у «*» (для индекса и
     * отсечки), anchor — самое редкое из них, по нему правило лежит в index. */
    private class Rule(val key: String, val value: String, val kind: Int, val isWord: Boolean, val tokens: Array<String>,
                       var re: Regex? = null, val caseSensitive: Boolean = false) {
        var anchor: String? = null
        /** Для [Trace], тот же, что [ruleKey] ее строки. */
        val name get() = if (caseSensitive) "$" + key else key
        /** Замена — тот же ключ с ударениями («старый замок = старый з+амок»): «+» ставится в текст как есть, регистр не трогаем. */
        val stressOnly = kind == LITERAL && '+' in value && value.replace("+", "").replace('\u2019', '\'') == key
    }

    /** Что сработало в [apply] и где: для тех, кто спросил ("Почему так читается"), при чтении его нет. [text] - тот же текст. */
    class Trace(text: String) {
        /** [key] - ключ строки, как его дает [ruleKey]; [from] и [to] - что она изменила, место в исходном тексте. */
        class Hit(val key: String, val from: Int, val to: Int)
        val hits = ArrayList<Hit>()
        /** Откуда буква нынешнего текста: с какого и до какого места исходного. Замена не буква в букву - все ее место. */
        private var start = IntArray(text.length) { it }
        private var end = IntArray(text.length) { it + 1 }
        private val step = ArrayList<IntArray>()

        internal fun mark(from: Int, to: Int, at: Int, until: Int) { step += intArrayOf(from, to, at, until) }

        /** Строка [key] отработала; null - осталось как было. */
        internal fun commit(key: String?, old: String, new: String) {
            if (key == null) { step.clear(); return }
            val s = IntArray(new.length); val e = IntArray(new.length); var i = 0; var o = 0
            fun plus(t: String, k: Int, from: Int) = k > from && t[k - 1] == '+'
            for ((from, to, at, until) in step) {
                System.arraycopy(start, i, s, o, from - i); System.arraycopy(end, i, e, o, from - i)
                i = to; o = until
                if (from == to) { val p = start.getOrNull(from) ?: end.lastOrNull() ?: 0; s.fill(p, at, until); e.fill(p, at, until); if (at < until) hits += Hit(key, p, p); continue }
                s.fill(start[from], at, until); e.fill(end[to - 1], at, until)
                val was = (from until to).filter { old[it] != '+' }; val now = (at until until).filter { new[it] != '+' }
                if (now.isEmpty() || was.size != now.size || !now.indices.all { new[now[it]].lowercaseChar().yoE() == old[was[it]].lowercaseChar().yoE() }) {
                    hits += Hit(key, start[from], end[to - 1]); continue
                }
                // те же буквы, прибавились ударения и "ё": каждая на своем месте, изменились только слова, где они встали
                for (k in now.indices) for (c in (if (plus(new, now[k], at)) now[k] - 1 else now[k])..now[k]) { s[c] = start[was[k]]; e[c] = end[was[k]] }
                val changed = now.indices.filter { new[now[it]] != old[was[it]] || plus(new, now[it], at) != plus(old, was[it], from) }
                if (changed.isEmpty()) continue
                var a = was[changed.first()]; var b = was[changed.last()]
                while (a > from && (wordChar(old[a - 1]) || old[a - 1] == '+')) a--
                while (b < to - 1 && (wordChar(old[b + 1]) || old[b + 1] == '+')) b++
                hits += Hit(key, start[a], end[b])
            }
            System.arraycopy(start, i, s, o, old.length - i); System.arraycopy(end, i, e, o, old.length - i)
            start = s; end = e; step.clear()
        }

        /** Лишние пробелы [apply] убирает последними. */
        internal fun squeeze(old: String) {
            val kept = old.indices.filter { old[it] != ' ' || it == 0 || old[it - 1] != ' ' }.dropWhile { old[it].isWhitespace() }.dropLastWhile { old[it].isWhitespace() }
            val s = start; val e = end
            start = IntArray(kept.size) { s[kept[it]] }; end = IntArray(kept.size) { e[kept[it]] }
        }

        /** Откуда буква [i] итога: с какого и до какого места исходного текста. */
        fun from(i: Int) = start[i]
        fun to(i: Int) = end[i]
        /** Буквы итога, которые вышли из места [from]..[to] исходного текста; пусто - не осталось ничего. */
        fun out(from: Int, to: Int): IntRange {
            val on = start.indices.filter { start[it] < to && end[it] > from }
            return if (on.isEmpty()) IntRange.EMPTY else on.first()..on.last()
        }
    }

    /** [trace] - записать, какие строки сработали. */
    fun apply(text: String, trace: Trace? = null): String {
        var result = text
        // апостроф книги (U+2019) — как прямой, неразрывный и узкие пробелы — как обычный: в книгах и во вставленном в «Разбор» тексте «в\u00a0кому»
        // не находил «в кому»; длина та же, в результат идут символы исходного текста
        var lower = spaced(text.lowercase())
        // lowercase у редких букв меняет длину строки — тогда индексы lower и text разъедутся,
        // indexOf-путь нельзя, всё через regex по всему тексту
        var aligned = lower.length == text.length
        val words = HashSet<String>()
        for (m in token.findAll(lower)) words += m.value
        for (id in candidates(words)) {
            val rule = rules[id]
            // правило не может совпасть, если хоть одного его слова нет в тексте
            if (!rule.tokens.all { it in words }) continue
            val next = when {
                rule.kind == REGEX -> applyRegex(result, rule, trace)
                rule.kind == LITERAL && aligned -> applyLiteral(result, lower, rule, trace)
                else -> applyWild(result, if (aligned) lower else null, rule, trace)
            }
            trace?.commit(rule.name.takeIf { next != null && next != result }, result, next ?: result)
            if (next != null && next != result) {
                result = next; lower = spaced(result.lowercase()); aligned = lower.length == result.length
            }
        }
        trace?.squeeze(result)
        // после удаления ключей могли остаться двойные или краевые пробелы
        return spaces.replace(result, " ").trim()
    }

    /** Номера правил, которые стоит пробовать на этом тексте, по возрастанию (= порядок файла
     * после сортировки по длине). ponytail: слова считаются по тексту до применения — если
     * правило A породило слово, по которому якорится B, B в этом проходе не сработает; и слово
     * ключа ищется как целое слово текста, так что ключ «abc.» не найдётся внутри «xabc.»
     * (regex без границ его бы нашёл). */
    private fun candidates(words: Set<String>): IntArray {
        if (index.isEmpty()) return always
        var out = always.copyOf(); var n = out.size
        for (w in words) {
            val ids = index[w] ?: continue
            if (n + ids.size > out.size) out = out.copyOf(maxOf(out.size * 2, n + ids.size))
            System.arraycopy(ids, 0, out, n, ids.size); n += ids.size
        }
        val res = out.copyOf(n); res.sort(); return res
    }

    private fun applyLiteral(text: String, lower: String, rule: Rule, trace: Trace?): String? {
        val key = rule.key
        val hay = if (rule.caseSensitive) spaced(text) else lower
        var i = hay.indexOf(key); if (i < 0) return null
        var sb: StringBuilder? = null; var last = 0
        while (i >= 0) {
            val end = i + key.length
            val ok = !rule.isWord || ((i == 0 || !wordChar(lower[i - 1])) && (end == lower.length || !wordChar(lower[end]) && !accent(lower[end])))
            // «+озера» уже размечено другой фразой — второе «+» дало бы «++озера»
            if (ok && !(rule.stressOnly && i > 0 && lower[i - 1] == '+')) {
                val out = sb ?: StringBuilder(text.length).also { sb = it }
                out.append(text, last, i); val at = out.length
                if (rule.stressOnly) { var k = i; for (c in rule.value) if (c == '+') out.append('+') else out.append(text[k++]) }
                else { out.append(rule.value); keepStart(out, at, text, i, end) }
                trace?.mark(i, end, at, out.length)
                last = end; i = hay.indexOf(key, end)
            } else i = hay.indexOf(key, i + 1)
        }
        return sb?.append(text, last, text.length)?.toString()
    }

    /** Маска (или ключ без маски, когда indexOf-путь недоступен): regex гоняется не по всему
     * тексту, а в окне вокруг каждого вхождения якорного слова — совпадение обязано его
     * содержать. Без lower/якоря — одно окно на весь текст. ponytail: окно = длина ключа + 64
     * символа в обе стороны, захват «*» длиннее этого совпадение потеряет. */
    private fun applyWild(text: String, lower: String?, rule: Rule, trace: Trace?): String? {
        val re = rule.re ?: toRegex(rule.key, rule.caseSensitive).also { rule.re = it }
        val m = re.toPattern().matcher(text).useTransparentBounds(true).useAnchoringBounds(false)
        var sb: StringBuilder? = null; var last = 0
        fun scan(from: Int, to: Int) {
            if (to <= last) return
            m.region(maxOf(last, from), to)
            while (m.find()) {
                val out = (sb ?: StringBuilder(text.length).also { sb = it }).append(text, last, m.start()); val at = out.length
                out.append(keepCase(expand(rule.value, m), m.group())); keepStart(out, at, text, m.start(), m.end())
                trace?.mark(m.start(), m.end(), at, out.length)
                last = m.end()
            }
        }
        val anchor = rule.anchor
        if (lower == null || anchor == null) scan(0, text.length)
        else {
            val slack = rule.key.length + 64
            var i = lower.indexOf(anchor)
            while (i >= 0) {
                val aEnd = i + anchor.length
                if ((i == 0 || !wordChar(lower[i - 1])) && (aEnd == lower.length || !wordChar(lower[aEnd])))
                    scan(i - slack, minOf(text.length, aEnd + slack))
                i = lower.indexOf(anchor, aEnd)
            }
        }
        return sb?.append(text, last, text.length)?.toString()
    }

    private fun applyRegex(text: String, rule: Rule, trace: Trace?): String? {
        // regex-правило может ссылаться на несуществующую группу ($2 при одной группе) или
        // содержать одинокий $ — это всплывает только при подстановке, а не при компиляции
        // regex; такое правило просто пропускаем, остальные не должны падать из-за него.
        return try {
            // у прочитанного с диска [stored] regex еще не скомпилирован
            val re = rule.re ?: userRegex(rule.key.removePrefix("~")).also { rule.re = it }
            val m = re.toPattern().matcher(text); if (!m.find()) return text
            val out = StringBuffer(text.length); var last = 0   // StringBuilder здесь только с Android 14
            do {
                val at = out.length + m.start() - last; m.appendReplacement(out, rule.value); last = m.end()
                keepStart(out, at, text, m.start(), m.end())
                trace?.mark(m.start(), m.end(), at, out.length)
            } while (m.find())
            m.appendTail(out).toString()
        }
            catch (e: IndexOutOfBoundsException) { null }
            catch (e: IllegalArgumentException) { null }
    }

    /** Разобранное - в [to], читает [stored]: разбор ста тысяч строк занимал на A32 секунды, и первая фраза после запуска ждала его.
     * Правила по порядку, слова-якоря со своими правилами, места правил, места якорей по хешу слова, [always] и место этого хвоста. */
    fun store(to: OutputStream) {
        val out = DataOutputStream(to)
        fun str(s: String) { val b = s.toByteArray(); out.writeInt(b.size); out.write(b) }
        fun ints(a: IntArray) { out.writeInt(a.size); for (x in a) out.writeInt(x) }
        val at = IntArray(rules.size) { i ->
            val r = rules[i]
            out.size().also {
                out.writeByte(r.kind or (if (r.isWord) WORD else 0) or (if (r.caseSensitive) CASE else 0)); str(r.key); str(r.value)
                out.writeInt(r.tokens.size); r.tokens.forEach(::str); out.writeInt(r.tokens.indexOf(r.anchor))
            }
        }
        var size = 1; while (size < index.size * 2) size *= 2
        val slots = IntArray(size)   // якоря идут после правил, места 0 у них не бывает
        for ((word, ids) in index) {
            var h = word.hashCode() and size - 1; while (slots[h] != 0) h = h + 1 and size - 1
            slots[h] = out.size(); str(word); ints(ids)
        }
        val tail = out.size(); ints(at); ints(slots); ints(always); out.writeInt(tail); out.flush()
    }

    /** Файл [store] в памяти: правило собирается, когда до него дошло, их нужны десятки из ста тысяч. */
    private class Bytes(val b: ByteBuffer) {
        fun str(p: Int) = String(ByteArray(b.getInt(p)) { b.get(p + 4 + it) })
        fun after(p: Int) = p + 4 + b.getInt(p)
        fun ints(p: Int) = IntArray(b.getInt(p)) { b.getInt(p + 4 + it * 4) }
    }
    private class StoredRules(private val f: Bytes, private val at: Int) : AbstractList<Rule>() {
        override val size = f.b.getInt(at)
        private val made = AtomicReferenceArray<Rule>(size)
        override fun get(index: Int): Rule = made[index] ?: run {
            val p = f.b.getInt(at + 4 + index * 4); val flags = f.b.get(p).toInt()
            val value = f.after(p + 1); var q = f.after(value)
            val tokens = Array(f.b.getInt(q).also { q += 4 }) { f.str(q).also { q = f.after(q) } }
            Rule(f.str(p + 1), f.str(value), flags and 3, flags and WORD != 0, tokens, caseSensitive = flags and CASE != 0)
                .also { it.anchor = tokens.getOrNull(f.b.getInt(q)); made[index] = it }
        }
    }
    /** Только поиск, перебирать незачем. */
    private class StoredIndex(private val f: Bytes, private val at: Int) : AbstractMap<String, IntArray>() {
        private val mask = f.b.getInt(at) - 1
        override val entries get() = throw UnsupportedOperationException()
        override fun isEmpty() = false
        override fun get(key: String): IntArray? {
            var h = key.hashCode() and mask
            while (true) { val p = f.b.getInt(at + 4 + h * 4); if (p == 0) return null; if (f.str(p) == key) return f.ints(f.after(p)); h = h + 1 and mask }
        }
    }

    companion object {
        private const val WORD = 4; private const val CASE = 8
        /** Записанное [store], оно занимает в [b] первые [end] байтов. Целость проверяет тот, кто читал файл. */
        fun stored(b: ByteBuffer, end: Int): Replacements {
            val f = Bytes(b); val rules = b.getInt(end - 4)
            val slots = rules + 4 + b.getInt(rules) * 4
            return Replacements(StoredRules(f, rules), StoredIndex(f, slots), f.ints(slots + 4 + b.getInt(slots) * 4))
        }

        private const val LITERAL = 0; private const val WILD = 1; private const val REGEX = 2
        private val spaces = Regex(" {2,}")
        /** Пробелы, которые в ключе пишутся обычным: неразрывный, цифровой, узкий неразрывный и типографские U+2000–U+200A. */
        private fun uSpace(c: Char) = c == '\u00a0' || c == '\u202f' || c in '\u2000'..'\u200a'
        private const val SPACE_CLASS = "[ \\u00a0\\u202f\\u2000-\\u200a]"
        private fun spaced(s: String): String {
            if (s.none { uSpace(it) || it == '\u2019' }) return s
            val a = s.toCharArray(); for (i in a.indices) if (uSpace(a[i])) a[i] = ' ' else if (a[i] == '\u2019') a[i] = '\''
            return String(a)
        }
        private val token = Regex("[\\p{L}\\d]+")
        private const val PROGRESS_STEP = 2000

        // те же классы, что и в regex-границах: \p{L} и ASCII-цифры
        private fun wordChar(c: Char) = c.isLetter() || c in '0'..'9'
        /** Знак ударения после гласной: слово здесь не кончилось, а ударение в нем уже указала книга. Иначе от «вдоль стены\u0301»
         * оставался один знак, и он читался «плюс» (30.12.2026). */
        private fun accent(c: Char) = c == '\u0301' || c == '\u0300'
        /** «*» — маска, только если в ключе есть буква или цифра: «***» (разделитель сцен) — текст. */
        private fun hasMask(key: String) = '*' in key && key.any { wordChar(it) }
        private fun isWord(key: String, mask: Boolean): Boolean {
            fun edge(c: Char) = wordChar(c) || (mask && c == '*')
            return edge(key.first()) && edge(key.last())
        }

        /** Замена отличается от совпадения только «+» и «е/ё» («темно-* = т+ёмно-*»): регистр букв — из текста,
         * «Темно-синий» → «Т+ёмно-синий», как у литерального stressOnly. Иначе замена как есть. */
        private fun keepCase(rep: String, src: String): String {
            val bare = rep.replace("+", "")
            if (bare.length != src.length || !bare.indices.all { bare[it].lowercaseChar().yoE() == src[it].lowercaseChar().yoE() }) return rep
            val out = StringBuilder(rep.length); var k = 0
            for (c in rep) if (c == '+') out.append(c) else { out.append(if (src[k].isUpperCase()) c.uppercaseChar() else c.lowercaseChar()); k++ }
            return out.toString()
        }
        /** Найденное [from]..[to] начиналось с заглавной сразу за точкой - и замена с места [at] с заглавной: по строчной
         * [Splitter] решил бы, что точка фразу не кончает («отказывать. Небо!» → «н+ебо»). Точка может быть и в самом найденном.
         * ponytail: смотрит первую букву; правило на два предложения сразу («пол. Небо») второе начало не вернет. */
        private fun <T> keepStart(out: T, at: Int, text: String, from: Int, to: Int) where T : CharSequence, T : Appendable {
            if (!text[(from until to).firstOrNull { text[it].isLetter() } ?: return].isUpperCase()) return
            val k = (at until out.length).firstOrNull { out[it].isLetter() } ?: return; val c = out[k]; if (!c.isLowerCase()) return
            val e = if (k > 0 && out[k - 1] == '+') k - 1 else k
            var i = e - 1; while (i >= 0 && out[i].isWhitespace()) i--
            if (i < 0 || i == e - 1 || out[i] != '.') return
            when (out) { is StringBuilder -> out.setCharAt(k, c.uppercaseChar()); is StringBuffer -> out.setCharAt(k, c.uppercaseChar()) }
        }
        private fun Char.yoE() = if (this == 'ё') 'е' else this

        /** «*» замены → захват такой же по счёту «*» ключа; лишние «*» — пусто. Без маски в ключе
         * «*» остаётся текстом: «*слово*» — маркер логического ударения для Marks. */
        private fun expand(value: String, m: Matcher): String {
            if ('*' !in value || m.groupCount() == 0) return value
            val out = StringBuilder(value.length + 16); var g = 0
            for (c in value) if (c == '*') { if (++g <= m.groupCount()) out.append(m.group(g) ?: "") } else out.append(c)
            return out.toString()
        }

        /** Замена без «*» при маске в ключе — «*» расставляются в неё явно, один раз при разборе:
         * Говорилка и Демагог подразумевают, что захват остаётся («туник*=туни<к» читает «туни<ка»,
         * «ворот* города=воро<т го<рода» — «воротах города»). По словам, если их в ключе и замене
         * поровну и все «*» ключа по краям слов; иначе краевые «*» ключа — на края замены, а
         * серединные при хвостовой «*» уходят вместе с ней в хвост (нумерация захватов сохраняется).
         * Пустая замена удаляет всё совпадение. */
        fun implicitStars(key: String, value: String): String {
            if ('*' in value || value.isEmpty() || !hasMask(key)) return value
            val kw = key.split(' ').filter { it.isNotEmpty() }
            val vw = value.split(' ').filter { it.isNotEmpty() }
            fun lead(w: String) = w.startsWith("*")
            fun trail(w: String) = w.endsWith("*") && w.length > 1
            if (kw.size == vw.size && kw.all { it != "*" && '*' !in it.trim('*') })
                return kw.indices.joinToString(" ") { i -> (if (lead(kw[i])) "*" else "") + vw[i] + (if (trail(kw[i])) "*" else "") }
            // отдельная «*» — целое слово: оно остаётся через пробел, иначе слиплось бы с заменой
            fun alone(i: Int) = key.getOrElse(i - 1) { ' ' } == ' ' && key.getOrElse(i + 1) { ' ' } == ' '
            val pre = if (!lead(key)) "" else if (alone(0)) "* " else "*"
            val post = if (trail(key)) key.indices.filter { key[it] == '*' }.drop(if (pre.isEmpty()) 0 else 1).joinToString("") { if (alone(it)) " *" else "*" } else ""
            return pre + value + post
        }

        /** Слово ключа с числом правил, где оно встречается: один объект на слово, без боксинга. */
        private class Tok(val s: String) { var n = 0 }

        /** onProgress получает число разобранных строк — для индикатора прогрева кэша.
         * На ART каждая аллокация и каждый боксинг Int в HashMap/компараторе на 62k правил
         * стоят заметных миллисекунд, поэтому здесь ручные циклы и никаких compareBy, а
         * построчные фазы (разбор строк, слова ключей) идут параллельно по ядрам. */
        fun parse(lines: List<String>, progress: ((Int) -> Unit)? = null): Replacements {
            // из потоков-работников прогресс приходит вразнобой — наружу только по возрастанию
            var reported = -1
            val onProgress: ((Int) -> Unit)? = progress?.let { cb -> { n -> synchronized(cb) { if (n > reported) { reported = n; cb(n) } } } }
            val pairs = parallel(lines, { chunk ->
                val out = ArrayList<Pair<String, String>>(chunk.size)
                for (line in chunk) {
                    val (key, v) = split(line) ?: continue
                    out += key to if (v.equals("{skip}", ignoreCase = true)) "" else v
                }
                out
            }) { done -> onProgress?.invoke(done / 2) }
            // одинаковый ключ дважды — побеждает последняя строка: правку дописывают в конец списка.
            // Ключ без «~» и «$» сравнивается без регистра: так он и матчит («Ворон» в своём списке перебивает «ворон» системного)
            run {
                val seen = HashSet<String>(pairs.size * 2); var w = pairs.size
                for (i in pairs.indices.reversed()) if (seen.add(sameKey(pairs[i].first))) pairs[--w] = pairs[i]
                pairs.subList(0, w).clear()
            }
            pairs.sortWith { a, b -> b.first.length - a.first.length }
            val canon = ConcurrentHashMap<String, Tok>() // одно слово — один объект на все правила
            // Rule + его слова; regex-правило с битым паттерном — null, выбрасывается ниже
            val built = parallel(pairs, { chunk ->
                chunk.map { (rawKey, value) ->
                    if (rawKey.startsWith("~")) {
                        // regex-правило: замена не экранируется, чтобы работали обратные ссылки
                        val re = try { userRegex(rawKey.removePrefix("~")) }
                            catch (e: PatternSyntaxException) { return@map null }
                        Rule(rawKey, value, REGEX, false, emptyArray(), re) to emptyArray<Tok>()
                    } else {
                        val cs = rawKey.length > 1 && rawKey[0] == '$' && rawKey[1] != '$'
                        val raw = (if (cs || rawKey.startsWith("$$") || rawKey.startsWith("##")) rawKey.substring(1) else rawKey).replace('\u2019', '\'')
                        val key = raw.lowercase()
                        val mask = hasMask(key)
                        val toks = keyTokens(key, mask, canon)
                        Rule(if (cs) raw else key, implicitStars(key, value), if (mask || ',' in key) WILD else LITERAL, isWord(key, mask),
                            Array(toks.size) { toks[it].s }, caseSensitive = cs) to toks
                    }
                }
            }) { done -> onProgress?.invoke(lines.size / 2 + done * (lines.size - lines.size / 2) / maxOf(1, pairs.size)) }
            val rules = ArrayList<Rule>(built.size)
            val ruleToks = ArrayList<Array<Tok>>(built.size)
            for (b in built) { if (b == null) continue; rules += b.first; ruleToks += b.second; for (t in b.second) t.n++ }
            // якорь — самое редкое по словарю слово ключа (при равной частоте — длиннее): так
            // корзины индекса мельче и на текст пробуется меньше правил
            val buckets = HashMap<String, IntList>()
            val always = IntList()
            for (i in rules.indices) {
                var anchor: Tok? = null
                for (t in ruleToks[i]) if (anchor == null || t.n < anchor.n || (t.n == anchor.n && t.s.length > anchor.s.length)) anchor = t
                rules[i].anchor = anchor?.s
                if (anchor == null) always.add(i) else buckets.getOrPut(anchor.s) { IntList() }.add(i)
            }
            val index = HashMap<String, IntArray>(buckets.size * 2)
            for ((k, v) in buckets) index[k] = v.toArray()
            onProgress?.invoke(lines.size)
            return Replacements(rules, index, always.toArray())
        }

        /** Кусками по ядрам, результат в исходном порядке; onProgress — сколько элементов
         * готово, из потоков-работников. Маленькие списки — в текущем потоке. */
        private fun <T, R> parallel(items: List<T>, work: (List<T>) -> List<R>, onProgress: (Int) -> Unit): ArrayList<R> {
            val threads = minOf(Runtime.getRuntime().availableProcessors(), items.size / PROGRESS_STEP + 1)
            if (threads <= 1) return ArrayList(work(items)).also { onProgress(items.size) }
            val chunk = (items.size + threads - 1) / threads
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val done = AtomicInteger()
                val futures = (0 until threads).map { i ->
                    val part = items.subList(i * chunk, minOf(items.size, (i + 1) * chunk))
                    pool.submit(Callable { work(part).also { onProgress(done.addAndGet(part.size)) } })
                }
                val out = ArrayList<R>(items.size)
                for (f in futures) out += f.get()
                return out
            } finally { pool.shutdown() }
        }

        /** Растущий IntArray вместо ArrayList<Int>: без боксинга. */
        private class IntList {
            private var a = IntArray(4); private var n = 0
            fun add(v: Int) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }
            fun toArray(): IntArray = a.copyOf(n)
        }

        /** Слова ключа, не примыкающие к «*»: по ним правило индексируется и отсекается. */
        private fun keyTokens(key: String, mask: Boolean, canon: ConcurrentHashMap<String, Tok>): Array<Tok> {
            val out = ArrayList<Tok>(4)
            var i = 0
            while (i < key.length) {
                if (!wordChar(key[i])) { i++; continue }
                val start = i
                while (i < key.length && wordChar(key[i])) i++
                if (mask && ((start > 0 && key[start - 1] == '*') || (i < key.length && key[i] == '*'))) continue
                val t = key.substring(start, i)
                val c = canon.getOrPut(t) { Tok(t) }
                if (c !in out) out += c
            }
            return out.toTypedArray()
        }

        /** Regex-ключ пользователя («~»), без учёта регистра. На телефоне regex — ICU: \b и \w знают
         * кириллицу. В JVM (тесты) с Java 19 \b и \w — только ASCII, «\bгл\.» не находил «гл.»;
         * там включаем Unicode-классы, чтобы тесты видели то же, что телефон. На Android флаг не
         * передаём: ICU и так Unicode, а старый Android неизвестный флаг мог бы не принять. */
        fun userRegex(pattern: String): Regex =
            Pattern.compile(pattern, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or jvmUnicode).toRegex()
        private val jvmUnicode =
            if (System.getProperty("java.vendor").orEmpty().contains("Android")) 0 else Pattern.UNICODE_CHARACTER_CLASS

        /** Regex для обычного (не «~») ключа: границы слова, маска «*» как группа, «,» с пробелами. */
        fun toRegex(key: String, caseSensitive: Boolean = false): Regex {
            val k = if (caseSensitive) key else key.lowercase()
            val mask = hasMask(k)
            val body = (if (mask) k.split('*') else listOf(k)).joinToString("([\\p{L}\\d-]*)") { part ->
                part.split(',').joinToString(",(?:\\s|$SPACE_CLASS)*") { seg ->
                    seg.split(' ').joinToString(SPACE_CLASS) { w ->
                        w.split('\'').joinToString("['\u2019]") { if (it.isEmpty()) "" else Regex.escape(it) }
                    }
                }
            }
            val src = if (isWord(k, mask)) "(?<![\\p{L}\\d])$body(?![\\p{L}\\d\u0301\u0300])" else body
            return if (caseSensitive) Regex(src) else Regex(src, RegexOption.IGNORE_CASE)
        }

        /** «ключ = замена» → (ключ с «~», если есть; замена). Для regex-ключа разделитель —
         * первое « = » с пробелами, чтобы «=» внутри (?<=…) не рвал строку; если такого нет —
         * первый «=». Пустые, #-строки (кроме «##» — экранированной решётки Демагога) и строки
         * без разделителя — null. */
        fun split(line: String): Pair<String, String>? {
            // regex с пустой заменой: пробел после знака срезан вместе с хвостом строки
            val t = line.trim().let { if (it.startsWith("~") && it.endsWith(" =")) "$it " else it }
            if (t.isEmpty() || (t.startsWith("#") && !t.startsWith("##"))) return null
            val sep = if (t.startsWith("~") && t.contains(" = ")) " = " else "="
            val i = t.indexOf(sep)
            if (i < 0) return null
            val key = t.substring(0, i).trim()
            return key.takeIf { it.isNotEmpty() }?.let { it to t.substring(i + sep.length).trim() }
        }

        /** По чему [parse] узнает, что ключ [k] уже был. */
        internal fun sameKey(k: String) = if (k.startsWith("~")) k else k.replace('\u2019', '\'').let { if (it.length > 1 && it[0] == '$' && it[1] != '$') it else it.lowercase() }

        /** Ключ строки [raw] (из [split]) так, как его называет [Trace]: без регистра, а с "$" и "~" как написан. */
        fun ruleKey(raw: String): String {
            if (raw.startsWith("~")) return raw
            val k = (if (raw.startsWith("$$") || raw.startsWith("##")) raw.substring(1) else raw).replace('\u2019', '\'')
            return if (raw.length > 1 && raw[0] == '$' && raw[1] != '$') k else k.lowercase()
        }

        /** Почему regex-ключ не скомпилируется; null — всё в порядке. Для диалога редактирования. */
        fun patternError(pattern: String): String? =
            try { userRegex(pattern); null } catch (e: PatternSyntaxException) { e.description }

        /** Почему замена упадёт на подстановке; текст ошибки по [ValueError] выбирает экран. */
        enum class ValueErrorKind { TRAILING_BACKSLASH, LONE_DOLLAR, NO_GROUP }
        data class ValueError(val kind: ValueErrorKind, val group: Int = 0, val groups: Int = 0)

        /** Почему замена упадёт на подстановке ($N больше числа групп, одинокий «$», «\» в конце);
         * null — всё в порядке или сам regex битый (это уже сказал patternError).
         * Именованные группы ${name} не проверяются. */
        fun replacementError(pattern: String, value: String): ValueError? {
            val groups = try { Regex(pattern).toPattern().matcher("").groupCount() }
                catch (e: PatternSyntaxException) { return null }
            var i = 0
            while (i < value.length) {
                when (value[i]) {
                    '\\' -> { if (i + 1 >= value.length) return ValueError(ValueErrorKind.TRAILING_BACKSLASH); i++ }
                    '$' -> {
                        val c = value.getOrNull(i + 1)
                        if (c == null || !(c.isDigit() || c == '{')) return ValueError(ValueErrorKind.LONE_DOLLAR)
                        if (c.isDigit() && c.digitToInt() > groups) return ValueError(ValueErrorKind.NO_GROUP, c.digitToInt(), groups)
                    }
                }
                i++
            }
            return null
        }
    }
}
