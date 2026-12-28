package ru.kost.ruvoice.player

import android.net.Uri
import org.json.JSONException
import org.json.JSONObject
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.audio.AdtsFile
import ru.kost.ruvoice.book.BookDoc
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Дневник записи рядом с ее потоком: первой строкой - что пишется, дальше по строке на предложение, докуда дошло. Строка ложится
 * после звука, о котором говорит, поэтому оборваться может только позади звука. Недописанная строка не в счет. */
class RecordLog private constructor(private val file: File, val head: Head, private val marks: MutableList<Mark>) {
    /** [first]..[last] - главы [RecordRequest.chapters]; [rate] - частота звука; [content] - хеш файла книги, [parser] -
     * BookParser.VERSION: места в книге от разбора; [parts] - сколько файлов выйдет; [folder] - папка книги, когда по главам;
     * [blank] - файл [target] выбрали пустым: непустой в нем уже чужой; [kbps] - качество звука; [from] - место книги, с которого
     * запись начинается, у дневника без него - после всех; [toc] - как книга поделена на главы ([tocOf]), номера глав от этого, null - дневник этого не знает; [fg] - другой движок и его голоса, "" - читал RuVoice, null - дневник этого не знает. */
    data class Head(val uri: String, val first: Int, val last: Int, val split: RecordSplit, val tempo: Float, val target: String, val title: String, val author: String,
                    val voice: String?, val rate: Int, val content: String, val parser: Int, val parts: Int, val folder: String? = null, val blank: Boolean = false, val kbps: Int = AacFile.USUAL,
                    val from: Int = Int.MAX_VALUE, val fg: String? = null, val toc: Int? = null) {
        /** Звук той же книги, тех же глав, тем же голосом и темпом: можно дописывать. Частоту и качество берут прежние, а место любое. Другой
         * движок сверяют, когда до него дойдет: вернуть его можно. */
        fun fits(now: Head) = copy(target = now.target, title = now.title, rate = now.rate, folder = now.folder, blank = now.blank, kbps = now.kbps, from = now.from, fg = now.fg, toc = toc ?: now.toc) == now
        /** Места в книге те же. */
        fun sameBook(h: Head) = uri == h.uri && content == h.content && parser == h.parser
        fun request() = RecordRequest(uri, first..last, split, tempo, Uri.parse(target), title, kbps)
    }

    /** Все до места [place] книги - в первых [frames] кадрах потока. [part] - который файл пишется, с нуля, [name] - его имя, если
     * он не один; [files] и [skipped] - сколько файлов уже готово и предложений не прочитано. [toc] - глава места, индекс doc.toc,
     * [percent] и [chapter] - как в [RecordState.Running]. [whole] - файл уже собран, потока больше нет. [lost] - места
     * непрочитанных предложений; [skipped] больше их числа, только если запись начата, когда мест дневник не знал. */
    data class Mark(val place: Int, val frames: Long, val part: Int, val files: Int, val skipped: Int, val percent: Int, val toc: Int, val whole: Boolean, val name: String, val chapter: String,
                    val lost: List<IntRange> = emptyList()) {
        /** То же место, но не прочитаны еще и предложения [more]. */
        operator fun plus(more: List<IntRange>) = if (more.isEmpty()) this else copy(skipped = skipped + more.size, lost = lost + more)
    }

    val last: Mark get() = marks.last()
    /** Есть что продолжать или сохранять. */
    val worth: Boolean get() = last.run { frames > 0 || whole || files > 0 }

    /** Последнее место, до которого звук цел, когда в потоке [frames] кадров; null - нет такого. */
    fun at(frames: Long): Mark? = marks.lastOrNull { it.whole || it.frames <= frames }

    /** Места файла, который пишется, до [m] включительно. */
    fun upTo(m: Mark): List<Mark> = marks.subList(0, marks.indexOf(m) + 1).filter { it.part == m.part }

    /** Главы файла, который пишется: с какой миллисекунды и название. */
    fun chapters(): List<Pair<Long, String>> = upTo(last).distinctBy { it.toc }.map { it.frames * AdtsFile.FRAME * 1000 / head.rate to it.chapter }

    /** Звук к этому времени уже на диске ([AdtsFile.sync]). [firm] - строка должна пережить обрыв питания. */
    fun add(m: Mark) { FileOutputStream(file, true).use { it.write(line(m, last)); if (firm(last, m)) it.fd.sync() }; marks += if (m.lost.size == last.lost.size) m.copy(lost = last.lost) else m }   // один список на всех, а не по копии на предложение

    companion object {
        private const val NAME = "log"
        fun tocOf(doc: BookDoc): Int = doc.toc.map { it.start }.hashCode()
        /** Сразу после строки [m] за строкой [was] удаляют то, без чего прежняя не годится: файл собран - поток, он на месте - его самого. */
        internal fun firm(was: Mark, m: Mark) = m.whole || was.whole
        /** Мест пропусков - только новые после прошлой строки [was]: иначе у книги с сотней сбоев они заняли бы больше всего остального. */
        private fun line(m: Mark, was: Mark?) = (listOf(m.place, m.frames, m.part, m.files, m.skipped, m.percent, m.toc, if (m.whole) 1 else 0, m.name, m.chapter, m.lost.drop(was?.lost?.size ?: 0).joinToString(" ") { "${it.first}-${it.last}" }).joinToString("\t") + "\n").toByteArray()

        /** Что в записях книги осталось непрочитанным, когда закончена запись [head], дошедшая до [now]: места прошлого списка [was], кроме
         * записанного сейчас, и новые. null - прочитано все. Список другой книги или другого ее разбора не в счет. */
        fun unread(was: RecordLog?, head: Head, now: Mark): Mark? {
            val kept = was?.takeIf { it.head.sameBook(head) }?.last?.lost.orEmpty().filter { it.first !in head.from until now.place }
            val all = (now.lost + kept).distinctBy { it.first }.sortedBy { it.first }
            return now.copy(skipped = now.skipped - now.lost.size + all.size, lost = all).takeIf { it.skipped > 0 }
        }

        private const val ASKED = "asked"
        private const val ASKS = 2
        /** Показать ли самим окно о незаконченной записи: [ASKS] раза на нее, дальше она ждет в меню книги. Счет лежит рядом с
         * дневником, а новый дневник (запись продолжили) начинает его заново. */
        fun ask(dir: File): Boolean {
            val f = File(dir, ASKED); val n = try { f.readText().toIntOrNull() ?: 0 } catch (e: IOException) { 0 }
            if (n >= ASKS) return false
            try { f.writeText("${n + 1}") } catch (e: IOException) {}   // не записалось - спросим лишний раз
            return true
        }

        fun delete(dir: File) { File(dir, NAME).delete() }

        /** Новый дневник вместо прежнего, с местами [marks]. */
        fun start(dir: File, head: Head, marks: List<Mark>): RecordLog {
            File(dir, ASKED).delete()
            val f = File(dir, NAME); val tmp = File(dir, "$NAME.tmp")
            val json = JSONObject().put("uri", head.uri).put("first", head.first).put("last", head.last).put("split", head.split.name).put("tempo", head.tempo.toDouble())
                .put("target", head.target).put("title", head.title).put("author", head.author).put("voice", head.voice).put("rate", head.rate).put("content", head.content)
                .put("parser", head.parser).put("parts", head.parts).put("folder", head.folder).put("blank", head.blank).put("kbps", head.kbps).put("from", head.from).put("fg", head.fg).put("toc", head.toc)
            FileOutputStream(tmp).use { o -> o.write("$json\n".toByteArray()); marks.forEachIndexed { i, m -> o.write(line(m, marks.getOrNull(i - 1))) }; o.fd.sync() }
            if (!tmp.renameTo(f)) throw IOException("rename")
            return RecordLog(f, head, marks.toMutableList())
        }

        /** Что осталось от прошлой записи; null - ничего или не разобрать. */
        fun read(dir: File): RecordLog? {
            val f = File(dir, NAME)
            val lines = try { f.readText() } catch (e: IOException) { return null }.split('\n').dropLast(1)   // после последнего перевода строки - недописанное
            val head = try { JSONObject(lines.firstOrNull() ?: return null).run {
                Head(getString("uri"), getInt("first"), getInt("last"), RecordSplit.valueOf(getString("split")), getDouble("tempo").toFloat(), getString("target"), getString("title"), getString("author"),
                    if (has("voice")) getString("voice") else null, getInt("rate"), getString("content"), getInt("parser"), getInt("parts"), if (has("folder")) getString("folder") else null, getBoolean("blank"), optInt("kbps", AacFile.USUAL), optInt("from", Int.MAX_VALUE), if (has("fg")) getString("fg") else null, if (has("toc")) getInt("toc") else null)   // в дневниках до 1.2 качества нет
            } } catch (e: JSONException) { return null } catch (e: IllegalArgumentException) { return null }
            val marks = ArrayList<Mark>()
            for (s in lines.drop(1)) marks += mark(s, marks.lastOrNull()?.lost.orEmpty()) ?: break
            return if (marks.isEmpty()) null else RecordLog(f, head, marks)
        }
        private fun mark(s: String, before: List<IntRange>): Mark? {
            val p = s.split('\t'); val n = p.take(8).map { it.toLongOrNull() ?: return null }
            // в дневниках до 1.2 мест нет, только число
            val lost = p.getOrNull(10).orEmpty().split(' ').filter { it.isNotEmpty() }.map { r -> r.split('-').map { it.toIntOrNull() ?: return null }.let { if (it.size == 2) it[0]..it[1] else return null } }
            return if (p.size < 10) null else Mark(n[0].toInt(), n[1], n[2].toInt(), n[3].toInt(), n[4].toInt(), n[5].toInt(), n[6].toInt(), n[7] == 1L, p[8], p[9], if (lost.isEmpty()) before else before + lost)
        }
    }
}
