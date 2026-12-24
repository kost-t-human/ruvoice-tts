package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookError.Reason
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Причина, по которой книга не открылась, словами на всех языках интерфейса. */
class BookErrorTextTest {
    private fun strings(loc: String): Map<String, String> {
        val n = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(TestData.root(), "app/src/main/res/$loc/strings.xml")).getElementsByTagName("string")
        return (0 until n.length).associate { n.item(it).attributes.getNamedItem("name").nodeValue to n.item(it).textContent }
    }
    private val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }

    @Test fun everyReasonHasItsOwnWords() {
        val errors = Reason.values().map { BookError(it) } + BookError(Reason.UNSUPPORTED, "CHM") + BookError(Reason.UNSUPPORTED, "DjVu") +BookError(Reason.UNSUPPORTED, "PDF")
        for (loc in listOf("values", "values-en", "values-zh")) {
            val s = strings(loc)
            val said = errors.map { e -> s.getValue(names.getValue(e.text)).also { assertEquals("$loc $e", e.format.isNotEmpty(), "%s" in it) } }
            assertEquals(loc, errors.size, said.filter { it.isNotBlank() }.toSet().size)
            for (n in listOf("book_err_many", "book_skipped", "book_damaged")) assertTrue("$loc $n", !s[n].isNullOrBlank())
        }
    }

    /** Название формата видно, технические подробности нет. */
    @Test fun detailIsNotShown() {
        assertEquals("zip LZMA", BookError(Reason.UNSUPPORTED, "zip LZMA").format)
        for (e in listOf(BookError(Reason.DAMAGED, "stack"), BookError(Reason.UNSUPPORTED, "запись не читается"), BookError(Reason.UNSUPPORTED, "x".repeat(20)))) assertEquals("$e", "", e.format)
        assertEquals(R.string.book_err_unknown, BookError(Reason.UNSUPPORTED, "запись не читается").text)
    }
}
