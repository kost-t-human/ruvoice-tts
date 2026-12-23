package ru.kost.ruvoice.player

import android.content.Context
import androidx.annotation.VisibleForTesting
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

/** Звук книги [doc], посчитанный заранее ([AheadMaker]): папка на книгу, файл на абзац, в имени его место и ключ ([key]). Звук без
 * потерь: у AAC запаздывание кодировщика свое на каждом телефоне, и стыки кусков поехали бы. [free] - сколько места свободно. */
class Ahead(private val root: File, private val doc: BookDoc, private val free: () -> Long = { root.usableSpace }) {
    /** По тексту всей книги: от него зависят и ударения имен ([NameStress]). */
    private val dir by lazy { File(root, BookFiles.hash((doc.lang + "\n" + doc.chapters.joinToString("\n") { c -> c.paras.joinToString("\n") { it.text } }).toByteArray())) }
    private fun name(para: Int, key: String) = "$para.$key"

    /** Абзац с места [para] целиком, без паузы после него; null - не готов. Битый файл удаляется. [key] - только если есть из чего выбирать. */
    fun read(para: Int, key: () -> String): Sequence<Chunk>? {
        if (!root.exists() || !dir.exists()) return null
        val f = File(dir, name(para, key()))
        return try { decode(f.readBytes()) } catch (e: FileNotFoundException) { null } catch (e: IOException) { f.delete(); null }
    }

    /** Сколько звука в готовом абзаце; null - не готов. */
    fun ms(para: Int, key: String): Long? = ms(File(dir, name(para, key)))

    /** Останется ли телефону место. */
    val room: Boolean get() { root.mkdirs(); return free() >= MIN_FREE }

    /** false - не записан: места мало или диск не дает. */
    fun write(para: Int, key: String, chunks: List<Chunk>, sampleRate: Int): Boolean {
        val b = encode(chunks, sampleRate)
        dir.mkdirs()
        if (free() < MIN_FREE + b.size) return false
        val f = File(dir, name(para, key)); val tmp = File(dir, f.name + ".tmp")
        return try { tmp.writeBytes(b); tmp.renameTo(f) } catch (e: IOException) { false }.also { if (!it) tmp.delete() }
    }

    /** Оставить только [need] (место и ключ абзаца): прочитанное, устаревшее и чужие книги удалить. [uri] - чья это книга. */
    fun keep(need: List<Pair<Int, String>>, uri: String) {
        root.listFiles()?.forEach { if (it != dir) it.deleteRecursively() }
        val names = need.mapTo(HashSet()) { name(it.first, it.second) }
        dir.listFiles()?.forEach { if (it.name !in names) it.delete() }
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
        /** Чей звук здесь лежит, по [keep]; null - ничей. */
        fun owner(root: File): String? = try { File(root, OWNER).readText() } catch (e: IOException) { null }
        /** Книгу [uri] убрали из списка: и [AheadMaker], который ее сейчас считает, больше ничего не запишет. */
        fun forget(root: File, uri: String) = synchronized(this) { if (owner(root) == uri) clear(root) }

        /** Отпечаток всего, от чего зависит звук абзаца; [sound] - голос, настройки и прочее, не его текст. */
        fun key(t: TtsText, sound: List<Any?>): String = BookFiles.hash((listOf(t.text, (0..t.text.length).map(t::toSource)) + sound).joinToString("\u0001").toByteArray())

        // Файл: CRC32 остального, мс звука, число кусков, куски
        private const val CRC = 4

        private fun ms(f: File): Long? = try { DataInputStream(f.inputStream()).use { it.readInt(); it.readInt().toLong() } } catch (e: IOException) { null }

        private fun encode(chunks: List<Chunk>, sampleRate: Int): ByteArray {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).run {
                writeInt((chunks.sumOf { it.pcm.size.toLong() } * 1000 / sampleRate).toInt()); writeInt(chunks.size)
                for (c in chunks) {
                    writeBoolean(c.speech); writeInt(c.sourceStart); writeInt(c.para)
                    writeInt(c.ranges.size); for ((at, s, e) in c.ranges) { writeInt(at); writeInt(s); writeInt(e) }
                    val z = pack(c.pcm); writeInt(c.pcm.size); writeInt(z.size); write(z)
                }
            }
            val b = body.toByteArray(); val crc = CRC32().apply { update(b) }.value.toInt()
            return ByteArrayOutputStream(b.size + CRC).also { DataOutputStream(it).run { writeInt(crc); write(b) } }.toByteArray()
        }

        /** Сверяется весь файл сразу, а звук достается по куску: абзац бывает на минуты. */
        private fun decode(b: ByteArray): Sequence<Chunk> {
            if (b.size < CRC || CRC32().apply { update(b, CRC, b.size - CRC) }.value.toInt() != DataInputStream(ByteArrayInputStream(b)).readInt()) throw IOException("файл испорчен")
            return sequence {
                DataInputStream(ByteArrayInputStream(b, CRC, b.size - CRC)).run {
                    readInt()
                    repeat(readInt()) {
                        val speech = readBoolean(); val start = readInt(); val para = readInt()
                        val ranges = List(readInt()) { Triple(readInt(), readInt(), readInt()) }
                        val n = readInt(); val z = ByteArray(readInt()).also { readFully(it) }
                        yield(Chunk(unpack(z, n), speech, ranges, start, para = para))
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
