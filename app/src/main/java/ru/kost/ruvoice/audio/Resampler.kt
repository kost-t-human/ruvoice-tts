package ru.kost.ruvoice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Частота чужого движка [from] в нашу [to], частями: сложенные вместе, они равны пересчитанному целиком. Книгу так читают часами, поэтому
 * не прямыми между отсчетами ([Pcm.resample]): они глушат верх и добавляют зеркальный призвук. */
class Resampler(private val from: Int, private val to: Int) {
    private val gcd = generateSequence(from to to) { (a, b) -> if (b == 0) null else b to a % b }.last().first
    private val up = to / gcd; private val down = from / gcd
    private val cut = minOf(1.0, to.toDouble() / from) * 0.94
    private val half = Math.ceil(HALF / minOf(1.0, to.toDouble() / from)).toInt()
    /** Окно sinc на каждую долю отсчета. */
    private val taps = if (from == to) emptyArray() else Array(up) { p ->
        val f = DoubleArray(2 * half) { k ->
            val x = k - half + 1 - p.toDouble() / up
            (if (x == 0.0) cut else sin(PI * cut * x) / (PI * x)) * (0.5 + 0.5 * cos(PI * x / half)).coerceAtLeast(0.0)
        }
        val sum = f.sum(); FloatArray(f.size) { (f[it] / sum).toFloat() }
    }
    private var buf = FloatArray(half - 1)   // перед первым отсчетом тишина
    private var at = 0L                      // следующий выходной отсчет
    private var base = -(half - 1).toLong()  // какой входной отсчет стоит в buf[0]

    /** Что готово после части [x]; [last] - и хвост. */
    fun add(x: FloatArray, last: Boolean): FloatArray {
        if (from == to) return x
        buf += if (last) x + FloatArray(half) else x
        val end = base + buf.size
        // нужен отсчет floor(at*down/up)+half
        val until = maxOf(at, ((end - half) * up + down - 1) / down)
        val out = FloatArray((until - at).toInt())
        for (n in out.indices) {
            val t = (at + n) * down; val w = taps[(t % up).toInt()]; val o = (t / up - half + 1 - base).toInt()
            var s = 0f; for (k in w.indices) s += w[k] * buf[o + k]
            out[n] = s
        }
        at = until
        val keep = (at * down / up - half + 1 - base).toInt().coerceIn(0, buf.size)
        if (keep > 0) { buf = buf.copyOfRange(keep, buf.size); base += keep }
        return out
    }
    private companion object { const val HALF = 12.0 }
}
