package ru.kost.ruvoice.player

object AwakeMarks {
    fun add(marks: List<AwakeMark>, m: AwakeMark, keep: Int = 20): List<AwakeMark> = (marks + m).takeLast(keep)

    /** От последней метки до остановки; нет меток или остановка не позже метки (перемотали назад): null. */
    fun slept(marks: List<AwakeMark>, stopOffset: Int): IntRange? =
        marks.lastOrNull()?.takeIf { stopOffset > it.offset }?.let { it.offset..stopOffset }

    /** starts: начала предложений по возрастанию. Результат: начало предложения с меткой, отступив back (отрицательный
     * считается нулем) предложений назад, не раньше starts[0]. Пустой starts: сама метка. Метка раньше starts[0]:
     * starts[0]. Метка после последнего начала: отсчет от последнего предложения. */
    fun resumeOffset(mark: Int, starts: IntArray, back: Int): Int {
        if (starts.isEmpty()) return mark
        val i = maxOf(0, starts.indexOfLast { it <= mark })
        return starts[maxOf(0, i - maxOf(0, back))]
    }
}
