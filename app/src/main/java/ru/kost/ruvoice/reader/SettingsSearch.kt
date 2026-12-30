package ru.kost.ruvoice.reader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.clickLabel

/** Поиск по настройкам [all] плеера или движка; своего списка настроек у него нет, строки дает экран. Что менял человек, движок не знает: [changes]. */
internal class SettingsSearch(private val ctx: Context, private val all: List<Item>, hint: Int = R.string.ps_find_hint, changes: Boolean = true) {
    /** [place] - вкладка и группа, [words] - где еще искать, кроме названия. [why] - почему строки сейчас нет на вкладке. [go] - нажали;
     * null - идти некуда. [changed] - человек ее менял. */
    class Item(val title: String, val place: String, val words: String, val why: String?, val changed: Boolean, val go: (() -> Unit)?)

    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
    private val field: EditText = view.findViewById(R.id.query)
    private val found: TextView = view.findViewById(R.id.found)
    private val only: CheckBox = view.findViewById(R.id.onlyChanged)
    private val main = Handler(Looper.getMainLooper())
    private var hits = emptyList<Item>()
    val dialog: AlertDialog

    init {
        val list = view.findViewById<RecyclerView>(R.id.hits).apply { layoutManager = LinearLayoutManager(ctx); adapter = Adapter() }
        view.findViewById<TextInputLayout>(R.id.queryBox).hint = ctx.getString(R.string.ps_find)
        field.imeOptions = EditorInfo.IME_ACTION_DONE   // ответ уже на экране: кнопка клавиатуры ее только прячет
        found.setText(hint)
        val search = Runnable {
            val from = if (only.isChecked) all.filter { it.changed } else all; val blank = field.text.isBlank()
            hits = if (blank && only.isChecked) from else ReaderRules.find(field.text.toString(), from.map { it.title to "${it.words} ${it.place}" }).map { from[it] }
            list.adapter!!.notifyDataSetChanged(); list.scrollToPosition(0)
            found.text = if (hits.isNotEmpty()) ctx.resources.getQuantityString(R.plurals.ps_found, hits.size, hits.size)
                else ctx.getString(if (from.isEmpty()) R.string.ps_find_unchanged else if (blank) hint else R.string.ps_found_none)
        }
        only.visibility = if (changes) View.VISIBLE else View.GONE
        only.setOnCheckedChangeListener { _, _ -> main.removeCallbacks(search); search.run() }
        // чтец говорит число найденного: не на каждую букву
        field.doAfterTextChanged { main.removeCallbacks(search); main.postDelayed(search, 300) }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.ps_find).setView(view).setNegativeButton(R.string.close, null)
            .setOnDismissListener { main.removeCallbacks(search) }.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show(); field.requestFocus()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val line: TextView) : RecyclerView.ViewHolder(line)
        override fun getItemCount() = hits.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(ctx).inflate(R.layout.item_line, parent, false) as TextView)
        override fun onBindViewHolder(h: VH, i: Int) = h.line.run {
            val r = hits[i]
            text = SpannableString(listOfNotNull(r.title, r.place, r.why).joinToString("\n")).apply {
                setSpan(ForegroundColorSpan(MaterialColors.getColor(h.line, com.google.android.material.R.attr.colorOnSurfaceVariant)), if (r.why == null) r.title.length else 0, length, 0)
                setSpan(RelativeSizeSpan(0.875f), r.title.length, length, 0)
            }
            clickLabel(if (r.go == null) null else ctx.getString(R.string.ps_find_go))
            setOnClickListener { dialog.dismiss(); r.go?.invoke() }
            isClickable = r.go != null
        }
    }

    companion object {
        /** Другие слова настройки: человек ищет "звонок", а строка называется "Играть вместе с музыкой". Подсказка под строкой ищется и так. */
        val WORDS = mapOf(
            R.string.ps_voice to R.string.ps_words_voice, R.string.fe_title to R.string.ps_words_voice, R.string.reader_tempo to R.string.ps_words_tempo, R.string.ps_tempos to R.string.ps_words_tempo, R.string.ps_tempo_step to R.string.ps_words_tempo, R.string.ps_tempo_shared to R.string.ps_words_tempo,
            R.string.ps_header_place to R.string.ps_words_head, R.string.ps_bars to R.string.ps_words_head, R.string.ps_buttons to R.string.ps_words_head, R.string.ps_foot_place to R.string.ps_words_foot, R.string.ps_foot_pad to R.string.ps_words_foot, R.string.ps_foot_top_gap to R.string.ps_words_foot, R.string.ps_foot_bottom_gap to R.string.ps_words_foot, R.string.ps_quick to R.string.ps_words_foot, R.string.ps_note_words to R.string.ps_words_notes, R.string.ps_note_voice to R.string.ps_words_notes, R.string.ps_note_tempo to R.string.ps_words_notes, R.string.ps_note_pitch to R.string.ps_words_notes, R.string.ps_image_words to R.string.ps_words_image, R.string.ps_brackets to R.string.ps_words_brackets,
            R.string.signs_pairs to R.string.ps_words_pairs, R.string.signs_book to R.string.ps_words_pairs, R.string.signs_math to R.string.ps_words_math, R.string.signs_chess to R.string.ps_words_chess,
            R.string.ps_breaks to R.string.ps_words_breaks, R.string.ps_chapter to R.string.ps_words_chapter, R.string.ps_lead to R.string.ps_words_lead,
            R.string.ps_loud to R.string.ps_words_loud, R.string.ps_equalizer to R.string.ps_words_equalizer,
            R.string.ps_clear to R.string.ps_words_clear, R.string.ps_room to R.string.ps_words_room, R.string.ps_soft to R.string.ps_words_soft, R.string.reader_read_notes to R.string.ps_words_notes, R.string.ps_page_notes to R.string.ps_words_notes, R.string.ps_note_size to R.string.ps_words_notes,
            R.string.ps_timer to R.string.ps_words_timer, R.string.ps_timer_every to R.string.ps_words_night, R.string.ps_night to R.string.ps_words_night,
            R.string.ps_warn to R.string.ps_words_warn, R.string.ps_warn_ahead to R.string.ps_words_warn, R.string.ps_extend to R.string.ps_words_extend, R.string.ps_touch to R.string.ps_words_extend, R.string.ps_timer_volume to R.string.ps_words_extend, R.string.ps_shake_wait to R.string.ps_words_shake, R.string.ps_again to R.string.ps_words_timer, R.string.ps_from to R.string.ps_words_from, R.string.ps_slept_bar to R.string.ps_words_from, R.string.ps_shake to R.string.ps_words_shake, R.string.ps_stir to R.string.ps_words_stir,
            R.string.ps_skip_short to R.string.ps_words_skip, R.string.ps_skip_long to R.string.ps_words_skip, R.string.ps_side_short to R.string.ps_words_skip, R.string.ps_side_long to R.string.ps_words_skip, R.string.ps_panel_timer to R.string.ps_words_timer,
            R.string.ps_music to R.string.ps_words_music, R.string.ps_navigator to R.string.ps_words_navigator, R.string.ps_volume to R.string.ps_words_volume, R.string.ps_volume_aloud to R.string.ps_words_skip,
            R.string.ps_call_resume to R.string.ps_words_call, R.string.ps_pause_back to R.string.ps_words_back,
            R.string.ps_search_order to R.string.ps_words_search, R.string.ps_mark_back to R.string.ps_words_marks, R.string.ps_mark_vibrate to R.string.ps_words_marks, R.string.ps_hold to R.string.ps_words_hold, R.string.ps_other_closes to R.string.ps_words_hold, R.string.ps_back_shown to R.string.ps_words_back_shown, R.string.ps_back_over to R.string.ps_words_back_shown, R.string.ps_reading_shown to R.string.ps_words_back_shown,
            R.string.ps_tap_center to R.string.ps_words_center, R.string.ps_tap_sides to R.string.ps_words_touch, R.string.ps_tap_edge to R.string.ps_words_touch, R.string.ps_tap_bottom to R.string.ps_words_touch, R.string.ps_tap_top to R.string.ps_words_touch, R.string.ps_tap_band to R.string.ps_words_touch, R.string.ps_double to R.string.ps_words_touch, R.string.ps_hold_ms to R.string.ps_words_touch, R.string.ps_hold_text to R.string.ps_words_hold_text, R.string.ps_from_word to R.string.ps_words_from_word,
            R.string.ps_edge_light to R.string.ps_words_edges, R.string.ps_edge_high to R.string.ps_words_edges, R.string.ps_swipe_panel to R.string.ps_words_edges, R.string.ps_swipe_up to R.string.ps_words_edges, R.string.ps_two to R.string.ps_words_edges,
            R.string.ps_mirror to R.string.ps_words_touch, R.string.help_title to R.string.ps_words_touch,
            R.string.ps_headset_next to R.string.ps_words_headset, R.string.ps_headset_previous to R.string.ps_words_headset, R.string.ps_headset_stop to R.string.ps_words_headset,
            R.string.ps_headset_forward to R.string.ps_words_headset, R.string.ps_headset_rewind to R.string.ps_words_headset, R.string.ps_headset_sound to R.string.ps_words_headset,
            R.string.ps_second to R.string.ps_words_second, R.string.ps_second_sec to R.string.ps_words_second, R.string.ps_art to R.string.ps_words_art,
            R.string.ps_shade_first to R.string.ps_words_shade, R.string.ps_shade_second to R.string.ps_words_shade, R.string.ps_shade_line to R.string.ps_words_shade, R.string.ps_say_note to R.string.ps_words_say, R.string.ps_note_opens to R.string.ps_words_note,
            R.string.ui_look to R.string.ui_words, R.string.ps_font to R.string.ps_words_font, R.string.ps_size to R.string.ps_words_size, R.string.ps_large to R.string.ps_words_size, R.string.ps_headings to R.string.ps_words_size, R.string.ps_pinch to R.string.ps_words_size,
            R.string.ps_lines to R.string.ps_words_lines, R.string.ps_head_gap to R.string.ps_words_head_gap, R.string.ps_justify to R.string.ps_words_justify, R.string.ps_justify_short to R.string.ps_words_justify, R.string.ps_sides to R.string.ps_words_sides, R.string.ps_top to R.string.ps_words_sides, R.string.ps_bottom to R.string.ps_words_sides,
            R.string.ps_icon to R.string.ps_words_open, R.string.ps_shared to R.string.ps_words_shared, R.string.ps_next_file to R.string.ps_words_next, R.string.ps_next_series to R.string.ps_words_next, R.string.ps_record to R.string.ps_words_record,
            R.string.ps_own_bg to R.string.ps_words_own, R.string.ps_own_text to R.string.ps_words_own, R.string.ps_own_mark to R.string.ps_words_mark,
            R.string.ps_theme to R.string.ps_words_theme, R.string.ps_paper_day to R.string.ps_words_paper, R.string.ps_paper_night to R.string.ps_words_paper, R.string.ps_paper_veil to R.string.ps_words_paper, R.string.ps_paper_tile to R.string.ps_words_paper, R.string.reader_night to R.string.ps_words_theme, R.string.ps_panel to R.string.ps_words_edges, R.string.ps_bright_system to R.string.ps_words_bright, R.string.ps_bright to R.string.ps_words_bright,
            R.string.ps_highlight to R.string.ps_words_mark, R.string.ps_mark_color_day to R.string.ps_words_mark, R.string.ps_mark_color_night to R.string.ps_words_mark, R.string.ps_marking_day to R.string.ps_words_mark, R.string.ps_marking_night to R.string.ps_words_mark, R.string.ps_select_day to R.string.ps_words_select, R.string.ps_select_night to R.string.ps_words_select, R.string.ps_turn to R.string.ps_words_turn, R.string.ps_screen_min to R.string.ps_words_screen, R.string.ps_screen to R.string.ps_words_screen,
            R.string.ps_covers to R.string.ps_words_covers, R.string.ps_cover_size to R.string.ps_words_covers, R.string.ps_full_titles to R.string.ps_words_titles, R.string.ps_about_lines to R.string.ps_words_about, R.string.ps_keep_books to R.string.ps_words_books, R.string.ps_keep_filter to R.string.ps_words_books, R.string.ps_ahead to R.string.ps_words_ahead, R.string.places_folder to R.string.ps_words_places, R.string.ps_flip to R.string.ps_words_flip, R.string.auto_speed to R.string.ps_words_auto, R.string.auto_button to R.string.ps_words_auto)
    }
}
