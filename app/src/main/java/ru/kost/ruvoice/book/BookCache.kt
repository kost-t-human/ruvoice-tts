package ru.kost.ruvoice.book

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.security.MessageDigest

/** Разобранная книга на диске, в cacheDir/books; другая версия формата или битый файл дают null. */
object BookCache {
    private const val VERSION = 8

    /** Файл кэша книги [uri] с содержимым [content] (хеш файла книги: размер и время у другой книги бывают те же). */
    fun file(dir: File, uri: String, content: String) = File(dir, "${prefix(uri)}$content.bin")
    /** Есть ли кэш книги [uri], хоть какой. */
    fun has(dir: File, uri: String) = prefix(uri).let { p -> dir.list()?.any { it.startsWith(p) && it.endsWith(".bin") } == true }
    /** Картинка книги [uri]; [put] ее не трогает, [delete] удаляет. */
    fun art(dir: File, uri: String) = File(dir, "${prefix(uri)}art.jpg")
    private fun prefix(uri: String) = MessageDigest.getInstance("SHA-1").digest(uri.toByteArray()).joinToString("", postfix = "-") { "%02x".format(it) }

    /** [write] в файл от [file]; кэши прежнего содержимого этой же книги удаляются. */
    fun put(f: File, doc: BookDoc) {
        write(doc, f)
        // времянки умерших записей
        f.parentFile!!.listFiles { x -> x.name.endsWith(".tmp") && x.lastModified() < System.currentTimeMillis() - 3_600_000 }?.forEach { it.delete() }
        f.parentFile!!.listFiles { x -> x != f && x.name.startsWith(f.name.substringBefore('-') + "-") && x.name.endsWith(".bin") }?.forEach { it.delete() }
    }

    /** Все кэши книги. */
    fun delete(dir: File, uri: String) { dir.listFiles { x -> x.name.startsWith(prefix(uri)) }?.forEach { it.delete() } }

    /** Пишет во временный файл и переименовывает: оборванная запись не оставляет битый кэш. */
    fun write(doc: BookDoc, f: File, parserVersion: Int = BookParser.VERSION) {
        f.parentFile?.mkdirs()
        val tmp = File.createTempFile(f.name, ".tmp", f.parentFile) // своя времянка: параллельные записи не мешают друг другу
        try {
            writeTo(doc, tmp, parserVersion)
            if (!tmp.renameTo(f)) throw java.io.IOException("rename ${tmp.path}")
        } catch (e: Exception) { tmp.delete(); throw e }
    }

    private fun writeTo(doc: BookDoc, f: File, parserVersion: Int) {
        DataOutputStream(BufferedOutputStream(f.outputStream(), 1 shl 16)).use { o ->
            fun str(s: String) { val b = s.toByteArray(Charsets.UTF_8); o.writeInt(b.size); o.write(b) }
            fun para(p: Para) {
                o.writeInt(p.kind.ordinal); str(p.text); o.writeInt(p.start)
                o.writeInt(p.styles.size); for (s in p.styles) { o.writeInt(s.start); o.writeInt(s.end); o.writeInt(s.style.ordinal) }
                o.writeInt(p.notes.size); for (n in p.notes) { o.writeInt(n.at); str(n.id); str(n.label) }
            }
            o.writeInt(VERSION); o.writeInt(parserVersion); str(doc.title); str(doc.author); str(doc.lang)
            o.writeInt(doc.chapters.size)
            for (c in doc.chapters) { str(c.title); o.writeInt(c.level); o.writeBoolean(c.part); o.writeInt(c.paras.size); for (p in c.paras) para(p) }
            o.writeInt(doc.notes.size)
            for ((id, ps) in doc.notes) { str(id); o.writeInt(ps.size); for (p in ps) para(p) }
            val cv = doc.cover
            if (cv == null) o.writeInt(-1) else { o.writeInt(cv.size); o.write(cv) }
            o.writeInt(doc.images.size); for ((s, r) in doc.images) { o.writeInt(s); str(r.key); str(r.alt); o.writeBoolean(r.decorative) }
            o.writeInt(doc.printed.size); for (p in doc.printed) { str(p.label); o.writeInt(p.offset) }
            o.writeInt(doc.glossary.size); for (t in doc.glossary) { str(t.word); str(t.text) }
            o.writeBoolean(doc.chess); o.writeBoolean(doc.torn)
        }
    }

    fun read(f: File, parserVersion: Int = BookParser.VERSION): BookDoc? = try {
        val input = f.inputStream()
        DataInputStream(BufferedInputStream(input, 1 shl 16)).use { i ->
            val limit = input.channel.size()   // открытого файла: по пути в это время мог лечь уже другой
            // длина и счетчик больше размера файла = битый файл, не пытаемся выделять память
            fun cnt(): Int = i.readInt().also { if (it < 0 || it > limit) throw EOFException() }
            fun str(): String { val b = ByteArray(cnt()); i.readFully(b); return String(b, Charsets.UTF_8) }
            fun para(): Para {
                val kind = ParaKind.values()[i.readInt()]; val text = str(); val start = i.readInt()
                val styles = List(cnt()) { StyleSpan(i.readInt(), i.readInt(), Style.values()[i.readInt()]) }
                val notes = List(cnt()) { NoteRef(i.readInt(), str(), str()) }
                return Para(kind, text, styles, notes, start)
            }
            if (i.readInt() != VERSION || i.readInt() != parserVersion) return null
            val title = str(); val author = str(); val lang = str()
            val chapters = List(cnt()) {
                val t = str(); val level = i.readInt(); val part = i.readBoolean()
                Chapter(t, List(cnt()) { para() }, level, part)
            }
            val notes = LinkedHashMap<String, List<Para>>()
            repeat(cnt()) { val id = str(); notes[id] = List(cnt()) { para() } }
            val cl = i.readInt()
            val cover = if (cl < 0) null else ByteArray(cl.also { if (it > limit) throw EOFException() }).also { i.readFully(it) }
            val images = LinkedHashMap<Int, ImageRef>()
            repeat(cnt()) { images[i.readInt()] = ImageRef(str(), str(), i.readBoolean()) }
            BookDoc(title, author, lang, chapters, notes, cover, images, List(cnt()) { PrintPage(str(), i.readInt()) }, List(cnt()) { Term(str(), str()) }).apply { chessKnown = i.readBoolean(); torn = i.readBoolean() }
        }
    } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }   // число в битом файле бывает и такое
}
