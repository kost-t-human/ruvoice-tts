package ru.kost.ruvoice.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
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
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.player.PlayerService
import java.util.concurrent.Executors

/** Иллюстрация на весь экран: щипок, двойное касание, перетаскивание или кнопки. Чтение идет дальше. Отдельный экран, а не
 * окно: телефон поворачивают, чтобы рассмотреть широкую картинку. */
class ImageActivity : AppCompatActivity() {
    @VisibleForTesting internal lateinit var picture: ZoomView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContentView(R.layout.activity_image)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.controls)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // книга уже другая или процесс новый - показывать нечего
        val doc = PlayerService.doc?.takeIf { System.identityHashCode(it) == intent.getIntExtra(BOOK, 0) }
        val ref = doc?.images?.get(intent.getIntExtra(AT, -1))
        if (ref == null) { finish(); return }
        val alt = ref.spokenAlt()
        picture = ZoomView(this)
        picture.contentDescription = if (alt.isEmpty()) getString(R.string.book_illustration) else getString(R.string.reader_image_alt, alt)
        findViewById<ViewGroup>(R.id.picture).addView(picture)
        findViewById<TextView>(R.id.caption).let { it.text = alt; if (alt.isEmpty()) (it.parent as View).visibility = View.INVISIBLE; it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        findViewById<View>(R.id.zoomIn).setOnClickListener { picture.zoom(1.5f) }
        findViewById<View>(R.id.zoomOut).setOnClickListener { picture.zoom(1 / 1.5f) }
        val images = PlayerService.images
        val m = resources.displayMetrics
        io.execute {
            val bmp = images?.let { load(it, ref, m.widthPixels, m.heightPixels) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (bmp != null) picture.show(bmp) else { Toast.makeText(this, R.string.reader_image_failed, Toast.LENGTH_LONG).show(); finish() }
            }
        }
    }

    /** Рассматривают картинку - не спят. */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) PlayerService.awake(); return super.dispatchTouchEvent(e) }
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {   // под чтецом вместо касания наведение
        if (e.actionMasked == MotionEvent.ACTION_HOVER_ENTER) PlayerService.awake()
        return super.dispatchGenericMotionEvent(e)
    }

    /** Картинка со щипком, двойным касанием и перетаскиванием; расчеты в [Zoom]. */
    @SuppressLint("ClickableViewAccessibility")   // для чтеца те же действия - кнопки
    class ZoomView(ctx: Context) : View(ctx) {
        private var bmp: Bitmap? = null
        @VisibleForTesting internal var zoom: Zoom? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val paper = Paint().apply { color = Color.WHITE }

        fun show(b: Bitmap) { bmp = b; fit() }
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
        })
        override fun onTouchEvent(e: MotionEvent): Boolean { pinch.onTouchEvent(e); gestures.onTouchEvent(e); return true }
    }

    companion object {
        private const val BOOK = "book"
        private const val AT = "at"
        private val io = Executors.newSingleThreadExecutor { Thread(it, "picture") }

        /** Картинка книги [doc] на месте [at]. */
        fun open(ctx: Context, doc: BookDoc, at: Int) =
            ctx.startActivity(Intent(ctx, ImageActivity::class.java).putExtra(BOOK, System.identityHashCode(doc)).putExtra(AT, at))

        /** Картинка под экран, целиком огромная не декодируется; null - не вышло. */
        @VisibleForTesting internal fun load(images: BookImageSource, ref: ImageRef, vw: Int, vh: Int): Bitmap? = try {
            images.bytes(ref)?.let { bytes ->
                BookImages.size(bytes)?.let { (w, h) -> Zoom.sample(w, h, vw, vh).let { s -> BookImages.decode(bytes, (w + s - 1) / s, (h + s - 1) / s) } }
            }
        } catch (e: OutOfMemoryError) { null }
    }
}
