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

/** Акселерометр, SENSOR_DELAY_NORMAL. window = true: режим 1 (MotionDetector.Window), иначе режим 0 (одно
 * событие выше порога, как AlReaderX). Слушатель сам не решает, когда слушать: хозяин (PlayerService) в режиме 0
 * зовет start() на все время чтения, в режиме 1 только после SleepTimer.Listener.onWarning (датчик не должен
 * сбрасывать таймер поворотом во сне до предупреждения), и stop() при остановке/сбросе. Нет датчика: start() ничего не делает. onMagnitude получает
 * max |изменение оси| каждого события (для калибровки). */
class MotionListener(
    ctx: Context, private val threshold: Float, private val onMotion: () -> Unit,
    private val onMagnitude: ((Float) -> Unit)? = null, window: Boolean = false,
) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var prev: FloatArray? = null
    private val win = if (window) MotionDetector.Window(threshold) else null

    fun start() {
        if (sm == null || sensor == null) return
        prev = null; win?.clear()
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() { sm?.unregisterListener(this); prev = null }

    /** То же, что onSensorChanged; тесты подают значения сюда. */
    fun feed(values: FloatArray, nowMs: Long = SystemClock.elapsedRealtime()) {
        val p = prev
        prev = values.copyOf()
        if (p == null) return
        val m = MotionDetector.magnitude(p, values)
        onMagnitude?.invoke(m)
        if (if (win != null) win.add(nowMs, m) else m > threshold) onMotion()
    }

    override fun onSensorChanged(event: SensorEvent) = feed(event.values)
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
