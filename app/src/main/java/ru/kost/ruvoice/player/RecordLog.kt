package ru.kost.ruvoice.player

import android.net.Uri
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Дневник записи рядом с ее потоком: первой строкой - что пишется, дальше по строке на предложение, докуда дошло. Строка ложится
 * после звука, о котором говорит, поэтому оборваться может только позади звука. Недописанная строка не в счет. */
class RecordLog private constructor(private val file: File, val head: Head, private val marks: List<Mark>) {
    /** [first]..[last] - главы [RecordRequest.chapters]; [rate] - частота звука; [content] - хеш файла книги, [parser] -
     * BookParser.VERSION: места в книге от разбора; [folder] - папка книги, когда по главам. */
    data class Head(val uri: String, val first: Int, val last: Int, val split: RecordSplit, val tempo: Float, val target: String, val title: String,
                    val voice: String?, val rate: Int, val content: String, val parser: Int, val folder: String? = null) {
        /** Звук той же книги, тех же глав, тем же голосом и темпом: можно дописывать. Частоту берут прежнюю, а место любое. */
        fun fits(now: Head) = copy(target = now.target, title = now.title, rate = now.rate, folder = now.folder) == now
        fun request() = RecordRequest(uri, first..last, split, tempo, Uri.parse(target), title)
    }

    /** Все до места [place] книги - в первых [frames] кадрах потока. [part] - который файл пишется, с нуля; [files] и [skipped] -
     * сколько файлов уже готово и предложений не прочитано. [percent] и [chapter] - как в [RecordState.Running]. */
    data class Mark(val place: Int, val frames: Long, val part: Int, val files: Int, val skipped: Int, val percent: Int, val chapter: String)

    /** Последнее место, до которого звук цел, когда в потоке [frames] кадров; null - нет такого. */
    fun at(frames: Long): Mark? = marks.lastOrNull { it.frames <= frames }
    val last: Mark get() = marks.last()

    /** Звук к этому времени уже на диске ([ru.kost.ruvoice.audio.AdtsFile.sync]). */
    fun add(m: Mark) = FileOutputStream(file, true).use { it.write(line(m)) }

    companion object {
        private const val NAME = "log"
        private fun line(m: Mark) = (listOf(m.place, m.frames, m.part, m.files, m.skipped, m.percent, m.chapter).joinToString("\t") + "\n").toByteArray()

        /** Новый дневник вместо прежнего, с места [m]. */
        fun start(dir: File, head: Head, m: Mark): RecordLog {
            val f = File(dir, NAME); val tmp = File(dir, "$NAME.tmp")
            val json = JSONObject().put("uri", head.uri).put("first", head.first).put("last", head.last).put("split", head.split.name).put("tempo", head.tempo.toDouble())
                .put("target", head.target).put("title", head.title).put("voice", head.voice).put("rate", head.rate).put("content", head.content).put("parser", head.parser).put("folder", head.folder)
            FileOutputStream(tmp).use { it.write("$json\n".toByteArray()); it.write(line(m)); it.fd.sync() }
            if (!tmp.renameTo(f)) throw IOException("rename")
            return RecordLog(f, head, listOf(m))
        }

        /** Что осталось от прошлой записи; null - ничего или не разобрать. */
        fun read(dir: File): RecordLog? {
            val f = File(dir, NAME)
            val lines = try { f.readText() } catch (e: IOException) { return null }.split('\n').dropLast(1)   // после последнего перевода строки - недописанное
            val head = try { JSONObject(lines.firstOrNull() ?: return null).run {
                Head(getString("uri"), getInt("first"), getInt("last"), RecordSplit.valueOf(getString("split")), getDouble("tempo").toFloat(), getString("target"), getString("title"),
                    if (has("voice")) getString("voice") else null, getInt("rate"), getString("content"), getInt("parser"), if (has("folder")) getString("folder") else null)
            } } catch (e: JSONException) { return null } catch (e: IllegalArgumentException) { return null }
            val marks = lines.drop(1).map(::mark).takeWhile { it != null }.filterNotNull()
            return if (marks.isEmpty()) null else RecordLog(f, head, marks)
        }
        private fun mark(s: String): Mark? {
            val p = s.split('\t', limit = 7); val n = p.take(6).map { it.toLongOrNull() ?: return null }
            return if (p.size < 7) null else Mark(n[0].toInt(), n[1], n[2].toInt(), n[3].toInt(), n[4].toInt(), n[5].toInt(), p[6])
        }
    }
}
