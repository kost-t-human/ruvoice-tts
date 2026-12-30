package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.player.BooksFile
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import javax.xml.parsers.DocumentBuilderFactory

class PlayerSettingsRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Заголовок шрифта с таблицами [tags] по 16 байт; [fill] отличает содержимое. */
    private fun font(vararg tags: String, magic: Int = 0x00010000, fill: Byte = 1): ByteArray {
        val head = 12 + 16 * tags.size
        val b = ByteBuffer.allocate(head + 16 * tags.size)
        b.putInt(magic).putShort(tags.size.toShort()).putShort(0).putInt(0)
        tags.forEachIndexed { i, t -> b.put(t.toByteArray()).putInt(0).putInt(head + 16 * i).putInt(16) }
        while (b.hasRemaining()) b.put(fill)
        return b.array()
    }
    private val good = font("cmap", "glyf")
    private fun add(name: String, bytes: ByteArray, ok: (File) -> Boolean = { true }) = Fonts.add(tmp.root, name, ByteArrayInputStream(bytes), ok)
    private fun refused(bytes: ByteArray, ok: (File) -> Boolean = { true }): Int {
        val e = assertThrows(UserError::class.java) { add("a.ttf", bytes, ok) }
        assertEquals("после отказа остался файл", emptyList<File>(), tmp.root.listFiles()!!.toList())
        return e.res
    }

    @Test fun fontIsCopiedUnderItsName() {
        val f = add("Мой шрифт.TTF", good)
        assertEquals("Мой шрифт.ttf", f.name); assertArrayEquals(good, f.readBytes())
        assertEquals("OpenType по содержимому, а не по имени", "b.otf", add("b.ttf", font("cmap", "CFF ", magic = 0x4F54544F)).name)
        assertEquals(listOf(f.name, "b.otf").sorted(), Fonts.list(tmp.root).map { it.name })
        assertEquals("Мой шрифт", Fonts.name(f.path))
    }

    @Test fun nameCannotLeaveFolder() {
        for (n in listOf("../../x.ttf", "/etc/passwd", "..", "")) assertEquals(n, tmp.root, add(n, font("cmap", "glyf", fill = n.length.toByte())).parentFile)
    }

    @Test fun sameFontOnceOtherUnderNewName() {
        val f = add("a.ttf", good)
        assertEquals(f, add("a.ttf", good))
        assertEquals("a (2).ttf", add("a.ttf", font("cmap", "glyf", fill = 2)).name)
        assertArrayEquals("прежний шрифт затерт", good, f.readBytes())
    }

    /** Пока проверяется один файл, пришел другой с тем же именем. */
    @Test fun twoAtOnceDoNotMix() {
        val other = font("cmap", "glyf", fill = 2); var second: File? = null; lateinit var t: Thread
        val first = add("a.ttf", good) { t = Thread { second = add("a.ttf", other) }.apply { start(); join(300) }; true }
        t.join(5000)
        assertArrayEquals(good, first.readBytes()); assertArrayEquals(other, second!!.readBytes())
        assertEquals(listOf("a (2).ttf", "a.ttf"), tmp.root.list()!!.sorted())
    }

    @Test fun brokenIsRefused() {
        assertEquals(R.string.ps_font_bad, refused("не шрифт, а текст подлиннее".toByteArray()))
        assertEquals(R.string.ps_font_bad, refused(ByteArray(0)))
        assertEquals("оборван", R.string.ps_font_bad, refused(good.copyOf(good.size - 1)))
        assertEquals("нет букв", R.string.ps_font_bad, refused(font("cmap", "head")))
        assertEquals("система не взяла", R.string.ps_font_bad, refused(good) { false })
        assertEquals(R.string.ps_font_big, refused(good + ByteArray(Fonts.MAX)))
    }

    @Test fun snapsToSliderGrid() {
        assertEquals(1.15f, snap(1.1499f, 0.9f, 2f, 0.05f), 1e-5f)
        assertEquals(0.5f, snap(0.1f, 0.5f, 3f, 0.05f), 0f); assertEquals(64f, snap(99f, 12f, 64f, 1f), 0f)
        assertEquals("нижняя граница крупной темы", 28f, snap(28f, 28f, 64f, 1f), 0f)
    }

    @Test fun highlightIsOnByDefault() {
        val p = ReadingPrefs(null, FakePrefs())
        assertTrue(p.highlight); p.highlight = false; assertFalse(p.highlight)
    }

    /** Шрифт удалили и добавили другой с тем же именем: путь прежний, а верстать надо заново. */
    @Test fun otherFontUnderSameNameIsNewLayout() {
        val p = ReadingPrefs(null, FakePrefs(), tmp.root); val f = add("a.ttf", good).also { it.setLastModified(1_000_000) }
        p.typeface = f.path; val was = p.layoutKey
        assertEquals(was, p.layoutKey)
        f.delete(); assertEquals(f, add("a.ttf", font("cmap", "glyf", fill = 2)))
        assertNotEquals(was, p.layoutKey)
    }

    /** Файл мест с чужим путем вместо шрифта: "Удалить шрифт" стерла бы книги или словари. */
    @Test fun fontOnlyFromItsFolder() {
        val fonts = tmp.newFolder("fonts"); val mine = Fonts.add(fonts, "a.ttf", ByteArrayInputStream(good)) { true }
        val books = tmp.newFile("books.json"); val out = tmp.newFile("b.ttf"); val deep = File(tmp.newFolder("fonts", "x"), "c.ttf").apply { writeBytes(good) }
        val link = File(fonts, "link.ttf"); java.nio.file.Files.createSymbolicLink(link.toPath(), books.toPath())
        fun shown(v: String) = ReadingPrefs(null, FakePrefs(hashMapOf("typeface" to v)), fonts).typeface
        fun loaded(v: String) = BooksFile.parse(BooksFile.build(emptyList(), emptyMap<String, Any>(), mapOf("typeface" to v))).look(fonts, fonts)["typeface"]
        for (v in listOf("sans", mine.path)) { assertEquals(v, shown(v)); assertEquals(v, loaded(v)) }
        for (v in listOf(books.path, out.path, deep.path, "${fonts.path}/../books.json", "${fonts.path}/../b.ttf", link.path, fonts.path, "a.ttf", "", "x\u0000.ttf")) {
            assertEquals(v, "serif", shown(v)); assertNull(v, loaded(v)); assertFalse(v, Fonts.own(fonts, v))
        }
        assertNull("нет на этом телефоне", loaded("${fonts.path}/нет.ttf"))
    }

    /** У каждой настройки есть строка на экране, и экран знает ее ключ: по нему отметка "изменено" и возврат. Нет ключа - передать
     * свойство с тем же именем (p::clearVoice) или keys("..."). */
    @Test fun everyKeyHasRow() {
        val src = File(TestData.root(), "app/src/main/java/ru/kost/ruvoice/reader/PlayerSettingsActivity.kt").readText()
        val keys = Regex("\\b(?:p|r|look)::(\\w+)|(?:keys|strength)\\(\"(\\w+)\"(?:, \"(\\w+)\")?").findAll(src).flatMap { it.groupValues.drop(1) }.toSet()
        val special = setOf("headset", "largeText")   // свой Back
        val none = setOf("voice", "charsPerMin", "libraryBy", "librarySort", "recentSort", "libraryFilter", "recentFilter", "tocFolded", "dayTheme", "nightTheme", "panelTold", "headerTold", "helpTold", "tapAsked", "textOnly",
            "recordByChapter", "recordTempo")   // голос не сбрасывается, остальное не на этом экране
        assertEquals(emptySet<String>(), BooksFile.PLAYER_DEFAULTS.keys + BooksFile.READING_DEFAULTS.keys - keys - special - none)
    }

    /** Строки экрана есть на всех языках, без елочек и длинных тире. */
    @Test fun stringsInAllLocales() {
        val all = listOf("values", "values-en", "values-zh").map { loc ->
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(TestData.root(), "app/src/main/res/$loc/strings.xml"))
            listOf("string", "plurals").flatMap { t -> doc.getElementsByTagName(t).let { l -> (0 until l.length).map { l.item(it) } } }
                .filter { it.attributes.getNamedItem("name").nodeValue.startsWith("ps_") && it.attributes.getNamedItem("translatable") == null }
                .associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
        }
        assertTrue(all[0].size > 40)
        for (m in all) { assertEquals(all[0].keys, m.keys); for ((k, v) in m) assertFalse("$k: $v", v.any { it in "«»—–" }) }
        // примеры в самом окне поиска находятся на каждом языке
        for (m in all) for (word in m.getValue("ps_find_hint").substringAfterLast(':').substringAfterLast('：').split(',', '、')) {
            assertTrue(word, ReaderRules.find(word, m.filterKeys { it != "ps_find_hint" }.values.map { it to "" }).isNotEmpty())
        }
    }
}
