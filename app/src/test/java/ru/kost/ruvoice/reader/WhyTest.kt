package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.reader.Source.Who
import ru.kost.ruvoice.text.BeLayer
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.StressModels

class WhyTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Ударение на первую гласную, омограф - второй вариант. */
    private val models = object : StressModels {
        override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) })
        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
    }
    private fun para(t: String, start: Int = 0) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), start)
    private fun doc(p: Para) = BookDoc("", "", "ru", listOf(Chapter("", listOf(p))), emptyMap(), null)
    private fun why(replace: List<String> = emptyList(), dict: Map<String, String> = emptyMap(), names: Map<String, String> = emptyMap(), rules: Rules = Rules()) =
        Why(d, models, dict, Replacements.parse(replace), rules, names = names)
    private fun Why.ask(t: String, word: String, edits: List<ParaEdit> = emptyList(), skips: List<SkipRule> = emptyList()): Reason {
        val p = para(t); val i = t.indexOf(word)
        return word(TtsTexts.build(p, 0, doc(p), false, edits, "", "", "", skips = skips), Pronounce.at(p, edits), i, i + word.length)
    }
    private fun check(said: String?, by: List<Source>, r: Reason) { assertEquals(said, r.said); assertEquals(by, r.from) }
    private fun check(said: String?, by: Who, r: Reason) = check(said, listOf(Source(by)), r)
    private fun replace(key: String) = listOf(Source(Who.ROW, Dicts.Kind.REPLACE, key))
    private fun stress(key: String) = listOf(Source(Who.ROW, Dicts.Kind.STRESS, key))

    @Test fun engineTellsWhoDecided() {
        check("ег+о", Who.WORDS, why().ask("Вот его дом.", "его"))
        check("б+армаглот", Who.NEURAL, why().ask("Вот бармаглот.", "бармаглот"))
        check("ёлка".replace("ё", "+ё"), Who.RULE, why().ask("Вот ёлка.", "ёлка"))
        check("бармагл+от", Who.BOOK, why().ask("Вот бармагло\u0301т.", "бармагло\u0301т"))
        val homo = why().ask("Там замок.", "замок"); assertEquals(d.homodict.getValue("замок").sorted()[1], homo.said); assertEquals(listOf(Source(Who.NEURAL)), homo.from)
        check("бармагл+от", Who.BOOK, why(names = mapOf("бармаглот" to "бармагл+от")).ask("Вот Бармаглот.", "Бармаглот"))
    }

    @Test fun ownListsAndEdits() {
        check("бармагл+от", stress("бармаглот"), why(dict = mapOf("бармаглот" to "бармагл+от")).ask("Вот бармаглот.", "бармаглот"))
        // ударение поставила фраза, соседнее слово в ней прежнее: о нем решала нейросеть
        val phrase = why(listOf("Злой бармаглот = злой бармагл+от"), mapOf("бармаглот" to "б+армаглот"))
        check("бармагл+от", replace("злой бармаглот"), phrase.ask("Это злой бармаглот.", "бармаглот"))
        assertNotEquals(Who.ROW, phrase.ask("Это злой бармаглот.", "злой").from.single().by)
        // замена другими словами показывает их все
        val r = why(listOf("тулу = тульский завод")).ask("Вот тулу строят.", "тулу")
        assertEquals("тульский завод", r.said!!.replace("+", "")); assertEquals(replace("тулу"), r.from)
        check("", replace("бармаглот"), why(listOf("бармаглот = ")).ask("Вот бармаглот тут.", "бармаглот"))
        // правка книги сильнее всего, и свой словарь о ней не говорит
        val edit = listOf(ParaEdit(0, 4, 13, "бармагл+от", "бармаглот"))
        check("бармагл+от", Who.EDIT, why(dict = mapOf("бармаглот" to "б+армаглот")).ask("Вот бармаглот.", "бармаглот", edit))
        check("", Who.EDIT, why().ask("Вот бармаглот.", "бармаглот", listOf(edit[0].copy(replacement = ""))))
        check("", Who.SKIP, why().ask("Вот (бармаглот) тут.", "бармаглот", skips = listOf(SkipRule.Brackets(false))))
    }

    /** Одинаковые слова в разных предложениях не путаются, цифры и сокращения рядом не сдвигают, а сами - правила движка. */
    @Test fun rightPlace() {
        val t = "Был 1812 г. и замок. Замок, т. е. запор, а не замок! Вот."
        val w = why(listOf("не замок = не з+амок"))
        val p = para(t); val tts = TtsTexts.build(p, 0, doc(p), false, emptyList(), "", "", ""); val last = t.lastIndexOf("замок")
        check("з+амок", replace("не замок"), w.word(tts, emptyList(), last, last + 5))
        check(d.homodict.getValue("замок").sorted()[1], Who.NEURAL, w.word(tts, emptyList(), t.indexOf("замок"), t.indexOf("замок") + 5))
        val year = w.ask(t, "г"); assertEquals(listOf(Source(Who.RULE)), year.from); assertTrue(year.said!!, "год" in year.said!!.replace("+", ""))
    }

    @Test fun belarusian() {
        val w = Why(d, models, mapOf("абява" to "аб+ява"), Replacements.parse(emptyList()), Rules(), BeLayer, TestData.cisAllowed)
        check("б+армаглот", Who.NEURAL, w.ask("Вось бармаглот.", "бармаглот"))
        assertEquals(stress("абява"), w.ask("Вось аб'ява тут.", "аб'ява").from)
        val p = para("Вось аб\u2019ява тут."); val f = w.fixes(p, TtsTexts.build(p, 0, doc(p), false, emptyList(), "", "", ""), emptyList()).single()
        assertEquals("абява", f.key); assertEquals("аб\u2019ява", p.text.substring(f.from, f.to))
    }

    /** Запись о том, кто сработал, чтения не меняет. */
    @Test fun tracingChangesNothing() {
        val r = Replacements.parse(listOf("за*к = з+а*к", "~(\\d+) кг = $1 килограмм", "старый замок = крепость", "\$Ворон = Вор+он", "ну = ", "~крепость на = форт на"))
        for (t in listOf("  Старый замок на  горе, Ворон и ворон.", "Ну 5 кг, ну и замок. Ну!", "\u0130стария замка", "")) {
            val trace = Replacements.Trace(t); val out = r.apply(t, trace)
            assertEquals(r.apply(t), out)
            for (i in out.indices) assertTrue(trace.from(i) in 0..trace.to(i) && trace.to(i) <= t.length)
        }
        val t = "Старый замок на горе."; val trace = Replacements.Trace(t)
        assertEquals("форт на горе.", r.apply(t, trace))
        assertEquals("горе", t.substring(trace.from(8), trace.to(11)))
        assertEquals("вторая замена поверх первой: обе с местом в книге", listOf(0 to 12, 0 to 15), trace.hits.map { it.from to it.to })
    }

    /** Омографы абзаца находятся в тексте книги: и где решила сеть, и где фраза списка, и под мягким переносом; абзац считается один раз. */
    @Test fun homographs() {
        var runs = 0
        val counting = object : StressModels by models { override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = models.homo(ids, starts, ends).also { runs++ } }
        val w = Why(d, counting, emptyMap(), Replacements.parse(listOf("средневековый замок = средневековый з+амок")), Rules())
        val t = "Дверной замок щёлкнул, а средневековый за\u00ADмок устоял. Замок-музей."; val p = para(t)
        val found = w.homos(t); assertEquals(listOf("замок", "за\u00ADмок", "Замок-музей"), found.map { t.substring(it) })
        val r = w.Reading(TtsTexts.build(p, 0, doc(p), false, emptyList(), "", "", ""))
        val first = w.word(r, emptyList(), found[0].first, found[0].last + 1); val n = runs
        assertEquals("зам+ок", first.said); assertEquals("з+амок", w.word(r, emptyList(), found[1].first, found[1].last + 1).said)
        assertEquals("предложение сеть слышит один раз", n, runs)
        assertEquals(emptyList<IntRange>(), w.homos("Кот пил чай."))
        assertEquals("чужой язык", emptyList<IntRange>(), Why(d, models, emptyMap(), Replacements.parse(emptyList()), Rules(), BeLayer, TestData.cisAllowed).homos(t))
    }

    /** Сверху слово, которое читается и так и так; его предложения с разным чтением чередуются. */
    @Test fun homographsSideBySide() {
        fun h(word: String, at: Int, said: String?) = Homo(word, at, at + 5, said, at..at + 9)
        val all = HomoWord.of(listOf(h("дома", 0, "дом+а"), h("дома", 10, "дом+а"), h("замок", 20, "зам+ок"), h("замок", 30, "зам+ок"), h("дома", 40, "дом+а"), h("дома", 50, "дом+а"), h("замок", 60, "з+амок"), h("духи", 70, null)))
        assertEquals(listOf("замок", "дома", "духи"), all.map { it.word })
        assertEquals(listOf("зам+ок" to 2, "з+амок" to 1), all[0].readings); assertEquals(listOf(20, 60, 30), all[0].places.map { it.at })
        assertEquals(emptyList<HomoWord>(), HomoWord.of(emptyList()))
    }

    @Test fun countAndPlaces() {
        val a = para("Кот и скот. Кот, который бармаглот."); val b = para("Котел кипит, злой бармаглот. (Кот)", 100)
        val w = why(listOf("кот* = к+от*", "злой бармаглот = злой бармагл+от"), mapOf("бармаглот" to "бармагл+от", "кипит" to "кип+ит"))
        val edits = listOf(ParaEdit(ParaEdit.BOOK, 0, 0, "", "скот"))
        val tally = FixTally()
        for (p in listOf(a, b)) tally.add(p, w.fixes(p, TtsTexts.build(p, 0, doc(p), false, edits, "", "", ""), Pronounce.at(p, edits)))
        val f = tmp.newFolder(); val own = Dicts.file(f, Dicts.Kind.REPLACE, "Мой"); own.parentFile!!.mkdirs(); own.writeText("кот* = нет\nКот* = к+от*\nзлой бармаглот = злой бармагл+от")
        val words = Dicts.file(f, Dicts.Kind.STRESS, "Мой"); words.parentFile!!.mkdirs(); words.writeText("Бармаглот бармагл+от")
        val all = tally.result { k, keys -> DictRow.find(k, listOf(if (k == Dicts.Kind.STRESS) words else own), keys, ru.kost.ruvoice.text.Layers.RU) }
        assertEquals("системное \"кипит\" не считается, из одинаковых строк сработала последняя",
            listOf("Кот* = к+от*" to 5, "" to 1, "Бармаглот бармагл+от" to 1, "злой бармаглот = злой бармагл+от" to 1), all.map { it.row?.line.orEmpty() to it.n })
        assertEquals(listOf(0, 12, 17, 100, 130), all[0].at); assertEquals("скот = ", all[1].edit)
        // изменилось только слово с ударением, а не вся фраза
        assertEquals(100 + b.text.indexOf("бармаглот"), all[3].at[0])
    }

    /** Соперники "замка": первым всегда тот, кого читает движок; системный читается один раз на вопрос. */
    @Test fun rivalsInOrderOfStrength() {
        val root = tmp.newFolder(); val stress = Dicts.Kind.STRESS; val off = HashSet<String>(); var asked = 0
        Dicts.dir(root, stress).mkdirs()
        fun put(name: String, text: String) = Dicts.file(root, stress, name).writeText(text)
        put(Dicts.SYSTEM, "берег б+ерег\nзамок з+амок\n"); put("Альфа", "Замок зам+ок\n"); put("Бета", "замок замо+к\nзамок з+амок\nзамок з+амок\n#off замок замок\n")
        fun files() = Dicts.files(root, stress).filter { Dicts.name(it) !in off }
        fun rows(key: String = "замок", kind: Dicts.Kind = stress) =
            Reason("", listOf(Source(Who.NEURAL), Source(Who.ROW, kind, key))).withRows(emptyList(), ru.kost.ruvoice.text.Layers.RU) { if (it == kind) { asked++; files() } else emptyList() }
        fun check(vararg want: String) {
            asked = 0; val r = rows(); val (neural, s) = r.from; assertEquals("файлы на вопрос", 1, asked)
            assertEquals(want.toList(), r.lists.map { "${it.list}: ${it.line}" }); assertEquals(r.lists[0], s.row)
            assertEquals("читается сильнейшая", DictCache.stress(files())["замок"], ru.kost.ruvoice.DictLines.parseStress(s.row!!.line)!!.second)
            assertEquals(Source(Who.NEURAL), neural)
        }
        check("Бета: замок з+амок", "Бета: замок замо+к", "Альфа: Замок зам+ок", "Системный: замок з+амок")
        assertTrue(Dicts.switchLine(root, stress, "Бета", "замок з+амок", false))
        check("Бета: замок замо+к", "Альфа: Замок зам+ок", "Системный: замок з+амок")
        off += "Бета"; check("Альфа: Замок зам+ок", "Системный: замок з+амок")
        off.clear(); assertTrue(Dicts.file(root, stress, "Альфа").renameTo(Dicts.file(root, stress, "Гамма")))
        check("Гамма: Замок зам+ок", "Бета: замок замо+к", "Системный: замок з+амок")
        off += listOf("Бета", "Гамма"); check("Системный: замок з+амок")
        // одинаковое регулярное выражение в двух списках - еще не спор
        off.clear(); put("Бета", "~за(мок) = з+а\$1\n"); put("Гамма", "~за(мок) = за\$1\n")
        rows("~за(мок)", Dicts.Kind.REPLACE).let { assertEquals("Гамма", it.from[1].row!!.list); assertTrue(it.lists.isEmpty()) }
    }

    /** Свою строку перебили замена, правка книги, фраза или регулярное выражение: она все равно названа. */
    @Test fun ownRowsThatLost() {
        val root = tmp.newFolder(); val off = HashSet<Pair<Dicts.Kind, String>>()
        for (k in Dicts.Kind.values()) Dicts.dir(root, k).mkdirs()
        fun put(kind: Dicts.Kind, name: String, text: String) = Dicts.file(root, kind, name).writeText(text)
        put(Dicts.Kind.STRESS, Dicts.SYSTEM, "замок замо+к\nстарый стар+ый\n"); put(Dicts.Kind.STRESS, "Мой", "замок зам+ок\nстарый ст+арый\nкому к+ому\nёлка ёлк+а\n")
        put(Dicts.Kind.STRESS, "Лишний", "замок замок+\n"); off += Dicts.Kind.STRESS to "Лишний"
        fun files(k: Dicts.Kind) = Dicts.files(root, k).filter { (k to Dicts.name(it)) !in off }
        fun ask(t: String, word: String, edits: List<ParaEdit> = emptyList()): Pair<Reason, List<String>> {
            val w = Why(d, models, DictCache.stress(files(Dicts.Kind.STRESS)), DictCache.replacements(files(Dicts.Kind.REPLACE), stress = files(Dicts.Kind.STRESS)), Rules())
            val at = t.indexOf(word); val p = Pronounce(para(t), at until at + word.length)
            val r = w.ask(t, word, edits).withRows(listOf(p.word) + p.parts, ru.kost.ruvoice.text.Layers.RU, ::files)
            return r to r.lists.map { (if (r.from.any { s -> s.row == it }) "* " else "") + "${it.list}: ${it.line}" }
        }
        // своя замена раньше своего ударения; системный ради проигравших не показан; выключенного списка нет
        put(Dicts.Kind.REPLACE, "Мой", "замок = з+амок\n\$Замок = Замо+к\n")
        ask("Вот замок.", "замок").let { (r, l) -> assertEquals("з+амок", r.said); assertEquals(listOf("* Мой: замок = з+амок", "Мой: замок зам+ок"), l) }
        // с учетом регистра - только это написание
        assertTrue("Мой: \$Замок = Замо+к" in ask("Вот Замок.", "Замок").second.map { it.removePrefix("* ") })
        // правка книги сильнее обеих
        ask("Вот замок.", "замок", listOf(ParaEdit(0, 4, 9, "замо+к", "замок"))).let { (r, l) ->
            assertEquals(listOf(Source(Who.EDIT)), r.from); assertEquals(listOf("Мой: замок = з+амок", "Мой: замок зам+ок"), l) }
        // фраза и regex: сам regex не назван, у места из двух слов - строки обоих
        put(Dicts.Kind.REPLACE, "Мой", "старый замок = старый з+амок\n")
        ask("Вот старый замок.", "замок").let { (r, l) -> assertEquals("з+амок", r.said); assertEquals(listOf("* Мой: старый замок = старый з+амок", "Мой: замок зам+ок"), l) }
        assertEquals(listOf("* Мой: старый замок = старый з+амок", "Мой: старый ст+арый", "Мой: замок зам+ок"), ask("Вот старый замок.", "старый замок").second)
        put(Dicts.Kind.REPLACE, "Мой", "~замо(к) = з+амо\$1\n")
        ask("Вот замок.", "замок").let { (r, l) -> assertEquals("Мой", r.from.single().row!!.list); assertEquals(listOf("Мой: замок зам+ок"), l) }
        // действует свое ударение - системное с тем же ключом видно, как и было
        put(Dicts.Kind.REPLACE, "Мой", "")
        assertEquals(listOf("* Мой: замок зам+ок", "Системный: замок замо+к"), ask("Вот замок.", "замок").second)
        // часть слова через дефис; "е" вместо "ё" - другое слово и для чтения
        assertTrue("Мой: кому к+ому" in ask("Дай кому-то.", "кому-то").second.map { it.removePrefix("* ") })
        assertEquals(emptyList<String>(), ask("Вот елка.", "елка").second); assertEquals(1, ask("Вот ёлка.", "ёлка").second.size)
        // апостроф в словах не русского языка ищется без него
        assertEquals(listOf("абява"), DictRow.keys(Dicts.Kind.STRESS, "Аб'ява", BeLayer).distinct())
    }

    /** Выключенная строка молчит, но лежит на месте и включается прежней. */
    @Test fun switchOff() {
        val root = tmp.newFolder(); val f = Dicts.file(root, Dicts.Kind.REPLACE, "Мой"); f.parentFile!!.mkdirs()
        val was = "# мои\nкот* = к+от*\r\n~(а) = \$1\n"; f.writeText(was)
        assertTrue(Dicts.switchLine(root, Dicts.Kind.REPLACE, "Мой", "кот* = к+от*", false))
        assertEquals("вот котел", Replacements.parse(f.readLines()).apply("вот котел"))
        assertTrue(f.readText().contains(Dicts.OFF + "кот* = к+от*"))
        assertFalse("уже выключена", Dicts.switchLine(root, Dicts.Kind.REPLACE, "Мой", "кот* = к+от*", false))
        assertTrue(Dicts.switchLine(root, Dicts.Kind.REPLACE, "Мой", "кот* = к+от*", true))
        assertEquals(was.replace("\r", ""), f.readText())
        assertFalse(Dicts.switchLine(root, Dicts.Kind.REPLACE, "Нет", "кот", false))
    }

    private companion object { val d = TestData.data() }
}
