package ru.kost.ruvoice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast

/** Темп экранного чтеца: сколько просит он сам, множитель [Prefs.srRate] и предел [Prefs.srMaxRate]. Книг и плеера не касается.
 *
 * Проба ([start]) - новые множитель и предел на [TRY_MS]. Она только в памяти, а в настройках все это время лежат прежние: процесс
 * убили, срок вышел во сне телефона - фраза чтеца идет прежним темпом, возвращать на диске нечего. Отпечаток настроек проба не
 * меняет, а темп в ключе готовых фраз свой: звук пробы и прежний друг друга не подменяют. */
object SrSpeed {
    /** Самый быстрый темп движка: он же «без предела». */
    const val NO_LIMIT = SileroTtsService.SR_MAX_RATE
    const val TRY_MS = 15_000L

    /** Темп из последнего запроса чтеца, до нашего множителя; 0 - запросов не было. Только в памяти: экран настроек живет в том же процессе. */
    @Volatile var asked = 0f; private set
    /** [asked] стал другим или кончилась проба; ставит открытый экран настроек, зовется на любом потоке. */
    @Volatile var onChange: (() -> Unit)? = null

    class Trial(val rate: Float, val max: Float, private val until: Long) { fun on(now: Long) = now < until }
    @Volatile private var trying: Trial? = null
    /** Идущая проба. Срок смотрим здесь, а не ждем [end]: главный поток мог опоздать или спать. */
    fun trial(): Trial? = trying?.takeIf { it.on(SystemClock.elapsedRealtime()) }

    /** Предел - после умножения; он не может сделать речь медленнее самого медленного темпа движка. */
    fun mix(asked: Float, rate: Float, max: Float): Float = (asked * rate).coerceAtMost(max).coerceIn(0.5f, SileroTtsService.SR_MAX_RATE)

    /** Темп фразы чтеца, который просит [asked]. */
    fun of(prefs: Prefs, asked: Float): Float {
        if (asked != this.asked) { this.asked = asked; onChange?.invoke() }
        val t = trial()
        return mix(asked, t?.rate ?: prefs.srRate, t?.max ?: prefs.srMaxRate)
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var end: Runnable? = null

    /** Начать пробу или продлить идущую с новыми числами. Кончится сама - чтец прочтет [back] уже прежним темпом. Всплывающей строкой:
     * экрана, с которого начали пробу, к ее концу может не быть. */
    fun start(c: Context, rate: Float, max: Float, back: String) {
        stop()
        val app = c.applicationContext
        trying = Trial(rate, max, SystemClock.elapsedRealtime() + TRY_MS)
        end = Runnable { stop(); Toast.makeText(app, back, Toast.LENGTH_LONG).show(); onChange?.invoke() }.also { main.postDelayed(it, TRY_MS) }
    }

    /** Конец пробы без слов: темп оставили или включили другой профиль. */
    fun stop() { trying = null; end?.let { main.removeCallbacks(it) }; end = null }
}
