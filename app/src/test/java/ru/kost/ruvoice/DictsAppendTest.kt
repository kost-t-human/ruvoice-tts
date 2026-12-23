package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictsAppendTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun lineGoesOnItsOwnLine() {
        val f = Dicts.file(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN)
        assertNull("файла не было", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("замок зам+ок\n", f.readText())
        f.writeText("")
        assertEquals("", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("замок зам+ок\n", f.readText())
        f.writeText("берег б+ерег")
        assertEquals("берег б+ерег", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("берег б+ерег\nзамок зам+ок\n", f.readText())
        // отмена: только своя строка, дописанное после нее цело; строку уже поправили - ничего не трогать
        f.appendText("мука мук+а\n")
        Dicts.removeLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок")
        assertEquals("берег б+ерег\nмука мук+а\n", f.readText())
        Dicts.removeLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок")
        assertEquals("берег б+ерег\nмука мук+а\n", f.readText())
    }

    /** Недавние правки: свежие первыми, файл списка они не трогают и списком не считаются. */
    @Test fun recentEdits() {
        val k = Dicts.Kind.STRESS; val f = Dicts.file(tmp.root, k, "Мой"); f.parentFile!!.mkdirs()
        val was = (1..12).joinToString("\n") { "слово$it сл+ово$it" }; f.writeText(was)
        // каждый раз с диска: так же и после перезапуска
        fun recent() = Dicts.recent(tmp.root, k).map { "${it.list}/${it.key}" }
        assertEquals(emptyList<String>(), recent())
        for (i in 1..12) Dicts.remember(tmp.root, k, "Мой", "слово$i сл+ово$i")
        assertEquals(12.downTo(3).map { "Мой/слово$it" }, recent())
        Dicts.remember(tmp.root, k, "Мой", "Слово5 слов+о5")
        assertEquals("старое слово поднялось, второй раз его нет", listOf("Мой/слово5", "Мой/слово12"), recent().take(2)); assertEquals(10, recent().size)
        Dicts.remember(tmp.root, k, "Мой", "новое н+овое", was = "слово5 слов+о5")
        assertEquals("слово заменили другим", listOf("Мой/новое", "Мой/слово12"), recent().take(2))
        assertEquals("порядок строк цел", was, f.readText())
        // из книги и "Проверки"; отменили - забыто, удалили строку - ключ остался для поиска
        Dicts.appendLine(tmp.root, k, Dicts.MAIN, "замок зам+ок"); assertEquals("Основной/замок", recent()[0])
        Dicts.file(tmp.root, k, Dicts.MAIN).writeText(""); assertEquals("Основной/замок", recent()[0])
        Dicts.appendLine(tmp.root, k, Dicts.MAIN, "мука мук+а"); Dicts.removeLine(tmp.root, k, Dicts.MAIN, "мука мук+а"); assertEquals("Основной/замок", recent()[0])
        Dicts.addRemoved(tmp.root, k, "берег б+ерег"); assertEquals("системный - не правка", "Основной/замок", recent()[0])
        // список переименовали и удалили
        assertTrue(f.renameTo(Dicts.file(tmp.root, k, "Другой"))); Dicts.renamed(tmp.root, k, "Мой", "Другой")
        assertEquals(listOf("Основной/замок", "Другой/новое"), recent().take(2))
        Dicts.file(tmp.root, k, "Другой").delete(); assertEquals(listOf("Основной/замок"), recent())
        assertEquals(listOf(Dicts.REMOVED, Dicts.MAIN), Dicts.files(tmp.root, k).map { Dicts.name(it) })
        // в регулярном выражении бывает и косая черта, и "="
        val r = Dicts.Kind.REPLACE; Dicts.appendLine(tmp.root, r, Dicts.MAIN, "~(?<=к)м/(ч|с) = \$1")
        assertEquals(listOf(Dicts.Recent(Dicts.MAIN, "~(?<=к)м/(ч|с)")), Dicts.recent(tmp.root, r))
    }
}
