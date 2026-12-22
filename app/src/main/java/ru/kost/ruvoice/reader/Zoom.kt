package ru.kost.ruvoice.reader

import kotlin.math.min

/** Положение картинки [iw] x [ih] на экране [vw] x [vh] при просмотре: при масштабе 1 влезает целиком, увеличенная не
 * отрывается от краев экрана. Без Android. */
class Zoom(private val vw: Float, private val vh: Float, iw: Float, ih: Float) {
    private val fit = min(vw / iw, vh / ih)
    private val w0 = iw * fit
    private val h0 = ih * fit
    var scale = 1f; private set
    /** Левый верхний угол картинки. */
    var x = 0f; private set
    var y = 0f; private set
    val w get() = w0 * scale
    val h get() = h0 * scale

    init { clamp() }

    /** Во сколько раз изменить масштаб вокруг точки. */
    fun by(f: Float, fx: Float, fy: Float) {
        val s = (scale * f).coerceIn(1f, MAX); val k = s / scale
        x = fx - (fx - x) * k; y = fy - (fy - y) * k; scale = s
        clamp()
    }

    fun pan(dx: Float, dy: Float) { x += dx; y += dy; clamp() }

    /** Двойной тап: увеличить в 2,5 раза или вернуть целиком. */
    fun toggle(fx: Float, fy: Float) = by(if (scale > 1f) 1 / scale else 2.5f, fx, fy)

    private fun clamp() {
        x = if (w <= vw) (vw - w) / 2 else x.coerceIn(vw - w, 0f)
        y = if (h <= vh) (vh - h) / 2 else y.coerceIn(vh - h, 0f)
    }

    companion object {
        const val MAX = 5f

        /** Делитель декодера (степень двойки) для картинки [w] x [h] на экране [vw] x [vh]: наименьший размер, при котором
         * вписанная картинка не мыльная. Больше четырех экранов пикселей не бывает: сторона не длиннее двух вписанных. */
        fun sample(w: Int, h: Int, vw: Int, vh: Int): Int {
            val f = min(1f, min(vw / w.toFloat(), vh / h.toFloat()))
            var s = 1
            while (w / (2 * s) >= w * f && h / (2 * s) >= h * f) s *= 2
            return s
        }
    }
}
