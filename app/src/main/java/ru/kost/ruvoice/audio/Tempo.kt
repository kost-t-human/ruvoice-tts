package ru.kost.ruvoice.audio

import sonic.Sonic

/** Темп поверх готового PCM16. Вход уже насыщен в Pcm.toPcm16, внутри Sonic переполниться нечему. */
object Tempo {
    fun stretch(pcm: ShortArray, sampleRate: Int, rate: Float): ShortArray {
        if (rate == 1f || pcm.isEmpty()) return pcm
        return tail(Stream(sampleRate, rate).add(pcm, last = true), pcm, sampleRate)
    }

    /** Плеер растягивает куски одного звука порознь. Начало у Sonic как у исходного, а конец - где придется, и на стыке со следующим
     * куском был щелчок, у чужого движка по четыре стыка в секунду (жалоба 26.12.2026). Последние миллисекунды ставим исходные:
     * место перехода там, где волны совпали лучше всего. */
    private fun tail(out: ShortArray, src: ShortArray, sampleRate: Int): ShortArray {
        val fade = sampleRate * FADE_MS / 1000; val span = sampleRate * PERIOD_MS / 1000
        val q = out.size - fade - span / 2   // отсюда переход
        if (q < 0 || src.size < fade + span) return out
        val even = src.size - fade - span / 2   // тут длина не меняется: из похожих мест берем ближнее
        var best = even; var most = -Double.MAX_VALUE
        for (i in src.size - fade - span..src.size - fade) {
            var xy = 0.0; var xx = 1.0
            for (k in 0 until fade step 2) { val x = src[i + k].toDouble(); xy += x * out[q + k]; xx += x * x }
            val fit = (xy / Math.sqrt(xx)).let { it - Math.abs(it) * 0.2 * Math.abs(i - even) / (span / 2) }
            if (fit > most) { most = fit; best = i }
        }
        val end = out.copyOf(q + src.size - best)
        for (k in 0 until src.size - best) end[q + k] = if (k >= fade) src[best + k] else (out[q + k] + (src[best + k] - out[q + k]) * k / fade).toShort()
        return end
    }
    private const val FADE_MS = 5
    /** Длиннее периода самого низкого голоса: совпадение найдется всегда. */
    private const val PERIOD_MS = 15

    /** Тот же звук частями: сложенные вместе, они равны растянутому целиком. */
    class Stream(sampleRate: Int, private val tempo: Float) {
        private val sonic = Sonic(sampleRate, 1).apply { speed = tempo; pitch = 1f; rate = 1f; volume = 1f; chordPitch = false; quality = 0 }
        /** Что готово после части [pcm]; [last] - и хвост. */
        fun add(pcm: ShortArray, last: Boolean): ShortArray {
            if (tempo == 1f) return pcm
            sonic.writeShortToStream(pcm, pcm.size)
            if (last) sonic.flushStream()
            val out = ShortArray(sonic.samplesAvailable())
            val n = sonic.readShortFromStream(out, out.size)
            return if (n == out.size) out else out.copyOf(n)
        }
    }
}
