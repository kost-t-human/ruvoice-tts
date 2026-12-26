package ru.kost.ruvoice.reader

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.widget.ScrollView

/** Прокрутка по высоте своего текста, но не выше трети экрана и половины того, что ей дают: под ней страница книги или список. */
class LowScroll(ctx: Context, attrs: AttributeSet?) : ScrollView(ctx, attrs) {
    /** Самое большое, что давали. Окно по содержимому система меряет несколько раз, дальше уже его собственной высотой: половина от нее
     * обрезала строку, под которой пусто. */
    private var most = 0

    override fun onConfigurationChanged(c: Configuration?) { super.onConfigurationChanged(c); most = 0 }

    override fun onMeasure(w: Int, h: Int) {
        val given = MeasureSpec.getSize(h); val third = resources.displayMetrics.heightPixels / 3
        super.onMeasure(w, when (MeasureSpec.getMode(h)) {
            MeasureSpec.EXACTLY -> h
            MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(third, MeasureSpec.AT_MOST)
            else -> { most = maxOf(most, given); MeasureSpec.makeMeasureSpec(minOf(given, most / 2, third), MeasureSpec.AT_MOST) }
        })
    }
}
