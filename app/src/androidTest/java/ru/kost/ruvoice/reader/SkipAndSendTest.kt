package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.view.View
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.startsWith
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.text.Signs
import java.util.concurrent.CopyOnWriteArrayList

/** "Не читать такое", слово, фраза и закладки в другие программы: то, чего не видно без экрана и голоса. */
@RunWith(AndroidJUnit4::class)
class SkipAndSendTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val paras get() = PlayerService.doc!!.chapters[0].paras.drop(1)   // без заголовка
    private val site = "Сайт хороших книг"

    private fun reader(uri: android.net.Uri = file("s.fb2", fb2("Книга", listOf(listOf(site, "Старик (тихо) сел у печи. Кот уснул.", site, "Она ушла в сад.", site, "Стало темно.")))), test: (ActivityScenario<ReaderActivity>) -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
        sc.onActivity { a = it }
        waitFor("страница") { main { pv.page } != null }
        test(sc)
    }
    private fun press(para: Int, word: String) = main { pv.onLongPress!!(paras[para].start + paras[para].text.indexOf(word) + 1, pv.width / 2f, pv.height / 3f) }
    /** Меню слова: его видит чтец. */
    private fun menu(para: Int, word: String) = main { a.wordMenu(paras[para].start + paras[para].text.indexOf(word) + 1, pv.width / 2f, pv.height / 3f) }
    private fun node(text: String) = main { pv.nodeIds.first { pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(it)?.text?.toString()?.contains(text) == true } }
    private fun info(id: Int) = main { AccessibilityNodeInfoCompat.wrap(pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(id)!!) }
    private fun act(id: Int, action: Int) = assertTrue(main { pv.accessibilityNodeProvider!!.performAction(id, action, null) })
    private fun skips() = store.all().single().skips
    @After fun dropHook() { SynthJob.toModel = null }

    /** "Выделить текст": абзац целиком, и в нем выделяется любой кусок. */
    @Test fun selectsPartOfParagraph() = reader {
        menu(1, "Старик"); tapOn(withText(R.string.reader_select), isPlatformPopup())
        onView(withText(paras[1].text)).inRoot(isDialog()).check { v, _ -> assertTrue((v as android.widget.TextView).isTextSelectable) }
        tapOn(withText(R.string.close), isDialog())
    }

    @Test fun mutedLineAndBrackets() = reader {
        press(0, "хороших")
        chosen(a, R.string.reader_skip)
        tapOn(withText(ctx.resources.getQuantityString(R.plurals.reader_skip_line, 3, 3)), isDialog())
        waitFor("правило записано") { skips() == listOf(SkipRule.Line(site)) }
        waitFor("строка бледнее") { main { !pv.mutePath.isEmpty } }
        assertEquals(ctx.getString(R.string.reader_muted), info(node(site)).stateDescription?.toString())
        val kot = node("Старик")
        assertTrue("чтецу", info(kot).actionList.any { it.id == R.id.reader_skip }); assertFalse(info(node("Она")).actionList.any { it.id == R.id.reader_skip })
        act(kot, R.id.reader_skip)
        tapOn(withText(ctx.resources.getQuantityString(R.plurals.reader_skip_round, 1, 1)), isDialog())
        waitFor("второе") { skips().size == 2 && PlayerService.mute.size == 2 }

        // шаг назад не застревает на молчащей строке, вперед проходит мимо нее
        main { a.findViewById<View>(R.id.forward).performClick() }
        waitFor("вперед мимо строки") { now.offset == paras[1].start }
        repeat(2) { main { a.findViewById<View>(R.id.forward).performClick() } }
        waitFor("вперед через строку") { now.offset == paras[3].start }
        main { a.findViewById<View>(R.id.back).performClick() }
        waitFor("назад через строку") { now.offset == paras[1].start + paras[1].text.indexOf("Кот") }

        val sent = CopyOnWriteArrayList<String>(); SynthJob.toModel = { sent += it.lowercase().replace("+", "") }
        main { a.findViewById<View>(R.id.back).performClick(); a.findViewById<View>(R.id.play).performClick() }
        waitFor("дочитано до конца", 120_000) { now.offset >= paras[5].start }
        val said = sent.joinToString(" ")
        assertTrue(said, "старик" in said && "ушла" in said && "темно" in said); assertFalse(said, "сайт" in said || "тихо" in said)

        main { a.findViewById<View>(R.id.menu).performClick() }
        extras(); tapOn(withText(ctx.resources.getQuantityString(R.plurals.reader_skips, 2, 2)), isPlatformPopup())
        tapOn(withText(ctx.getString(R.string.reader_skipped_line, site)), isDialog())
        tapOn(withText(R.string.reader_skips_ok), isDialog())
        waitFor("строка вернулась") { skips() == listOf(SkipRule.Brackets(false)) && PlayerService.mute.size == 1 }
    }

    /** Книга с партиями: ходы словами сразу, "Числа и знаки" в настройках выключают их для этой книги и помнят. */
    @Test fun chessBookReadsMoves() {
        val game = "1. e4 e5 2. Кf3 Кc6 3. Сb5 a6 4. Сa4 Кf6 5. 0-0 Сe7 6. Лe1 b5 7. Сb3 d6 8. c3 0-0 9. h3 Кa5 10. Сc2 c5 11. d4 Фc7 " +
            "12. Кd2 Сb7 13. Кf1 Лc8 14. Сd3 d5 15. Кg3 f5 16. Кh4 g6 17. Кf3 Кe4 18. Фe2 Фd7 19. Сe3 Лd8 20. Лd1 Крh8 21. Фc2 Фc7"
        val sent = CopyOnWriteArrayList<String>()
        fun said() = sent.joinToString(" ")
        SynthJob.toModel = { sent += it.lowercase().replace("+", "") }
        reader(file("chess.fb2", fb2("Партии", listOf(listOf("Испанская партия.", game))))) {
            assertTrue(PlayerService.doc!!.chess)
            assertEquals(listOf(0, 9, 20), PlayerService.phrases(paras[1].start, paras[1].start + 25).map { it.first - paras[1].start })
            main { a.findViewById<View>(R.id.play).performClick() }
            waitFor("ход словами", 120_000) { "конь эф три" in said() }
            main { a.findViewById<View>(R.id.play).performClick() }; waitFor("пауза") { !now.playing }
            openSigns()
            tapOn(withText(R.string.signs_chess), isDialog())
            tapOn(withText(startsWith(ctx.getString(R.string.signs_chess_off))), isDialog())
            waitFor("выключено и записано") { store.all().single().signs == Signs(chess = Signs.CHESS_OFF) && PlayerService.signs.chess == Signs.CHESS_OFF }
            tapOn(withText(R.string.close), isDialog()); androidx.test.espresso.Espresso.pressBack(); waitFor("книга") { main { a.hasWindowFocus() } }
            sent.clear()
            main { a.findViewById<View>(R.id.play).performClick() }
            waitFor("дальше как раньше", 120_000) { said().isNotBlank() }
            Thread.sleep(3000); assertFalse(said(), "конь" in said() || "ход:" in said())
        }
    }

    /** "10:10" в обычной книге: выбор плеера, потом свой выбор книги - слышны со следующей фразы, место не уходит. */
    @Test fun signsAreHeardAtOnce() {
        val sent = CopyOnWriteArrayList<String>()
        fun said() = sent.joinToString(" ")
        SynthJob.toModel = { sent += it.lowercase().replace("+", "") }
        PlayerPrefs(ctx).signPairs = Signs.RATIO
        reader(file("pairs.fb2", fb2("Пары", listOf(List(30) { "Стояли долго, и на табло горело 10:10. Потом все разошлись по домам и легли спать." })))) {
            main { a.findViewById<View>(R.id.play).performClick() }
            waitFor("отношение", 120_000) { "десять к десяти" in said() }
            main { a.findViewById<View>(R.id.play).performClick() }; waitFor("пауза") { !now.playing }
            val at = now.offset
            openSigns()
            seen(withText(ctx.getString(R.string.signs_common, ctx.getString(R.string.signs_ratio).lowercase())), isDialog())
            tapOn(withText(R.string.signs_pairs), isDialog())
            tapOn(withText(startsWith(ctx.getString(R.string.signs_score))), isDialog())
            waitFor("записано") { store.all().single().signs == Signs(pair = Signs.SCORE) && PlayerService.signs.pair == Signs.SCORE }
            seen(withText(R.string.signs_score_eg), isDialog())
            tapOn(withText(R.string.close), isDialog()); androidx.test.espresso.Espresso.pressBack(); waitFor("книга") { main { a.hasWindowFocus() } }
            assertEquals("место", at, now.offset)
            sent.clear()
            main { a.findViewById<View>(R.id.play).performClick() }
            waitFor("счет", 120_000) { "десять десять" in said() }
            assertFalse(said(), "десять к десяти" in said())
        }
    }

    @Test fun wordPhraseAndMarksGoOut() = reader {
        val asked = CopyOnWriteArrayList<Intent>()
        val stop = object : Instrumentation.ActivityMonitor() {   // наружу ничего не открывается
            override fun onStartActivity(i: Intent): Instrumentation.ActivityResult { asked += i; return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) }
        }
        ins.addMonitor(stop)
        try {
            press(3, "сад")
            chosen(a, R.string.reader_lookup)
            // других программ для слова на телефоне может не быть, а словарь есть всегда: он в тестовом пакете
            waitFor("просьба о слове") { asked.isNotEmpty() }
            val i = asked.single()
            @Suppress("DEPRECATION") val all = listOf(i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: i) + i.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS).orEmpty().map { it as Intent }
            for (x in all) { assertEquals("$x", "сад", query(x)); assertFalse(x.component?.packageName == ctx.packageName) }
            assertEquals("словарь спрошен", 1, all.count { it.action == "colordict.intent.action.SEARCH" })
            asked.clear()

            act(node("Старик"), R.id.reader_copy)   // фраз две: чтец выбирает
            tapUntil("Кот уснул.")
            tapOn(withText(R.string.cancel), isDialog())

            store.update(store.all().single().uri) { it.copy(bookmarks = listOf(Place(paras[1].start + paras[1].text.indexOf("Кот"), 1, "Кот уснул."))) }
            main { a.findViewById<View>(R.id.contents).performClick() }
            waitFor("закладки прочитаны") { main { a.toc?.entry?.bookmarks?.size == 1 } }
            tapOn(withText(R.string.reader_tab_marks), isDialog())
            tapOn(withText(R.string.reader_marks_send), isDialog())
            waitFor("отправка") { asked.isNotEmpty() }
            val send = @Suppress("DEPRECATION") asked.single().getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals("Петров. Книга\n\nГлава 1\n\nСтарик (тихо) сел у печи.\nКот уснул.", send.getStringExtra(Intent.EXTRA_TEXT))
        } finally { ins.removeMonitor(stop) }
    }

    private fun query(i: Intent) = i.getStringExtra(Intent.EXTRA_PROCESS_TEXT) ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: i.getStringExtra("EXTRA_QUERY")

    /** "Словарь или переводчик": последний пункт вместо прежнего; слово уходит только по нажатию и во всех видах просьбы. */
    @Test fun wordAppsLastInMenu() {
        ReadingPrefs(ctx).wordApps = true
        reader {
            val asked = CopyOnWriteArrayList<Intent>()
            val stop = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(i: Intent): Instrumentation.ActivityResult { asked += i; return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) }
            }
            ins.addMonitor(stop)
            try {
                menu(3, "сад")
                val name = withText(R.string.reader_word_apps)
                waitFor("меню") { runCatching { onView(name).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }.isSuccess }
                onView(withText(R.string.reader_lookup)).inRoot(isPlatformPopup()).check { v, _ -> org.junit.Assert.assertNull("два пункта об одном", v) }
                onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.ListView::class.java)).inRoot(isPlatformPopup()).check { v, _ ->
                    val list = v as android.widget.ListView
                    assertEquals("последний", ctx.getString(R.string.reader_word_apps), (list.adapter.getItem(list.adapter.count - 1) as android.view.MenuItem).title.toString())
                }
                assertTrue("само не уходит", asked.isEmpty())
                tapOn(name, isPlatformPopup()); Thread.sleep(500)
                asked.firstOrNull()?.let { i ->
                    @Suppress("DEPRECATION") val all = listOf(i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: i) + i.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS).orEmpty().map { it as Intent }
                    for (x in all) assertEquals("$x", "сад", query(x))
                    println("просьбы: ${all.map { it.action }}")
                }
                assertEquals("чтецу", ctx.getString(R.string.reader_word_apps), info(node("сад")).actionList.single { it.id == R.id.reader_lookup }.label?.toString())
            } finally { ins.removeMonitor(stop) }
        }
    }

    /** Словарик: у книги без него пунктов нет; из меню книги - весь, из меню слова - сразу искомое, даже в другой форме. */
    @Test fun glossaryInMenusAndWindow() {
        fun shown(text: String) = waitFor("в окне '$text'") { runCatching { onView(androidx.test.espresso.matcher.ViewMatchers.withSubstring(text)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
        fun count(n: Int) = shown(ctx.resources.getQuantityString(R.plurals.reader_terms, n, n))
        reader {
            assertFalse("чтецу без словарика", info(node("Старик")).actionList.any { it.id == R.id.reader_term })
            press(3, "сад"); assertFalse("словарика в книге нет", offers(a, R.string.reader_term))
        }
        reader(file("g.epub", epub("<h1>Глава</h1><p>Старик подошёл к престолу.</p><dl epub:type=\"glossary\"><dt>Алтарь</dt><dd>Часть храма.</dd><dt>Престол</dt><dd>Стол посреди алтаря.</dd></dl>"))) { sc ->
            main { a.findViewById<View>(R.id.menu).performClick() }
            tapOn(withText(R.string.reader_glossary), isPlatformPopup())
            count(2); shown("Часть храма.")
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.query)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.replaceText("собака"))
            shown(ctx.getString(R.string.reader_terms_none))
            tapOn(withText(R.string.close), isDialog())
            press(0, "престолу"); chosen(a, R.string.reader_term)
            count(1); shown("Стол посреди алтаря.")
            sc.recreate(); sc.onActivity { a = it }; waitFor("после поворота") { main { pv.page } != null }
            assertTrue("чтецу", info(node("Старик")).actionList.any { it.id == R.id.reader_term })
        }
    }

    /** Сноски: у книги без них пункта нет; список из меню и из "О книге", касание ведет к метке; поиск по книге находит и в сноске. */
    @Test fun notesInMenusAndSearch() {
        fun substring(t: String) = androidx.test.espresso.matcher.ViewMatchers.withSubstring(t)
        fun shown(text: String) = waitFor("в окне '$text'") { runCatching { onView(substring(text)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
        fun extras() { main { a.findViewById<View>(R.id.menu).performClick() }; tapOn(withText(R.string.ps_more), isPlatformPopup()) }
        reader { extras(); assertTrue(runCatching { onView(withText(R.string.notes_title)).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }.isFailure) }
        val far = (1..60).joinToString("") { "<p>Абзац номер $it про старый сад и дорогу к нему через поле.</p>" }
        val book = file("notes.fb2", "<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook xmlns:l=\"http://www.w3.org/1999/xlink\"><description><title-info><book-title>Сноски</book-title><lang>ru</lang></title-info></description>" +
            "<body><section><title><p>Глава</p></title><p>Начало<a l:href=\"#n1\" type=\"note\">[1]</a>.</p>$far<p>Дальний край<a l:href=\"#n2\" type=\"note\">[2]</a>.</p></section></body>" +
            "<body name=\"notes\"><section id=\"n1\"><p>Первая про феномен.</p></section><section id=\"n2\"><p>Вторая про ноумен.</p></section></body></FictionBook>")
        reader(book) {
            val start = main { pv.page!!.startOffset }
            extras(); tapOn(withText(R.string.notes_title), isPlatformPopup())
            shown(ctx.resources.getQuantityString(R.plurals.notes_count, 2, 2)); shown("Первая про феномен.")
            tapOn(substring("Вторая про ноумен."), isDialog())
            val mark = ReaderRules.notes(PlayerService.doc!!, false).last().offset
            waitFor("у метки") { main { pv.page?.let { it.startOffset > start && mark in it.startOffset until it.endOffset } == true } }
            main { a.act(BookAct.ABOUT) }; tapOn(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.aboutNotes), isDialog()); shown("Вторая про ноумен.")
            tapOn(withText(R.string.close), isDialog())
            main { a.act(BookAct.FIND) }
            onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.query)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.replaceText("феномен"), androidx.test.espresso.action.ViewActions.closeSoftKeyboard())
            tapOn(withText(R.string.reader_search_ahead), isDialog())   // книга в начале: остальное по кнопке
            shown(ctx.getString(R.string.reader_hit_note, "").trim(',', ' ', '，'))
        }
    }

    /** Пока звучит "кавычки открываются", отмечен сам знак. */
    @Test fun quoteSignsAreHighlighted() {
        val prefs = ru.kost.ruvoice.Prefs(ctx); val was = prefs.rulesOff
        try {
            prefs.setRule("quote_note", true)
            reader(file("q.fb2", fb2("Книга", listOf(listOf("Он читал \u00ABДом\u00BB вслух до самой ночи."))))) {
                val seen = java.util.Collections.synchronizedSet(LinkedHashSet<String>()); val text = "Он читал \u00ABДом\u00BB вслух до самой ночи."
                main { a.findViewById<View>(R.id.play).performClick() }
                waitFor("оба знака", 120_000) {
                    now.let { n -> val p = ReaderRules.para(PlayerService.doc!!, n.offset); if (p.text == text && n.wordEnd > n.offset) seen += text.substring(n.offset - p.start, n.wordEnd - p.start) }
                    "\u00AB" in seen && "\u00BB" in seen
                }
                main { a.findViewById<View>(R.id.play).performClick() }
            }
        } finally { prefs.rulesOff = was }
    }

    /** Слово по знакам: книга встает и после окна читает дальше с того же места, таймер сна идет, правки книги прежние. */
    @Test fun signBySign() = reader(file("n.fb2", fb2("Книга", listOf(listOf("Прибор \u00ABА0-01\u00BB стоит в углу. " + paras(1, 9)[0], "Он молчит."))))) {
        val sent = CopyOnWriteArrayList<String>()
        fun loop() = main { a.trial?.loop }
        fun offered() = R.id.reader_signs in info(node("Прибор")).actionList.map { it.id }
        assertFalse("выключено", offered()); press(0, "0-01"); assertFalse("выключено", offers(a, R.string.reader_signs)); main { pv.deselect() }
        ReadingPrefs(ctx).spellWord = true; assertTrue("в действиях чтеца", offered())
        PlayerPrefs(ctx).run { timerMinutes = 60; timerEveryStart = true; pauseBack = 0 }
        main { a.findViewById<View>(R.id.play).performClick() }; waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        press(0, "0-01"); chosen(a, R.string.reader_signs)
        waitFor("книга ждет") { !now.playing }; val at = now.offset; assertTrue("${now.timerLeftMs}", now.timerLeftMs > 0)
        SynthJob.toModel = { sent += it.lowercase().replace("+", "") }
        tapUntil("А0-01"); waitFor("прозвучало", 60_000) { loop() == null }
        sent.clear(); tapOn(withText(R.string.lead_again), isDialog()); waitFor("еще раз", 60_000) { sent.isNotEmpty() && loop() == null }
        val said = sent.joinToString(" "); assertEquals(said, 2, Regex("ноль").findAll(said).count()); assertTrue(said, "дефис" in said && "заглавная" in said && "прибор" !in said)
        assertEquals("место прежнее", at, now.offset)
        val n = states.size; tapOn(withText(R.string.close), isDialog()); waitFor("читает дальше") { now.playing }
        assertEquals("с того же места", at, states.drop(n).first { it.playing }.offset); now.timerLeftMs.let { assertTrue("таймер идет: $it", it in 1..3_600_000L) }; assertTrue(store.all().single().edits.isEmpty())
        // имена букв полные до самой модели, и книга на x2 их не торопит
        sent.clear(); PlayerPrefs(ctx).tempo = 2f; press(0, "стоит"); chosen(a, R.string.reader_signs); waitFor("звучит") { loop() != null }
        assertTrue(loop()!!.tempo <= 1f); waitFor("прозвучало", 60_000) { loop() == null }
        sent.joinToString(" ").let { assertTrue(it, "ээс" in it && "тээ" in it) }; tapOn(withText(R.string.close), isDialog()); waitFor("читает дальше") { now.playing }
        // чтецом: слова абзаца списком, как в книге
        main { a.findViewById<View>(R.id.play).performClick() }; waitFor("пауза") { !now.playing }
        act(node("Прибор"), R.id.reader_signs); tapOn(withText("А0-01"), isDialog()); tapUntil("А0-01"); waitFor("звучит") { loop() != null }
        main { a.trial!!.leave() }; assertEquals(null, loop()); tapOn(withText(R.string.close), isDialog()); Thread.sleep(500); assertFalse("сама не заиграла", now.playing)
    }

    /** Имена знаков еще читались, когда ушли с экрана: дочитались до возврата или после - окно само не заговорит, книга не встанет; говорит кнопка. */
    @Test fun signsAfterHome() = reader(file("n.fb2", fb2("Книга", listOf(listOf("Прибор А0-01 стоит в углу. " + paras(1, 9)[0]))))) { sc ->
        fun loop() = main { a.trial?.loop }
        main { a.findViewById<View>(R.id.play).performClick() }; waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        ReadingPrefs(ctx).spellWord = true
        for (backFirst in listOf(false, true)) {
            val slow = java.util.concurrent.CountDownLatch(1); ReaderActivity.io.execute { slow.await(60, java.util.concurrent.TimeUnit.SECONDS) }
            fun read() { slow.countDown(); ReaderActivity.io.submit {}.get(); Thread.sleep(500) }
            try {
                press(0, "0-01"); chosen(a, R.string.reader_signs); tapUntil("А0-01"); sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                if (!backFirst) { read(); assertEquals("окно молчит", null, loop()) }
                sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                if (backFirst) read()
            } finally { slow.countDown() }
            assertEquals("само не говорит, $backFirst", null, loop()); waitFor("книга читала") { now.playing }; tapUntil("А0-01")
            tapOn(withText(R.string.lead_again), isDialog()); waitFor("звучит") { loop() != null }; waitFor("книга ждет") { !now.playing }
            tapOn(withText(R.string.close), isDialog()); waitFor("читает дальше") { now.playing }
        }
    }

    /** "Числа и знаки в этой книге" в настройках плеера. */
    private fun openSigns() {
        main { PlayerSettingsActivity.open(a, R.string.signs_book) }
        waitFor("строка") { runCatching { onView(withText(R.string.signs_book)).check(matches(isDisplayed())) }.isSuccess }
        onView(withText(R.string.signs_book)).perform(androidx.test.espresso.action.ViewActions.click())
    }
    private fun tapUntil(text: String) { waitFor("в окне '$text'") { runCatching { onView(withText(text)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess } }
}
