package ru.kost.ruvoice.reader

import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R

/** Шапка книги при любой ширине укладывается за несколько проходов: кнопка на краю то влезала, то нет, и экран верстался без конца. */
@RunWith(AndroidJUnit4::class)
class HeadBarTest {
    @Test fun settles() {
        val ins = InstrumentationRegistry.getInstrumentation(); val app = ins.targetContext
        val own = object : ContextWrapper(app) { override fun getSharedPreferences(n: String, m: Int) = app.getSharedPreferences("test_head", m) }
        val prefs = ReadingPrefs(own).apply { headButtons = BookAct.entries.toList() }
        val bad = ArrayList<String>()
        try { for (font in listOf(1f, 2f)) for (head in listOf(HeadPart.entries.toList(), emptyList())) {
            prefs.head = head
            val ctx: Context = ContextThemeWrapper(app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = font }), R.style.Theme_RuVoice)
            val dp = ctx.resources.displayMetrics.density
            ins.runOnMainSync { for (sw in 320..900 step 4) for (seconds in listOf(true, false)) {
                val row = LayoutInflater.from(ctx).inflate(R.layout.reader_header, FrameLayout(ctx), false) as ViewGroup
                val bar = HeadBar(row, prefs).apply { style(ColorStateList.valueOf(Color.BLACK)) }
                bar.show(if (head.isEmpty()) emptyList() else listOf("43 %", "526 / 1222", "глава: 12 мин")); bar.image(true)
                fun time() = bar.time(20 * 60_000L, seconds, "≈1222 / 1222")
                time()
                var was = -1; var n = 0
                // как экран: новая ширина номера - подогнать, сосчитать таймер, подогнать (ReaderActivity)
                while (n++ < 20) {
                    row.measure(MeasureSpec.makeMeasureSpec((sw * dp).toInt(), MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED); row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                    if (bar.number.width == was) break
                    was = bar.number.width; bar.fit(); time(); bar.fit()
                }
                if (n > 8) bad += "шрифт $font, частей ${head.size}, ширина $sw, секунды $seconds: проходов $n"
            } }
        } } finally { app.deleteSharedPreferences("test_head") }
        assertEquals("", bad.take(20).joinToString("\n"))
    }
}
