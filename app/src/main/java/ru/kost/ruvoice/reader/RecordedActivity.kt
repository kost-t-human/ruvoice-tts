package ru.kost.ruvoice.reader

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.snackbar.Snackbar
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.BookRecorder
import kotlin.concurrent.thread

/** "Открыть" и "Поделиться" после записи книги, из уведомления и с экрана книги. Без своего вида: ищет записанное (папку читает
 * чужая программа, это может быть долго), отдает его системе и уходит. Другой программе - право только читать и только эти файлы. */
class RecordedActivity : AppCompatActivity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (saved != null) { finish(); return }
        val app = applicationContext
        thread(name = "recorded") { val files = BookRecorder.recorded(app); runOnUiThread { if (!isFinishing && !isDestroyed) { hand(files, intent.action == SHARE); finish() } } }
    }

    private fun hand(files: List<Uri>, share: Boolean) {
        val i = when {
            files.isEmpty() -> { say(R.string.rec_lost); return }
            !share -> Intent(Intent.ACTION_VIEW).setDataAndType(files[0], TYPE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)   // своя задача в недавних
            files.size == 1 -> Intent(Intent.ACTION_SEND).setType(TYPE).putExtra(Intent.EXTRA_STREAM, files[0])
            else -> Intent(Intent.ACTION_SEND_MULTIPLE).setType(TYPE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
        }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (size(i) > MAX_BYTES) { say(R.string.rec_too_many); return }
        try { startActivity(if (share) Intent.createChooser(i, null) else i) }
        catch (e: ActivityNotFoundException) { say(R.string.rec_no_player) }
        catch (e: SecurityException) { say(R.string.rec_lost) }   // папку отобрали только что
    }

    private fun size(i: Intent) = Parcel.obtain().run { try { i.writeToParcel(this, 0); dataSize() } finally { recycle() } }
    private fun say(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val SHARE = "share"
        private const val TYPE = "audio/mp4"
        /** Системе список файлов уходит втрое: сам, права на него и они же у окна выбора. Больше полумегабайта разом она не примет. */
        private const val MAX_BYTES = 150_000

        fun intent(ctx: Context, share: Boolean): Intent = Intent(ctx, RecordedActivity::class.java).setAction(if (share) SHARE else "open")
        fun label(share: Boolean) = if (share) R.string.rec_share else R.string.rec_open

        /** Кнопки в плашку о готовой записи, под текстом: рядом с ним на узком экране не помещаются. [missed] - показать
         * непрочитанное, null - такой кнопки нет. */
        fun Snackbar.handOut(missed: (() -> Unit)?, shared: () -> Unit) {
            val out = listOf(false, true).map { share -> label(share) to { context.startActivity(intent(context, share)); if (share) { shared(); dismiss() } } }
            buttons(listOfNotNull(missed?.let { R.string.rec_missed_show to it }) + out)   // "показать" - сразу под строкой о непрочитанном
        }

        /** Несколько кнопок в плашку, строкой под текстом; плашку они сами не закрывают. */
        fun Snackbar.buttons(all: List<Pair<Int, () -> Unit>>) {
            val row = ChipGroup(context)   // не влезли в строку - вторая ниже
            for ((name, run) in all) row.addView(MaterialButton(context, null, com.google.android.material.R.attr.snackbarButtonStyle).apply {
                setText(name); minHeight = (48 * resources.displayMetrics.density).toInt(); setOnClickListener { run() }
            })
            (view.findViewById<android.view.View>(com.google.android.material.R.id.snackbar_text).parent as LinearLayout).run { orientation = LinearLayout.VERTICAL; addView(row) }
        }
    }
}
