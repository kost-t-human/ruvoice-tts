package ru.kost.ruvoice.reader

import android.app.Activity
import android.media.MediaRouter
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService

/** "Подобрать на слух": какой тишины перед первым звуком хватает нынешним наушникам. Каждый срок - одно случайное число после
 * одинаковой тишины, за которую выход успевает уснуть; само число видно только после ответа, иначе его легко додумать. В конце
 * предложение [sample] с самым коротким сроком, при котором число целое. [keep] - "Оставить", без него ничего не пишется. */
class LeadTrial(private val ctx: Activity, private val sample: () -> BookDoc, private val keep: (Int) -> Unit, closed: () -> Unit) {
    private enum class Step { WAIT, SOUND, ASK, BROKEN, DONE }

    private val terms = PlayerRules.LEAD_INS.filter { it >= 0 }.shuffled()
    private val numbers = PlayerRules.LEAD_NUMBERS.shuffled()
    private val heard = HashMap<Int, Boolean>()
    private var step = Step.WAIT
    /** Номер срока в [terms] и номер числа в [numbers]: повтор срока - уже с другим числом. */
    private var i = 0
    private var n = 0
    /** Срок и число нынешнего вопроса, null - сейчас не спрашивают. */
    @VisibleForTesting internal val asked get() = if (step == Step.ASK) terms[i] to number() else null
    /** Подошедший срок, когда проверены все. */
    private var best: Int? = null
    private var output = ""
    private val say = TextView(ctx, null, 0, R.style.SectionHint).apply { ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE) }
    private val whole = button(R.string.lead_whole) { answer(true) }
    private val eaten = button(R.string.lead_eaten) { answer(false) }
    private val again = button(R.string.lead_again) { if (i == terms.size && best == null) { start(); next() } else { n++; next() } }
    val trial = SoundTrial(ctx, PlayerService::giveWay, PlayerService::goOn) { over() }
    val dialog: AlertDialog

    init {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val side = (24 * resources.displayMetrics.density).toInt(); setPadding(side, side / 3, side, 0)
            for (v in listOf(say, whole, eaten, again)) addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.ps_lead_try).setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton(R.string.lead_keep) { _, _ -> best?.let(keep) }.setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { trial.close(); closed(); trial.goOn() }.show()
        dialog.window!!.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)   // проба идет минуту без касаний
        trial.reader(SoundTrial.one("${numbers[0]}", "ru")).preload()
        start(); next()
    }

    private fun button(text: Int, run: () -> Unit) = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        setText(text); minimumHeight = (48 * resources.displayMetrics.density).toInt(); setOnClickListener { run() }
    }

    /** Имя выхода, каким его знает система: "Телефон", наушники по имени. */
    private fun output() = ctx.getSystemService(MediaRouter::class.java).getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO).getName(ctx).toString()
    private fun start() { heard.clear(); i = 0; n++; best = null; output = output() }

    private fun show(to: Step, vararg lines: String?) {
        step = to
        say.text = lines.filterNotNull().joinToString("\n")
        whole.isEnabled = to == Step.ASK; eaten.isEnabled = to == Step.ASK
        again.isEnabled = to != Step.WAIT && to != Step.SOUND
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = best != null
    }

    private fun answer(whole: Boolean) {
        heard[terms[i]] = whole
        i++; next(ctx.getString(R.string.lead_was, number())); n++
    }
    private fun number() = PlayerRules.LEAD_NUMBERS.let { numbers[n % it.size] }

    /** Следующее число, а после последнего - итог. [was] - чем начать: ответ на прошлое. */
    private fun next(was: String? = null) {
        val moved = output() != output
        if (moved) start()   // половина ответов о других наушниках
        val head = if (moved) ctx.getString(R.string.lead_moved) else was
        val where = ctx.getString(R.string.lead_output, output)
        if (i < terms.size) { show(Step.WAIT, head, where, ctx.getString(R.string.lead_step, i + 1, terms.size)); sound(terms[i]) { SoundTrial.one("${number()}", "ru") }; return }
        val ms = PlayerRules.leadPick(heard); best = ms
        if (ms == null) { show(Step.DONE, head, ctx.getString(R.string.lead_none)); return }
        show(Step.WAIT, head, if (ms == 0) ctx.getString(R.string.lead_best_zero) else ctx.getString(R.string.lead_best, ms), ctx.getString(R.string.lead_sample))
        sound(ms, sample)
    }

    private fun sound(ms: Int, book: () -> BookDoc) {
        if (!trial.take()) { show(Step.BROKEN, ctx.getString(R.string.reader_trouble_focus)); return }
        trial.quiet(QUIET_MS, 5 * QUIET_MS) { asleep ->
            if (!asleep) { trial.free(); show(Step.BROKEN, ctx.getString(R.string.lead_noise)); return@quiet }
            step = Step.SOUND
            trial.play(trial.reader(book(), leadIn = ms) { show(Step.BROKEN, ctx.getString(R.string.reader_trouble_failed)) })
        }
    }

    /** Звук кончился сам или его оборвали: звонок, ушли с экрана. */
    private fun over() {
        if (!dialog.isShowing) return
        if (step == Step.WAIT) show(Step.BROKEN, ctx.getString(R.string.lead_cut))
        else if (step == Step.SOUND) { if (best == null) show(Step.ASK, ctx.getString(R.string.lead_ask)) else show(Step.DONE, say.text.toString()) }
    }

    companion object {
        /** Система усыпляет выход через три секунды тишины, Bluetooth еще чуть позже. */
        @VisibleForTesting internal var QUIET_MS = 6000L
    }
}
