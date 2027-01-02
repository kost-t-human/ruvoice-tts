package ru.kost.ruvoice.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.core.view.children
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerRules.TO_MARK
import kotlin.math.ceil

/** Быстрое действие в книге: кнопка шапки [id], она же значок быстрого меню. Порядок тут - порядок невыбранных в настройках.
 * [DICT] открывал словари и записан у людей под этим именем. */
enum class BookAct(@StringRes val label: Int, @DrawableRes val icon: Int, @IdRes val id: Int) {
    VOICE(R.string.act_voice, R.drawable.ic_voice, R.id.tempo), TIMER(R.string.act_timer, R.drawable.ic_timer, R.id.timer), DICT(R.string.act_engine, R.drawable.ic_tts, R.id.dicts),
    MARK(R.string.player_mark, R.drawable.ic_bookmark_add, R.id.mark), CONTENTS(R.string.reader_contents, R.drawable.ic_toc, R.id.contents),
    FIND(R.string.reader_search, R.drawable.ic_search, R.id.find), FONT(R.string.ps_size, R.drawable.ic_font, R.id.font), BRIGHT(R.string.ps_bright, R.drawable.ic_bright, R.id.bright),
    NIGHT(R.string.reader_night, R.drawable.ic_night, R.id.night), FULL(R.string.ps_full, R.drawable.ic_full, R.id.full), QUICK(R.string.quick_title, R.drawable.ic_quick, R.id.quick),
    PREV(R.string.act_prev, R.drawable.ic_history, R.id.prevBook), ABOUT(R.string.book_about, R.drawable.ic_info, R.id.about), BOOKS(R.string.reader_books, R.drawable.ic_books, R.id.books),
    AUTO(R.string.auto_title, R.drawable.ic_auto, R.id.auto), SETTINGS(R.string.act_settings, R.drawable.ic_settings, R.id.bookSettings);

    /** Без открытой книги делать нечего. */
    val needsBook get() = this == MARK || this == CONTENTS || this == FIND || this == ABOUT || this == AUTO

    companion object {
        fun join(all: List<BookAct>): String = all.distinct().joinToString(",") { it.name }
        /** Записанное [join]; незнакомое (из версии новее) пропускается. */
        fun parse(s: String): List<BookAct> = s.split(',').mapNotNull { n -> entries.firstOrNull { it.name == n } }.distinct()
    }
}

/** Что стоит в колонтитуле: слева, посередине и справа. */
enum class FootPart(@StringRes val label: Int) {
    TIME(R.string.foot_time), BATTERY(R.string.foot_battery), TITLE(R.string.foot_title), NAME(R.string.foot_name),
    PERCENT(R.string.ps_head_percent), PAGE(R.string.ps_head_page), INSIDE(R.string.ps_head_inside), CHAPTER(R.string.ps_head_chapter), BOOK(R.string.ps_head_book);

    companion object {
        fun join(all: Collection<FootPart>): String = all.distinct().sorted().joinToString(",") { it.name }
        fun parse(s: String): List<FootPart> = s.split(',').mapNotNull { n -> entries.firstOrNull { it.name == n } }.distinct().sorted()
    }
}
enum class FootPlace { BOTTOM, TOP, OFF }
/** Черта между колонтитулом и текстом; у [PROGRESS] прочитанное толще и темнее. */
enum class FootLine { NONE, PLAIN, PROGRESS }

/** Шапка [row] (layout/reader_header) по настройкам: в книге и образцом на экране настроек. */
class HeadBar(private val row: ViewGroup, private val prefs: ReadingPrefs) {
    val number: TextView = row.findViewById(R.id.pageNumber)
    private val tempo: TextView = row.findViewById(R.id.tempo)
    private val timer: TextView = row.findViewById(R.id.timer)
    val picture: View = row.findViewById(R.id.picture)
    private val buttons = BookAct.entries.associateWith { row.findViewById<MaterialButton>(it.id) }
    /** Части номера словами; видны не всегда все ([ReaderRules.headFit]). */
    var parts = emptyList<String>(); private set
    private var size = 0f
    private var chosen = emptyList<BookAct>()

    operator fun get(a: BookAct): MaterialButton = buttons.getValue(a)

    fun style(ink: ColorStateList) {
        val dm = prefs.ctx.resources.displayMetrics   // размер букв настроек шапки не касается
        // со шрифтом системы шапка растет не больше чем на треть: иначе номеру не осталось бы места
        fun px(n: Int): Float { val own = n * dm.density; return if (prefs.headOwn) own else minOf(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, n.toFloat(), dm), own * 21 / 16) }
        size = px(prefs.headSize)
        number.typeface = Typeface.create(Typeface.SANS_SERIF, if (prefs.headBold) Typeface.BOLD else Typeface.NORMAL)
        number.setTextColor(ink)
        for (b in listOf(tempo, timer)) b.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(minOf(prefs.headSize, 16)))
        timer.fontFeatureSettings = "tnum"   // цифры одной ширины: от счета шапка не дергается
        for (b in row.children + timer) if (b is MaterialButton) { b.iconTint = ink; b.setTextColor(ink) }
        arrange()
    }

    /** Выбранные кнопки по порядку. Таймер бывает и под кнопками чтения, тогда здесь его нет. */
    fun arrange() {
        chosen = prefs.headButtons
        for ((a, b) in buttons) if (b.parent === row) b.isVisible = a in chosen
        val want = chosen.map(::get).filter { it.parent === row }
        if (row.children.filter { it in want }.toList() != want) for ((i, b) in want.withIndex()) { row.removeView(b); row.addView(b, FIRST + i) }
        fit()
    }

    fun show(all: List<String>) { parts = all; fit() }

    /** [on] - картинка на странице есть. Значок теснит кнопки: им считать место заново. */
    fun image(on: Boolean) { val see = on && prefs.headImage; if (picture.isVisible != see) { picture.isVisible = see; fit() } }

    /** Остаток таймера на кнопке ([LiveState.timerLeftMs]), короче, если тесно. [page] - самый длинный номер страницы, null - страниц еще нет. */
    fun time(left: Long, seconds: Boolean, page: String?) {
        val ctx = row.context
        // помещается ли, чтобы и номер страницы остался в свою строку обычным шрифтом
        fun roomy(text: String): Boolean {
            if (timer.parent !== row) return true
            fun wide(s: CharSequence) = timer.paint.measureText(s.toString())
            if (page == null) return false
            val need = if (HeadPart.PAGE in prefs.head) wide(page) else parts.take(2).maxOfOrNull(::wide) ?: 0f
            return number.width - number.paddingLeft - number.paddingRight + wide(timer.text) - wide(text) >= need
        }
        val text = when {
            left == TO_MARK.toLong() -> ctx.getString(R.string.reader_timer_mk).takeIf(::roomy) ?: "…"
            left == -1L -> ctx.getString(R.string.reader_timer_ch)
            left < 0 -> ctx.getString(R.string.reader_timer_chs, -left).takeIf(::roomy) ?: "${-left}"
            left == 0L -> ""
            else -> ReaderSheets.timerLeft(ctx, left, seconds).takeIf(::roomy) ?: if (seconds) "${ReaderRules.minutes(left)}" else ReaderRules.clockMin(left)
        }
        if (timer.text.toString() != text) timer.text = text
    }

    /** После новой ширины: сначала кнопки, потом номер. */
    fun fit() { fitButtons(); fitNumber() }

    /** Кнопкам, кроме главных, место есть, пока части номера остаются не мельче двух третей; все, что за ними, есть и в меню. */
    private fun fitButtons() {
        val extra = chosen.filter { it !in MAIN }.map(::get)
        if (extra.isEmpty() || row.width == 0) return
        // Текст таймера уступит сам, до двух цифр. Ширина таймера - счетом, а не с прошлой верстки: текст у него уже мог быть новый, и крайняя
        // кнопка то помещалась, то нет, каждый кадр заново
        val clock = maxOf(timer.minimumWidth.toFloat(), timer.compoundPaddingLeft + timer.compoundPaddingRight + timer.paint.measureText(if (timer.text.isEmpty()) "" else "00"))
        var left = row.width - row.children.filter { it.isVisible && it !== number && it !in extra }.sumOf { (if (it === timer) clock else if (it.width > 0) it.width.toFloat() else it.minimumWidth.toFloat()).toDouble() }.toFloat() - number.paddingLeft - number.paddingRight
        val need = TextPaint(number.paint).apply { textSize = size * 2 / 3 }.let { p -> parts.take(2).maxOfOrNull(p::measureText) ?: 0f }
        for (b in extra) { left -= b.minimumWidth; b.isVisible = left >= need }
    }

    /** Части номера - в две строки, а если и так тесно, мельче: номер посередине не рвется. */
    private fun fitNumber() {
        val room = number.width - number.paddingLeft - number.paddingRight - 1f
        val paint = TextPaint(number.paint)
        val (text, size) = if (room <= 0) parts.take(2).joinToString(" · ") to size else ReaderRules.headFit(parts, room, size) { s, px -> paint.textSize = px; paint.measureText(s) }
        if (number.text.toString() != text) number.text = text
        if (size != number.textSize) number.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
    }

    private companion object {
        /** До кнопок в шапке номер и картинка. */
        const val FIRST = 2
        val MAIN = setOf(BookAct.VOICE, BookAct.TIMER, BookAct.CONTENTS)
    }
}

/** Колонтитул: одна строка мелким и черта между ней и текстом. Размер в dp: ни шрифт системы, ни шрифт книги его не меняют. Нажать можно только
 * середину с названием (setOnClickListener), чтецу его нет: то же говорят шапка, "Где я" и меню книги. */
@SuppressLint("ViewConstructor")
class FootView(ctx: Context, private val prefs: ReadingPrefs) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val ink = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
    private val line = Paint()
    private var color = 0
    private var left = ""; private var mid = ""; private var right = emptyList<String>(); private var done = 0f
    private var midFrom = 0f; private var midTo = 0f
    /** Между ним и краем экрана ничего нет: только тогда нужен отступ. */
    var atEdge = true; set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; style(0) }

    fun style(color: Int) {
        this.color = color
        ink.textSize = prefs.footSize * dp; ink.typeface = Typeface.create(Typeface.SANS_SERIF, if (prefs.footBold) Typeface.BOLD else Typeface.NORMAL)
        requestLayout(); invalidate()
    }

    /** [mid] уступает место числам; [done] - какая доля книги прочитана. */
    fun show(left: String, mid: String, right: List<String>, done: Float) {
        if (left == this.left && mid == this.mid && right == this.right && done == this.done) return
        this.left = left; this.mid = mid; this.right = right; this.done = done
        invalidate()
    }

    private val rule get() = when (prefs.footLine) { FootLine.NONE -> 0f; FootLine.PLAIN -> 1 * dp; FootLine.PROGRESS -> 2 * dp }
    private val edge get() = if (!atEdge) 0f else (if (prefs.footPlace == FootPlace.TOP) prefs.footTop else prefs.footBottom) * dp
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), ceil(edge + rule + 2 * prefs.footPad * dp + ink.fontMetrics.run { descent - ascent }).toInt())

    override fun onDraw(c: Canvas) {
        midTo = 0f
        val top = prefs.footPlace == FootPlace.TOP; val a = 16 * dp; val z = width - 16 * dp; if (z <= a) return
        fun shade(alpha: Int) = color and 0xFFFFFF or (alpha shl 24)
        if (rule > 0) {
            val y = if (top) height - rule else 0f
            line.color = shade(80); c.drawRect(a, y, z, y + rule, line)
            if (prefs.footLine == FootLine.PROGRESS) { line.color = shade(200); c.drawRect(a, y, a + (z - a) * done.coerceIn(0f, 1f), y + rule, line) }
        }
        ink.color = shade(200); ink.textScaleX = 1f
        val gap = 10 * dp; val y = (if (top) edge else rule) + prefs.footPad * dp - ink.fontMetrics.ascent
        val parts = right.toMutableList(); fun nums() = parts.joinToString(" · ")
        fun need() = ink.measureText(left) + (if (left.isEmpty() || parts.isEmpty()) 0f else gap) + ink.measureText(nums())
        while (parts.size > 1 && need() > z - a) parts.removeAt(parts.lastIndex)
        if (need() > z - a) ink.textScaleX = ((z - a) / need()).coerceAtLeast(0.5f)
        c.drawText(left, a, y, ink)
        val r = z - ink.measureText(nums()); c.drawText(nums(), r, y, ink)
        val from = if (left.isEmpty()) a else a + ink.measureText(left) + gap; val room = (if (parts.isEmpty()) z else r - gap) - from
        if (mid.isEmpty() || room < 3 * ink.textSize) return
        val name = TextUtils.ellipsize(mid, ink, room, TextUtils.TruncateAt.END).toString()
        midFrom = if (left.isEmpty()) from else from + (room - ink.measureText(name)) / 2; midTo = midFrom + ink.measureText(name)
        c.drawText(name, midFrom, y, ink)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean = (e.actionMasked != MotionEvent.ACTION_DOWN || e.x in midFrom..midTo) && super.onTouchEvent(e)
}
