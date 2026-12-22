package ru.kost.ruvoice.player

object AwakeMarks {
    /** [keep] касаний и за ними не больше одного ворочания, последнего; ворочание раньше чем через 10 с после прошлой метки
     * не в счет. */
    fun add(marks: List<AwakeMark>, m: AwakeMark, keep: Int = 20): List<AwakeMark> {
        if (m.stir && marks.lastOrNull()?.let { m.at - it.at in 0 until STIR_MS } == true) return marks
        return marks.filter { !it.stir }.takeLast(if (m.stir) keep else keep - 1) + m
    }
    private const val STIR_MS = 10_000L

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
