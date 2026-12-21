package ru.kost.ruvoice.player

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

/** Частота акселерометра на NORMAL и GAME (окно режима 1 ждет >= 4 событий за 500 мс). */
class MotionRateDeviceTest {
    @Test fun rates() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        for ((name, d) in listOf("NORMAL" to SensorManager.SENSOR_DELAY_NORMAL, "GAME" to SensorManager.SENSOR_DELAY_GAME)) {
            val ts = ArrayList<Long>()
            val l = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) { synchronized(ts) { ts.add(e.timestamp / 1_000_000) } }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            sm.registerListener(l, s, d)
            try { Thread.sleep(5000) } finally { sm.unregisterListener(l) }
            val t = synchronized(ts) { ts.toList() }
            val minIn500 = t.indices.filter { it + 1 < t.size }.minOfOrNull { i -> t.count { it >= t[i] && it < t[i] + 500 } } ?: 0
            Log.i("MotionRate", "$name: ${t.size} events in 5 s = ${t.size / 5.0}/s, minDelayUs=${s?.minDelay}, max events/500ms window start..: min=$minIn500")
            println("MotionRate $name: ${t.size / 5.0}/s minDelayUs=${s?.minDelay}")
        }
    }
}
