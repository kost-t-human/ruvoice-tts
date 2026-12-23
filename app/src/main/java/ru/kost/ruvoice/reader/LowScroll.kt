package ru.kost.ruvoice.reader

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** Прокрутка по высоте своего текста, но не выше трети экрана: лежит поверх страницы книги. */
class LowScroll(ctx: Context, attrs: AttributeSet?) : ScrollView(ctx, attrs) {
    override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels / 3, MeasureSpec.AT_MOST))
}
