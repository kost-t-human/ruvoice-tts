package ru.kost.ruvoice.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.R
import ru.kost.ruvoice.UserError
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Свой звук перед названием новой главы. У человека в файле что угодно, а в нашей копии моно 16 бит, не длиннее [MAX_SEC] с и
 * громкостью с голос: чтению книги кодеки и права на чужой файл не нужны. Все, кроме [file], [name] и списков, не на главном потоке. */
object ChapterSound {
    const val MAX_SEC = 10
    private const val RATE = 48_000
    /** Громкость голосов Silero ([Pcm.voicedRms]): на пробах 0,13-0,18. */
    private const val LEVEL = 0.155f
    /** Почти тишину не вытягивать: вышло бы шипение. */
    private const val MAX_UP = 10f
    /** Тишина между звуком и названием главы. */
    private const val TAIL_MS = 300
    private const val DEADLINE_MS = 20_000L
    private const val MAX_COPY = 64L shl 20

    @VisibleForTesting @Volatile var testDir: File? = null
    fun dir(ctx: Context) = testDir ?: File(ctx.filesDir, "chapter_sounds")
    /** Файл звука [name] ([ru.kost.ruvoice.player.PlayerPrefs.chapterSound]); null - не выбран или пропал. */
    fun file(dir: File, name: String): File? = File(dir, name).takeIf { name.endsWith(EXT) && '/' !in name && it.isFile }
    fun list(dir: File): List<String> = dir.list().orEmpty().filter { file(dir, it) != null }.sorted()
    /** Файлы для [name] из настроек: один звук или, у [ALL], все по имени; пусто - звука нет. */
    fun chosen(dir: File, name: String): List<File> = if (name == ALL) list(dir).map { File(dir, it) } else listOfNotNull(file(dir, name))
    /** Чья очередь у [n]-й главы. */
    fun <T> turn(all: List<T>, n: Int): T? = if (all.isEmpty()) null else all[n.mod(all.size)]
    fun delete(dir: File, name: String) { file(dir, name)?.delete() }
    /** Вместо имени файла: все звуки по очереди. */
    const val ALL = "*"
    const val MAX_FILES = 12
    /** Имя для человека. */
    fun name(file: String) = file.removeSuffix(EXT)
    private const val EXT = ".wav"

    class Sound(val pcm: ShortArray, val rate: Int, val cut: Boolean)

    /** Взять звук из [uri] под именем [name]: файл в [dir] и обрезан ли звук. Не звук, не прочитался или их уже [MAX_FILES] -
     * [UserError], все как было. */
    fun add(ctx: Context, dir: File, uri: Uri, name: String): Pair<String, Boolean> {
        val (x, rate) = decode(ctx, uri)
        val s = fit(x, rate)
        return publish(dir, name, s) to s.cut
    }

    /** Звук [f] в частоте трека [rate], в [gain] раз громче, с тишиной после; null - прочитать нечего. */
    fun load(f: File, rate: Int, gain: Float = 1f): ShortArray? {
        val a = try { Wav.parse(f.readBytes()) } catch (e: Exception) { null } ?: return null
        if (a.pcm.isEmpty() || a.sampleRate !in 4000..RATE) return null
        val x = lower(Pcm.toFloat(Pcm.resample(a.pcm, a.sampleRate, maxOf(a.sampleRate, rate))), a.sampleRate, rate)
        Pcm.gain(x, gain, rate)
        return Pcm.toPcm16(x).let { it.copyOf(it.size + rate * TAIL_MS / 1000) }
    }

    /** Моно [x] таким, каким он прозвучит: не длиннее [MAX_SEC], обрезанный затихает. */
    internal fun fit(x: FloatArray, rate: Int): Sound {
        if (rate < 4000) throw bad(null)
        val cut = x.size > rate * MAX_SEC; val to = minOf(rate, RATE)
        val y = lower(if (cut) x.copyOf(rate * MAX_SEC) else x, rate, to)
        for (i in y.indices) if (!y[i].isFinite()) y[i] = 0f
        val level = Pcm.voicedRms(y, to)
        if (level <= 0f) throw UserError("в файле тишина", R.string.ps_chapter_silent)
        Pcm.gain(y, minOf(LEVEL / level, MAX_UP), to)
        Pcm.fadeEdges(y, to)
        if (cut) for (i in 1..to) y[y.size - i] *= (i - 1f) / to
        return Sound(Pcm.toPcm16(y), to, cut)
    }

    /** Частоту вниз: [Pcm.resample] брал бы отдельные сэмплы, и верх звука вернулся бы свистом. */
    // ponytail: среднее по отрезку, верх чуть глуше; станет слышно - фильтр с окном
    internal fun lower(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from <= to) return x
        val step = from.toDouble() / to
        return FloatArray((x.size / step).toInt()) { i ->
            val a = (i * step).toInt(); val b = ((i + 1) * step).toInt().coerceIn(a + 1, x.size)
            var s = 0f; for (k in a until b) s += x[k]
            s / (b - a)
        }
    }

    /** Порция декодера в моно: 16 бит или, с [float], 32. */
    internal fun mono(b: ByteBuffer, channels: Int, float: Boolean): FloatArray {
        val d = b.slice().order(ByteOrder.nativeOrder()); val size = if (float) 4 else 2
        return FloatArray(d.remaining() / size / channels) { i ->
            var s = 0f
            for (c in 0 until channels) ((i * channels + c) * size).let { s += if (float) d.getFloat(it) else d.getShort(it) / 32768f }
            s / channels
        }
    }

    /** По одному: два звука с одним именем сразу взяли бы одно место. */
    @Synchronized internal fun publish(dir: File, name: String, s: Sound): String {
        dir.mkdirs()
        val base = name.substringAfterLast('/').substringBeforeLast('.').trim('.', ' ').take(60).ifEmpty { "sound" }
        val bytes = Wav.build(s.pcm, s.rate)
        val to = generateSequence(1) { it + 1 }.map { File(dir, if (it == 1) "$base$EXT" else "$base ($it)$EXT") }
            .first { !it.exists() || it.length() == bytes.size.toLong() && it.readBytes().contentEquals(bytes) }
        if (!to.exists()) {
            if (list(dir).size >= MAX_FILES) throw UserError("звуков уже $MAX_FILES", R.string.ps_chapter_full)
            val tmp = File.createTempFile("sound", ".tmp", dir)
            try { tmp.writeBytes(bytes); if (!tmp.renameTo(to)) throw IOException("rename") } finally { tmp.delete() }
        }
        return to.name
    }

    private fun bad(e: Exception?) = UserError("не звук или файл поврежден", R.string.ps_chapter_bad, cause = e)

    /** Начало первой звуковой дорожки, чуть больше [MAX_SEC], и ее частота. */
    private fun decode(ctx: Context, uri: Uri): Pair<FloatArray, Int> {
        val x = MediaExtractor(); var codec: MediaCodec? = null; var copy: File? = null
        try {
            val fd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
            // облако отдает поток, а по нему не прыгнуть: разбирать копию, от очень длинного файла хватит начала
            if (fd.statSize < 0) ParcelFileDescriptor.AutoCloseInputStream(fd).use { i ->
                val f = File.createTempFile("chapter", null, ctx.cacheDir).also { copy = it }
                f.outputStream().use { o -> val b = ByteArray(1 shl 16); var n = 0L; while (n < MAX_COPY) { val k = i.read(b); if (k < 0) break; o.write(b, 0, k); n += k } }
                x.setDataSource(f.path)
            } else fd.use { x.setDataSource(it.fileDescriptor) }
            fun mime(i: Int) = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            val track = (0 until x.trackCount).firstOrNull { mime(it).startsWith("audio/") } ?: throw bad(null)
            x.selectTrack(track)
            val c = MediaCodec.createDecoderByType(mime(track)).also { codec = it }
            c.configure(x.getTrackFormat(track), null, null, 0); c.start()
            return sound(x, c)
        } catch (e: UserError) { throw e } catch (e: Exception) { throw bad(e) } finally { codec?.release(); x.release(); copy?.delete() }
    }

    private fun sound(x: MediaExtractor, c: MediaCodec): Pair<FloatArray, Int> {
        val info = MediaCodec.BufferInfo(); val parts = ArrayList<FloatArray>(); var size = 0
        var rate = 0; var channels = 1; var float = false; var fed = false
        val until = SystemClock.elapsedRealtime() + DEADLINE_MS
        while (rate == 0 || size <= rate * MAX_SEC) {
            if (SystemClock.elapsedRealtime() > until) throw IOException("декодер молчит")
            val i = if (fed) -1 else c.dequeueInputBuffer(WAIT_US)
            if (i >= 0) {
                val n = x.readSampleData(c.getInputBuffer(i)!!, 0)
                fed = n < 0
                if (fed) c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) else { c.queueInputBuffer(i, 0, n, x.sampleTime, 0); x.advance() }
            }
            val o = c.dequeueOutputBuffer(info, WAIT_US)
            // частоту и каналы знает только декодер: у HE-AAC в файле записана половина
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) c.outputFormat.run {
                rate = getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val pcm = if (containsKey("pcm-encoding")) getInteger("pcm-encoding") else AudioFormat.ENCODING_PCM_16BIT
                float = pcm == AudioFormat.ENCODING_PCM_FLOAT
                if (!float && pcm != AudioFormat.ENCODING_PCM_16BIT) throw IOException("формат $pcm")
            }
            if (o < 0) continue
            if (info.size > 0) parts += mono(c.getOutputBuffer(o)!!.apply { limit(info.offset + info.size); position(info.offset) }, channels, float).also { size += it.size }
            c.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        val all = FloatArray(size); var at = 0
        for (p in parts) { p.copyInto(all, at); at += p.size }
        return all to rate
    }

    private const val WAIT_US = 10_000L
}
