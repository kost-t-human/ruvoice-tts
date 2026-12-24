package ru.kost.ruvoice.reader

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** Прокрутка по высоте своего текста, но не выше трети экрана и половины того, что ей дают: под ней страница книги или список. */
class LowScroll(ctx: Context, attrs: AttributeSet?) : ScrollView(ctx, attrs) {
    override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels / 3).let { if (MeasureSpec.getMode(h) == MeasureSpec.UNSPECIFIED) it else minOf(it, MeasureSpec.getSize(h) / 2) }, MeasureSpec.AT_MOST))
}
