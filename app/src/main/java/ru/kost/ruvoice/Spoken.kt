package ru.kost.ruvoice

import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Resampler
import ru.kost.ruvoice.text.Marks

/** Звук одного куска [text] от другого движка: части его частоты - в части нашей [sr], с громкостью [volume] и местами слов. Места говорит сам
 * движок ([word], [apart] - части потом растянут порознь, делим в тихих местах); молчит - считаем по буквам, как шло раньше на темпе [rate]. [level] - громкость речи до поправки. */
internal class Spoken(private val text: String, private val sr: Int, private val rate: Float, private val volume: Float, private val apart: Boolean = false, private val level: (Float) -> Unit = {}) {
    private class Word(val key: String, val start: Int, val end: Int) { var frame = -1L }
    private val words = Regex("\\S+").findAll(text).map { Word(Marks.key(it.value), it.range.first, it.range.last + 1) }.toList()
    private var next = 0                  // первое слово, о котором еще не сказано
    private var exact = false             // движок говорит места слов, а не одно на всю фразу
    private var res: Resampler? = null
    private var hz = 0
    private var hold = FloatArray(0)      // не отдано: хвост под спад и громкость или тишина в начале
    private var past = FloatArray(0)      // конец отданного до громкости
    private var given = 0
    private var lead = -1                 // где началась речь

    /** Слово с символа [start] звучит с сэмпла [frame] (частота движка). */
    fun word(start: Int, frame: Int) {
        val i = words.indexOfFirst { start >= it.start && start < it.end }
        if (i < 0 || words[i].frame >= 0) return
        words[i].frame = frame.toLong(); if (i > 0) exact = true
    }

    /** Часть звука частоты [from]; null - отдавать пока нечего. */
    fun add(pcm: ShortArray, from: Int): SynthJob.SegOut.Proxied? { if (res == null) { hz = from; res = Resampler(from, sr) }; return flush(res!!.add(Pcm.toFloat(pcm), false), false) }
    /** Звука больше не будет. */
    fun end(): SynthJob.SegOut.Proxied? = flush(res?.add(FloatArray(0), true) ?: FloatArray(0), true)

    private fun flush(x: FloatArray, last: Boolean): SynthJob.SegOut.Proxied? {
        val all = if (hold.isEmpty()) x else hold + x
        if (lead < 0) all.indexOfFirst { Math.abs(it) > 0.01f }.let { if (it >= 0) lead = it }
        val near = sr * Pcm.GAIN_REACH_MS / 1000
        val cut = if (last) all.size else if (lead < 0) 0 else if (apart) (if (all.size < sr / 3) 0 else Pcm.quietCut(all, sr).coerceAtMost(all.size - near)) else all.size - near
        // движок отдает и по 20 мс: мельче [PART_MS] не дробим
        if (cut <= 0 || !last && cut < sr * PART_MS / 1000) { hold = all; return null }
        val piece = all.copyOf(cut); hold = all.copyOfRange(cut, all.size)
        if (piece.size > sr / 5) Pcm.voicedRms(piece, sr).let { if (it > 0f) level(it) }
        // громкость - вместе с соседним звуком: иначе ограничитель считал бы каждую часть порознь, и на стыках были бы ступеньки
        val loud = past + all; Pcm.gain(loud, volume, sr)
        val at = past.size; past = (past + piece).let { it.copyOfRange(maxOf(0, it.size - near), it.size) }
        loud.copyInto(piece, 0, at, at + cut)
        Pcm.fadeEdges(piece, sr, FADE_MS, start = given == 0, end = last)
        val until = given + cut
        if (last && lead >= 0 && text.length >= LEARN) msPerChar = (until - lead) * 1000f / sr / text.length * rate
        // все разом - по долям длины, частями - по тому, как шло раньше
        val perChar = if (last && given == 0) (until - maxOf(lead, 0)).toDouble() / text.length else msPerChar / rate * sr / 1000.0
        val out = ArrayList<Pair<String, Int>>()
        while (next < words.size) {
            val w = words[next]
            val at = if (w.frame >= 0 && (exact || next == 0)) w.frame * sr / hz
                else if (!exact) Math.round(maxOf(lead, 0) + w.start * perChar)
                // место этого слова движок не назвал ("5" внутри числа): вместе со следующим, чье известно
                else (words.subList(next, words.size).firstOrNull { it.frame >= 0 }?.let { it.frame * sr / hz } ?: if (last) until.toLong() else break)
            if (!last && at >= until) break
            if (w.key.isNotEmpty()) out += w.key to at.coerceIn(given.toLong(), until.toLong()).toInt()
            next++
        }
        given = until
        return SynthJob.SegOut.Proxied(Pcm.toPcm16(piece), out)
    }

    companion object {
        private const val FADE_MS = 5
        private const val PART_MS = 100
        private const val LEARN = 20
        /** Сколько звучит знак на обычном темпе: учится на каждой фразе. */
        @Volatile private var msPerChar = 65f
    }
}
