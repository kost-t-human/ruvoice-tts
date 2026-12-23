package ru.kost.ruvoice

/** Темп экранного чтеца: сколько просит он сам, множитель [Prefs.srRate] и предел [Prefs.srMaxRate]. Книг и плеера не касается. */
object SrSpeed {
    /** Самый быстрый темп движка: он же «без предела». */
    const val NO_LIMIT = SileroTtsService.SR_MAX_RATE

    /** Темп из последнего запроса чтеца, до нашего множителя; 0 - запросов не было. Только в памяти: экран настроек живет в том же процессе. */
    @Volatile var asked = 0f; private set
    /** [asked] стал другим; ставит открытый экран настроек, зовется на потоке синтеза. */
    @Volatile var onAsked: (() -> Unit)? = null

    /** Предел - после умножения; он не может сделать речь медленнее самого медленного темпа движка. */
    fun mix(asked: Float, rate: Float, max: Float): Float = (asked * rate).coerceAtMost(max).coerceIn(0.5f, SileroTtsService.SR_MAX_RATE)

    /** Темп фразы чтеца, который просит [asked]. */
    fun of(prefs: Prefs, asked: Float): Float {
        if (asked != this.asked) { this.asked = asked; onAsked?.invoke() }
        return mix(asked, prefs.srRate, prefs.srMaxRate)
    }
}
