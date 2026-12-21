package ru.kost.ruvoice.player

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs

object MotionDetector {
    /** Любая ось изменилась больше порога. */
    fun isMotion(prev: FloatArray, cur: FloatArray, threshold: Float) = magnitude(prev, cur) > threshold

    fun magnitude(prev: FloatArray, cur: FloatArray): Float {
        var m = 0f
        for (i in 0 until minOf(prev.size, cur.size, 3)) m = maxOf(m, abs(cur[i] - prev[i]))
        return m
    }

    /** Режим 1 (как в Voice): за windowMs не меньше minEvents событий, и не меньше ratio из них выше порога.
     * Одиночный рывок не считается. После срабатывания окно очищается. */
    class Window(
        private val threshold: Float, private val windowMs: Long = 500,
        private val minEvents: Int = 4, private val ratio: Float = 0.6f,
    ) {
        private val times = ArrayDeque<Long>()
        private val highs = ArrayDeque<Boolean>()

        fun add(nowMs: Long, magnitude: Float): Boolean {
            times.addLast(nowMs); highs.addLast(magnitude > threshold)
            while (times.isNotEmpty() && nowMs - times.first() > windowMs) { times.removeFirst(); highs.removeFirst() }
            if (times.size < minEvents || highs.count { it } < ratio * times.size) return false
            times.clear(); highs.clear()
            return true
        }

        fun clear() { times.clear(); highs.clear() }
    }
}

/** Логика без Android: события датчика -> сработало или нет. После срабатывания cooldownMs событий не берется
 * (вибрация подтверждения сама дает всплески акселерометра и иначе сбрасывала бы таймер по кругу). */
class MotionCore(
    private val threshold: Float, window: Boolean, private val cooldownMs: Long = 1500,
    private val onMagnitude: ((Float) -> Unit)? = null,
) {
    private val win = if (window) MotionDetector.Window(threshold) else null
    private var prev: FloatArray? = null
    private var mutedUntil = Long.MIN_VALUE

    fun reset() { prev = null; win?.clear(); mutedUntil = Long.MIN_VALUE }

    fun feed(values: FloatArray, nowMs: Long): Boolean {
        val p = prev
        prev = values.copyOf()
        if (p == null) return false
        val m = MotionDetector.magnitude(p, values)
        onMagnitude?.invoke(m)
        if (nowMs < mutedUntil) return false
        if (!(if (win != null) win.add(nowMs, m) else m > threshold)) return false
        mutedUntil = nowMs + cooldownMs
        win?.clear()
        return true
    }
}

/** Акселерометр. window = true: режим 1 (MotionDetector.Window, SENSOR_DELAY_GAME: на NORMAL ~5 Гц окно
 * 500 мс не набирает 4 события), иначе режим 0 (одно событие выше порога, как AlReaderX, NORMAL).
 * Слушатель сам не решает, когда слушать: хозяин (PlayerService) в режиме 0 зовет start() на все время чтения,
 * в режиме 1 только после SleepTimer.Listener.onWarning (датчик не должен сбрасывать таймер поворотом во сне
 * до предупреждения), и stop() при остановке/сбросе. После срабатывания 1,5 с события игнорируются.
 * Нет датчика: start() ничего не делает. onMagnitude получает max |изменение оси| каждого события (калибровка). */
class MotionListener(
    ctx: Context, threshold: Float, private val onMotion: () -> Unit,
    onMagnitude: ((Float) -> Unit)? = null, private val window: Boolean = false,
) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val core = MotionCore(threshold, window, onMagnitude = onMagnitude)

    fun start() {
        if (sm == null || sensor == null) return
        core.reset()
        sm.registerListener(this, sensor,
            if (window) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() { sm?.unregisterListener(this); core.reset() }

    /** То же, что onSensorChanged; тесты подают значения сюда. */
    fun feed(values: FloatArray, nowMs: Long = SystemClock.elapsedRealtime()) {
        if (core.feed(values, nowMs)) onMotion()
    }

    /** Время из event.timestamp (нс, elapsedRealtimeNanos): при пачечной доставке события приходят разом. */
    override fun onSensorChanged(event: SensorEvent) = feed(event.values, event.timestamp / 1_000_000)
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
