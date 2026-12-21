package ru.kost.ruvoice.player

/** Таймер сна без UI: хозяин зовет tick() раз в 10 с. За минуту до конца onWarning, в конце onFire.
 * reset() (команда или движение) начинает отсчет заново с теми же минутами, пока таймер идет.
 * Не потокобезопасен: start/reset/cancel/tick зовутся с одного потока (Handler хозяина).
 * "До конца главы" таймер не считает: хозяин сам решает, когда сработать. */
class SleepTimer(private val now: () -> Long, val listener: Listener) {
    interface Listener { fun onWarning(); fun onFire(); fun onReset() }

    private var minutes = 0
    private var deadline = 0L
    private var warned = false
    private var running = false

    val remainingMs: Long get() = if (running) maxOf(0L, deadline - now()) else 0L

    fun start(minutes: Int) {
        this.minutes = minutes
        running = minutes > 0
        warned = false
        deadline = now() + minutes * 60_000L
    }

    fun reset() {
        if (!running) return
        deadline = now() + minutes * 60_000L
        warned = false
        listener.onReset()
    }

    fun cancel() { running = false }

    fun tick() {
        if (!running) return
        val left = deadline - now()
        if (left <= 0) { running = false; listener.onFire() }
        else if (left <= 60_000L && !warned) { warned = true; listener.onWarning() }
    }
}
