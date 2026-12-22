package ru.kost.ruvoice.reader

import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.children
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.uiLocale

/** Листы экрана книги: темп и таймер сна. */
object ReaderSheets {
    /** Темп. Плееру [set] уходит через 300 мс после последнего движения: на каждое он готовил бы речь заново. */
    fun tempo(ctx: Context, from: Float, set: (Float) -> Unit): Dialog {
        val d = sheet(ctx, R.layout.sheet_tempo)
        val slider = d.findViewById<Slider>(R.id.tempoSlider)!!
        val value = d.findViewById<TextView>(R.id.tempoValue)!!
        fun format(v: Float) = ReaderRules.tempo(v, ctx.uiLocale)
        slider.contentDescription = ctx.getString(R.string.reader_tempo)
        slider.setLabelFormatter { format(it) }
        slider.value = ReaderRules.snapTempo(from)
        value.text = "×${format(slider.value)}"
        value.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO   // то же говорит ползунок
        var sent = slider.value
        val apply = Runnable { if (slider.value != sent) { sent = slider.value; set(sent) } }
        slider.addOnChangeListener { _, v, _ -> value.text = "×${format(v)}"; slider.removeCallbacks(apply); slider.postDelayed(apply, 300) }
        fun step(id: Int, by: Float) = d.findViewById<View>(id)!!.setOnClickListener {
            slider.value = ReaderRules.snapTempo(slider.value + by)
            it.announceForAccessibility(format(slider.value))
        }
        step(R.id.slower, -0.05f); step(R.id.faster, 0.05f)
        // лист закрыли раньше, чем прошли 300 мс: выбранное не теряется
        d.setOnDismissListener { slider.removeCallbacks(apply); apply.run() }
        d.show()
        return d
    }

    /** Таймер сна: одно касание заводит и закрывает лист. [left] - остаток из LiveState, [set] - минуты, 0 или -1. */
    fun timer(ctx: Context, left: Long, prefs: PlayerPrefs, set: (Int) -> Unit, more: () -> Unit): Dialog {
        val d = sheet(ctx, R.layout.sheet_timer)
        val min = ReaderRules.minutes(left)
        d.findViewById<TextView>(R.id.timerTitle)!!.text = ctx.getString(when { left < 0 -> R.string.reader_timer_desc_chapter; min > 0 -> R.string.reader_timer_desc_left; else -> R.string.reader_timer }, min)
        val now = if (left < 0) -1 else if (left == 0L) 0 else prefs.timerMinutes
        fun choice(b: MaterialButton, minutes: Int) { b.isCheckable = true; b.isChecked = now == minutes; b.setOnClickListener { set(minutes); d.dismiss() } }
        for (b in d.findViewById<ViewGroup>(R.id.minutes)!!.children) (b as MaterialButton).let {
            val m = (it.tag as String).toInt()
            it.contentDescription = ctx.getString(R.string.reader_timer_min, m)
            choice(it, m)
        }
        choice(d.findViewById(R.id.toChapterEnd)!!, -1)
        d.findViewById<MaterialButton>(R.id.timerMore)!!.apply {
            text = ctx.getString(R.string.player_timer_more, 10)
            visibility = if (left > 0) View.VISIBLE else View.GONE
            setOnClickListener { more(); d.dismiss() }
        }
        d.findViewById<View>(R.id.timerOff)!!.apply { visibility = if (left != 0L) View.VISIBLE else View.GONE; setOnClickListener { set(0); d.dismiss() } }
        d.findViewById<MaterialSwitch>(R.id.everyStart)!!.apply { isChecked = prefs.timerEveryStart; setOnCheckedChangeListener { _, on -> prefs.timerEveryStart = on } }
        d.show()
        return d
    }

    /** Лист сразу раскрыт целиком: в альбомной ориентации наполовину открытый прятал бы кнопки. */
    private fun sheet(ctx: Context, layout: Int) = BottomSheetDialog(ctx).apply {
        setContentView(layout)
        behavior.skipCollapsed = true; behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }
}
