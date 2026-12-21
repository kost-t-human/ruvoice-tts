package ru.kost.ruvoice.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.ParaKind
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Зоны касания: левая треть, середина, правая треть. Свайп влево = NEXT, вправо = PREV. */
enum class Zone { PREV, CENTER, NEXT }

/**
 * Одна страница книги: текст из StaticLayout главы, под ним подсветка предложения и слова, на левом поле полоса
 * "где уснул". BookPages верстается по [textWidth] x [textHeight]. TalkBack видит абзацы страницы и метки сносок
 * отдельными виртуальными узлами, сама View подписана "Страница N из M".
 */
class PageView(ctx: Context) : View(ctx) {
    private val prefs = ReadingPrefs(ctx)

    /** Книга, из которой берутся layout страниц, номер и картинки. Ставится до [page]. */
    var book: BookPages? = null
        set(v) { field?.onImageLoaded = null; field = v; v?.onImageLoaded = { invalidate() } }

    /**
     * Текущая страница. После BookPages.relayout старый Page недействителен (layoutFor построил бы главу уже по
     * новой ширине, а строки Page от старой): хозяин берет страницу заново через pageAt и присваивает сюда. До этого
     * View рисует старую верстку. Присвоить ту же страницу заново можно, чтобы обновить номер в подписи: фокус TalkBack
     * при этом остается где был.
     */
    var page: Page? = null
        set(v) {
            val old = field; val oldLayout = chapterLayout
            field = v
            val b = book
            chapterLayout = if (v != null && b != null) b.layoutFor(v) else null
            contentDescription = v?.let { b?.number(it) }?.let { (n, t) ->
                context.getString(if (b!!.estimated()) R.string.reader_page_about else R.string.reader_page_of, n, t)
            } ?: context.getString(R.string.reader_page)
            refresh(moveFocus = v != old || chapterLayout !== oldLayout)
        }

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
    private fun theme() = prefs.theme.resolve(systemNight())

    var onZone: ((Zone) -> Unit)? = null
    /** Долгое нажатие по тексту и "Читать отсюда" у TalkBack (смещение начала абзаца на странице). */
    var onLongPress: ((offset: Int, x: Float, y: Float) -> Unit)? = null
    var onNote: ((id: String) -> Unit)? = null
    /** Действие TalkBack на узле картинки: открыть ее (просмотр - хозяин). */
    var onImage: ((ImageRef) -> Unit)? = null
    /** Действие TalkBack "Произношение" на абзаце: начало абзаца и сквозные диапазоны его слов на странице. */
    var onPronounce: ((paraStart: Int, words: List<IntRange>) -> Unit)? = null
    /** Вертикальный свайп по левой кромке (10 % ширины): dy в px, вниз положительно. */
    var onEdgeSwipe: ((dy: Float) -> Unit)? = null

    @VisibleForTesting internal var chapterLayout: ChapterLayout? = null
    @VisibleForTesting internal var onDrawn: (() -> Unit)? = null
    /** Длительность последнего onDraw (замер в тесте). */
    @VisibleForTesting internal var drawNs = 0L
    /** Сколько раз фокус TalkBack переносился на первый абзац (решение, даже если фокуса не было). */
    @VisibleForTesting internal var focusMoves = 0
    @VisibleForTesting internal val wordPath = Path()
    private val sentencePath = Path()
    private var sentence: IntRange? = null
    private var word: IntRange? = null
    private var sleptRange: IntRange? = null
    private var sleptRect: RectF? = null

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
    /** Узел TalkBack: абзац (note == null) или метка сноски. */
    private class Node(val seg: Seg, val note: NoteRef?, val bounds: RectF, val text: String, val offset: Int)
    private var segs = emptyList<Seg>()
    private var nodes = emptyList<Node>()

    /** Краска подсветки: заливка, у темы с контуром (CONTRAST) STROKE. */
    @VisibleForTesting internal val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accents = IntArray(2)

    private val a11y = Helper()

    init {
        isFocusable = true
        isClickable = true
        ViewCompat.setAccessibilityDelegate(this, a11y)
    }

    /** Подсветка: сквозные смещения, IntRange включительно; null - убрать. Текст страницы при этом не перерисовывается
     *  (лежит готовой картинкой), меняются только пути подсветки. */
    fun highlight(sentence: IntRange?, word: IntRange?) {
        if (sentence != this.sentence) { this.sentence = sentence; fill(sentence, sentencePath) }
        this.word = word; fill(word, wordPath)
        invalidate()
    }

    /** Проспанный кусок: полоса на левом поле напротив его строк на этой странице. */
    fun slept(range: IntRange?) {
        sleptRange = range
        sleptBar(); invalidate()
    }

    fun offsetAt(x: Float, y: Float): Int? {
        val c = chapterLayout ?: return null
        val s = segs.firstOrNull { y >= it.top && y < it.bottom } ?: return null
        val l = c.layouts[s.para]
        val line = l.getLineForVertical((y - s.origin).toInt()).coerceIn(s.l0, s.l1 - 1)
        return c.modelOffset(s.para, l.getOffsetForHorizontal(line, x - textLeft))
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

    private fun refresh(moveFocus: Boolean = true) {
        val c = chapterLayout
        val p = page
        segs = if (c == null || p == null) emptyList() else segsOf(c, p)
        nodes = if (c == null) emptyList() else segs.flatMap { s -> nodesOf(c, s) }
        paths(); sleptBar()
        // фокус TalkBack был на узле старой страницы: переносим на первый абзац новой, иначе он висит на пустом id
        val focused = a11y.accessibilityFocusedVirtualViewId
        a11y.invalidateRoot()
        if (moveFocus) focusMoves++
        if (moveFocus && focused != ExploreByTouchHelper.INVALID_ID) {
            val provider = a11y.getAccessibilityNodeProvider(this)
            if (nodes.isNotEmpty()) provider?.performAction(0, AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS, null)
            else provider?.performAction(focused, AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null)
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
            else l.text.subSequence(a, b).toString().replace('\u00A0', ' ').trim()  // неразрывный пробел TalkBack читает как символ
        if (text.isEmpty()) return emptyList()
        val out = arrayListOf(Node(s, null, RectF(textLeft.toFloat(), s.top, (width - textRight).toFloat(), s.bottom), text, c.modelOffset(s.para, a)))
        if (para.kind == ParaKind.IMAGE) return out
        val min = 48 * density
        for (nr in para.notes) {
            val la = nr.at - nr.label.length
            if (la < a || la >= b || nr.at > l.text.length) continue
            val line = l.getLineForOffset(la)
            val x0 = l.getPrimaryHorizontal(la)
            val x1 = if (nr.at >= l.getLineEnd(line)) l.getLineRight(line) else l.getPrimaryHorizontal(nr.at)
            val r = RectF(min(x0, x1), l.getLineTop(line).toFloat(), max(x0, x1), l.getLineBottom(line).toFloat())
            r.offset(textLeft.toFloat(), s.origin)
            r.inset(-max(0f, (min - r.width()) / 2), -max(0f, (min - r.height()) / 2))
            out += Node(s, nr, r, context.getString(R.string.reader_note, nr.label.filter { it.isLetterOrDigit() }.ifEmpty { nr.label }), para.start + la)
        }
        return out
    }

    private fun paths() {
        fill(sentence, sentencePath); fill(word, wordPath)
    }

    /** Выделение диапазона только по строкам этой страницы (слово, перенесенное через край, - по куску на каждой). */
    private fun fill(r: IntRange?, out: Path) {
        out.reset()
        val c = chapterLayout ?: return
        if (r == null) return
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
            c.layouts[s.para].getSelectionPath(a, b, tmp)
            tmp.offset(textLeft.toFloat(), s.origin)
            out.addPath(tmp)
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
    private fun mark(t: ReaderTheme): Int = if (t.outline) t.accent else readableColor(accent(t), t.bg)

    /** Цвет подсветки: пресет prefs.highlightColor, иначе акцент темы (у CONTRAST черный), иначе Material по дню/ночи. */
    private fun accent(t: ReaderTheme): Int {
        val preset = HIGHLIGHT_COLORS[prefs.highlightColor]
        if (preset != 0) return preset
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

    private fun picture(c: ChapterLayout, p: Page, t: ReaderTheme): Picture {
        val acc = mark(t)
        val text = t.text
        val key = PicKey(c, p, text, acc, width, height)
        pictures[key]?.let { return it }
        val pic = Picture()
        val canvas = pic.beginRecording(width, height)
        for (s in if (p == page && c === chapterLayout) segs else segsOf(c, p)) {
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
        pic.endRecording()
        pictures[key] = pic
        while (pictures.size > 3) pictures.remove(pictures.keys.first())  // текущая и две соседние
        return pic
    }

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
    private fun drawImages(canvas: Canvas, c: ChapterLayout, t: ReaderTheme) {
        for (s in segs) {
            val box = c.image(s.para) ?: continue
            val r = imageRect(c, s, box)
            val bmp = book?.bitmap(box)
            if (bmp != null) {
                imagePaint.alpha = if (t.dark && prefs.dimImagesAtNight) 217 else 255  // 85 % на темном фоне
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
            if (t.outline) {  // подсветка рамкой поверх текста, без полупрозрачной заливки (серого)
                canvas.drawPicture(picture(c, p, t)); drawImages(canvas, c, t)
                fill.style = Paint.Style.STROKE; fill.color = mark(t)
                fill.strokeWidth = 1.5f * density; canvas.drawPath(sentencePath, fill)
                fill.strokeWidth = 3f * density; canvas.drawPath(wordPath, fill)
                fill.style = Paint.Style.FILL
                sleptRect?.let { fill.color = mark(t); canvas.drawRect(it, fill) }
                fill.style = Paint.Style.STROKE
            } else {
                fill.style = Paint.Style.FILL
                fill.color = ColorUtils.setAlphaComponent(acc, 38); canvas.drawPath(sentencePath, fill)   // 15 %
                fill.color = ColorUtils.setAlphaComponent(acc, 89); canvas.drawPath(wordPath, fill)       // 35 %
                canvas.drawPicture(picture(c, p, t)); drawImages(canvas, c, t)
                sleptRect?.let { fill.color = ColorUtils.setAlphaComponent(acc, 128); canvas.drawRect(it, fill) }  // 50 %
            }
        }
        val dim = prefs.dimAlpha()  // яркость ниже минимума окна: черный слой поверх страницы
        if (dim > 0) canvas.drawColor(Color.argb(dim, 0, 0, 0))
        drawNs = System.nanoTime() - t0
        onDrawn?.invoke()
    }

    private fun tap(x: Float, y: Float) {
        nodes.firstOrNull { it.note != null && it.bounds.contains(x, y) }?.let { onNote?.invoke(it.note!!.id); return }
        val m = prefs.tapZonesMirrored
        when {
            x < width / 3f -> onZone?.invoke(if (m) Zone.NEXT else Zone.PREV)
            x > width * 2 / 3f -> onZone?.invoke(if (m) Zone.PREV else Zone.NEXT)
            // средняя треть по картинке открывает ее; по бокам картинки листание как везде (картинка во всю ширину
            // иначе отняла бы зоны листания у целой страницы)
            else -> imageAt(x, y)?.takeIf { onImage != null }?.let { onImage!!(it) } ?: performClick()
        }
    }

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
        var swiped = false  // в этом жесте уже меняли яркость: fling не листает
        override fun onDown(e: MotionEvent): Boolean { edge = e.x < width * 0.1f; swiped = false; return true }
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(e.x, e.y); return true }
        override fun onLongPress(e: MotionEvent) { offsetAt(e.x, e.y)?.let { onLongPress?.invoke(it, e.x, e.y) } }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (edge && e1 != null && abs(e2.y - e1.y) > abs(e2.x - e1.x)) onEdgeSwipe?.let { swiped = true; it(-dy) }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (swiped || abs(vx) <= abs(vy)) return false
            onZone?.invoke(if (vx < 0) Zone.NEXT else Zone.PREV)
            return true
        }
    }).apply { setOnDoubleTapListener(null) }  // иначе второй быстрый тап (листают подряд) уходит в onDoubleTap и теряется

    @SuppressLint("ClickableViewAccessibility")  // клик идет через tap -> performClick
    override fun onTouchEvent(e: MotionEvent): Boolean = gestures.onTouchEvent(e)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val z = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> Zone.PREV
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> Zone.NEXT
            else -> return super.onKeyDown(keyCode, event)
        }
        onZone?.invoke(z)
        return true
    }

    override fun dispatchHoverEvent(e: MotionEvent): Boolean = a11y.dispatchHoverEvent(e) || super.dispatchHoverEvent(e)

    override fun onFocusChanged(gain: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(gain, direction, previous)
        a11y.onFocusChanged(gain, direction, previous)
    }

    private fun words(n: Node): List<IntRange> {
        val c = chapterLayout ?: return emptyList()
        val para = c.paras[n.seg.para]
        val (a, b) = c.lineRange(n.seg)
        return WORD.findAll(para.text).filter { it.range.first in a until b }
            .map { para.start + it.range.first..para.start + it.range.last }.toList()
    }

    /** Картинка узла абзаца, если она есть в книге (иначе клик - "Читать отсюда"). */
    private fun imageOf(n: Node): ImageRef? = if (n.note != null) null else chapterLayout?.ref(n.seg.para)?.takeIf { it.key.isNotEmpty() }

    private inner class Helper : ExploreByTouchHelper(this) {
        // Листание для TalkBack/Jieshuo: при исследовании касанием зон нет, двойной тап по абзацу = "Читать отсюда".
        override fun onPopulateNodeForHost(node: AccessibilityNodeInfoCompat) {
            node.isScrollable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)
            node.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD)
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> { onZone?.invoke(Zone.NEXT); true }
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> { onZone?.invoke(Zone.PREV); true }
            else -> super.performAccessibilityAction(host, action, args)
        }

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            val i = nodes.indexOfFirst { it.note != null && it.bounds.contains(x, y) }
            if (i >= 0) return i
            val j = nodes.indexOfFirst { it.note == null && it.bounds.contains(x, y) }
            return if (j >= 0) j else INVALID_ID
        }

        override fun getVisibleVirtualViews(ids: MutableList<Int>) { ids.addAll(nodes.indices) }

        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            val n = nodes.getOrNull(id)
            if (n == null) { node.contentDescription = ""; node.setBoundsInParent(Rect(0, 0, 1, 1)); return }
            node.setBoundsInParent(Rect().also { n.bounds.roundOut(it) })
            if (n.note != null) {
                node.contentDescription = n.text
                node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
                return
            }
            node.text = n.text
            node.addAction(AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK,
                context.getString(if (imageOf(n) != null) R.string.reader_open_image else R.string.reader_read_from_here)))
            val kind = chapterLayout?.paras?.get(n.seg.para)?.kind
            if (kind != ParaKind.IMAGE) node.addAction(AccessibilityActionCompat(R.id.reader_pronounce, context.getString(R.string.reader_pronounce)))
            else if (imageOf(n) != null) node.addAction(AccessibilityActionCompat(R.id.reader_read_here, context.getString(R.string.reader_read_from_here)))
            node.isHeading = kind == ParaKind.TITLE || kind == ParaKind.SUBTITLE
        }

        override fun onPerformActionForVirtualView(id: Int, action: Int, args: Bundle?): Boolean {
            val n = nodes.getOrNull(id) ?: return false
            when {
                action == AccessibilityNodeInfoCompat.ACTION_CLICK && n.note != null -> onNote?.invoke(n.note.id)
                action == AccessibilityNodeInfoCompat.ACTION_CLICK && imageOf(n) != null -> onImage?.invoke(imageOf(n)!!)
                action == AccessibilityNodeInfoCompat.ACTION_CLICK || (action == R.id.reader_read_here && n.note == null) -> onLongPress?.invoke(n.offset, n.bounds.centerX(), n.bounds.centerY())
                action == R.id.reader_pronounce && n.note == null ->
                    onPronounce?.invoke(chapterLayout?.paras?.get(n.seg.para)?.start ?: return false, words(n))
                else -> return false
            }
            return true
        }
    }

    private companion object {
        val WORD = Regex("[\\p{L}\\p{M}]+(?:[-'\u2019][\\p{L}\\p{M}]+)*")
    }
}
