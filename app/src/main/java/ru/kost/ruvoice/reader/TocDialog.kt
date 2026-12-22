package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.say
import ru.kost.ruvoice.submits

/** Оглавление книги: "Где я", соседние главы, переход к странице и список глав, открытый на текущей. [go] - перейти к
 * месту, [step] - к соседней главе (окно остается открытым, строка "Где я" обновляется). */
class TocDialog(private val ctx: Context, private val chapters: List<Chapter>, private val pages: BookPages,
                private val go: (Int) -> Unit, step: (Int) -> Unit, onClose: () -> Unit) {
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_toc, null)
    private val where: TextView = view.findViewById(R.id.where)
    private val list: RecyclerView = view.findViewById(R.id.chapters)
    private var current = -1
    /** Лежачий телефон с крупным шрифтом: место отдается списку глав. */
    private val low = ctx.resources.configuration.run { screenHeightDp < 240 * fontScale }
    private val dialog: AlertDialog

    init {
        list.layoutManager = LinearLayoutManager(ctx); list.adapter = Adapter()
        view.findViewById<View>(R.id.prevChapter).setOnClickListener { step(-1) }
        view.findViewById<View>(R.id.nextChapter).setOnClickListener { step(1) }
        view.findViewById<View>(R.id.toPage).setOnClickListener { askPage() }
        if (low) where.maxLines = 1
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(if (low) null else ctx.getString(R.string.reader_contents)).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { onClose() }.show()
        dialog.window?.setTitle(ctx.getString(R.string.reader_contents))   // имя окна для чтеца
    }

    /** Место чтения сменилось: [text] - "Где я", [chapter] - номер главы. */
    fun update(text: String?, chapter: Int) {
        if (where.text.toString() != text.orEmpty()) where.text = text
        if (chapter == current) return
        val old = current
        current = chapter
        list.adapter!!.notifyItemChanged(chapter)
        if (old >= 0) { list.adapter!!.notifyItemChanged(old); return }
        // открыли: текущая глава видна (вместе с парой прежних, если есть место), фокус чтеца на ней
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset((chapter - if (low) 0 else 2).coerceAtLeast(0), 0)
        list.postDelayed({ list.findViewHolderForAdapterPosition(chapter)?.itemView?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 500)
    }

    fun close() = dialog.dismiss()

    private fun askPage() {
        val all = pages.number(0)?.second ?: return
        val box = TextInputLayout(ctx).apply { hint = ctx.getString(R.string.reader_page_hint, all) }
        val pad = (24 * ctx.resources.displayMetrics.density).toInt()
        val field = TextInputEditText(box.context).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        box.addView(field); box.setPadding(pad, pad / 3, pad, 0)
        val ask = MaterialAlertDialogBuilder(ctx).setTitle(R.string.reader_to_page).setView(box)
            .setPositiveButton(R.string.reader_go) { _, _ ->
                field.text.toString().toIntOrNull()?.let { go(pages.offsetOf(it)); dialog.dismiss() }
            }.setNegativeButton(R.string.cancel, null).create()
        field.submits { ask.getButton(AlertDialog.BUTTON_POSITIVE) as Button? }
        ask.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        ask.show(); field.requestFocus()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = chapters.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = h.line.run {
            text = ReaderRules.chapterName(chapters, i) { ctx.getString(R.string.reader_chapter_n, it) }
            val here = i == current
            setTypeface(null, if (here) Typeface.BOLD else Typeface.NORMAL)
            setBackgroundResource(if (here) R.drawable.bg_here else R.drawable.bg_line)
            say(if (here) ctx.getString(R.string.reader_now_here) else null)
            clickLabel(ctx.getString(R.string.reader_go_chapter))
            setOnClickListener { go(chapters[i].start); dialog.dismiss() }
        }
    }
}
