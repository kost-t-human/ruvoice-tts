package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.reader.Compare
import ru.kost.ruvoice.reader.Why
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.StressModels
import kotlin.random.Random

class DictCleanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val stress = Dicts.Kind.STRESS; private val replace = Dicts.Kind.REPLACE
    private fun found(k: Dicts.Kind, vararg l: String) = DictClean.find(k, l.toList())!!

    @Test fun groups() {
        val f = found(stress, "# берег б+ерег", "берег б+ерег", "замок зам+ок", "Берег  б+ерег", "", "замок з+амок", "#off берег б+ерег", "замок зам+ок", "битая", "кот к+от")
        assertEquals(setOf(1, 2), f.extra); assertEquals(listOf(9, 3, 7).toSet(), f.acting.toSet())
        f.rivals.single().let { assertEquals(7, it.wins); assertEquals(listOf(5), it.idle) }
        val r = found(replace, "Ворон = ворон", "\$Ворон = В+орон", "ворон = ворон", "\$ворон = в+орон", "~а+ = б", "~а+ = б", "~а+ = в", "стр. = {skip}", "стр. =", "д’Артаньян = д+а", "д'артаньян = д+а", "кот = Кот", "кот = кот")
        assertEquals("регистр ключа, пропуск и апостроф - то же; значение - нет; regex не трогать", setOf(0, 7, 9), r.extra)
        assertEquals(listOf(12), r.rivals.map { it.wins }); assertTrue(r.acting.none { it in 4..6 })
        assertNull(DictClean.find(stress, listOf("а +а"), { true }))
    }

    /** Главное обещание чистки: тот же прогон фраз до и после дает то же самое, какие бы списки ни стояли рядом. */
    @Test fun readingStays() {
        val rnd = Random(22)
        val words = listOf("старый", "замок", "Замок", "берег", "вор*", "ворона", "д'Арк", "д’арк", "стр.")
        val phrases = listOf("Старый замок и берег.", "СТАРЫЙ ЗАМОК! Ворона у замка, стр. 5", "Д'Арк видит берег, а ворон - старый Замок", "берег замок старый замок берег", "д’арк, вор и воронами")
        val values = listOf("з+амок", "зам+ок", "{skip}", "", "берег", "старый", "*слово*", "ск+азал{pause:300}", "замок")
        fun key() = (if (rnd.nextInt(5) == 0) "$" else if (rnd.nextInt(8) == 0) "~" else "") + List(1 + rnd.nextInt(2)) { words.random(rnd) }.joinToString(" ").let { it }
        fun line(k: Dicts.Kind) = when (rnd.nextInt(12)) {
            0 -> "# заметка"; 1 -> ""; 2 -> "#off берег = з+амок"
            else -> if (k == stress) words.filter { it.all { c -> c.isLetter() } }.random(rnd).let { "$it ${listOf("+" + it, it.lowercase(), it.take(3) + "+" + it.drop(3)).random(rnd)}" } else key().replace("~вор*", "~вор\\w*") + " = " + values.random(rnd)
        }
        var removed = 0
        repeat(400) { n ->
            val k = if (n % 2 == 0) replace else stress
            fun list(name: String, size: Int) = Dicts.file(tmp.root, k, name).apply { parentFile!!.mkdirs(); writeText(List(size) { line(k) }.joinToString("\n")) }
            val before = list("А$n", 4); val mine = list("Б$n", 25); val after = list("В$n", 4); val files = listOf(before, mine, after); val was = mine.readText()
            fun reading() = if (k == stress) DictCache.stress(files).toMap() else phrases.associateWith(DictCache.replacements(files)::apply)
            fun words() = if (k == stress) DictCache.userWords(emptyList(), files) else DictCache.userWords(files, emptyList())
            val old = reading(); val own = words(); val f = DictClean.find(k, was.split('\n'))!!; removed += f.extra.size
            assertNotNull(Dicts.clean(tmp.root, k, "Б$n", was, f.extra, "копия$n") {})
            assertEquals(was, old, reading()); assertEquals(was, own, words())
            val now = mine.readText().split('\n')
            assertEquals("порядок прежний, пропали только повторы", was.split('\n').filterIndexed { i, _ -> i !in f.extra }, now)
            assertEquals("regex на месте", was.split('\n').filter { it.startsWith("~") || it.startsWith("#") }, now.filter { it.startsWith("~") || it.startsWith("#") })
            assertTrue("второй раз убирать нечего", DictClean.find(k, now)!!.extra.isEmpty())
        }
        assertTrue("повторы были: $removed", removed > 500)
    }

    /** Копия выключена раньше, чем появилась; отмена возвращает файл дословно; список правили - ни чистки, ни отмены. */
    @Test fun copyAndUndo() {
        val f = Dicts.file(tmp.root, stress, "Мой").apply { parentFile!!.mkdirs() }; val was = "кот к+от\r\nкот к+от\r\nмост м+ост\r\n"; f.writeText(was)
        Dicts.file(tmp.root, stress, "Мой (до)").writeText("чужой")
        var off = ""
        val copy = Dicts.clean(tmp.root, stress, "Мой", was, setOf(0), "Мой (до)") { off = it; assertFalse(Dicts.file(tmp.root, stress, it).exists()) }!!
        assertEquals("Мой (до) (2)", copy); assertEquals(copy, off); val now = f.readText(); assertEquals("кот к+от\r\nмост м+ост\r\n", now)
        assertNull("уже другой", Dicts.clean(tmp.root, stress, "Мой", was, setOf(0), "x") { fail() }); assertEquals(now, f.readText())
        f.writeText("кот к+от\nмост м+ост")   // так его переписывает вкладка, уходя
        assertTrue(Dicts.unclean(tmp.root, stress, "Мой", was, now, copy)); assertEquals(was, f.readText()); assertFalse(Dicts.file(tmp.root, stress, copy).exists())
        assertFalse("копии нет", Dicts.unclean(tmp.root, stress, "Мой", was, was, copy))
        val again = Dicts.clean(tmp.root, stress, "Мой", was, setOf(0), "Мой (до)") {}!!; f.appendText("дом д+ом\n")
        assertFalse(Dicts.unclean(tmp.root, stress, "Мой", was, now, again)); assertTrue("дом" in f.readText()); assertEquals("копия цела", was, Dicts.file(tmp.root, stress, again).readText())
        f.writeText(now); val spare = Dicts.file(tmp.root, stress, again); spare.appendText("дом д+ом\n")
        assertFalse("копию правили", Dicts.unclean(tmp.root, stress, "Мой", was, now, again)); assertEquals(now, f.readText()); assertTrue("дом" in spare.readText())
        assertTrue(f.parentFile!!.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    /** Лишняя строка - та, без которой и без остальных лишних ее слова читаются так же; омограф и маска не в счет. */
    @Test fun idleLines() {
        val d = TestData.data()
        val first = object : StressModels {   // ударение на первую гласную
            override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
        }
        fun idle(k: Dicts.Kind, vararg l: String): List<String> {
            val f = found(k, *l)
            fun why(drop: Set<Int>) = l.filterIndexed { i, _ -> i !in drop }.let { r -> Why(d, first, if (k == stress) r.mapNotNull(DictLines::parseStress).toMap() else emptyMap(), if (k == stress) Replacements.parse(emptyList()) else Replacements.parse(r), Rules()) }
            val keys = if (k == stress) l.mapNotNull { DictLines.parseStress(it)?.first }.toSet() else emptySet()
            return DictClean.idle(f.acting.filterTo(HashSet()) { DictClean.sample(k, l[it]) != null }) { s -> s.filterTo(HashSet()) { Compare.alone(why(emptySet()), why(s + f.extra), DictClean.sample(k, l[it])!!, keys) } }!!.sorted().map { l[it] }
        }
        assertEquals(listOf("камил к+амил"), idle(stress, "камил к+амил", "далим дал+им", "замок з+амок"))
        assertEquals("точная копия нужной строки ее не заменяет", emptyList<String>(), idle(stress, "далим дал+им", "далим дал+им"))
        assertEquals(listOf("камил = к+амил"), idle(replace, "камил = к+амил", "далим = дал+им", "кам* = к+ам", "~камил = к+амил", "\$Далим = Дал+им"))
        assertEquals("длинная защищает от короткой", emptyList<String>(), idle(replace, "камил = далим", "большой камил = б+ольшой к+амил"))
        assertEquals(null, DictClean.idle(setOf(1)) { null })
    }

    @Test fun samples() {
        assertEquals(listOf("Ворон", "\$5 долларов", "№ 5", null, null, null, null), listOf("\$Ворон = а", "\$\$5 долларов = а", "№ 5 = а", "вор* = а", "~вор = а", "... = а", "# вор = а").map { DictClean.sample(replace, it) })
    }

    @Test(timeout = 5000) fun bigList() {
        val l = List(50_000) { "слово${it % 30_000} = сл+ово${it % 7}" }; val f = DictClean.find(replace, l)!!
        assertEquals(30_000, f.acting.size); assertEquals(50_000, f.acting.size + f.extra.size + f.rivals.sumOf { it.idle.size })
        var asked = 0; assertNull(DictClean.find(replace, l) { ++asked > 3 }); assertEquals(4, asked)
    }
}
