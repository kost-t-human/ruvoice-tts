package ru.kost.ruvoice.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.nio.ByteOrder

/** PCM16 моно в m4a (AAC-LC, 64 кбит/с). Файл годен только после [finish]; пустой, без единого сэмпла, не дописать. */
class AacFile(file: File, private val sampleRate: Int) : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    /** Сэмплов записано. */
    var samples = 0L; private set

    init {
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                // кадр AAC не длиннее 6144 бит: на 8 кГц это 48 кбит/с
                setInteger(MediaFormat.KEY_BIT_RATE, minOf(64_000, sampleRate * 4))
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Throwable) { codec.release(); throw e }
    }

    fun write(pcm: ShortArray) {
        var off = 0
        while (off < pcm.size) { off += feed(pcm, off, 0); drain(0) }
    }

    fun finish() {
        while (feed(ShortArray(0), 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) < 0) drain(0)
        while (!drain(WAIT_US)) { }
        muxer.stop()
    }

    /** Сколько сэмплов [pcm] с [off] взял кодировщик; у конца потока -1 - буфера пока нет. */
    private fun feed(pcm: ShortArray, off: Int, flags: Int): Int {
        val i = codec.dequeueInputBuffer(WAIT_US)
        if (i < 0) return if (flags != 0) -1 else 0
        val b = codec.getInputBuffer(i)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
        val n = minOf(b.remaining(), pcm.size - off)
        b.put(pcm, off, n)
        codec.queueInputBuffer(i, 0, n * 2, samples * 1_000_000 / sampleRate, flags)
        samples += n
        return n
    }

    /** Готовое в файл; true - поток кончился. */
    private fun drain(timeoutUs: Long): Boolean {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, timeoutUs)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start() }
            if (i < 0) continue
            // настройки кодека уже в формате дорожки
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(i)!!, info)
            codec.releaseOutputBuffer(i, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    /** Без [finish] файл остается негодным, удаляет его хозяин. */
    override fun close() { codec.release(); runCatching { muxer.release() } }

    private companion object { const val WAIT_US = 10_000L }
}
