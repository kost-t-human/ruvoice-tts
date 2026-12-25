package ru.kost.ruvoice.reader

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LiveData
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.asButton
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.BookRecorder
import ru.kost.ruvoice.player.BookRecording
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordError
import ru.kost.ruvoice.player.RecordLog
import ru.kost.ruvoice.player.RecordMode
import ru.kost.ruvoice.player.RecordRequest
import ru.kost.ruvoice.player.RecordService
import ru.kost.ruvoice.player.RecordSplit
import ru.kost.ruvoice.player.RecordState
import ru.kost.ruvoice.uiLocale

/** Запись глазами экрана; тест подставляет свою. */
internal class Recorder(val state: LiveData<RecordState> = BookRecording.state,
                        val start: (Context, RecordRequest, RecordMode) -> Unit = BookRecording::start, val cancel: (Context) -> Unit = BookRecording::cancel,
                        val discard: (Context) -> Unit = BookRecording::discard, val ask: (Context) -> Boolean = BookRecorder::ask,
                        val missed: (Context) -> RecordLog? = BookRecorder::missed)

/** Что записать в аудиофайл: глава (сначала та, где [place]) или вся книга, одним файлом или по главам. Книга из одной главы
 * не спрашивает. Деление и темп помнятся с прошлой записи, качество - из настроек. [record] - "Записать": глава
 * (индекс doc.toc, null - вся книга), как делить, темп. [onClose] - закрыли, не выбрав. [voice] - голос книги. */
class RecordDialog(private val ctx: Context, private val doc: BookDoc, place: Int, private val tempo: Float, onClose: () -> Unit,
                   voice: String? = PlayerService.bookVoice(ctx) ?: Voices.currentName(ctx), record: (Int?, RecordSplit, Float) -> Unit) {
    /** Без пустых глав: номера здесь свои, не doc.toc. */
    private val chapters = ReaderRules.toc(doc)
    private val names = chapters.indices.map { i -> ReaderRules.chapterName(chapters, i) { ctx.getString(R.string.reader_chapter_n, it) } }
    private var chosen = ReaderRules.tocIndex(chapters, place)
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_record, null)
    private val what: RadioGroup = view.findViewById(R.id.what)
    private val files: RadioGroup = view.findViewById(R.id.files)
    private val row: View = view.findViewById(R.id.chapter)
    private val atTempo: CheckBox = view.findViewById(R.id.bookTempo)
    private val tooLong: View = view.findViewById(R.id.tooLong)
    private var list: AlertDialog? = null
    private val prefs = PlayerPrefs(ctx)
    private val kbps = AacFile.best(prefs.recordKbps, Prefs(ctx).sampleRate)
    val dialog: AlertDialog

    init {
        if (prefs.recordByChapter) files.check(R.id.byChapter)
        atTempo.isChecked = prefs.recordTempo
        if (chapters.size > 1 && BookRecording.estimate(doc, doc.toc.indices, minOf(1f, tempo)).first > LONG_MS) tooLong.visibility = View.INVISIBLE
        if (chapters.size < 2) {
            what.check(R.id.wholeBook)
            what.visibility = View.GONE; view.findViewById<View>(R.id.more).visibility = View.GONE
        }
        row.asButton()
        row.findViewById<TextView>(R.id.title).setText(R.string.rec_which)
        row.setOnClickListener { pick() }
        atTempo.visibility = if (tempo == 1f) View.GONE else View.VISIBLE
        atTempo.text = ctx.getString(R.string.rec_tempo, ReaderRules.tempo(tempo, ctx.uiLocale))
        // у чужого движка условия свои, мы их не знаем
        view.findViewById<TextView>(R.id.license).run { text = if (EnglishProxy.reader(ctx, Prefs(ctx)) != null) "" else BookRecording.license(ctx, voice); if (text.isEmpty()) visibility = View.GONE }
        update()
        what.setOnCheckedChangeListener { _, _ -> update() }
        files.setOnCheckedChangeListener { _, _ -> update() }
        atTempo.setOnCheckedChangeListener { _, _ -> update() }
        var go = false
        val gap = (16 * ctx.resources.displayMetrics.density).toInt()
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.rec_menu).setView(view)
            .setPositiveButton(R.string.rec_start) { _, _ -> go = true; keep(); record(chapter(), split(), speed()) }.setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { list?.dismiss(); if (!go) onClose() }
            .setBackgroundInsetTop(gap).setBackgroundInsetBottom(gap).show()
        what.requestFocus()   // без касаний система отдала бы фокус кнопке, и низкое окно открылось бы не с начала
    }

    private fun chapter(): Int? = if (what.checkedRadioButtonId == R.id.wholeBook) null else doc.toc.indexOfFirst { it === chapters[chosen] }
    private fun split() = if (chapter() == null && chapters.size > 1 && files.checkedRadioButtonId == R.id.byChapter) RecordSplit.CHAPTERS else RecordSplit.ONE
    private fun speed() = if (atTempo.isChecked) tempo else 1f
    /** В следующий раз - так же; о чем сейчас не спрашивали, то прежнее. */
    private fun keep() {
        if (chapter() == null && chapters.size > 1) prefs.recordByChapter = split() == RecordSplit.CHAPTERS
        if (atTempo.visibility == View.VISIBLE) prefs.recordTempo = atTempo.isChecked
    }

    private fun update() {
        val one = chapter()
        row.visibility = if (one != null) View.VISIBLE else View.INVISIBLE
        files.visibility = if (one == null) View.VISIBLE else View.INVISIBLE
        row.findViewById<TextView>(R.id.hint).text = names.getOrNull(chosen)
        val (ms, bytes) = BookRecording.estimate(doc, range(doc, one), speed(), kbps)
        view.findViewById<TextView>(R.id.estimate).text = ctx.getString(if (split() == RecordSplit.ONE) R.string.rec_estimate_file else R.string.rec_estimate_files,
            ctx.hours(ReaderRules.leftMin(ms)), Formatter.formatShortFileSize(ctx, bytes))
        if (tooLong.visibility != View.GONE) tooLong.visibility = if (one == null && split() == RecordSplit.ONE && ms > LONG_MS) View.VISIBLE else View.INVISIBLE
    }

    private fun pick() {
        list = MaterialAlertDialogBuilder(ctx).setTitle(R.string.rec_which)
            .setSingleChoiceItems(names.toTypedArray(), chosen) { d, i -> chosen = i; update(); d.dismiss() }
            .setNegativeButton(R.string.cancel, null)
            // фокус чтеца вернется на строку, а не на начало окна
            .setOnDismissListener { row.postDelayed({ row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 400) }.show()
    }

    companion object {
        /** Дольше - советуем по главам: Android 15 дает службе в фоне шесть часов, а в mp4 старых телефонов длительность в сэмплах
         * 32-битная, на 48 кГц это 12,4 часа. */
        private const val LONG_MS = 12 * 60 * 60_000L
        /** Главы записи: [chapter] - индекс doc.toc, null - вся книга. */
        internal fun range(doc: BookDoc, chapter: Int?): IntRange = chapter?.let { it..it } ?: doc.toc.indices
    }
}

/** Запись не закончена: дальше, сохранить записанное или удалить; [go] - выбранное, [pick] - выбрать другое место. Закрыть окно -
 * решить потом, [onClose] узнает, было ли выбрано [go] или [pick]. [title] - чья запись. */
class RecordLeft(private val ctx: Context, s: RecordState, title: String, go: (RecordMode) -> Unit, pick: () -> Unit, private val delete: () -> Unit, onClose: (Boolean) -> Unit) {
    private var ask: AlertDialog? = null
    private var chose = false
    val dialog: AlertDialog

    init {
        val b = MaterialAlertDialogBuilder(ctx).setTitle(R.string.rec_failed).setMessage(listOf(title, RecordService.unfinished(ctx, s)).filter { it.isNotBlank() }.joinToString("\n"))
            .setOnDismissListener { ask?.dismiss(); onClose(chose) }
        if (s is RecordState.Stopped) {
            // прежнее место не годится; книга другая - дописывать нечем, а записанное есть
            if (s.reason == RecordError.BUSY || s.reason == RecordError.NO_ACCESS) b.setPositiveButton(if (s.request.split == RecordSplit.ONE) R.string.rec_other_file else R.string.rec_other_folder) { _, _ -> chose = true; pick() }
            else {
                if (s.reason != RecordError.CHANGED) b.setPositiveButton(R.string.rec_go_on) { _, _ -> chose = true; go(RecordMode.RESUME) }
                b.setNegativeButton(R.string.rec_save) { _, _ -> chose = true; go(RecordMode.SAVE) }
            }
            b.setNeutralButton(R.string.delete, null)
        } else b.setPositiveButton(R.string.close, null)
        dialog = b.show()
        if (s is RecordState.Stopped) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { ask(s.request.split) }   // свой: окно остается под вопросом
    }

    private fun ask(split: RecordSplit) {
        ask = MaterialAlertDialogBuilder(ctx).setTitle(R.string.rec_delete_ask).setMessage(if (split == RecordSplit.ONE) R.string.rec_cancel_file else R.string.rec_cancel_files)
            .setPositiveButton(R.string.delete) { _, _ -> delete(); dialog.dismiss() }.setNegativeButton(R.string.cancel, null).show()
    }
}

/** Идет запись: сколько готово, какая глава и ждет ли она чтения вслух. Закрыть окно - не остановить. */
class RecordProgress(private val ctx: Context, s: RecordState.Running, cancel: () -> Unit, onClose: () -> Unit) {
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_recording, null)
    private var said = s.percent / 10
    val dialog: AlertDialog

    init {
        show(s)
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.rec_running).setView(view)
            .setPositiveButton(R.string.rec_hide, null).setNegativeButton(R.string.rec_cancel) { _, _ -> cancel() }   // записанное цело, дальше спросит RecordLeft
            .setOnDismissListener { onClose() }.show()
    }

    fun show(s: RecordState.Running) {
        val text = ctx.getString(R.string.rec_percent, s.percent)
        view.findViewById<TextView>(R.id.percent).text = text
        view.findViewById<TextView>(R.id.book).run { this.text = s.request.title; visibility = if (s.request.title.isBlank()) View.GONE else View.VISIBLE }
        view.findViewById<ProgressBar>(R.id.bar).progress = s.percent
        view.findViewById<TextView>(R.id.chapter).run { this.text = s.chapter; visibility = if (s.chapter.isEmpty()) View.GONE else View.VISIBLE }
        view.findViewById<View>(R.id.waiting).visibility = if (s.waiting) View.VISIBLE else View.GONE
        if (s.percent / 10 > said) { said = s.percent / 10; view.announceForAccessibility(text) }   // чаще чтец мешал бы
    }
}

/** "12 мин", "5 ч 20 мин"; 0 - пусто. */
internal fun Context.hours(min: Int): String = listOfNotNull((min / 60).takeIf { it > 0 }?.let { getString(R.string.reader_hours, it) },
    (min % 60).takeIf { it > 0 }?.let { getString(R.string.reader_min, it) }).joinToString(" ")
