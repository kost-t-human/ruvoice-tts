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

    /** Поставлен ли голос: файлы, поэтому не на каждое состояние плеера, а при показе экрана. */
    fun check() { voiceless = Speaker.names(SileroModels.speakers(row.context), Packs.installed(row.context.filesDir)).isEmpty() }

    /** [problem] - что случилось или null, кнопка [label] делает [run]. */
    fun show(problem: String?, label: Int = R.string.reader_retry, run: () -> Unit = {}) {
        val ctx = row.context
        val say = if (voiceless) ctx.getString(R.string.reader_no_voice) else problem
        if (say != null && text.text.toString() != say) text.text = say
        fix.setText(if (voiceless) R.string.reader_get_voice else label)
        fix.setOnClickListener {
            if (voiceless) ctx.startActivity(Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SHOW_PACKS, true)) else run()
        }
        row.visibility = if (say == null) View.GONE else View.VISIBLE
    }
}
