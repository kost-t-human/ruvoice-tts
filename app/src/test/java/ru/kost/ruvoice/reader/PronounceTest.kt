package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.text.Replacements

class PronounceTest {
    private fun para(t: String, start: Int = 0) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), start)
    private fun at(t: String, word: String) = Pronounce(para(t), Pronounce.wordAt(t, t.indexOf(word))!!)

    @Test fun wordUnderFinger() {
        val t = "Кто-то снял старый за\u0301мок."
        assertEquals("Кто-то", at(t, "то ").word)
        assertEquals("замок", at(t, "мок").word)
        assertEquals("конец слова тоже слово", "снял", t.substring(Pronounce.wordAt(t, t.indexOf(" старый"))!!))
        assertNull(Pronounce.wordAt("Да  ... нет", 5))
    }

    /** «ё» латинской буквой и «й» из двух знаков: слово для словаря обычными буквами, а правку, записанную с латинской, книга не теряет. */
    @Test fun twinLettersInKey() {
        val t = "Мы не дожив\u00ebм сеи\u0306час."; val p = at(t, "дожив")
        assertEquals("доживём", p.word); assertEquals("сейчас", at(t, "сеи").word)
        for (key in listOf("доживём", "дожив\u00ebм")) assertEquals(key, 1, Pronounce.at(para(t), listOf(ParaEdit(ParaEdit.BOOK, 0, 0, "д+оживем", key))).size)
    }

    /** Фраза вокруг слова: [l] соседей слева и [r] справа. */
    private fun Pronounce.with(l: Int = 0, r: Int = 0, edits: List<ParaEdit> = emptyList()): Pronounce {
        var p = this
        repeat(l) { p += p.next(false, edits)!! }; repeat(r) { p += p.next(true, edits)!! }
        return p
    }

    /** Соседнее слово только через пробел или запятую: дальше уже другое предложение. */
    @Test fun neighbours() {
        assertEquals("Замок на", at("Старый Замок на горе.", "Замок").with(r = 1).word)
        assertEquals("замок, что", at("Старый замок,  что на горе.", "замок").with(r = 1).word)
        assertEquals("неразрывный пробел", "в замок", at("Вошел в\u00A0замок.", "замок").with(l = 1).word)
        val p = at("Он видел старый за\u00ADмок. На горе.", "\u00ADмок")
        assertNull("точка", p.next(true)); assertEquals("старый", p.next(false)!!.word)
        val all = p.with(l = 3); assertEquals("Он видел старый замок", all.word); assertNull("начало абзаца", all.next(false))
        assertEquals("видел старый замок", all.without(false)!!.word); assertEquals("Он видел старый", all.without(true)!!.word)
        assertNull("последнее не убирается", p.without(true)); assertNull(p.without(false))
        val alone = at("Гора. Замок. Река.", "Замок"); assertNull(alone.next(true)); assertNull(alone.next(false))
        val long = at("раз два три четыре пять шесть семь", "два").with(r = 4)
        assertEquals("шесть слов - предел", 6, long.with(l = 1).parts.size); assertNull(long.with(l = 1).next(true))
        assertEquals("составное - одно слово", listOf("Кто-то", "снял"), at("Кто-то снял замок", "Кто").with(r = 1).parts)
    }

    @Test fun lines() {
        val t = "Старый Замок на горе, замок у реки."; val p = at(t, "Замок"); val s = p.stressed(3)
        assertEquals(Dicts.Kind.STRESS to "замок зам+ок", p.line(s))
        assertEquals(Dicts.Kind.REPLACE to "замок = крепость", p.line("крепость"))
        assertEquals(Dicts.Kind.REPLACE to "замок = ", p.line(""))
        assertEquals("одни заглавные - не ударение", "МИР", Pronounce.value("мир", "МИР")); assertEquals("м+ир", Pronounce.value("мир", "М+ир"))
        assertEquals("ё - уже не ударение", Dicts.Kind.REPLACE, at("Все ушли", "Все").line("вс+ё").first)
        val f = p.with(l = 1); val both = f.say(listOf(f.stressed(4, 0), f.stressed(3, 1)))
        assertEquals("Стар+ый Зам+ок", both); assertEquals(Dicts.Kind.REPLACE to "старый замок = стар+ый зам+ок", f.line(both))
        fun read(l: String) = Replacements.parse(listOf(l)).apply(t)
        assertEquals("Стар+ый Зам+ок на горе, замок у реки.", read(f.line(both).second))
        assertEquals("на горе, замок у реки.", read(f.line("").second))
        assertEquals("Дворец на горе, замок у реки.", read(f.line("Дворец").second))
        assertEquals("Старый на горе, у реки.", read(p.line("").second))
        val c = at("Старый замок, что на горе.", "замок").with(r = 1)
        assertEquals("Старый зам+ок, что на горе.", Replacements.parse(listOf(c.line(c.say(listOf("зам+ок", "что"))).second)).apply("Старый замок, что на горе."))
        assertEquals("непрочитанное слово лишних знаков не оставляет", "что", c.say(listOf("", "что")))
    }

    /** Поле замены растет и убывает вместе с фразой, а написанное человеком остается. */
    @Test fun fieldFollowsPhrase() {
        val p = at("Он видел старый замок, что на горе.", "замок"); val l = p.next(false)!!; val r = p.next(true)!!
        assertEquals("старый замок", p.grow("замок", l, "старый", false)); assertEquals("замок, что", p.grow("замок", r, "что", true))
        assertEquals("старый крепость", p.grow("крепость ", l, "старый", false).trim())
        assertEquals("пусто - одно новое слово", "что", p.grow(" ", r, "что", true)); assertEquals("сосед молчит", "замок", p.grow("замок", l, "", false))
        assertEquals("замок", Pronounce.shrink("старый замок", "старый", false)); assertEquals("замок", Pronounce.shrink("замок, что", "что", true))
        assertEquals("тронутое не снимается", "древний замок", Pronounce.shrink("древний замок", "старый", false))
        assertEquals("край другого слова", "староста", Pronounce.shrink("староста", "стар", false)); assertEquals("нечто", Pronounce.shrink("нечто", "что", true))
    }

    /** Правка места: соседние целы, прежняя на том же слове заменена, в другом абзаце то же слово читается как было. */
    @Test fun editOfPlace() {
        val a = para("Замок на горе, замок у реки.", 100); val b = para("Замок.", 200)
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(a, b))), emptyMap(), null)
        val first = Pronounce(a, 0..4); val second = Pronounce(a, 15..19)
        var e = emptyList<ParaEdit>()
        fun put(p: Pronounce, say: String) { e = e - p.here(e).toSet() + p.edit(say) }
        put(first, "З+амок"); put(second, second.stressed(3)); put(first, first.stressed(3))
        assertEquals(2, e.size)
        fun read(p: Para, edits: List<ParaEdit>) = TtsTexts.build(p, 0, doc, false, edits, "", "", "").text
        assertEquals("Зам+ок на горе, зам+ок у реки.", read(a, e)); assertEquals("Замок.", read(b, e))
        // фраза поверх правки слова в ней: прежняя уходит, соседняя такая же цела, "Отменить" возвращает
        val before = e; val f = second.with(l = 1, edits = e)
        assertEquals("горе, замок", f.word); assertEquals(listOf(null, "зам+ок"), f.read(e)); assertEquals(listOf(before[0]), f.here(e))
        put(f, "горе, крепость"); assertEquals("Зам+ок на горе, крепость у реки.", read(a, e)); assertEquals(2, e.size)
        // слово внутри прежней фразы открывается вместе с ней; сосед из нее приходит целиком
        assertEquals("горе, замок", second.over(e).word); assertEquals("чтение фразы на слова не делится", listOf(null, null), second.over(e).read(e))
        assertEquals("на горе, замок", Pronounce(a, 6..7).with(r = 1, edits = e).word)
        put(second.over(e), "г+оре, зам+ок"); assertEquals(listOf("г+оре", "зам+ок"), second.over(e).read(e))
        assertEquals("длинная прежняя фраза не влезла", null, at("а б в г д е ж", "а").let { q -> q.next(true, listOf(ParaEdit(0, 2, 13, "x"))) })
    }

    /** Слово уже исправленной фразы убрали и вернули, с обеих сторон: фраза та же, а сосед - само слово. */
    @Test fun dropAndReturn() {
        val t = "Он видел старый замок на горе."; val p = at(t, "старый").with(r = 1); val e = listOf(p.edit("стар+ый зам+ок"))
        for (after in listOf(false, true)) {
            val less = p.without(after)!!; val n = less.next(after, e)!!
            assertEquals(if (after) "замок" else "старый", n.word); assertEquals(p.range, (less + n).range); assertEquals("старый замок", (less + n).word)
            assertEquals(listOf(if (after) "зам+ок" else "стар+ый"), n.read(e))
        }
        assertEquals("чужая фраза приходит целиком", "старый замок", at(t, "видел").next(true, e)!!.word)
    }

    /** Чтение, которое на слова не делится, одному слову не приписать; пустое - не читается каждое. */
    @Test fun wholeReadingIsNotOneWord() {
        val t = "Он видел старый замок на горе."; val p = at(t, "старый").with(r = 1)
        val e = listOf(p.edit("крепость")); assertEquals(listOf(null), p.without(false)!!.read(e)); assertEquals(listOf(null, null), p.read(e))
        assertEquals(listOf(""), p.without(false)!!.read(listOf(p.edit(""))))
        assertEquals(listOf("крепость"), p.without(false)!!.read(listOf(p.without(false)!!.edit("крепость"))))
    }

    /** Новая правка задела прежнюю фразу: остаток, который делится на слова, живет дальше, о другом известно до записи. */
    @Test fun restOfOldPhrase() {
        val t = "Он видел старый замок на горе."; val old = at(t, "старый").with(l = 1, r = 1); val word = old.without(false)!!.without(false)!!
        val e = listOf(old.edit("в+идел стар+ый зам+ок")); val other = ParaEdit(500, 0, 2, "x")
        fun read(l: List<ParaEdit>) = TtsTexts.build(old.para, 0, doc(old.para), false, l, "", "", "").text
        val after = word.put(e + other, listOf(word.edit("крепость")))
        assertEquals("Он в+идел стар+ый крепость на горе.", read(after)); assertEquals("одна правка на остаток", 3, after.size); assertTrue(other in after)
        val mid = old.without(false)!!.without(true)!!   // середина: остатки с обеих сторон
        assertEquals("Он в+идел древний зам+ок на горе.", read(mid.put(e, listOf(mid.edit("древний")))))
        assertEquals("список: место свободно", "Он в+идел стар+ый замок на горе.", read(word.put(e, emptyList())))
        assertNull(word.lost(e)); assertNull("вся фраза - терять нечего", old.lost(listOf(old.edit("крепость"))))
        val whole = listOf(old.edit("увидел крепость")); assertEquals(whole[0], word.lost(whole)); assertEquals("Он видел старый дом на горе.", read(word.put(whole, listOf(word.edit("дом")))))
        assertEquals("обычное слово правки не требует", 1, word.put(listOf(old.edit("видел старый зам+ок")), listOf(word.edit("дом"))).size)
        assertEquals("свой текст: слов в книгах нет", listOf("", ""), word.put(listOf(old.edit("в+идел стар+ый зам+ок").copy(word = "")), listOf(word.edit("дом").copy(word = ""))).map { it.word })
        // отмена
        val wide = word.over(e); assertEquals(old.range, wide.range)
        assertEquals("пропуск остается пропуском", "Он дом на горе.", read(word.put(listOf(old.edit("")), listOf(word.edit("дом")))).replace(Regex(" +"), " "))
    }

    /** "Только в этой книге": каждое такое слово, с большой буквы тоже; место со своей правкой и другое слово целы. */
    @Test fun editOfBook() {
        val a = para("Замок на горе, за\u0301мок у реки. Замочек. Старый\u00A0замок, что стоял.", 100); val b = para("В замке. Не замок.", 200)
        val d = doc(a, b); fun read(p: Para, e: List<ParaEdit>) = TtsTexts.build(p, 0, d, false, e, "", "", "").text
        val first = Pronounce(a, 0..4); val second = Pronounce.wordAt(a.text, 15)!!.let { Pronounce(a, it) }
        val e = second.save(emptyList(), "зам+ок", Pronounce.Scope.BOOK)
        assertEquals(1, e.size); assertTrue(e[0].whole)
        assertEquals("Зам+ок на горе, зам+ок у реки. Замочек. Старый\u00A0зам+ок, что стоял.", read(a, e)); assertEquals("В замке. Не зам+ок.", read(b, e))
        assertEquals("окно открывается на действующей правке", listOf("Зам+ок"), first.read(Pronounce.at(a, e)))
        val here = first.save(e, "Дворец", Pronounce.Scope.PARA)
        assertEquals("Дворец на горе, зам+ок у реки. Замочек. Старый\u00A0зам+ок, что стоял.", read(a, here))
        // новая для всей книги заменяет прежнюю, а место с заменой становится как все
        val again = first.save(here, "крепость", Pronounce.Scope.BOOK); assertEquals(1, again.size)
        assertEquals("Крепость на горе, крепость у реки. Замочек. Старый\u00A0крепость, что стоял.", read(a, again))
        assertEquals("во всех книгах: правка этой ее не глушит", emptyList<ParaEdit>(), first.save(again, "з+амок", Pronounce.Scope.ALL))
        assertEquals("не читать", "В замке. Не .", read(b, first.save(e, "", Pronounce.Scope.BOOK)))
    }

    /** Фраза на всю книгу сильнее слова из нее; то, что записывают здесь, здесь слышно всегда, а фраза в других местах цела. */
    @Test fun phraseOfBook() {
        val a = para("Старый замок на горе. Старый. Замок.", 100); val b = para("Он видел старый  замок, старый, замок.", 200)
        val d = doc(a, b); fun read(p: Para, e: List<ParaEdit>) = TtsTexts.build(p, 0, d, false, e, "", "", "").text
        val f = Pronounce(a, 0..11); val word = f.without(false)!!
        val e = f.save(word.save(emptyList(), "дворец", Pronounce.Scope.BOOK), "Стар+ый з+амок", Pronounce.Scope.BOOK)
        assertEquals("Стар+ый З+амок".lowercase(), read(a, e).substringBefore(" на").lowercase()); assertEquals("Он видел стар+ый з+амок, старый, дворец.", read(b, e))
        for (s in Pronounce.Scope.values()) {
            val n = word.save(listOf(f.edit("крепость", Pronounce.Scope.BOOK)), "зам+ок", s)
            assertTrue("$s ${read(a, n)}", read(a, n).startsWith("Старый зам+ок на горе.")); assertTrue(read(b, n), "видел крепость" in read(b, n))
        }
        assertEquals("о пропаже известно", "крепость", word.lost(Pronounce.at(a, listOf(f.edit("крепость", Pronounce.Scope.BOOK))))?.replacement?.lowercase())
    }

    /** "Убрать правку": сначала своя у места, потом у книги. */
    @Test fun removeEdit() {
        val a = para("Старый замок. Замок.", 100); val p = Pronounce(a, 7..11); val f = Pronounce(a, 0..11); val other = ParaEdit(500, 0, 2, "x")
        val whole = p.save(listOf(other), "зам+ок", Pronounce.Scope.BOOK); val both = p.save(whole, "дом", Pronounce.Scope.PARA)
        assertEquals(whole, p.remove(both)); assertEquals(listOf(other), p.remove(whole)); assertEquals(listOf(other), p.remove(listOf(other)))
        val phrase = f.save(whole, "Стар+ый замок", Pronounce.Scope.BOOK); assertEquals("фразу, а не слово из нее", whole, f.remove(phrase))
    }

    /** Прежняя правка была ударением, а в поле само слово: убывает и оно. */
    @Test fun fieldShrinksAfterStress() {
        val p = at("Он видел старый замок.", "старый").with(r = 1); val e = listOf(p.edit("стар+ый зам+ок"))
        assertEquals("замок", p.shrink("старый замок", false, e)); assertEquals("зам+ок", p.shrink("стар+ый зам+ок", false, e))
        assertEquals("старый", p.shrink("старый замок", true, e)); assertEquals("тронутое", "древний замок", p.shrink("древний замок", false, e))
    }

    @Test fun chipOfReading() {
        assertEquals(3, Pronounce.vowel("Зам+ок", "замок")); assertEquals(0, Pronounce.vowel("+ёлка", "ёлка"))
        for (x in listOf("замок", "крепость", "", "т+ёмно-с+иний")) assertNull(x, Pronounce.vowel(x, x.replace("+", "")))
        assertNull(Pronounce.vowel("вс+ё", "все"))
    }

    /** Мягкий перенос и апостроф книги: слово целое, и строка списка его находит. */
    @Test fun softHyphenAndApostrophe() {
        val p = at("Старый за\u00ADмок на горе.", "\u00ADмок"); assertEquals("замок", p.word)
        fun read(p: Pronounce, l: String) = Replacements.parse(listOf(l)).apply(TtsTexts.build(p.para, 0, doc(p.para), false, emptyList(), "", "", "").text)
        assertEquals("Старый зам+ок на горе.", read(p, p.with(r = 1).let { it.line(it.say(listOf(it.stressed(3), "на"))) }.second))
        val d = at("Вошел Д\u2019Артаньян и сел.", "Артаньян"); assertEquals("Д'Артаньян", d.word)
        val (kind, line) = d.line(d.stressed(8))
        assertEquals("ударения слово с апострофом не найдут", Dicts.Kind.REPLACE, kind)
        assertEquals("Вошел Д\u2019Артань+ян и сел.", read(d, line))
        assertEquals("Вошел дартаньян и сел.", read(d, "д'артаньян = дартаньян"))
    }

    /** Перенос или ударение отдельно, между пробелами, - не слово: ключ вышел бы пустым. */
    @Test fun markWithoutLetterIsNoWord() {
        val t = "Старый \u00AD замок \u0301 стоял -\u00AD да."
        assertEquals(listOf("Старый", "замок", "стоял", "да"), Pronounce.WORD.findAll(t).map { it.value }.toList())
        assertNull(Pronounce.wordAt(t, 8))
        val p = at(t, "замок"); assertNull("через ударение без буквы соседа нет", p.next(true)); assertNull(p.next(false))
        assertNull("строка без ключа ничего не роняет", PronounceCheck(p, doc(p.para), emptyList(), emptySet(), emptyList(), emptyList()).blocker(Dicts.Kind.REPLACE, " = ", ""))
    }

    /** Сосед в замене остается, как в книге: "США", а не "сша". */
    @Test fun neighbourKeepsCase() {
        val p = at("В армии США служил.", "армии").with(r = 1)
        assertEquals("армии сша = войске США", p.line(p.say(listOf("войске", p.parts[1]))).second)
        assertEquals("армии сша = +армии сша", p.line(p.say(listOf("+армии", p.parts[1]))).second)
    }

    /** Звездочка вместо слова фразы: в ключе "*", а здесь стоит слово книги. Последнее слово и единственное ею не станут. */
    @Test fun starInPhrase() {
        val p = at("Он видел Старый ржавый замок, что стоял.", "Старый").with(r = 2)
        assertEquals("одно слово", emptySet<Int>(), at("Замок.", "Замок").let { it.star(0).stars }); assertFalse(at("Замок.", "Замок").canStar(0))
        val s = p.star(1); assertEquals("старый * замок", s.key); assertEquals("место книги прежнее", "Старый ржавый замок", s.word)
        assertTrue(s.canStar(0)); assertFalse("одни звездочки - любая фраза", s.star(0).canStar(2)); assertTrue("обратно можно", s.canStar(1)); assertEquals("старый ржавый замок", s.star(1).key)
        assertEquals("* замок", s.without(false)!!.key); assertEquals("без опоры - снова слово", "ржавый", s.without(false)!!.without(true)!!.key)
        assertEquals("старый * замок, что", (s + s.next(true)!!).key)
        assertEquals(Dicts.Kind.REPLACE to "старый * замок = старый * з+амок", s.line("Старый * з+амок")); assertEquals(Dicts.Kind.REPLACE to "старый * замок = ", s.line(""))
        assertEquals("старый * замок", s.edit("x", Pronounce.Scope.BOOK).word)
        assertEquals("Старый ржавый з+амок", s.edit("Старый * з+амок").replacement); assertEquals("крепость", s.fill("крепость"))
        assertEquals("край остается своим словом", "крепость ржавый", p.without(true)!!.star(1).fill("крепость"))
        assertEquals("логическое ударение без звездочек в ключе", "*з+амок*", at("Замок.", "Замок").fill("*з+амок*"))
    }

    /** Поле замены вслед за звездочкой: слово на том же месте, сколько бы их ни было одинаковых; чужой текст не тронут. */
    @Test fun starInField() {
        val p = at("Старый ржавый замок.", "Старый").with(r = 2)
        assertEquals("Стар+ый * з+амок", p.swapped("Стар+ый рж+авый з+амок", 1)); assertEquals("тоже по счету", "Древний * дом", p.swapped("Древний медный дом", 1))
        assertEquals("слова нет", "крепость", p.swapped("крепость", 1)); assertEquals("найдено само", "сломанный *", p.swapped("сломанный з+амок", 2))
        assertEquals("Стар+ый ржавый з+амок", p.star(1).swapped("Стар+ый * з+амок", 1)); assertEquals("крепость", p.star(1).swapped("крепость", 1))
        assertEquals("какое из двух - не угадать", "и да", at("да и да", "да").with(r = 2).swapped("и да", 2))
        assertEquals("Старый", p.star(1).without(true)!!.shrink("Старый *", true, emptyList()))
    }

    /** Правка всей книги со звездочкой: подходит любое слово, оно и читается; точная фраза сильнее, снимается она целиком. */
    @Test fun starOfBook() {
        val a = para("Старый ржавый замок на горе. Старый, медный замок.", 100); val b = para("Он видел старый кованый  замок. Старый. Медный замок. Старый замок.", 200)
        val d = doc(a, b); fun read(p: Para, e: List<ParaEdit>) = TtsTexts.build(p, 0, d, false, e, "", "", "").text
        val plain = Pronounce(a, 0..18); val s = plain.star(1); val e = s.save(emptyList(), "Стар+ый * з+амок", Pronounce.Scope.BOOK)
        assertEquals(1, e.size)
        assertEquals("запятая - другая фраза", "Стар+ый ржавый з+амок на горе. Старый, медный замок.", read(a, e)); assertEquals("Он видел стар+ый кованый з+амок. Старый. Медный замок. Старый замок.", read(b, e))
        assertEquals("Крепость на горе.", read(a, s.save(emptyList(), "крепость", Pronounce.Scope.BOOK)).substringBefore(" Старый"))
        // открывают то же место в другом абзаце - звездочка на месте
        val again = at(b.text, "кованый").let { Pronounce(b, it.range) }.over(Pronounce.at(b, e)); val (q, say) = again.ofBook(e)!!
        assertEquals("старый * замок", q.key); assertEquals("Стар+ый * з+амок", say); assertEquals(emptyList<ParaEdit>(), q.remove(e))
        assertNull(plain.ofBook(emptyList()))
        val exact = plain.save(e, "дворец", Pronounce.Scope.BOOK); assertEquals(2, exact.size); assertEquals("Дворец на горе", read(a, exact).substringBefore('.')); assertTrue("кованый з+амок" in read(b, exact))
        val back = s.save(exact, "изба", Pronounce.Scope.BOOK); assertEquals("здесь слышно новое", "Изба на горе", read(a, back).substringBefore('.'))
        assertEquals("во всех книгах: правка этой ее не глушит", emptyList<ParaEdit>(), s.save(e, "з+амок", Pronounce.Scope.ALL))
        assertEquals("та же строка словаря", s.line("Стар+ый * з+амок"), Pronounce.line(e[0].word, e[0].replacement))
    }

    /** Строка со звездочкой: прозвучит ли, и кто ее заглушит. */
    @Test fun starBlockers() {
        val s = at("Старый ржавый замок. Старый медный замок.", "Старый").with(r = 2).star(1); val (kind, line) = s.line("старый * з+амок")
        fun by(vararg r: String) = PronounceCheck(s, doc(s.para), emptyList(), emptySet(), listOf(Dicts.MAIN to emptyList(), "Мои" to r.toList()), emptyList(), Dicts.MAIN).blocker(kind, line, "старый * з+амок")
        assertNull(by()); assertEquals("старый ржавый замок", by("старый ржавый замок = крепость"))
    }

    private fun doc(vararg p: Para) = BookDoc("t", "a", "ru", listOf(Chapter("", p.toList())), emptyMap(), null)

    /** [right]: слово вместе с соседом справа. [r], [s] - списки по порядку: замены и ударения после "Основного". Как в [ru.kost.ruvoice.DictCache]. */
    private fun blocker(text: String, right: Boolean, say: String = "зам+ок", r: List<Pair<String, List<String>>> = emptyList(),
                        s: List<Pair<String, List<String>>> = emptyList(), user: Set<String> = emptySet(), word: String = "замок", edits: List<ParaEdit> = emptyList()): String? {
        val p = at(text, word).with(r = if (right) 1 else 0); val full = if (right) p.say(listOf(say, p.parts[1])) else say; val (kind, line) = p.line(full)
        val lists = if (r.any { it.first == Dicts.MAIN }) r else r.takeWhile { it.first == Dicts.SYSTEM } + (Dicts.MAIN to emptyList()) + r.dropWhile { it.first == Dicts.SYSTEM }
        return PronounceCheck(p, doc(p.para), edits, user, lists, s).blocker(kind, line, full)
    }

    /** Строка ляжет в другой свой список: что прочитано до него, ее не заглушит, а поздний заглушит. */
    @Test fun blockersOfChosenList() {
        val p = at("Щелкнет замок на двери.", "замок")
        fun by(into: String) = PronounceCheck(p, doc(p.para), emptyList(), emptySet(), listOf(Dicts.MAIN to listOf("замок = крепость"), "Мои" to emptyList()), emptyList(), into).blocker(Dicts.Kind.REPLACE, "замок = изба", "изба")
        assertNull(by("Мои"))
        val q = PronounceCheck(p, doc(p.para), emptyList(), emptySet(), listOf(Dicts.MAIN to emptyList(), "Мои" to listOf("замок = крепость")), emptyList(), Dicts.MAIN)
        assertEquals("замок", q.blocker(Dicts.Kind.REPLACE, "замок = изба", "изба"))
    }

    /** Правка всей книги становится той же строкой словаря, что и запись сразу во все книги. */
    @Test fun lineOfBookEdit() {
        for ((right, say) in listOf(0 to "зам+ок", 0 to "крепость", 0 to "", 1 to "Щелкнет зам+ок")) {
            val p = at("Щелкнет замок на двери.", if (right == 0) "замок" else "Щелкнет").with(r = right); val e = p.edit(say, Pronounce.Scope.BOOK)
            assertEquals(p.line(say), Pronounce.line(e.word, e.replacement))
        }
    }

    /** Длиннее, позже, с "~" или из самой книги: чужое правило прозвучит вместо новой строки, и ключ его назван. */
    @Test fun blockers() {
        val all = false; val pair = true; val t = "Щелкнет замок на двери."
        val long = listOf(Dicts.SYSTEM to listOf("щелкнет замок = щелкнет з+амок", "мост = м+ост"))
        assertNull(blocker(t, pair)); assertNull(blocker(t, all)); assertNull(blocker(t, all, "крепость"))
        assertEquals("системная фраза длиннее своей", "щелкнет замок", blocker(t, pair, r = long))
        assertNull("то же чтение", blocker(t, pair, r = listOf(Dicts.SYSTEM to listOf("щелкнет замок = щелкнет зам+ок"))))
        assertNull("свое слово снимает системную фразу", blocker(t, all, r = long))
        assertEquals("из своего списка не снимает", "щелкнет замок", blocker(t, all, r = listOf("Имена" to listOf("щелкнет замок = щелкнет з+амок"))))
        assertEquals("~замок(?= на)", blocker(t, all, r = listOf(Dicts.SYSTEM to listOf("~замок(?= на) = з+амок"))))
        assertEquals("замок", blocker(t, all, "крепость", r = listOf("Поздний" to listOf("замок = изба"))))
        assertEquals("замена раньше ударения", "замок", blocker(t, all, r = listOf(Dicts.MAIN to listOf("замок = крепость"))))
        assertEquals("замок з+амок", blocker(t, all, s = listOf("Поздний" to listOf("замок з+амок"))))
        assertNull("поздний говорит то же", blocker(t, all, s = listOf("Поздний" to listOf("замок зам+ок"))))
        assertEquals("ударение автора", "", blocker("Щелкнет за\u0301мок на двери.", all, word = "за\u0301мок"))
        assertEquals("ударение автора внутри фразы", "", blocker("Щелкнет за\u0301мок на двери.", pair, word = "за\u0301мок"))
        // такая же фраза рядом закрыта
        assertEquals("щелкнет замок", blocker("Замок на реке. Щелкнет замок на двери.", pair, r = long, word = "замок на д"))
        // правило задевает такое же слово рядом, а это нет
        assertNull(blocker("Замок стоял. Щелкнет замок на двери.", pair, r = long, word = "Замок"))
        // просимое уже стоит в другом месте абзаца: здесь все равно прозвучит чужое
        val beast = listOf("Поздний" to listOf("кот = зверь"))
        assertEquals("кот", blocker("Кот увидел дом.", all, "дом", r = beast, word = "Кот"))
        assertEquals("кот", blocker("Дом. Кот увидел дом.", all, "дом", r = beast, word = "Кот"))
        assertNull("то же чтение", blocker("Кот увидел дом.", all, "дом", r = listOf("Поздний" to listOf("кот = дом")), word = "Кот"))
        assertNull("то же чтение через другое слово рядом", blocker("Кот увидел избу.", all, "дом", r = listOf("Поздний" to listOf("кот = дом", "избу = дом")), word = "Кот"))
        assertEquals("слово пришло из чужой замены рядом", "замок", blocker("Замок и дом.", all, r = listOf(Dicts.MAIN to listOf("замок = крепость", "дом = замок")), word = "Замок"))
        assertEquals("ударение другого такого же слова", "замок", blocker("Замок стоял. Зам+ок закрыт.", all, r = listOf(Dicts.MAIN to listOf("замок = крепость")), word = "Замок"))
    }
}
