package ru.kost.ruvoice.player

/** Таймер сна без UI: хозяин зовет tick() раз в 10 с, а если раньше есть чего ждать - через [nextMs]. За [ahead] до конца
 * onWarning, в конце onFire.
 * reset() (команда или движение) начинает отсчет заново с теми же минутами, и после onFire тоже (хозяин еще
 * дочитывает предложение); остановился по таймеру - хозяин зовет cancel(), после него reset() ничего не делает.
 * Не потокобезопасен: start/reset/cancel/tick зовутся с одного потока (Handler хозяина).
 * "До конца главы" таймер не считает: хозяин сам решает, когда сработать. */
class SleepTimer(private val now: () -> Long, val listener: Listener, private val ahead: () -> Long = { 60_000L }) {
    interface Listener { fun onWarning(); fun onFire(); fun onReset() }

    private var minutes = 0
    private var deadline = 0L
    private var warned = false
    private var running = false

    val remainingMs: Long get() = if (running) maxOf(0L, deadline - now()) else 0L

    /** За сколько до конца предупреждать. Не больше половины срока: у таймера на 5 минут пятиминутное затихание начиналось бы сразу. */
    val warnMs: Long get() = minOf(ahead(), maxOf(minutes / 2, 1) * 60_000L)

    /** Через сколько случится следующее: предупреждение или конец. */
    val nextMs: Long get() {
        if (!running) return Long.MAX_VALUE
        val left = deadline - now()
        return (if (!warned && left > warnMs) left - warnMs else left).coerceAtLeast(0)
    }

    /** [leftMs]: сколько осталось, если таймер заводили раньше. */
    fun start(minutes: Int, leftMs: Long = minutes * 60_000L) {
        this.minutes = minutes
        running = minutes > 0
        warned = false
        deadline = now() + leftMs
    }

    fun reset() {
        if (minutes <= 0) return
        // продленный extend() таймер сброс не укорачивает
        restart(maxOf(deadline, now() + minutes * 60_000L))
    }

    /** Еще [min] минут к тому, что осталось; предупреждение снимается. */
    fun extend(min: Int) {
        if (minutes <= 0) return
        restart(maxOf(deadline, now()) + min * 60_000L)
    }

    private fun restart(at: Long) {
        deadline = at
        running = true; warned = false
        listener.onReset()
    }

    fun cancel() { running = false; minutes = 0 }

    fun tick() {
        if (!running) return
        val left = deadline - now()
        if (left <= 0) { running = false; listener.onFire() }
        else if (left <= warnMs && !warned) { warned = true; listener.onWarning() }
    }
}
