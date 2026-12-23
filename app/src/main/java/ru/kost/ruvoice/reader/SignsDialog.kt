package ru.kost.ruvoice.reader

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.asButton
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.text.Signs

/** "Числа и знаки": как эта книга читает "10:10", математику и ходы партий, у каждой строки пример. [own] - выбор книги, [chess] - она
 * шахматная; [set] записывает новый выбор сразу, [all] открывает то же для всех книг, [shown] - окно показано. */
class SignsDialog(private val ctx: Context, private var own: Signs, private val chess: Boolean, private val set: (Signs) -> Unit, all: () -> Unit, private val shown: (Dialog) -> Unit) {
    /** Что действует без выбора книги. */
    private val common = common(ctx, chess)
    private val syncs = ArrayList<() -> Unit>()
    private val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; (16 * resources.displayMetrics.density).toInt().let { setPadding(it, it / 2, it, 0) } }

    init {
        row(R.string.signs_pairs, PAIRS, { it.pair }) { s, i -> s.copy(pair = i) }
        row(R.string.signs_math, MATH, { it.math }) { s, i -> s.copy(math = i) }
        row(R.string.signs_chess, CHESS, { it.chess }) { s, i -> s.copy(chess = i) }
        syncs.forEach { it() }
        MaterialAlertDialogBuilder(ctx).setTitle(R.string.signs_title).setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton(R.string.close, null).setNeutralButton(R.string.signs_all) { _, _ -> all() }.show().also(shown)
    }

    private fun row(title: Int, kinds: List<Pair<Int, Int>>, get: (Signs) -> Int, put: (Signs, Int) -> Signs) {
        fun name(i: Int) = if (i > 0) ctx.getString(kinds[i - 1].first) else ctx.getString(R.string.signs_common, ctx.getString(kinds[get(common) - 1].first).replaceFirstChar { it.lowercase() })
        fun example(i: Int) = ctx.getString(kinds[(if (i > 0) i else get(common)) - 1].second)
        val v = LayoutInflater.from(ctx).inflate(R.layout.item_picker, box, false); box.addView(v)
        v.tag = title
        v.findViewById<TextView>(R.id.title).setText(title)
        val value = v.findViewById<TextView>(R.id.hint)
        val about = TextView(ctx, null, 0, R.style.SectionHint).also { (value.parent as ViewGroup).addView(it) }
        syncs += { value.text = name(get(own)); about.text = example(get(own)) }
        v.asButton(); v.clickLabel(ctx.getString(R.string.ps_change))
        v.setOnClickListener {
            MaterialAlertDialogBuilder(ctx).setTitle(title)
                .setSingleChoiceItems((0..kinds.size).map { i -> if (i == 0) name(0) else name(i) + "\n" + example(i) }.toTypedArray(), get(own)) { d, i ->
                    d.dismiss()
                    if (i != get(own)) { own = put(own, i); syncs.forEach { it() }; set(own) }
                }.setNegativeButton(R.string.cancel, null).show().also(shown)
        }
    }

    companion object {
        /** Название и пример каждого варианта по номерам [Signs], с единицы. */
        val PAIRS = listOf(R.string.signs_sense to R.string.signs_sense_eg, R.string.signs_time to R.string.signs_time_eg, R.string.signs_score to R.string.signs_score_eg, R.string.signs_ratio to R.string.signs_ratio_eg)
        val MATH = listOf(R.string.signs_sense to R.string.signs_math_eg, R.string.signs_math_always to R.string.signs_math_always_eg, R.string.signs_math_off to R.string.signs_math_off_eg)
        val CHESS = listOf(R.string.signs_chess_on to R.string.signs_chess_on_eg, R.string.signs_chess_off to R.string.signs_chess_off_eg)

        fun common(ctx: Context, chess: Boolean) = PlayerPrefs(ctx).signs.or(Signs(chess = if (chess) Signs.CHESS_ON else 0)).or(Signs.of(Prefs(ctx).rules()))
    }
}
