package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.*

class TtsTextTest {
    private fun para(text: String, notes: List<NoteRef> = emptyList(), kind: ParaKind = ParaKind.TEXT, start: Int = 100) =
        Para(kind, text, emptyList(), notes, start)

    private fun doc(notes: Map<String, List<Para>> = emptyMap()) = BookDoc("t", "a", "ru", emptyList(), notes, null)

    private fun build(p: Para, from: Int = 0, d: BookDoc = doc(), footnotes: Boolean = true, edits: List<ParaEdit> = emptyList()) =
        TtsTexts.build(p, from, d, footnotes, edits, "Сноска.", "Конец сноски.", "Иллюстрация.")

    @Test fun tailFromOffset() {
        val t = build(para("Раз. Два."), 5)
        assertEquals("Два.", t.text)
        assertEquals(5, t.toSource(0))
        assertEquals(9, t.toSource(4))
    }

    /** Ряд таблицы голосу - те же ячейки через запятую, места знаков на месте. */
    @Test fun tableRow() { val t = build(para("Меч,\t5,\t\t10")); assertEquals("Меч, 5,  10", t.text); assertEquals(9, t.toSource(9)) }

    /** Предложения, которые и не собирались читать, непрочитанными не считаются. */
    @Test fun saysOnlySpoken() {
        val p = para("Раз. (Смех.) «Три». Метка."); val all = listOf(0..4, 5..12, 13..19, 20..25)
        fun says(skips: List<SkipRule> = emptyList(), from: Int = 0) = TtsTexts.build(p, from, doc(), true, emptyList(), "", "", "", skips = skips).let { t -> all.map(t::says) }
        assertEquals(listOf(true, true, true, true), says())
        assertEquals(listOf(true, false, true, true), says(listOf(SkipRule.Brackets(false))))
        assertEquals("сказанное раньше не потеряно", listOf(false, true, true, true), says(from = 5))
    }

    @Test fun footnoteInserted() {
        val d = doc(mapOf("n1" to listOf(para("Текст сноски."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), d = d)
        assertEquals("Слово Сноска. Текст сноски. Конец сноски. дальше.", t.text)
        assertEquals(4, t.toSource(4)); assertEquals(8, t.toSource(5)); assertEquals(8, t.toSource(10))
        assertEquals(8, t.toSource(t.text.indexOf("Конец")))
        assertEquals(9, t.toSource(t.text.indexOf("дальше") ))
        assertEquals(16, t.toSource(t.text.length))
    }

    /** Без слов вокруг сноску отделяет от фразы точка, если ее там нет; место у нее - метка. */
    @Test fun noteWithoutWords() {
        fun say(text: String, note: String, start: String, end: String): String {
            val at = text.indexOf("[1]") + 3; val d = doc(mapOf("n" to listOf(para(note))))
            val t = TtsTexts.build(para(text, listOf(NoteRef(at, "n", "[1]"))), 0, d, true, emptyList(), start, end, "Иллюстрация.")
            for (i in 1..t.text.length) assertTrue("карта не растет", t.toSource(i) >= t.toSource(i - 1))
            for (w in note.split(' ')) assertEquals(at, t.toSource(t.text.indexOf(w)))
            return t.text
        }
        assertEquals("Слово. Текст сноски. дальше.", say("Слово[1] дальше.", "Текст сноски.", "", ""))
        assertEquals("Он \"ушел\". Без точки. дальше.", say("Он \"ушел\" [1] дальше.", "Без точки", "", ""))
        assertEquals("Слово! Текст.", say("Слово![1]", "Текст.", "", ""))
        assertEquals("Слово Сноска. Без точки. дальше.", say("Слово[1] дальше.", "Без точки", "Сноска.", ""))
    }

    /** Сноска вместе со словами вокруг - свой кусок; точка, которая кончает фразу книги, остается книге. */
    @Test fun notesMarked() {
        val d = doc(mapOf("n" to listOf(para("Первая.")), "m" to listOf(para("Вторая"))))
        fun cut(start: String, end: String) = TtsTexts.build(para("Слово[1] и дело[2].", listOf(NoteRef(8, "n", "[1]"), NoteRef(18, "m", "[2]"))), 0, d, true, emptyList(), start, end, "")
            .let { t -> t.notes.map { t.text.substring(it).trim() } to t.notes.foldRight(t.text) { r, s -> s.removeRange(r) } }
        assertEquals(listOf("Сноска. Первая. Конец сноски.", "Сноска. Вторая Конец сноски.") to "Слово и дело.", cut("Сноска.", "Конец сноски."))
        assertEquals(listOf("Сноска. Первая.", "Сноска. Вторая.") to "Слово и дело.", cut("Сноска.", ""))
        assertEquals(listOf("Первая.", "Вторая.") to "Слово. и дело..", cut("", ""))
        assertEquals(emptyList<IntRange>(), build(para("Слово.")).notes)
    }

    @Test fun footnotesOff() {
        val d = doc(mapOf("n1" to listOf(para("Текст сноски."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), d = d, footnotes = false)
        assertEquals("Слово дальше.", t.text)
        assertEquals(8, t.toSource(5)); assertEquals(9, t.toSource(6)); assertEquals(16, t.toSource(t.text.length))
    }

    /** Метка не звучит и без скобок, и с выключенными сносками. Слова ссылки и номер главы без сноски - текст. */
    @Test fun labelSilent() {
        val d = doc(mapOf("n" to listOf(para("Т."))))
        fun say(text: String, label: String, id: String = "n"): String {
            val at = text.indexOf(label) + label.length
            val t = build(para(text, listOf(NoteRef(at, id, label))), d = d, footnotes = false)
            for (i in 1..t.text.length) assertTrue("$text: карта не растет", t.toSource(i) >= t.toSource(i - 1))
            assertEquals(text.length, t.toSource(t.text.length))
            for (i in t.text.indices) assertEquals("$text: $i", t.text[i], text[t.toSource(i)])
            return t.text
        }
        assertEquals("Он сказал. Да", say("Он сказал2. Да", "2")); assertEquals("Он. Да", say("Он [3]. Да", "[3]")); assertEquals("Он да", say("Он * да", "*"))
        assertEquals("Он, да", say("Он{IV}, да", "{IV}")); assertEquals("Он да", say("Он[а] да", "[а]")); assertEquals("Он да", say("Он note 12 да", "note 12"))
        assertEquals("Он", say("Он [5]", "[5]"))
        assertEquals("Смотри здесь.", say("Смотри здесь.", "здесь")); assertEquals("В главе 5.", say("В главе 5.", "главе 5"))
        assertEquals("Он да", say("Он[5] да", "[5]", "нет"))
    }

    /** Номер со ссылкой не на сноску звучит, явная метка (type="note", скобки) молчит и без своей сноски. */
    @Test fun linkToSectionIsText() {
        val d = BookParser.parse("""<FictionBook xmlns:l="x"><body><section><p>Раздел <a l:href="#s2">1.2</a>, глава <a l:href="#s3">5</a>, тело<a l:href="#s4">[6]</a>, слово<a type="note" l:href="#нет">[7]</a>, дело<a l:href="#n1">2</a>.</p></section></body>
            <body name="notes"><section id="n1"><p>Т.</p></section></body></FictionBook>""".toByteArray(), "a.fb2")
        assertEquals("Раздел 1.2, глава 5, тело, слово, дело.", build(d.chapters[0].paras[0], d = d, footnotes = false).text)
    }

    @Test fun image() {
        val t = build(para("", kind = ParaKind.IMAGE))
        assertEquals("Иллюстрация.", t.text)
        assertEquals(0, t.toSource(5))
    }

    @Test fun imageAlt() {
        fun of(alt: String): TtsText {
            val p = para("", kind = ParaKind.IMAGE)
            return build(p, d = doc().copy(images = mapOf(p.start to ImageRef("#i", alt))))
        }
        val t = of("Карта острова")
        assertEquals("Иллюстрация: Карта острова.", t.text)
        for (i in 0..t.text.length) assertEquals(0, t.toSource(i))
        assertEquals("Иллюстрация: Кто там?", of("Кто там?").text)
        assertEquals("Иллюстрация: Карта.", of("Карта. ").text)
        assertEquals("", build(para("", kind = ParaKind.IMAGE), d = doc().copy(images = mapOf(100 to ImageRef("#i", "Узор", decorative = true)))).text)
        assertEquals("имя файла не читается", "Иллюстрация.", of("image4.jpg").text)
        val p = para("", kind = ParaKind.IMAGE); val d = doc().copy(images = mapOf(p.start to ImageRef("#i", "Карта острова")))
        fun words(image: String, caption: Boolean) = TtsTexts.build(p, 0, d, true, emptyList(), "", "", image, caption = caption).text
        assertEquals("без подписи", "Иллюстрация.", words("Иллюстрация.", false)); assertEquals("молчит", "", words("", false))
    }

    @Test fun editApplied() {
        val t = build(para("слово дальше", listOf(), start = 100), edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово дальше", t.text)
        for (i in 0..5) assertEquals(0, t.toSource(i))
        assertEquals(5, t.toSource(6))
        assertEquals(6, t.toSource(7))
        assertEquals(12, t.toSource(t.text.length))
    }

    @Test fun editOfOtherParaIgnored() {
        val t = build(para("слово"), edits = listOf(ParaEdit(7, 0, 5, "х")))
        assertEquals("слово", t.text)
    }

    /** Правка всей книги действует и в сноске. */
    @Test fun bookEditInFootnote() {
        val note = Para(ParaKind.TEXT, "Замок сгорел.", emptyList(), emptyList(), 0)
        val p = para("Это замок1 у реки.", listOf(NoteRef(10, "n", "1")))
        assertEquals("Это зам+ок сноска Зам+ок сгорел. конец у реки.", TtsTexts.build(p, 0, doc().copy(notes = mapOf("n" to listOf(note))), true,
            listOf(ParaEdit(ParaEdit.BOOK, 0, 0, "зам+ок", "замок")), "сноска", "конец", "").text.replace(Regex(" +"), " "))
    }

    /** Разбор книги сменился, и на месте правки другое слово: чужие буквы она не заменяет. */
    @Test fun editOfMovedWordSilent() {
        val e = listOf(ParaEdit(100, 0, 5, "сл+ово", "слово"))
        assertEquals("сл+ово дальше", build(para("слово дальше"), edits = e).text)
        assertEquals("ну слово", build(para("ну слово"), edits = e).text)
        assertEquals("окно прежней правки не найдет и не сотрет", 0, ru.kost.ruvoice.reader.Pronounce(para("ну слово"), 0..1).here(e).size)
    }

    @Test fun fromInsideEdit() {
        val t = build(para("слово дальше"), from = 2, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово дальше", t.text)
        assertEquals(2, t.toSource(3))
        assertEquals(6, t.toSource(7))
    }

    @Test fun fromInsideNoteLabel() {
        val d = doc(mapOf("n1" to listOf(para("Т."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), from = 6, d = d)
        assertEquals(" Сноска. Т. Конец сноски. дальше.", t.text)
        assertEquals(8, t.toSource(0))
    }

    @Test fun fromAfterNote() {
        val d = doc(mapOf("n1" to listOf(para("Т."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), from = 9, d = d)
        assertEquals("дальше.", t.text)
    }

    /** Сноску пропустили: читать с места метки, но без нее; следующая сноска на месте. */
    @Test fun restAfterSkippedNote() {
        val d = doc(mapOf("a" to listOf(para("А.")), "b" to listOf(para("Б."))))
        val p = para("Раз[1] два[2]", listOf(NoteRef(6, "a", "[1]"), NoteRef(13, "b", "[2]")))
        val t = TtsTexts.build(p, 6, d, true, emptyList(), "Сноска.", "Конец сноски.", "Иллюстрация.", afterNote = true)
        assertEquals(" два Сноска. Б. Конец сноски.", t.text)
        assertEquals(7, t.toSource(1))
    }

    @Test fun missingNote() {
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "zz", "[1]"))))
        assertEquals("Слово дальше.", t.text)
    }

    @Test fun twoNotes() {
        val d = doc(mapOf("a" to listOf(para("А.")), "b" to listOf(para("Б."))))
        val p = para("Раз[1] два[2]", listOf(NoteRef(6, "a", "[1]"), NoteRef(13, "b", "[2]")))
        val t = build(p, d = d)
        assertEquals("Раз Сноска. А. Конец сноски. два Сноска. Б. Конец сноски.", t.text)
        assertEquals(6, t.toSource(8))
        assertEquals(13, t.toSource(t.text.length - 3))
        assertEquals(13, t.toSource(t.text.length))
    }

    @Test fun editAndNoteInOnePara() {
        val d = doc(mapOf("a" to listOf(para("А."))))
        val p = para("слово[1] дальше", listOf(NoteRef(8, "a", "[1]")))
        val t = build(p, d = d, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово Сноска. А. Конец сноски. дальше", t.text)
        assertEquals(8, t.toSource(t.text.indexOf("Сноска")))
        assertEquals(9, t.toSource(t.text.indexOf("дальше") ))
    }

    @Test fun noteInsideEditRange() {
        val d = doc(mapOf("a" to listOf(para("А."))))
        val p = para("слово дальше", listOf(NoteRef(3, "a", "[1]")))
        val t = build(p, d = d, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово Сноска. А. Конец сноски. дальше", t.text)
    }

    @Test fun multiParaNote() {
        val d = doc(mapOf("a" to listOf(para("Раз."), para("Два."))))
        val t = build(para("Х[1]", listOf(NoteRef(4, "a", "[1]"))), d = d)
        assertEquals("Х Сноска. Раз. Два. Конец сноски.", t.text)
    }

    @Test fun noteParaWithStylesIsPlain() {
        val n = Para(ParaKind.TEXT, "Курсив.", listOf(StyleSpan(0, 7, Style.ITALIC)), emptyList(), 0)
        val t = build(para("Х[1]", listOf(NoteRef(4, "a", "[1]"))), d = doc(mapOf("a" to listOf(n))))
        assertEquals("Х Сноска. Курсив. Конец сноски.", t.text)
    }

    @Test fun toSourceClamps() {
        val t = build(para("Раз"))
        assertEquals(0, t.toSource(-3))
        assertEquals(3, t.toSource(99))
    }

    /** Мягкий перенос до правил не доходит, а место в книге считается с ним. */
    @Test fun softHyphenDropped() {
        val t = build(para("за\u00ADмок стоит", emptyList()))
        assertEquals("замок стоит", t.text)
        assertEquals(3, t.toSource(2)); assertEquals(7, t.toSource(6))
    }

    /** «Слово[1]» дальше: закрывающая кавычка стоит на месте сноски, а сама сноской не считается. */
    @Test fun signRightAfterNote() {
        val p = ru.kost.ruvoice.book.Para(ru.kost.ruvoice.book.ParaKind.TEXT, "«Слово[1]» и «дом».", emptyList(), listOf(ru.kost.ruvoice.book.NoteRef(9, "n", "[1]")), 0)
        val t = TtsTexts.build(p, 0, ru.kost.ruvoice.book.BookDoc("", "", "ru", listOf(ru.kost.ruvoice.book.Chapter("", listOf(p))), emptyMap(), null), false, emptyList(), "", "", "")
        assertEquals("«Слово» и «дом».", t.text)
        assertTrue(t.signAtNote(p, 6, 7)); assertFalse(t.signAtNote(p, 0, 1)); assertFalse(t.signAtNote(p, 0, 7)); assertFalse(t.signAtNote(p, 14, 15))
    }
}
