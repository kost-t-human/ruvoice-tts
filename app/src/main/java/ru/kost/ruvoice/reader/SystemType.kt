package ru.kost.ruvoice.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import androidx.annotation.VisibleForTesting
import androidx.core.content.res.ResourcesCompat
import ru.kost.ruvoice.R

/** Оболочка телефона подменяет шрифты системы одним своим и не растягивает строки по ширине (жалоба с OnePlus 15, 27.12.2026). Проверяется
 * мерой и рисунком; где система делает как надо, все рисует она. */
object SystemType {
    @VisibleForTesting @Volatile internal var oneFont: Boolean? = null
    @VisibleForTesting @Volatile internal var stretches: Boolean? = null

    private fun width(t: Typeface) = TextPaint().apply { textSize = 100f; typeface = t }.measureText("жижимомлшWiMl")
    private val plain by lazy { width(Typeface.SANS_SERIF) }
    private val noSerif by lazy { width(Typeface.SERIF) == plain }
    private val noMono by lazy { width(Typeface.MONOSPACE) == plain }

    fun serif(ctx: Context): Typeface = if (oneFont ?: noSerif) own(ctx, R.font.book_serif) ?: Typeface.SERIF else Typeface.SERIF
    fun mono(ctx: Context): Typeface = if (oneFont ?: noMono) own(ctx, R.font.book_mono) ?: Typeface.MONOSPACE else Typeface.MONOSPACE
    private fun own(ctx: Context, id: Int) = try { ResourcesCompat.getFont(ctx, id) } catch (e: Exception) { null }

    /** Выравнивая по ширине, система и правда растягивает строку. До Android 8 выравнивания нет вовсе. */
    val justifies: Boolean get() = stretches ?: drawn
    private val drawn by lazy {
        if (Build.VERSION.SDK_INT < 26) return@lazy true
        val p = TextPaint().apply { textSize = 40f; color = -1 }; val w = p.measureText("нннн нннн нннн нн").toInt()   // четвертое слово не влезет
        val l = StaticLayout.Builder.obtain("нннн ".repeat(12), 0, 60, p, w).setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD).build()
        val b = Bitmap.createBitmap(w, l.getLineBottom(0), Bitmap.Config.ARGB_8888).also { l.draw(Canvas(it)) }
        (w - 10 until w).any { x -> (0 until b.height).any { b.getPixel(x, it) != 0 } }
    }

    /** Растянуть сами пробелы строки [from, to) на [add] px каждый: мера и рисунок сойдутся без участия системы. */
    fun stretch(text: Spannable, from: Int, to: Int, add: Float) {
        for (i in from until to) if (text[i] == ' ') text.setSpan(Gap(add), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    private class Gap(val add: Float) : MetricAffectingSpan() {
        override fun updateMeasureState(p: TextPaint) { p.letterSpacing += add / (p.textSize * p.textScaleX) }
        override fun updateDrawState(p: TextPaint) = updateMeasureState(p)
    }
}
