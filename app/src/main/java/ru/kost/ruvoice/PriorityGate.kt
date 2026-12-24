package ru.kost.ruvoice

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Очередь к общей тройке моделей: forward фразы экранного чтеца (urgent) идет раньше ждущих normal, идущий
 * не прерывает. Книга плеера сюда не ходит, у нее своя тройка (SileroModels.player); normal сейчас только в тестах. Пока выставлен [urgentBegin] (чтец грузит модель, ставит потоки, готовит текст), новый normal не входит.
 * Порядок замков: сначала гейт, потом монитор моделей; внутри монитора [run] не звать. */
class PriorityGate {
    private val lock = ReentrantLock()
    private val free = lock.newCondition()
    private var busy = false
    @Volatile var urgentHeld = 0; private set
    @Volatile var waitingNormal = 0; private set
    @Volatile var waitingUrgent = 0; private set

    private var endedAt: Long? = null

    /** Чтец говорит или замолчал меньше [ms] назад, чьим бы голосом ни говорил: другой движок моделей не трогает. */
    fun spoken(ms: Long) = lock.withLock { urgentHeld > 0 || endedAt?.let { System.nanoTime() - it < ms * 1_000_000 } == true }

    /** Задача чтеца целиком: от начала до finally. */
    fun urgentBegin() = lock.withLock { urgentHeld++ }
    fun urgentEnd() = lock.withLock { if (urgentHeld > 0) urgentHeld--; endedAt = System.nanoTime(); free.signalAll() }

    fun <T> run(urgent: Boolean, block: () -> T): T {
        lock.withLock {
            if (urgent) {
                waitingUrgent++
                try { while (busy) free.await() } finally { waitingUrgent-- }
            } else {
                waitingNormal++
                try { while (busy || waitingUrgent > 0 || urgentHeld > 0) free.await() } finally { waitingNormal-- }
            }
            busy = true
        }
        try { return block() } finally { lock.withLock { busy = false; free.signalAll() } }
    }
}
