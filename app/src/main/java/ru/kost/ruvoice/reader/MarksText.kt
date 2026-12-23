package ru.kost.ruvoice.reader

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.Place

/** Закладки книги простым текстом: автор и название, дальше по ходу книги глава, фраза перед закладкой и ее фраза. */
object MarksText {
    /** Intent с текстом длиннее система не передаст. Байт в utf-8. */
    const val MAX = 100_000

    /** [phrase] - предложение с этим местом, [chapter] - глава места, [image] - слово вместо картинки, [cut] - пометка, если
     * вошло не все: сколько из скольких, [note] - строка с заметкой, null - без заметок. */
    fun build(doc: BookDoc, marks: List<Place>, phrase: (Int) -> IntRange, chapter: (Int) -> String, image: String, note: ((String) -> String)? = null, cut: (Int, Int) -> String): String {
        val sb = StringBuilder(listOf(doc.author, doc.title).filter { it.isNotBlank() }.joinToString(". "))
        var size = sb.toString().toByteArray().size; var last: Int? = null
        val all = marks.sortedBy { it.offset }
        for ((i, m) in all.withIndex()) {
            val head = doc.chapterStart(m.offset)
            val at = phrase(m.offset)
            val said = ReaderRules.text(doc, at).ifEmpty { image }
            val part = (if (head != last) "\n\n" + chapter(m.offset) else "") + "\n\n" + listOfNotNull(before(doc, at.first, head)?.let { ReaderRules.text(doc, phrase(it)) }?.ifEmpty { null }, said, m.note.ifEmpty { null }?.let { note?.invoke(it) }).joinToString("\n")
            size += part.toByteArray().size
            if (size > MAX) { sb.append("\n\n").append(cut(i, all.size)); break }
            sb.append(part); last = head
        }
        return sb.toString()
    }

    /** Место в предложении перед [at] той же главы, что начинается в [head]; заголовок главы и так написан выше. */
    private fun before(doc: BookDoc, at: Int, head: Int): Int? {
        if (ReaderRules.para(doc, at).start < at) return at - 1
        val p = generateSequence(at - 1) { ReaderRules.para(doc, it).start - 1 }.takeWhile { it >= head }.map { ReaderRules.para(doc, it) }.firstOrNull { it.text.isNotBlank() } ?: return null
        return if (p.kind == ParaKind.TITLE) null else p.start + p.text.length - 1
    }
}
