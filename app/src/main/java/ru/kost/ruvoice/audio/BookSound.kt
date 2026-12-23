package ru.kost.ruvoice.audio

/** Громкость книги [gain] поверх готового звука плеера. Запись в файл идет мимо. */
data class BookSound(val gain: Float = 1f) {
    /** Кусок [pcm] с этой громкостью; менять нечего - он сам. */
    fun apply(pcm: ShortArray, sampleRate: Int): ShortArray {
        if (gain == 1f) return pcm
        val x = Pcm.toFloat(pcm)
        Pcm.gain(x, gain, sampleRate)
        return Pcm.toPcm16(x)
    }
}
