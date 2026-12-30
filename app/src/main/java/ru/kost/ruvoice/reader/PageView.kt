package ru.kost.ruvoice.reader

import android.graphics.PointF
import ru.kost.ruvoice.book.Spaces
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.annotation.VisibleForTesting
import androidx.core.animation.doOnEnd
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Зоны касания: левая треть, середина, правая треть. Свайп влево = NEXT, вправо = PREV. */
enum class Zone { PREV, CENTER, NEXT }

/** Толщина черты под читаемым ([Marking.LINE]), dp. */
private const val SENTENCE_LINE = 1.5f
private const val WORD_LINE = 3f
/** По сколько строк записан текст свитка. */
private const val BLOCK = 16
private const val FAR = 10_000_000

/**
 * Одна страница книги: текст из StaticLayout главы, под ним подсветка предложения и слова, на левом поле полоса
 * "где уснул". BookPages верстается по [textWidth] x [textHeight]. TalkBack видит абзацы страницы и метки сносок
 * и сами сноски, если они внизу страницы, отдельными виртуальными узлами, сама View подписана "Страница N из M".
 *
 * Свитком ([scroll]) страниц нет: строки ([segs]), узлы и подсветка построены для окна в три экрана в его координатах, и едет
 * только холст ([drift]). [page] тогда - целиком видимые строки.
 */
class PageView(ctx: Context) : View(ctx) {
    private val prefs = ReadingPrefs(ctx)

    /** Свиток вместо страниц. Ставит хозяин до [book], вместе с [BookPages.flow]. */
    var scroll = false

    /** Книга, из которой берутся layout страниц, номер и картинки. Ставится до [page]. */
    var book: BookPages? = null
        set(v) { if (v !== field) { lastFocused = null; blocks.clear() }; if (v?.doc !== field?.doc) deselect(); field?.onImageLoaded = null; field = v; v?.onImageLoaded = { invalidate() } }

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
        if (scroll) { if (p != null) reveal(p.startOffset, byVoice) else { stop(); shown = null; chapterLayout = null; refresh(moveFocus = false); describe() }; return }
        val old = shown; val oldLayout = chapterLayout
        val motion = if (p == old) null else flipping(p, byVoice).also { dropFlip() }   // прежняя страница - пока она еще здесь
        shown = p
        val b = book
        chapterLayout = if (p != null && b != null) b.layoutFor(p) else null
        describe()
        val asked = scrolling; val focused = focusedNode ?: passing
        if (p != old) scrolling = null
        val scrolled = asked != null && !byVoice && p != null && p != old
        refresh(moveFocus = !byVoice && (p != old || chapterLayout !== oldLayout), last = scrolled && asked == Zone.PREV)
        // на странице одно украшение: чтецу не на что встать, и "читать далее" кончилось бы на ней
        if (scrolled) { if (nodes.isEmpty() && canTurn(asked!!)) { passing = focused; post { a11y.scroll(asked) } } else tellScrolled() }
        if (byVoice) magnify()
        if (motion != null) { flip = motion; if (!motion.finger) run(motion, 1f) }
    }

    /** Подпись: номер страницы мог появиться или стать точным. */
    fun describe() {
        val b = book
        val name = shown?.let { b?.number(it) }?.let { (n, t) ->
            context.getString(if (b!!.estimated()) R.string.reader_page_about else R.string.reader_page_of, n, t)
        } ?: context.getString(R.string.reader_page)
        if (contentDescription != name) contentDescription = name
    }

    /** Узел, с которого чтец ушел на страницу без текста: фокус поставит следующая. */
    private var passing: Int? = null
    /** Куда просил листать чтец, пока новая страница не пришла: глава бывает еще не сверстана. */
    private var scrolling: Zone? = null
    /** Когда листал чтец (uptimeMillis), 0 - еще ни разу. */
    var scrolledAt = 0L; private set

    /** Чтец листает сам и ждет этого события с новой страницей до секунды: без него "читать далее" встает. Номер страницы - только точный. */
    private fun tellScrolled(at: Long = SystemClock.uptimeMillis()) {
        scrolledAt = at
        if (!context.getSystemService(AccessibilityManager::class.java).isEnabled) return
        @Suppress("DEPRECATION") val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        book?.takeIf { !it.estimated() }?.let { b -> page?.let(b::number) }?.let { (n, all) -> e.fromIndex = n - 1; e.toIndex = n - 1; e.itemCount = all }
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
        if (scroll) { theme().let { t -> eachBlock(drift - height, drift + 2 * height) { s, n -> block(s, n, t) } }; for (s in segs) s.c.image(s.para)?.let { book?.bitmap(it) }; return }
        if (flip != null) { later = book?.layoutIfReady(p)?.let { p to it }; return }   // верстка строк заняла бы главный поток посреди движения
        val b = book ?: return
        val c = b.layoutIfReady(p) ?: return
        picture(c, p, theme())
        for (i in p.span.firstPara..p.span.lastPara) c.image(i)?.let { b.bitmap(it) }  // картинки грузятся в фоне
    }

    /** По приложению, а не по экрану: меню и окна книги бывают другой яркости, чем страница (UiLook.Set.always). */
    private fun systemNight() = context.systemNight()
    /** Тема с учетом "как в системе". */
    private fun theme() = prefs.colors(systemNight())

    var onZone: ((Zone) -> Unit)? = null
    /** Коснулись середины пальцем: true - хозяин сделал свое. Enter и двойной тап чтеца сюда не приходят, это всегда [performClick]. */
    var onTapCenter: (x: Float, y: Float) -> Boolean = { _, _ -> false }
    /** Коснулись самого верха страницы: true - хозяин сделал свое. */
    var onTop: () -> Boolean = { false }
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
    /** Коротко коснулись двумя пальцами. [twoTaps] - есть ли сейчас такой жест. */
    var onTwoTap: (() -> Unit)? = null
    var twoTaps: () -> Boolean = { false }
    /** Слова коснулись дважды. [doubleTaps] - есть ли сейчас такой жест: тогда касание текста ждет второго. */
    var onDoubleTap: ((offset: Int, x: Float, y: Float) -> Unit)? = null
    var doubleTaps: () -> Boolean = { false }
    /** Вертикальный свайп по левой или правой кромке (по 10 % ширины): dy в px, вниз положительно. */
    /** Касание полосы с быстрым меню ([TapBand.QUICK]). */
    var onQuick: (() -> Unit)? = null
    /** Касание полосы, которая сворачивает книгу ([TapBand.AWAY]). */
    var onAway: (() -> Unit)? = null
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
    private var timerAt: Int? = null
    internal var timerRect: RectF? = null; private set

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
    private class Seg(val c: ChapterLayout, val para: Int, val l0: Int, val l1: Int, val top: Float, val bottom: Float, val origin: Float)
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
        for (r in fixes) for (s in segs) {
            val c = s.c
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
        val right = (width - cutout.right).toFloat(); val half = 4.5f * density
        // поля нет или оно уже метки: она у самого края, поверх конца строки
        val x = min(right - (textRight - cutout.right) / 2f, right - half)
        ribbons = marks.mapNotNull { m ->
            segs.firstNotNullOfOrNull { s -> s.c.cover(s, m..m)?.let { (a, _) -> s.origin + s.c.lineTop(s.para, s.c.layouts[s.para].getLineForOffset(a)) } }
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
        val r = sentence ?: return
        if (SystemClock.uptimeMillis() - touchedAt < 2000) return
        val s = segs.firstOrNull { it.c.cover(it, r) != null } ?: return; val c = s.c
        val (a, b) = c.cover(s, r)!!; val line = c.layouts[s.para].getLineForOffset(a)
        val rect = RectF(c.x(s.para, line, a), c.lineTop(s.para, line).toFloat(), c.x(s.para, line, min(b, c.layouts[s.para].getLineEnd(line))), c.lineBottom(s.para, line).toFloat())
        rect.offset(textLeft.toFloat(), s.origin - drift)
        requestRectangleOnScreen(Rect().also(rect::roundOut))
    }
    private var touchedAt = -2000L
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { touchedAt = SystemClock.uptimeMillis(); return super.dispatchTouchEvent(e) }

    /** Проспанный кусок: полоса на левом поле напротив его строк на этой странице. [timer] - где завели таймер: у этой строки метка
     * шире и ярче. */
    fun slept(range: IntRange?, timer: Int?) {
        if (range == sleptRange && timer == timerAt) return
        sleptRange = range; timerAt = timer
        sleptBar(); invalidate()
    }

    /** Место в книге, если касание легло на строку, а не на поле и не за ее конец. */
    fun textAt(x: Float, y: Float): Int? {
        val s = segs.firstOrNull { y + drift >= it.top && y + drift < it.bottom } ?: return null; val l = s.c.layouts[s.para]
        val line = l.getLineForVertical((y + drift - s.origin).toInt()).coerceIn(s.l0, s.l1 - 1); val near = 8 * density
        return if (x - textLeft in l.getLineLeft(line) - near..l.getLineRight(line) + near) offsetAt(x, y) else null
    }

    fun offsetAt(x: Float, y: Float): Int? {
        val at = y + drift
        val s = segs.firstOrNull { at >= it.top && at < it.bottom } ?: return null; val c = s.c
        val l = c.layouts[s.para]
        val line = l.getLineForVertical((at - s.origin).toInt()).coerceIn(s.l0, s.l1 - 1)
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
            if (out.isNotEmpty() && l0 == 0) y += c.gaps[i]
            val origin = y - c.lineTop(i, l0)
            val bottom = origin + c.lineBottom(i, l1 - 1)
            out += Seg(c, i, l0, l1, y, bottom, origin)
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

    private fun node(id: Int) = nodes.firstOrNull { it.id == id && seen(it) }
    /** Узел на экране: в окне свитка их больше. */
    private fun seen(n: Node) = !scroll || n.bounds.bottom > drift && n.bounds.top < drift + height
    /** Абзац страницы с местом [offset] (метки сносок не в счет). */
    private fun paraNode(offset: Int): Node? = page?.takeIf { offset in it.startOffset until it.endOffset }?.let { nodes.lastOrNull { n -> n.note == null && n.offset <= offset && seen(n) } ?: nodes.firstOrNull(::seen) }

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
    @VisibleForTesting internal val nodeIds: List<Int> get() = nodes.filter(::seen).map { it.id }

    /** [last]: чтец листает назад, с первого абзаца он идет на последний абзац прошлой страницы. */
    private fun refresh(moveFocus: Boolean = true, last: Boolean = false) {
        if (scroll) { build(); refocus(moveFocus, last); invalidate(); return }
        val c = chapterLayout
        val p = page
        segs = if (c == null || p == null) emptyList() else segsOf(c, p)
        feet = if (c == null || p == null) emptyList() else feetOf(c, p, segs)
        nodes = segs.flatMap(::nodesOf) + feet.map(::nodeOf)
        paths(); sleptBar(); ribbons()
        refocus(moveFocus, last)
        invalidate()
        if (leading) lead() else reselect()
    }

    /** Узлы сменились: фокус чтеца стоял на том, которого больше нет, - на новый, если страницу сменил человек. */
    private fun refocus(moveFocus: Boolean, last: Boolean) {
        val focused = focusedNode ?: passing; passing = null
        a11y.invalidateRoot()
        if (moveFocus) focusMoves++
        if (focused != null && node(focused) == null) {  // узла больше нет
            val to = if (moveFocus) paraNode(focused / 2 % (book?.length ?: 0).coerceAtLeast(1)) ?: (if (last) nodes.lastOrNull { it.note == null && seen(it) } else nodes.firstOrNull(::seen)) else null
            if (to != null) a11y.focus(to.id) else a11y.clear(focused)
        }
    }

    /** Часть абзаца в его узле: на странице - что на ней, в свитке он целиком, иначе узел менялся бы, пока едет. */
    private fun nodeRange(s: Seg) = if (scroll) 0 to s.c.layouts[s.para].text.length else s.c.lineRange(s)
    private fun nodesOf(s: Seg): List<Node> {
        val c = s.c; val l = c.layouts[s.para]
        val (a, b) = nodeRange(s)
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
        sentences(); fill(word, wordPath, WORD_LINE); mutes(); dots(); fill(selection, selectPath)
    }
    /** Для какой подсветки построены пути: черта под строкой - другая фигура. */
    private var marking = Marking.NORMAL

    /** Читаемое предложение, а с ним и сноска внизу, если сейчас звучит она. */
    private fun sentences() {
        fill(sentence, sentencePath, SENTENCE_LINE)
        val at = note ?: return
        val p = segs.map { it.c.paras[it.para] }.firstOrNull { at - it.start in 0..it.text.length } ?: return
        for (f in feet) if (p.notes.any { p.start + it.at == at && it.id == f.ref.id && it.label == f.ref.label }) {
            val r = rect(f)
            if (marking != Marking.LINE) sentencePath.addRect(r, Path.Direction.CW)
            else for (i in 0 until f.layout.lineCount) (r.top + f.layout.getLineBottom(i)).let { sentencePath.addRect(r.left + f.layout.getLineLeft(i), it - SENTENCE_LINE * density, r.left + f.layout.getLineRight(i), it, Path.Direction.CW) }
        }
    }

    private fun mutes() {
        mutePath.reset()
        val one = Path()
        for (s in segs) for (r in SkipRules.spans(s.c.paras[s.para], mute)) s.c.paras[s.para].start.let { fill(it + r.first..it + r.last, one); mutePath.addPath(one) }
    }

    /** Выделение диапазона только по строкам этой страницы (слово, перенесенное через край, - по куску на каждой). [line] - толщина черты,
     *  dp: ею выделяют, если так настроено; 0 - только закрасить. */
    private fun fill(r: IntRange?, out: Path, line: Float = 0f) {
        out.reset()
        if (r == null) return
        if (line > 0 && marking == Marking.LINE) { underline(r, line * density, out); return }
        val tmp = Path()
        for (s in segs) {
            val c = s.c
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
    private fun underline(r: IntRange, h: Float, out: Path) {
        for (s in segs) {
            val c = s.c; val (a, b) = c.cover(s, r) ?: continue; val l = c.layouts[s.para]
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
        sleptRect = sleptRange?.let { bar(it, 2 * density) }
        timerRect = timerAt?.let { bar(it..it, 4 * density) }
    }
    /** Полоса шириной в две [half] напротив строк с [r]. */
    private fun bar(r: IntRange, half: Float): RectF? {
        var top = Float.MAX_VALUE; var bottom = -1f
        for (s in segs) {
            val c = s.c; val l = c.layouts[s.para]
            val (a, b) = c.cover(s, r) ?: continue
            top = min(top, s.origin + c.lineTop(s.para, l.getLineForOffset(a)))
            bottom = max(bottom, s.origin + c.lineBottom(s.para, l.getLineForOffset(b - 1)))
        }
        if (bottom < 0) return null
        val x = textLeft / 2f
        return RectF(x - half, top, x + half, bottom)
    }

    /** Цвет меток сносок и контура: цвет подсветки, доведенный до контраста с фоном (у CONTRAST черный). */
    private fun mark(t: ThemeColors): Int = if (t.outline) t.accent else readableColor(accent(t), t.bg)

    /** Цвет подсветки: пресет prefs.highlightColor светлых или темных тем, иначе акцент темы (у CONTRAST черный), иначе Material по дню/ночи. У своей темы он свой. */
    private fun accent(t: ThemeColors): Int {
        val chosen = if (prefs.theme == ReaderTheme.OWN) 0 else prefs.highlightColor(t.dark)
        if (chosen == HIGHLIGHT_PLAIN && !t.outline) return t.text
        if (chosen in 1 until HIGHLIGHT_COLORS.size) return HIGHLIGHT_COLORS[chosen]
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
        dropFlip(); pictures.clear(); blocks.clear(); accents.fill(0); invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { dropFlip(); pictures.clear(); if (w != oldw) blocks.clear(); refresh(); ownEdges() }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) { super.onWindowFocusChanged(hasWindowFocus); if (hasWindowFocus) ownEdges() }   // вернулись из настроек

    /** Край, где меняют яркость, системный жест "Назад" не перехватывает: палец идет дугой, и начало движения вбок отдавало касание ему.
     * Только верхняя треть, какую бы высоту ни выбрали: больше 200dp система не отдаст, а "Назад" ведут обычно ниже. */
    private fun ownEdges() {
        if (Build.VERSION.SDK_INT < 29) return
        val s = strip().toInt(); val h = height / 3
        systemGestureExclusionRects = listOfNotNull(handle(false), handle(true)).map { f -> Rect().also { f.roundOut(it) } } + listOfNotNull(Rect(0, 0, s, h).takeIf { prefs.edgeLight == EdgeLight.BOTH || prefs.edgeLight == EdgeLight.LEFT },
            Rect(width - s, 0, width, h).takeIf { prefs.edgeLight == EdgeLight.BOTH || prefs.edgeLight == EdgeLight.RIGHT })
    }
    /** Полоса под палец, а не под край стекла: 10 % ширины телефона - 6 мм, мимо них попадали через раз. */
    private fun strip() = max(width * 0.1f, min(64 * density, width * 0.2f))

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

    /** То же для свитка: по [BLOCK] строк абзаца. */
    private data class BlockKey(val c: ChapterLayout, val para: Int, val n: Int, val text: Int, val acc: Int)
    private val blocks = LinkedHashMap<BlockKey, Picture>(64, 0.75f, true)
    private inline fun eachBlock(lo: Int, hi: Int, f: (Seg, Int) -> Unit) {
        for (s in segs) {
            if (s.bottom <= lo || s.top >= hi || s.c.image(s.para) != null) continue
            for (n in lineOf(s, lo) / BLOCK..lineOf(s, hi) / BLOCK) f(s, n)
        }
    }
    /** Строка куска [s] на высоте [y] окна; выше и ниже - крайняя. */
    private fun lineOf(s: Seg, y: Int) = s.c.lineAt(s.para, y - s.origin.toInt()).coerceIn(s.l0, s.l1 - 1)
    private fun block(s: Seg, n: Int, t: ThemeColors): Picture {
        val acc = mark(t); val key = BlockKey(s.c, s.para, n, t.text, acc)
        blocks[key]?.let { return it }
        val l = s.c.layouts[s.para]; val from = n * BLOCK; val last = min(from + BLOCK, l.lineCount) - 1; val top = l.getLineTop(from)
        val bottom = max(l.getLineBottom(last), s.c.inkBottom(s.para, last)) - top
        val pic = Picture(); val canvas = pic.beginRecording(width, bottom)
        l.paint.color = t.text; l.paint.linkColor = acc
        canvas.clipRect(0, 0, width, bottom); canvas.translate(textLeft.toFloat(), -top.toFloat()); l.draw(canvas)
        pic.endRecording()
        blocks[key] = pic
        while (blocks.size > 128) blocks.remove(blocks.keys.first())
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
    private fun drawImages(canvas: Canvas, t: ThemeColors) {
        for (s in segs) {
            val c = s.c; val box = c.image(s.para) ?: continue
            if (scroll && (s.bottom <= drift || s.top >= drift + height)) continue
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
        flip?.let { flipped(canvas, it) } ?: run { paint(canvas); drawHandles(canvas) }
        drawNs = System.nanoTime() - t0
        onDrawn?.invoke()
    }

    /** Картинка под страницей ([Paper.sheet]) размером с окно: она одна и под шапкой, и под страницей, здесь виден свой кусок. */
    var sheet: Bitmap? = null; set(v) { field = v; invalidate() }
    private val corner = IntArray(2)

    /** Страница или окно свитка как есть. */
    private fun paint(canvas: Canvas) {
        val t = theme()
        canvas.drawColor(t.bg)
        sheet?.let { getLocationInWindow(corner); canvas.drawBitmap(it, -corner[0].toFloat(), -corner[1].toFloat(), null) }
        val c = chapterLayout
        val p = page
        if (c != null && p != null) {
            canvas.save(); canvas.translate(0f, -drift.toFloat())
            whole()?.let { canvas.clipRect(0f, it.first, width.toFloat(), it.second) }
            fun text() { if (!scroll) canvas.drawPicture(picture(c, p, t)) else eachBlock(drift, drift + height) { s, n ->
                val y = s.origin + s.c.layouts[s.para].getLineTop(n * BLOCK)
                canvas.translate(0f, y); canvas.drawPicture(block(s, n, t)); canvas.translate(0f, -y)
            } }
            val acc = accent(t)
            fun pale() { if (!mutePath.isEmpty) { fill.style = Paint.Style.FILL; fill.color = ColorUtils.setAlphaComponent(t.bg, 115); canvas.drawPath(mutePath, fill) } }   // 45 %: текст еще разборчив
            val m = prefs.marking(t.dark); if (m != marking) { marking = m; paths() }
            /** Рамка (или черта, она уже фигурой) поверх текста: предложение и слово толщиной в dp. */
            fun frame(sentence: Float, word: Float) {
                fill.style = if (m == Marking.LINE) Paint.Style.FILL else Paint.Style.STROKE; fill.color = mark(t)
                fill.strokeWidth = sentence * density; if (prefs.highlight) canvas.drawPath(sentencePath, fill)
                fill.strokeWidth = word * density; canvas.drawPath(wordPath, fill)
            }
            if (!selectPath.isEmpty) { fill.style = Paint.Style.FILL; fill.color = selectColor(t).let { ColorUtils.setAlphaComponent(it, if (it == t.text) 56 else if (t.dark) 80 else 96) }; canvas.drawPath(selectPath, fill) }
            if (t.outline) {  // подсветка рамкой, без полупрозрачной заливки (серого)
                text(); drawImages(canvas, t); pale()
                frame(1.5f * m.thick, 3f * m.thick)
                fill.style = Paint.Style.FILL
                sleptRect?.let { fill.color = mark(t); canvas.drawRect(it, fill) }
                timerRect?.let { fill.color = mark(t); canvas.drawRect(it, fill) }
                fill.style = Paint.Style.STROKE
            } else {
                fill.style = Paint.Style.FILL
                fill.color = ColorUtils.setAlphaComponent(acc, m.sentence); if (prefs.highlight) canvas.drawPath(sentencePath, fill)
                fill.color = ColorUtils.setAlphaComponent(acc, if (acc == t.text) m.word / 2 else m.word);   // цветом текста гуще нельзя: на серой теме не прочесть
                canvas.drawPath(wordPath, fill)
                text(); drawImages(canvas, t); pale()
                if (m == Marking.STRONG || m == Marking.LINE) { frame(1f, 2f); fill.style = Paint.Style.FILL }
                sleptRect?.let { fill.color = ColorUtils.setAlphaComponent(acc, 128); canvas.drawRect(it, fill) }  // 50 %
                timerRect?.let { fill.color = mark(t); canvas.drawRect(it, fill) }
            }
            if (!fixPath.isEmpty) { fixPaint.color = mark(t); canvas.drawPath(fixPath, fixPaint) }
            drawRibbons(canvas, t)
            canvas.restore()
        }
    }

    // --- движение при листании ([ReadingPrefs.turnLook]) ---

    /** Новая страница уже текущая, прежняя осталась картинкой [old]. [ahead] - листают вперед, [at] - 0 видна прежняя, 1 новая.
     * [finger] - страницу ведет палец. */
    private class Flip(val old: Picture, val ahead: Boolean, val look: TurnLook, var finger: Boolean) {
        var at = 0f; var anim: ValueAnimator? = null; var back = false
        /** Под пальцем обе страницы лежат снимками в памяти видеокарты, кадр их только сдвигает: касания приходят посреди кадра, и рисовать буквы
         * двух страниц заново уже некогда (замер на A32: пропущенных кадров 38 против 8-13). Листание касанием и без снимков идет ровно, а первый
         * кадр у него раньше. ponytail: до Android 10 снимков нет, рисуется каждый кадр. Первый поворот пальцем после запуска стоит 3-6 кадров
         * (видеокарта готовится); готовить снимки по нажатию хуже: рывки у касаний, 39 кадров вместо 10. Гнутому листу снимки нужны всегда: он рисуется по полосам ([bent]). У загиба
         * третий снимок - сам заворот: полосы наклонены, а наклонные обрезки прямо на экране замедляли кадр впятеро; в своем слое они прямые. */
        val leaves = if ((finger || look == TurnLook.BEND || look == TurnLook.TILT || look == TurnLook.CURL) && Build.VERSION.SDK_INT >= 29) List(if (look == TurnLook.CURL) 3 else 2) { RenderNode("leaf").apply { setUseCompositingLayer(true, null) } } else null
        fun drop() { if (Build.VERSION.SDK_INT >= 29) leaves?.forEach { it.discardDisplayList() }; sheet?.recycle(); sheet = null }
        /** Гнутый лист, где снимков нет: до Android 10 и на обычном холсте. */
        var sheet: Bitmap? = null
        var rolled: LinearGradient? = null
    }
    private var flip: Flip? = null
    /** Страница, которую просили заготовить посреди движения, и ее верстка: пока ехало, шрифт могли сменить, и строк страницы в новой нет. */
    private var later: Pair<Page, ChapterLayout>? = null
    /** Нынешняя страница изменилась с тех пор, как сняли снимок: новое слово, загрузилась картинка. */
    private var stale = true
    override fun invalidate() { stale = true; super.invalidate() }
    /** Новый кадр движения: сами страницы прежние. */
    private fun step() = super.invalidate()
    /** Страницу попросил палец, который ее поведет. */
    private var pulling = false
    /** Не дотянули, страница возвращается: движение уже было. */
    private var undoing = false
    /** С какой скоростью палец сняли, px/с. */
    private var thrown = 0f
    /** Страница сейчас едет (для теста). */
    @VisibleForTesting internal val flipping get() = flip != null
    @VisibleForTesting internal val leaves: List<Any>? get() = flip?.leaves

    /** Страница [p] соседняя, и движение включено: прежняя картинкой. После новой верстки и при переходе далеко страница меняется сразу. */
    private fun flipping(p: Page?, byVoice: Boolean): Flip? {
        val old = shown; val look = prefs.turnLook
        if (old == null || p == null || look == TurnLook.NONE || undoing || byVoice && !prefs.turnVoice || width == 0 || !animates() || book?.layoutIfReady(old) !== chapterLayout) return null
        val ahead = old.endOffset in p.startOffset until p.endOffset
        if (!ahead && old.startOffset - 1 !in p.startOffset until p.endOffset) return null
        val pic = Picture(); paint(pic.beginRecording(width, height)); pic.endRecording()
        return Flip(pic, ahead, look, pulling)
    }

    private fun dropFlip() {
        val f = flip ?: return
        flip = null; f.anim?.cancel(); f.drop(); invalidate()
        val (p, c) = later ?: return; val b = book
        later = null; Looper.myQueue().addIdleHandler { if (book === b && b?.layoutIfReady(p) === c) prepare(p); false }
    }

    /** Довести до [to]: 1 - перелистнуть, 0 - вернуть прежнюю. */
    private fun run(f: Flip, to: Float) {
        f.finger = false; f.back = to == 0f
        f.anim = ValueAnimator.ofFloat(f.at, to).apply {
            duration = (prefs.turnMs * max(0.35f, abs(to - f.at))).toLong(); interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { f.at = it.animatedValue as Float; step() }
            doOnEnd {
                if (flip !== f) return@doOnEnd
                dropFlip()
                if (to == 0f) { undoing = true; onZone?.invoke(if (f.ahead) Zone.PREV else Zone.NEXT); undoing = false }
            }
            start()
        }
    }

    /** Палец ведут вбок: страница за ним. true - движение взято. */
    private fun pull(e1: MotionEvent, e2: MotionEvent, taken: Boolean): Boolean {
        val dx = e2.x - e1.x
        if (!taken) {
            if (prefs.turnLook == TurnLook.NONE || !animates() || abs(dx) <= abs(e2.y - e1.y)) return false
            pulling = true; onZone?.invoke(if (dx < 0) Zone.NEXT else Zone.PREV); pulling = false
        }
        flip?.takeIf { it.finger }?.let { it.at = ((if (it.ahead) -dx else dx) / reach(it)).coerceIn(0f, 1f); step() }
        return true
    }
    /** Путь пальца на всю страницу: у загиба край листа уходит вдвое дальше самого загиба. */
    private fun reach(f: Flip) = width * if (f.look == TurnLook.CURL) 1.6f else 1f
    /** Пока страницу держали, на нее перешел голос: возвращать ее уже незачем. */
    var caughtUp: () -> Boolean = { false }
    /** Палец сняли: дальше трети или броском в ту же сторону - перелистнуть. */
    private fun release(cancelled: Boolean) {
        val f = flip?.takeIf { it.finger } ?: return
        movedAt = SystemClock.uptimeMillis()
        val v = if (f.ahead) -thrown else thrown
        run(f, if (caughtUp() || !cancelled && v > -300 * density && (v > 300 * density || f.at * reach(f) > width * 0.3f)) 1f else 0f)
    }

    private val shadePaint = Paint()
    /** Полоса от [x] шириной [w] с переходом [g] (от 0 до 1); отрицательная ширина - справа налево. */
    private fun shade(canvas: Canvas, x: Float, w: Float, g: LinearGradient) {
        if (w == 0f) return
        shadePaint.shader = g; canvas.save(); canvas.translate(x, 0f); canvas.scale(w, 1f); canvas.drawRect(0f, -height.toFloat(), 1f, 2f * height, shadePaint); canvas.restore()
    }
    private val shadow = LinearGradient(0f, 0f, 1f, 0f, 0x55000000, 0, Shader.TileMode.CLAMP)
    /** Тени на завороте и цвет изнанки по углу, 0 - лист еще лежит, 1 - уже лег обратной стороной; на изнанке текст просвечивает. */
    private fun rolled(t: ThemeColors): LinearGradient {
        val ink = if (t.dark) Color.WHITE else Color.BLACK; val dim = if (t.dark) 0x20 else 0x48
        fun back(k: Float) = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(t.bg, ink, k), 185)
        return LinearGradient(0f, 0f, 1f, 0f, intArrayOf(0, ColorUtils.setAlphaComponent(ink, dim / 3), ColorUtils.setAlphaComponent(ink, dim), back(if (t.dark) 0.14f else 0.3f), back(if (t.dark) 0.27f else 0.13f), back(if (t.dark) 0.24f else 0.08f)),
            floatArrayOf(0f, 0.3f, 0.5f, 0.5f, 0.72f, 1f), Shader.TileMode.CLAMP)
    }

    private val slat = Matrix(); private val sheetPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** Страница растром. С Android 9 его делает система: фон страницы лежит в памяти видеокарты, обычному холсту он недоступен. */
    private fun sheet(pic: Picture): Bitmap = if (Build.VERSION.SDK_INT >= 28) Bitmap.createBitmap(pic, width, height, Bitmap.Config.ARGB_8888)
        else Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawPicture(pic) }

    private fun flipped(canvas: Canvas, f: Flip) {
        val w = width.toFloat(); val h = height.toFloat()
        val p = if (f.ahead) f.at else 1 - f.at   // 0 - видна та, что в книге раньше, 1 - следующая
        val shots = if (canvas.isHardwareAccelerated) f.leaves else null
        if (Build.VERSION.SDK_INT >= 29 && shots != null) {
            fun shoot(n: RenderNode, draw: (Canvas) -> Unit) { n.setPosition(0, 0, width, height); draw(n.beginRecording()); n.endRecording() }
            if (!shots[0].hasDisplayList()) shoot(shots[0]) { it.drawPicture(f.old) }
            if (stale || !shots[1].hasDisplayList()) shoot(shots[1], ::paint)
            stale = false
        }
        /** Страница, сдвинутая на [x], видна между [l] и [r] своей ширины. */
        fun leaf(early: Boolean, x: Float = 0f, l: Float = 0f, r: Float = w) {
            canvas.save(); canvas.translate(x, 0f); canvas.clipRect(l, 0f, r, h)
            if (Build.VERSION.SDK_INT >= 29 && shots != null) canvas.drawRenderNode(shots[if (early == f.ahead) 0 else 1])
            else if (early == f.ahead) canvas.drawPicture(f.old) else paint(canvas)
            canvas.restore()
        }
        /** Лист, который гнут: рисуется много раз за кадр, поэтому снимком, а где снимков нет - растром. */
        fun early(canvas: Canvas) {
            if (Build.VERSION.SDK_INT >= 29 && shots != null) return canvas.drawRenderNode(shots[if (f.ahead) 0 else 1])
            val pic = f.sheet?.takeIf { f.ahead || !stale }
                ?: sheet(if (f.ahead) f.old else Picture().also { paint(it.beginRecording(width, height)); it.endRecording() }).also { f.sheet?.recycle(); f.sheet = it; stale = false }
            canvas.drawBitmap(pic, 0f, 0f, sheetPaint)
        }
        when (f.look) {
            TurnLook.NONE -> paint(canvas)
            TurnLook.SLIDE -> { leaf(true, -p * w); leaf(false, (1 - p) * w) }
            TurnLook.COVER -> { leaf(false); leaf(true, -p * w); if (p > 0) shade(canvas, (1 - p) * w, 22 * density, shadow) }
            TurnLook.DIM -> { leaf(false); canvas.drawColor(Color.argb((190 * (1 - p).pow(0.7f)).toInt(), 0, 0, 0)); leaf(true, -p * w) }   // нижняя светлеет, пока открывается
            TurnLook.FADE -> { leaf(false); canvas.saveLayerAlpha(0f, 0f, w, h, ((1 - p) * 255).roundToInt()); leaf(true); canvas.restore() }
            TurnLook.BEND, TurnLook.TILT -> {
                leaf(false)
                if (p > 0) shade(canvas, (1 - p) * w, 44 * density, shadow)
                val m = bent(p, f.look == TurnLook.BEND, SLATS)
                for (i in 0 until SLATS) {
                    val l = m[2 * i] * w; val r = m[2 * i + 2] * w; if (r <= 0) continue
                    val up = h / 2 * m[2 * i + 1]; val down = h / 2 * m[2 * i + 3]; val from = w * i / SLATS; val to = w * (i + 1) / SLATS
                    slat.setPolyToPoly(floatArrayOf(from, 0f, to, 0f, to, h, from, h), 0, floatArrayOf(l, h / 2 - up, r, h / 2 - down, r, h / 2 + down, l, h / 2 + up), 0, 4)
                    // стык по целым точкам: иначе между полосами просвечивает нижняя страница
                    canvas.save(); canvas.clipRect(l.roundToInt(), 0, r.roundToInt(), height); canvas.concat(slat)
                    early(canvas)
                    canvas.restore()
                }
            }
            TurnLook.CURL -> {
                // лист наматывается на наклонный цилиндр: низ впереди. Все считается в осях цилиндра: u поперек, v вдоль
                val roll = if (shots == null) 0f else ROLL
                val a = Math.toRadians(roll.toDouble()).toFloat(); val radius = w * 0.15f
                val end = w * cos(a) + h * sin(a); val from = end - p * (end + radius); val round = (PI * radius).toFloat()
                val shader = f.rolled ?: rolled(theme()).also { f.rolled = it }
                slat.setScale(round, 1f); slat.postTranslate(from, 0f); slat.postRotate(roll); shader.setLocalMatrix(slat)
                /** Лист, чья точка [u] видна в [x], сжатый в [k] раз; k < 0 - изнанкой. */
                fun lay(c: Canvas, u: Float, x: Float, k: Float) {
                    c.save(); c.translate(x, 0f); c.scale(k, 1f); c.translate(-u, 0f); c.rotate(-roll)
                    early(c); shadePaint.shader = shader; c.drawRect(0f, 0f, w, h, shadePaint); c.restore()
                }
                /** Сам заворот; 0 холста - там, где лист отрывается от страницы. */
                fun bend(c: Canvas) {
                    for (i in 0 until ROUND) {
                        val t0 = PI.toFloat() * i / ROUND; val t1 = PI.toFloat() * (i + 1) / ROUND; val x0 = radius * sin(t0); val x1 = radius * sin(t1)
                        if (from + radius * t0 >= end) break
                        c.save(); c.clipRect(min(x0, x1).roundToInt(), -height, max(x0, x1).roundToInt(), 2 * height)
                        lay(c, from + radius * t0, x0, (x1 - x0) / (radius * (t1 - t0))); c.restore()
                    }
                }
                leaf(false, l = ((from - h * sin(a)) / cos(a)).coerceIn(0f, w))
                if (p > 0) { canvas.save(); canvas.rotate(roll); shade(canvas, from + radius * sin(min((PI / 2).toFloat(), (end - from) / radius)), 34 * density, shadow); canvas.restore() }
                // лежащая часть листа и изнанка кончаются на наклонной черте. Одна наклонная обрезка стоит видеокарте половины кадра, поэтому
                // прямыми полосами: ступеньки в несколько точек закрывает заворот
                val step = h / STEPS
                for (i in 0 until STEPS) {
                    val r = ceil((from - i * step * sin(a)) / cos(a)).toInt() + 1; if (r <= 0) break
                    canvas.save(); canvas.clipRect(0, (i * step).roundToInt(), r, ((i + 1) * step).roundToInt()); early(canvas)
                    if (from + round < end) { canvas.rotate(roll); lay(canvas, from + round, from, -1f) }
                    canvas.restore()
                }
                canvas.save(); canvas.rotate(roll)
                canvas.translate(from, 0f)
                if (Build.VERSION.SDK_INT >= 29 && shots != null) {
                    val top = -ceil(w * sin(a)).toInt(); val n = shots[2]
                    n.setPosition(0, top, ceil(radius).toInt(), ceil(h * cos(a)).toInt())
                    n.beginRecording().let { it.translate(0f, -top.toFloat()); bend(it) }; n.endRecording(); canvas.drawRenderNode(n)
                } else bend(canvas)
                canvas.restore()
            }
        }
    }

    /** Экран погас или ушел под другой: движение кончается сразу, как если бы палец сняли, и снимки страниц не ждут возвращения. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) { release(cancelled = true); flip?.anim?.end() }
    }

    override fun onDetachedFromWindow() { dropFlip(); tapped = null; removeCallbacks(alone); removeCallbacks(holding); letGo(); super.onDetachedFromWindow() }

    /** Метка или сноска внизу; место касания у метки больше ее самой и заходит на сноску под ней и на соседнюю метку: из меток ближняя. */
    private fun noteAt(x: Float, y: Float): Node? = nodes.filter { it.note != null && it.bounds.contains(x, y) }.let { n ->
        n.firstOrNull { it.foot > 0 } ?: n.minByOrNull { hypot(it.bounds.centerX() - x, it.bounds.centerY() - y) } }

    /** Касание, которое ждет второго; не дождалось - [alone], а легло рядом - [second]. Свой счет вместо GestureDetector:
     * тот, когда быстро касаются в разных местах, первое касание теряет. */
    private var tapped: PointF? = null; private var second = false
    private val alone = Runnable { tapped?.let { tapped = null; tap(it.x, it.y) } }
    /** Ждать ли второго касания: сноска, закладка и картинка открываются сразу. */
    private fun waits(x: Float, y: Float) = doubleTaps() && (y + drift).let { noteAt(x, it) == null && ribbonAt(x, it) == null && imageAt(x, it) == null } && offsetAt(x, y) != null

    /** Свое время удержания ([ReadingPrefs.holdMs]). Сработало - остаток касания уже ничей: ни листания, ни паузы. */
    private var holds = false; private var downX = 0f; private var downY = 0f
    private val holding: Runnable = Runnable {
        if (caught) return@Runnable   // палец только остановил свиток
        holds = true
        val t = SystemClock.uptimeMillis()
        MotionEvent.obtain(t, t, MotionEvent.ACTION_CANCEL, downX, downY, 0).run { gestures.onTouchEvent(this); recycle() }
        hold(downX, downY)
    }
    private fun hold(x: Float, y: Float) { if (!caught) offsetAt(x, y)?.let { onLongPress?.invoke(it, x, y) } }

    /** Когда пальцем листали или вели свиток: листают подряд, и касание, попавшее вслед за этим в середину, случайное. */
    private var movedAt = 0L; private var quick = false
    /** Последнее касание похоже на случайное: вслед за листанием или у самого края стекла, где телефон держат. Кнопки и чтение от такого не включают. */
    var stray = false; private set
    /** Последнее касание легло на полосу, где чтение не пускают ([TapBand.REST]). */
    var resting = false; private set
    private fun byFinger(z: Zone) { movedAt = SystemClock.uptimeMillis(); onZone?.invoke(z) }

    private fun tap(x: Float, at: Float) {
        val y = at + drift
        stray = quick || min(min(x, width - x), min(at, height - at)) < 16 * density
        val n = noteAt(x, y)
        ribbonAt(x, y)?.takeIf { (_, r) -> n == null || abs(r.centerY() - y) + abs(r.centerX() - x) < abs(n.bounds.centerY() - y) + abs(n.bounds.centerX() - x) }?.let { onMark?.invoke(listOf(it.first)); return }
        n?.let { onNote?.invoke(it.note!!.id); return }
        if (at < max(48 * density, height * 0.1f) && !quick && onTop()) return
        val high = height / prefs.tapBand.toFloat()
        val band = if (at < high) prefs.tapTop else if (at > height - high) prefs.tapBottom else TapBand.SAME
        resting = band == TapBand.REST
        if (band == TapBand.NOTHING) return
        if (band == TapBand.QUICK) { onQuick?.invoke(); return }
        if (band == TapBand.AWAY) { if (!quick) onAway?.invoke(); return }
        if (band.turns) return byFinger(if (band == TapBand.NEXT) Zone.NEXT else Zone.PREV)
        val edge = width / prefs.tapEdge.toFloat(); val left = x < edge
        if ((left || x > width - edge) && (band == TapBand.SAME || resting) && prefs.tapSides != TapSides.CENTER) return when (prefs.tapSides) {
            TapSides.TURN -> byFinger(if (left == prefs.tapZonesMirrored) Zone.NEXT else Zone.PREV)
            TapSides.FORWARD -> byFinger(Zone.NEXT)
            TapSides.NOTHING, TapSides.CENTER -> {}
        }
        // середина по картинке открывает ее; по бокам картинки листание как везде (картинка во всю ширину
        // иначе отняла бы зоны листания у целой страницы)
        val image = imageAt(x, y)
        if (image != null && onImage != null) onImage!!(image) else if (!onTapCenter(x, at)) performClick()
    }

    /** Есть ли куда листать: на краю книги чтецу листание не предлагается. */
    private fun canTurn(z: Zone): Boolean { val p = page ?: return false; val b = book ?: return false; return if (z == Zone.NEXT) p.endOffset < b.length else p.startOffset > 0 }

    private fun imageAt(x: Float, y: Float): ImageRef? = segs.firstNotNullOfOrNull { s -> s.c.image(s.para)?.takeIf { imageRect(s.c, s, it).contains(x, y) }?.ref }

    /** Клик по странице (касание середины, Enter, двойной тап TalkBack по самой странице) - зона CENTER. */
    override fun performClick(): Boolean {
        super.performClick()
        onZone?.invoke(Zone.CENTER)
        return true
    }

    /** Палец провел вверх посередине: снимут его сейчас - вернутся кнопки. */
    private var lift = false

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        var lit = false     // у края, где яркость слушается ([ReadingPrefs.edgeLight], [ReadingPrefs.edgeThirds]): иначе край - та же середина
        var swiped = false  // в этом жесте уже меняли яркость или прятали кнопки: fling не листает
        var pulled = false  // страницу ведет палец
        override fun onDown(e: MotionEvent): Boolean {
            val strip = strip()
            val left = e.x < strip
            // ponytail: второе касание стало листанием или удержанием - первое пропало
            second = tapped?.let { hypot(it.x - e.x, it.y - e.y) < ViewConfiguration.get(context).scaledDoubleTapSlop } == true
            removeCallbacks(alone); if (second) tapped = null else alone.run()
            quick = movedAt > 0 && e.eventTime - movedAt < 400 + if (scroll || prefs.turnLook == TurnLook.NONE) 0 else prefs.turnMs
            swiped = false; pulled = false; lift = false; thrown = 0f; rolls = null; caught = flung; if (flung) stop()   // палец останавливает свиток, и это не касание
            lit = selection == null && (left || e.x > width - strip) && e.y < height * prefs.edgeThirds / 3f && when (prefs.edgeLight) { EdgeLight.BOTH -> true; EdgeLight.LEFT -> left; EdgeLight.RIGHT -> !left; EdgeLight.NONE -> false }
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (caught) return true
            if (selection != null) deselect()   // касание мимо только снимает выделение
            else if (second) offsetAt(e.x, e.y)?.let { onDoubleTap?.invoke(it, e.x, e.y) }
            else if (waits(e.x, e.y)) { tapped = PointF(e.x, e.y); postDelayed(alone, ViewConfiguration.getDoubleTapTimeout().toLong()) }
            else tap(e.x, e.y)
            return true
        }
        override fun onLongPress(e: MotionEvent) = hold(e.x, e.y)
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            removeCallbacks(holding)
            if (scroll) {
                if (e1 == null) return true
                // первый сдвиг - то, что палец прошел до того, как это стало движением: свиток от него не прыгает
                when (rolls) {
                    null -> if (lit && onEdgeSwipe != null && abs(e2.y - e1.y) > abs(e2.x - e1.x)) rolls = false else if (live()) { rolls = true; stop(); onRoll?.invoke() }
                    true -> drag(dy)
                    false -> onEdgeSwipe?.invoke(-dy)
                }
                return true
            }
            if (e1 != null && (pulled || !swiped) && pull(e1, e2, pulled)) { pulled = true; swiped = true; return true }
            // начатое ведут до конца: большой палец идет дугой, и вбок уходит больше, чем вниз
            if (lit && e1 != null && (swiped || abs(e2.y - e1.y) > abs(e2.x - e1.x))) onEdgeSwipe?.let { swiped = true; it(-dy) }
            // только явно вертикальное движение: листают часто наискось
            else if (!lit && !swiped && selection == null && e1 != null && (e2.y - e1.y).let { it >= 64 * density && it > 2 * abs(e2.x - e1.x) }) onMiddleSwipe?.let { swiped = true; it(true) }
            // вверх - длиннее, не от самого края и только когда палец сняли там же: кнопки выскакивали от случайного движения и от жеста "Домой"
            lift = !lit && !swiped && selection == null && e1 != null && min(e1.y, height - e1.y) > 32 * density && (e1.y - e2.y).let { it >= 96 * density && it > 2 * abs(e2.x - e1.x) }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scroll) { if (rolls == true) fling(-vy); return rolls == true }
            thrown = vx
            if (swiped || abs(vx) <= abs(vy)) return false
            lift = false; byFinger(if (vx < 0) Zone.NEXT else Zone.PREV)
            return true
        }
    }).apply { setOnDoubleTapListener(null) }  // иначе второй быстрый тап (листают подряд) уходит в onDoubleTap и теряется

    @SuppressLint("ClickableViewAccessibility")  // клик идет через tap -> performClick
    override fun onTouchEvent(e: MotionEvent): Boolean {
        held = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
        if (e.actionMasked == MotionEvent.ACTION_DOWN && selection != null && grab(e.x, e.y)) { holds = false; return true }
        if (leading) { led(e); return true }
        // недотянутая возвращается: касание застает уже прежнюю страницу. А листнутая доезжает и под пальцем: оборванная на нажатии, она
        // стояла бы, пока палец не снимут, и листание подряд шло рывками
        if (e.actionMasked == MotionEvent.ACTION_DOWN) flip?.takeIf { it.back }?.anim?.end()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                holds = false; downX = e.x; downY = e.y; removeCallbacks(holding)
                prefs.holdMs.let { gestures.setIsLongpressEnabled(it == 0); if (it > 0) postDelayed(holding, it.toLong()) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> removeCallbacks(holding)
        }
        if (holds) { if (!held) release(cancelled = true); return true }
        val pinched = pinch(e)
        if (!pinched) gestures.onTouchEvent(e)
        if (pinched || !held) release(cancelled = pinched || e.actionMasked == MotionEvent.ACTION_CANCEL)
        if (lift && (pinched || !held)) { lift = false; if (!pinched && e.actionMasked == MotionEvent.ACTION_UP) onMiddleSwipe?.invoke(false) }
        if ((pinched || !held) && (rolls == true || caught) && !moving) { rolls = null; caught = false; rest(byHand = true) }
        return true
    }

    /** Между пальцами в начале щипка, px; 0 - щипка нет, -1 - палец уже сняли, ждем остальные. */
    private var apart = 0f
    /** Где легли пальцы: x и y первого, потом второго; [pair] - это еще может быть касание двумя. */
    private val laid = FloatArray(4); private var pair = false
    /** Второй палец отменяет все, что начал первый: касание, долгое нажатие, листание, яркость. */
    private fun pinch(e: MotionEvent): Boolean {
        fun span() = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)).coerceAtLeast(24 * density)
        fun lay(i: Int) { laid[2 * i] = e.getX(i); laid[2 * i + 1] = e.getY(i) }
        fun still(i: Int) = hypot(e.getX(i) - laid[2 * i], e.getY(i) - laid[2 * i + 1]) < 16 * density
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { apart = 0f; lay(0) }
        if (apart == 0f) {
            if (e.actionMasked != MotionEvent.ACTION_POINTER_DOWN) return false
            // телефон держат, положив палец на край, или уже ведут по странице: второй палец тогда случайный
            pair = e.pointerCount == 2 && still(0) && e.eventTime - e.downTime < ViewConfiguration.getDoubleTapTimeout() && selection == null && twoTaps()
            if (!pair && (selection != null || !pinches())) return false
            lay(1)
            apart = span()
            MotionEvent.obtain(e).run { action = MotionEvent.ACTION_CANCEL; gestures.onTouchEvent(this); recycle() }
        } else if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && apart > 0) {
            // третий палец - уже не щипок
            val by = if (e.pointerCount == 2) span() / apart else 1f
            val tapped = pair && e.pointerCount == 2 && still(0) && still(1) && e.eventTime - e.downTime < ViewConfiguration.getLongPressTimeout()
            apart = -1f; if (tapped) onTwoTap?.invoke() else if (pinches()) onPinch?.invoke(by)
        } else if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) pair = false
        return true
    }

    // --- выделение ---

    /** Выделенный кусок: сквозные места книги. Перелистывание, свиток и новая верстка его не трогают. */
    var selection: IntRange? = null; private set
    /** Выделение сменилось; [done] - палец сняли. null - его больше нет. */
    var onSelect: ((IntRange?, done: Boolean) -> Unit)? = null
    /** Край выделения держат у верха или низа страницы: листнуть. false - дальше некуда. */
    var onEdge: ((Zone) -> Boolean)? = null
    @VisibleForTesting internal val selectPath = Path()

    /** Выделить слово у места [offset]; палец еще на экране - дальше выделение растет за ним. false - слова там нет. */
    fun select(offset: Int): Boolean {
        val r = PageSelection.word(book?.doc ?: return false, offset) ?: return false
        letGo()
        if (held) { root = r; gripX = 0f; gripY = 0f; fingerX = downX; fingerY = downY; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
        pick(r, done = !held)
        return true
    }
    /** Выделение на экране переехало: панели и системе его новое место. */
    private fun reselect() { if (selection != null && !leading) pick(selection, done = true) }
    fun deselect() { letGo(); if (selection != null) pick(null, done = true) }
    private fun pick(r: IntRange?, done: Boolean) {
        val same = r == selection
        if (!same) { selection = r; fill(r, selectPath); invalidate() }
        if (done) ownEdges()
        if (!same || done) onSelect?.invoke(r, done)
    }

    /** Видимая часть выделения с маркерами, в координатах View; null - на экране его нет. */
    fun selectionRect(): Rect? {
        if (selectPath.isEmpty) return null
        val b = RectF().also { selectPath.computeBounds(it, true); it.offset(0f, -drift.toFloat()) }
        if (!b.intersect(0f, 0f, width.toFloat(), height.toFloat())) return null
        for (end in listOf(false, true)) handle(end)?.let { b.bottom = max(b.bottom, it.bottom) }
        return Rect().also(b::roundOut)
    }

    /** Слово, с которого ведут, не отпуская пальца; или маркер в руке: true - конец. */
    private var root: IntRange? = null; private var grip: Boolean? = null
    private val leading get() = root != null || grip != null
    /** Насколько палец в стороне от места, которое он ведет: маркер ниже своей строки. */
    private var gripX = 0f; private var gripY = 0f; private var fingerX = 0f; private var fingerY = 0f
    /** У какого края держат, и листали ли уже за это время. */
    private var brink: Zone? = null; private var turned = false; private var rolledMs = 0L
    private val edging = object : Runnable { override fun run() {
        val z = brink ?: return
        if (!scroll) { turned = true; if (onEdge?.invoke(z) == true) postDelayed(this, 900); return }
        val t = SystemClock.uptimeMillis(); val dy = (0.3f * density * (t - rolledMs).coerceIn(8, 40)).roundToInt(); rolledMs = t
        byHand = true; rolls = true
        if (roll(if (z == Zone.NEXT) dy else -dy) != 0) { lead(); postOnAnimation(this) } else if (cut) postDelayed(this, 100)   // глава за краем еще верстается
    } }

    private val handles by lazy {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandleLeft, android.R.attr.textSelectHandleRight))
        List(2) { a.getDrawable(it)!!.mutate() }.also { a.recycle() }
    }
    /** Край выделения на строке: x и низ строки. null - он не на этих строках. */
    private fun edge(end: Boolean): PointF? {
        val r = selection ?: return null; val at = if (end) r.last else r.first
        for (s in segs) {
            val c = s.c; val p = c.paras[s.para]; val n = p.text.length
            if (at !in p.start..p.start + n) continue
            if (p.kind.stub || n == 0) return PointF(if (end) (width - textRight).toFloat() else textLeft.toFloat(), s.bottom - drift)
            val line = c.layouts[s.para].getLineForOffset((at - p.start).coerceAtMost(n - 1))
            if (line in s.l0 until s.l1) return PointF(textLeft + c.x(s.para, line, (at - p.start + if (end) 1 else 0).coerceAtMost(n)), s.origin + c.lineBottom(s.para, line) - drift)
        }
        return null
    }
    /** Где нарисован маркер. Острие у левого на трех четвертях ширины, у правого на четверти: так рисует их система. */
    @VisibleForTesting internal fun handle(end: Boolean): RectF? {
        val e = edge(end)?.takeIf { it.y > 0 && it.y <= height + density } ?: return null
        val d = handles[if (end) 1 else 0]; val w = d.intrinsicWidth.toFloat(); val h = d.intrinsicHeight.toFloat()
        val x = e.x - w * if (end) 0.25f else 0.75f; val y = min(e.y, height - h)   // под последней строкой места бывает мало
        return RectF(x, y, x + w, y + h)
    }
    private fun drawHandles(canvas: Canvas) {
        if (selection == null) return
        val color = theme().let { readableColor(selectColor(it), it.bg, 3.0) }
        for (end in listOf(false, true)) handle(end)?.let { r -> handles[if (end) 1 else 0].run { setBounds(r.left.roundToInt(), r.top.roundToInt(), r.right.roundToInt(), r.bottom.roundToInt()); setTint(color); draw(canvas) } }
    }
    /** Цвет выделения: выбранный в настройках, иначе синий, а где синим уже отмечено читаемое - оранжевый. */
    private fun selectColor(t: ThemeColors): Int {
        val chosen = prefs.selectColor(t.dark)
        if (chosen in 1 until HIGHLIGHT_COLORS.size) return HIGHLIGHT_COLORS[chosen]
        if (t.outline || chosen == HIGHLIGHT_PLAIN) return t.text
        val hsv = FloatArray(3); Color.colorToHSV(accent(t), hsv)
        return if (hsv[1] > 0.2f && abs(hsv[0] - 215) < 50) 0xFFFB8C00.toInt() else 0xFF1E88E5.toInt()
    }

    private fun grab(x: Float, y: Float): Boolean {
        if (flip != null || moving) return false
        val near = 24 * density
        val end = listOf(false, true).mapNotNull { e -> handle(e)?.let { e to hypot(it.centerX() - x, it.centerY() - y).takeIf { _ -> abs(it.centerX() - x) <= max(near, it.width() / 2) && abs(it.centerY() - y) <= max(near, it.height() / 2) } } }
            .filter { it.second != null }.minByOrNull { it.second!! }?.first ?: return false
        val e = edge(end)!!
        grip = end; gripX = x - e.x; gripY = y - (e.y - 8 * density); fingerX = x; fingerY = y   // чуть выше низа строки: в ней при любом шрифте
        return true
    }
    /** Палец ведет выделение. Второй палец его отпускает. */
    private fun led(e: MotionEvent) {
        if (e.actionMasked == MotionEvent.ACTION_MOVE) {
            fingerX = e.x; fingerY = e.y
            val was = selection; lead()
            val z = if (e.y < 32 * density) Zone.PREV else if (e.y > height - 32 * density) Zone.NEXT else null
            // пока буква под пальцем меняется, человек целится, а не ждет листания
            if (z != brink || !turned && !scroll && selection != was) { removeCallbacks(edging); brink = z; turned = false; if (z != null) postDelayed(edging, if (scroll) 0L else 600L) }
        } else if (!held || e.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            val rolled = rolls == true
            letGo(); holds = held
            MotionEvent.obtain(e).run { action = MotionEvent.ACTION_CANCEL; gestures.onTouchEvent(this); recycle() }
            if (rolled) { rolls = null; rest(byHand = true) }
            pick(selection, done = true)
        }
    }
    private fun letGo() { root = null; grip = null; brink = null; turned = false; removeCallbacks(edging) }
    private fun lead() {
        val doc = book?.doc ?: return; val sel = selection ?: return
        val to = between(fingerX - gripX, fingerY - gripY) ?: return
        val end = grip
        pick(if (end == null) PageSelection.grow(doc, root ?: return, to) else PageSelection.move(sel, end, to, doc.length).also { grip = it.second }.first, done = false)
    }
    /** Ближнее к точке место между буквами; выше, ниже и сбоку от текста - крайнее. */
    private fun between(x: Float, y: Float): Int? {
        val at = y.coerceIn(0f, height.toFloat()) + drift
        val s = segs.filter { it.bottom > drift && it.top < drift + height }.minByOrNull { max(0f, max(it.top - at, at - it.bottom)) } ?: return null
        val c = s.c; if (c.paras[s.para].kind.stub) return c.modelOffset(s.para, 0)
        val l = c.layouts[s.para]; val line = lineOf(s, at.toInt()); val to = c.offsetAt(s.para, line, x - textLeft)
        // за последнюю букву строки, разорванной переносом, система не пускает
        val last = l.getLineEnd(line)
        val over = to == last - 1 && l.getLineVisibleEnd(line) == last && x - textLeft > (c.x(s.para, line, to) + c.x(s.para, line, last)) / 2
        return c.modelOffset(s.para, if (over) last else to)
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

    // --- свиток ---

    private var at = ScrollRules.At(0, 0)
    /** На сколько px холст уехал с тех пор, как построено окно ([build]). */
    private var drift = 0
    /** Окно оборвалось у главы, которой еще нет. */
    private var cut = false
    private val scroller = OverScroller(ctx)
    private var rolled = 0; private var bit = 0f
    /** Свиток едет сам: после броска ([flung]) или к месту. */
    var moving = false; private set
    private var flung = false
    /** Палец на экране. */
    private var held = false
    private var rolls: Boolean? = null   // движение пальца - прокрутка; false - яркость, null - еще не двигался
    private var caught = false
    /** Рукой начали прокручивать. */
    var onRoll: (() -> Unit)? = null
    /** Свиток сдвинулся: [byHand] - рукой, а не за голосом; [done] - и остановился. */
    var onScroll: ((byHand: Boolean, done: Boolean) -> Unit)? = null
    private var byHand = false
    val touching get() = held

    private val tape = object : ScrollRules.Tape {
        override fun height(c: Int) = book?.ready(c)?.height
        override fun next(c: Int) = book?.after(c)
        override fun prev(c: Int) = book?.before(c)
    }
    private val gap get() = chapterLayout?.chapterGap ?: 0
    /** Места, построенные в окне, целыми абзацами. */
    val spread: IntRange? get() = if (!scroll) page?.run { startOffset until endOffset } else if (segs.isEmpty()) null
        else segs.first().run { c.paras[para].start }..segs.last().run { c.paras[para].let { it.start + it.text.length } }

    /** Запас окна за краями экрана. До Android 9 фигуру (точки под исправленным, пелена) выше 4096 px система молча не рисует. */
    private val spare get() = if (Build.VERSION.SDK_INT >= 28) height else height / 3
    /** На экране нынешняя верстка: пока место еще верстается, прокручивать нечего, и ждущий показ не отменять. */
    private fun live() = shown != null && book?.ready(at.chapter).let { l -> l != null && segs.any { it.c === l } }

    /** Строки за край экрана вверх и вниз от видимого. Глава верхней строки не сверстана (сменили вид) - остается что было. */
    private fun build() {
        val b = book; val top = b?.ready(at.chapter)
        if (b == null || shown == null) { segs = emptyList(); nodes = emptyList(); drift = 0; cut = false; paths(); sleptBar(); ribbons(); return }
        if (top == null || width == 0) return
        val lo = -spare; val hi = height + spare; val space = top.chapterGap
        var c = at.chapter; var y = textTop - at.y; cut = false
        while (y > lo) { val prev = b.before(c) ?: break; y -= (b.ready(prev) ?: run { cut = true; null } ?: break).height + space; c = prev }
        val out = ArrayList<Seg>()
        while (y < hi) {
            val l = b.ready(c) ?: run { cut = true; null } ?: break
            for (i in l.layouts.indices) {
                val origin = y + l.tops[i]; val lines = l.layouts[i].lineCount
                if (origin >= hi) break
                if (origin + l.lineBottom(i, lines - 1) <= lo) continue
                val l0 = if (origin < lo) l.lineAt(i, lo - origin) else 0; val l1 = l.lineAt(i, hi - origin) + 1
                out += Seg(l, i, l0, l1, (origin + l.lineTop(i, l0)).toFloat(), (origin + l.lineBottom(i, l1 - 1)).toFloat(), origin.toFloat())
            }
            y += l.height + space; c = b.after(c) ?: break
        }
        segs = out; val mine = out.mapTo(HashSet()) { it.c }; blocks.keys.removeAll { it.c !in mine }; drift = 0; feet = emptyList(); nodes = segs.flatMap(::nodesOf)
        look(); paths(); sleptBar(); ribbons()
    }

    /** Какие строки видно между полями целиком; ни одной (картинка во весь экран) - та, что у верхнего поля. */
    private fun look() {
        val lo = drift + textTop - 1; val hi = drift + height - textBottom + 1
        var a: Pair<Seg, Int>? = null; var z: Pair<Seg, Int>? = null; var near: Pair<Seg, Int>? = null
        for (s in segs) {
            if (s.bottom <= lo) continue
            if (s.top >= hi) break
            for (l in lineOf(s, lo) until s.l1) {
                val top = s.origin + s.c.lineTop(s.para, l); val bottom = s.origin + s.c.lineBottom(s.para, l)
                if (top >= hi) break
                if (bottom <= lo + 1) continue
                if (near == null) near = s to l
                if (top >= lo && bottom <= hi) { if (a == null) a = s to l; z = s to l }
            }
        }
        val from = a ?: near ?: return; val to = z ?: near!!
        val c = from.first.c; val p = to.first.c.paras[to.first.para]; val l = to.first.c.layouts[to.first.para]
        val end = if (p.kind.stub || to.second == l.lineCount - 1) p.start + p.text.length + 1 else p.start + l.getLineEnd(to.second)
        first = from; last = to; chapterLayout = c
        val start = c.modelOffset(from.first.para, c.layouts[from.first.para].getLineStart(from.second))
        if (shown?.let { it.startOffset == start && it.endOffset == end } != true)
            shown = Page(c.chapter, if (to.first.c === c) PageSpan(from.first.para, from.second, to.first.para, to.second + 1) else PageSpan(from.first.para, from.second, c.paras.size - 1, c.layouts.last().lineCount), start, end)
    }
    /** Верх первой и низ последней строки, видной целиком: остальное у стоящего свитка не рисуется ([ReadingPrefs.scrollWhole]). Картинка
     * у края остается, она бывает в пол-экрана. null - рисовать все. */
    internal fun whole(): Pair<Float, Float>? {
        if (!scroll || !prefs.scrollWhole || moving || byHand || held && rolls == true) return null
        val (a, i) = first ?: return null; val (z, j) = last ?: return null
        var top = a.origin + a.c.lineTop(a.para, i); var bottom = z.origin + z.c.lineBottom(z.para, j)
        for (s in segs) if (s.bottom > drift && s.top < drift + height && s.c.image(s.para) != null) { top = min(top, s.top); bottom = max(bottom, s.bottom) }
        return top to bottom
    }
    /** Первая и последняя видимые строки. */
    private var first: Pair<Seg, Int>? = null
    private var last: Pair<Seg, Int>? = null

    /** Сдвинуть свиток на [dy] px; сколько вышло. */
    private fun roll(dy: Int): Int {
        val b = book ?: return 0
        val (to, went) = ScrollRules.move(at, dy, tape, gap, textHeight)
        if (to.chapter != at.chapter) b.focusOn(to.chapter)
        at = to; if (went == 0) return 0
        drift += went
        if (abs(drift) > spare * 3 / 4) build() else look()
        invalidate(); onScroll?.invoke(byHand, false)
        return went
    }
    private fun drag(dy: Float) { byHand = true; val d = dy + bit; bit = d - d.toInt(); if (d.toInt() != 0) roll(d.toInt()) }
    /** Автолистание: проехать [dy] px, доли копятся. false - дальше некуда. */
    fun creep(dy: Float): Boolean { byHand = true; val d = dy + bit; bit = d - d.toInt(); return d.toInt() == 0 || roll(d.toInt()) != 0 }
    /** Автолистание кончилось: узлы чтеца и подпись - по новому месту. */
    fun settle() { if (scroll && byHand && !moving && !held) rest(byHand = true) }
    private fun fling(vy: Float) { byHand = true; moving = true; flung = true; rolled = 0; scroller.fling(0, 0, 0, vy.toInt(), 0, 0, -FAR, FAR); postInvalidateOnAnimation() }
    /** Доехать на [dy] px; без плавности - сразу. */
    private fun glide(dy: Int, hand: Boolean) {
        byHand = hand
        if (!smooth()) { roll(dy); rest(hand); return }
        moving = true; rolled = 0; scroller.startScroll(0, 0, 0, dy, 350); postInvalidateOnAnimation()
    }
    fun smooth() = prefs.scrollSmooth && animates()
    private fun explored() = context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
    /** Автолистание везет свиток, даже если прокрутка без плавности: иначе он почти минуту стоит, и кажется, что не работает. С чтецом - по экрану. */
    fun creeps() = scroll && !explored()
    /** Экрану чтеца и тем, кто выключил движение во всем телефоне, все меняется сразу. */
    private fun animates() = isAttachedToWindow && !explored() &&
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0
    /** Человек перешел в другое место: бросок и доезд дальше не нужны. */
    fun halt() { if (moving) { stop(); rest(byHand) } }
    /** Встать, где есть. */
    private fun stop() { if (moving) scroller.abortAnimation(); moving = false; flung = false; bit = 0f }

    override fun computeScroll() {
        if (!moving) return
        val more = scroller.computeScrollOffset()
        val dy = scroller.currY - rolled; rolled = scroller.currY
        val went = if (dy == 0) 0 else roll(dy)
        if (more && went == dy) postInvalidateOnAnimation() else { stop(); rest(byHand) }
    }

    /** Свиток остановился: узлы чтеца, подпись, фокус. */
    private fun rest(byHand: Boolean, moveFocus: Boolean = byHand) {
        if (byHand) movedAt = SystemClock.uptimeMillis()
        val asked = scrolling; scrolling = null; val focused = focusedNode ?: passing
        describe(); refocus(moveFocus = moveFocus || asked != null, last = asked == Zone.PREV)
        // на экране одни украшения - как в [turn]
        if (asked != null) { if (nodes.none(::seen) && canTurn(asked)) { passing = focused; post { a11y.scroll(asked) } } else tellScrolled() }
        else if (byHand) tellScrolled(scrolledAt) else magnify()
        onScroll?.invoke(byHand, true)
        this.byHand = false
        if (prefs.scrollWhole) invalidate()
        reselect()
    }

    /** Поставить строку с местом [offset] к верхнему полю; [smooth] - близко доехать на глазах. Глава уже сверстана ([BookPages.layoutIfReady]). */
    fun reveal(offset: Int, byVoice: Boolean, smooth: Boolean = false) {
        val b = book ?: return; val c = b.chapterAt(offset); val l = b.ready(c) ?: return
        stop()
        val to = ScrollRules.At(c, l.topOf(offset))
        if (smooth && smooth() && shown != null) ScrollRules.distance(at, to, tape, l.chapterGap, 3 * height)?.let { if (it != 0) glide(it, hand = false) else rest(byHand = false); return }
        val old = shown
        b.focusOn(c); at = to; chapterLayout = l; if (shown == null) shown = Page(c, PageSpan(0, 0, 0, 1), offset, offset + 1)
        at = ScrollRules.move(at, 0, tape, gap, textHeight).first
        build(); invalidate()
        rest(byHand = false, moveFocus = !byVoice && old != shown)
    }

    /** На экран вперед или назад: крайняя целая строка остается на нем с другого края. false - дальше некуда или главы еще нет. */
    fun screen(z: Zone): Boolean {
        if (moving && !flung) { val left = scroller.finalY - rolled; stop(); roll(left) } else stop()
        val (s, l) = (if (z == Zone.NEXT) last else first) ?: return false
        val room = textHeight; val least = room / 3
        var dy = if (z == Zone.NEXT) (s.origin + s.c.lineTop(s.para, l)).toInt() - drift - textTop else (s.origin + s.c.lineBottom(s.para, l)).toInt() - drift - (height - textBottom)
        if (abs(dy) < least || dy > 0 != (z == Zone.NEXT)) dy = if (z == Zone.NEXT) room * 9 / 10 else -room * 9 / 10
        dy = ScrollRules.move(at, dy, tape, gap, room).second
        if (dy == 0) return false
        glide(dy, hand = true)
        return true
    }

    /** Строка с местом [offset] - посередине; уже там - ничего. */
    fun center(offset: Int) {
        val b = book ?: return; val c = b.chapterAt(offset); val l = b.ready(c) ?: return
        val i = l.paras.indexOfLast { it.start <= offset }.coerceAtLeast(0); val line = l.layouts[i].getLineForOffset(l.layoutOffset(i, offset)); val h = l.lineBottom(i, line) - l.lineTop(i, line)
        val d = ScrollRules.distance(at, ScrollRules.At(c, l.tops[i] + l.lineTop(i, line)), tape, gap, 3 * height) ?: return
        val dy = ScrollRules.move(at, d + (min(h, textHeight) - textHeight) / 2, tape, gap, textHeight).second
        if (abs(dy) > min(h, textHeight) / 2) glide(dy, hand = false)
    }

    /** Сверстана еще глава: продолжить ею оборванное окно. */
    fun grown() { if (scroll && cut && live()) { at = ScrollRules.move(at, 0, tape, gap, textHeight).first; build(); a11y.invalidateRoot(); invalidate() } }

    /** Колесо мыши. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!scroll || e.actionMasked != MotionEvent.ACTION_SCROLL || e.source and InputDevice.SOURCE_CLASS_POINTER == 0) return super.onGenericMotionEvent(e)
        if (!live()) return true
        stop(); onRoll?.invoke(); drag(-e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 64 * density); rest(byHand = true)
        return true
    }

    private fun words(n: Node): List<IntRange> {
        val para = n.seg.c.paras[n.seg.para]
        val (a, b) = nodeRange(n.seg)
        return Pronounce.WORD.findAll(para.text).filter { it.range.first in a until b }
            .map { para.start + it.range.first..para.start + it.range.last }.toList()
    }

    /** Конец куска абзаца на странице. */
    private fun end(n: Node): Int = n.seg.c.paras[n.seg.para].let { p -> p.start + min(nodeRange(n.seg).second, p.text.length) }

    /** Картинка узла абзаца, если она есть в книге (иначе клик - "Читать отсюда"). */
    private fun imageOf(n: Node): ImageRef? = if (n.note != null) null else n.seg.c.ref(n.seg.para)?.takeIf { it.key.isNotEmpty() }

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
            val edge = id == nodes.first(::seen).id || id == nodes.last(::seen).id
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
            onZone?.invoke(z)   // у свитка дальше [rest]
            return true
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> scroll(Zone.NEXT)
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> scroll(Zone.PREV)
            else -> super.performAccessibilityAction(host, action, args)
        }

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            return (noteAt(x, y + drift) ?: nodes.firstOrNull { it.bounds.contains(x, y + drift) })?.id ?: INVALID_ID
        }

        override fun getVisibleVirtualViews(ids: MutableList<Int>) { for (n in nodes) if (seen(n)) ids += n.id }

        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            val n = node(id)
            if (n == null) { node.contentDescription = ""; node.setBoundsInParent(Rect(0, 0, 1, 1)); return }
            node.setBoundsInParent(Rect().also { n.bounds.roundOut(it); it.offset(0, -drift); if (scroll) it.intersect(0, 0, width, height) })
            node.isClickable = true
            if (n.note != null) {
                node.contentDescription = n.text
                node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
                return
            }
            node.text = n.text
            node.addAction(AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK,
                context.getString(if (imageOf(n) != null) R.string.reader_open_image else R.string.reader_read_from_here)))
            val kind = n.seg.c.paras[n.seg.para].kind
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
                val p = n.seg.c.paras[n.seg.para]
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
                    onPronounce?.invoke(n.seg.c.paras[n.seg.para].start, words(n))
                action == R.id.reader_lookup && n.note == null -> onLookup?.invoke(n.seg.c.paras[n.seg.para].start, words(n))
                action == R.id.reader_term && n.note == null -> onTerm?.invoke(n.seg.c.paras[n.seg.para].start, words(n))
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

/** На сколько полос по ширине делят гнутый лист. */
private const val SLATS = 24
/** На сколько полос делят заворот листа и лист под ним, и наклон заворота, градусы. */
private const val ROUND = 14
private const val STEPS = 10
private const val ROLL = 7f

/** Лист, который уходит влево и поднимается к читателю: на каждую из [n] + 1 вертикалей место по ширине и увеличение, все в долях ширины.
 * Правый край идет ровно за [p]. [curved] - левая часть круче правой, иначе лист плоский. */
internal fun bent(p: Float, curved: Boolean, n: Int): FloatArray {
    val t = min(1f, p / if (curved) 0.2f else 0.35f); val rise = t * t * (3 - 2 * t)
    val steep = (if (curved) 1.05f else 0.38f) * rise
    var z = (if (curved) 0.35f else 0.2f) * p; var x = 1 - p
    val out = FloatArray(2 * n + 2); out[2 * n] = x; out[2 * n + 1] = 1 / (1 - z / EYE)
    for (i in n - 1 downTo 0) {
        val a = steep * if (curved) 0.3f + 0.7f * (1 - (i + 0.5f) / n).pow(1.5f) else 1f
        z += sin(a) / n; val s = 1 / (1 - z / EYE); x -= cos(a) * s / n
        out[2 * i] = x; out[2 * i + 1] = s
    }
    return out
}
/** Глаз от страницы, в ее ширинах. */
private const val EYE = 3.2f
