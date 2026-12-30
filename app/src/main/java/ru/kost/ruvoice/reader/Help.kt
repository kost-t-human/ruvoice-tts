package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.widget.TextViewCompat
import com.google.android.material.R.attr.colorOnSurfaceVariant
import com.google.android.material.R.attr.colorOutline
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.HeadsetKey
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.uiLocale

/** Справка плеера: жесты страницы, кнопки, наушники, экранный чтец. Слова собираются по нынешним настройкам: стороны листания,
 * шаги, нажатия наушников у каждого свои. */
object Help {
    class Part(val title: String, val rows: List<Pair<String, String>>)

    fun act(ctx: Context, a: HeadsetAct, p: PlayerPrefs = PlayerPrefs(ctx)): String {
        fun steps(plural: Int, n: Int) = ctx.resources.getQuantityString(plural, n, n)
        return when (a) {
            HeadsetAct.FORWARD -> steps(R.plurals.player_forward, p.skipShort)
            HeadsetAct.BACK -> steps(R.plurals.player_back, p.skipShort)
            HeadsetAct.PARA_FORWARD -> ctx.getString(R.string.ps_act_para_forward)
            HeadsetAct.PARA_BACK -> ctx.getString(R.string.ps_act_para_back)
            HeadsetAct.LONG_FORWARD -> steps(R.plurals.player_forward, p.skipLong)
            HeadsetAct.LONG_BACK -> steps(R.plurals.player_back, p.skipLong)
            HeadsetAct.NEXT_CHAPTER -> ctx.getString(R.string.reader_next_chapter)
            HeadsetAct.PREVIOUS_CHAPTER -> ctx.getString(R.string.reader_prev_chapter)
            HeadsetAct.MARK -> ctx.getString(R.string.player_mark)
            HeadsetAct.TIMER -> ctx.getString(R.string.ps_headset_timer)
            HeadsetAct.TEMPO -> ctx.getString(R.string.ps_act_tempo)
            HeadsetAct.WHERE -> ctx.getString(R.string.reader_where)
            HeadsetAct.PAUSE -> ctx.getString(R.string.player_pause)
            HeadsetAct.NOTHING -> ctx.getString(R.string.ps_headset_nothing)
        }
    }

    /** [spoken] - включен экранный чтец: его раздел первым. */
    fun parts(ctx: Context, spoken: Boolean): List<Part> {
        val p = PlayerPrefs(ctx); val r = ReadingPrefs(ctx)
        fun part(title: Int, vararg rows: Pair<Int, String>?) = Part(ctx.getString(title), rows.filterNotNull().map { ctx.getString(it.first) to it.second })
        fun row(name: Int, text: Int) = name to ctx.getString(text)
        fun sentences(n: Int) = ctx.resources.getQuantityString(R.plurals.help_sentences, n, n)
        fun step(a: HeadsetAct) = when (a) {
            HeadsetAct.FORWARD -> sentences(p.skipShort)
            HeadsetAct.LONG_FORWARD -> sentences(p.skipLong)
            else -> ctx.getString(if (a == HeadsetAct.PARA_FORWARD) R.string.ps_side_para else R.string.ps_shade_chapter).lowercase(ctx.uiLocale)
        }
        val next = if (r.scroll) R.string.help_next_scroll else R.string.help_next; val prev = if (r.scroll) R.string.help_prev_scroll else R.string.help_prev
        val middle = when (if (spoken) TapCenter.PLAY else r.tapCenter) { TapCenter.PLAY -> R.string.help_play; TapCenter.PANEL -> R.string.help_panel; TapCenter.NOTHING -> R.string.help_nothing; TapCenter.WORD -> R.string.help_tap_word; TapCenter.PAUSE -> R.string.help_pause; TapCenter.TWICE -> R.string.help_start_twice }
        fun side(left: Boolean) = when (r.tapSides) {
            TapSides.TURN -> if (left == r.tapZonesMirrored) next else prev
            TapSides.FORWARD -> next
            TapSides.NOTHING -> R.string.help_nothing
            TapSides.CENTER -> middle
        }
        fun band(name: Int, b: TapBand) = if (b == TapBand.SAME || b == TapBand.REST && (spoken || !r.tapCenter.starts)) null else row(name, when (b) { TapBand.NEXT -> next; TapBand.PREV -> prev; TapBand.REST -> R.string.help_rest; TapBand.NOTHING -> R.string.help_nothing; TapBand.AWAY -> R.string.help_away; TapBand.QUICK -> R.string.help_quick; else -> middle })
        // чтецу его громкость остается, пока не попросили иного
        val volume = if (spoken && !r.volumeKeysWithReader) "" else listOfNotNull(if (r.volumeKeysTurnPages) ctx.getString(R.string.help_volume_text) else null,
            r.volumeKeysAloud.act?.let { ctx.getString(R.string.help_volume_aloud, step(it)) }).joinToString("\n")
        val hold = when (r.holdText) { HoldText.MENU -> R.string.help_hold_text; HoldText.READ -> R.string.help_hold_read; HoldText.FIX -> R.string.help_hold_fix; HoldText.PLAY -> R.string.help_play }
        val page = part(R.string.help_page,
            row(R.string.help_left, side(left = true)), row(R.string.help_right, side(left = false)),
            row(R.string.help_middle, middle), band(R.string.help_band_bottom, r.tapBottom), band(R.string.help_band_top, r.tapTop), if (r.scroll) row(R.string.help_roll, R.string.help_roll_text) else row(R.string.help_swipe, R.string.help_swipe_text),
            row(R.string.help_hold, hold), if (r.doubleTap && r.tapCenter != TapCenter.WORD && r.tapCenter != TapCenter.TWICE && !spoken) row(R.string.ps_double, hold) else null,
            when (r.edgeLight) { EdgeLight.BOTH -> R.string.help_edge; EdgeLight.LEFT -> R.string.help_edge_left; EdgeLight.RIGHT -> R.string.help_edge_right; EdgeLight.NONE -> null }?.let { row(it, when (r.edgeThirds) { 1 -> R.string.help_edge_third; 2 -> R.string.help_edge_two; else -> R.string.help_edge_text }) },
            if (r.scroll || !r.swipePanel && !r.swipeUp) row(R.string.ps_panel, if (r.hideHeader && !spoken) R.string.help_panel_away else R.string.help_panel_text) else if (r.swipePanel) row(R.string.help_down, if (r.swipeUp) R.string.help_down_text else R.string.help_down_only) else row(R.string.help_up, R.string.help_up_text),
            if (r.hideHeader && !spoken) row(R.string.help_top, R.string.help_top_text) else null,
            if (spoken) null else R.string.help_fingers to when (r.twoFingers) {
                TwoFingers.NOTHING -> ctx.getString(R.string.help_fingers_off, ctx.getString(R.string.ps_tab_control), ctx.getString(R.string.ps_more), ctx.getString(R.string.ps_two))
                TwoFingers.FULL -> ctx.getString(R.string.help_fingers_full); TwoFingers.CONTROLS -> ctx.getString(R.string.help_fingers_controls); TwoFingers.BOTH -> ctx.getString(R.string.help_fingers_both); TwoFingers.QUICK -> ctx.getString(R.string.help_fingers_quick)
            },
            if (r.footPlace == FootPlace.OFF || spoken) null else if (FootPart.TITLE in r.foot) row(R.string.help_foot, R.string.help_foot_text) else if (FootPart.NAME in r.foot) row(R.string.help_foot_chapter, R.string.reader_contents) else null,
            if (r.pinchFont) row(R.string.help_pinch, R.string.help_pinch_text) else null,
            row(R.string.help_note, R.string.help_note_text), if (r.markNotes) row(R.string.help_mark, R.string.help_mark_text) else null, if (r.markFixes) row(R.string.ps_mark_fixes, R.string.ps_mark_fixes_hint) else null, if (r.sleptBar) row(R.string.help_slept, R.string.help_slept_text) else null, row(R.string.help_image, R.string.help_image_text),
            volume.ifEmpty { null }?.let { R.string.help_volume to it }, if (spoken) null else row(R.string.auto_title, R.string.auto_help))
        val buttons = part(R.string.help_buttons,
            R.string.help_steps to ctx.getString(R.string.help_steps_text, step(p.sideShort), step(p.sideLong)),
            if (spoken) null else row(R.string.help_tips, R.string.help_tips_text),
            row(R.string.help_number, R.string.help_number_text),
            R.string.reader_timer to ctx.getString(R.string.help_timer_text, p.timerMoreMin.let { ctx.resources.getQuantityString(R.plurals.ps_minutes_back, it, it) }),
            if (p.motion) row(R.string.ps_shake, R.string.ps_shake_hint) else null,
            if (p.faceDownPause) row(R.string.help_face, R.string.player_pause) else null,
            row(R.string.help_book, R.string.help_book_text), row(R.string.help_heads, R.string.help_heads_text), R.string.help_formats to ctx.getString(R.string.help_formats_text, LibRules.formats),
            // раньше такого предела нет
            if (Build.VERSION.SDK_INT >= 35) row(R.string.help_long, R.string.help_long_text) else null)
        val headset = part(R.string.ps_headset, row(R.string.help_once, R.string.help_play),
            R.string.help_twice to act(ctx, p.headset.getValue(HeadsetKey.NEXT), p), R.string.help_thrice to act(ctx, p.headset.getValue(HeadsetKey.PREVIOUS), p))
        val reader = part(R.string.help_reader, row(R.string.help_para, R.string.help_para_text), row(R.string.help_scroll, if (r.scroll) R.string.help_scroll_screen else R.string.help_scroll_text),
            row(R.string.help_steps, R.string.help_actions_text), R.string.help_letters to ctx.getString(R.string.help_letters_text, ctx.getString(R.string.reader_phrase), ctx.getString(R.string.reader_paragraph)))
        return if (spoken) listOf(reader, buttons, headset, page, twoPhones(ctx)) else listOf(page, buttons, headset, reader, twoPhones(ctx))
    }

    /** Как завести общую папку мест: шаги для двух телефонов. */
    fun twoPhones(ctx: Context): Part {
        fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
        return Part(s(R.string.help_two), listOf(
            R.string.help_two_what to s(R.string.help_two_what_text), R.string.help_two_app to s(R.string.help_two_app_text),
            R.string.help_two_make to s(R.string.help_two_make_text), R.string.help_two_link to s(R.string.help_two_link_text),
            R.string.help_two_pick to s(R.string.help_two_pick_text, s(R.string.ps_tab_books), s(R.string.places_folder)),
            R.string.help_two_when to s(R.string.help_two_when_text), R.string.help_two_clock to s(R.string.help_two_clock_text),
            R.string.help_two_file to s(R.string.help_two_file_text, s(R.string.books_save), s(R.string.books_load))).map { s(it.first) to it.second })
    }

    /** [only] - один этот раздел. */
    fun show(ctx: Context, only: Part? = null): AlertDialog {
        val b = MaterialAlertDialogBuilder(ctx); val c = b.context
        val spoken = c.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
        fun dp(n: Int) = (n * c.resources.displayMetrics.density).toInt()
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        fun text(s: String, look: Int, top: Int) = TextView(c).apply { text = s; TextViewCompat.setTextAppearance(this, look); setPadding(0, dp(top), 0, 0) }
        if (only == null && !spoken && c.resources.configuration.fontScale <= 1.5f) list.addView(zones(c, ::dp))   // крупнее слова в полосы не входят, а в списке они есть
        for (part in only?.let(::listOf) ?: parts(ctx, spoken)) {
            list.addView(TextView(c, null, 0, R.style.Section).apply { text = part.title; setPadding(0, dp(20), 0, 0); ViewCompat.setAccessibilityHeading(this, true) })
            // жест и что он делает - одна остановка чтеца
            for ((name, what) in part.rows) list.addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL; ViewCompat.setScreenReaderFocusable(this, true)
                addView(text(name, com.google.android.material.R.style.TextAppearance_Material3_BodyLarge, 12)); addView(text(what, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 0).apply { setTextColor(MaterialColors.getColor(this, colorOnSurfaceVariant)) })
            })
        }
        return b.setTitle(R.string.help_title).setView(ScrollView(c).apply { id = R.id.help; addView(list) }).setPositiveButton(R.string.close, null).show()
    }

    /** Полосы страницы картинкой; те же слова есть в списке, поэтому чтец ее не видит. */
    private fun zones(c: Context, dp: (Int) -> Int) = LinearLayout(c).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR
        val r = ReadingPrefs(c)
        val middle = when (r.tapCenter) { TapCenter.PLAY -> R.string.help_zone_play; TapCenter.PANEL -> R.string.help_zone_panel; TapCenter.NOTHING -> R.string.help_zone_none; TapCenter.WORD -> R.string.help_zone_word; TapCenter.PAUSE -> R.string.player_pause; TapCenter.TWICE -> R.string.help_zone_twice }
        val (left, right) = when (r.tapSides) {
            TapSides.TURN -> (R.string.help_zone_back to R.string.help_zone_next).let { if (r.tapZonesMirrored) it.second to it.first else it }
            TapSides.FORWARD -> R.string.help_zone_next to R.string.help_zone_next
            TapSides.NOTHING -> R.string.help_zone_none to R.string.help_zone_none
            TapSides.CENTER -> middle to middle
        }
        fun box(name: Int, high: Int) = TextView(c).apply {
            setText(name); gravity = Gravity.CENTER; minHeight = dp(high); setPadding(dp(4), dp(8), dp(4), dp(8))
            background = GradientDrawable().apply { setStroke(dp(1), MaterialColors.getColor(c, colorOutline, 0)) }
        }
        fun band(b: TapBand) { if (b != TapBand.SAME && (b != TapBand.REST || r.tapCenter.starts)) addView(box(when (b) { TapBand.NEXT -> R.string.help_zone_next; TapBand.PREV -> R.string.help_zone_back; TapBand.REST -> R.string.help_zone_rest; TapBand.NOTHING -> R.string.help_zone_none; TapBand.AWAY -> R.string.ps_tap_band_away; TapBand.QUICK -> R.string.quick_title; else -> middle }, 48), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        band(r.tapTop)
        addView(LinearLayout(c).apply { for ((n, wide) in listOf(left to 1, middle to r.tapEdge - 2, right to 1)) addView(box(n, 120), LinearLayout.LayoutParams(0, MATCH_PARENT, wide.toFloat())) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        band(r.tapBottom)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }
}
