package ru.kost.ruvoice

import java.util.Locale

/** Что сказать движку, который играет звук сам ([Prefs.fgAloud]). */
data class Aloud(val text: String, val pkg: String, val voice: String, val rate: Float, val pitch: Float, val locale: Locale) {
    /** Надвое по доле звука: [at] из [size] сэмплов места в плеере ([samples]), на начале слова. */
    fun split(at: Int, size: Int): Pair<Aloud, Aloud> {
        val k = Math.round(at.toDouble() * text.length / size).toInt().coerceIn(0, text.length)
        return copy(text = text.substring(0, k)) to copy(text = text.substring(k))
    }

    companion object {
        /** Сколько звучит знак на обычном темпе: в среднем, у самого медленного и быстрее чего не бывает. */
        const val CHAR_MS = 65
        const val SLOW_MS = 200
        const val FAST_MS = 15
        /** Длиннее не даем: DmitryTTS ждет конца фразы 20 секунд, дальше начал бы следующую поверх. */
        private const val PART = 200
        private val ends = listOf(Regex("""[.!?;:…,)»"]+\s"""), Regex("""\s"""))

        /** [text] частями не длиннее [PART] знаков на обычном темпе, по знакам препинания, а нет их - между словами. */
        fun parts(text: String, rate: Float): List<String> {
            val max = (PART * rate).toInt().coerceAtLeast(40); val out = ArrayList<String>(); var rest = text.trim()
            while (rest.length > max) {
                val head = rest.substring(0, max)
                val cut = ends.firstNotNullOfOrNull { e -> e.findAll(head).map { it.range.last + 1 }.lastOrNull { it > max / 3 } } ?: max
                out += head.substring(0, cut).trim(); rest = rest.substring(cut).trim()
            }
            if (rest.isNotEmpty()) out += rest
            return out
        }
        /** Место в плеере для [text]: сколько сэмплов он займет примерно. */
        fun samples(text: String, rate: Float, sr: Int): Int = (text.length * CHAR_MS / rate * sr / 1000).toInt().coerceAtLeast(text.length)
    }
}
