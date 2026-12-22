package ru.kost.ruvoice.reader

import android.content.Context
import android.text.InputType
import android.text.method.DigitsKeyListener
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.Skipped
import ru.kost.ruvoice.submits

/** "Перейти": ползунок, процент и страница показывают одно и то же место, прыжок - только кнопкой. Открыто на странице [here];
 * [where] - "Где я", [skipped] - непрочитанное из-за ошибок, [name] - глава и страница места, [go] - перейти к месту. */
class GoDialog(private val ctx: Context, private val length: Int, private val pages: BookPages, here: Page, where: String?, skipped: Skipped?,
               private val name: (Int) -> String, private val go: (Int) -> Unit) {
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_go, null)
    private val slider: Slider = view.findViewById(R.id.slider)
    private val percentBox: TextInputLayout = view.findViewById(R.id.goPercentBox)
    private val percent: TextInputEditText = view.findViewById(R.id.goPercent)
    private val pageBox: TextInputLayout = view.findViewById(R.id.goPageBox)
    private val page: TextInputEditText = view.findViewById(R.id.goPage)
    /** Выбранное место; null - ничего не трогали. Страница считается при переходе: верстка за это время могла уточнить ее. */
    private var to: (() -> Int)? = null
    /** Поле, где набрано не то, и что в него можно. */
    private var wrong: Pair<TextInputLayout, String>? = null
    /** Поля меняем мы, а не человек. */
    private var filling = false
    val dialog: AlertDialog

    init {
        view.findViewById<TextView>(R.id.where).text = where
        view.findViewById<View>(R.id.showFirst).run { visibility = if (skipped == null) View.GONE else View.VISIBLE; setOnClickListener { go(skipped!!.first); dialog.dismiss() } }
        if (ctx.resources.configuration.run { fontScale > 1.3f || screenWidthDp < 340 }) {
            view.findViewById<LinearLayout>(R.id.fields).orientation = LinearLayout.VERTICAL
            for (b in listOf(percentBox, pageBox)) b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // точка и запятая: какую из них рисует клавиатура, зависит от нее
        percent.keyListener = DigitsKeyListener.getInstance("0123456789.,")
        percent.setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        slider.setLabelFormatter { ctx.getString(R.string.books_percent, it.toInt()) }
        val n = pages.number(here)?.first
        if (n == null) pageBox.visibility = View.GONE   // сколько страниц в книге, пока не ясно
        show(null, here.startOffset, ReaderRules.percent(here.endOffset, length), n)

        slider.addOnChangeListener { _, v, _ -> if (!filling) toPercent(slider, v.toDouble()) }
        percent.doAfterTextChanged { typed(percentBox, 100, 0) { t -> ReaderRules.percentTyped(t)?.let { toPercent(percent, it) } } }
        page.doAfterTextChanged { val all = pages.number(0)?.second ?: 1; typed(pageBox, all, 1) { t -> t.toIntOrNull()?.takeIf { it in 1..all }?.let { toPage(it, all) } } }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.reader_go).setView(view)
            .setPositiveButton(R.string.reader_go, null).setNegativeButton(R.string.cancel, null).create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        dialog.show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        dialog.keepButtons()
        ok.setOnClickListener {
            wrong?.let { (box, range) -> box.error = range; box.editText!!.requestFocus(); return@setOnClickListener }
            to?.let { go(it()) }
            dialog.dismiss()
        }
        percent.submits { ok }; page.submits { ok }
    }

    /** Набрали в поле [box]; [take] - взять, null - не годится. Пустое поле - еще не ошибка: сейчас наберут другое. */
    private fun typed(box: TextInputLayout, last: Int, first: Int, take: (String) -> Unit?) {
        if (filling) return
        val t = box.editText!!.text.toString().trim()
        if (take(t) != null) return
        wrong = box to ctx.getString(R.string.reader_range, first, last)
        box.error = if (t.isEmpty()) null else wrong!!.second
    }

    private fun toPercent(from: View, p: Double) {
        val at = ReaderRules.offsetAt(p, length)
        // не к началу предложения, в котором это место: оно бывает на прошлой странице, и шапка показала бы меньше, чем просили
        to = { PlayerService.sentenceFrom(at) }
        show(from, at, p.toInt(), pages.number(at)?.first)
    }

    private fun toPage(n: Int, all: Int) {
        val at = pages.offsetOf(n)
        to = { val start = pages.offsetOf(n); PlayerService.sentenceFrom(start).takeIf { n >= all || it < pages.offsetOf(n + 1) } ?: start }
        show(page, at, if (n >= all) 100 else ReaderRules.percent(pages.offsetOf(n + 1), length), n)
    }

    private fun show(from: View?, at: Int, p: Int, n: Int?) {
        filling = true
        if (from !== slider) slider.value = p.toFloat()
        if (from !== percent) percent.setText("$p")
        if (from !== page) page.setText(n?.toString())
        filling = false
        wrong = null; percentBox.error = null; pageBox.error = null
        view.findViewById<TextView>(R.id.place).text = name(at)
    }
}

/** Кнопки друг под другом (крупный шрифт): окно оставляет место только под верхнюю, а тесниться должно содержимое. */
internal fun AlertDialog.keepButtons() = getButton(AlertDialog.BUTTON_POSITIVE).let { ok ->
    ok.post { (ok.parent as? LinearLayout)?.takeIf { it.orientation == LinearLayout.VERTICAL }?.let { (it.parent as View).minimumHeight = it.height } }
}
