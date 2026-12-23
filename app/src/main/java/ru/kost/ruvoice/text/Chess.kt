package ru.kost.ruvoice.text

/**
 * Шахматная запись (правило chess): "12. Кf3 Сg4" - "двенадцатый ход: конь эф три, слон же четыре". Русские буквы фигур, латинские и
 * фигурки, короткая и полная запись. Работа в два приема. [shield] - до деления на фразы: точка номера и оценки хода становятся
 * служебными знаками, а между ходами партии встает точка. Букв и цифр он не меняет: по ним плеер ищет начала фраз
 * ([ru.kost.ruvoice.player.Sentences]), а подсветка - слова. [read] - до числовых правил: ходы словами.
 */
object Chess {
    // служебные знаки: после номера - ход белых и ход черных, после латинской К - чья она
    private const val WHITE = '\uE0C0'; private const val BLACK = '\uE0C1'; private const val KNIGHT = '\uE0C2'; private const val KING = '\uE0C3'
    private const val FIRST = '\uE0C4'
    /** Оценки хода и позиции; знак на месте i - [FIRST] + i. */
    private val marks = listOf("!!" to "отл+ичный х+од", "??" to "гр+убая ош+ибка", "!?" to "интер+есный х+од", "?!" to "сомн+ительный х+од",
        "!" to "с+ильный х+од", "?" to "ош+ибка", "±" to "у б+елых перев+ес", "∓" to "у ч+ёрных перев+ес", "⩲" to "у б+елых чуть л+учше",
        "⩱" to "у ч+ёрных чуть л+учше", "+-" to "у б+елых в+ыиграно", "-+" to "у ч+ёрных в+ыиграно", "=" to "р+авенство")
    private const val CODES = "\uE0C4-\uE0D0"
    private fun code(s: String) = marks.indexOfFirst { it.first == s.replace(dashRe, "-") }.takeIf { it >= 0 }?.let { FIRST + it }

    // а, с, е в адресе поля и С, К в фигуре бывают и русскими, и латинскими
    private const val FILE = "[a-hасе]"
    private const val SQ = "$FILE[1-8]"
    private const val DASH = "[-‑–—−]"
    private const val TAKES = "[x:×хX]"
    private const val PIECE = "(?:Кр|Kp|K[\uE0C2\uE0C3]?|[КФЛСCQRBNп♔-♟])"
    /** Пешка берет, взятое поле без цифры или без знака: "ed", "cd5". Только соседние вертикали. */
    private const val PAIR = "(?:[aа]b|b[aаcс]|[cс][bd]|d[cсeе]|[eе][df]|f[eеg]|g[fh]|hg)"
    private val dashRe = Regex(DASH)
    /** Пробел любой ширины: неразрывный плеер видит в книге, а движок - уже обычным, и фразы у них должны совпасть. */
    private const val SP = "[\\s\u00a0\u202f\u2000-\u200a]"
    // "счет 0-0" - не рокировка
    private const val CASTLE = "(?<![Сс]ч[её]т$SP|[Сс]ч[её]том$SP|[Нн]ичь[яюей]$SP)[0OО]$DASH[0OО](?:$DASH[0OО])?(?!$DASH[\\p{L}\\d])"
    private const val LEFT = "(?<![\\p{L}\\d/+-])"
    private const val RIGHT = "(?![\\p{L}\\d])"
    // 1 рокировка; 2 фигура, 3 откуда, 4 взятие, 5 поле; 6 откуда, 7 взятие, 8 поле; 9 пешка откуда, 10 поле; 11 пешка "ed5"; 12 поле; 13 "ed"
    // 14 превращение, 15 шах или мат, 16 оценка хода, 17 оценка позиции
    private const val MOVE = "$LEFT(?:($CASTLE)|($PIECE)($FILE?[1-8]?)(?:$DASH|($TAKES))?($SQ)|($SQ)(?:$DASH|($TAKES))($SQ)|($FILE)$TAKES($SQ)|($PAIR[1-8])|($SQ)|($PAIR))" +
        "(?:(?<=[18])[=/]?\\(?([ФЛСКQRBN♕-♘♛-♞])\\)?)?(\\+\\+|\\+(?![-−–])|#|[x×хX])?$RIGHT([!?]{1,3}|[\uE0C4-\uE0C9])?($SP?(?:[±∓⩲⩱\uE0CA-\uE0D0]|\\+[-−–]|[-−–]\\+|=)$RIGHT(?! ?\\d))?"
    private val moveRe = Regex(MOVE)
    private const val NUM = "(?<![\\p{L}\\d.,:/])\\d{1,3}"
    private const val GAP = "$SP?"
    private const val BLACK_DOTS = "\\.?$GAP…|\\.$GAP\\.$GAP\\.(?:$GAP\\.)?"
    private val numberRe = Regex("($NUM)$GAP(?:($BLACK_DOTS)|\\.)(?=$SP*$MOVE)")
    private val numberedRe = Regex("($NUM)([$WHITE$BLACK])$SP*")
    private val nextNumberRe = Regex("$SP*\\d{1,3}[$WHITE$BLACK]")
    /** Между ходами: до пробела - конец хода, после - номер. Запятая там же лишняя. */
    private val betweenRe = Regex("(?<=[1-8+#$CODES]|[1-8][x×хX]|$DASH[0OО]|[a-h][a-h]|[18][ФЛСКQRBN])(\\)?)[,;]?$SP+(?=\\d{1,3}[$WHITE$BLACK])")
    private val latinPieceRe = Regex("$LEFT[QRBN]$FILE?[1-8]?x?$SQ")
    private val cyrRe = Regex("[А-Яа-яЁё]")
    private val questionRe = Regex("(?<!\\p{L})(?:почему|зачем|что|как|куда|какой|разве|неужели|можно|нельзя|ли|или)(?!\\p{L})", RegexOption.IGNORE_CASE)
    private const val LOOK = 80

    fun shield(text: String): String {
        var s = numberRe.replace(text) { m -> m.groupValues[1] + if (m.groupValues[2].isEmpty()) WHITE else BLACK }
        if (!moveRe.containsMatchIn(s)) return text
        // Латинская К: в английской записи король, в русской книге так распознан конь
        val king = latinPieceRe.containsMatchIn(s) || !cyrRe.containsMatchIn(s)
        var end = -1   // где кончился прошлый ход или номер
        s = moveRe.replace(s) { m ->
            val run = follows(s, m, end); val g = m.groupValues
            if (!run && loose(g)) return@replace m.value
            end = m.range.last + 1
            var v = m.value
            if (g[1].isNotEmpty()) v = v.replace('-', '–')   // "О-О" через дефис - растяжка гласной
            if (g[2] == "K") v = "K" + (if (king) KING else KNIGHT) + v.drop(1)
            if (g[17].isNotEmpty()) code(g[17].trim())?.let { v = v.dropLast(g[17].length) + it }
            val mark = g[16]
            if (mark.isEmpty()) return@replace v
            val rest = s.substring(end, minOf(s.length, end + LOOK)); val next = rest.trimStart()
            val goes = next.isNotEmpty() && (nextNumberRe.matchesAt(s, end) || moveRe.matchesAt(s, end + rest.length - next.length))
            // "Почему не Кf3?", "Он сыграл e4!" - знак самой фразы, а не оценка хода
            val last = !goes && (next.isEmpty() || rest !== next && next[0].let { it.isUpperCase() || it in "«\"“„—–" })
            if (last && mark.length == 1 && (!run || mark == "?" && questionRe.containsMatchIn(s.substring(maxOf(0, m.range.first - LOOK), m.range.first)))) return@replace v
            val c = (code(mark) ?: code(mark.take(2)) ?: code(mark.take(1)))?.toString() ?: mark
            val at = v.indexOf(mark)
            v.substring(0, at) + c + v.substring(at + mark.length) + if (last && next.isNotEmpty() && next[0] !in "—–") "." else ""
        }
        return betweenRe.replace(s, "$1. ")
    }
    /** "cd" и "О-О" буквами - ход только среди других ходов: "О-О, как больно". */
    private fun loose(g: List<String>) = g[13].isNotEmpty() || g[1].isNotEmpty() && g[1][0] != '0'
    /** Ход [m] идет сразу за номером или за прошлым ходом, который кончился в [end]. */
    private fun follows(s: String, m: MatchResult, end: Int): Boolean {
        var i = m.range.first
        while (i > 0 && s[i - 1].isWhitespace()) i--
        return i > 0 && (i == end || s[i - 1] == WHITE || s[i - 1] == BLACK)
    }

    /** В тексте ходы партии: латиница в них не английский язык. */
    fun marked(text: String) = text.any { it in WHITE..'\uE0D0' }

    private val files = mapOf('a' to "+а", 'b' to "б+э", 'c' to "ц+э", 'd' to "д+э", 'e' to "+е", 'f' to "+эф", 'g' to "ж+э", 'h' to "+аш",
        'а' to "+а", 'с' to "ц+э", 'е' to "+е")
    private fun square(s: String) = s.mapNotNull { files[it] ?: it.digitToIntOrNull()?.let { d -> Normalizer.cardinal(d.toLong()) } }.joinToString(" ")
    private fun piece(p: String) = when (p) {
        "Кр", "Kp", "K", "K$KING", "♔", "♚" -> "кор+оль"; "Ф", "Q", "♕", "♛" -> "ф+ерзь"; "Л", "R", "♖", "♜" -> "ладь+я"
        "С", "C", "B", "♗", "♝" -> "сл+он"; "п", "♙", "♟" -> "п+ешка"; else -> "к+онь"
    }
    // "после 12. Кf3" - "после двенадцатого хода"; "на 12. Кf3" годится и так
    private val cases = mapOf("после" to ("го" to "х+ода"), "до" to ("го" to "х+ода"), "вместо" to ("го" to "х+ода"), "кроме" to ("го" to "х+ода"), "от" to ("го" to "х+ода"),
        "к" to ("му" to "х+оду"), "по" to ("му" to "х+оду"), "перед" to ("ым" to "х+одом"))
    private val prepRe = Regex("(?<!\\p{L})(\\p{L}+)\\s+$")
    private const val RESULT = "(1${DASH}0|0${DASH}1|(?:1/2|½)$DASH(?:1/2|½))(?![\\p{L}\\d/-])"
    private val resultRe = Regex("(?<=[a-h][1-8]|[+#$CODES])(\\.?)\\s+$RESULT|^\\s*$RESULT(?=\\s*\\.?\\s*$)")
    // "по линии f", "вертикаль «c»"
    private val fileRe = Regex("(?<=(?:лини|вертикал)\\p{L}{1,4}$SP)([«\"]?)([a-h])([»\"]?)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)

    // "п. h7", "пп. a2, b2" в записи положения
    private val pawnRe = Regex("(?<!\\p{L})(пп?)\\.$SP*(?=$SQ$RIGHT)")

    fun read(text: String): String {
        var s = fileRe.replace(shield(text)) { m -> files.getValue(m.groupValues[2].lowercase()[0]) }
        s = pawnRe.replace(s) { m -> if (m.groupValues[1].length > 1) "п+ешки " else "п+ешка " }
        s = resultRe.replace(s) { m -> (if (m.range.first > 0) ", " else "") +
            (m.groupValues[2] + m.groupValues[3]).let { if (it[0] == '0') "поб+еда ч+ёрных" else if (it[1] == '/' || it[0] == '½') "ничь+я" else "поб+еда б+елых" } }
        var end = -1
        s = moveRe.replace(s) { m ->
            val run = follows(s, m, end); val g = m.groupValues
            if (!run && loose(g)) return@replace m.value
            end = m.range.last + 1
            val say = StringBuilder(when {
                g[1].isNotEmpty() -> if (g[1].length > 3) "дл+инная рокир+овка" else "кор+откая рокир+овка"
                g[2].isNotEmpty() -> listOf(piece(g[2]), square(g[3]), if (g[4].isNotEmpty()) TAKE else "", square(g[5])).filter { it.isNotEmpty() }.joinToString(" ")
                g[6].isNotEmpty() -> square(g[6]) + (if (g[7].isNotEmpty()) " $TAKE " else " ") + square(g[8])
                g[9].isNotEmpty() -> "${square(g[9])} $TAKE ${square(g[10])}"
                else -> (g[11] + g[13]).let { if (it.isEmpty()) square(g[12]) else "${square(it.take(1))} $TAKE ${square(it.drop(1))}" }
            })
            if (g[14].isNotEmpty()) say.append(' ').append(piece(g[14]))
            when (g[15]) { "" -> {}; "+" -> say.append(", ш+ах"); "++" -> say.append(", двойн+ой ш+ах"); else -> say.append(", м+ат") }
            for (c in g[16] + g[17].trim()) if (c >= FIRST) say.append(", ").append(marks[c - FIRST].second)
            for (c in g[16]) if (c < FIRST) say.append(c)   // знак самой фразы
            var i = end; while (i < s.length && s[i].isWhitespace()) i++
            // после ходов партии рассказ идет дальше: "12. Кf3 Сg4 белые стоят лучше"
            if (i in end + 1 until s.length && (run && s[i].isLetter() || moveRe.matchesAt(s, i))) say.append(',')
            say.toString()
        }
        return numberedRe.replace(s) { m ->
            val (suffix, word) = prepRe.find(s.substring(maxOf(0, m.range.first - 12), m.range.first))?.let { cases[it.groupValues[1].lowercase()] } ?: ("й" to "х+од")
            Normalizer.ordinal(m.groupValues[1].toLong(), suffix) + " " + word + (if (m.groupValues[2][0] == BLACK) " ч+ёрных: " else ": ")
        }
    }
    private const val TAKE = "бь+ёт"

    /** Сколько номерованных ходов делают книгу шахматной. */
    const val ENOUGH = 20
    private val bookRe = Regex("($NUM)$GAP(?:$BLACK_DOTS|\\.)$SP*$MOVE")
    /** Книга шахматная: в абзацах [paras] не меньше [ENOUGH] ходов с номерами по порядку, среди них ходы фигур и разные поля. */
    fun isBook(paras: Sequence<String>): Boolean {
        var n = 0; var pieces = 0; var last = -9; val squares = HashSet<String>()
        for (p in paras) {
            // без цифр номера хода нет; регулярка по всей книге - секунды при каждом открытии
            if ('.' !in p && '…' !in p || p.none { it in '0'..'9' || it >= '\u0660' && it.isDigit() }) continue
            for (m in bookRe.findAll(p)) {
                val g = m.groupValues; val k = g[1].toInt(); val near = k == 1 || k - last in 0..2; last = k
                // список, а не партия: "1. a4", "7. b5"; вариант возвращается к своему номеру, и его первый ход не в счет
                if (!near) continue
                n++
                if (g[2].isNotEmpty() || g[3].isNotEmpty()) pieces++
                squares += (g[6] + g[9] + g[11] + g[12] + g[13] + g[14]).takeLast(2)
                if (n >= ENOUGH && pieces >= 5 && squares.size >= 8) return true
            }
        }
        return false
    }
}
