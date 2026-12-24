package ru.kost.ruvoice.player

import android.content.Context
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.audio.AacClip
import ru.kost.ruvoice.book.BookDoc
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Звук книги [doc], посчитанный заранее ([AheadMaker]): папка на книгу, файл на абзац, в имени его место и ключ ([key]). Звук в
 * AAC ([AacClip]), а где телефон его не повторяет или [aac] выключен - без потерь. [limit] - сколько байт занимать, последний абзац может
 * вылезти; [free] - сколько места свободно. */
class Ahead(private val root: File, private val doc: BookDoc, private val limit: Long = Long.MAX_VALUE, private val aac: Boolean = true, private val free: () -> Long = { root.usableSpace }) {
    /** По тексту всей книги: от него зависят и ударения имен ([NameStress]). */
    private val dir by lazy { File(root, BookFiles.hash((doc.lang + "\n" + doc.chapters.joinToString("\n") { c -> c.paras.joinToString("\n") { it.text } }).toByteArray())) }
    private fun name(para: Int, key: String) = "$para.$key"

    /** Кусок с места [at] не достался, файл удален: с него абзац озвучивать самим. */
    class Spoiled(val at: Int, cause: IOException) : IOException(cause)

    /** Абзац с места [para] целиком, без паузы после него; null - не готов. Битый файл удаляется, а выяснится это на ходу - [Spoiled].
     * [pass] - куски до первого нужного, по месту и словам: их звук не доставать. [key] - только если есть из чего выбирать. */
    fun read(para: Int, pass: (Int, List<Triple<Int, Int, Int>>) -> Boolean = { _, _ -> false }, key: () -> String): Sequence<Chunk>? {
        if (!root.exists() || !dir.exists()) return null
        val f = File(dir, name(para, key()))
        return try { decode(f.readBytes(), pass) { f.delete() } } catch (e: FileNotFoundException) { null } catch (e: IOException) { f.delete(); null }
    }

    /** Сколько звука в готовом абзаце; null - не готов. */
    fun ms(para: Int, key: String): Long? = ms(File(dir, name(para, key)))

    /** Есть ли куда писать: и у нас ([limit]), и у телефона. */
    val room: Boolean get() { root.mkdirs(); return used < limit && free() >= MIN_FREE }
    private var used = 0L
    /** Предел занят дальним, а впереди от [para] не готово: удалить самое дальнее после него. false - нечего. */
    fun makeRoom(para: Int): Boolean {
        if (used < limit) return false   // мало места у телефона, а не у нас
        val far = dir.listFiles().orEmpty().maxByOrNull { place(it) }?.takeIf { place(it) in para + 1 until Int.MAX_VALUE } ?: return false
        val n = far.length(); return far.delete().also { if (it) used -= n }
    }

    /** Абзац в том виде, в каком он ляжет на диск; считается не под замком - на A32 это доли секунды. */
    fun pack(chunks: List<Chunk>, sampleRate: Int): ByteArray = encode(chunks, sampleRate, if (aac) AacClip.pack(chunks.map { it.pcm }, sampleRate, File(root.parentFile, "ahead.aac")) else null)

    /** false - не записан: места мало или диск не дает. */
    fun write(para: Int, key: String, chunks: List<Chunk>, sampleRate: Int): Boolean = write(para, key, pack(chunks, sampleRate))
    fun write(para: Int, key: String, b: ByteArray): Boolean {
        dir.mkdirs()
        if (free() < MIN_FREE + b.size) return false
        val f = File(dir, name(para, key)); val tmp = File(dir, f.name + ".tmp")
        return try { tmp.writeBytes(b); tmp.renameTo(f) } catch (e: IOException) { false }.also { if (it) used += b.size else tmp.delete() }
    }

    /** Оставить только [need] (место и ключ абзаца): прочитанное, устаревшее и чужие книги удалить. [uri] - чья это книга. */
    fun keep(need: List<Pair<Int, String>>, uri: String) {
        root.listFiles()?.forEach { if (it != dir) it.deleteRecursively() }
        val names = need.mapTo(HashSet()) { name(it.first, it.second) }
        dir.listFiles()?.forEach { if (it.name !in names) it.delete() }
        trim(root, limit); used = dir.listFiles().orEmpty().sumOf { it.length() }
        root.mkdirs(); File(root, OWNER).writeText(uri)
    }

    /** Сколько готово: мс звука и байт. */
    data class Total(val ms: Long, val bytes: Long)

    companion object {
        /** Столько места оставляем телефону. */
        const val MIN_FREE = 500L shl 20
        internal const val OWNER = "uri"

        @VisibleForTesting @Volatile var testRoot: File? = null
        /** Система вправе очистить. */
        fun root(ctx: Context) = testRoot ?: File(ctx.cacheDir, "ahead")

        fun total(root: File): Total = root.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }
            .fold(Total(0, 0)) { t, f -> Total(t.ms + (ms(f) ?: 0), t.bytes + f.length()) }
        fun clear(root: File) { root.deleteRecursively() }
        /** Предел стал меньше: лишнее - самое дальнее. Абзац, который его переступил, остается, как и при записи. */
        fun trim(root: File, limit: Long) {
            val far = root.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }.sortedByDescending(::place)
            var sum = far.sumOf { it.length() }
            for (f in far) { val n = f.length(); if (sum - n < limit) break; f.delete(); sum -= n }
        }
        private fun place(f: File) = f.name.substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE
        /** Чей звук здесь лежит, по [keep]; null - ничей. */
        fun owner(root: File): String? = try { File(root, OWNER).readText() } catch (e: IOException) { null }
        /** Книгу [uri] убрали из списка: и [AheadMaker], который ее сейчас считает, больше ничего не запишет. */
        fun forget(root: File, uri: String) = synchronized(this) { if (owner(root) == uri) clear(root) }

        /** Отпечаток всего, от чего зависит звук абзаца; [sound] - голос, настройки и прочее, не его текст. */
        fun key(t: TtsText, sound: List<Any?>): String = BookFiles.hash((listOf(t.text, (0..t.text.length).map(t::toSource)) + sound + FORMAT).joinToString("\u0001").toByteArray())

        /** Сменился вид файла - прежние не подходят. */
        private const val FORMAT = "aac2"
        // Файл: CRC32 остального, мс звука, запаздывание AAC (-1 - звук без потерь, у каждого куска свой), частота, поток AAC, число кусков, куски
        private const val CRC = 4

        private fun ms(f: File): Long? = try { DataInputStream(f.inputStream()).use { it.readInt(); it.readInt().toLong() } } catch (e: IOException) { null }

        private fun encode(chunks: List<Chunk>, sampleRate: Int, clip: AacClip?): ByteArray {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).run {
                writeInt((chunks.sumOf { it.pcm.size.toLong() } * 1000 / sampleRate).toInt()); writeInt(clip?.lag ?: -1); writeInt(sampleRate)
                if (clip != null) { writeInt(clip.bytes.size); write(clip.bytes) }
                writeInt(chunks.size)
                for (c in chunks) {
                    writeBoolean(c.speech); writeBoolean(c.part); writeInt(c.sourceStart); writeInt(c.para)
                    writeInt(c.ranges.size); for ((at, s, e) in c.ranges) { writeInt(at); writeInt(s); writeInt(e) }
                    writeInt(c.pcm.size); if (clip != null) writeBoolean(AacClip.silent(c.pcm)) else pack(c.pcm).let { writeInt(it.size); write(it) }
                }
            }
            val b = body.toByteArray(); val crc = CRC32().apply { update(b) }.value.toInt()
            return ByteArrayOutputStream(b.size + CRC).also { DataOutputStream(it).run { writeInt(crc); write(b) } }.toByteArray()
        }

        /** Сверяется весь файл сразу, а звук достается по куску: абзац бывает на минуты. */
        private fun decode(b: ByteArray, pass: (Int, List<Triple<Int, Int, Int>>) -> Boolean, drop: () -> Unit): Sequence<Chunk> {
            if (b.size < CRC || CRC32().apply { update(b, CRC, b.size - CRC) }.value.toInt() != DataInputStream(ByteArrayInputStream(b)).readInt()) throw IOException("файл испорчен")
            return sequence {
                DataInputStream(ByteArrayInputStream(b, CRC, b.size - CRC)).run {
                    readInt()
                    val lag = readInt(); val sr = readInt(); val clip = if (lag < 0) null else AacClip(ByteArray(readInt()).also { readFully(it) }, lag, sr)
                    var from = 0; var on = false; var place = 0
                    repeat(readInt()) {
                        val speech = readBoolean(); val part = readBoolean(); val start = readInt(); val para = readInt()
                        val ranges = List(readInt()) { Triple(readInt(), readInt(), readInt()) }
                        val n = readInt(); val quiet = clip != null && readBoolean(); val z = if (clip == null) ByteArray(readInt()).also { readFully(it) } else null
                        val at = from; from += n; place = maxOf(place, start, para)
                        if (!on && pass(start, ranges)) return@repeat
                        on = true
                        val pcm = if (z != null) unpack(z, n) else if (quiet) ShortArray(n) else try { clip!!.read(at, n) } catch (e: IOException) { drop(); throw Spoiled(place, e) }
                        yield(Chunk(pcm, speech, ranges, start, para = para, part = part))
                    }
                }
            }
        }

        /** Вторая разность, знак в младшем бите, старшие байты отдельно от младших: так Deflater жмет речь почти вдвое, FLAC лучше
         * всего на десятую (Silero 48 кГц: около 180 МБ на час против 160), но читать его умеет не каждый Android. */
        private fun pack(pcm: ShortArray): ByteArray {
            val b = ByteArray(pcm.size * 2); var last = 0; var step = 0
            for (i in pcm.indices) {
                val d = pcm[i] - last; val e = (d - step).toShort().toInt(); val u = (e shl 1) xor (e shr 31)
                last = pcm[i].toInt(); step = d
                b[i] = (u shr 8).toByte(); b[pcm.size + i] = u.toByte()
            }
            val z = Deflater().apply { setStrategy(Deflater.FILTERED); setInput(b); finish() }
            try { val out = ByteArrayOutputStream(b.size / 2 + 64); val buf = ByteArray(1 shl 14); while (!z.finished()) out.write(buf, 0, z.deflate(buf)); return out.toByteArray() } finally { z.end() }
        }

        private fun unpack(z: ByteArray, n: Int): ShortArray {
            val b = ByteArray(n * 2); val i = Inflater().apply { setInput(z) }
            try { var at = 0; while (at < b.size) at += i.inflate(b, at, b.size - at).also { check(it > 0) } } finally { i.end() }
            var last = 0; var step = 0
            return ShortArray(n) { k ->
                val u = (b[k].toInt() and 0xff shl 8) or (b[n + k].toInt() and 0xff)
                step += (u ushr 1) xor -(u and 1); last += step   // переполнение то же, что при записи: младшие 16 бит верны
                last.toShort()
            }
        }
    }
}
