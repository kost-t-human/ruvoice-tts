package ru.kost.ruvoice.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Громкость книги [gain], "разборчивее в шуме" [clear], мягкость [soft] (на сколько дБ тише верх) и отзвук комнаты [room] (процентов
 * от громкости голоса) поверх готового звука плеера. Запись в файл идет мимо. */
data class BookSound(val gain: Float = 1f, val clear: Boolean = false, val soft: Int = 0, val room: Int = 0) {
    /** Кусок [pcm] с этой громкостью и тембром; менять нечего - он сам. [state] ([STATE] чисел) - хвост фильтров и комнаты с прошлого
     * куска, здесь же остается хвост этого. */
    fun apply(pcm: ShortArray, sampleRate: Int, state: DoubleArray): ShortArray {
        if (!clear) state.fill(0.0, 0, SOFT)
        if (soft == 0) state.fill(0.0, SOFT, ROOM)
        if (room == 0) state.fill(0.0, ROOM, STATE)
        if (gain == 1f && !clear && soft == 0 && room == 0) return pcm
        val x = Pcm.toFloat(pcm)
        if (clear) filter(x, state, 0, cut(150.0, 0.707, sampleRate), bell(300.0, 0.7, -3.0, sampleRate), bell(2300.0, 0.6, 4.0, sampleRate))
        if (soft != 0) filter(x, state, SOFT, shelf(4500.0, 0.7, -soft.toDouble(), sampleRate))
        if (room != 0) room(x, room / 100.0, sampleRate, state)
        Pcm.gain(x, gain, sampleRate)
        return Pcm.toPcm16(x)
    }

    companion object {
        // где в state чей хвост: "разборчивее" (срез ниже 150 Гц, -3 дБ у 300 Гц - гул, +4 дБ широко у 2300 Гц - согласные), мягкость, комната
        private const val SOFT = 6
        private const val ROOM = 8
        /** Линии задержки комнаты, мс: до первого отражения, четыре гребенки, две фазовые. */
        private val LINES = doubleArrayOf(8.0, 17.3, 19.9, 23.1, 26.7, 5.1, 1.7)
        /** Самая высокая частота, под нее место в state. */
        private const val MAX_SR = 48000
        private const val TAILS = ROOM + 8   // перед линиями: место в них (линий семь, счет один) и хвосты фильтров
        val STATE = TAILS + LINES.sumOf { size(it, MAX_SR) }
        private fun size(ms: Double, sr: Int) = (sr * ms / 1000).toInt()
        /** За сколько секунд отзвук стихает на 60 дБ. */
        private const val DECAY = 0.3
        /** Сколько верха съедает каждое отражение. */
        private const val DAMP = 0.35
        /** Отзвук голоса без поправки громче самого голоса в 1 / WET раз: одинаково у разных голосов и темпов (замер 29.12.2026: 0,296-0,301). */
        private const val WET = 0.3

        /** Небольшая комната по Шрёдеру: гребенки дают отзвук, фазовые его сгущают. [level] - громкость отзвука к громкости голоса; вместе они
         * не громче голоса без комнаты. */
        private fun room(x: FloatArray, level: Double, sr: Int, state: DoubleArray) {
            val len = IntArray(LINES.size) { size(LINES[it], sr) }
            val at = IntArray(LINES.size); at[0] = TAILS
            for (i in 1 until LINES.size) at[i] = at[i - 1] + size(LINES[i - 1], MAX_SR)
            val g = DoubleArray(LINES.size) { 10.0.pow(-3 * LINES[it] / 1000 / DECAY) }
            val low = exp(-2 * PI * 200 / sr); val high = exp(-2 * PI * 6000 / sr)   // в отзвуке ни гула, ни шипения
            val wet = level * WET; val all = 1 / sqrt(1 + level * level)
            var n = state[ROOM].toLong()
            for (k in x.indices) {
                fun cell(i: Int) = at[i] + (n % len[i]).toInt()
                val dry = x[k].toDouble()
                var c = cell(0); val far = state[c]; state[c] = dry
                val h = (1 + low) / 2 * (far - state[ROOM + 1]) + low * state[ROOM + 2]
                state[ROOM + 1] = far; state[ROOM + 2] = h
                val s = (1 - high) * h + high * state[ROOM + 3]; state[ROOM + 3] = s
                var y = 0.0
                for (i in 1..4) {
                    c = cell(i); val w = DAMP * state[ROOM + 3 + i] + (1 - DAMP) * g[i] * state[c]
                    state[ROOM + 3 + i] = w; state[c] = s + w; y += s + w
                }
                for (i in 5..6) { c = cell(i); val old = state[c]; val v = y + 0.6 * old; state[c] = v; y = old - 0.6 * v }
                x[k] = ((dry + y * wet) * all).toFloat()
                n++
            }
            state[ROOM] = n.toDouble()
        }

        /** Фильтры [all] один за другим, их хвосты в [state] с места [from]. */
        private fun filter(x: FloatArray, state: DoubleArray, from: Int, vararg all: DoubleArray) {
            for ((j, c) in all.withIndex()) {
                val (b0, b1, b2, a1, a2) = c; val i = from / 2 + j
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
        private fun shelf(hz: Double, slope: Double, db: Double, sr: Int): DoubleArray {
            val w = 2 * PI * hz / sr; val c = cos(w); val a = 10.0.pow(db / 40); val q = 2 * sqrt(a) * sin(w) / 2 * sqrt((a + 1 / a) * (1 / slope - 1) + 2)
            return norm(a * (a + 1 + (a - 1) * c + q), -2 * a * (a - 1 + (a + 1) * c), a * (a + 1 + (a - 1) * c - q), a + 1 - (a - 1) * c + q, 2 * (a - 1 - (a + 1) * c), a + 1 - (a - 1) * c - q)
        }
        private fun norm(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) = doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }
}
