package ru.kost.ruvoice.text

/**
 * Формулы в русском тексте: "F = m × a" - "эф равно эм умножить на а". Знаки и буквы переменных фильтр модели выкидывал или читал слогами
 * ("кс й"). Текст режется на знаки, самый длинный отрезок из них без обычных слов читается целиком; если в нем нет ни переменной, ни действия,
 * он остается как был. Числовые примеры ("2 + 3 = 5") читает Normalizer.arithmetic. Скобки не называются: от них остается пауза, как в любом тексте.
 */
internal object Formula {
    private enum class K { NUM, VAR, CAPS, FUN, BIG, OP, UP, LOW, OPEN, CLOSE, BAR, COMMA, PRIME, ROOT, WORD }
    /** [gap] - перед знаком пробел, [at] и [end] - место в тексте. */
    private class Tok(val k: K, val s: String, val gap: Boolean, val at: Int, val end: Int)

    private const val SUP = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻ⁿ⁽⁾ⁱᵃᵇᶜᵈᵉᵏᵐᵖᵗˣʸ"; private const val SUPS = "0123456789+-n()iabcdekmptxy"
    private const val SUB = "₀₁₂₃₄₅₆₇₈₉₊₋ₙₐₑₒₓᵢₖⱼₘₚₛₜᵥ"; private const val SUBS = "0123456789+-naeoxikjmpstv"
    private val greek = mapOf('α' to "альфа", 'β' to "бета", 'γ' to "гамма", 'δ' to "дельта", 'ε' to "эпсилон", 'ϵ' to "эпсилон", 'ζ' to "дзета", 'η' to "эта", 'θ' to "тета", 'ϑ' to "тета", 'ι' to "йота",
        'κ' to "каппа", 'λ' to "лямбда", 'μ' to "мю", 'µ' to "мю", 'ν' to "ню", 'ξ' to "кси", 'ο' to "о", 'π' to "пи", 'ρ' to "ро", 'σ' to "сигма", 'ς' to "сигма", 'τ' to "тау", 'υ' to "ипсилон", 'φ' to "фи", 'ϕ' to "фи",
        'χ' to "хи", 'ψ' to "пси", 'ω' to "омега", '∂' to "дэ", '∇' to "набла", 'ℏ' to "аш с чертой")
    private const val GREEK = "α-ωΑ-Ωϵϑϕµ∂∇ℏ"
    private val functions = mapOf("arcsin" to "арксинус", "arccos" to "арккосинус", "arctg" to "арктангенс", "arcctg" to "арккотангенс", "arctan" to "арктангенс", "sin" to "синус", "cos" to "косинус",
        "tg" to "тангенс", "tan" to "тангенс", "ctg" to "котангенс", "cot" to "котангенс", "sec" to "секанс", "cosec" to "косеканс", "csc" to "косеканс", "sh" to "гиперболический синус", "ch" to "гиперболический косинус",
        "th" to "гиперболический тангенс", "log" to "логарифм", "ln" to "натуральный логарифм", "lg" to "десятичный логарифм", "lb" to "двоичный логарифм", "exp" to "экспонента", "det" to "определитель", "rank" to "ранг", "rang" to "ранг",
        "sinh" to "гиперболический синус", "cosh" to "гиперболический косинус", "tanh" to "гиперболический тангенс",
        "Ln" to "логарифм", "Arcsin" to "арксинус", "Arccos" to "арккосинус", "Arctg" to "арктангенс", "Arcctg" to "арккотангенс", "sgn" to "знак", "sign" to "знак", "dim" to "размерность", "grad" to "градиент", "div" to "дивергенция", "rot" to "ротор", "floor" to "целая часть", "ceil" to "округление вверх", "const" to "константа", "diag" to "диагональ", "arg" to "аргумент")
    /** С пределами снизу и сверху. */
    private val bigs = mapOf("lim" to "предел", "max" to "максимум", "min" to "минимум", "sup" to "супремум", "inf" to "инфимум", "∑" to "сумма", "∏" to "произведение", "∫" to "интеграл", "∬" to "двойной интеграл",
        "∭" to "тройной интеграл", "∮" to "интеграл по контуру", "⋃" to "объединение", "⋂" to "пересечение", "Σ" to "сумма")
    /** Функция, прилипшая к множителю и аргументу: "sinx", "tgα", "nlog". */
    private val gluedRe = Regex("^([a-zA-Z]?)(arcsin|arccos|arcctg|arctg|sin|cos|ctg|tg|log|ln|lg|lb)([a-zA-Z]?(?:d[a-z])?)$")
    private val signs = mapOf("=" to "равно", "≠" to "не равно", "≈" to "примерно равно", "≃" to "примерно равно", "≅" to "примерно равно", "≡" to "тождественно равно", "≤" to "меньше или равно", "⩽" to "меньше или равно",
        "≥" to "больше или равно", "⩾" to "больше или равно", "<" to "меньше", ">" to "больше", "≪" to "много меньше", "≫" to "много больше", "+" to "плюс", "-" to "минус", "−" to "минус", "–" to "минус", "±" to "плюс-минус", "∓" to "минус-плюс",
        "×" to "умножить на", "·" to "умножить на", "⋅" to "умножить на", "∙" to "умножить на", "*" to "умножить на", "÷" to "разделить на", "/" to "разделить на", ":" to "разделить на",
        "→" to "стремится к", "⟶" to "стремится к", "⇒" to "значит", "⟹" to "значит", "⇔" to "равносильно", "⟺" to "равносильно", "∈" to "принадлежит", "∉" to "не принадлежит", "∪" to "объединение", "∩" to "пересечение",
        "∖" to "без", "△" to "симметрическая разность", "⊂" to "входит в", "⊆" to "входит в", "⊃" to "содержит", "⊇" to "содержит", "∧" to "и", "∨" to "или", "¬" to "не", "∀" to "для любого", "∃" to "существует", "∠" to "угол", "∘" to "круг", "∝" to "пропорционально",
        "∥" to "параллельно", "⊥" to "перпендикулярно", "∼" to "эквивалентно", "~" to "примерно", "…" to "и так далее", "⋯" to "и так далее", "..." to "и так далее", "∣" to "делит", "↦" to "переходит в")
    private const val STRONG = "△=≠≈≃≅≡≤⩽≥⩾≪≫×÷±∓→⟶⇒⟹⇔⟺∈∉∪∩∖⊂⊆⊃⊇∀∃∠∝∼∧∨√∑∏∫∬∭∮⋃⋂^⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻ⁿⁱ"
    /** Отображение: "f: X → Y". */
    private val mapRe = Regex(":\\s?[A-Z][^→а-яё.;]{0,20}→")
    private val dsRe = Regex("(?:d[a-z]){2,3}")
    private const val UNARY = "~-−–+±∓√∀∃∠¬"
    /** Единицы латиницей: "5 km", "10 m/s". */
    private val unitRe = Regex("(?:km|cm|mm|kg|mg|Hz|kHz|MHz|GHz|GB|MB|KB|TB|kB|ms|px|kW|Wh|mAh|dB|rpm|fps)(?![a-zA-Z])|(?:m|g|s|N|J|V|W|A|K|Pa)(?:/(?:s|h|m|kg|min)|[²³])(?![a-zA-Z])")

    private val numRe = Regex("""\d{1,3}(?:[  ]\d{3})+(?![\d.,]\d|\d)|\d+(?:[.,]\d+)?""")
    /** "7/2" - простая дробь, ее читает Normalizer.fractionsSlash. */
    private val fractionRe = Regex("""\d{1,3}/\d{1,4}(?![\d.,/]\d|\d|[⁰¹²³⁴⁵⁶⁷⁸⁹ⁿ^])""")
    private val anyRe = Regex("[∞∅⌀$STRONG$SUB$GREEK\u2100-\u214F\\x{1D400}-\\x{1D7FF}+*/·⋅∙<>|a-zA-Z]")
    private val fancyRe = Regex("[\\x{1D400}-\\x{1D7FF}]|[\u2102\u210A-\u2115\u2119-\u211D\u2124\u2128\u212C-\u2134]")
    private val segmentRe = Regex("""(?<=[?\n]|\.\s)|(?<=!)(?=\s*(?:[\p{Lu}«"—]|$))""")
    /** Адреса и код: "?x=1&y=2", "https://". */
    private val codeRe = Regex("""\S*(?:://|www\.|[?&]\w+=|==|!=|=>|->|</|@\w)\S*""")
    private val englishRe = Regex("""(?<![\p{L}\d_^−+*/=(])[A-Za-z]?[a-z]{2,}(?![\p{L}\d_])""")
    private val cyrRe = Regex("[а-яё]{2}|[А-ЯЁ]")
    private val loneRe = Regex("""(?<![\p{L}\p{N}°_'’.@/&\\#%$+-])(\d*)(d?[a-zA-Z]|xy|yz|xz|xyz)([0-9]?)(?![\p{L}\p{N}_'’@/&\\#%$*^+-]|\.[\p{L}\d])""")
    /** После этих слов и заглавная буква - переменная: "множество A". */
    private val nounRe = Regex("""(?<!\p{L})(?:(?:под)?множеств|матриц|вектор|точ(?:к|ек)|букв|функци|фигур|(?:под)?пространств|оператор|событи|плоскост|отрез|переменн|величин|чис(?:л|ел)|коэффициент|параметр|дискриминант|уравнени|сил|масс|скорост|пусть|столб(?:е)?ц|колонк|ячейк|ос[ьи])\p{L}{0,4}\s$""", RegexOption.IGNORE_CASE)
    /** "том i" - римская цифра. */
    private val romanRe = Regex("""(?<!\p{L})(?:том|част|глав|раздел|книг|век|акт|сцен|тип|групп|класс|верси|пункт|уров)\p{L}{0,3}\s$""", RegexOption.IGNORE_CASE)
    /** Слова, при которых цифру читает Normalizer.romanNumerals. */
    private val romanPartRe = Regex("""(?<!\p{L})(?:том|част|глав|раздел|книг|акт)\p{L}{0,3}\s$""", RegexOption.IGNORE_CASE)
    private val romanSlashRe = Regex("""\s?/\s?\d""")
    private val nameRe = Regex("""[А-ЯЁ][а-яё]+\s$"""); private val quantityRe = Regex("""^(?:\s?[—–,.;:)(=]|$|\s[а-яё]+(?:ов|ев|ей|ек|ок)(?!\p{L}))""")
    /** Латинская "c" вместо предлога: "игрока c небольшой погрешностью". */
    private val withRe = Regex("""^\s[а-яё]"""); private val withBeforeRe = Regex("""[а-яё,]\s$""")
    private val minutesRe = Regex("""\d\s?[′″]"""); private val otherRe = Regex("""(?<![\p{L}\p{N}])[YZN](?![\p{L}\p{N}])""")
    /** "J. Smith", "Т. X. Петров", "P. 5", "C:\data": инициалы и диск. */
    private val initialRe = Regex("""^\.\s?[A-Za-z0-9]|^:[\\/]"""); private val initialsRe = Regex("""\p{Lu}\.\s?$""")
    private val latinBeforeRe = Regex("""[A-Za-z]{2,}[\s,"«»()]*$"""); private val latinAfterRe = Regex("""^[\s,"«»()]*[A-Za-z]{2,}""")
    private val wideRe = Regex("""(?<=[\p{L}\d)%°!])\s+([=×÷≈])\s+(?=[-−–]?\s?[\p{L}\d(√∑∫|])""")
    private val rowsRe = Regex(";(?:\\s*;)+")
    private val spacesRe = Regex(" {2,}")
    /** "³√", "^p√", "^(n − 1)√". */
    private val rootRe = Regex("(?:[$SUP]+|\\^[a-z\\d]|\\^\\([^()√]{1,12}\\))√")
    /** "n-й", "i-го" - энный, итого; "n-мерный", "x-координата" - буква именем. */
    private val nthRe = Regex("""(?<![\p{L}\d'-])[nmijkNMK][-‑]([оыауи]?(?:й|го|му|м|ми|х|я|ю|е))(?![\p{L}-])""")
    private val nthStems = mapOf('n' to "+энн", 'm' to "+эмт", 'i' to "+ит", 'j' to "й+от", 'k' to "к+ат")
    private val dashRe = Regex("""(?<![\p{L}\d'-])(?:[nmkpqxyz](?=-[а-яё]{3})|[A-Z](?=-(?:образн|тест|оценк|\s(?:и|или)\s)))""")
    /** Кубики: "2d6", "d20". */
    private val diceRe = Regex("""(?<![\p{L}\d.,'-])(\d*)d(\d{1,3})(?![\p{L}\d'])""")
    /** "9,966E54" */
    private val scientificRe = Regex("""(?<![\p{L}\d.,])(\d+[.,]\d+)[EЕ]([+−-]?\d{1,3})(?![\p{L}\d])""")
    /** Знак действия повторен при переносе строки в бумажной книге: "1/3R + + 1/3". */
    private val doubledRe = Regex(""" ([=×+]) \1(?= )""")
    /** Разряды тысяч у ответа и дроби: "= 46 656". */
    private val groupsRe = Regex("""(?<=[=≈×/]\s?)\d{1,3}(?:[ \u00A0]\d{3})+(?![ \u00A0]?\d)""")
    /** Формула словами: "((сила – 1) / 5) × урон – стоимость". */
    private val wordyRe = Regex("""^[•\s]*[\p{L}\s\d.,()–−/×=+-]{5,110}[.;:]?\s*$"""); private val notWordyRe = Regex("""(?<!\p{L})(?:это|или|если|где|и|а|то|не|для|при|из|на|от)(?!\p{L})|[a-zA-Z]|\d–\d""")
    private val wordyMinusRe = Regex("""(?<=[\p{L}\d)])\s+[–−-]\s+(?=[\p{L}\d(])"""); private val wordyDivRe = Regex("""(?<=[\p{L}\d)])\s+/\s+(?=[\p{L}\d(])""")

    fun read(text: String): String {
        if (!anyRe.containsMatchIn(text) && '=' !in text) return text
        val src = scientificRe.replace(text) { m -> m.groupValues[1] + " × 10" + m.groupValues[2].map { SUP[SUPS.indexOf(if (it == '−') '-' else it)] }.joinToString("") }
        val vars = HashSet<Char>()
        val t = src.split(segmentRe).joinToString("") { if (anyRe.containsMatchIn(it) && !codeRe.containsMatchIn(it)) segment(it, vars) else it }
        return lone(if (cyrRe.containsMatchIn(t)) diceRe.replace(t) { m -> (if (m.groupValues[1].isEmpty()) "" else m.groupValues[1] + " ") + "дэ " + m.groupValues[2] } else t, vars)
    }

    /** Буквы вне формулы: "где x - ускорение", "колода B". I, V и X без формулы рядом - римские цифры. */
    private fun lone(t: String, vars: Set<Char>): String {
        if (!cyrRe.containsMatchIn(t)) return t
        val nth = nthRe.replace(t) { m -> nthStems.getValue(m.value[0].lowercaseChar()) + when (m.groupValues[1].trimStart('о', 'ы', 'а', 'у', 'и')) { "го" -> "ого"; "му" -> "ому"; "м" -> if (m.groupValues[1] == "ым") "ым" else "ом"; "ми" -> "ыми"; "х" -> "ых"
            "я" -> "ая"; "ю" -> "ую"; "е" -> if (m.groupValues[1] == "ые") "ые" else "ое"; else -> "ый" } }
        var chain = -1   // "множества X, Y и Z"
        return dashRe.replace(loneRe.replace(nth) { m ->
            val w = m.groupValues[2]; val c = w.last(); val n = m.groupValues[1]; val before = nth.substring(maxOf(0, m.range.first - 40), m.range.first); val after = nth.substring(m.range.last + 1).take(40)
            val ix = m.groupValues[3]
            val known = c in vars && (w.length == 1 || 'd' in vars) || w.length == 1 && (nounRe.containsMatchIn(before) || chain >= 0 && nth.substring(chain, m.range.first).let { it == ", " || it == " и " }) || n.isNotEmpty() && c.isLowerCase() && vars.isNotEmpty() || n.isEmpty() && ix.isEmpty() && (w[0] == 'x' && w.length > 1 || w == "yz" || w in setOf("dx", "dy", "dz", "dt"))
            if (!known && ((w in "ivx" || c == 'L') && romanRe.containsMatchIn(before) || n.isNotEmpty() && c != 'X' || ix.isNotEmpty() || w.length > 1 || n.isEmpty() && (c == 'I' || c == 'V' || c == 'X' && (romanRe.containsMatchIn(before) || nameRe.containsMatchIn(before) || !quantityRe.containsMatchIn(after) || !otherRe.containsMatchIn(t))) || c.isUpperCase() && (initialRe.containsMatchIn(after) || after.startsWith(".") && initialsRe.containsMatchIn(before))) || after.startsWith(")") && '(' !in before || latinBeforeRe.containsMatchIn(before) || latinAfterRe.containsMatchIn(after)
                || before.trimEnd().lastOrNull()?.isDigit() == true || !known && after.startsWith(".") && after.length > 1 && !after[1].isWhitespace()) m.value
            else if (!known && c == 'c' && withRe.containsMatchIn(after) && withBeforeRe.containsMatchIn(before)) "с"
            else (if (n.isEmpty()) "" else "$n ").also { chain = m.range.last + 1 } + letters(w) + (if (ix.isEmpty()) "" else " " + Declension.cardinal(ix.toLong(), Case.NOM))
        }) { letters(it.value) }
    }

    private fun segment(src: String, vars: MutableSet<Char>): String {
        if (minutesRe.containsMatchIn(src)) return src   // "45°30′15″", "27″": минуты и дюймы
        var s = if (fancyRe.containsMatchIn(src)) fancyRe.replace(src) { java.text.Normalizer.normalize(it.value, java.text.Normalizer.Form.NFKC) } else src
        s = groupsRe.replace(doubledRe.replace(s, " $1")) { m -> m.value.filter { it.isDigit() } }
        if ('×' in s || '(' in s && " / " in s) if (wordyRe.matches(s) && cyrRe.containsMatchIn(s) && !notWordyRe.containsMatchIn(s)) s = wordyDivRe.replace(wordyMinusRe.replace(s, " минус "), " разделить на ")
        // английская фраза: "a" и "I" в ней не переменные
        if (!cyrRe.containsMatchIn(s) && englishRe.findAll(s).count { it.value !in functions && it.value !in bigs && it.value.length > 2 } > 1) return src
        val sb = StringBuilder(); var i = 0; var from = 0
        while (i < s.length) {
            val c = s[i]; val p = s.getOrNull(i - 1)
            if (c.isWhitespace() || p != null && (p.isLetterOrDigit() || p in "_'’@#\\" || p == '.' && s.getOrNull(i - 2)?.isLetterOrDigit() == true)) { i++; continue }
            // "Часть I / 003": римская цифра и номер, не деление
            if (c in "IVX" && romanSlashRe.matchesAt(s, i + 1) && romanPartRe.containsMatchIn(s.substring(maxOf(0, i - 20), i))) { i++; continue }
            val toks = trim(scan(s, i), s, i)
            if (toks.isEmpty()) { i++; continue }
            val end = toks.last().end
            if (!formula(toks, s, vars)) { i = if (toks.size == 1) end else toks[1].at; continue }
            sb.append(s, from, i)
            for (x in toks) if (x.k == K.VAR && x.s.length <= 2 || x.k == K.LOW || x.k == K.UP) vars += x.s.toList()
            val said = say(toks, s.getOrNull(end), s.getOrNull(end + 1), limit = s.substring(0, i).trimEnd().endsWith("при", true)).replace(spacesRe, " ").trim().replace(" ,", ",").replace(rowsRe, ";").replace("( ", "(").replace(" )", ")")
            if (sb.isNotEmpty() && sb.last().isLetterOrDigit()) sb.append(' ')
            sb.append(said); if (s.getOrNull(end)?.isLetterOrDigit() == true) sb.append(' ')
            i = end; from = end
        }
        sb.append(s, from, s.length)
        if (from == 0 && s.none { it in "=×÷≈" }) return if (cyrRe.containsMatchIn(s) && s.length != src.length) s else src
        // между словами: "урон = сила × 2"; числа со знаком читает arithmetic(): по "=" узнают и деление двоеточием
        return wideRe.replace(sb) { m ->
            val right = sb.substring(m.range.last + 1).trimStart(' ', '-', '−', '–').firstOrNull()?.isDigit() == true
            if (right && (sb[m.range.first - 1].isDigit() || m.groupValues[1] == "=")) m.value else " ${signs.getValue(m.groupValues[1])} " }
    }

    // ---------- разбор ----------

    private fun scan(s: String, from: Int): MutableList<Tok> {
        val out = ArrayList<Tok>(); var i = from
        fun operand() = out.lastOrNull()?.k.let { it == K.NUM || it == K.VAR || it == K.CAPS || it == K.FUN || it == K.BIG || it == K.CLOSE || it == K.LOW || it == K.UP || it == K.PRIME || it == K.BAR }
        while (i < s.length && out.size < 400) {
            var j = i; while (j < s.length && (s[j] == ' ' || s[j] == '\u00A0' || s[j] in "\u2009⋮⋱")) j++
            if (j >= s.length) break
            val gap = j > i; val c = s[j]
            fun add(k: K, t: String, end: Int) { out += Tok(k, t, gap, j, end); i = end }
            when {
                c.isDigit() -> {
                    val m = fractionRe.matchAt(s, j)?.takeIf { out.lastOrNull()?.let { l -> l.k == K.OP && l.s == "/" } != true } ?: numRe.matchAt(s, j)!!
                    if (operand() && !gap && out.last().k.let { it == K.VAR || it == K.CAPS }) {   // "x1" - индекс, "T34" - имя
                        if (out.last().k == K.CAPS || out.last().s.length != 1 || m.value.length > 2) return out
                        add(K.LOW, m.value, m.range.last + 1)
                    } else add(K.NUM, m.value, m.range.last + 1)
                }
                c in 'a'..'z' || c in 'A'..'Z' -> {
                    var e = j; while (e < s.length && (s[e] in 'a'..'z' || s[e] in 'A'..'Z')) e++
                    if (s.getOrNull(e)?.let { it.isLetter() && it !in greek && it.lowercaseChar() !in greek && it !in SUB && it !in SUP } == true) return out
                    if (gap && out.lastOrNull()?.k == K.NUM && unitRe.matchesAt(s, j)) return out
                    val w = s.substring(j, e); val glued = gluedRe.find(w)
                    when {
                        w == "Im" || w == "Re" -> if (s.getOrNull(e).let { it == ' ' || it == '(' }) add(K.FUN, if (w == "Im") "мнимая часть" else "действительная часть", e) else add(K.VAR, w, e)
                        w in functions -> add(K.FUN, functions.getValue(w), e)
                        w in bigs -> add(K.BIG, w, e)
                        // "tgαctgβ" - имя функции кончается там, где начинается греческая буква
                        glued != null -> { val (a, f, b) = glued.destructured
                            if (a.isNotEmpty()) add(K.VAR, a, j + 1)
                            out += Tok(K.FUN, functions.getValue(f), a.isNotEmpty() || gap, j + a.length, j + a.length + f.length); i = j + a.length + f.length
                            if (b.isNotEmpty()) { out += Tok(K.VAR, b, true, i, e); i = e } }
                        w.length == 1 -> add(K.VAR, w, e)
                        w.all { it in 'A'..'Z' } -> if (w.length > 5) return out else add(K.CAPS, w, e)
                        dsRe.matches(w) -> add(K.VAR, w, e)
                        w.length == 2 || w.length == 3 && w.drop(1).any { it in 'A'..'Z' } || w.length <= 4 && w.none { it in 'A'..'Z' } -> add(if (w.length == 2) K.VAR else K.WORD, w, e)
                        w.length == 3 && s.getOrNull(e) == '^' -> add(K.WORD, w, e)   // "Axe^kx"
                        else -> return out
                    }
                }
                c == 'Σ' && s.getOrNull(j + 1).let { it == '_' || it == ' ' } -> add(K.BIG, "Σ", j + 1)
                c == 'Δ' || c in greek || c.lowercaseChar() in greek && c in 'Α'..'Ω' -> add(K.VAR, c.toString(), j + 1)
                c in "хуХ" && s.getOrNull(j + 1)?.isLetter() != true && (gap || s.getOrNull(j - 1)?.isLetter() != true) && (out.lastOrNull().let { it?.k == K.OP || it?.k == K.NUM && !gap } ||
                    s.substring(j + 1).trimStart().firstOrNull()?.let { it in "=+−×·/^<>≤≥≠≈" || it in SUP || it in SUB } == true) -> add(K.VAR, if (c == 'у') "y" else "x", j + 1)
                c == '√' -> add(K.ROOT, "", j + 1)
                (c == '^' || c in SUP) && rootRe.matchesAt(s, j) -> { val m = rootRe.matchAt(s, j)!!; add(K.ROOT, m.value.dropLast(1).map { if (it in SUP) SUPS[SUP.indexOf(it)] else it }.filter { it !in "^()" }.joinToString(""), m.range.last + 1) }
                c == '^' || c in SUP -> {
                    if (!operand() || gap && c != '^') return out
                    if (c != '^') { var e = j; while (e < s.length && s[e] in SUP) e++; add(K.UP, s.substring(j, e).map { SUPS[SUP.indexOf(it)] }.joinToString(""), e) }
                    else { val e = script(s, j + 1); if (e < 0) return out; add(K.UP, s.substring(j + 1, e).trim(), e) }
                }
                c == '_' || c in SUB -> {
                    if (!operand() || gap) return out
                    if (c != '_') { var e = j; while (e < s.length && s[e] in SUB) e++; add(K.LOW, s.substring(j, e).map { SUBS[SUB.indexOf(it)] }.joinToString(""), e) }
                    else { val e = script(s, j + 1); if (e < 0) return out; add(K.LOW, s.substring(j + 1, e).trim(), e) }
                }
                c == '′' || c == '″' -> add(K.PRIME, c.toString(), j + 1)
                c == '\'' && !gap && out.lastOrNull()?.k == K.VAR && s.getOrNull(j + 1).let { it == '(' || it == ' ' } -> add(K.PRIME, "′", j + 1)
                c == '∞' || c == '∅' || c == '⌀' -> add(K.VAR, c.toString(), j + 1)
                c in "([{" -> add(K.OPEN, c.toString(), j + 1)
                c in ")]}" -> { if (out.count { it.k == K.OPEN } <= out.count { it.k == K.CLOSE }) return out; if (out.last().k == K.OP && out.last().s != "…" && out.last().s != "⋯" && out.last().s != "...") return out; add(K.CLOSE, c.toString(), j + 1) }
                c == '|' || c == '‖' -> add(K.BAR, "|", j + 1)
                c == '!' && !gap && operand() && (s.substring(j + 1).trimStart().firstOrNull()?.let { it in "=+-−×·/)(," } == true || s.getOrNull(j + 1)?.isDigit() == true || out.any { it.k == K.PRIME && it.s == "!" }) -> { add(K.PRIME, "!", j + 1) }
                s.startsWith("...", j) -> add(K.OP, "...", j + 3)
                c.toString() in bigs -> add(K.BIG, c.toString(), j + 1)
                c.toString() in signs -> {
                    if (c == '~' && out.lastOrNull()?.let { it.k == K.OP && it.s == "=" } != true) return out
                    // двоеточие - деление только с пробелами по бокам, длинное тире и дефис без опоры - не минус
                    if (c == ':' && !(gap && s.getOrNull(j + 1) == ' ') && !mapRe.matchesAt(s, j)) return out
                    if (c in "-–" && gap && s.getOrNull(j + 1)?.isWhitespace() == true && !operand() && out.lastOrNull()?.s != "=") return out
                    if (out.lastOrNull()?.let { it.k == K.OP && it.s == c.toString() && c in "+-<>*/" } == true) return out
                    add(K.OP, c.toString(), j + 1)
                }
                (c == ',' || c == ';') && out.isNotEmpty() -> { if (s.getOrNull(j + 1)?.isDigit() == true && out.none { it.k == K.OPEN }) return out; add(K.COMMA, c.toString(), j + 1) }
                else -> return out
            }
        }
        return out
    }
    /** Конец показателя или индекса: скобка целиком, число или одна буква, индекс словом. */
    private fun script(s: String, from: Int): Int {
        var i = from; while (s.getOrNull(i) == ' ') i++
        if (s.getOrNull(i) == '(' || s.getOrNull(i) == '{') { var d = 0; for (k in i until s.length) { if (s[k] in "({") d++ else if (s[k] in ")}" && --d == 0) return k + 1 }; return -1 }
        val start = i; if (s.getOrNull(i)?.let { it in "-−+" } == true) i++
        if (s.getOrNull(i)?.isDigit() == true) { while (s.getOrNull(i)?.isDigit() == true) i++; return i }
        val b = i; while (s.getOrNull(i)?.let { it.isLetter() } == true) i++
        return if (i > b || i > start && s.getOrNull(i) == null) i else if (s.getOrNull(i)?.let { it in "*∘+−∞±∓" } == true) i + 1 else -1
    }

    /** Без знаков, повисших по краям, и до первой незакрытой скобки. */
    private fun trim(toks: MutableList<Tok>, s: String, at: Int): List<Tok> {
        val open = ArrayList<Int>(); for ((i, t) in toks.withIndex()) if (t.k == K.OPEN) open += i else if (t.k == K.CLOSE) open.removeLastOrNull()
        while (true) {
            var n = open.firstOrNull() ?: toks.size
            while (toks.size > n) toks.removeAt(toks.size - 1)
            open.clear()
            toks.indexOfFirst { it.k == K.BAR }.let { b -> if (b >= 0 && toks.count { it.k == K.BAR } % 2 == 1) n = b }
            while (toks.size > n) toks.removeAt(toks.size - 1)
            val l = toks.lastOrNull() ?: return toks
            // "A = лучший": знак перед русским словом читается, если до него формула
            val keeps = l.k == K.OP && l.s in "=≠≈≤≥×∈" && toks.size > 1 && Regex("^\\s[«\"(]?(?:[а-яёА-ЯЁ]|\\?|[~≈]\\s?\\d)").containsMatchIn(s.substring(l.end))
            if (l.k == K.COMMA || l.k == K.OPEN || l.k == K.ROOT || l.k == K.OP && !keeps && l.s != "…" && l.s != "⋯" && l.s != "...") toks.removeAt(toks.size - 1)
            else { if (l.k == K.WORD && toks.size == 1) toks.clear(); break }
            for ((i, t) in toks.withIndex()) if (t.k == K.OPEN) open += i else if (t.k == K.CLOSE) open.removeLastOrNull()
        }
        val f = toks.firstOrNull() ?: return toks
        // знак в начале - или знак числа, или продолжение фразы: "урон = A × 2"
        if (f.k == K.COMMA || f.k == K.CLOSE || f.k == K.LOW || f.k == K.UP || f.k == K.OP && f.s !in UNARY && (f.s !in "=≠≈×÷≤≥<>∈+" || s.substring(0, at).trimEnd().lastOrNull()?.isLetterOrDigit() != true || toks.getOrNull(1)?.gap != true)) return emptyList()
        return toks
    }

    /** Есть переменная и действие. Одна буква, сокращение, "A/B" и "T-34" - еще не формула. */
    private fun formula(t: List<Tok>, s: String, vars: Set<Char>): Boolean {
        if (t.all { it.k == K.NUM || it.k == K.OP || it.k == K.OPEN || it.k == K.CLOSE || it.k == K.UP && it.s.all { c -> c.isDigit() || c in "+-−" } || it.k == K.PRIME }) return numeric(t)
        if (t.any { it.s == "∞" || it.s == "∅" || it.s == "⌀" }) return true
        if (t.none { it.k == K.UP && it.s.any { c -> c.isLetter() } } && t.none { it.k == K.VAR || it.k == K.FUN || it.k == K.BIG && it.s.length > 1 } && t.none { it.k == K.BIG || it.k == K.ROOT || it.k == K.LOW }) return false
        val strong = t.withIndex().any { (i, x) -> x.s in STRONG && x.k == K.OP && x.s.isNotEmpty() || x.k == K.UP && !unit(t, i) || x.k == K.LOW && t[i - 1].let { p -> p.k == K.BIG || p.k == K.VAR || p.k == K.FUN } && s[x.at].let { it == '_' || it in SUB } || x.k == K.ROOT || x.k == K.BIG && x.s.length == 1 && t.size > 1 || x.k == K.PRIME }
        // слово в скобках формулы бывает, а рядом с буквой через пробел - это уже фраза
        for ((i, x) in t.withIndex()) if (x.k == K.WORD || x.k == K.VAR && x.s.length == 2 && x.s[0] !in "dδ∂") {
            val a = t.getOrNull(i - 1); val b = t.getOrNull(i + 1)
            if (x.gap && a != null && a.k == K.VAR && (x.k == K.WORD || !strong) || b != null && b.gap && b.k == K.WORD || x.k == K.WORD && !strong) return false
        }
        if (strong) return true
        return t.withIndex().any { (i, x) ->
            val a = t.getOrNull(i - 1); val b = t.getOrNull(i + 1)
            fun one(y: Tok) = y.k == K.VAR && y.s.length == 1
            if (x.k == K.NUM && '/' in x.s && b != null && b.at == x.end && (b.k == K.VAR || b.k == K.OPEN)) return true   // "1/3R", "1/3(1 – R)"
            fun small(y: Tok?) = y != null && y.k == K.VAR && y.s[0] !in 'A'..'Z'
            when {
                x.k == K.FUN -> b != null && (b.k == K.VAR && (b.at > x.end || b.s[0] in greek) || b.k == K.NUM || b.k == K.OPEN && b.at == x.end)
                x.k == K.OPEN -> a?.k == K.VAR && !x.gap && a.s.length == 1 && close(t, i) - i in 2..6 && t.subList(i + 1, close(t, i)).all { it.k == K.VAR && it.s.length == 1 || it.k == K.COMMA || it.k == K.LOW }
                a == null || b == null || x.k != K.OP -> false
                x.s == "+" -> a.k != K.CAPS && b.k != K.CAPS && (small(a) || small(b) || x.gap && b.gap)
                x.s in "·⋅∙*" -> small(a) || small(b)
                x.s == "<" || x.s == ">" -> x.gap && b.gap
                x.s == "/" -> a.k == K.CLOSE || small(a) && small(b) && a.s[0] in vars && b.s[0] in vars || a.k == K.VAR && a.s in "xyz" && b.k == K.NUM || b.k == K.VAR && b.s.length == 1 && (b.s[0] !in 'A'..'Z' || b.s[0] in vars) && a.k == K.NUM || a.k == K.VAR && b.k == K.NUM && x.gap || a.k == K.VAR && b.k == K.VAR && a.s.length == 2 && b.s.length == 2 && a.s[0] == 'd' && b.s[0] == 'd'
                x.s in "-−–" -> x.gap == b.gap && (small(a) && a.s in "abcnxyz" && b.k == K.NUM || small(b) && b.s in "xyzn" && a.k == K.NUM && x.gap || x.s == "−" && (small(a) || small(b)) ||
                    x.gap && (one(a) && b.k == K.NUM && (a.s in "nN" || a.s[0] in vars || t.getOrNull(i - 2)?.k == K.OPEN) || one(b) && a.k == K.NUM && (b.s[0] in vars || t.getOrNull(i + 2)?.k == K.CLOSE)))
                else -> false
            }
        }
    }
    /** Числовой пример, где знак действия иначе читался бы паузой: "2·3 = 6", "12 / 4 = 3", "(20 – 10) / 6", "8!/(8 – 8)!". Остальные читает arithmetic(). */
    private fun numeric(t: List<Tok>): Boolean {
        if (t.any { it.k == K.PRIME }) return true
        fun at(i: Int, c: String) = t.getOrNull(i)?.let { it.k == K.OP && it.s in c } == true
        val sum = t.any { it.k == K.OP && it.s in "=×÷+≈" }
        return t.indices.any { i -> val x = t[i]; val b = t.getOrNull(i + 1)
            x.k == K.OP && b != null && when (x.s) {
                "·", "⋅", "∙" -> i > 0 && sum
                "/" -> x.gap && (sum || t[i - 1].k == K.CLOSE)
                "-", "–", "−" -> sum && (i > 0 && x.gap && b.gap && t[i - 1].k != K.OP || !b.gap && (i == 0 || t[i - 1].k == K.OPEN || at(i - 1, "=×+")))
                "~" -> true
                else -> false
            }
        }
    }
    /** "м²" латиницей: степень единицы, а не переменной. */
    private fun unit(t: List<Tok>, i: Int) = t[i].s.let { it == "2" || it == "3" } && t[i - 1].let { it.k == K.VAR && (it.s == "m" || it.s == "cm" || it.s == "km" || it.s == "mm") } && t.size <= 3
    private fun close(t: List<Tok>, i: Int): Int { var d = 0; for (k in i until t.size) if (t[k].k == K.OPEN) d++ else if (t[k].k == K.CLOSE && --d == 0) return k; return -1 }

    // ---------- чтение ----------

    private fun word(c: Char) = when (c) { '∅', '⌀' -> "пустое множество"; 'Δ' -> "дельта"; else -> greek[c] ?: greek[c.lowercaseChar()] ?: Pairs.letter(c) }
    private fun letters(s: String) = s.map(::word).joinToString(" ")

    /** Вложенное: показатель, индекс, предел. */
    private fun part(s: String, case: Case = Case.NOM): String {
        val x = s.trim().let { if (it.length > 1 && (it[0] == '(' || it[0] == '{') && pair(it)) it.substring(1, it.length - 1) else it }
        if (cyrRe.containsMatchIn(x) || x.length > 1 && x.all { it in 'а'..'я' }) return x
        val t = scan(x, 0); return if (t.isEmpty() || t.last().end < x.length) x else say(t, null, null, case).trim()
    }
    private fun pair(s: String): Boolean { var d = 0; for ((i, c) in s.withIndex()) if (c in "({") d++ else if (c in ")}" && --d == 0) return i == s.length - 1; return false }
    private fun simple(t: List<Tok>) = t.none { it.k == K.OP || it.k == K.COMMA || it.k == K.BIG || it.k == K.OPEN }

    /** [next], [next2] - что стоит в тексте за отрезком: число перед словом и единицей остается цифрами, его согласуют другие правила. */
    private fun say(t: List<Tok>, next: Char?, next2: Char?, first: Case = Case.NOM, limit: Boolean = false): String {
        var at = limit   // "при x → 0"
        val sb = StringBuilder(); var case = first; var i = 0; val geometry = t.any { it.k == K.FUN || it.k == K.OP && it.s in "∠⋅∥⊥" || it.k == K.VAR }; val map = t.any { it.k == K.OP && it.s == ":" } && t.any { it.k == K.OP && it.s == "→" }
        var argAt = -1   // место сразу за именем функции
        fun put(s: String) { sb.append(' ').append(s) }
        while (i < t.size) {
            val x = t[i]; val prev = t.getOrNull(i - 1); val after = t.getOrNull(i + 1); var keep = false
            when (x.k) {
                K.NUM -> { val n = x.s.filter { it.isDigit() }.takeIf { x.s.none { c -> c in ".,/" } && it.length < 16 }?.toLong()
                    val open = after == null && (next == '°' || next == '%' || next?.isLetter() == true || next == ' ' && (next2?.isLetter() == true || next2 == '%'))
                    val mixed = after?.k == K.NUM && '/' in after.s   // "14 1/2"
                    put(if (n == null || mixed || open && case == Case.NOM) x.s else Declension.cardinal(n, case)) }
                K.VAR -> put(if (case == Case.GEN && x.s in "∅⌀") "пустого множества" else if (x.s != "∞") letters(x.s) else if (case == Case.GEN || case == Case.DAT) "бесконечности" else "бесконечность")
                K.WORD -> put(if (x.s.length == 3 && (t.size > 1 || next == null)) letters(x.s) else x.s)
                K.CAPS -> put(if (geometry && x.s.length <= 3) letters(x.s) else x.s)
                K.FUN -> { put(x.s)
                    var k = i + 1
                    while (k < t.size && (t[k].k == K.LOW || t[k].k == K.UP)) { if (t[k].k == K.UP) put(power(t[k].s)) else if (x.s == "логарифм") put("по основанию ${part(t[k].s)} от") else put(part(t[k].s)); k++ }
                    i = k; argAt = k; case = if ("логарифм" in x.s) Case.GEN else Case.NOM; continue }
                K.BIG -> { i = big(t, i, sb); case = Case.NOM; continue }
                K.ROOT -> { put(when { x.s.isEmpty() -> "корень из"; x.s == "3" -> "кубический корень из"; x.s.all { it.isDigit() } -> "корень " + Normalizer.ordinal(x.s.toLong(), "ой") + " степени из"; else -> "корень степени " + part(x.s) + " из" }); case = Case.GEN; keep = true }
                K.LOW -> put(index(x.s))
                K.UP -> put((if (x.s == "T" && (prev?.k == K.CLOSE || prev?.k == K.VAR && prev.s[0] in 'A'..'Z')) "транспонированная" else power(x.s)) + if (after != null && x.s.length > 2 && x.s.drop(1).any { it in "+-−/" } && after.k != K.CLOSE && after.k != K.COMMA) "," else "")
                K.PRIME -> put(if (x.s == "!") "факториал" else if (x.s == "″") "два штриха" else "штрих")
                K.OPEN -> { val e = close(t, i); val inner = t.subList(i + 1, e)
                    val call = i != argAt && !x.gap && prev != null && (prev.k == K.VAR || prev.k == K.PRIME || prev.k == K.LOW) && (inner.none { it.k == K.OP } || prev.s.last() in "fghFGμφψ′″")
                    val arg = i == argAt || call
                    if (call) put("от")
                    if (arg && inner.none { it.k == K.OP || it.k == K.BIG || it.k == K.OPEN }) { put(say(inner, null, null, if (call) Case.GEN else case)); if (after != null && t.getOrNull(e + 1)?.k.let { it == K.OPEN || it == K.FUN || it == K.NUM || it == K.VAR && t[e + 1].s[0] != 'd' }) sb.append(',') }
                    // дробь и так держится на "разделить на": пауза нужна только у действия внутри
                    else if (simple(inner) && (prev?.s == "/" || t.getOrNull(e + 1)?.s == "/")) put(say(inner, null, null))
                    else sb.append(" (").append(say(inner, null, null).trim()).append(')')
                    i = e }
                K.CLOSE -> {}
                K.BAR -> { val e = (i + 1 until t.size).firstOrNull { t[it].k == K.BAR } ?: t.size; if (e >= t.size) { i++; continue }
                    val inner = t.subList(i + 1, e); put("модуль"); if (simple(inner)) put(say(inner, null, null).trim()) else sb.append(" (").append(say(inner, null, null).trim()).append(')'); i = e }
                K.COMMA -> sb.append(x.s)
                K.OP -> {
                    val unary = prev == null || prev.k == K.OP || prev.k == K.ROOT || prev.k == K.COMMA
                    if (x.s == "/" && derivative(t, i)) put("по") else if (map && x.s == ":") sb.append(',') else if (map && x.s == "→") put("в") else if (at && x.s == "→") { sb.append(", стремящемся к"); at = false } else put(signs.getValue(x.s))
                    keep = true
                    if (!(unary && x.s in "-−–+±∓")) case = when (x.s) { "<", ">", "≤", "⩽", "≥", "⩾" -> Case.GEN; "≠", "→", "⟶" -> Case.DAT; else -> Case.NOM }
                }
            }
            if (!keep) case = Case.NOM
            i++
        }
        return sb.toString()
    }
    private fun derivative(t: List<Tok>, i: Int): Boolean {
        fun d(x: Tok?) = x != null && x.k == K.VAR && x.s[0] in "d∂" && (x.s.length == 2 || x.s == "∂" || x.s == "d")
        if (!d(t.getOrNull(i + 1))) return false
        for (k in i - 1 downTo maxOf(0, i - 8)) if (d(t[k])) return true else if (t[k].k == K.OP) return false
        return false
    }

    private fun index(s: String): String {
        if (s.all { it.isDigit() }) return Declension.cardinal(s.toLong(), Case.NOM)
        return when (s) { "max" -> "макс"; "min" -> "мин"; "+" -> "с плюсом"; "-", "−" -> "с минусом"; "±" -> "плюс-минус"; "∓" -> "минус-плюс"; else -> if (s.length <= 3 && s.all { it in 'a'..'z' }) letters(s) else part(s).let { if (' ' in it && s.any { c -> c in "=<>≤≥≠" }) "($it)" else it } }
    }

    private fun power(s: String): String {
        val x = s.trim().let { if (it.length > 1 && it[0] == '(' && pair(it)) it.substring(1, it.length - 1) else it }
        val minus = x.startsWith('-') || x.startsWith('−'); val n = x.drop(if (minus) 1 else 0).trim()
        if (n.isNotEmpty() && n.length < 10 && n.all { it.isDigit() }) return when {
            !minus && n == "0" -> "в нулевой степени"; !minus && n == "2" -> "в квадрате"; !minus && n == "3" -> "в кубе"
            else -> "в " + (if (minus) "минус " else "") + Normalizer.ordinal(n.toLong(), "ой") + " степени"
        }
        return when (x) { "*" -> "со звёздочкой"; "+" -> "плюс"; "-", "−" -> "минус"; "°", "∘" -> "градусов"; else -> "в степени " + part(x) }
    }

    /** Сумма, интеграл, предел вместе с границами; возвращает место за ними. */
    private fun big(t: List<Tok>, at: Int, sb: StringBuilder): Int {
        var i = at + 1; var low = ""; var up = ""
        while (i < t.size && (t[i].k == K.LOW || t[i].k == K.UP)) { if (t[i].k == K.LOW) low = strip(t[i].s) else up = strip(t[i].s); i++ }
        sb.append(' ').append(bigs.getValue(t[at].s))
        val eq = low.indexOf('='); val to = low.indexOf('→')
        when {
            low.isEmpty() -> {}
            to > 0 -> sb.append(" при ").append(part(low.substring(0, to))).append(", стремящемся к ").append(part(low.substring(to + 1), Case.DAT))
            eq > 0 -> { sb.append(" по ").append(part(low.substring(0, eq))).append(" от ").append(part(low.substring(eq + 1), Case.GEN)) }
            up.isNotEmpty() -> sb.append(" от ").append(part(low, Case.GEN))
            else -> sb.append(" по ").append(part(low))
        }
        if (up.isNotEmpty()) sb.append(" до ").append(part(up, Case.GEN))
        if (low.isNotEmpty() && i < t.size && t[i].k != K.CLOSE && t[i].k != K.COMMA) sb.append(',')
        return i
    }
    private fun strip(s: String) = if (s.length > 1 && s[0] == '(' && pair(s)) s.substring(1, s.length - 1) else s
}
