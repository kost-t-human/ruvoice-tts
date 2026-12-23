package ru.kost.ruvoice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** Громкость книги [gain] и "разборчивее в шуме" [clear] поверх готового звука плеера. Запись в файл идет мимо. */
data class BookSound(val gain: Float = 1f, val clear: Boolean = false) {
    /** Кусок [pcm] с этой громкостью и тембром; менять нечего - он сам. [state] ([STATE] чисел) - хвост фильтра с прошлого куска,
     * здесь же остается хвост этого. */
    fun apply(pcm: ShortArray, sampleRate: Int, state: DoubleArray): ShortArray {
        if (!clear) state.fill(0.0)
        if (gain == 1f && !clear) return pcm
        val x = Pcm.toFloat(pcm)
        if (clear) filter(x, sampleRate, state)
        Pcm.gain(x, gain, sampleRate)
        return Pcm.toPcm16(x)
    }

    companion object {
        const val STATE = 6

        /** Срез ниже 150 Гц, -3 дБ у 300 Гц (гул), +4 дБ широко у 2300 Гц (согласные): в шуме метро разборчивее, чем просто громче. */
        private fun filter(x: FloatArray, sr: Int, state: DoubleArray) {
            for ((i, c) in listOf(cut(150.0, 0.707, sr), bell(300.0, 0.7, -3.0, sr), bell(2300.0, 0.6, 4.0, sr)).withIndex()) {
                val (b0, b1, b2, a1, a2) = c
                var s1 = state[2 * i]; var s2 = state[2 * i + 1]
                for (k in x.indices) {
                    val v = x[k].toDouble(); val y = b0 * v + s1
                    s1 = b1 * v - a1 * y + s2; s2 = b2 * v - a2 * y
                    x[k] = y.toFloat()
                }
                state[2 * i] = s1; state[2 * i + 1] = s2
            }
        }

        // формулы RBJ (Audio EQ Cookbook), те же, что highpass и equalizer в ffmpeg: образцы слушали через него
        private fun cut(hz: Double, q: Double, sr: Int): DoubleArray {
            val w = 2 * PI * hz / sr; val al = sin(w) / (2 * q); val c = cos(w)
            return norm((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al)
        }
        private fun bell(hz: Double, q: Double, db: Double, sr: Int): DoubleArray {
            val w = 2 * PI * hz / sr; val al = sin(w) / (2 * q); val c = cos(w); val a = 10.0.pow(db / 40)
            return norm(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
        }
        private fun norm(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) = doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }
}
