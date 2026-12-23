package ru.kost.ruvoice.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.text.Signs

/** "Не читать такое": что предлагается, что молчит, что доходит до голоса. */
class SkipRulesTest {
    private val round = SkipRule.Brackets(false)
    private val square = SkipRule.Brackets(true)
    private fun doc(vararg text: String): BookDoc {
        var at = 0
        return BookDoc("t", "a", "ru", listOf(Chapter("", text.map { Para(ParaKind.TEXT, it, emptyList(), emptyList(), at).also { p -> at += p.text.length + 1 } })), emptyMap(), null)
    }
    private val BookDoc.paras get() = chapters[0].paras
    private fun muted(text: String, vararg r: SkipRule) = doc(text).paras[0].let { p -> SkipRules.spans(p, r.toList()).map { p.text.substring(it) } }
    private fun build(p: Para, d: BookDoc, vararg r: SkipRule, from: Int = 0, edits: List<ParaEdit> = emptyList()) =
        TtsTexts.build(p, from, d, true, edits, "Сноска.", "Конец сноски.", "Иллюстрация.", skips = r.toList())
    private fun said(text: String, vararg r: SkipRule) = doc(text).let { build(it.paras[0], it, *r).text }

    @Test fun lineOfferedFromThree() {
        val d = doc("Сайт книг", "Он ушел.", "сайт  КНИГ ", "Она осталась.", "Сайт\u00A0книг", "Сайт книг!")
        assertEquals(listOf(Offer(SkipRule.Line("Сайт книг"), 3)), SkipRules.offer(d, 3))
        assertEquals("с другой ее копии - то же", 3, SkipRules.offer(d, d.paras[2].start).single().count)
        assertEquals(emptyList<Offer>(), SkipRules.offer(d, d.paras[1].start + 2))
        assertEquals("двух мало", emptyList<Offer>(), SkipRules.offer(doc("Да.", "Нет.", "Да."), 0))
        val long = "Да ".repeat(150)
        assertEquals("длинный абзац - текст книги", emptyList<Offer>(), SkipRules.offer(doc(long, long, long), 0))
    }

    @Test fun bracketsOfferedInsidePair() {
        val d = doc("Он (тихо) ушел [2].", "Она (громко) (и зло) вошла.", "Все.")
        assertEquals(listOf(Offer(round, 3)), SkipRules.offer(d, 3))
        assertEquals(listOf(Offer(round, 3)), SkipRules.offer(d, 8))
        assertEquals(listOf(Offer(square, 1)), SkipRules.offer(d, 16))
        assertEquals("снаружи пары", emptyList<Offer>(), SkipRules.offer(d, 1))
        assertEquals(emptyList<Offer>(), SkipRules.offer(d, 10))
        assertEquals("кусок абзаца целиком, от чтеца", listOf(round, square), SkipRules.offer(d, 0, 18).map { it.rule })
        assertEquals("пустая книга", emptyList<Offer>(), SkipRules.offer(BookDoc("t", "a", "ru", emptyList(), emptyMap(), null), 0))
    }

    @Test fun bracketPairs() {
        assertEquals(listOf("(тихо)"), muted("Он (тихо) ушел", round))
        assertEquals(emptyList<String>(), muted("Он (тихо) ушел", square))
        assertEquals("без пары", emptyList<String>(), muted("Он (тихо ушел", round))
        assertEquals(emptyList<String>(), muted("1) раз, 2) два", round))
        assertEquals("без пары рядом с парой", listOf("(пара)"), muted("Он (тихо, и (пара) тут", round))
        assertEquals("вложенные", listOf("(тихо (совсем) так)"), muted("Он (тихо (совсем) так) ушел", round))
        assertEquals("разные", listOf("(тихо [2] так)"), muted("Он (тихо [2] так) ушел", round, square))
        assertEquals(1, muted("(" + "а".repeat(298) + ")", round).size)
        assertEquals("длиннее 300", emptyList<String>(), muted("(" + "а".repeat(299) + ")", round))
        assertEquals("в длинной короткая", listOf("(да)"), muted("(" + "а".repeat(299) + "(да) б)", round))
        assertEquals("смайл не скобка", emptyList<String>(), muted("Да :) и ;-) и :( и все)", round))
        assertEquals(listOf("(спасибо :) большое)"), muted("Да (спасибо :) большое) так", round))
        assertEquals(listOf("(ниже)"), muted("см.:(ниже)", round))
    }

    @Test fun restIsRead() {
        assertEquals("Он ушел.", said("Он (тихо) ушел.", round))
        assertEquals("Он ушел, да.", said("Он ушел (тихо), да.", round))
        assertEquals("Он ушел.", said("Он ушел (тихо).", round))
        assertEquals("Он ушел.", said("Он ушел. (Смех).", round))
        assertEquals("Он ушел.", said("Он ушел. (Смех.)", round))
        assertEquals("фраза целиком в скобках", "", said("(Смех в зале.)", round))
        assertEquals("одни знаки", "", said("- (Смех).", round))
        assertEquals("", said("Сайт  Книг", SkipRule.Line("сайт книг")))
        assertEquals("Сайт книг", said("Сайт книг", round))
        assertEquals("правил нет - прежний текст", "Он (тихо) ушел :)", said("Он (тихо) ушел :)"))
    }

    /** Подсветка идет по карте: каждый знак стоит на своем месте абзаца. */
    @Test fun mapKeepsPlaces() {
        val text = "Он (тихо) ушел (совсем), да [1]."; val d = doc(text); val t = build(d.paras[0], d, round, square)
        for (i in t.text.indices) assertEquals("$i", t.text[i], text[t.toSource(i)])
        assertEquals(text.length, t.toSource(t.text.length))
        val p = doc("Он (тихо) ушел.").paras[0]
        assertEquals("с середины скобок", " ушел.", build(p, d, round, from = 6).text)
        val edits = listOf(ParaEdit(0, 4, 8, "громко"), ParaEdit(0, 10, 14, "пришел"))
        assertEquals("правка внутри скобок молчит вместе с ними", "Он пришел.", build(p, d, round, edits = edits).text)
    }

    @Test fun notes() {
        val note = mapOf("n" to listOf(Para(ParaKind.TEXT, "Т.", emptyList(), emptyList(), 0)))
        fun p(text: String) = Para(ParaKind.TEXT, text, emptyList(), listOf(NoteRef(text.indexOf("[1]") + 3, "n", "[1]")), 0)
        fun d(p: Para) = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(p))), note, null)
        val own = p("Он[1] ушел"); val inside = p("Он (тихо[1]) ушел"); val line = p("Сайт[1]")
        assertEquals("меткой ведает настройка сносок", "Он Сноска. Т. Конец сноски. ушел", build(own, d(own), square).text)
        assertEquals(emptyList<Offer>(), SkipRules.offer(d(own), 3))
        assertEquals("Он ушел", build(inside, d(inside), round).text)
        assertEquals("", build(line, d(line), SkipRule.Line("Сайт[1]")).text)
    }

    /** Скобки на все книги: какие, и сколько мест книги молчит. */
    @Test fun bracketsInAllBooks() {
        val d = doc("Он (тихо) ушел [1], (да).")
        val sp = ru.kost.ruvoice.reader.FakePrefs(); fun rules(set: Int) = PlayerPrefs(object : android.content.ContextWrapper(null) { override fun getSharedPreferences(name: String, mode: Int) = sp }).apply { skipBrackets = set }.brackets
        assertEquals(listOf(emptyList(), listOf(round), listOf(square), listOf(round, square)), (0..3).map(::rules))
        assertEquals(listOf(0, 2, 1, 3), (0..3).map { SkipRules.count(d, rules(it)) })
        assertEquals("то же правило есть и у книги", 2, SkipRules.count(d, listOf(round) + rules(1)))
    }

    @Test fun onePauseAround() {
        assertEquals("молчащий абзац", 0, PlayerRules.pauseAfter(ParaKind.TEXT, read = false, muted = true, beforeChapter = false))
        assertEquals("и заголовок", 0, PlayerRules.pauseAfter(ParaKind.TITLE, read = false, muted = true, beforeChapter = false))
        assertEquals(1, PlayerRules.pauseAfter(ParaKind.TEXT, read = true, muted = true, beforeChapter = false))
        for (k in ParaKind.values()) for (read in listOf(false, true)) for (ch in listOf(false, true))
            assertEquals("без правил прежние", PlayerRules.pauseFactor(k, ch).let { if (read || it > 1) it else 0 }, PlayerRules.pauseAfter(k, read, false, ch))
    }

    @Test fun storedAndMerged() {
        val rules = listOf(SkipRule.Line("Сайт \"книг\""), round, square)
        val e = BookEntry("u", "Т", "А", 5, 10, emptyList(), null, false, emptyList(), content = "c", length = 100, skips = rules)
        fun json() = JSONObject(BookStore.toJson(e).toString())
        assertEquals(rules, BookStore.fromJson(json()).skips)
        assertEquals("старая запись", emptyList<SkipRule>(), BookStore.fromJson(json().apply { remove("skips") }).skips)
        assertEquals("неизвестное - мимо", listOf(round), BookStore.fromJson(json().put("skips", JSONArray(listOf("{", "=", "= ", "(", "")))).skips)
        val there = BooksFile.parse(BooksFile.build(listOf(e.copy(skips = rules + SkipRule.Line("я".repeat(501)))), emptyMap<String, Any>(), emptyMap<String, Any>())).books.single()
        assertEquals("файл мест", rules, there.skips)
        val here = e.copy(skips = listOf(round, SkipRule.Line("Мое")))
        for (at in listOf(1L, 99L))
            assertEquals("с двух телефонов", listOf(round, SkipRule.Line("Мое"), rules[0], square), PlayerRules.merge(listOf(here), listOf(there.copy(openedAt = at)), 100).single().skips)
        fun opened(title: String) = PlayerRules.open(listOf(e), "u", "a.fb2", BookDoc(title, "А", "ru", listOf(Chapter("", listOf(Para(ParaKind.TEXT, "Кот уснул.", emptyList(), emptyList(), 0)))), emptyMap(), null), "", "x", 20).entry.skips
        assertEquals("новая версия файла", rules, opened("Т")); assertTrue("другая книга - без правил", opened("Другая").isEmpty())
    }

    /** "Числа и знаки" книги: запись, файл мест, встреча двух телефонов. В прежней записи знали только "ходы не читать". */
    @Test fun signsAreKept() {
        val signs = Signs(pair = Signs.SCORE, chess = Signs.CHESS_OFF)
        val e = BookEntry("u", "Т", "А", 5, 10, emptyList(), null, false, emptyList(), content = "c", length = 100, signs = signs)
        val o = BookStore.toJson(e)
        assertEquals(signs, BookStore.fromJson(o).signs); assertTrue("для прежних версий", o.getBoolean("noChess"))
        assertEquals("запись прежней версии", Signs(chess = Signs.CHESS_OFF), BookStore.fromJson(BookStore.toJson(e).apply { remove("signs") }).signs)
        assertEquals(Signs(), BookStore.fromJson(BookStore.toJson(e).apply { remove("signs"); remove("noChess") }).signs)
        assertEquals("незнакомый вариант - не выбирали", Signs(math = Signs.MATH_OFF), BookStore.fromJson(BookStore.toJson(e).put("signs", org.json.JSONArray(listOf(9, 3, -1)))).signs)
        BookStore.toJson(e.copy(signs = Signs())).let { assertFalse("signs" in it.keys().asSequence() || "noChess" in it.keys().asSequence()) }
        val there = BooksFile.parse(BooksFile.build(listOf(e), emptyMap<String, Any>(), emptyMap<String, Any>())).books.single()
        assertEquals(signs, there.signs)
        val here = e.copy(signs = Signs(pair = Signs.TIME))
        for (at in listOf(1L, 1000L)) assertEquals("свой выбор старше", Signs(pair = Signs.TIME, chess = Signs.CHESS_OFF), PlayerRules.merge(listOf(here), listOf(there.copy(openedAt = at)), 100).single().signs)
        assertEquals("общая папка настройку не меняет", here.signs, PlayerRules.merge(listOf(here), listOf(there), 100, PlayerRules.Auto(emptyMap(), null)).single().signs)
    }
}
