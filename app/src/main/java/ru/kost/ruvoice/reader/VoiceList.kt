package ru.kost.ruvoice.reader

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ArrayAdapter
import android.widget.Checkable
import android.widget.CheckedTextView
import android.widget.LinearLayout
import android.widget.ListView
import com.google.android.material.button.MaterialButton
import ru.kost.ruvoice.R

/** Строка голоса: касание выбирает, кнопка справа дает послушать. Не помещается целым словом - кнопка под названием. */
class VoiceRow(ctx: Context, attrs: AttributeSet?) : LinearLayout(ctx, attrs), Checkable {
    private val name get() = getChildAt(0) as CheckedTextView
    override fun isChecked() = name.isChecked
    override fun setChecked(on: Boolean) { name.isChecked = on }
    override fun toggle() { name.toggle() }
    override fun onFinishInflate() { super.onFinishInflate(); name.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** Для чтеца вся строка - один пункт с отметкой, как без кнопки. */
    override fun onInitializeAccessibilityNodeInfo(i: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(i)
        i.className = CheckedTextView::class.java.name; i.text = name.text; i.isCheckable = true; i.isChecked = isChecked
    }

    override fun onMeasure(w: Int, h: Int) {
        val n = name; val b = getChildAt(1).layoutParams as LayoutParams; val lp = n.layoutParams as LayoutParams
        val word = n.text.split(' ').maxOf { n.paint.measureText(it) }
        val under = word + n.compoundPaddingLeft + n.compoundPaddingRight + b.width + b.marginEnd > MeasureSpec.getSize(w)
        orientation = if (under) VERTICAL else HORIZONTAL
        lp.width = if (under) LayoutParams.MATCH_PARENT else 0; lp.weight = if (under) 0f else 1f
        b.gravity = if (under) Gravity.END else Gravity.CENTER_VERTICAL
        super.onMeasure(w, h)
    }
}

/** Голоса с кнопкой "Прослушать" у каждого; [names] - подписи, их можно менять на месте. [listen] - нажали кнопку строки. */
class VoiceList(ctx: Context, private val names: Array<String>, private val listen: (Int) -> Unit) : ArrayAdapter<String>(ctx, R.layout.item_voice, android.R.id.text1, names) {
    /** Номер строки, которая звучит; -1 - тихо. */
    var sounding = -1; private set

    override fun getView(at: Int, old: View?, parent: ViewGroup): View = super.getView(at, old, parent).also { row ->
        row.findViewById<View>(R.id.listen).setOnClickListener { listen(at) }
        show(row, at)
    }
    private fun show(row: View, at: Int) = row.findViewById<MaterialButton>(R.id.listen).run {
        val on = at == sounding
        setIconResource(if (on) R.drawable.ic_stop else R.drawable.ic_play)
        contentDescription = context.getString(if (on) R.string.voice_hush else R.string.voice_try, names[at])
    }
    /** Звучит строка [at]. Строки [list] прежние: фокус чтеца на месте. */
    fun sound(list: ListView, at: Int) {
        sounding = at
        for (i in 0 until list.childCount) show(list.getChildAt(i), list.firstVisiblePosition + i)
    }
}
