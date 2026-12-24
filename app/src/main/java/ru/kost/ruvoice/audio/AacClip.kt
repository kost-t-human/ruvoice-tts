package ru.kost.ruvoice.audio

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Звук подряд, сжатый в AAC (кадры с заголовками, [AdtsFile]), который достается с любого сэмпла. [lag] - на сколько сэмплов он в
 * кадрах позже, чем был подан: у каждого телефона свое, его находит [pack]. */
class AacClip(val bytes: ByteArray, val lag: Int, private val sampleRate: Int) {
    /** Начала кадров и конец последнего. */
    private val at = ArrayList<Int>().also { a -> a += 0; AdtsFile.read(ByteArrayInputStream(bytes), sampleRate) { _, size -> a += a.last() + size; true } }

    /** [n] сэмплов с [from]. Свой декодер на каждый вызов: бросить чтение на полпути можно в любой момент, и закрывать нечего. */
    fun read(from: Int, n: Int): ShortArray = raw(from + lag, n, n)

    /** Меньше [least] сэмплов - ошибка: хвост остался бы тишиной, а речь потерялась бы молча. */
    private fun raw(from: Int, n: Int, least: Int): ShortArray {
        val first = (from / AdtsFile.FRAME - WARM).coerceIn(0, at.size - 1); val end = ((from + n) / AdtsFile.FRAME + 1 + WARM).coerceAtMost(at.size - 1)
        val skip = from - first * AdtsFile.FRAME; val out = ShortArray(n)
        val got = try { decode(first, end, out, skip) } catch (e: IllegalStateException) { throw IOException(e) } catch (e: IllegalArgumentException) { throw IOException(e) }
        if (got < skip + least) throw IOException("декодер отдал $got сэмплов из ${skip + n}")
        return out
    }

    /** Кадры [first]..[end] (без последнего) в [out], кроме первых [skip] сэмплов; сколько сэмплов всего вышло. */
    private fun decode(first: Int, end: Int, out: ShortArray, skip: Int): Int {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC); val info = MediaCodec.BufferInfo()
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply { setByteBuffer("csd-0", ByteBuffer.wrap(AdtsFile.config(sampleRate))) }, null, null, 0)
            codec.start()
            var f = first; var fed = false; var n = 0; var moved = SystemClock.elapsedRealtime()
            while (true) {
                if (!fed) codec.dequeueInputBuffer(0).takeIf { it >= 0 }?.let { i ->
                    val size = if (f < end) at[f + 1] - at[f] - AdtsFile.HEADER else 0
                    if (size > 0) codec.getInputBuffer(i)!!.put(bytes, at[f] + AdtsFile.HEADER, size)
                    codec.queueInputBuffer(i, 0, size, (f - first) * AdtsFile.FRAME * 1_000_000L / sampleRate, if (f < end) 0 else MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    fed = f++ >= end; moved = SystemClock.elapsedRealtime()
                }
                val o = codec.dequeueOutputBuffer(info, WAIT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) codec.outputFormat.run {
                    if (getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 1 || getInteger(MediaFormat.KEY_SAMPLE_RATE) != sampleRate) throw IOException("декодер отдает $this") }
                if (o >= 0) {
                    val b = codec.getOutputBuffer(o)!!.apply { limit(info.offset + info.size); position(info.offset) }.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val size = b.remaining(); val drop = (skip - n).coerceIn(0, size); val to = n + drop - skip
                    b.position(drop); if (to in 0..out.size) b.get(out, to, minOf(size - drop, out.size - to))
                    n += size; codec.releaseOutputBuffer(o, false); moved = SystemClock.elapsedRealtime()
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || n >= skip + out.size) return n
                } else if (SystemClock.elapsedRealtime() - moved > STUCK_MS) throw IOException("декодер молчит")
            }
        } finally { codec.release() }
    }

    companion object {
        /** Кбит/с, если телефон столько умеет. */
        private const val KBPS = 96
        /** Столько кадров перед нужным декодер разгоняется: кадр слышен вместе с соседним. */
        private const val WARM = 2
        private const val WAIT_US = 5_000L
        private const val STUCK_MS = 3_000L
        /** Дальше запаздывания не ищем. */
        private const val MAX_LAG = 6 * AdtsFile.FRAME
        private const val WINDOW = 4096
        /** Насколько звук из кадров должен повторять поданный, 1 - точь-в-точь. */
        private const val ALIKE = 0.95
        /** Тише этого (среднее по сэмплу) сравнивать нечего. */
        private const val QUIET = 60

        fun silent(pcm: ShortArray) = pcm.all { it.toInt() == 0 }

        /** Куски [parts] подряд; [tmp] - временный файл. null - на этом телефоне звук из кадров не тот или не на своем месте: хранить
         * его без сжатия. Проверяется каждый кусок и так же, как его потом достанут. */
        fun pack(parts: List<ShortArray>, sampleRate: Int, tmp: File): AacClip? {
            val big = parts.indices.filter { parts[it].size >= WINDOW }.maxByOrNull { loud(parts[it]) }?.takeIf { loud(parts[it]) > QUIET } ?: return null
            tmp.delete()
            try {
                AdtsFile(tmp, sampleRate).use { out -> AacFile(out, AacFile.best(KBPS, sampleRate)).use { a -> parts.forEach(a::write); a.finish() } }
                val bytes = tmp.readBytes(); val starts = parts.runningFold(0) { s, p -> s + p.size }
                // громкое место самого громкого куска
                val p = parts[big]; val w = (0..p.size - WINDOW step WINDOW / 2).maxByOrNull { i -> (i until i + WINDOW).sumOf { abs(p[it].toInt()) } }!!
                val heard = AacClip(bytes, 0, sampleRate).raw(starts[big] + w, WINDOW + MAX_LAG, 1)   // за концом звука может быть короче
                val lag = (0..MAX_LAG).maxByOrNull { alike(p, w, heard, it, WINDOW) }!!
                val clip = AacClip(bytes, lag, sampleRate)
                return clip.takeIf { parts.indices.all { i -> loud(parts[i]) <= QUIET || alike(parts[i], 0, clip.read(starts[i], parts[i].size), 0, parts[i].size) >= ALIKE } }
            } catch (e: IOException) { return null } catch (e: IllegalStateException) { return null } catch (e: IllegalArgumentException) { return null } finally { tmp.delete() }
        }

        private fun loud(a: ShortArray) = if (a.isEmpty()) 0L else a.sumOf { abs(it.toInt()).toLong() } / a.size

        @VisibleForTesting internal fun alike(a: ShortArray, i: Int, b: ShortArray, j: Int, n: Int): Double {
            var ab = 0.0; var aa = 0.0; var bb = 0.0
            for (k in 0 until n) { val x = a[i + k].toDouble(); val y = b[j + k].toDouble(); ab += x * y; aa += x * x; bb += y * y }
            return if (aa == 0.0 || bb == 0.0) 0.0 else ab / sqrt(aa * bb)
        }
    }
}
