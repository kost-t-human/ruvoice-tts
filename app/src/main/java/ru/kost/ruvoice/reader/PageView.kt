package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.Spaces
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.SkipRules
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Зоны касания: левая треть, середина, правая треть. Свайп влево = NEXT, вправо = PREV. */
enum class Zone { PREV, CENTER, NEXT }

/** Толщина черты под читаемым ([Marking.LINE]), dp. */
private const val SENTENCE_LINE = 1.5f
private const val WORD_LINE = 3f

/**
 * Одна страница книги: текст из StaticLayout главы, под ним подсветка предложения и слова, на левом поле полоса
 * "где уснул". BookPages верстается по [textWidth] x [textHeight]. TalkBack видит абзацы страницы и метки сносок
 * и сами сноски, если они внизу страницы, отдельными виртуальными узлами, сама View подписана "Страница N из M".
 */
class PageView(ctx: Context) : View(ctx) {
    private val prefs = ReadingPrefs(ctx)

    /** Книга, из которой берутся layout страниц, номер и картинки. Ставится до [page]. */
    var book: BookPages? = null
        set(v) { if (v !== field) lastFocused = null; field?.onImageLoaded = null; field = v; v?.onImageLoaded = { invalidate() } }

    /**
     * Текущая страница. После BookPages.relayout старый Page недействителен (layoutFor построил бы главу уже по
     * новой ширине, а строки Page от старой): хозяин берет страницу заново через pageAt и присваивает сюда. До этого
     * View рисует старую верстку. Присвоить ту же страницу заново можно, чтобы обновить номер в подписи: фокус TalkBack
     * при этом остается где был. Присвоить другую - ее открыл человек: фокус, стоявший на тексте, переходит на новый.
     */
    var page: Page?
        get() = shown
        set(v) = turn(v, byVoice = false)
    private var shown: Page? = null

    /** Показать страницу. [byVoice]: перелистнул голос, фокус чтеца за ним не идет (стоял на тексте, которого больше нет, -
     * снимается). */
    fun turn(p: Page?, byVoice: Boolean) {
        val old = shown; val oldLayout = chapterLayout
        shown = p
        val b = book
        chapterLayout = if (p != null && b != null) b.layoutFor(p) else null
        contentDescription = p?.let { b?.number(it) }?.let { (n, t) ->
            context.getString(if (b!!.estimated()) R.string.reader_page_about else R.string.reader_page_of, n, t)
        } ?: context.getString(R.string.reader_page)
        val asked = scrolling; val focused = focusedNode ?: passing
        if (p != old) scrolling = null
        val scrolled = asked != null && !byVoice && p != null && p != old
        refresh(moveFocus = !byVoice && (p != old || chapterLayout !== oldLayout), last = scrolled && asked == Zone.PREV)
        // на странице одно украшение: чтецу не на что встать, и "читать далее" кончилось бы на ней
        if (scrolled) { if (nodes.isEmpty() && canTurn(asked!!)) { passing = focused; post { a11y.scroll(asked) } } else tellScrolled() }
        if (byVoice) magnify()
    }

    /** Узел, с которого чтец ушел на страницу без текста: фокус поставит следующая. */
    private var passing: Int? = null
    /** Куда просил листать чтец, пока новая страница не пришла: глава бывает еще не сверстана. */
    private var scrolling: Zone? = null
    /** Когда листал чтец (uptimeMillis), 0 - еще ни разу. */
    var scrolledAt = 0L; private set

    /** Чтец листает сам и ждет этого события с новой страницей до секунды: без него "читать далее" встает. Номер страницы - только точный. */
    private fun tellScrolled() {
        scrolledAt = SystemClock.uptimeMillis()
        if (!context.getSystemService(AccessibilityManager::class.java).isEnabled) return
        @Suppress("DEPRECATION") val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        book?.takeIf { !it.estimated() }?.number(page!!)?.let { (n, all) -> e.fromIndex = n - 1; e.toIndex = n - 1; e.itemCount = all }
        sendAccessibilityEventUnchecked(e)
    }

    /** "Читать далее" и смахивание листают только то, что названо списком или ScrollView. */
    override fun getAccessibilityClassName(): CharSequence = "android.widget.ScrollView"

    /**
     * Заранее записать текст страницы [p] (обычно соседней) в кэш картинок, чтобы перелистывание на нее не ждало
     * формирования глифов. Звать в простое UI-потока после перелистывания (Looper.myQueue().addIdleHandler).
     * Ничего не делает, если layout ее главы еще не готов: синхронно главу не собирает.
     */
    fun prepare(p: Page) {
        if (width == 0) return
        val b = book ?: return
        val c = b.layoutIfReady(p) ?: return
        picture(c, p, theme())
        for (i in p.span.firstPara..p.span.lastPara) c.image(i)?.let { b.bitmap(it) }  // картинки грузятся в фоне
    }

    private fun systemNight() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    /** Тема с учетом "как в системе". */
    private fun theme() = prefs.colors(systemNight())

    var onZone: ((Zone) -> Unit)? = null
    /** Коснулись середины пальцем: true - хозяин сделал свое. Enter и двойной тап чтеца сюда не приходят, это всегда [performClick]. */
    var onTapCenter: () -> Boolean = { false }
    /** Долгое нажатие по тексту; без [onReadHere] и "Читать отсюда" у TalkBack (смещение начала абзаца на странице). */
    var onLongPress: ((offset: Int, x: Float, y: Float) -> Unit)? = null
    /** "Читать отсюда" у TalkBack: смещение начала абзаца на странице. */
    var onReadHere: ((offset: Int) -> Unit)? = null
    var onNote: ((id: String) -> Unit)? = null
    /** Действие TalkBack на узле картинки: открыть ее (просмотр - хозяин). */
    var onImage: ((ImageRef) -> Unit)? = null
    /** Действие TalkBack "Произношение" на абзаце: начало абзаца и сквозные диапазоны его слов на странице. */
    var onPronounce: ((paraStart: Int, words: List<IntRange>) -> Unit)? = null
    /** Действия TalkBack на абзаце: место начала абзаца на странице и конец его куска. [onSkip] предлагается там, где [skips] не пуст. */
    var onLookup: ((paraStart: Int, words: List<IntRange>) -> Unit)? = null
    var lookupName: () -> Int = { R.string.reader_lookup }
    /** Слово в словарике книги; [hasTerms] - он в ней есть. */
    var onTerm: ((paraStart: Int, words: List<IntRange>) -> Unit)? = null
    var hasTerms: () -> Boolean = { false }
    var onCopy: ((from: Int, to: Int) -> Unit)? = null
    var onSigns: ((from: Int, to: Int) -> Unit)? = null
    var onSkip: ((from: Int, to: Int) -> Unit)? = null
    var skips: (from: Int, to: Int) -> Boolean = { _, _ -> false }
    /** Коснулись метки закладки, у TalkBack - действие на абзаце, и закладок в нем может быть несколько. */
    var onMark: ((at: List<Int>) -> Unit)? = null
    /** Щипок закончен: во сколько раз раздвинули пальцы. [pinches] - есть ли сейчас такой жест. */
    var onPinch: ((Float) -> Unit)? = null
    var pinches: () -> Boolean = { false }
    /** Вертикальный свайп по левой или правой кромке (по 10 % ширины): dy в px, вниз положительно. */
    var onEdgeSwipe: ((dy: Float) -> Unit)? = null
    /** Провели по середине страницы сверху вниз (down) или снизу вверх, раз за жест. */
    var onMiddleSwipe: ((down: Boolean) -> Unit)? = null

    @VisibleForTesting internal var chapterLayout: ChapterLayout? = null
    @VisibleForTesting internal var onDrawn: (() -> Unit)? = null
    /** Длительность последнего onDraw (замер в тесте). */
    @VisibleForTesting internal var drawNs = 0L
    /** Сколько раз фокус TalkBack переносился вместе со страницей (решение, даже если фокуса не было). */
    @VisibleForTesting internal var focusMoves = 0
    @VisibleForTesting internal val wordPath = Path()
    @VisibleForTesting internal val sentencePath = Path()
    @VisibleForTesting internal val mutePath = Path()
    private var mute = emptyList<SkipRule>()
    private var sentence: IntRange? = null
    private var word: IntRange? = null
    private var note: Int? = null
    private var sleptRange: IntRange? = null
    internal var sleptRect: RectF? = null; private set

    private val density = resources.displayMetrics.density
    /** Вырез экрана в px (слева, сверху, справа, снизу), прибавляется к полям. */
    private var cutout = Rect()

    /** Хозяин передает вырез из onApplyWindowInsets / setOnApplyWindowInsetsListener (API 28+, ниже выреза нет).
     *  Как и смена полей, вырез применяется только после BookPages.relayout(textWidth, textHeight): хозяин делает его
     *  сразу после setCutout и затем берет страницу через pageAt(anchor) и присваивает в [page]. */
    fun setCutout(insets: WindowInsets?) {
        val dc = if (Build.VERSION.SDK_INT >= 28) insets?.displayCutout else null
        setCutout(dc?.safeInsetLeft ?: 0, dc?.safeInsetTop ?: 0, dc?.safeInsetRight ?: 0, dc?.safeInsetBottom ?: 0)
    }

    fun setCutout(left: Int, top: Int, right: Int, bottom: Int) {
        val r = Rect(left, top, right, bottom)
        if (r == cutout) return
        cutout = r
        pictures.clear(); refresh(moveFocus = false)
    }

    /** Поля текста: боковые marginDp, сверху marginTopDp, снизу marginBottomDp, плюс вырез. Новое поле применяется
     *  только после BookPages.relayout по новым textWidth x textHeight и нового [page]: Page от старой верстки по
     *  ширине не совпадет. */
    val textLeft: Int get() = (prefs.marginDp * density).roundToInt() + cutout.left
    val textRight: Int get() = (prefs.marginDp * density).roundToInt() + cutout.right
    val textTop: Int get() = (prefs.marginTopDp * density).roundToInt() + cutout.top
    val textBottom: Int get() = (prefs.marginBottomDp * density).roundToInt() + cutout.bottom
    val textWidth: Int get() = (width - textLeft - textRight).coerceAtLeast(1)
    val textHeight: Int get() = (height - textTop - textBottom).coerceAtLeast(1)

    /** Строки абзаца [l0, l1) на странице: top/bottom в координатах View, origin - y верха layout абзаца. */
    private class Seg(val para: Int, val l0: Int, val l1: Int, val top: Float, val bottom: Float, val origin: Float)
    /** Узел TalkBack: абзац (note == null), метка сноски или сама сноска внизу ([foot] - длина книги: такие id за концом
     *  текста). [id] от места в книге, а не от порядка на странице: иначе у первого абзаца старой и новой страницы был бы
     *  один id, и ExploreByTouchHelper не сообщил бы чтецу о переходе. */
    private class Node(val seg: Seg, val note: NoteRef?, val bounds: RectF, val text: String, val offset: Int, val foot: Int = 0) {
        val id get() = (offset + foot) * 2 + if (note == null) 0 else 1
    }
    private var segs = emptyList<Seg>()
    private var nodes = emptyList<Node>()
    /** Сноски внизу страницы. */
    @VisibleForTesting internal var feet = emptyList<Foot>(); private set

    /** Краска подсветки: заливка, у темы с контуром (CONTRAST) STROKE. */
    @VisibleForTesting internal val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accents = IntArray(2)

    private val a11y = Helper()

    init {
        isFocusable = true
        isClickable = true
        ViewCompat.setAccessibilityDelegate(this, a11y)
    }

    /** Подсветка: сквозные смещения, IntRange включительно; null - убрать. [note]: голос читает сноску с меткой на этом
     *  месте. Текст страницы при этом не перерисовывается (лежит готовой картинкой), меняются только пути подсветки. */
    fun highlight(sentence: IntRange?, word: IntRange?, note: Int? = null) {
        val next = sentence != this.sentence
        if (next || note != this.note) { this.sentence = sentence; this.note = note; sentences() }
        this.word = word; fill(word, wordPath, WORD_LINE)
        invalidate()
        if (next) magnify()
    }

    /** Что не читается вслух: на странице бледнее. */
    fun muted(rules: List<SkipRule>) { if (rules != mute) { mute = rules; mutes(); invalidate() } }
    /** Что изменили свои строки словарей и правки: пунктир под словом. Чтецу не говорится: источник - в окне "Как читать". */
    fun fixed(at: List<IntRange>) { if (at != fixes) { fixes = at; dots(); invalidate() } }
    private var fixes = emptyList<IntRange>()
    @VisibleForTesting internal val fixPath = Path()
    private val fixPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; pathEffect = DashPathEffect(floatArrayOf(2 * density, 2 * density), 0f) }
    private fun dots() {
        fixPath.reset()
        val c = chapterLayout ?: return
        for (r in fixes) for (s in segs) {
            if (c.image(s.para) != null) continue
            val (a, b) = c.cover(s, r) ?: continue
            val l = c.layouts[s.para]
            for (line in l.getLineForOffset(a)..l.getLineForOffset(b - 1)) {
                val y = s.origin + l.getLineBaseline(line) + 3 * density
                fixPath.moveTo(textLeft + c.x(s.para, line, max(a, l.getLineStart(line))), y)
                fixPath.lineTo(textLeft + c.x(s.para, line, min(b, l.getLineVisibleEnd(line))), y)
            }
        }
    }
    /** Где закладки: метка на правом поле у строки каждой (на левом полоса сна). */
    fun marked(at: List<Int>) { if (at != marks) { marks = at; ribbons(); a11y.invalidateRoot(); invalidate() } }
    private var marks = emptyList<Int>()
    /** Метки страницы: закладка и место рисунка. */
    @VisibleForTesting internal var ribbons = emptyList<Pair<Int, RectF>>(); private set
    private fun ribbons() {
        val c = chapterLayout; val right = (width - cutout.right).toFloat(); val half = 4.5f * density
        // поля нет или оно уже метки: она у самого края, поверх конца строки
        val x = min(right - (textRight - cutout.right) / 2f, right - half)
        ribbons = if (c == null) emptyList() else marks.mapNotNull { m ->
            segs.firstNotNullOfOrNull { s -> c.cover(s, m..m)?.let { (a, _) -> s.origin + c.lineTop(s.para, c.layouts[s.para].getLineForOffset(a)) } }
                ?.let { y -> m to RectF(x - half, y + 2 * density, x + half, y + 16 * density) }
        }
    }
    /** Метка под пальцем: рисунок узкий, а касание - 48 dp от края. */
    private fun ribbonAt(x: Float, y: Float) = ribbons.filter { (_, r) -> x >= width - cutout.right - 48 * density && abs(y - r.centerY()) <= 24 * density }.minByOrNull { (_, r) -> abs(y - r.centerY()) }
    private fun marksOf(n: Node): List<Int> = if (onMark == null || n.note != null) emptyList() else marks.filter { it == n.offset || it in n.offset until end(n) }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbonPath = Path()
    private fun drawRibbons(canvas: Canvas, t: ThemeColors) {
        ribbonPaint.color = mark(t)
        for ((_, r) in ribbons) ribbonPath.run {
            rewind(); moveTo(r.left, r.top); lineTo(r.right, r.top); lineTo(r.right, r.bottom); lineTo(r.centerX(), r.bottom - r.width() / 2); lineTo(r.left, r.bottom); close()
            canvas.drawPath(this, ribbonPaint)
        }
    }
    /** Системная лупа идет за голосом: попросить показать первую строку читаемого. Только что трогали экран - смотрят сами. */
    private fun magnify() {
        val c = chapterLayout ?: return; val r = sentence ?: return
        if (SystemClock.uptimeMillis() - touchedAt < 2000) return
        val s = segs.firstOrNull { c.cover(it, r) != null } ?: return
        val (a, b) = c.cover(s, r)!!; val line = c.layouts[s.para].getLineForOffset(a)
        val rect = RectF(c.x(s.para, line, a), c.lineTop(s.para, line).toFloat(), c.x(s.para, line, min(b, c.layouts[s.para].getLineEnd(line))), c.lineBottom(s.para, line).toFloat())
        rect.offset(textLeft.toFloat(), s.origin)
        requestRectangleOnScreen(Rect().also(rect::roundOut))
    }
    private var touchedAt = -2000L
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { touchedAt = SystemClock.uptimeMillis(); return super.dispatchTouchEvent(e) }

    /** Проспанный кусок: полоса на левом поле напротив его строк на этой странице. */
    fun slept(range: IntRange?) {
        if (range == sleptRange) return
        sleptRange = range
        sleptBar(); invalidate()
    }

    fun offsetAt(x: Float, y: Float): Int? {
        val c = chapterLayout ?: return null
        val s = segs.firstOrNull { y >= it.top && y < it.bottom } ?: return null
        val l = c.layouts[s.para]
        val line = l.getLineForVertical((y - s.origin).toInt()).coerceIn(s.l0, s.l1 - 1)
        return c.modelOffset(s.para, c.offsetAt(s.para, line, x - textLeft))
    }

    /** Часть абзаца на странице: [a, b) в смещениях layout. */
    private fun ChapterLayout.lineRange(s: Seg) = layouts[s.para].getLineStart(s.l0) to layouts[s.para].getLineEnd(s.l1 - 1)

    /** Покрытие диапазона [r] частью абзаца на странице: [a, b) в смещениях layout. IMAGE и SCENE (в модели пустые, в layout
     *  "Иллюстрация" и "* * *") покрыт целиком, если в [r] его para.start. */
    private fun ChapterLayout.cover(s: Seg, r: IntRange): Pair<Int, Int>? {
        val (la, lb) = lineRange(s)
        val p = paras[s.para]
        if (p.kind.stub) return if (p.start in r) la to lb else null
        val a = max(r.first - p.start, la); val b = min(r.last + 1 - p.start, lb)
        return if (a < b) a to b else null
    }

    private fun segsOf(c: ChapterLayout, p: Page): List<Seg> {
        val sp = p.span
        var y = textTop.toFloat()
        val out = ArrayList<Seg>()
        for (i in sp.firstPara..sp.lastPara) {
            val l = c.layouts[i]
            val l0 = if (i == sp.firstPara) sp.firstLine else 0
            val l1 = if (i == sp.lastPara) sp.endLine else l.lineCount
            if (l1 <= l0) continue
            if (out.isNotEmpty() && l0 == 0) y += c.gap
            val origin = y - c.lineTop(i, l0)
            val bottom = origin + c.lineBottom(i, l1 - 1)
            out += Seg(i, l0, l1, y, bottom, origin)
            y = bottom
        }
        return out
    }

    private fun feetOf(c: ChapterLayout, p: Page, s: List<Seg>): List<Foot> =
        if (s.isEmpty()) emptyList() else c.feet(p.span, textTop + textHeight - s.last().bottom.roundToInt())
    private fun rect(f: Foot): RectF {
        val y = (textTop + textHeight + f.top).toFloat()
        return RectF(textLeft.toFloat(), y, (width - textRight).toFloat(), y + f.layout.height)
    }

    private fun node(id: Int) = nodes.firstOrNull { it.id == id }
    /** Абзац страницы с местом [offset] (метки сносок не в счет). */
    private fun paraNode(offset: Int): Node? = page?.takeIf { offset in it.startOffset until it.endOffset }?.let { nodes.lastOrNull { n -> n.note == null && n.offset <= offset } ?: nodes.firstOrNull() }

    /** Перевести фокус чтеца на абзац с местом [offset]: переход по просьбе человека. */
    fun focusAt(offset: Int) { paraNode(offset)?.let { focusTarget = it.offset; a11y.focus(it.id) } }
    /** Вернуть фокус чтеца на узел [id] из [returnNode] (после закрытия окна). */
    fun refocus(id: Int?) { node(id ?: return)?.let { focusTarget = it.offset; a11y.focus(id) } }
    /** Узел под фокусом чтеца, null - фокус не на тексте. */
    val focusedNode: Int? get() = a11y.accessibilityFocusedVirtualViewId.takeIf { it != ExploreByTouchHelper.INVALID_ID }
    /** Абзац, на котором чтец стоял последним, если он еще на странице: место его начала. */
    val examined: Int? get() = lastFocused?.let { node(it) }?.takeIf { it.note == null }?.offset
    private var lastFocused: Int? = null
    /** Куда вернуть фокус чтеца после окна: узел под ним, а если окно открыли из меню - последний, на котором он стоял. */
    val returnNode: Int? get() = focusedNode ?: lastFocused?.takeIf { node(it) != null }

    /** На паузе - читаемое место: первый вход чтеца в текст смахиванием попадает на этот абзац, а не на начало страницы.
     *  После входа сбрасывается. */
    var entry: Int? = null
    private var hoverAt = 0L
    /** Чтец перешел по просьбе человека на другой узел страницы. */
    var onExamine: (() -> Unit)? = null

    /** Куда просили перевести фокус ([focusAt]), даже если чтеца нет. */
    @VisibleForTesting internal var focusTarget: Int? = null
    /** id узлов страницы по порядку обхода. */
    @VisibleForTesting internal val nodeIds: List<Int> get() = nodes.map { it.id }

    /** [last]: чтец листает назад, с первого абзаца он идет на последний абзац прошлой страницы. */
    private fun refresh(moveFocus: Boolean = true, last: Boolean = false) {
        val c = chapterLayout
        val p = page
        segs = if (c == null || p == null) emptyList() else segsOf(c, p)
        feet = if (c == null || p == null) emptyList() else feetOf(c, p, segs)
        nodes = if (c == null) emptyList() else segs.flatMap { s -> nodesOf(c, s) } + feet.map(::nodeOf)
        paths(); sleptBar(); ribbons()
        val focused = focusedNode ?: passing; passing = null
        a11y.invalidateRoot()
        if (moveFocus) focusMoves++
        if (focused != null && node(focused) == null) {  // узла больше нет
            val to = if (moveFocus) paraNode(focused / 2 % (book?.length ?: 0).coerceAtLeast(1)) ?: (if (last) nodes.lastOrNull { it.note == null } else nodes.firstOrNull()) else null
            if (to != null) a11y.focus(to.id) else a11y.clear(focused)
        }
        invalidate()
    }

    private fun nodesOf(c: ChapterLayout, s: Seg): List<Node> {
        val l = c.layouts[s.para]
        val (a, b) = c.lineRange(s)
        val para = c.paras[s.para]
        if (para.kind == ParaKind.SCENE) return emptyList()  // "* * *" чтец прочел бы как "звездочка звездочка"
        if (c.ref(s.para)?.decorative == true) return emptyList()   // украшение и на странице молчит
        val alt = c.ref(s.para)?.spokenAlt().orEmpty()
        val text = if (para.kind == ParaKind.IMAGE) (if (alt.isEmpty()) context.getString(R.string.book_illustration) else context.getString(R.string.reader_image_alt, alt))
            else l.text.subSequence(a, b).toString().replace('\u00A0', ' ').replace(Spaces.HIDDEN.toString(), "").trim()  // их TalkBack читает как символы
        if (text.isEmpty()) return emptyList()
        val out = arrayListOf(Node(s, null, RectF(textLeft.toFloat(), s.top, (width - textRight).toFloat(), s.bottom), text, c.modelOffset(s.para, a)))
        if (para.kind == ParaKind.IMAGE) return out
        val min = 48 * density
        for (nr in para.notes) {
            val la = nr.at - nr.label.length
            if (la < a || la >= b || nr.at > l.text.length) continue
            val line = l.getLineForOffset(la)
            val x0 = c.x(s.para, line, la)
            val x1 = c.x(s.para, line, min(nr.at, l.getLineEnd(line)))
            val r = RectF(min(x0, x1), l.getLineTop(line).toFloat(), max(x0, x1), l.getLineBottom(line).toFloat())
            r.offset(textLeft.toFloat(), s.origin)
            r.inset(-max(0f, (min - r.width()) / 2), -max(0f, (min - r.height()) / 2))
            out += Node(s, nr, r, context.getString(R.string.reader_note, nr.label.filter { it.isLetterOrDigit() }.ifEmpty { nr.label }), para.start + la)
        }
        return out
    }

    private fun nodeOf(f: Foot): Node {
        val number = f.ref.label.filter { it.isLetterOrDigit() }.ifEmpty { f.ref.label }
        val name = if (number.isBlank()) context.getString(R.string.reader_note_title) else context.getString(R.string.reader_note, number)
        return Node(segs.last(), f.ref, rect(f), context.getString(R.string.reader_note_text, name, f.text), f.at, book!!.length)
    }

    private fun paths() {
        sentences(); fill(word, wordPath, WORD_LINE); mutes(); dots()
    }
    /** Для какой подсветки построены пути: черта под строкой - другая фигура. */
    private var marking = Marking.NORMAL

    /** Читаемое предложение, а с ним и сноска внизу, если сейчас звучит она. */
    private fun sentences() {
        fill(sentence, sentencePath, SENTENCE_LINE)
        val at = note ?: return; val c = chapterLayout ?: return
        val p = segs.firstOrNull { at - c.paras[it.para].start in 0..c.paras[it.para].text.length }?.let { c.paras[it.para] } ?: return
        for (f in feet) if (p.notes.any { p.start + it.at == at && it.id == f.ref.id && it.label == f.ref.label }) {
            val r = rect(f)
            if (marking != Marking.LINE) sentencePath.addRect(r, Path.Direction.CW)
            else for (i in 0 until f.layout.lineCount) (r.top + f.layout.getLineBottom(i)).let { sentencePath.addRect(r.left + f.layout.getLineLeft(i), it - SENTENCE_LINE * density, r.left + f.layout.getLineRight(i), it, Path.Direction.CW) }
        }
    }

    private fun mutes() {
        mutePath.reset()
        val c = chapterLayout ?: return; val one = Path()
        for (s in segs) for (r in SkipRules.spans(c.paras[s.para], mute)) c.paras[s.para].start.let { fill(it + r.first..it + r.last, one); mutePath.addPath(one) }
    }

    /** Выделение диапазона только по строкам этой страницы (слово, перенесенное через край, - по куску на каждой). [line] - толщина черты,
     *  dp: ею выделяют, если так настроено; 0 - только закрасить. */
    private fun fill(r: IntRange?, out: Path, line: Float = 0f) {
        out.reset()
        val c = chapterLayout ?: return
        if (r == null) return
        if (line > 0 && marking == Marking.LINE) { underline(c, r, line * density, out); return }
        val tmp = Path()
        for (s in segs) {
            val (a, b) = c.cover(s, r) ?: continue
            val box = c.image(s.para)
            if (box != null) {  // картинка: рамка шириной imagePad вокруг нее (кольцо из двух встречных прямоугольников)
                val ir = imageRect(c, s, box)
                out.addRect(RectF(ir).apply { inset(-c.imagePad.toFloat(), -c.imagePad.toFloat()) }, Path.Direction.CW)
                out.addRect(ir, Path.Direction.CCW)
                continue
            }
            c.selection(s.para, a, b, tmp)
            tmp.offset(textLeft.toFloat(), s.origin)
            out.addPath(tmp)
        }
    }

    /** Черта толщиной [h] под буквами [r], у картинки - под ней. */
    private fun underline(c: ChapterLayout, r: IntRange, h: Float, out: Path) {
        for (s in segs) {
            val (a, b) = c.cover(s, r) ?: continue; val l = c.layouts[s.para]
            val box = c.image(s.para)
            if (box != null) { imageRect(c, s, box).let { out.addRect(it.left, it.bottom, it.right, it.bottom + h, Path.Direction.CW) }; continue }
            for (i in l.getLineForOffset(a)..l.getLineForOffset(b - 1)) {
                val from = max(a, l.getLineStart(i)); val to = min(b, l.getLineVisibleEnd(i)); if (from >= to) continue
                val x0 = c.x(s.para, i, from); val x1 = c.x(s.para, i, to); val y = s.origin + c.inkBottom(s.para, i)
                out.addRect(textLeft + min(x0, x1), y, textLeft + max(x0, x1), y + h, Path.Direction.CW)
            }
        }
    }

    private fun sleptBar() {
        sleptRect = null
        val c = chapterLayout ?: return
        val r = sleptRange ?: return
        var top = Float.MAX_VALUE; var bottom = -1f
        for (s in segs) {
            val l = c.layouts[s.para]
            val (a, b) = c.cover(s, r) ?: continue
            top = min(top, s.origin + c.lineTop(s.para, l.getLineForOffset(a)))
            bottom = max(bottom, s.origin + c.lineBottom(s.para, l.getLineForOffset(b - 1)))
        }
        if (bottom < 0) return
        val x = textLeft / 2f
        sleptRect = RectF(x - 2 * density, top, x + 2 * density, bottom)
    }

    /** Цвет меток сносок и контура: цвет подсветки, доведенный до контраста с фоном (у CONTRAST черный). */
    private fun mark(t: ThemeColors): Int = if (t.outline) t.accent else readableColor(accent(t), t.bg)

    /** Цвет подсветки: пресет prefs.highlightColor, иначе акцент темы (у CONTRAST черный), иначе Material по дню/ночи. У своей темы он свой. */
    private fun accent(t: ThemeColors): Int {
        val preset = HIGHLIGHT_COLORS[prefs.highlightColor]
        if (preset != 0 && prefs.theme != ReaderTheme.OWN) return preset
        if (t.accent != 0) return t.accent
        val night = t.dark
        val i = if (night) 1 else 0
        if (accents[i] == 0) {
            val conf = Configuration(resources.configuration)
            conf.uiMode = (conf.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            val themed = DynamicColors.wrapContextIfAvailable(ContextThemeWrapper(context.createConfigurationContext(conf), R.style.Theme_RuVoice))
            accents[i] = MaterialColors.getColor(themed, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
        }
        return accents[i]
    }

    /** Смена системной темы (SYSTEM) и других параметров: картинки страниц записаны со старыми цветами. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        pictures.clear(); accents.fill(0); invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { pictures.clear(); refresh() }

    /** Текст страницы, записанный один раз: смена подсвеченного слова и перелистывание на заготовленную страницу не
     *  формируют глифы заново. Ключ: layout главы (новый после relayout), страница, цвета текста и меток сносок (смена темы или цвета подсветки), размер. */
    private data class PicKey(val c: ChapterLayout, val p: Page, val text: Int, val acc: Int, val w: Int, val h: Int)
    private val pictures = LinkedHashMap<PicKey, Picture>(4, 0.75f, true)  // порядок доступа: вытесняется давняя

    private fun picture(c: ChapterLayout, p: Page, t: ThemeColors): Picture {
        val acc = mark(t)
        val text = t.text
        val key = PicKey(c, p, text, acc, width, height)
        pictures[key]?.let { return it }
        val pic = Picture()
        val canvas = pic.beginRecording(width, height)
        val here = p == page && c === chapterLayout
        val lines = if (here) segs else segsOf(c, p)
        for (s in lines) {
            if (c.image(s.para) != null) continue  // картинка или ее заглушка рисуется в onDraw: Picture не ждет загрузки
            val l = c.layouts[s.para]
            l.paint.color = text; l.paint.linkColor = acc
            canvas.save()
            // при межстрочном < 1 выносные последней строки ниже s.bottom (запас на странице под них есть, см. pages)
            canvas.clipRect(0f, s.top, width.toFloat(), max(s.bottom, s.origin + c.inkBottom(s.para, s.l1 - 1)))
            canvas.translate(textLeft.toFloat(), s.origin)
            l.draw(canvas)
            canvas.restore()
        }
        val notes = if (here) feet else feetOf(c, p, lines)
        notes.firstOrNull()?.let {
            val y = rect(it).top - c.ruleUp
            rulePaint.color = text
            canvas.drawRect(textLeft.toFloat(), y - rulePx, textLeft + textWidth / 3f, y, rulePaint)
        }
        for (f in notes) {
            f.layout.paint.color = text; f.layout.paint.linkColor = acc
            canvas.save(); canvas.translate(textLeft.toFloat(), rect(f).top); f.layout.draw(canvas); canvas.restore()
        }
        pic.endRecording()
        pictures[key] = pic
        while (pictures.size > 3) pictures.remove(pictures.keys.first())  // текущая и две соседние
        return pic
    }

    private val rulePaint = Paint()
    private val rulePx = density.coerceAtLeast(1f)

    /** Место картинки в блоке: по центру ширины текста, imagePad от верха блока. */
    private fun imageRect(c: ChapterLayout, s: Seg, b: ImageBox): RectF {
        val x = (textLeft + (textWidth - b.w) / 2).toFloat(); val y = s.origin + c.imagePad
        return RectF(x, y, x + b.w, y + b.h)
    }

    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    /** Сколько раз вместо картинки рисовалась заглушка (замер в тесте). */
    @VisibleForTesting internal var placeholdersDrawn = 0

    /** Картинки текущей страницы; не загруженная (или не декодируемая) - рамка с подписью "Иллюстрация" того же размера,
     *  загрузка в фоне, по готовности BookPages.onImageLoaded перерисует. */
    private fun drawImages(canvas: Canvas, c: ChapterLayout, t: ThemeColors) {
        for (s in segs) {
            val box = c.image(s.para) ?: continue
            val r = imageRect(c, s, box)
            val bmp = book?.bitmap(box)
            if (bmp != null) {
                val dim = t.dark && prefs.dimImagesAtNight  // 85 % на темном фоне
                val clear = t.dark && bmp.hasAlpha()  // под прозрачной светлая бумага: черные линии на черном не видны
                if (clear) { framePaint.style = Paint.Style.FILL; framePaint.color = if (dim) 0xFFD9D9D9.toInt() else Color.WHITE; canvas.drawRect(r, framePaint); framePaint.style = Paint.Style.STROKE }
                imagePaint.alpha = if (dim && !clear) 217 else 255
                imagePaint.colorFilter = if (dim && clear) LightingColorFilter(0xFFD9D9D9.toInt(), 0) else null
                canvas.drawBitmap(bmp, null, r, imagePaint)
                continue
            }
            placeholdersDrawn++
            framePaint.color = ColorUtils.setAlphaComponent(t.text, 96); framePaint.strokeWidth = density
            canvas.drawRect(r, framePaint)
            val l = c.layouts[s.para]
            l.paint.color = t.text
            canvas.save(); canvas.translate(textLeft.toFloat(), r.centerY() - l.height / 2f); l.draw(canvas); canvas.restore()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t0 = System.nanoTime()
        val t = theme()
        canvas.drawColor(t.bg)
        val c = chapterLayout
        val p = page
        if (c != null && p != null) {
            val acc = accent(t)
            fun pale() { if (!mutePath.isEmpty) { fill.style = Paint.Style.FILL; fill.color = ColorUtils.setAlphaComponent(t.bg, 115); canvas.drawPath(mutePath, fill) } }   // 45 %: текст еще разборчив
            val m = prefs.marking; if (m != marking) { marking = m; paths() }
            /** Рамка (или черта, она уже фигурой) поверх текста: предложение и слово толщиной в dp. */
            fun frame(sentence: Float, word: Float) {
                fill.style = if (m == Marking.LINE) Paint.Style.FILL else Paint.Style.STROKE; fill.color = mark(t)
                fill.strokeWidth = sentence * density; if (prefs.highlight) canvas.drawPath(sentencePath, fill)
                fill.strokeWidth = word * density; canvas.drawPath(wordPath, fill)
            }
            if (t.outline) {  // подсветка рамкой, без полупрозрачной заливки (серого)
                canvas.drawPicture(picture(c, p, t)); drawImages(canvas, c, t); pale()
                frame(1.5f * m.thick, 3f * m.thick)
                fill.style = Paint.Style.FILL
                sleptRect?.let { fill.color = mark(t); canvas.drawRect(it, fill) }
                fill.style = Paint.Style.STROKE
            } else {
                fill.style = Paint.Style.FILL
                fill.color = ColorUtils.setAlphaComponent(acc, m.sentence); if (prefs.highlight) canvas.drawPath(sentencePath, fill)
                fill.color = ColorUtils.setAlphaComponent(acc, m.word); canvas.drawPath(wordPath, fill)
                canvas.drawPicture(picture(c, p, t)); drawImages(canvas, c, t); pale()
                if (m == Marking.STRONG || m == Marking.LINE) { frame(1f, 2f); fill.style = Paint.Style.FILL }
                sleptRect?.let { fill.color = ColorUtils.setAlphaComponent(acc, 128); canvas.drawRect(it, fill) }  // 50 %
            }
            if (!fixPath.isEmpty) { fixPaint.color = mark(t); canvas.drawPath(fixPath, fixPaint) }
            drawRibbons(canvas, t)
        }
        drawNs = System.nanoTime() - t0
        onDrawn?.invoke()
    }

    /** Метка или сноска внизу; место касания у метки больше ее самой и заходит на сноску под ней и на соседнюю метку: из меток ближняя. */
    private fun noteAt(x: Float, y: Float): Node? = nodes.filter { it.note != null && it.bounds.contains(x, y) }.let { n ->
        n.firstOrNull { it.foot > 0 } ?: n.minByOrNull { hypot(it.bounds.centerX() - x, it.bounds.centerY() - y) } }

    private fun tap(x: Float, y: Float) {
        val n = noteAt(x, y)
        ribbonAt(x, y)?.takeIf { (_, r) -> n == null || abs(r.centerY() - y) + abs(r.centerX() - x) < abs(n.bounds.centerY() - y) + abs(n.bounds.centerX() - x) }?.let { onMark?.invoke(listOf(it.first)); return }
        n?.let { onNote?.invoke(it.note!!.id); return }
        val edge = width / prefs.tapEdge.toFloat(); val left = x < edge
        if (left || x > width - edge) return when (prefs.tapSides) {
            TapSides.TURN -> onZone?.invoke(if (left == prefs.tapZonesMirrored) Zone.NEXT else Zone.PREV) ?: Unit
            TapSides.FORWARD -> onZone?.invoke(Zone.NEXT) ?: Unit
            TapSides.NOTHING -> {}
        }
        // середина по картинке открывает ее; по бокам картинки листание как везде (картинка во всю ширину
        // иначе отняла бы зоны листания у целой страницы)
        val image = imageAt(x, y)
        if (image != null && onImage != null) onImage!!(image) else if (!onTapCenter()) performClick()
    }

    /** Есть ли куда листать: на краю книги чтецу листание не предлагается. */
    private fun canTurn(z: Zone): Boolean { val p = page ?: return false; val b = book ?: return false; return if (z == Zone.NEXT) p.endOffset < b.length else p.startOffset > 0 }

    private fun imageAt(x: Float, y: Float): ImageRef? {
        val c = chapterLayout ?: return null
        return segs.firstNotNullOfOrNull { s -> c.image(s.para)?.takeIf { imageRect(c, s, it).contains(x, y) }?.ref }
    }

    /** Клик по странице (касание середины, Enter, двойной тап TalkBack по самой странице) - зона CENTER. */
    override fun performClick(): Boolean {
        super.performClick()
        onZone?.invoke(Zone.CENTER)
        return true
    }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        var edge = false
        var lit = false     // яркость у этого края не выключена ([ReadingPrefs.edgeLight])
        var swiped = false  // в этом жесте уже меняли яркость или прятали кнопки: fling не листает
        override fun onDown(e: MotionEvent): Boolean {
            // полоса под палец, а не под край стекла: 10 % ширины телефона - 6 мм, мимо них попадали через раз
            val strip = max(width * 0.1f, min(64 * density, width * 0.2f))
            val left = e.x < strip
            edge = left || e.x > width - strip; swiped = false
            lit = edge && when (prefs.edgeLight) { EdgeLight.BOTH -> true; EdgeLight.LEFT -> left; EdgeLight.RIGHT -> !left; EdgeLight.NONE -> false }
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(e.x, e.y); return true }
        override fun onLongPress(e: MotionEvent) { offsetAt(e.x, e.y)?.let { onLongPress?.invoke(it, e.x, e.y) } }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            // начатое ведут до конца: большой палец идет дугой, и вбок уходит больше, чем вниз
            if (lit && e1 != null && (swiped || abs(e2.y - e1.y) > abs(e2.x - e1.x))) onEdgeSwipe?.let { swiped = true; it(-dy) }
            // только явно вертикальное движение: листают часто наискось
            else if (!edge && !swiped && e1 != null && (e2.y - e1.y).let { abs(it) >= 64 * density && abs(it) > 2 * abs(e2.x - e1.x) }) onMiddleSwipe?.let { swiped = true; it(e2.y > e1.y) }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (swiped || abs(vx) <= abs(vy)) return false
            onZone?.invoke(if (vx < 0) Zone.NEXT else Zone.PREV)
            return true
        }
    }).apply { setOnDoubleTapListener(null) }  // иначе второй быстрый тап (листают подряд) уходит в onDoubleTap и теряется

    @SuppressLint("ClickableViewAccessibility")  // клик идет через tap -> performClick
    override fun onTouchEvent(e: MotionEvent): Boolean = pinch(e) || gestures.onTouchEvent(e)

    /** Между пальцами в начале щипка, px; 0 - щипка нет, -1 - палец уже сняли, ждем остальные. */
    private var apart = 0f
    /** Второй палец отменяет все, что начал первый: касание, долгое нажатие, листание, яркость. */
    private fun pinch(e: MotionEvent): Boolean {
        fun span() = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)).coerceAtLeast(24 * density)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) apart = 0f
        if (apart == 0f) {
            if (e.actionMasked != MotionEvent.ACTION_POINTER_DOWN || !pinches()) return false
            apart = span()
            MotionEvent.obtain(e).run { action = MotionEvent.ACTION_CANCEL; gestures.onTouchEvent(this); recycle() }
        } else if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && apart > 0) {
            // третий палец - уже не щипок
            val by = if (e.pointerCount == 2) span() / apart else 1f
            apart = -1f; onPinch?.invoke(by)
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val z = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> Zone.PREV
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> Zone.NEXT
            else -> return super.onKeyDown(keyCode, event)
        }
        onZone?.invoke(z)
        return true
    }

    override fun dispatchHoverEvent(e: MotionEvent): Boolean { hoverAt = e.eventTime; return a11y.dispatchHoverEvent(e) || super.dispatchHoverEvent(e) }

    override fun onFocusChanged(gain: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(gain, direction, previous)
        a11y.onFocusChanged(gain, direction, previous)
    }

    private fun words(n: Node): List<IntRange> {
        val c = chapterLayout ?: return emptyList()
        val para = c.paras[n.seg.para]
        val (a, b) = c.lineRange(n.seg)
        return Pronounce.WORD.findAll(para.text).filter { it.range.first in a until b }
            .map { para.start + it.range.first..para.start + it.range.last }.toList()
    }

    /** Конец куска абзаца на странице. */
    private fun end(n: Node): Int = chapterLayout?.let { c -> val p = c.paras[n.seg.para]; p.start + min(c.lineRange(n.seg).second, p.text.length) } ?: n.offset

    /** Картинка узла абзаца, если она есть в книге (иначе клик - "Читать отсюда"). */
    private fun imageOf(n: Node): ImageRef? = if (n.note != null) null else chapterLayout?.ref(n.seg.para)?.takeIf { it.key.isNotEmpty() }

    private inner class Helper : ExploreByTouchHelper(this) {
        private val nodesOf get() = super.getAccessibilityNodeProvider(this@PageView)
        fun focus(id: Int) { lastFocused = id; nodesOf?.performAction(id, AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS, null) }
        fun clear(id: Int) { nodesOf?.performAction(id, AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null) }

        private val provider = object : AccessibilityNodeProviderCompat() {
            // абзаца прошлой страницы больше нет: приняв пустышку помощника за живой узел, TalkBack листает второй раз подряд
            override fun createAccessibilityNodeInfo(id: Int) = if (id != HOST_VIEW_ID && node(id) == null) null else nodesOf?.createAccessibilityNodeInfo(id)
            override fun findFocus(focus: Int) = nodesOf?.findFocus(focus)
            override fun performAction(id: Int, action: Int, args: Bundle?): Boolean {
                if (action != AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS || node(id) == null) return nodesOf?.performAction(id, action, args) == true
                val to = enter(id)
                entry = null; lastFocused = to
                onExamine?.invoke()
                return nodesOf?.performAction(to, action, args) == true
            }
        }
        override fun getAccessibilityNodeProvider(host: View): AccessibilityNodeProviderCompat = provider

        /** Чтец входит в текст смахиванием (с края страницы, фокус был не на тексте, палец по ней не водил) - на [entry]. */
        private fun enter(id: Int): Int {
            val at = entry ?: return id
            // к сноске или картинке обычно ведет прямой переход чтеца по кнопкам: их не подменять
            if (node(id)?.let { it.note != null && it.foot == 0 || imageOf(it) != null } != false) return id
            val edge = id == nodes.first().id || id == nodes.last().id
            return if (!edge || focusedNode != null || SystemClock.uptimeMillis() - hoverAt < 1000) id else paraNode(at)?.id ?: id
        }

        // Листание для TalkBack/Jieshuo: при исследовании касанием зон нет, двойной тап по абзацу = "Читать отсюда".
        override fun onPopulateNodeForHost(node: AccessibilityNodeInfoCompat) {
            node.isScrollable = canTurn(Zone.NEXT) || canTurn(Zone.PREV)
            if (canTurn(Zone.NEXT)) node.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)
            if (canTurn(Zone.PREV)) node.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD)
        }

        fun scroll(z: Zone): Boolean {
            if (!canTurn(z)) return false
            scrolling = z; scrolledAt = SystemClock.uptimeMillis()
            onZone?.invoke(z)
            return true
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> scroll(Zone.NEXT)
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> scroll(Zone.PREV)
            else -> super.performAccessibilityAction(host, action, args)
        }

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            return (noteAt(x, y) ?: nodes.firstOrNull { it.bounds.contains(x, y) })?.id ?: INVALID_ID
        }

        override fun getVisibleVirtualViews(ids: MutableList<Int>) { nodes.mapTo(ids) { it.id } }

        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            val n = node(id)
            if (n == null) { node.contentDescription = ""; node.setBoundsInParent(Rect(0, 0, 1, 1)); return }
            node.setBoundsInParent(Rect().also { n.bounds.roundOut(it) })
            node.isClickable = true
            if (n.note != null) {
                node.contentDescription = n.text
                node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
                return
            }
            node.text = n.text
            node.addAction(AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK,
                context.getString(if (imageOf(n) != null) R.string.reader_open_image else R.string.reader_read_from_here)))
            val kind = chapterLayout?.paras?.get(n.seg.para)?.kind
            val said = ArrayList<Int>()
            if (marksOf(n).isNotEmpty()) { said += R.string.reader_mark_here; node.addAction(AccessibilityActionCompat(R.id.reader_mark_note, context.getString(R.string.reader_mark_note))) }
            if (kind != ParaKind.IMAGE) {
                fun act(id: Int, name: Int, on: Boolean) { if (on) node.addAction(AccessibilityActionCompat(id, context.getString(name))) }
                act(R.id.reader_pronounce, R.string.reader_pronounce, onPronounce != null)
                act(R.id.reader_lookup, lookupName(), onLookup != null)
                act(R.id.reader_term, R.string.reader_term, hasTerms())
                act(R.id.reader_copy, R.string.reader_copy, onCopy != null)
                act(R.id.reader_signs, R.string.reader_signs, onSigns != null && prefs.spellWord)
                act(R.id.reader_skip, R.string.reader_skip, onSkip != null && skips(n.offset, end(n)))
                val p = chapterLayout!!.paras[n.seg.para]
                if (SkipRules.spans(p, mute).any { it.first <= n.offset - p.start && it.last >= end(n) - p.start - 1 }) said += R.string.reader_muted
            }
            else if (imageOf(n) != null) node.addAction(AccessibilityActionCompat(R.id.reader_read_here, context.getString(R.string.reader_read_from_here)))
            if (said.isNotEmpty()) node.stateDescription = said.joinToString(", ", transform = context::getString)
            node.isHeading = kind == ParaKind.TITLE || kind == ParaKind.SUBTITLE
        }

        override fun onPerformActionForVirtualView(id: Int, action: Int, args: Bundle?): Boolean {
            val n = node(id) ?: return false
            when {
                action == AccessibilityNodeInfoCompat.ACTION_CLICK && n.note != null -> onNote?.invoke(n.note.id)
                action == AccessibilityNodeInfoCompat.ACTION_CLICK && imageOf(n) != null -> onImage?.invoke(imageOf(n)!!)
                action == AccessibilityNodeInfoCompat.ACTION_CLICK || (action == R.id.reader_read_here && n.note == null) ->
                    onReadHere?.invoke(n.offset) ?: onLongPress?.invoke(n.offset, n.bounds.centerX(), n.bounds.centerY())
                action == R.id.reader_pronounce && n.note == null ->
                    onPronounce?.invoke(chapterLayout?.paras?.get(n.seg.para)?.start ?: return false, words(n))
                action == R.id.reader_lookup && n.note == null -> onLookup?.invoke(chapterLayout?.paras?.get(n.seg.para)?.start ?: return false, words(n))
                action == R.id.reader_term && n.note == null -> onTerm?.invoke(chapterLayout?.paras?.get(n.seg.para)?.start ?: return false, words(n))
                action == R.id.reader_copy && n.note == null -> onCopy?.invoke(n.offset, end(n))
                action == R.id.reader_signs && n.note == null -> onSigns?.invoke(n.offset, end(n))
                action == R.id.reader_skip && n.note == null -> onSkip?.invoke(n.offset, end(n))
                action == R.id.reader_mark_note && marksOf(n).isNotEmpty() -> onMark?.invoke(marksOf(n))
                else -> return false
            }
            return true
        }
    }

}
