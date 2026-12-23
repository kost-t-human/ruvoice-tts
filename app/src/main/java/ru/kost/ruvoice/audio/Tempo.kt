package ru.kost.ruvoice.audio

import sonic.Sonic

/** Темп поверх готового PCM16. Вход уже насыщен в Pcm.toPcm16, внутри Sonic переполниться нечему. */
object Tempo {
    fun stretch(pcm: ShortArray, sampleRate: Int, rate: Float): ShortArray {
        if (rate == 1f || pcm.isEmpty()) return pcm
        return Stream(sampleRate, rate).add(pcm, last = true)
    }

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
