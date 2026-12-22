package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.TxtKind.*

/** Номера - грабли из docs/research/formats.md, раздел 4.5. */
class TxtBookTest {
    private fun paras(s: String, vararg words: String) = TxtBook.parse(s, isWord = { it in words })
    private fun texts(s: String, vararg words: String) = paras(s, *words).map { it.text }
    private fun kinds(s: String) = paras(s).map { it.kind to it.text }

    // ---------- проза для замеров: абзацы со знаками, именами и репликами ----------
    private val words = "дорога вела через лес и поле мимо старой мельницы где никто давно не жил а потом к реке Анна Петр Москва".split(' ')
    private fun novel(n: Int = 120, seed: Int = 7): List<String> {
        val r = java.util.Random(seed.toLong())
        fun phrase() = (0 until 4 + r.nextInt(14)).joinToString(" ") { words[r.nextInt(words.size)] }.replaceFirstChar { it.uppercase() } + ".!?."[r.nextInt(4)]
        return (0 until n).map { if (it % 4 == 1) "— " + phrase() else (0..r.nextInt(6)).joinToString(" ") { phrase() } }
    }
    private fun wrap(t: String, w: Int = 70, first: Int = 0): List<String> {
        val out = ArrayList<String>(); var cur = " ".repeat(first); var empty = true
        for (x in t.split(' ')) if (!empty && cur.length + 1 + x.length > w) { out += cur; cur = x } else { cur += (if (empty) "" else " ") + x; empty = false }
        return out + cur
    }
    private fun same(want: List<String>, s: String, atLeast: Double = 1.0) {
        val got = texts(s); val hit = want.count { it in got.toSet() }
        val miss = want.firstOrNull { it !in got } ?: ""
        assertTrue("$hit из ${want.size}: $miss\n=> ${got.filter { it.take(9) == miss.take(9) || it.takeLast(9) == miss.takeLast(9) }}", hit >= want.size * atLeast)
        assertEquals("слова на месте", want.joinToString(" "), got.joinToString(" "))
    }

    // ---------- что умел прежний разбор ----------

    @Test fun plainParagraphs() {
        assertEquals(listOf("Первый.", "Второй."), texts("Первый.\n\nВторой.\n")); assertEquals(listOf("А.", "Б.", "В."), texts("А.\r\n\r\nБ.\rВ."))
        assertEquals(emptyList<String>(), texts("")); assertEquals(emptyList<String>(), texts(" \n\n\t\n"))
        val double = "Слово слово.  ".repeat(400).trim(); assertEquals(listOf(double), texts(double))
    }

    @Test fun oldJoinRules() {
        val a = "Это длинный абзац текста, который кто то перенес жестко каждые семьдесят символов,\nпотому что так выгружает lib.ru, и продолжение идет со строчной буквы,\nпока не кончится предложением."
        assertEquals(listOf(a.replace("\n", " "), "Второй."), texts("$a\n\nВторой."))
        assertEquals(listOf("— Привет, сказал он, и долго смотрел в окно, потом ушел.", "— Пока.", "- Еще", "– И еще"), texts("— Привет, сказал он, и долго смотрел в окно, потом\nушел.\n— Пока.\n- Еще\n– И еще"))
        assertEquals(5, texts("Идет бычок,\nкачается,\nвздыхает на ходу,\nо, доска кончается,\nсейчас я упаду.").size)
        val l = "слово ".repeat(9).trim(); assertEquals(1, texts((List(32) { l } + listOf("-5 $l".take(54).trim(), "конец.")).joinToString("\n")).size)
    }

    // ---------- жесткие строки ----------

    @Test fun wrappedWithBlankLines() { for (w in listOf(40, 60, 72, 80, 120)) novel().let { n -> same(n, n.joinToString("\n\n") { wrap(it, w).joinToString("\n") }) } }
    @Test fun g45_wrappedWithIndents() { for (i in listOf(1, 3, 5)) novel().let { n -> same(n, n.joinToString("\n") { wrap(it, 72, i).joinToString("\n") }) } }
    /** Ни пустых строк, ни отступов: конец абзаца виден по короткой строке. */
    @Test fun wrappedNoMarks() = novel(300).let { n -> same(n, n.joinToString("\n") { wrap(it).joinToString("\n") }, 0.75) }
    @Test fun blankAfterEveryLine() = novel().let { n -> same(n, n.joinToString("\n\n\n") { wrap(it).joinToString("\n\n") }) }

    @Test fun justifiedLines() {
        val n = novel().filter { it.length > 100 }
        same(n, n.joinToString("\n\n") { p -> wrap(p).let { ls -> ls.mapIndexed { i, s -> if (i == ls.size - 1) s else { var t = s; var at = 0; while (t.length < 70) { at = t.indexOf(' ', at + 1); if (at < 0) at = t.indexOf(' '); t = t.substring(0, at) + " " + t.substring(at); at++; while (t[at] == ' ') at++ }; t } } }.joinToString("\n") })
    }

    @Test fun wholeTextShifted() = novel().let { n -> same(n, n.joinToString("\n") { wrap(it, 72, 4).joinToString("\n") { l -> "     $l" } }) }

    @Test fun verseInsideWrappedProse() {
        val verse = "Белеет парус одинокой\nВ тумане моря голубом!\nЧто ищет он в стране далекой?\nЧто кинул он в краю родном?\n\nИграют волны, ветер свищет,\nИ мачта гнется и скрыпит,\nУвы! он счастия не ищет\nИ не от счастия бежит!"
        val n = novel(60); val s = n.take(30).joinToString("\n\n") { wrap(it).joinToString("\n") } + "\n\n$verse\n\n" + n.drop(30).joinToString("\n\n") { wrap(it).joinToString("\n") }
        val p = paras(s); assertEquals(verse.split("\n").filter { it.isNotEmpty() }, p.filter { it.kind == POEM }.map { it.text }); assertEquals(n + "", (p.filter { it.kind != POEM }.map { it.text } + ""))
        assertEquals("и без прозы вокруг", 8, paras(verse).count { it.kind == POEM })
        assertTrue("список и оглавление - не стихи", paras("Белый волк\nСерый кот\nПетр Иванов\nАнна\nМоре").none { it.kind == POEM })
    }

    // ---------- переносы ----------

    @Test fun g43_hyphens() {
        fun one(s: String, vararg w: String) = texts(s, *w).joinToString("|")
        assertEquals("ему около шестидесяти лет", one("ему около шести-\nдесяти лет", "шестидесяти"))
        assertEquals("слово есть в самой книге", "Прочел повести. Начало другой повести было", one("Прочел повести. Начало другой по-\nвести было"))
        assertEquals("слова нигде нет: дефис остается, пробела нет", "около шести-десяти", one("около шести-\nдесяти"))
        for (x in listOf("кто-то", "из-за", "по-русски", "кое-как", "все-таки", "во-первых", "какой-либо")) assertEquals("это $x там", one("это ${x.replace("-", "-\n")} там"))
        for (x in listOf("кто-то", "из-за", "что-нибудь")) assertEquals("даже если слитное слово где то нашлось", "это $x там", one("это ${x.replace("-", "-\n")} там", x.replace("-", "")))
        val city = "Он поехал в далекий и шумный город с красивым названием Нью-\nЙорк и остался."; assertTrue(city.replace("\n", "") in texts(novel(30).joinToString("\n\n") { wrap(it).joinToString("\n") } + "\n\n" + city))
        assertEquals("с дефисом тоже встречается: не трогаем", "где-нибудь он. И где-нибудь еще", one("где-нибудь он. И где-\nнибудь еще", "гденибудь"))
        assertEquals("одно случайное \"бы-ло\" не перевешивает", "Там было. Тут было. Вот бы-ло и опять было так", one("Там было. Тут было. Вот бы-ло и опять бы-\nло так"))
        assertEquals("двух- и трехэтажный дом", one("двух-\nи трехэтажный дом", "двухи")); assertEquals("в 1941-1945 годах", one("в 1941-\n1945 годах"))
        assertEquals("они устроили праздник", one("они устро-\nили праздник", "устроили")); assertEquals("двух- или трехэтажный", one("двух-\nили трехэтажный"))
        assertEquals("ПРОДОЛЖЕНИЕ СЛЕДУЕТ", one("ПРОДОЛ-\nЖЕНИЕ СЛЕДУЕТ", "продолжение")); assertEquals("северо-западный ветер", one("северо-за-\nпадный ветер", "западный"))
    }

    @Test fun g44_dashIsNotHyphen() = assertEquals(listOf("Наша непростая и порой довольно долгая жизнь - это дорога."), texts("Наша непростая и порой довольно долгая жизнь -\nэто дорога.", "жизньэто"))

    @Test fun hyphenatedNovel() {
        val r = java.util.Random(3); val n = novel(200)
        fun hy(t: String): String {
            val out = StringBuilder(); var len = 0
            for (x in t.split(' ')) { if (len in 1..55 && len + x.length + 1 > 60 && x.length >= 6 && x.all { it.isLetter() } && r.nextBoolean()) { out.append(' ').append(x, 0, 3).append("-\n").append(x, 3, x.length); len = x.length - 3 } else if (len + x.length + 1 > 60) { out.append('\n').append(x); len = x.length } else { if (len > 0) { out.append(' '); len++ }; out.append(x); len += x.length } }
            return out.toString()
        }
        same(n, n.joinToString("\n\n", transform = ::hy))
    }

    @Test fun g49_softHyphens() {
        assertEquals(listOf("перенос слова и еще"), texts("пе\u00ADре\u00ADнос сло\u00AD\nва и\u200B еще\uFEFF")); assertEquals(listOf("перенос не знак"), texts("пере¬нос не знак")); assertEquals(listOf("цена ¬ 5"), texts("цена ¬ 5"))
        assertEquals("управляющие знаки", listOf("один", "два"), texts("од\u0001ин\u0000два"))
    }

    @Test fun brokenWordsInsideParagraph() {
        val ps = listOf("Начало по- вести и двух- и трехэтажный.", "Все повести прочитаны, кто- то ушел.")
        val cuts = Hyphens.inside(ps) { false }
        assertEquals(mapOf(0 to listOf(9..10)), cuts); assertEquals("Начало повести", ps[0].removeRange(cuts[0]!![0]).take(14))
    }

    // ---------- номера страниц и колонтитулы ----------

    private fun paged(n: List<String>, per: Int, mark: (Int) -> List<String>): String {
        val ls = n.flatMap { p -> wrap(p, 64, 3) }; return ls.chunked(per).mapIndexed { i, page -> (page + mark(i + 1)).joinToString("\n") }.joinToString("\n")
    }

    @Test fun g47_pageNumbers() {
        val n = novel(400)
        for (f in listOf<(Int) -> List<String>>({ listOf("$it") }, { listOf("", "- $it -", "") }, { listOf("[$it]") }, { listOf("", "\u000C") }, { listOf("ЛЕВ ТОЛСТОЙ", "$it", "") }, { listOf(if (it % 2 == 0) "$it   Лев Толстой" else "Война и мир   $it") }))
            same(n, paged(n, 30, f), 0.95)
    }

    /** Вторая половина "ска-зал:" повторяется через всю книгу и стоит после оборванной строки, но это не колонтитул. */
    @Test fun repeatedTailsOfBrokenWordsStay() {
        val told = List(30) { "Старый мельник ${words[it % words.size]} ${words[it * 7 % 19]} долго молчал у окна, потом повернулся и" }
        val s = novel(120).chunked(4).withIndex().joinToString("\n") { (i, c) -> c.joinToString("\n") { wrap(it, 66, 3).joinToString("\n") } + "\n   ${told[i]} ска-\nзал:" }
        assertEquals(told.map { "$it сказал:" }, texts(s, "сказал").filter { it.startsWith("Старый мельник") })
    }

    @Test fun numbersThatStay() {
        val n = novel(60)
        val chapters = n.chunked(6).mapIndexed { i, c -> "${i + 1}\n\n" + c.joinToString("\n\n") { wrap(it).joinToString("\n") } }.joinToString("\n\n")
        assertEquals("номера глав стоят после точки", (1..10).map { "$it" }, texts(chapters).filter { it.all(Char::isDigit) })
        val refrain = n.flatMapIndexed { i, p -> if (i % 5 == 0) listOf(p, "Тишина.") else listOf(p) }; assertEquals(refrain, texts(refrain.joinToString("\n")))
        assertEquals(listOf("Список", "1", "2", "3", "4", "5", "6"), texts("Список\n1\n2\n3\n4\n5\n6"))
    }

    /** Повторы в справочных текстах без нарезки: до короткой строки фраза не закончена, после нее строчная, но это не колонтитул. */
    @Test fun repeatedLinesOfTablesStay() {
        val s = novel(200).chunked(10).flatMapIndexed { i, c -> c + listOf("Танк Т-${i + 1}", "Технические характеристики", "масса — 25 т;", "высота — 4 м;", "ширина — ${i + 2} м;") }
        assertEquals(s, texts(s.joinToString("\n")))
    }

    @Test fun dialogueWithIndents() {
        val n = novel(300).map { if (it.length > 200) it else "— $it" }; same(n, n.joinToString("\n") { wrap(it, 72, 3).joinToString("\n") })
    }

    @Test fun runningHeaderKeepsTheTitleItself() {
        val n = novel(300); val s = "ВОЙНА И МИР\n\n" + paged(n, 30) { listOf("ВОЙНА И МИР", "$it") }
        assertEquals(1, texts(s).count { it == "ВОЙНА И МИР" }); assertEquals("ВОЙНА И МИР", texts(s)[0])
    }

    // ---------- разрядка, сцены, главы ----------

    @Test fun g48_letterSpacing() {
        fun one(s: String) = texts(s).single()
        assertEquals("это пример тут", one("это п р и м е р тут")); assertEquals("это пример в тексте", texts("это п р и м е р в тексте", "пример").single()); assertEquals("ГЛАВА ПЕРВАЯ", one("Г Л А В А  П Е Р В А Я")); assertEquals("ГЛАВА ПЕРВАЯ", one("Г Л А В А П Е Р В А Я")); assertEquals("СОВА", one("С О В А")); assertEquals("Конец, и все", one("К о н е ц, и все"))
        assertEquals("слова в один пробел делит сама книга", listOf("Вышли на море рано.", "На море. Вторник."), texts("Вышли на море рано.\nН а м о р е. Вторник."))
        assertEquals("Резолюция доктора Мачека", texts("Р е з о л ю ц и я д о к т о р а М а ч е к а", "резолюция", "доктора").single()); assertEquals("Улава. Пятница", texts("У л а в а. Пятница", "лава").single())
        assertEquals("целое слово важнее", "это пример при мер", texts("это п р и м е р при мер", "пример").single())
        assertEquals("длинный ряд без знакомых слов", "О ч е н ь д л и н н а я с т р о к а", one("О ч е н ь д л и н н а я с т р о к а"))
        for (s in listOf("а я и в лесу", "буквы А Б В Г Д", "А. С. П. И.", "x x x x", "и о в а")) assertEquals(s, one(s))
    }

    @Test fun scenes() {
        for (s in listOf("* * *", "***", "———", "-----", "=======", "_________", "~~~~~", "• • •", "*", "+----+----+", "###")) assertEquals(s, listOf(TEXT to "А.", SCENE to "", TEXT to "Б."), kinds("А.\n\n$s\n\nБ."))
        assertEquals("подряд - одна", listOf(TEXT to "А.", SCENE to "", TEXT to "Б."), kinds("А.\n***\n\n* * *\nБ."))
        for (s in listOf("—", "...", "-", "!!!", "#", "= 5")) assertEquals(s, listOf("А.", s, "Б."), texts("А.\n$s\nБ."))
        assertTrue("пустые строки между абзацами сценой не бывают", paras(novel().joinToString("\n\n\n")).none { it.kind == SCENE })
    }

    @Test fun chapters() {
        val k = kinds("Предисловие издателя.\n\nПролог\n\nБыло.\n\nЧасть первая\n\nГлава 1. Начало\nТекст.\nГлава помогла ему.\nXIV\nРимская.\nГЛАВА 2\nЕще.\nЭпилог.\nВсе.\nChapter 3\nEnd.\nХС\nКириллицей.")
        assertEquals(listOf("Пролог", "Часть первая", "Глава 1. Начало", "XIV", "ГЛАВА 2", "Эпилог.", "Chapter 3", "ХС"), k.filter { it.first == TITLE }.map { it.second })
        assertTrue("одна строка - не главы", kinds("Глава 1\n\nТекст.\n\nГлава 2 солдат ушла в лес.").none { it.first == TITLE })
        assertEquals(listOf("Глава 1", "Глава 2"), kinds("Глава 1\nА.\nГлава 2\nБ.\nГлава 3 — самая скучная в романе.\nВ.\nСС\nГ.").filter { it.first == TITLE }.map { it.second })
        val z = kinds("Г Л А В А  1\nА.\nГ Л А В А  2\nБ."); assertEquals(listOf("ГЛАВА 1", "ГЛАВА 2"), z.filter { it.first == TITLE }.map { it.second })
    }

    @Test fun contentsIsNotChapters() {
        fun heads(s: String) = paras(s).withIndex().filter { it.value.kind == TITLE }.map { it.index to it.value.text }
        assertEquals(listOf(4 to "Глава 1", 6 to "Глава 2", 8 to "Глава 3"), heads("Содержание\nГлава 1\nГлава 2\nГлава 3\n\nГлава 1\nОдин.\nГлава 2\nДва.\nГлава 3\nТри."))
        assertEquals(listOf(5, 6, 8, 10), heads("Часть первая\nГлава 1\nГлава 2\nЧасть вторая\nПредисловие.\nЧасть первая\nГлава 1\nА.\nГлава 2\nБ.\nЧасть вторая\nВ.").map { it.first })
        assertEquals("с названиями между", listOf(6, 9, 12), heads("Глава 1\nНачало\nГлава 2\nДело\nГлава 3\nКонец\nГлава 1\nНачало\nА.\nГлава 2\nДело\nБ.\nГлава 3\nКонец\nВ.").map { it.first })
    }

    // ---------- markdown ----------

    @Test fun markdown() {
        val s = "---\ntitle: x\n---\n# Книга\n\nПервая *строка* абзаца\nи **вторая**, `код`, [ссылка](http://a.b/c_d_e) и snake_case.\n\n## Глава\\*\n\n- пункт\n- еще\n1. раз\n\n> цитата\n> дальше\n\n***\n\n![карта](a.png)\n\nЗаголовок\n=====\nТекст 2 * 3 * 4.\n\n|а|б|\n|---|:-:|\n|1|2|\n\n```\nкод 1\n  код 2\n```"
        val p = TxtBook.parse(s, markdown = true)
        assertEquals(listOf(Triple(TITLE, "Книга", 0), Triple(TEXT, "Первая строка абзаца и вторая, код, ссылка и snake_case.", 0), Triple(TITLE, "Глава*", 1), Triple(TEXT, "пункт", 0), Triple(TEXT, "еще", 0), Triple(TEXT, "1. раз", 0),
            Triple(TEXT, "цитата дальше", 0), Triple(SCENE, "", 0), Triple(TEXT, "карта", 0), Triple(TITLE, "Заголовок", 0), Triple(TEXT, "Текст 2 * 3 * 4.", 0), Triple(TEXT, "а, б", 0), Triple(TEXT, "1, 2", 0), Triple(TEXT, "код 1", 0), Triple(TEXT, "код 2", 0)), p.map { Triple(it.kind, it.text, it.level) })
    }

    // ---------- скорость ----------

    /** Квадратичный проход на таких файлах заметен сразу. Порог щедрый: машина бывает занята. */
    @Test(timeout = 60000) fun linearOnUglyInput() {
        val n = 200_000
        for (s in listOf("1\n".repeat(n), "a-\n".repeat(n), "* ".repeat(n), "Глава 1\n".repeat(n), "а б ".repeat(n), "\n".repeat(n * 5), "ЛЕВ ТОЛСТОЙ\n".repeat(n), "слово ".repeat(n * 2), "по- ".repeat(n))) { TxtBook.parse(s); TxtBook.parse(s, markdown = true) }
    }
}
