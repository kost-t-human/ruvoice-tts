package ru.kost.ruvoice.reader

import android.content.Intent
import android.view.View
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker

/** Строка "почему не читается" (res/layout/trouble). Без голоса показывается сразу, не дожидаясь запуска: вместо тишины -
 * что поставить. Интернета у приложения нет, поэтому кнопка ведет в "Паки голосов": там ссылка и установка из файла. */
class TroubleRow(private val row: View) {
    private val text: TextView = row.findViewById(R.id.troubleText)
    private val fix: MaterialButton = row.findViewById(R.id.troubleFix)

    private var voiceless = false
    /** Чтец на строке или на ее кнопке: убрать ее сейчас - выбить его с места. */
    val focused get() = text.isAccessibilityFocused || fix.isAccessibilityFocused

    /** Поставлен ли голос: файлы, поэтому не на каждое состояние плеера, а при показе экрана. */
    fun check() { voiceless = Speaker.names(SileroModels.speakers(row.context), Packs.installed(row.context.filesDir)).isEmpty() }

    val visible get() = row.visibility == View.VISIBLE

    /** Про голос прочли и листают дальше: строка вернется вместе с экраном. */
    fun hush() { voiceless = false }

    /** [problem] - что случилось или null, кнопка [label] делает [run]. [again]: просили читать, а причина та же, что уже
     * на экране, - сказать ее чтецу еще раз. */
    fun show(problem: String?, label: Int = R.string.reader_retry, again: Boolean = false, run: () -> Unit = {}) {
        val ctx = row.context
        val say = if (voiceless) ctx.getString(R.string.reader_no_voice) else problem
        // сначала показать, потом сменить слова: живая область молчит, пока ее не видно
        row.visibility = if (say == null) View.GONE else View.VISIBLE
        if (text.text.toString() != say.orEmpty()) text.text = say else if (again && say != null) text.announceForAccessibility(say)
        fix.setText(if (voiceless) R.string.reader_get_voice else label)
        fix.setOnClickListener {
            if (voiceless) ctx.startActivity(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SHOW_PACKS, true)) else run()
        }
    }
}
