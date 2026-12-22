package ru.kost.ruvoice.player

object AwakeMarks {
    /** Последние [keep] касаний и отдельно последние [stirs] ворочаний, по порядку. Ворочание сразу после касания или раньше
     * чем через минуту после прошлого не в счет. */
    fun add(marks: List<AwakeMark>, m: AwakeMark, keep: Int = 20, stirs: Int = 10): List<AwakeMark> {
        fun near(last: AwakeMark?, ms: Long) = last != null && m.at - last.at in 0 until ms
        if (m.stir && (near(marks.lastOrNull(), TOUCH_MS) || near(marks.lastOrNull { it.stir }, STIR_MS))) return marks
        val spare = if (marks.count { it.stir == m.stir } < if (m.stir) stirs else keep) -1 else marks.indexOfFirst { it.stir == m.stir }
        return marks.filterIndexed { i, _ -> i != spare } + m
    }
    private const val TOUCH_MS = 10_000L
    private const val STIR_MS = 60_000L
    /** Столько покоя после ворочания - уже сон. На глаз: сверять с памятью утром. */
    private const val ASLEEP_MS = 10 * 60_000L

    /** Проспанное, когда чтение встало на [stopOffset] в [stopAt]. Начало - последнее касание, а если после него ворочались, то
     * первое ворочание, за которым [ASLEEP_MS] покоя: дальше поворачивались уже во сне. Такого нет - последнее. Нет меток или
     * остановка не позже начала (перемотали назад): null. */
    fun slept(marks: List<AwakeMark>, stopOffset: Int, stopAt: Long): IntRange? {
        val tail = marks.takeLastWhile { it.stir }
        val from = tail.filterIndexed { i, m -> (tail.getOrNull(i + 1)?.at ?: stopAt) - m.at >= ASLEEP_MS }.firstOrNull() ?: marks.lastOrNull()
        return from?.takeIf { stopOffset > it.offset }?.let { it.offset..stopOffset }
    }

    /** starts: начала предложений по возрастанию. Результат: начало предложения с меткой, отступив back (отрицательный
     * считается нулем) предложений назад, не раньше starts[0]. Пустой starts: сама метка. Метка раньше starts[0]:
     * starts[0]. Метка после последнего начала: отсчет от последнего предложения. */
    fun resumeOffset(mark: Int, starts: IntArray, back: Int): Int {
        if (starts.isEmpty()) return mark
        val i = maxOf(0, starts.indexOfLast { it <= mark })
        return starts[maxOf(0, i - maxOf(0, back))]
    }
}
