package ru.kost.ruvoice.book

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.security.MessageDigest

/** Разобранная книга на диске. Файл cacheDir/books/<key>.bin; другая версия формата или битый файл дают null. */
object BookCache {
    private const val VERSION = 1

    fun key(uri: String, size: Long, modified: Long): String =
        MessageDigest.getInstance("SHA-1").digest("$uri|$size|$modified".toByteArray()).joinToString("") { "%02x".format(it) }

    fun write(doc: BookDoc, f: File) {
        f.parentFile?.mkdirs()
        DataOutputStream(BufferedOutputStream(f.outputStream(), 1 shl 16)).use { o ->
            fun str(s: String) { val b = s.toByteArray(); o.writeInt(b.size); o.write(b) }
            fun para(p: Para) {
                o.writeInt(p.kind.ordinal); str(p.text); o.writeInt(p.start)
                o.writeInt(p.styles.size); for (s in p.styles) { o.writeInt(s.start); o.writeInt(s.end); o.writeInt(s.style.ordinal) }
                o.writeInt(p.notes.size); for (n in p.notes) { o.writeInt(n.at); str(n.id); str(n.label) }
            }
            o.writeInt(VERSION); str(doc.title); str(doc.author); str(doc.lang)
            o.writeInt(doc.chapters.size)
            for (c in doc.chapters) { str(c.title); o.writeInt(c.paras.size); for (p in c.paras) para(p) }
            o.writeInt(doc.notes.size)
            for ((id, ps) in doc.notes) { str(id); o.writeInt(ps.size); for (p in ps) para(p) }
            val cv = doc.cover
            if (cv == null) o.writeInt(-1) else { o.writeInt(cv.size); o.write(cv) }
        }
    }

    fun read(f: File): BookDoc? = try {
        val limit = f.length()
        DataInputStream(BufferedInputStream(f.inputStream(), 1 shl 16)).use { i ->
            // длина и счетчик больше размера файла = битый файл, не пытаемся выделять память
            fun cnt(): Int = i.readInt().also { if (it < 0 || it > limit) throw EOFException() }
            fun str(): String { val b = ByteArray(cnt()); i.readFully(b); return String(b) }
            fun para(): Para {
                val kind = ParaKind.values()[i.readInt()]; val text = str(); val start = i.readInt()
                val styles = List(cnt()) { StyleSpan(i.readInt(), i.readInt(), Style.values()[i.readInt()]) }
                val notes = List(cnt()) { NoteRef(i.readInt(), str(), str()) }
                return Para(kind, text, styles, notes, start)
            }
            if (i.readInt() != VERSION) return null
            val title = str(); val author = str(); val lang = str()
            val chapters = List(cnt()) { Chapter(str(), List(cnt()) { para() }) }
            val notes = LinkedHashMap<String, List<Para>>()
            repeat(cnt()) { val id = str(); notes[id] = List(cnt()) { para() } }
            val cl = i.readInt()
            val cover = if (cl < 0) null else ByteArray(cl.also { if (it > limit) throw EOFException() }).also { i.readFully(it) }
            BookDoc(title, author, lang, chapters, notes, cover)
        }
    } catch (e: Exception) { null }
}
