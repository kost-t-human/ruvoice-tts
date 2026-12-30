package ru.kost.ruvoice.library

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.book.BookHead.Head
import java.util.Locale

class LibraryIndexTest {
    private val auth = "com.android.externalstorage.documents"
    private fun tree(id: String) = "content://$auth/tree/${id.replace(":", "%3A").replace("/", "%2F")}"
    private fun folder(id: String) = LibFolder(tree(id), id, id.substringAfterLast('/').substringAfterLast(':'))
    private val books = folder("primary:Books")
    private fun book(dir: String, name: String, title: String = "", author: String = "", size: Long = 10, time: Long = 1, f: LibFolder = books, read: Boolean = title != "") =
        LibBook(f.tree, listOf(f.id, dir, name).filter { it != "" }.joinToString("/").replace(":/", ":"), dir, name, size, time, title, author, read)
    private fun names(rows: List<LibRow>) = rows.map { (if (it.folder != null) "/" else "") + it.title }
    private val none = { _: LibBook -> LibSeen() }
    private fun by(sort: LibSort, back: Boolean = false) = LibOrder(sort, back)

    @Test fun mergeKeepsTitlesDropsGone() {
        val was = LibIndex(listOf(books), listOf(book("", "a.fb2", "Альфа"), book("", "b.fb2", "Бета"), book("", "c.fb2", "Гамма")))
        val now = was.merge(books.tree, LibFound(listOf(book("", "a.fb2"), book("", "b.fb2", time = 2), book("sub", "d.fb2"))))
        assertEquals(listOf("Альфа" to true, "" to false, "" to false), now.books.map { it.title to it.read })
        assertEquals(listOf("a.fb2", "b.fb2", "d.fb2"), now.books.map { it.name })
    }

    /** Карту вынули или не прочлась подпапка: индекс не пустеет. */
    @Test fun unreachableStays() {
        val other = folder("1A2B-3C4D:")
        val was = LibIndex(listOf(books, other), listOf(book("", "a.fb2", "Альфа"), book("x/y", "b.fb2", "Бета"), book("xy", "e.fb2"), book("", "c.fb2", f = other)))
        val lost = was.merge(other.tree, LibFound(emptyList(), lost = true))
        assertEquals(was.books, lost.books); assertEquals(listOf(false, true), lost.folders.map { it.lost })
        val part = lost.merge(books.tree, LibFound(listOf(book("", "a.fb2")), failed = listOf("x")))
        assertEquals(setOf("a.fb2", "b.fb2", "c.fb2"), part.books.mapTo(HashSet()) { it.name })
        assertFalse("карта вернулась", part.merge(other.tree, LibFound(emptyList())).folders.any { it.lost })
    }

    @Test fun nestedFolderNotTwice() {
        val i = LibIndex(listOf(books), listOf(book("Лем", "a.fb2", "Солярис")))
        assertEquals(books, i.holder(tree("primary:Books/Лем"), "primary:Books/Лем")); assertEquals(books, i.holder(books.tree, books.id))
        assertNull(i.holder(tree("primary:Books2"), "primary:Books2")); assertNull(i.holder(tree("primary:"), "primary:"))
        assertNull("другой провайдер", i.holder("content://other/tree/x", "primary:Books/Лем"))
        val root = folder("primary:"); val up = i.add(root)
        assertEquals(listOf(root), up.folders)
        assertEquals("Books/Лем" to root.tree, up.books.single().let { it.dir to it.tree })
        // обход новой папки узнает книгу и заново не читает
        assertEquals("Солярис", up.merge(root.tree, LibFound(listOf(book("Books/Лем", "a.fb2", f = root)))).books.single().title)
        assertTrue(LibRules.inside("1A-2B:Книги", "1A-2B:"))
    }

    @Test fun foldersThenBooksByName() {
        val i = LibIndex(listOf(books), listOf(book("", "2.fb2", "Том 10"), book("", "1.fb2", "Том 2"), book("", "Ёж.txt"), book("", "жук.txt"), book("Глава 10", "a.txt"), book("Глава 2/x", "a.txt"), book("Глава 2", "b.txt")))
        val rows = i.rows(i.top, none)
        assertEquals(listOf("/Глава 2", "/Глава 10", "Ёж", "жук", "Том 2", "Том 10"), names(rows))
        assertEquals(2, rows[0].count)
        assertEquals(listOf("/x", "b"), names(i.rows(rows[0].folder!!, none)))
        val x = LibPlace(books.tree, "Глава 2/x")
        assertEquals(LibPlace(books.tree, "Глава 2"), i.up(x)); assertNull(i.up(i.top))
        assertEquals("x", i.name(x)); assertEquals("Books", i.name(i.top))
        assertEquals(LibPlace(books.tree, "Глава 2"), LibIndex(i.folders, i.books.filter { it.dir != x.dir }).settle(x))
        assertEquals("папку убрали из библиотеки", LibPlace(""), i.remove(books.tree).settle(x))
    }

    @Test fun severalFoldersAreListed() {
        val b = folder("primary:Аудио").copy(lost = true); val i = LibIndex(listOf(books, b), listOf(book("", "a.fb2"), book("s", "b.fb2")))
        assertEquals(LibPlace(""), i.top); assertEquals(i.top, i.up(LibPlace(b.tree)))
        assertEquals(listOf(Triple("Books", 2, false), Triple("Аудио", 0, true)), i.rows(i.top, none).map { Triple(it.title, it.count, it.lost) })
    }

    @Test fun searchByTitleAuthorFile() {
        val i = LibIndex(listOf(books), listOf(book("Лем", "sol.fb2", "Солярис", "Станислав Лем"), book("", "Ёлка у Ивановых.txt"), book("", "x.fb2", "Непобедимый", "Лем")))
        assertEquals(listOf("Непобедимый", "Солярис"), names(i.search("лем", none)))
        assertEquals(listOf("Солярис"), names(i.search("  ЛЕМ   сол ", none))); assertEquals("Books/Лем", i.search("sol.fb2", none).single().where)
        assertEquals(listOf("Ёлка у Ивановых"), names(i.search("елка", none)))
        assertTrue(i.search(" ", none).isEmpty())
    }

    /** Слово из описания находит книгу наравне с названием; о том, что ее нашло описание, сказано в строке. */
    @Test fun searchByAbout() {
        val a = book("", "a.fb2", "Солярис", "Станислав Лем"); val b = book("", "b.fb2", "Мост"); val i = LibIndex(listOf(books), listOf(a, b))
        val asked = ArrayList<String>(); val texts = mapOf(a.file to "планета и океан", b.file to "океан, елка")
        fun find(q: String) = i.search(q, none, about = { w -> asked += w; texts.filter { w in it.value }.keys }).associate { it.title to it.byAbout }
        assertEquals("слово в названии, слово в описании", mapOf("Солярис" to true), find("солярис Океан"))
        assertEquals(mapOf("Солярис" to true, "Мост" to true), find("океан")); assertEquals(mapOf("Мост" to true), find("ёлка"))
        assertEquals("хватило названия", mapOf("Мост" to false), find("мост")); asked.clear()
        find("и"); assertEquals("короткое слово есть в каждом описании", emptyList<String>(), asked)
        assertEquals(listOf("Солярис"), i.within(i.top, "планета") { w -> texts.filter { w in it.value }.keys }.map { it.title })
    }

    @Test fun sameTitlesTellFile() {
        val i = LibIndex(listOf(books), listOf(book("", "b.epub", "Туман", "Петров"), book("", "a.fb2", "Туман", "Петров"), book("", "c.fb2", "Мост")))
        val s = LibState(LibStage.STARTED, 7)
        assertEquals(listOf("" to s, "a.fb2" to s, "b.epub" to s), i.rows(i.top, { LibSeen(s) }).map { it.where to it.state })
    }

    /** Название дочиталось, файл появился: строки под пальцем местами не меняются. */
    @Test fun rowsStayCalm() {
        fun calm(shown: String, want: String) = LibRules.calm(shown.map { "$it" }, want.map { "$it" }) { it }.joinToString("")
        assertEquals("abc", calm("", "abc")); assertEquals("abc", calm("abc", "cab"))
        assertEquals("xabyc", calm("abc", "xbyca")); assertEquals("acz", calm("abc", "acz")); assertEquals("", calm("abc", ""))
    }

    @Test fun fileRoundTrip() {
        val i = LibIndex(listOf(books, folder("primary:B").copy(lost = true)), listOf(book("", "a\tb\\n.fb2", "Две\nстроки", "Я"), book("x", "нет.txt", size = -1, read = true), inSeries("Том", 2.5).copy(added = 77), inSeries("Без номера", null), book("x", "c.txt")))
        val back = LibIndex.parse(i.text().lineSequence())!!
        assertEquals(i.folders, back.folders); assertEquals(i.books, back.books)
        assertNull(LibIndex.parse(sequenceOf("{}"))); assertNull(LibIndex.parse(emptySequence()))
        assertEquals("битая строка", 4, LibIndex.parse((i.text().replace("\tc.txt\t", "\t")).lineSequence())!!.books.size)
        assertEquals("битый номер, книга цела", null to 5, LibIndex.parse(i.text().replace("\t2.5\t", "\tдва\t").lineSequence())!!.books.run { single { it.added == 77L }.number to size })
        assertTrue("читали другим способом", LibIndex.parse(i.text().replaceFirst("\t${LibIndex.HEADS}\n", "\t-\n").lineSequence())!!.books.none { it.read })
    }

    @Test fun titledMarksRead() {
        val i = LibIndex(listOf(books), listOf(book("", "a.fb2"), book("", "b.txt"), book("", "c.txt")))
        val t = i.titled(mapOf(i.books[0].file to Head(" Альфа ", "Петров", "Дронго", 2.5), i.books[1].file to null))
        assertEquals(listOf("Альфа" to true, "b" to true, "c" to false), t.books.map { it.label to it.read })
        assertEquals(listOf("Дронго" to 2.5, "" to null, "" to null), t.books.map { it.series to it.number })
        val next = t.merge(books.tree, LibFound(listOf(book("", "a.fb2"), book("", "b.txt", time = 2))))
        assertEquals("файл прежний - серия прежняя", listOf("Дронго" to 2.5, "" to null), next.books.map { it.series to it.number })
    }

    private fun inSeries(name: String, number: Double?) = book("", "$name.fb2", name).copy(series = "Дронго", number = number)

    /** По номеру как по числу; повторы по названию, книги без номера последние. */
    @Test fun seriesOrder() {
        val all = listOf(inSeries("Ж", null), inSeries("Десятая", 10.0), inSeries("Два с половиной", 2.5), inSeries("Вторая", 2.0), inSeries("Б", 1.0), inSeries("А", 1.0), inSeries("Половина", 0.5), inSeries("Нулевая", 0.0), inSeries("Е", null))
        assertEquals(listOf("Нулевая", "Половина", "А", "Б", "Вторая", "Два с половиной", "Десятая", "Е", "Ж"), LibRules.inSeries(all).map { it.title })
    }

    /** По сериям: стопка от двух книг, остальные книги за стопками сами по себе. */
    @Test fun bySeries() {
        val fate = { n: Double -> inSeries("Судьба $n", n).copy(series = "Fate/Zero") }
        val i = LibIndex(listOf(books), listOf(inSeries("Вторая", 2.0), inSeries("Первая", 1.0).copy(series = " ДРОНГО"), inSeries("Одна", 1.0).copy(series = "Тайный город"), book("", "x.fb2", "Без серии"), fate(1.0), fate(2.0)))
        val top = LibPlace("", by = LibBy.SERIES); val rows = i.rows(top, read = none)
        assertEquals(listOf("/Fate/Zero", "/Дронго", "Без серии", "Одна"), names(rows)); assertEquals(listOf(2, 2), rows.mapNotNull { r -> r.count.takeIf { r.folder != null } })
        val inside = rows[1].folder!!
        assertEquals(listOf("Первая", "Вторая"), names(i.rows(inside, none, by(LibSort.ADDED)))); assertEquals(listOf("Вторая", "Первая"), names(i.rows(inside, none, by(LibSort.NAME, back = true)))); assertEquals("Дронго", i.name(inside)); assertEquals("Fate/Zero", i.name(rows[0].folder!!))
        assertEquals(top, i.up(inside)); assertEquals("черта в имени - не папка", top, i.up(rows[0].folder!!)); assertNull(i.up(top))
        assertEquals(inside, i.settle(inside)); assertEquals("книг серии не осталось", top, LibIndex(i.folders, i.books.takeLast(2)).settle(inside)); assertEquals(top, LibIndex(i.folders).settle(top))
        // отбор оставил от серии одну книгу: стопки нет, счет верный
        assertEquals(listOf("/Fate/Zero", "Вторая"), names(LibIndex(i.folders, i.books.filter { it.title == "Вторая" || it.series == "Fate/Zero" }).rows(top, read = none)))
    }

    /** По авторам: по фамилии, автор и с одной книгой; книги без автора последние. */
    @Test fun byAuthors() {
        val i = LibIndex(listOf(books), listOf(book("", "1.fb2", "Солярис", "Станислав Лем"), book("", "2.fb2", "Мост", "Анна Белова"), book("", "3.fb2", "Непобедимый", "Станислав  Лем"), book("", "4.epub", "Туман", "Горин, Яков"), book("", "5.txt", "Записки")))
        val rows = i.rows(LibPlace("", by = LibBy.AUTHORS), read = none)
        assertEquals(listOf("/Анна Белова", "/Горин, Яков", "/Станислав Лем", "Записки"), names(rows))
        assertEquals(listOf("Непобедимый", "Солярис"), names(i.rows(rows[2].folder!!, read = none)))
    }

    /** Порядок книг; папки и стопки по названиям, для недавно добавленных и открытых выше та, где такая книга новее. */
    @Test fun sorting() {
        val i = LibIndex(listOf(books), listOf(book("", "1.fb2", "Б", "Яна Белова").copy(added = 5), book("", "2.fb2", "А", "Анна Горина").copy(added = 9), book("", "3.fb2", "В").copy(added = 5), book("п1", "4.fb2", "Г").copy(added = 1), book("п2", "5.fb2", "Д").copy(added = 7)))
        assertEquals(listOf("/п1", "/п2", "А", "Б", "В"), names(i.rows(i.top, none))); assertEquals("без автора последние", listOf("/п1", "/п2", "Б", "А", "В"), names(i.rows(i.top, none, by(LibSort.AUTHOR))))
        assertEquals(listOf("/п2", "/п1", "А", "Б", "В"), names(i.rows(i.top, none, by(LibSort.ADDED)))); assertEquals(listOf("А", "Д", "Б", "В", "Г"), names(i.search("fb2", none, by(LibSort.ADDED))))
        assertEquals("и папки", listOf("/п2", "/п1", "В", "Б", "А"), names(i.rows(i.top, none, by(LibSort.NAME, back = true))))
        assertEquals("папка с недавно открытой книгой выше", listOf("/п2", "/п1", "В", "А", "Б"), names(i.rows(i.top, { LibSeen(opened = mapOf("Д" to 3L, "В" to 9L)[it.title] ?: 0) }, by(LibSort.OPENED))))
    }

    /** Все книги одним списком; по папкам - с путем, внутри папки по названию. */
    @Test fun flatList() {
        val i = LibIndex(listOf(books), listOf(book("п10", "1.fb2", "А"), book("п2", "2.fb2", "Я"), book("", "3.fb2", "Б"), book("п2", "4.fb2", "В"))); val p = LibPlace("", by = LibBy.BOOKS)
        assertEquals(listOf("А", "Б", "В", "Я"), names(i.rows(p, none))); assertTrue(i.rows(p, none).all { it.where.isEmpty() }); assertNull(i.up(p)); assertEquals(p, i.settle(p)); assertEquals(4, i.within(p, "").size)
        i.rows(p, none, by(LibSort.FOLDER)).let { r -> assertEquals(listOf("Б", "В", "Я", "А"), names(r)); assertTrue(r.last().where, r.last().where.endsWith("/п10")) }
        assertEquals("папки обратно, книги в них - нет", listOf("А", "В", "Я", "Б"), names(i.rows(p, none, by(LibSort.FOLDER, back = true)))); assertEquals(listOf("Б", "В", "Я", "А"), names(i.search("fb2", none, by(LibSort.FOLDER))))
        assertEquals("в папках - как по названию", names(i.rows(i.top, none)), names(i.rows(i.top, none, by(LibSort.FOLDER))))
    }

    @Test fun aboutExcerpt() {
        fun marked(p: String, mid: Boolean, q: String) = LibRules.excerpt(p, mid, LibRules.words(q)).let { (s, m) -> s to m.map { s.substring(it) } }
        assertEquals("Ёлка и ёлки у елки" to listOf("Ёлк", "ёлк", "елк"), marked("Ёлка и ёлки у елки", false, "елк")); assertEquals("начато с целого слова", "…большой дом" to listOf("дом"), marked("ень большой дом", true, "Дом на"))
        assertEquals("Дом" to emptyList<String>(), marked("Дом", false, "")); assertEquals("Раз два три", LibRules.line(" Раз\n\n два \tтри "))
    }

    /** Чего о книге не знаем, то в конце, и в обратном порядке тоже; сами неизвестные - по названию. */
    @Test fun unknownIsLast() {
        val all = listOf(book("", "1.fb2", "Б", "Яна Белова", size = 9).copy(series = "Дронго", number = 10.0, added = 5), book("", "2.fb2", "А", size = 7), book("", "3.fb2", "В", "Анна Горина", size = 8).copy(series = "дронго", number = 2.0, added = 9),
            book("", "4.fb2", "Г", size = -1), book("", "5.fb2", "Д", "Анна Горина").copy(series = "Дронго"))
        val seen = mapOf("Б" to LibSeen(opened = 1, length = 100, part = 0.5, rest = 50.0), "В" to LibSeen(opened = 2, length = 900, part = 0.1, rest = 810.0), "А" to LibSeen(LibState(LibStage.FINISHED), part = 1.0))
        fun order(s: LibSort, back: Boolean = false) = LibRules.sorted(all, by(s, back)) { seen[it.title] ?: LibSeen() }.joinToString("") { it.title }
        for ((s, want) in listOf(LibSort.NAME to ("АБВГД" to "ДГВБА"), LibSort.AUTHOR to ("БВДАГ" to "ВДБАГ"), LibSort.ADDED to ("ВБАГД" to "БВАГД"), LibSort.OPENED to ("ВБАГД" to "БВАГД"),
            LibSort.SERIES to ("ВБДАГ" to "БВДАГ"), LibSort.READ to ("АБВГД" to "ВБАГД"), LibSort.LEFT to ("БВАГД" to "ВБАГД"),
            LibSort.SIZE to ("ВБДАГ" to "БВАДГ"), LibSort.FOLDER to ("АБВГД" to "ДГВБА"))) {
            assertEquals("$s", want.first, order(s)); assertEquals("$s обратно", want.second, order(s, back = true))
        }
        for (s in LibSort.entries) { assertEquals("список из одной", listOf(all[3]), LibRules.sorted(all.subList(3, 4), by(s), none)); assertTrue(LibRules.sorted(emptyList(), by(s, true), none).isEmpty()) }
    }

    /** Стадия и формат вместе; у папок и стопок счет по подходящим, пустых нет; числа в меню - сколько книг покажет выбор. */
    @Test fun filtering() {
        val i = LibIndex(listOf(books), listOf(book("Лем", "1.fb2", "Солярис", "Лем"), book("Лем", "2.EPUB", "Эдем", "Лем"), book("Лем", "3.fb2.zip", "Фиаско", "Лем"), book("Верн", "4.fb2", "Остров", "Верн"), book("", "5.txt"), book("", "Том 1. Начало")))
        val seen = mapOf("Солярис" to LibSeen(LibState(LibStage.STARTED), marks = true), "Эдем" to LibSeen(LibState(LibStage.STARTED), edits = true), "Остров" to LibSeen(LibState(LibStage.FINISHED), marks = true))
        val read = { b: LibBook -> seen[b.title] ?: LibSeen() }
        fun rows(f: LibFilter, p: LibPlace = i.top) = i.only(f, read).rows(p, read).map { (if (it.folder != null) "/" else "") + it.title + if (it.folder != null) it.count else "" }
        assertEquals(listOf("/Верн1", "/Лем3", "5", "Том 1. Начало"), rows(LibFilter()))
        assertEquals(listOf("/Лем2"), rows(LibFilter(LibShow.STARTED))); assertEquals(listOf("/Лем1"), rows(LibFilter(LibShow.STARTED, "EPUB"))); assertEquals(listOf("/Верн1", "/Лем1"), rows(LibFilter(LibShow.MARKS)))
        assertEquals(listOf("/Лем1"), rows(LibFilter(LibShow.EDITS), LibPlace("", by = LibBy.AUTHORS))); assertTrue(rows(LibFilter(LibShow.FINISHED, "TXT")).isEmpty())
        assertEquals("имя без расширения ни к какому формату не относится", listOf("/Верн1", "/Лем2"), rows(LibFilter(format = "FB2")))
        fun counts(f: LibFilter, p: LibPlace = i.top, q: String = "") = LibRules.counts(i.within(p, q), f, read)
        counts(LibFilter()).run { assertEquals(listOf(6, 3, 2, 1, 2, 1), (listOf(null) + LibShow.entries).map { shows[it] }); assertEquals(listOf("" to 6, "EPUB" to 1, "FB2" to 3, "TXT" to 1), formats.toList()) }
        counts(LibFilter(LibShow.STARTED, "FB2")).run { assertEquals(listOf(3, 1, 1, 1, 2, 0), (listOf(null) + LibShow.entries).map { shows[it] }); assertEquals(listOf("" to 2, "EPUB" to 1, "FB2" to 1), formats.toList()) }
        assertEquals("в папке - только ее книги", 3, counts(LibFilter(), LibPlace(books.tree, "Лем")).shows[null]); assertEquals("поиск - по всей библиотеке", 1, counts(LibFilter(), LibPlace(books.tree, "Лем"), "остров").shows[null])
        assertEquals("выбранный формат в меню остается", listOf("" to 0, "PDF" to 0), LibRules.counts(emptyList(), LibFilter(format = "PDF"), none).formats.toList())
        for (f in listOf(LibFilter(), LibFilter(LibShow.EDITS), LibFilter(LibShow.NEW, "FB2"), LibFilter(format = "PDF"))) assertEquals(f, LibFilter.parse(f.text()))
        for (s in listOf("", "|", "чужое|чужое")) assertFalse(s, LibFilter.parse(s).on)
    }

    @Test fun orderAsNumber() {
        for (s in LibSort.entries) for (back in listOf(false, true)) assertEquals(by(s, back), LibOrder.of(by(s, back).code, LibSort.NAME))
        assertEquals("прежние номера", listOf(LibSort.NAME, LibSort.AUTHOR, LibSort.ADDED), (0..2).map { LibOrder.of(it, LibSort.NAME).by }); assertEquals(by(LibSort.OPENED), LibOrder.of(99, LibSort.OPENED))
    }

    /** 4466 книг, 300 из них открывали: показ каждого порядка, фильтра и числа для меню. */
    @Test fun bigShelf() {
        val i = LibIndex(listOf(books), List(4466) { book("Полка ${it / 100}", "Книга $it.${listOf("fb2", "epub", "fb2.zip")[it % 3]}", "Книга ${it * 31 % 4466}", "Автор ${it / 7}", size = 100L + it * 7919 % 4466).copy(series = "Серия ${it / 7}", number = (it % 7).toDouble(), added = it.toLong()) })
        val seen = List(300) { i.books[it * 13].file to LibSeen(LibState(LibStage.STARTED, it % 100, 10), it + 1L, it * 1000 + 1, it / 300.0, it * 7.0) }.toMap(); val new = LibSeen()
        val read = { b: LibBook -> seen[b.file] ?: new }
        fun ms(name: String, run: () -> Unit) { repeat(15) { run() }; val t = List(15) { val s = System.nanoTime(); run(); System.nanoTime() - s }.sorted()[7] / 1e6; println("4466 книг, $name: ${"%.1f".format(t)} мс"); assertTrue("$name: $t мс", t < 200) }
        for (s in LibSort.entries) {
            ms("поиск $s") { i.search("книга", read, by(s)) }
            for (b in LibBy.entries) ms("$b $s") { i.rows(if (b == LibBy.FOLDERS) i.top else LibPlace("", by = b), read, by(s)) }
        }
        for (f in listOf(LibFilter(LibShow.STARTED), LibFilter(format = "FB2"))) ms("фильтр ${f.text()}") { i.only(f, read).rows(LibPlace("", by = LibBy.AUTHORS), read) }
        ms("числа меню") { LibRules.counts(i.within(i.top, ""), LibFilter(LibShow.NEW, "FB2"), read) }
    }

    /** Дата появления в библиотеке: время файла не в счет, измененный файл остается прежней книгой. */
    @Test fun addedOnce() {
        val i = LibIndex(listOf(books)).merge(books.tree, LibFound(listOf(book("", "a.fb2"), book("", "b.fb2"))), 100)
            .merge(books.tree, LibFound(listOf(book("", "a.fb2"), book("", "b.fb2", time = 2), book("", "c.fb2", time = -5))), 200)
        assertEquals(listOf(100L, 100L, 200L), i.books.map { it.added })
        assertEquals("старый индекс", 0L, LibBook(books.tree, "x", "", "x", 1, 1).added)
    }

    @Test fun searchBySeries() {
        val i = LibIndex(listOf(books), listOf(inSeries("Мост", 12.0), book("", "x.fb2", "Туман")))
        assertEquals(listOf("Мост"), names(i.search("дронго", read = none)))
    }

    @Test fun numbersAsWritten() {
        assertEquals(listOf("0", "0.5", "2", "358", "1995"), listOf(0.0, 0.5, 2.0, 358.0, 1995.0).map { LibRules.number(it, Locale.ENGLISH) })
        assertEquals("2,5", LibRules.number(2.5, Locale("ru")))
    }

    /** Индекс прошлой версии, где серии не было: книги и названия на месте, а файлы прочтутся заново. */
    @Test fun oldIndexIsRead() {
        val old = "ruvoice-library\t1\t2\nF\t${books.tree}\t${books.id}\tBooks\t\nD\tЛем\nB\tprimary:Books/Лем/a.fb2\ta.fb2\t10\t1\t1\tСолярис\tЛем\n"
        val b = LibIndex.parse(old.lineSequence())!!.books.single()
        assertEquals(LibBook(books.tree, "primary:Books/Лем/a.fb2", "Лем", "a.fb2", 10, 1, "Солярис", "Лем"), b); assertFalse(b.read)
    }

    @Test fun whatIsBook() {
        for (n in listOf("a.fb2", "a.FB2.ZIP", "a.zip", "a.txt.gz", "a.AZW3", "Книга. Том 1.epub")) assertTrue(n, LibRules.isBook(n, 5))
        for (n in listOf("a.pdf", "a.mp3", ".nomedia", ".a.txt", "a.tar.gz", "log.gz", "epub", ".txt")) assertFalse(n, LibRules.isBook(n, 5))
        // PDF виден только там, где он откроется
        BookFormats.pdf = true
        try { assertTrue(LibRules.isBook("Дом.PDF", 5)) } finally { BookFormats.pdf = false }
        assertFalse("пустой", LibRules.isBook("a.txt", 0)); assertTrue("размер неизвестен", LibRules.isBook("a.txt", -1))
    }

    @Test fun documentInsideTree() {
        assertEquals(books.tree, LibRules.tree("${books.tree}/document/primary%3ABooks%2Fa.fb2"))
        for (u in listOf("content://$auth/document/primary%3Aa", books.tree, "file:///tree/a/document/b", "content://x/a/tree/b/document/c")) assertNull(u, LibRules.tree(u))
    }

    /** 20 000 книг: и показ, и файл не секунды. */
    @Test fun bigLibrary() {
        val i = LibIndex(listOf(books), List(LibRules.MAX) { book("d${it % 100}", "Книга $it.fb2", "Название $it") })
        val t = System.nanoTime()
        assertEquals(LibRules.MAX, LibIndex.parse(i.text().lineSequence())!!.books.size)
        assertEquals(LibRules.MAX, i.search("название", none).size); assertEquals(100, i.rows(i.top, none).size)
        assertTrue("${(System.nanoTime() - t) / 1_000_000} мс", System.nanoTime() - t < 5_000_000_000)
    }
}
