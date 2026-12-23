package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.Sentences
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Rules

/** Закладки простым текстом: фраза закладки, фраза перед ней, глава. */
class MarksTextTest {
    private fun doc(author: String, vararg chapters: List<Pair<ParaKind, String>>): BookDoc {
        var at = 0; val images = HashMap<Int, ImageRef>()
        val all = chapters.map { c ->
            Chapter(c[0].second, c.map { (k, t) -> Para(k, t, emptyList(), emptyList(), at).also { if (k == ParaKind.IMAGE) images[at] = ImageRef("#i", ""); at += t.length + 1 } })
        }
        return BookDoc("Туман", author, "ru", all, emptyMap(), null, images)
    }
    private val book = doc("Петров",
        listOf(ParaKind.TITLE to "Глава 1", ParaKind.TEXT to "Он вошел. Он сел.", ParaKind.IMAGE to "", ParaKind.TEXT to "Она ушла. Стало тихо."),
        listOf(ParaKind.TITLE to "Глава 2", ParaKind.TEXT to "Утро. День."))
    private fun send(d: BookDoc, vararg at: Int) = send(d, at.map { Place(it, 0, "") }, null)
    private fun send(d: BookDoc, marks: List<Place>, note: ((String) -> String)?) = MarksText.build(d, marks, { o ->
        val p = ReaderRules.para(d, o); val s = Sentences.starts(p.text, Rules(), Layers.of("ru")).toList().ifEmpty { listOf(0) }
        val i = s.indexOfLast { it <= o - p.start }.coerceAtLeast(0)
        p.start + s[i] until p.start + (s.getOrNull(i + 1) ?: p.text.length)
    }, { o -> d.chapters.last { it.start <= o }.title }, "Иллюстрация", note) { n, of -> "вошло $n из $of" }
    private fun at(text: String) = book.chapters.flatMap { it.paras }.first { text in it.text }.let { it.start + it.text.indexOf(text) }

    @Test fun phraseAndBefore() = assertEquals(
        "Петров. Туман\n\nГлава 1\n\nОн вошел.\nОн сел.\n\nОна ушла.\nСтало тихо.\n\nГлава 2\n\nУтро.\nДень.",
        send(book, at("День"), at("Он сел"), at("тихо")))

    @Test fun notesOnlyWhenAsked() {
        val marks = listOf(Place(at("Он сел"), 0, "", "Почему?", 5), Place(at("День"), 0, ""))
        assertEquals("Петров. Туман\n\nГлава 1\n\nОн вошел.\nОн сел.\nЗаметка: Почему?\n\nГлава 2\n\nУтро.\nДень.", send(book, marks) { "Заметка: $it" })
        assertEquals(send(book, at("Он сел"), at("День")), send(book, marks, null))
    }

    @Test fun firstPhrase() {
        assertEquals("заголовок уже написан", "Петров. Туман\n\nГлава 2\n\nУтро.", send(book, at("Утро")))
        val anon = doc("", listOf(ParaKind.TEXT to "Раз. Два.")).let { d -> d.copy(chapters = d.chapters.map { it.copy(title = "Пролог") }) }
        assertEquals("первая фраза книги без автора", "Туман\n\nПролог\n\nРаз.", send(anon, 0))
    }

    @Test fun picture() {
        assertEquals("Петров. Туман\n\nГлава 1\n\nОн сел.\nИллюстрация", send(book, book.images.keys.single()))
        assertEquals("перед фразой картинка: прежняя фраза текста", "Петров. Туман\n\nГлава 1\n\nОн сел.\nОна ушла.", send(book, at("Она")))
    }

    @Test fun tooMuch() {
        val few = doc("", listOf(ParaKind.TEXT to "Слово. ".repeat(300).trim()))
        assertTrue("вошли все", "вошло" !in send(few, *IntArray(300) { it * 7 }))
        val line = "Старик сел у печи, долго молчал и смотрел на огонь."
        val long = doc("", List(1500) { ParaKind.TEXT to line })
        val s = send(long, *IntArray(1500) { it * (line.length + 1) })
        assertTrue("${s.toByteArray().size}", s.toByteArray().size in MarksText.MAX - 500..MarksText.MAX + 100)
        assertTrue(s.takeLast(40), Regex("вошло [1-9]\\d* из 1500$").containsMatchIn(s))
    }
}
