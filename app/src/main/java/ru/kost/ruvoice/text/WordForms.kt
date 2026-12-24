package ru.kost.ruvoice.text

/** Остальные падежи слова, у которого человек поправил одну форму. Словаря здесь нет: только тип окончания и правило "ударение на основе в ней и
 * остается, на окончании - переходит на окончание". Какие из форм бывают на самом деле, решает книга. */
object WordForms {
    /** Форма [word] (строчными) читается [said]; [sure] - на именах с известным ударением так построенное верно не реже 97 раз из 100 (WordFormsTest). */
    data class Form(val word: String, val said: String, val sure: Boolean)

    /** Где ударение: на основе, на окончании или на последнем слоге формы без окончания: чье оно, видно только по суффиксу. */
    internal enum class Place { STEM, END, LAST }

    private const val VOWELS = "аеёиоуыэюя"
    private const val VELAR = "гкх"; private const val HUSH = "жшчщ"
    private fun Char.vowel() = this in VOWELS
    private fun Char.soft() = this == 'й' || this == 'ь' || this == 'ъ'

    /** Тип склонения: окончания по местам (падежи ед. ч. и мн. ч. как в [Case], у фамилий и прилагательных - м. р., ж. р., мн. ч.), варианты через "|". */
    internal enum class Type(table: String) {
        SURNAME(",а,у,а,ым|ом,е;а,ой,ой,у,ой|ою,ой;ы,ых,ым,ых,ыми,ых"),
        ADJ("ый|ий|ой,ого,ому,ого|ый|ий|ой,ым|им,ом;ая,ой,ой,ую,ой|ою,ой;ые|ие,ых|их,ым|им,ых|их|ые|ие,ыми|ими,ых|их"),
        SOFT_ADJ("ий,его,ему,его|ий,им,ем;яя,ей,ей,юю,ей|ею,ей;ие,их,им,их|ие,ими,их"),
        MASC(",а,у,а|,ом|ем,е;ы|и,ов|ев|ей,ам,ов|ев|ей|ы|и,ами,ах"),
        MASC_J("й,я,ю,я|й,ем,е|и;и,ев,ям,ев|и,ями,ях"),
        MASC_SOFT("ь,я,ю,я|ь,ем,е;и,ей,ям,ей|и,ями,ях"),
        FEM_SOFT("ь,и,и,ь,ью,и;и,ей,ям,ей|и,ями,ях"),
        FEM("а,ы|и,е,у,ой|ою|ей|ею,е;ы|и,,ам,|ы|и,ами,ах"),
        FEM_YA("я,и,е|и,ю,ей|ею,е|и;и,ь|й,ям,ь|й|и,ями,ях"),
        NEUT("о,а,у,о,ом,е;а,,ам,а,ами,ах");

        val slots: List<List<String>> = table.split(';').flatMap { it.split(',') }.map { it.split('|') }
        val noun get() = slots.size == 12
        val ends: Set<String> = slots.flatten().toSet()
        val nominative get() = slots[0]

        /** Бывает ли у основы [stem] окончание [e]; [onEnd] - ударное: "Гришей", но "Кузьмичом". */
        fun fits(stem: String, e: String, onEnd: Boolean?): Boolean {
            val c = stem.last(); val f = e.firstOrNull()
            return when (this) {
                SURNAME -> SUR.any(stem::endsWith) && stem.vowels() > 1   // "Лев" и "Чин" - нет
                MASC_J, FEM_YA -> !c.soft() || this == FEM_YA && c == 'ь'
                MASC_SOFT, FEM_SOFT, SOFT_ADJ -> !c.vowel() && !c.soft() && (this != SOFT_ADJ || c == 'н')
                ADJ, MASC, FEM, NEUT -> !c.vowel() && !c.soft() && when (f) {
                    'ы' -> c !in VELAR && c !in HUSH
                    'и' -> c in VELAR || c in HUSH
                    'о' -> this == ADJ || !(c in HUSH || c == 'ц') || onEnd != false
                    'е' -> when (e) { "е" -> true; "ев" -> c == 'ц'; "ей" -> c in HUSH && this == MASC || (c in HUSH || c == 'ц') && this == FEM && onEnd != true; else -> (c in HUSH || c == 'ц') && onEnd != true }
                    else -> true
                }
            } && (this != FEM_YA || c != 'и' || e != "е")
        }
    }

    private val SUR = listOf("ов", "ев", "ёв", "ин", "ын")
    /** Беглая гласная: конец начальной формы и он же перед окончанием. */
    private val FLEETING = listOf("ец" to "ц", "ец" to "йц", "лец" to "льц", "ок" to "к", "ек" to "к", "ёк" to "ьк", "ек" to "йк", "ёк" to "йк", "ел" to "л", "ёл" to "л", "ень" to "нь", "ер" to "р", "ёр" to "р", "ев" to "ьв")

    /** Разбор слова: [zero] - основа перед пустым окончанием, "ь" и "й", [stem] - перед остальными; у беглой гласной они разные. */
    internal class Parse(val type: Type, val stem: String, val zero: String, val end: String) {
        val fleeting get() = stem != zero
        /** Форма без окончания. */
        val nominative get() = if (type == Type.MASC_SOFT) zero + "ь" else zero
        fun base(e: String) = if (e.none { it.vowel() }) zero else stem
    }

    private fun String.vowels() = count { it.vowel() }
    private fun String.lastVowel() = indexOfLast { it.vowel() }

    internal fun parses(word: String): List<Parse> = Type.values().flatMap { t ->
        // "Иванов" - фамилия, а не несколько Иванов
        t.ends.filter { word.endsWith(it) && word.length - it.length >= 2 && (t != Type.MASC || it != "ов" && it != "ев") }.flatMap { e ->
            val s = word.dropLast(e.length)
            if (!t.fits(s, e, null)) emptyList() else {
                val out = arrayListOf(Parse(t, s, s, e))
                if (t == Type.MASC || t == Type.MASC_SOFT || t == Type.FEM || t == Type.NEUT) for ((long, short) in FLEETING) {
                    if (long.endsWith("ь") != (t == Type.MASC_SOFT)) continue
                    val l = long.removeSuffix("ь"); val sh = short.removeSuffix("ь")
                    if (e.none { it.vowel() }) { if (s.endsWith(l) && s.length > l.length && !s[s.length - l.length - 1].soft()) out += Parse(t, s.dropLast(l.length) + sh, s, e) }
                    else if (s.endsWith(sh) && s.length > sh.length && s[s.length - sh.length - 1].let { !it.soft() && (!it.vowel() || sh.length > 1) }) out += Parse(t, s, s.dropLast(sh.length) + l, e)
                }
                out.filter { it.stem.vowels() > 0 || it.end.vowels() > 0 }
            }
        }
    }

    /** Чем может стоять в книге слово [word] в других падежах, строчными. Разобрано всеми способами сразу, несуществующие формы поиску не мешают. */
    fun all(word: String): Set<String> = parses(word).flatMapTo(hashSetOf(word)) { p -> p.type.ends.filter { p.type.fits(p.base(it), it, null) }.map { p.base(it) + it } }

    /** Слово [word] без окончания, буквы те же. */
    fun stem(word: String): String = word.dropLast(parses(word.lowercase()).maxOfOrNull { it.end.length } ?: 0)

    /** Начало, общее у всех форм слова [word]: другие слова книги можно не смотреть. */
    fun prefix(word: String): String = parses(word).flatMap { listOf(it.stem, it.zero) }.fold(word) { a, b -> a.commonPrefixWith(b) }

    /** Где ударение [at] слова, разобранного как [p]. */
    internal fun place(p: Parse, at: Int): Place = when {
        at >= p.base(p.end).length -> Place.END
        p.end.vowels() > 0 || at != p.zero.lastVowel() -> Place.STEM
        p.fleeting -> Place.END   // "Кун+ец" - "Кунц+а"
        else -> Place.LAST
    }

    /** Форма с окончанием [e]: ударение на [onEnd] окончании или на букве [at] основы. */
    internal fun build(p: Parse, e: String, at: Int, onEnd: Boolean): List<Pair<String, String>> {
        val b = p.base(e); val w = b + e
        val k = if (!onEnd) at else if (e.vowels() > 0) b.length + e.indexOfFirst { it.vowel() } else b.lastVowel()
        if (k < 0 || k >= w.length || !w[k].vowel()) return emptyList()
        val s = w.substring(0, k) + "+" + w.substring(k)
        // "Ильей" в книге - "Иль+ёй" вслух, а пишут и так и так
        if (onEnd && YO[p.type]?.contains(e) == true) { val yo = s.replace("+е", "+ё"); return listOf(w to yo, yo.replace("+", "") to yo) }
        return listOf(w to s)
    }
    private val YO = mapOf(Type.MASC to listOf("ем"), Type.MASC_J to listOf("ем", "ев"), Type.MASC_SOFT to listOf("ем"), Type.FEM_YA to listOf("ей", "ею"))

    /** Последний слог основы под ударением: останется ли оно там. [ENDS] - уходит на окончание ("Ильич+а", "Ковальчук+а"), [EITHER] - бывает и так
     * и так, и слово строится как чаще всего. */
    private val ENDS = listOf("ич", "ик", "ук", "юк", "як", "арь")
    private val EITHER = ENDS - "юк" + listOf("ак", "ин", "ун", "аш", "ач", "ыш", "ыч", "ец", "ок", "ёк", "аль", "емль")

    private fun moves(p: Parse, pl: Place) = pl == Place.END || pl == Place.LAST && p.type != Type.SURNAME && ENDS.any(p.nominative::endsWith)
    private fun sure(p: Parse, pl: Place) = p.type != Type.FEM_SOFT && (p.type != Type.NEUT || SUR.any(p.stem::endsWith)) && when (pl) {
        Place.STEM -> true
        Place.LAST -> EITHER.none(p.nominative::endsWith) && (p.type != Type.MASC_SOFT || p.zero.vowels() > 1)
        Place.END -> p.type == Type.ADJ || p.type == Type.SURNAME   // в остальных рядом слишком много чужих: "Паш+ок" и "П+ашка"
    }

    internal class Row(val form: Form, val parse: Parse, val place: Place, val end: String)
    private class Guess(val p: Parse, val rows: List<Row>, seen: (String) -> Boolean) { val seen = rows.filter { seen(it.form.word) }; val n = this.seen.distinctBy { it.form.word }.size }

    /** Формы слова [word], которое читается [said] (те же буквы и один "+"): какие есть в книге ([exists]), а если тип окончания ясен - и те, каких
     * в ней нет. */
    fun of(word: String, said: String, exists: (String) -> Boolean): List<Form> = rows(word, said, exists).map { it.form }

    internal fun rows(word: String, said: String, exists: (String) -> Boolean): List<Row> {
        val at = said.indexOf('+')
        if (at !in word.indices || !LETTERS.matches(word) || said.replaceFirst("+", "") != word || !word[at].vowel()) return emptyList()
        val all = parses(word).mapNotNull { p ->
            val pl = place(p, at); val onEnd = moves(p, pl); val sure = sure(p, pl)
            if (onEnd && 'ё' in p.stem) return@mapNotNull null   // без ударения "ё" не бывает
            val rows = p.type.ends.filter { p.type.fits(p.base(it), it, onEnd) }.flatMap { e ->
                // "Ив+ан", но "Иван+ов": несколько Иванов в книге реже фамилии
                build(p, e, at, onEnd).map { (w, s) -> Row(Form(w, s, sure && (p.type != Type.MASC || e != "ов" && e != "ев")), p, pl, e) }
            }.filter { it.form.word != word }
            Guess(p, rows, exists)
        }.sortedByDescending { it.n }
        return merged(word, all, exists)
    }

    /** Сильнее разбор, чьих форм в книге больше; разошлись - форма под вопросом. */
    private fun merged(word: String, all: List<Guess>, exists: (String) -> Boolean): List<Row> {
        val out = LinkedHashMap<String, Row>()
        fun add(r: Row) {
            val was = out[r.form.word]
            if (was == null) out[r.form.word] = r else if (was.form.said != r.form.said) out[r.form.word] = Row(was.form.copy(sure = false), was.parse, was.place, was.end)
        }
        all.forEach { it.seen.forEach(::add) }
        rest(word, all, exists)?.filter { it.form.sure }?.forEach(::add)
        return out.values.toList()
    }
    private val LETTERS = Regex("[а-яё]+(?:-[а-яё]+)*")

    /** Формы, которых в книге нет: только когда по слову или по книге видно, как оно склоняется. */
    private fun rest(word: String, all: List<Guess>, exists: (String) -> Boolean): List<Row>? {
        if ('-' in word) return null
        val fit = all.filter { g -> g.p.run {
            val nominative = type.nominative.map { base(it) + it }.filter { it == word || exists(it) }; val ski = stem.endsWith("ск") || stem.endsWith("цк")
            if (type == Type.ADJ) ski || nominative.any { it.endsWith("ый") || it.endsWith("ой") && g.n > 0 }
            else nominative.isNotEmpty() && when (type) {
                Type.MASC_J -> !stem.endsWith("ски") && !stem.endsWith("цки")
                Type.FEM_YA -> !stem.endsWith("ска") && !stem.endsWith("цка")
                Type.MASC -> !Type.SURNAME.fits(zero, "", null) && FLEETING.none { (l, _) -> zero.endsWith(l) && l != "ер" && l != "ёр" }   // "Питер": беглая на этот конец - редкость
                Type.NEUT -> SUR.any(stem::endsWith)
                Type.SOFT_ADJ -> false
                else -> !fleeting
            }
        } }
        // поровну - вернее тот, где само слово в именительном: "Дюпон", а не "Дюпона"
        fun rank(g: Guess) = g.n * 2 + if (g.p.type.nominative.any { g.p.base(it) + it == word }) 1 else 0
        val best = fit.maxByOrNull(::rank) ?: return null
        if (fit.any { it !== best && rank(it) == rank(best) }) return null
        val keep = best.p.type.run { if (noun) slots.take(6) else slots }.flatten()
        return best.rows.filter { it.end in keep && it.end != "ою" && it.end != "ею" && (best.p.type != Type.SURNAME || it.end != "ом") }
    }
    /** То же, когда слово [word] читается другим словом [to] ("реки" - "речки"): склоняются оба, одинаково, ударение [to] - по тем же правилам. Типы
     * окончаний разошлись или [to] не одно слово - ничего. [known] - бывает ли такое слово: "речек", а не "речк". */
    fun replaced(word: String, to: String, exists: (String) -> Boolean, known: (String) -> Boolean): List<Form> {
        val low = to.lowercase(); val bare = low.replaceFirst("+", ""); val at = low.indexOf('+')
        if (!LETTERS.matches(word) || !LETTERS.matches(bare) || at == bare.length || at >= 0 && !bare[at].vowel()) return emptyList()
        val targets = parses(bare)
        val all = parses(word).flatMap { p -> targets.filter { it.type == p.type }.mapNotNull { q ->
            val t = p.type; val here = t.slots.any { p.end in it && q.end in it }
            if (!here || q.fleeting && !known(q.nominative)) return@mapNotNull null
            val pl = if (at < 0) Place.STEM else place(q, at); val onEnd = moves(q, pl); val sure = at < 0 || sure(q, pl)
            if (onEnd && 'ё' in q.stem) return@mapNotNull null
            Guess(p, t.ends.filter { t.fits(p.base(it), it, null) }.mapNotNull { e ->
                val x = e.takeIf { t.fits(q.base(it), it, onEnd) } ?: t.slots.first { e in it }.firstOrNull { t.fits(q.base(it), it, onEnd) } ?: return@mapNotNull null
                val b = q.base(x)
                if (x.isEmpty() && b.length > 1 && b.takeLast(2).none { it.vowel() } && !known(b)) return@mapNotNull null
                val said = if (at < 0) b + x else build(q, x, at, onEnd).lastOrNull()?.second ?: return@mapNotNull null
                Row(Form(p.base(e) + e, if (to[0].isUpperCase()) said.replaceFirstChar(Char::uppercaseChar) else said, sure), p, pl, e)
            }.filter { it.form.word != word }, exists)
        } }.sortedByDescending { it.n }
        return merged(word, all, exists).map { it.form }
    }
}
