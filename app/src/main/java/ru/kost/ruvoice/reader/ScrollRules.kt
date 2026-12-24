package ru.kost.ruvoice.reader

/** Книга свитком: где он стоит, сколько может проехать и далеко ли до места. Решения без Android. */
object ScrollRules {
    /** У верхнего поля стоит глава [chapter], уехавшая вверх на [y] px; за ее концом - просвет перед следующей. */
    data class At(val chapter: Int, val y: Int)

    /** Главы подряд, пустых среди них нет. */
    interface Tape {
        /** Высота главы сплошным текстом, null - еще не сверстана. */
        fun height(c: Int): Int?
        fun next(c: Int): Int?
        fun prev(c: Int): Int?
    }

    /** Проехать на [dy] px (вниз по книге больше 0) и сколько вышло на самом деле. Книга кончается, когда ее последняя строка - у
     *  нижнего поля: [room] - между полями. До главы, которой еще нет, едет не дальше края готовых. [gap] - просвет между главами.
     *  С [dy] 0 - вернуть место, оказавшееся за концом книги. */
    fun move(from: At, dy: Int, tape: Tape, gap: Int, room: Int): Pair<At, Int> {
        var c = from.chapter; val here = tape.height(c) ?: return from to 0
        var below = here - from.y - room; var more = tape.next(c)
        while (below < dy && more != null) { below += gap + (tape.height(more) ?: break); more = tape.next(more) }
        var above = from.y; var less = tape.prev(c)
        val want = if (dy < 0) dy else minOf(dy, if (more != null) maxOf(below, 0) else below)
        while (above < -want && less != null) { above += gap + (tape.height(less) ?: break); less = tape.prev(less) }
        val went = maxOf(want, -above)
        var y = from.y + went
        while (y < 0) { c = tape.prev(c)!!; y += tape.height(c)!! + gap }
        while (y >= h(tape, c) + gap) { val n = tape.next(c) ?: break; if (tape.height(n) == null) break; y -= h(tape, c) + gap; c = n }
        return At(c, y) to went
    }
    private fun h(tape: Tape, c: Int) = tape.height(c)!!

    /** Сколько px от [a] до [b]; null - дальше [limit] или между ними есть несверстанное. */
    fun distance(a: At, b: At, tape: Tape, gap: Int, limit: Int): Int? {
        if (a.chapter > b.chapter) return distance(b, a, tape, gap, limit)?.let { -it }
        var d = b.y - a.y; var c = a.chapter
        while (c != b.chapter) { d += (tape.height(c) ?: return null) + gap; c = tape.next(c) ?: return null; if (d - b.y > limit) return null }
        return d.takeIf { kotlin.math.abs(it) <= limit }
    }
}
