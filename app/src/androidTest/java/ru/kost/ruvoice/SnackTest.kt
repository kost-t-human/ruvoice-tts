package ru.kost.ruvoice

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.WeakReference

/** Плашка, которая ждет, пока уедет прежняя, переживает сборку мусора: сам Material держит ее слабой ссылкой. */
@RunWith(AndroidJUnit4::class)
class SnackTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private lateinit var a: AboutActivity
    private val root: View get() = a.findViewById(android.R.id.content)
    private fun screen(test: () -> Unit) = ActivityScenario.launch(AboutActivity::class.java).use { sc -> sc.onActivity { a = it }; test() }
    private fun main(f: () -> Unit) { var r: Result<Unit>? = null; ins.runOnMainSync { r = runCatching(f) }; r!!.getOrThrow() }
    private fun shown(): String? { var t: String? = null; main { t = a.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.takeIf { it.isShown }?.text?.toString() }; return t }
    private fun waitShown(text: String) {
        val t = SystemClock.elapsedRealtime()
        while (shown() != text) { if (SystemClock.elapsedRealtime() - t > 5000) fail("нет плашки \"$text\", на экране: ${shown()}"); Thread.sleep(20) }
    }
    /** [show], а следом в очереди сборка мусора. Прежняя плашка в это время только начала уезжать. Раньше собирать без толку: новую еще
     * держит в очереди ответ о шрифте ее надписи. */
    private fun showThenGc(show: () -> Unit) {
        var probe: WeakReference<ByteArray>? = null
        main { probe = WeakReference(ByteArray(1000)); show(); Handler(Looper.getMainLooper()).post { repeat(3) { Runtime.getRuntime().gc() } } }
        main {}; assertNull("мусор не собран", probe!!.get())
    }

    @Test fun nextSurvivesGcAndUndoWorks() = screen {
        var undone = 0
        main { snack(root, "Первая") }; waitShown("Первая")
        showThenGc { snack(root, "Вторая"); snack(root, "Третья", 6000) { setAction("Отменить") { undone++ } } }
        waitShown("Третья")
        main { a.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick() }
        assertEquals(1, undone)
    }

    /** То же настоящими плашками приложения: системных экранов на телефоне будто нет. */
    @Test fun appMessagesSurviveGc() = screen {
        val none = object : ContextWrapper(a) { override fun startActivity(i: Intent?) = throw ActivityNotFoundException() }
        main { none.openSysTtsSettings(root) }; waitShown(a.getString(R.string.sys_settings_missing))
        showThenGc { none.openSysSoundSettings(root) }; waitShown(a.getString(R.string.sound_settings_missing))
    }
}
