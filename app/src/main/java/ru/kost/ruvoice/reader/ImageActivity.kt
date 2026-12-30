package ru.kost.ruvoice.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.LoadedBook
import ru.kost.ruvoice.player.PlayerService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Картинки книги на весь экран: щипок, двойное касание, перетаскивание или кнопки, вбок - соседняя. Первой обложка. Чтение идет
 * дальше. Отдельный экран, а не окно: телефон поворачивают, чтобы рассмотреть широкую картинку. */
class ImageActivity : AppCompatActivity() {
    /** Живет, пока открыт просмотр, и поворот переживает. [page] - место показанной картинки в тексте, [COVER] - обложка, null - еще ни одной. */
    class Kept : ViewModel() {
        var page: Int? = null
        /** Книга не из плеера: прочитана ради картинок. */
        var book: LoadedBook? = null; private set
        var ready: () -> Unit = {}
        private var gone = false; private var job: Future<*>? = null

        fun load(app: Context, uri: Uri, then: () -> Unit) {
            ready = then; if (book != null) then() else if (job == null) job = reading.submit {
                val b = try { BookFiles.load(app, uri, PlayerService.store(app).get("$uri")?.title.orEmpty()) } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
                Handler(Looper.getMainLooper()).post { if (gone) close(b) else if (b != null) { book = b; ready() } }
            }
        }
        private fun close(b: LoadedBook?) { if (b != null) io.execute { b.close() } }
        override fun onCleared() { gone = true; ready = {}; job?.cancel(true); close(book) }
    }

    private val kept by lazy { ViewModelProvider(this)[Kept::class.java] }
    @VisibleForTesting internal lateinit var picture: ZoomView
    private var doc: BookDoc? = null; private var images: BookImageSource? = null
    /** Обложка; null - книга начинается не с нее. */
    private var cover: ByteArray? = null
    private var pages = emptyList<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContentView(R.layout.activity_image)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.controls)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        picture = ZoomView(this) { turn(it) }
        findViewById<ViewGroup>(R.id.picture).addView(picture)
        findViewById<View>(R.id.caption).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        for ((id, run) in listOf<Pair<Int, () -> Unit>>(R.id.close to ::finish, R.id.zoomIn to { picture.zoom(1.5f) }, R.id.zoomOut to { picture.zoom(1 / 1.5f) }, R.id.previous to { turn(-1) }, R.id.next to { turn(1) }))
            findViewById<View>(id).setOnClickListener { run() }
        val uri = intent.getStringExtra(URI)
        if (uri != null) { byUri(Uri.parse(uri)); return }
        // книга уже другая или процесс новый - показывать нечего
        val d = PlayerService.doc?.takeIf { System.identityHashCode(it) == intent.getIntExtra(BOOK, 0) }; val at = intent.getIntExtra(AT, -1)
        if (d?.images?.get(at) == null) { finish(); return }
        doc = d; images = PlayerService.images; pages = (d.pictures + at).distinct().sorted()
        show(kept.page ?: at)
        cover(d.cover)
    }

    /** Обложка сразу, остальные картинки - когда книга прочтется; открытую держит плеер. */
    private fun byUri(uri: Uri) = io.execute {
        val c = try { Covers.find(this, uri)?.bytes } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (c == null) { failed(); return@runOnUiThread }
            fun rest(d: BookDoc, i: BookImageSource?) { doc = d; images = i; pages = d.pictures; kept.page?.takeIf { it != COVER }?.let(::show); cover(c) }
            cover = c; pages = listOf(COVER); if ((kept.page ?: COVER) == COVER) show(COVER)
            val d = PlayerService.doc
            if (d != null && PlayerService.openUri == "$uri") rest(d, PlayerService.images)
            else kept.load(applicationContext, uri) { kept.book?.let { rest(it.doc, it.images) } }
        }
    }

    /** Поставить обложку [c] первой, если та же картинка не стоит в начале книги. */
    private fun cover(c: ByteArray?) {
        val d = doc ?: return; val i = images
        if (c == null) return arrows()
        io.execute {
            val twin = d.pictures.take(5).firstOrNull { at -> i?.bytes(d.images.getValue(at))?.contentEquals(c) == true }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                cover = c; if (twin == null) pages = listOf(COVER) + (pages - COVER) else if (kept.page == COVER) { kept.page = twin; caption(twin) }
                arrows()
            }
        }
    }

    private fun turn(by: Int) { pages.getOrNull(pages.indexOf(kept.page) + by)?.let(::show) }

    private fun show(at: Int) {
        val i = images; val c = cover; val ref = doc?.images?.get(at); val m = resources.displayMetrics; val first = kept.page == null; val moved = !first && kept.page != at
        kept.page = at
        caption(at); arrows()
        if (moved) picture.announceForAccessibility(picture.contentDescription)
        io.execute {
            val bmp = if (at == COVER) c?.let { load(it, m.widthPixels, m.heightPixels) } else ref?.let { r -> i?.let { load(it, r, m.widthPixels, m.heightPixels) } }
            runOnUiThread { if (!isDestroyed && kept.page == at) { if (bmp != null) picture.show(bmp) else if (first || pages.size < 2) failed() else picture.show(null) } }
        }
    }
    private fun failed() { Toast.makeText(this, R.string.reader_image_failed, Toast.LENGTH_LONG).show(); finish() }

    /** "3 из 17", а с подписью книги - и она. */
    private fun caption(at: Int) {
        val d = doc; val n = d?.pictures?.indexOf(at) ?: -1; val alt = d?.images?.get(at)?.spokenAlt().orEmpty()
        val place = if (at == COVER) getString(R.string.about_cover) else if (n < 0 || d!!.pictures.size < 2) "" else getString(R.string.picture_place, n + 1, d.pictures.size)
        val name = if (at == COVER) "" else if (alt.isEmpty()) getString(R.string.book_illustration) else getString(R.string.reader_image_alt, alt)
        picture.contentDescription = listOf(name, place).filter { it.isNotEmpty() }.joinToString(getString(R.string.list_comma))
        findViewById<TextView>(R.id.caption).let { it.text = listOf(place, alt).filter { s -> s.isNotEmpty() }.joinToString("\n"); (it.parent as View).visibility = if (it.text.isEmpty()) View.INVISIBLE else View.VISIBLE }
    }

    private fun arrows() {
        val i = pages.indexOf(kept.page)
        findViewById<View>(R.id.previous).visibility = if (i > 0) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.next).visibility = if (i in 0 until pages.size - 1) View.VISIBLE else View.INVISIBLE
    }

    /** Рассматривают картинку - не спят. */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) PlayerService.awake(); return super.dispatchTouchEvent(e) }
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {   // под чтецом вместо касания наведение
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) PlayerService.awake()
        return super.dispatchGenericMotionEvent(e)
    }

    /** Картинка со щипком, двойным касанием и перетаскиванием; расчеты в [Zoom]. [turn] - по целой картинке провели вбок: 1 следующая, -1 прежняя. */
    @SuppressLint("ClickableViewAccessibility")   // для чтеца те же действия - кнопки
    class ZoomView(ctx: Context, private val turn: (Int) -> Unit = {}) : View(ctx) {
        private var bmp: Bitmap? = null
        @VisibleForTesting internal var zoom: Zoom? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val paper = Paint().apply { color = Color.WHITE }

        fun show(b: Bitmap?) { bmp = b; fit() }
        fun zoom(by: Float) { zoom?.by(by, width / 2f, height / 2f); invalidate() }
        private fun fit() { zoom = bmp?.takeIf { width > 0 && height > 0 }?.let { Zoom(width.toFloat(), height.toFloat(), it.width.toFloat(), it.height.toFloat()) }; invalidate() }
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = fit()

        override fun onDraw(c: Canvas) {
            val b = bmp ?: return; val z = zoom ?: return
            val r = RectF(z.x, z.y, z.x + z.w, z.y + z.h)
            if (b.hasAlpha()) c.drawRect(r, paper)   // черные линии чертежа на черном экране не видны
            c.drawBitmap(b, null, r, paint)
        }

        private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoom?.by(d.scaleFactor, d.focusX, d.focusY); invalidate(); return true }
        })
        private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean { zoom?.toggle(e.x, e.y); invalidate(); return true }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean { if (!pinch.isInProgress) { zoom?.pan(-dx, -dy); invalidate() }; return true }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (!pinched && zoom?.scale == 1f && Math.abs(vx) > Math.abs(vy) * 1.5f) turn(if (vx < 0) 1 else -1)
                return true
            }
        })
        /** В этом касании был щипок: подняли второй палец - это не листание. */
        private var pinched = false
        override fun onTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) pinched = false else if (e.pointerCount > 1) pinched = true; pinch.onTouchEvent(e); gestures.onTouchEvent(e); return true }
    }

    companion object {
        private const val BOOK = "book"
        private const val AT = "at"
        private const val URI = "uri"
        private const val COVER = -1
        private val reading = Executors.newSingleThreadExecutor { Thread(it, "picture-book") }
        private val io = Executors.newSingleThreadExecutor { Thread(it, "picture") }

        /** Картинка книги [doc] на месте [at]. */
        fun open(ctx: Context, doc: BookDoc, at: Int) =
            ctx.startActivity(Intent(ctx, ImageActivity::class.java).putExtra(BOOK, System.identityHashCode(doc)).putExtra(AT, at))

        /** Обложка книги [uri], за ней остальные картинки; книга может быть и не открыта. */
        fun open(ctx: Context, uri: String) = ctx.startActivity(Intent(ctx, ImageActivity::class.java).putExtra(URI, uri))

        /** Картинка под экран, целиком огромная не декодируется; null - не вышло. */
        @VisibleForTesting internal fun load(images: BookImageSource, ref: ImageRef, vw: Int, vh: Int): Bitmap? = try {
            images.bytes(ref)?.let { load(it, vw, vh) }
        } catch (e: OutOfMemoryError) { null }
        private fun load(bytes: ByteArray, vw: Int, vh: Int): Bitmap? = try {
            BookImages.size(bytes)?.let { (w, h) -> Zoom.sample(w, h, vw, vh).let { s -> BookImages.decode(bytes, (w + s - 1) / s, (h + s - 1) / s) } }
        } catch (e: OutOfMemoryError) { null }
    }
}
