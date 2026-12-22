package ru.kost.ruvoice.player

/** Таймер сна без UI: хозяин зовет tick() раз в 10 с. За минуту до конца onWarning, в конце onFire.
 * reset() (команда или движение) начинает отсчет заново с теми же минутами, и после onFire тоже (хозяин еще
 * дочитывает предложение); остановился по таймеру - хозяин зовет cancel(), после него reset() ничего не делает.
 * Не потокобезопасен: start/reset/cancel/tick зовутся с одного потока (Handler хозяина).
 * "До конца главы" таймер не считает: хозяин сам решает, когда сработать. */
class SleepTimer(private val now: () -> Long, val listener: Listener) {
    interface Listener { fun onWarning(); fun onFire(); fun onReset() }

    private var minutes = 0
    private var deadline = 0L
    private var warned = false
    private var running = false

    /** Касание кнопки "+10" приходит и как касание экрана (reset), и как extend: до [tapUntil] extend считает от срока,
     * который был до сброса. */
    private var tapUntil = 0L
    private var beforeTap = 0L

    val remainingMs: Long get() = if (running) maxOf(0L, deadline - now()) else 0L

    fun start(minutes: Int) {
        this.minutes = minutes
        running = minutes > 0
        warned = false
        deadline = now() + minutes * 60_000L
        tapUntil = 0
    }

    /** [touch]: касание экрана. Оно может оказаться кнопкой "+10"; движение и прочие команды - нет. */
    fun reset(touch: Boolean = false) {
        if (minutes <= 0) return
        if (touch && now() >= tapUntil) { beforeTap = maxOf(deadline, now()); tapUntil = now() + TAP_MS }
        // продленный extend() таймер сброс не укорачивает
        restart(maxOf(deadline, now() + minutes * 60_000L))
    }

    /** Еще [min] минут к тому, что осталось; предупреждение снимается. */
    fun extend(min: Int) {
        if (minutes <= 0) return
        val from = if (now() < tapUntil) beforeTap else maxOf(deadline, now())
        tapUntil = 0
        restart(from + min * 60_000L)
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
        else if (left <= 60_000L && !warned) { warned = true; listener.onWarning() }
    }

    private companion object { const val TAP_MS = 1500L }
}
