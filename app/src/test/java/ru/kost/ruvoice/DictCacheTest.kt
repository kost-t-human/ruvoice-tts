package ru.kost.ruvoice

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.bin.StressBin
import ru.kost.ruvoice.text.Replacements
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

class DictCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(name: String, text: String): File = tmp.newFile(name).apply { writeText(text) }

    @Test fun stressMergesFilesLaterWins() {
        val a = file("a.txt", "творог твор+ог\nзамок з+амок\n")
        val b = file("b.txt", "замок зам+ок\n")
        val m = DictCache.stress(listOf(a, b))
        assertEquals("твор+ог", m["творог"])
        assertEquals("зам+ок", m["замок"])
    }

    @Test fun replacementsConcatenateAllFiles() {
        val a = file("a.txt", "кот = к+от\n")
        val b = file("b.txt", "пёс = п+ёс\n")
        assertEquals("к+от и п+ёс", DictCache.replacements(listOf(a, b)).apply("кот и пёс"))
    }

    @Test fun snapshotReusedUntilFileChanges() {
        val a = file("a.txt", "кот = к+от\n")
        val r1 = DictCache.replacements(listOf(a))
        assertSame(r1, DictCache.replacements(listOf(a)))
        a.writeText("кот = к+от\nпёс = п+ёс\n") // длина другая — mtime может совпасть в ту же мс
        val r2 = DictCache.replacements(listOf(a))
        assertNotSame(r1, r2)
        assertEquals("п+ёс", r2.apply("пёс"))
        // другой набор файлов — другой снимок
        assertNotSame(r2, DictCache.replacements(emptyList()))
    }

    @Test fun snapshotPerLanguage() {
        // голоса двух языков вперемешку не пересобирают снимки друг друга
        val ru = file("ru.txt", "кот = к+от\n"); val be = file("be.txt", "кот = к+от\n")
        val r1 = DictCache.replacements(listOf(ru)); val b1 = DictCache.replacements(listOf(be), lang = "be")
        assertSame(r1, DictCache.replacements(listOf(ru)))
        assertSame(b1, DictCache.replacements(listOf(be), lang = "be"))
        val s1 = DictCache.stress(listOf(ru)); DictCache.stress(listOf(be), lang = "be")
        assertSame(s1, DictCache.stress(listOf(ru)))
    }

    @Test fun ruDiskCacheAsBefore() {
        // у русского имя файла и подпись в нём — как в 1.0.1: кэш после обновления не пересобирается
        assertEquals("userdict.bin", DictCache.diskName("ru"))
        assertEquals("userdict-be.bin", DictCache.diskName("be"))
        val a = file("disk_a.txt", "творог твор+ог\n"); val disk = File(tmp.root, "userdict.bin")
        DictCache.stress(listOf(a), disk = disk)
        val tag = RandomAccessFile(disk, "r").channel.use { StressBin.strings(it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())).first }
        assertEquals("${a.path}|${a.lastModified()}|${a.length()}", tag)
    }

    @Test fun systemListsOnlyForRu() {
        val files = listOf(Dicts.SYSTEM, Dicts.REMOVED, Dicts.MAIN, Dicts.NAMES).map { File(tmp.root, "$it.txt") }
        assertEquals(files, Dicts.forLang(files, "ru"))
        assertEquals(listOf(Dicts.MAIN, Dicts.NAMES), Dicts.forLang(files, "be").map { Dicts.name(it) })
        // украинскому голосу — свои и «Системный uk», ни русского, ни белорусского системного; русскому — без «Системный uk»
        val withPacks = files + listOf("Системный be", "Системный uk").map { File(tmp.root, "$it.txt") }
        assertEquals(listOf(Dicts.MAIN, Dicts.NAMES, "Системный uk"), Dicts.forLang(withPacks, "uk").map { Dicts.name(it) })
        assertEquals(files, Dicts.forLang(withPacks, "ru"))
    }

    /** Два украинских пака — один «Системный uk» (копия пака, первого по id), снятие одного оставляет список от второго. */
    @Test fun twoPacksOneLanguageOneList() {
        val root = tmp.newFolder("uk")
        val json = JSONObject(File(TestData.root(), "app/src/test/resources/golden_pack.json").readText()).getJSONObject("pack")
        fun pack(id: String, stress: String) = tmp.newFolder(id).let { d ->
            File(d, Packs.STRESS).writeText(stress)
            Pack(JSONObject(json.toString()).put("id", id).put("format", 3).put("lang", "uk").toString(), d)
        }
        val base = pack("cis_uk", "мʼята мʼ+ята\n"); val ext = pack("cis_uk_ext", "мʼята мʼят+а\n")
        File(ext.dir, Packs.STRESS).setLastModified(System.currentTimeMillis() - 10_000)
        Dicts.syncPacks(root, listOf(ext, base))
        val list = Dicts.file(root, Dicts.Kind.STRESS, "Системный uk")
        assertEquals(listOf("Системный uk"), Dicts.files(root, Dicts.Kind.STRESS).map { Dicts.name(it) })
        assertEquals("мʼята мʼ+ята\n", list.readText())
        // слово ищется без апострофа, вариант тоже без него — как его отдаёт UkLayer.dictWord
        assertEquals(mapOf("мята" to "м+ята"), HashMap(DictCache.stress(Dicts.forLang(Dicts.files(root, Dicts.Kind.STRESS), "uk"), lang = "uk")))
        Dicts.syncPacks(root, listOf(ext))
        assertEquals("мʼята мʼят+а\n", list.readText())
        Dicts.syncPacks(root, emptyList())
        assertFalse(list.exists())
    }

    /** Системный список пака и русский пак со stress.txt русскому голосу ничего не меняют: те же файлы, та же карта,
     * та же подпись в userdict.bin. */
    @Test fun packListsDoNotTouchRu() {
        val root = tmp.newFolder("root")
        val dir = Dicts.dir(root, Dicts.Kind.STRESS).apply { mkdirs() }
        File(dir, "${Dicts.SYSTEM}.txt").writeText("творог твор+ог\n")
        File(dir, "${Dicts.MAIN}.txt").writeText("аб'ява аб'+ява\n")
        val before = Dicts.forLang(Dicts.files(root, Dicts.Kind.STRESS), "ru")
        val json = JSONObject(File(TestData.root(), "app/src/test/resources/golden_pack.json").readText()).getJSONObject("pack")
        fun pack(id: String, lang: String) = tmp.newFolder(id).let { d ->
            File(d, Packs.STRESS).writeText("сталы +сталы\n")
            Pack(JSONObject(json.toString()).put("id", id).put("format", 3).put("lang", lang).toString(), d)
        }
        Dicts.syncPacks(root, listOf(pack("cis_ru", "ru"), pack("cis_be", "be")))
        assertTrue(File(dir, "Системный be.txt").isFile)
        val after = Dicts.forLang(Dicts.files(root, Dicts.Kind.STRESS), "ru")
        assertEquals(before, after)
        val disk = File(tmp.root, "userdict.bin")
        // у русского слово как в списке: апостроф снимает только белорусский слой
        assertEquals(mapOf("творог" to "твор+ог", "аб'ява" to "аб'+ява"), HashMap(DictCache.stress(after, disk = disk)))
        val tag = RandomAccessFile(disk, "r").channel.use { StressBin.strings(it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())).first }
        assertEquals(after.joinToString("\n") { "${it.path}|${it.lastModified()}|${it.length()}" }, tag)
    }

    /** У белорусского ключ и вариант без апострофа (BelNormalizer снимает его до ударений), свой список главнее пака. */
    @Test fun beDropsApostropheAndOwnBeatsPack() {
        val root = tmp.newFolder("be")
        val dir = Dicts.dir(root, Dicts.Kind.STRESS).apply { mkdirs() }
        File(dir, "${Dicts.SYSTEM}.txt").writeText("сталы стал+ы\n")
        File(dir, "Системный be.txt").writeText("аб'ява аб'+ява\nсям’я сям’+я\nвераб‘і вераб‘+і\nсталы +сталы\n")
        File(dir, "${Dicts.MAIN}.txt").writeText("сталы ст+алы\nп`ю п`+ю\n")
        val m = DictCache.stress(Dicts.forLang(Dicts.files(root, Dicts.Kind.STRESS), "be"), lang = "be")
        assertEquals(mapOf("абява" to "аб+ява", "сямя" to "сям+я", "верабі" to "вераб+і", "сталы" to "ст+алы", "пю" to "п+ю"), HashMap(m))
    }

    @Test fun beCacheBeforeDictWordRebuilt() {
        // userdict-be.bin сборки до Layers.dictWord (апостроф в ключах, в подписи только файлы) не подходит — пересобирается
        val list = file("be_own.txt", "аб'ява аб'+ява\n")
        val disk = File(tmp.root, "userdict-be.bin")
        disk.writeBytes(StressBin.writeStrings("${list.path}|${list.lastModified()}|${list.length()}", mapOf("аб'ява" to "аб'+ява")))
        assertEquals(mapOf("абява" to "аб+ява"), HashMap(DictCache.stress(listOf(list), disk = disk, lang = "be")))
    }

    @Test fun warmBuildsSnapshotOfItsLanguage() {
        // прогрев после правки у белорусского голоса пересобирает его снимок, а русский не трогает
        val ru = file("warm_ru.txt", "кот = к+от\n"); val be = file("warm_be.txt", "кот = к+от\n")
        val r0 = DictCache.replacements(listOf(ru))
        DictCache.warm(listOf(be), Dicts.Kind.REPLACE, {}, {}, lang = "be").join()
        assertSame(r0, DictCache.replacements(listOf(ru)))
        // снимок be собран прогревом: запрос берёт его, не разбирая заново (прогресс зовётся только при разборе)
        var rebuilt = false
        assertEquals("к+от", DictCache.replacements(listOf(be), { rebuilt = true }, lang = "be").apply("кот"))
        assertFalse(rebuilt)
        val ruS = file("warm_ru_s.txt", "кот к+от\n"); val beS = file("warm_be_s.txt", "кот к+от\n")
        val s0 = DictCache.stress(listOf(ruS))
        DictCache.warm(listOf(beS), Dicts.Kind.STRESS, {}, {}, lang = "be").join()
        assertSame(s0, DictCache.stress(listOf(ruS)))
        assertEquals("к+от", DictCache.stress(listOf(beS), { rebuilt = true }, lang = "be")["кот"])
        assertFalse(rebuilt)
    }

    /** Прогрев после правки пишет и кэш на диск: следующий запуск берет ударения оттуда, а не разбирает списки заново. */
    @Test fun warmFillsDiskForNextStart() {
        val a = file("warm_disk.txt", "творог твор+ог\n"); val disk = File(tmp.root, "userdict.bin")
        DictCache.warm(listOf(a), Dicts.Kind.STRESS, {}, {}, disk = disk).join()
        DictCache.forget()
        val seen = ArrayList<Int>()   // разбор начинает с 0, готовое с диска - сразу 100
        assertEquals("твор+ог", DictCache.stress(listOf(a), { seen += it }, disk)["творог"])
        assertEquals(listOf(100), seen)
    }

    /** Замены с диска читают так же, как разобранные; порченый, обрезанный и чужой файл - разбор заново, другая сборка тоже. */
    @Test fun replacementsFromDisk() {
        val own = file("own.txt", (listOf("старый замок = старый з+амок", "туник* = тун+ик", "\$Ворон = Вор+он", "~(\\d+) коп\\. = $1 копеек", "~битый( = х", "~бит\\w = $9", "мир,труд = м+ир, тр+уд", "мусор = ", "д’артаньян = дартань+ян") +
            (1..3000).map { "слово$it дело = сл+ово$it дело" }).joinToString("\n"))
        val system = File(TestData.root(), "app/src/main/assets/dicts/replace/${Dicts.SYSTEM}.txt"); val stress = file("s.txt", "замок зам+ок\n"); val disk = File(tmp.root, "userreplace.bin")
        val seen = ArrayList<Int>()   // готовое с диска - сразу 100
        fun get(build: Long = 1) = seen.clear().let { DictCache.forget(); DictCache.replacements(listOf(system, own), { seen += it }, listOf(stress), disk = disk, build = build) }
        val fresh = get(); assertTrue(seen.toString(), seen.size > 1); val stored = get(); assertEquals(listOf(100), seen)
        val texts = listOf("Старый замок, туника и Ворон. ворон 5 коп. и бита", "Мир, труд, мусор, д’Артаньян и слово77 дело.", "", "Нет ничего") +
            system.readLines().filterIndexed { i, l -> i % 40 == 0 && "=" in l }.map { "Он сказал " + it.substringBefore("=").trim() + ". Потом." }
        var hits = 0
        for (t in texts) {
            val a = Replacements.Trace(t); val b = Replacements.Trace(t); val r = fresh.apply(t, a); assertEquals(t, r, stored.apply(t, b)); if (r != t) hits++
            assertEquals(t, a.hits.map { Triple(it.key, it.from, it.to) }, b.hits.map { Triple(it.key, it.from, it.to) })
        }
        assertTrue("срабатываний $hits из ${texts.size}", hits > 100)
        val good = disk.readBytes()
        for (bad in listOf(good.copyOf(good.size / 2), ByteArray(0), ByteArray(40) { -1 }, good.copyOf().also { it[good.size / 3] = (it[good.size / 3] + 1).toByte() }, good + 0)) {
            disk.writeBytes(bad); assertEquals("тун+ика", get().apply("туника")); assertTrue("разобрано заново", seen.size > 1); assertArrayEquals("и записано", good, disk.readBytes())
        }
        get(build = 2); assertTrue(seen.size > 1)
        own.appendText("\nкот = к+от"); assertEquals("к+от", get(2).apply("кот"))
    }
    @Test fun emptyReplacementsFromDisk() {
        val disk = File(tmp.root, "none.bin"); repeat(2) { DictCache.forget(); assertEquals("кот", DictCache.replacements(emptyList(), disk = disk).apply("кот")) }; assertTrue(disk.exists())
    }

    @Test fun ownWordsWithoutRegex() {
        assertEquals(listOf("кот", "кому-то", "2й"), listOf("Кот", "\$кому-то", "2й").map(DictCache::oneWord))
        for (k in listOf("", "-", "-то", "кто-", "а--б", "два слова", "~x", "кот.")) assertNull(k, DictCache.oneWord(k))
        val user = setOf("кот", "кому-то")
        for (l in listOf("кот = к+от", "рыжий Кот. = р+ыжий", "кому-то = к+омуто", "кот-баюн = к+от")) assertFalse(l, DictCache.keeps(l, user))
        for (l in listOf("котик = к+отик", "в кому = в к+ому", "~кот = к+от", "# кот")) assertTrue(l, DictCache.keeps(l, user))
    }

    @Test fun warmReportsProgressAndDone() {
        val a = file("a.txt", (1..5000).joinToString("\n") { "слово$it = сл+ово$it" })
        val seen = ArrayList<Int>()
        var done = false
        DictCache.warm(listOf(a), Dicts.Kind.REPLACE, { seen += it }, { done = true }).join()
        assertTrue(done)
        assertTrue(seen.toString(), seen.isNotEmpty() && seen.last() == 100 && seen == seen.sorted())
        assertEquals("сл+ово7", DictCache.replacements(listOf(a)).apply("слово7"))
    }
}
