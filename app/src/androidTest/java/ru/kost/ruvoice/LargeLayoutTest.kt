package ru.kost.ruvoice

import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Разметки при самом крупном шрифте и масштабе (200 %, 320 dp): ни многоточий, ни слов, разорванных посередине. Окна не
 * нужно, поэтому видно только то, что стоит в самой разметке; остальное - в [LargeTextTest]. */
@RunWith(AndroidJUnit4::class)
class LargeLayoutTest {
    private val ins = InstrumentationRegistry.getInstrumentation()

    @Test fun russian() = check("ru")
    @Test fun english() = check("en")

    private fun check(lang: String) {
        val app = ins.targetContext
        val big = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = 2f; screenWidthDp = 320; setLocale(Locale(lang)) })
        val ctx = ContextThemeWrapper(big, R.style.Theme_RuVoice); val dp = ctx.resources.displayMetrics.density
        val all = R.layout::class.java.fields.filter { f -> KINDS.any(f.name::startsWith) }.map { it.name to it.getInt(null) }
        val bad = ArrayList<String>()
        val roots = ArrayList<Pair<String, View>>()
        fun lay(v: View) { v.measure(MeasureSpec.makeMeasureSpec((320 * dp).toInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((2000 * dp).toInt(), MeasureSpec.AT_MOST)); v.layout(0, 0, v.measuredWidth, v.measuredHeight) }
        ins.runOnMainSync { for ((name, id) in all) runCatching { FrameLayout(ctx).also { LayoutInflater.from(ctx).inflate(id, it, true); lay(it) } }.onSuccess { roots += name to it }.onFailure { bad += "$name: $it" } }
        fun again(v: View) { v.forceLayout(); if (v is ViewGroup) for (i in 0 until v.childCount) again(v.getChildAt(i)) }
        ins.runOnMainSync { for ((name, r) in roots) {
            for (id in ROWS) (r.findViewById<View>(id)?.parent as? LinearLayout)?.stackIfTight()   // так их складывают сами экраны
            r.findViewById<LinearLayout>(R.id.fields)?.run { orientation = LinearLayout.VERTICAL; for (i in 0 until childCount) getChildAt(i).layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT }   // GoDialog при таком шрифте
            repeat(3) { again(r); lay(r) }
            walk(r) { bad += "$name: $it" }
        } }
        for (b in bad) Log.i("LargeLayoutTest", b)
        assertEquals("", bad.joinToString("\n"))
    }

    private fun walk(v: View, bad: (String) -> Unit) {
        if (v.visibility != View.VISIBLE || v is Toolbar) return   // заголовок ужимает wholeTitle, нужна ширина окна
        val id = runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault("?")
        if (v is TextInputLayout) v.editText?.let { e ->
            val room = e.width - e.totalPaddingLeft - e.totalPaddingRight
            if (v.isHintEnabled) { val hint = v.hint?.toString().orEmpty(); val need = e.paint.measureText(hint) * if (e.text.isEmpty()) 1f else 0.75f
            if (need > room) bad("подпись «$hint»: ${need.toInt()} из $room") }
            else { val node = e.createAccessibilityNodeInfo(); if (e.hint.isNullOrEmpty() || v.hint?.toString() !in listOf("${node.hintText}", "${node.text}")) bad("чтецу поле не названо: «${v.hint}», «${node.hintText}», «${node.text}»") }   // у пустого списка подпись стоит текстом
        }
        if (v is TextView && v !is EditText && v.text.isNotEmpty()) v.layout?.let { l ->
            if ((0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } || l.getLineEnd(l.lineCount - 1) < v.text.length) bad("$id «${v.text}»: многоточие")
            val word = v.text.split(' ', '\n').filter { "://" !in it }.flatMap { it.split('-') }.maxByOrNull { l.paint.measureText(it) }!!
            if (l.paint.measureText(word) > l.width + 1) bad("$id «${v.text}»: «$word» ${l.paint.measureText(word).toInt()} из ${l.width}")
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), bad)
    }

    private companion object {
        val ROWS = listOf(R.id.listenModel, R.id.modeStress, R.id.preview, R.id.stressToggle, R.id.regex, R.id.open, R.id.showHidden)
        val KINDS = listOf("fragment_", "dialog_", "item_", "sheet_", "activity_", "library", "shelf", "preview_box", "now_reading", "trouble")
    }
}
