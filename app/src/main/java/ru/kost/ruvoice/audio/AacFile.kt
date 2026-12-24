package ru.kost.ruvoice.audio

import android.os.SystemClock
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.IOException
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Поток AAC-LC моно, у каждого кадра свой заголовок ADTS: дописывается, и после обрыва годен до последнего целого кадра.
 * Открытие отрезает недописанный хвост, [frames] - сколько кадров осталось. */
class AdtsFile(private val file: File, val sampleRate: Int) : Closeable {
    private val f = RandomAccessFile(file, "rw")
    var frames = 0L; private set

    init { try { cut(Long.MAX_VALUE) } catch (e: Throwable) { f.close(); throw e } }

    /** Оставить не больше [keep] кадров; дальше пишется после них. */
    fun cut(keep: Long) {
        var n = 0L; var end = 0L
        if (keep > 0) read(file, sampleRate) { _, size -> n++; end += size; n < keep }
        f.setLength(end); f.seek(end); frames = n
    }

    fun write(frame: ByteBuffer) {
        val size = HEADER + frame.remaining()
        val b = header(sampleRate, size).copyOf(size)
        frame.get(b, HEADER, size - HEADER)
        f.write(b); frames++
    }
    /** Записанное - на диск: дневник, который говорит о кадрах, пишется после. */
    fun sync() = f.fd.sync()
    override fun close() = f.close()

    companion object {
        const val HEADER = 7
        /** Сэмплов в кадре. */
        const val FRAME = 1024
        private val RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
        private fun rate(sampleRate: Int) = RATES.indexOf(sampleRate).also { require(it >= 0) { "частота $sampleRate" } }

        /** Заголовок кадра длиной [size] вместе с ним. */
        internal fun header(sampleRate: Int, size: Int): ByteArray {
            require(size < 1 shl 13) { "кадр $size байт" }
            return byteArrayOf(0xFF.toByte(), 0xF1.toByte(), (1 shl 6 or (rate(sampleRate) shl 2)).toByte(), (1 shl 6 or (size shr 11)).toByte(),
                (size shr 3).toByte(), (size and 7 shl 5 or 0x1F).toByte(), 0xFC.toByte())
        }

        /** AudioSpecificConfig: AAC-LC, частота, моно. */
        internal fun config(sampleRate: Int): ByteArray = (2 shl 11 or (rate(sampleRate) shl 7) or (1 shl 3)).let { byteArrayOf((it shr 8).toByte(), it.toByte()) }

        /** Целые кадры [file] подряд: буфер, в нем кадр с заголовком, и длина. До недописанного или чужого кадра или пока [each] не вернет false. */
        fun read(file: File, sampleRate: Int, each: (ByteArray, Int) -> Boolean) = read(file.inputStream().buffered(1 shl 16), sampleRate, each)
        fun read(from: InputStream, sampleRate: Int, each: (ByteArray, Int) -> Boolean) = DataInputStream(from).use { i ->
            val b = ByteArray(1 shl 13)
            try {
                while (true) {
                    i.readFully(b, 0, HEADER)
                    val size = (b[3].toInt() and 3 shl 11) or (b[4].toInt() and 0xFF shl 3) or (b[5].toInt() and 0xFF shr 5)
                    if (size <= HEADER || !header(sampleRate, size).contentEquals(b.copyOf(HEADER))) break
                    i.readFully(b, HEADER, size - HEADER)
                    if (!each(b, size)) break
                }
            } catch (e: EOFException) { }
        }

        /** Поток [stream] в m4a [to], без нового сжатия. [check] прерывает. Пустой поток не собрать. */
        fun toM4a(stream: File, sampleRate: Int, to: File, check: () -> Unit) {
            val muxer = MediaMuxer(to.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val track = muxer.addTrack(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(config(sampleRate)))
                })
                muxer.start()
                val info = MediaCodec.BufferInfo(); var n = 0L
                read(stream, sampleRate) { b, size ->
                    if (n % 1000 == 0L) check()
                    info.set(HEADER, size - HEADER, n++ * FRAME * 1_000_000 / sampleRate, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, ByteBuffer.wrap(b), info)
                    true
                }
                muxer.stop()
            } finally { runCatching { muxer.release() } }
        }
    }
}

/** PCM16 моно в поток [out] (AAC-LC, [kbps] кбит/с из [KBPS], больше [USUAL] - только из [best]), после того, что в нем уже есть. Хвост
 * звука в нем только после [finish]; без единого сэмпла его не звать. */
class AacFile(private val out: AdtsFile, kbps: Int = USUAL) : Closeable {
    private val codec = encoder(kbps, out.sampleRate)?.let(MediaCodec::createByCodecName) ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private val base = out.frames
    /** Сэмплов записано. */
    var samples = 0L; private set
    /** За последним слышным сэмплом; пока такого нет - раньше начала. */
    private var loud = -DELAY.toLong()

    init {
        try {
            codec.configure(format(kbps, out.sampleRate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Throwable) { codec.release(); throw e }
    }

    /** Сколько кадров потока оставить, чтобы продолжить с этого места: все записанное в них слышно, а от того, что запишут
     * дальше, нет и начала. [ahead] - сколько тишины впереди. Null - тишины между ними мало, начало попало бы в стык; [anyway] -
     * все равно. В потоке этих кадров может еще не быть: кодировщик отдает с запаздыванием. */
    fun edge(ahead: Int, anyway: Boolean = false): Long? = edge(samples, loud, ahead, anyway)?.let { base + it }

    fun write(pcm: ShortArray) {
        val (quiet, tail) = Pcm.silentEdges(pcm)
        if (quiet < pcm.size) loud = samples + pcm.size - tail   // тихий целиком - не в счет
        var off = 0; movedAt = SystemClock.elapsedRealtime()
        while (off < pcm.size) { off += feed(pcm, off, 0).also(::moved); drain(0) }
    }

    /** Тишина в конце - запас: кодировщик Android 15 не отдает того, что держит у себя, и терялись бы последние 50 мс звука. */
    fun finish() {
        write(ShortArray(DELAY + AdtsFile.FRAME))
        while (feed(ShortArray(0), 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM).also { moved(it + 1) } < 0) drain(0)
        while (!drain(WAIT_US)) moved(0)
    }

    private var movedAt = 0L
    /** Кодировщик взял [n]; молчит дольше [STUCK_MS] - ошибка, а не вечное ожидание. */
    private fun moved(n: Int) {
        val now = SystemClock.elapsedRealtime()
        if (n > 0) movedAt = now else if (now - movedAt > STUCK_MS) throw IOException("кодировщик молчит")
    }

    /** Сколько сэмплов [pcm] с [off] взял кодировщик; у конца потока -1 - буфера пока нет. */
    private fun feed(pcm: ShortArray, off: Int, flags: Int): Int {
        val i = codec.dequeueInputBuffer(WAIT_US)
        if (i < 0) return if (flags != 0) -1 else 0
        val b = codec.getInputBuffer(i)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
        val n = minOf(b.remaining(), pcm.size - off)
        b.put(pcm, off, n)
        codec.queueInputBuffer(i, 0, n * 2, samples * 1_000_000 / out.sampleRate, flags)
        samples += n
        return n
    }

    /** Готовое в поток; true - звук кончился. */
    private fun drain(timeoutUs: Long): Boolean {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, timeoutUs)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (i < 0) continue
            // настройки кодека уже в заголовках
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                out.write(codec.getOutputBuffer(i)!!.apply { limit(info.offset + info.size); position(info.offset) })
            codec.releaseOutputBuffer(i, false); movedAt = SystemClock.elapsedRealtime()
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    override fun close() = codec.release()

    internal companion object {
        /** Из чего выбирают качество записи, кбит/с. [USUAL] и меньше берет кодировщик любого телефона. */
        val KBPS = listOf(48, 64, 96, 128)
        const val USUAL = 64
        private const val STUCK_MS = 10_000L

        /** Байт файла за секунду звука: поток и обвязка mp4. */
        fun bytesPerS(kbps: Int): Int = kbps * 125 + 200

        /** Кадр AAC не длиннее 6144 бит, то есть шести бит на сэмпл: на 8 кГц это 48 кбит/с. */
        fun bitRate(kbps: Int, sampleRate: Int): Int = minOf(kbps * 1000, if (kbps > USUAL) sampleRate * 11 / 2 else sampleRate * 4)

        private fun format(kbps: Int, sampleRate: Int) = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate(kbps, sampleRate))
        }
        /** Кодировщик телефона, который берет больше [USUAL]; null - нет такого, а до [USUAL] хватает обычного. */
        private fun encoder(kbps: Int, sampleRate: Int): String? = if (kbps <= USUAL || bitRate(kbps, sampleRate) < kbps * 1000) null
            else try { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format(kbps, sampleRate)) } catch (e: RuntimeException) { null }   // список кодеков у прошивок бывает битый

        /** Что из [KBPS] этот телефон запишет с частотой [sampleRate]. */
        fun able(sampleRate: Int): List<Int> = KBPS.filter { it <= USUAL || encoder(it, sampleRate) != null }
        /** Ближайшее к [kbps] снизу из [able]. */
        fun best(kbps: Int, sampleRate: Int): Int = if (kbps <= USUAL) kbps else able(sampleRate).last { it <= kbps }

        private const val WAIT_US = 10_000L
        /** На столько сэмплов звук в кадрах позже поданного: кодировщик Android (FDK), замерено на A32. */
        const val DELAY = 2048

        /** Кадр слышен вместе со следующим: последний оставленный захватывает еще FRAME сэмплов после себя. Поэтому обычно на
         * кадр раньше конца, но не раньше последнего слышного. */
        internal fun edge(samples: Long, loud: Long): Long = maxOf((samples + DELAY) / AdtsFile.FRAME - 1, (loud + DELAY + AdtsFile.FRAME - 1) / AdtsFile.FRAME)
        internal fun edge(samples: Long, loud: Long, ahead: Int, anyway: Boolean): Long? = edge(samples, loud).takeIf { anyway || (it + 1) * AdtsFile.FRAME - DELAY <= samples + ahead }
    }
}
