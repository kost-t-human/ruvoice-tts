package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Страницы PDF в текст: что снимается и что обязано уцелеть. Страницы как их отдает система: строки через \r\n. */
class PdfTextTest {
    private val body = listOf("Старый дом стоял на самом краю деревни, и окна его", "смотрели на реку. Каждое утро Марья выходила на крыльцо", "и ждала лодку. Лодки не было, вода поднималась, и на", "дальнем берегу уже не горели огни.")
    /** Страница [i] своими словами: повтор целой строки сам сошел бы за колонтитул. */
    private fun body(i: Int) = body.map { it.replaceAfterLast(' ', "остров" + ('а' + i)) }
    private fun page(vararg s: String) = s.joinToString("\r\n")
    private fun pages(n: Int, f: (Int) -> List<String>) = List(n) { f(it).joinToString("\r\n") }
    private fun reason(vararg p: String?) = try { PdfText.text(p.toList()); null } catch (e: BookError) { e.reason }
    private fun paras(vararg p: String, isWord: (String) -> Boolean = { false }) = TxtBook.parse(PdfText.text(p.toList(), isWord), isWord = isWord).map { it.text }

    /** Дефис в конце строки система отдает одним знаком или уже с переводом строки. Склеить слово или оставить дефис, решает словарь. */
    @Test fun hyphenAtLineEnd() {
        for (h in listOf("\u0002", "\u0002\r\n", "\uFFFE", "-\r\n")) {
            val t = paras(page(body[0], "смотрели на реку, и кто${h}то вышел на крыльцо, где вода под${h}нималась.")) { it == "поднималась" }.single()
            assertEquals("Старый дом стоял на самом краю деревни, и окна его смотрели на реку, и кто-то вышел на крыльцо, где вода поднималась.", t)
        }
    }

    /** Глаголов и наречий в словаре аппки нет, а переносы в PDF на каждой странице: незнакомое слово склеивается, дефис остается у составных. */
    @Test fun unknownWordsAreJoined() {
        val known = setOf("исследовательской", "сына", "гимназиста", "дом", "лес")
        fun one(a: String, b: String, page: Boolean = false, more: String = "") = paras(*(if (page) arrayOf("${body[0]} $a-", "$b ${body[1]} $more") else arrayOf(page("${body[0]} $a-", "$b ${body[1]} $more")))) { it in known }
            .joinToString(" ").substringAfter("окна его ").substringBefore(" смотрели")
        for ((a, b) in listOf("подни" to "мался", "посмот" to "реть", "по" to "казались", "Нефе" to "риркара", "про" to "ходит", "сме" to "шно"))
            for (page in listOf(false, true)) assertEquals("страница $page", a + b, one(a, b, page))
        for ((a, b) in listOf("научно" to "исследовательской", "сына" to "гимназиста", "по" to "русски", "по" to "нашему", "во" to "первых", "кое" to "как", "чуть" to "чуть", "кто" to "то", "из" to "за", "мало" to "помалу"))
            assertEquals("$a-$b", one(a, b))
        assertEquals("целиком в другом месте книги", "жили-были", one("жили", "были", more = "Так и жили-были."))
    }

    /** Колонтитул и номер рвут фразу на каждой странице. */
    @Test fun headersAndNumbers() {
        val p = pages(10) { listOf("А. П. Чехов. Дом", "Повести ${it + 5}") + body(it).map { s -> "$s." } + "${it + 5}" }
        val t = PdfText.text(p)
        assertEquals("", Regex("Чехов|Повести|\\d").findAll(t).joinToString { it.value })
        assertEquals("страницы на месте", 10, t.split('\u000C').size); assertEquals(10, Regex("Старый дом").findAll(t).count())
    }

    /** На четных и нечетных страницах разное. */
    @Test fun mirroredHeaders() {
        val t = PdfText.text(pages(12) { listOf(if (it % 2 == 0) "${it + 1} Чехов" else "Степь ${it + 1}") + body(it) })
        assertEquals(List(12) { body(it).joinToString("\n") }, t.split('\u000C'))
    }

    /** Короткие главы с новой страницы: заголовки похожи друг на друга, но это не колонтитул; номер главы - не номер страницы. */
    @Test fun chapterHeadingsStay() {
        val word = PdfText.text(pages(12) { (if (it % 3 == 0) listOf("Глава ${it / 3 + 1}") else emptyList()) + body(it) + "${it + 1}" })
        assertEquals(listOf("Глава 1", "Глава 2", "Глава 3", "Глава 4"), word.lines().map { it.trim('\u000C') }.filter { "Глава" in it }.map { it.substring(it.indexOf("Глава")) })
        val bare = PdfText.text(pages(12) { (if (it % 3 == 0) listOf("${it / 3 + 1}") else emptyList()) + body(it) + "${it + 7}" })
        assertEquals(listOf("1", "2", "3", "4"), Regex("\\d+").findAll(bare).map { it.value }.toList())
    }

    /** Номер посреди фразы: лист с двумя страницами книги, шаг номеров 2, и короткий файл. */
    @Test fun loneNumberAtEdge() {
        assertEquals("", Regex("\\d+").findAll(PdfText.text(pages(8) { listOf("${it * 2 + 4}") + body(it) + "${it * 2 + 5}" })).joinToString { it.value })
        assertEquals(listOf(body.joinToString(" ")), paras(page(body[0], body[1], "17"), page(*body.drop(2).toTypedArray())))
        assertEquals("год посреди страницы", true, "1941" in PdfText.text(listOf(page(body[0], "1941", body[1]))))
    }

    @Test fun marksGoBackToTheirLine() {
        assertEquals("${body[0]} [4]. Потом", PdfText.text(listOf(page(body[0], "[4]", ". Потом"))))
        assertEquals("${body[0]}, река) и [2, 3–5] лес", PdfText.text(listOf(page(body[0], ", река", ") и", "[2, 3–5] лес"))))
        for (s in listOf("Он замолчал.\n...и вдруг пошел дальше.", "Список литературы.\n[1] Иванов И. Дом.\n[2] Петров П. Река.")) assertEquals(s, PdfText.text(listOf(s)))
    }

    @Test fun picturesAndBrokenFonts() {
        assertEquals("скан", BookError.Reason.PICTURES, reason("", "\r\n", "12"))
        assertEquals("не прочлась ни одна", BookError.Reason.DAMAGED, reason(null, null))
        assertNull("пустая страница среди полных", reason(body.joinToString("\r\n"), "", null, body.joinToString("\r\n")))
        assertEquals("кодировка", BookError.Reason.FONTS, reason("³ÑÆÇÓÉÂÐËÇ ÖÑÑÕÅÇÕÔÕÅËÇ ³ÑÆÇÓÉÂÐËÇ 1999"))
        assertNull("французский", reason("L'été dernier, à côté du théâtre, l'élève a été très gêné par la fenêtre fermée."))
        assertNull("немецкий", reason("Über den Häusern läuft größere Mühe für schöne Bäume."))
    }

    /** Что пришло из процесса, где разбирали чужой файл: длине страницы верить нельзя. */
    @Test fun pipeIsNotTrusted() {
        fun read(vararg what: Any) = PdfService.pages(java.io.DataInputStream(java.io.ByteArrayOutputStream().also { o -> java.io.DataOutputStream(o).run { for (w in what) if (w is Int) writeInt(w) else write(w as ByteArray) } }.toByteArray().inputStream()))
        fun why(vararg what: Any) = try { read(*what); null } catch (e: BookError) { e.reason }
        val dom = "дом".toByteArray()
        assertEquals(listOf("дом", null, ""), read(dom.size, dom, -2, 0, -1))
        assertEquals("пароль", BookError.Reason.PASSWORD, why(-3))
        for (n in listOf(-4, -5, Int.MIN_VALUE, Int.MAX_VALUE, (16 shl 20) + 1)) assertEquals("$n", BookError.Reason.DAMAGED, why(dom.size, dom, n))
        assertEquals("оборвалась - прочитанное цело", listOf("дом", null), read(dom.size, dom)); assertTrue("и это обрезок", read(dom.size, dom).cut); assertFalse(read(dom.size, dom, -1).cut); assertEquals("ничего не прочла", BookError.Reason.DAMAGED, why(-2)); assertEquals("посреди страницы", BookError.Reason.DAMAGED, why(100, dom))
    }

    /** Разбор завис: труба молчит, и чтение кончается ошибкой, а не концом. */
    @Test fun hungPageKeepsTheRest() {
        fun read(vararg pages: String) = PdfService.pages(java.io.DataInputStream(java.io.SequenceInputStream(
            java.io.ByteArrayOutputStream().also { o -> java.io.DataOutputStream(o).run { for (p in pages) { val b = p.toByteArray(); writeInt(b.size); write(b) } } }.toByteArray().inputStream(),
            object : java.io.InputStream() { override fun read(): Int = throw java.io.IOException("нет ответа") })))
        val p = read("дом", "лес"); assertEquals(listOf("дом", "лес", null), p); assertTrue(p.cut)
        assertEquals("ничего не прочла", BookError.Reason.DAMAGED, try { read(""); null } catch (e: BookError) { e.reason })
    }

    /** Обрезок держит за последней прочитанной страницей пустую, и целая книга бывает той же длины. */
    @Test fun wholeBeatsCut() {
        fun p(n: Int, cut: Boolean) = PdfService.Companion.Pages(List(n) { "$it" }, cut)
        for ((a, b, second) in listOf(Triple(p(10, true), p(10, false), true), Triple(p(10, true), p(9, false), true), Triple(p(5, true), p(7, true), true), Triple(p(7, true), p(5, true), false), Triple(p(5, false), p(7, true), false)))
            assertTrue("${a.size} ${a.cut} и ${b.size} ${b.cut}", PdfService.better(a, b) === if (second) b else a)
    }

    /** Место в книге - смещение в тексте. */
    @Test fun sameTextEveryTime() { val p = pages(9) { listOf("Дом ${it + 1}") + body(it) }; assertEquals(PdfText.text(p), PdfText.text(p)) }
}
