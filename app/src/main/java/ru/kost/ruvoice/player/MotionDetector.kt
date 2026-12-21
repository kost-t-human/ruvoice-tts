package ru.kost.ruvoice.player

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

object MotionDetector {
    /** Любая ось изменилась больше порога. */
    fun isMotion(prev: FloatArray, cur: FloatArray, threshold: Float) = magnitude(prev, cur) > threshold

    fun magnitude(prev: FloatArray, cur: FloatArray): Float {
        var m = 0f
        for (i in 0 until minOf(prev.size, cur.size, 3)) m = maxOf(m, abs(cur[i] - prev[i]))
        return m
    }
}

/** Акселерометр, SENSOR_DELAY_NORMAL. Нет датчика: start() ничего не делает. onMagnitude получает
 * max |изменение оси| каждого события (для калибровки). */
class MotionListener(
    ctx: Context, private val threshold: Float, private val onMotion: () -> Unit,
    private val onMagnitude: ((Float) -> Unit)? = null,
) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var prev: FloatArray? = null

    fun start() {
        if (sm == null || sensor == null) return
        prev = null
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() { sm?.unregisterListener(this); prev = null }

    /** То же, что onSensorChanged; тесты подают значения сюда. */
    fun feed(values: FloatArray) {
        val p = prev
        prev = values.copyOf()
        if (p == null) return
        val m = MotionDetector.magnitude(p, values)
        onMagnitude?.invoke(m)
        if (m > threshold) onMotion()
    }

    override fun onSensorChanged(event: SensorEvent) = feed(event.values)
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
