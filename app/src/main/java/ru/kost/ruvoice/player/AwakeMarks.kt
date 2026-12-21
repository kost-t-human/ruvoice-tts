package ru.kost.ruvoice.player

object AwakeMarks {
    fun add(marks: List<AwakeMark>, m: AwakeMark, keep: Int = 20): List<AwakeMark> = (marks + m).takeLast(keep)

    /** От последней метки до остановки; нет меток: null. */
    fun slept(marks: List<AwakeMark>, stopOffset: Int): IntRange? = marks.lastOrNull()?.let { it.offset..stopOffset }

    /** starts: начала предложений по возрастанию. Начало предложения с меткой, отступив back назад, не раньше starts[0]. */
    fun resumeOffset(mark: Int, starts: IntArray, back: Int): Int {
        var i = starts.indexOfLast { it <= mark }
        if (i < 0) i = 0
        return starts[maxOf(0, i - back)]
    }
}
