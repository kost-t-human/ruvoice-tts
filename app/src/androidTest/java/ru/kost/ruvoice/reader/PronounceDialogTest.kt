package ru.kost.ruvoice.reader

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.chip.Chip
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.`is`
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Audit
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** Поправка произношения из книги. Списки у теста свои ([Dicts.testRoot]). */
@RunWith(AndroidJUnit4::class)
class PronounceDialogTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val paras get() = PlayerService.doc!!.chapters[0].paras.filter { "амок" in it.text || "лка" in it.text }.takeLast(3)
    /** Корень списков теста: к файлам пользователя он не прикасается, системные списки только читает. */
    private val root = File(ctx.cacheDir, "test-dicts")
    private val stress get() = Dicts.file(root, Dicts.Kind.STRESS, Dicts.MAIN)
    private val replace get() = Dicts.file(root, Dicts.Kind.REPLACE, Dicts.MAIN)

    @Before fun ownLists() {
        root.deleteRecursively()
        Prefs(ctx)   // системные списки ставит само приложение, на свое место
        for (k in Dicts.Kind.values()) {
            val to = File(root, "dicts/${k.dir}").apply { mkdirs() }
            Dicts.file(ctx.filesDir, k, Dicts.SYSTEM).copyTo(File(to, "${Dicts.SYSTEM}.txt"))
            File(to, "${Dicts.MAIN}.txt").writeText("")
        }
        Dicts.testRoot = root
        for (k in Dicts.Kind.values()) Prefs(ctx).run { setOff(k, emptySet()); setFixDict(k, Dicts.MAIN) }
    }
    @After fun dropLists() { SynthJob.toModel = null; Dicts.testRoot = null; SoundTrial.testOldFocus = false; root.deleteRecursively() }

    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)
    /** Первый абзац длинный: книга не уйдет дальше, пока открывают окно. */
    private val long = arrayOf("Старый замок стоял на горе. " + paras(1, 10)[0], "Древний замок стоял у реки.", "Кто-то нарядил ёлка, вот так.")
    private fun reader(vararg book: String = arrayOf("Старый замок стоял на горе.", "Древний замок стоял у реки.", "Кто-то нарядил ёлка, вот так."), test: () -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java)
        .setData(file("p.fb2", fb2("Книга", listOf(book.toList()))))).use { sc ->
        sc.onActivity { a = it }
        waitFor("страница") { main { pv.page } != null }
        test()
    }
    private fun tryFor(f: () -> Unit) { var last: Throwable? = null; for (i in 0..40) { last = runCatching(f).exceptionOrNull() ?: return; Thread.sleep(150) }; throw last!! }
    private fun title(word: String) = tryFor { onView(withText(R.string.pron_title)).inRoot(isDialog()).check(matches(isDisplayed())); assertEquals(word, words()) }
    /** Слова фразы в окне, без соседей. */
    private fun words() = main { a.pronouncing!!.dialog.findViewById<ViewGroup>(R.id.phrase)!!.let { g -> (1 until g.childCount - 1).joinToString(" ") { (g.getChildAt(it) as TextView).text } } }
    /** Гласные слова [word] (место слова в абзаце): отмеченная. */
    private fun checked(start: Int): Int? = main { a.pronouncing!!.dialog.findViewById<ViewGroup>(R.id.stresses)!!.findRow(start)?.children?.firstOrNull { (it as Chip).isChecked }?.tag as Int? }
    private fun ViewGroup.findRow(start: Int) = children.firstOrNull { it.tag == start } as ViewGroup?
    private fun tapVowel(start: Int, pos: Int) = tapOn(allOf(withTagValue(`is`(pos as Any)), withParent(withTagValue(`is`(start as Any)))), isDialog())
    private fun addWord(w: String) = tapOn(withContentDescription(str(R.string.pron_add, w)), isDialog())
    private fun wordMenu(w: String, what: String) { tapOn(withContentDescription(w), isDialog()); tapOn(withText(what), isPlatformPopup()) }
    private fun dropWord(w: String) = wordMenu(w, str(R.string.pron_drop))
    private fun starWord(w: String) = wordMenu(w, str(R.string.pron_star) + " (*)")
    private fun field() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.readAs)!!.text.toString() }
    private fun type(t: String) = onView(withId(R.id.readAs)).inRoot(isDialog()).perform(replaceText(t))
    private fun read() = main { a.findViewById<View>(R.id.play).performClick() }.also { waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset } }
    private fun closed() = waitFor("окно закрыто") { main { !a.pronouncing!!.dialog.isShowing } }
    /** Дождаться конца звука из окна: что ушло в модель с [listenFrom]. */
    private fun heard(): String { waitFor("прозвучало", 90_000) { sent.isNotEmpty() && main { a.pronouncing!!.preview } == null }; return sent.joinToString(" ") }
    private fun listenFrom() { sent.clear(); SynthJob.toModel = { sent += it.lowercase() } }
    /** Долгое нажатие на слово и пункт меню о нем. */
    private fun fix(word: String, para: Int, opened: String = word) {
        val p = paras[para]
        main { pv.onLongPress!!(p.start + p.text.indexOf(word) + 1, pv.width / 2f, pv.height / 2f) }
        chosen(a, R.string.reader_stress)
        title(opened)
    }
    private fun vowel(pos: Int) = onView(withTagValue(`is`(pos as Any))).inRoot(isDialog())
    private fun tapVowel(pos: Int) = tapOn(withTagValue(`is`(pos as Any)), isDialog())
    private fun save() = tapOn(withText(R.string.save), isDialog())
    private fun bar() = main { a.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
    private fun undo() = main { a.findViewById<Button>(com.google.android.material.R.id.snackbar_action).performClick() }
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Прочитать книгу до третьего абзаца: что ушло в модель. */
    private fun model(): String {
        sent.clear(); SynthJob.toModel = { sent += it.lowercase() }
        main { a.findViewById<View>(R.id.play).performClick() }
        waitFor("третий абзац", 120_000) { now.offset >= paras[2].start }
        return sent.joinToString(" ")
    }

    /** "Где действует" стоит на том, с чем сохранили в прошлый раз, или на выбранном в настройках. Отмена выбора не запоминает. */
    @Test fun scopeRemembered() = reader(*long) {
        fun scope() = main { a.pronouncing!!.dialog.findViewById<RadioGroup>(R.id.scopes)!!.checkedRadioButtonId }
        fun shut() = tapOn(withText(R.string.cancel), isDialog()).also { closed() }
        fix("замок", 0); assertEquals(R.id.scopePara, scope())
        tapVowel(paras[0].text.indexOf("замок"), 1); tapOn(withId(R.id.scopeBook), isDialog()); save(); closed()
        waitFor("записано", 10_000) { PlayerService.store(ctx).get(now.uri!!)!!.edits.size == 1 }
        fix("стоял", 1); assertEquals(R.id.scopeBook, scope()); tapOn(withId(R.id.scopeAll), isDialog()); shut()
        fix("стоял", 1); assertEquals("отменили", R.id.scopeBook, scope()); shut()
        ReadingPrefs(ctx).fixScope = 3; fix("стоял", 1); assertEquals(R.id.scopeAll, scope()); shut()
        ReadingPrefs(ctx).fixScope = 1; fix("стоял", 1); assertEquals(R.id.scopePara, scope()); shut()
        fix("замок", 1); assertEquals("правка всей книги открыта как она есть", R.id.scopeBook, scope()); shut()
    }

    @Test fun hyphenWordVowels() = reader {
        fix("Кто-то", 2)
        vowel(2).check(matches(isNotChecked())); vowel(5).check(matches(isNotChecked()))
        onView(withText(R.string.save)).inRoot(isDialog()).check(matches(not(isEnabled())))
        tapVowel(5)
        onView(withText(R.string.save)).inRoot(isDialog()).check(matches(isEnabled()))
        tapOn(withText(R.string.cancel), isDialog())
        fix("ёлка", 2)
        tryFor { vowel(0).check(matches(isChecked())) }
        tapOn(withText(R.string.cancel), isDialog())
        assertEquals("", stress.readText() + replace.readText())
    }

    @Test fun editEverywhereAffectsNextParagraph() = reader {
        fix("замок", 0)
        tapVowel(3); tapOn(withId(R.id.scopeAll), isDialog()); save()
        waitFor("записано") { stress.readText() == "замок зам+ок\n" }
        val m = model()
        assertEquals(m, 2, Regex("зам\\+ок").findAll(m).count()); assertFalse(m, "з+амок" in m)
    }

    @Test fun editParagraphOnlyThisParagraph() = reader {
        fix("замок", 0)
        tapVowel(3); save()
        waitFor("записано") { store.all().single().edits.size == 1 }
        assertEquals("", stress.readText() + replace.readText())
        val m = model()
        assertTrue(m, "зам+ок" in m); assertTrue(m, "з+амок" in m.substringAfter("зам+ок"))
    }

    /** "Имена из книги": экран движка сразу с именами этой книги, без чужих; "назад" - в книгу, исправленное там слышно. */
    @Test fun namesOfOpenBook() {
        val names = Audit.Kind.NAMES; val audit = Prefs(ctx).run { auditReplace = false; audit }; val was = audit.text(names)
        fun top() = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
        audit.load(names, "чужанин\tчуж+анин\t7\tдругая книга\n")
        try { reader("Кивнул старый Хагрид, тут его замок.", "Вышел старый Хагрид, запер замок.", "Кто-то нарядил ёлка, вот так.") {
            main { a.findViewById<View>(R.id.menu).performClick() }
            extras(); tapOn(withText(R.string.audit_scan), isPlatformPopup())
            waitFor("имена собраны", 90_000) { audit.entries(names).any { it.word == "хагрид" && it.count == 2 } }
            val settings = top() as SettingsActivity
            waitFor("список") { main { settings.namesShown } == setOf("хагрид") }
            onView(withText(containsString("чуж"))).check(doesNotExist())
            onView(withId(R.id.clear)).check(matches(not(isDisplayed())))
            tapOn(allOf(withId(R.id.word), withText(containsString(ctx.resources.getQuantityString(R.plurals.audit_times, 2, 2)))), RootMatchers.DEFAULT)
            tapVowel(1); save()
            waitFor("в словаре") { stress.readText() == "хагрид х+агрид\n" }
            main { settings.onBackPressedDispatcher.onBackPressed() }
            waitFor("снова книга") { top() === a }
            val m = model(); assertTrue(m, "х+агрид" in m)
        } } finally { audit.load(names, was) }
    }

    @Test fun undoReturnsFilesAndEdits() = reader {
        stress.writeText("берег б+ерег")
        fix("замок", 0); tapVowel(3); tapOn(withId(R.id.scopeAll), isDialog()); save()
        waitFor("строка") { bar()?.startsWith(str(R.string.pron_saved, "").trim()) == true }
        assertEquals("берег б+ерег\nзамок зам+ок\n", stress.readText())
        stress.appendText("мука мук+а\n")   // дописали, пока видна "Отменить"
        undo(); waitFor("убрана только своя") { stress.readText() == "берег б+ерег\nмука мук+а\n" }
        waitFor("строка ушла") { bar() == null }
        fix("замок", 0); tapOn(withId(R.id.modeSkip), isDialog()); tapOn(withId(R.id.scopePara), isDialog()); save()
        waitFor("строка") { bar() == str(R.string.pron_saved_skip, "замок") }
        assertEquals("", store.all().single().edits.single().replacement)
        undo(); waitFor("правки нет") { store.all().single().edits.isEmpty() }
    }

    /** Действие чтеца на абзаце и кнопка в окне абзаца ведут в список слов, оттуда в тот же диалог. */
    @Test fun pronounceFromAccessibilityAction() = reader {
        val p = paras[1]
        val id = main { pv.nodeIds.first { pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(it)?.text?.toString()?.contains("Древний") == true } }
        main { pv.accessibilityNodeProvider!!.performAction(id, android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        assertTrue(main { pv.accessibilityNodeProvider!!.performAction(id, R.id.reader_pronounce, null) })
        tapOn(withText("замок"), isDialog()); title("замок")
        tapVowel(3); save()
        waitFor("записано") { store.all().single().edits.singleOrNull()?.paraStart == p.start }
        main { a.findViewById<View>(R.id.menu).performClick() }
        tapOn(withText(R.string.reader_paragraph), isPlatformPopup())
        tapOn(withText(R.string.pron_menu), isDialog())
        tryFor { onView(withText(R.string.pron_pick)).inRoot(isDialog()).check(matches(isDisplayed())) }
    }

    /** Касание гласной сразу звучит одним словом, и повторное тоже; само окно при открытии молчит. */
    @Test fun vowelTapSpeaksOnlyWord() = reader {
        listenFrom()
        fix("замок", 0); Thread.sleep(1500)
        assertTrue("заговорило само", sent.isEmpty())
        tapVowel(3)
        heard().let { assertTrue(it, "зам+ок" in it); assertFalse("прочло и соседей: $it", "стар" in it || "стоял" in it) }
        listenFrom(); tapVowel(3)
        heard().let { assertTrue("касание отмеченной: $it", "зам+ок" in it) }
        // новое касание обрывает прежний звук: остается один
        main { val chips = a.pronouncing!!.dialog.findViewById<ViewGroup>(R.id.stresses)!!.findRow(paras[0].text.indexOf("замок"))!!.children.toList()
            var last: Any? = null
            repeat(6) { chips[it % 2].performClick(); val p = a.pronouncing!!.preview; assertNotNull(p); assertNotSame(last, p); last = p } }
        listenFrom(); waitFor("дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        tapOn(withText(R.string.cancel), isDialog())
        assertTrue(store.all().single().edits.isEmpty()); assertEquals("", stress.readText() + replace.readText())
    }

    /** Поле замены произносится само по себе. */
    @Test fun replacementSpeaksField() = reader {
        fix("замок", 0); tapOn(withId(R.id.modeReplace), isDialog())
        assertEquals("само слово", "замок", field())
        type("крепость"); listenFrom()
        tapOn(withContentDescription(str(R.string.preview)), isDialog())
        heard().let { assertTrue(it, "креп" in it.replace("+", "")); assertFalse(it, "стоял" in it) }
        save(); waitFor("записано") { store.all().single().edits.singleOrNull()?.replacement == "крепость" }
    }

    /** Под полем замены - ударения слова под курсором, как в окне замены словаря: нажатие ставит плюс и произносит, повторное снимает. */
    @Test fun stressInReplacement() = reader {
        fun chips() = main { a.pronouncing!!.dialog.findViewById<ViewGroup>(R.id.readAsStress)!!.children.map { it as com.google.android.material.chip.Chip }.toList() }
        fun press(i: Int) = chips()[i].let { main { it.performClick() } }
        fun atEnd() = main { a.pronouncing!!.dialog.findViewById<android.widget.EditText>(R.id.readAs)!!.run { setSelection(length()) } }   // набирают с курсором в конце, а replaceText ставит его в начало
        fix("замок", 0); tapOn(withId(R.id.modeReplace), isDialog()); assertEquals(2, chips().size)
        type("крепость"); assertEquals(2, chips().size); listenFrom()
        press(1); assertEquals("креп+ость", field()); assertEquals(listOf(false, true), chips().map { it.isChecked }); heard().let { assertTrue(it, "креп+ость" in it) }
        press(1); assertEquals("крепость", field()); press(0); assertEquals("кр+епость", field())
        type("старая крепость"); atEnd(); press(0); assertEquals("слово под курсором", "старая кр+епость", field())
        // удаление вперед курсора не двигает, а слово уже другое
        main { a.pronouncing!!.dialog.findViewById<android.widget.EditText>(R.id.readAs)!!.run { setText("старый замок"); setSelection(7); text.delete(7, 8) } }
        press(0); assertEquals("старый +амок", field()); type("старая крепость"); atEnd(); press(0)
        save(); waitFor("записано") { store.all().single().edits.singleOrNull()?.replacement == "старая кр+епость" }
    }

    /** Предложение читается с правкой, но ничего не пишет и места не двигает. */
    @Test fun previewWritesNothing() = reader(*long) {
        read()
        fix("замок", 0); tapVowel(3)
        waitFor("пауза") { !now.playing }
        waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        val at = now.offset; listenFrom()
        tapOn(withId(R.id.listen), isDialog())
        fun label(t: Int) = runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(t))) }.isSuccess
        waitFor("звучит") { label(R.string.pron_stop) }
        heard().let { assertTrue(it, "зам+ок" in it && "стоял" in it.replace("+", "")) }
        waitFor("кнопка вернулась") { label(R.string.pron_listen) }
        assertEquals(at, now.offset); assertFalse(now.playing)
        assertTrue(store.all().single().edits.isEmpty()); assertEquals("", stress.readText() + replace.readText())
    }

    /** Книга читала: стоит с первого звука, после закрытия продолжает, после записи - уже с правкой. */
    @Test fun bookGoesOnAfterWindow() = reader(*long) {
        read()
        fix("замок", 0); Thread.sleep(500); assertTrue("встала раньше звука", now.playing)
        tapVowel(3); waitFor("пауза") { !now.playing }
        waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        Thread.sleep(500); assertFalse("окно еще открыто", now.playing)
        tapOn(withText(R.string.cancel), isDialog()); waitFor("читает после отмены") { now.playing }
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        androidx.test.espresso.Espresso.pressBack(); closed(); waitFor("читает после назад") { now.playing }
        fix("замок", 1); listenFrom(); tapVowel(3); waitFor("пауза") { !now.playing }
        waitFor("слово дозвучало", 90_000) { sent.isNotEmpty() && main { a.pronouncing!!.preview } == null }
        listenFrom(); save()
        waitFor("читает после записи") { now.playing }
        assertEquals("зам+ок", store.all().single().edits.single().replacement)
        waitFor("дошло до правки", 120_000) { now.offset >= paras[2].start }
        assertTrue(sent.joinToString(" "), "зам+ок" in sent.joinToString(" "))
    }

    /** Стояла на паузе или звук забрали - сама не начинает. */
    @Test fun pausedBookStaysPaused() = reader(*long) {
        fix("замок", 0); tapVowel(3)
        waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        tapOn(withText(R.string.cancel), isDialog()); closed()
        Thread.sleep(1500); assertFalse(now.playing)
        read()
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        main { a.pronouncing!!.leave() }   // onStop зовет его, когда уходят с экрана
        tapOn(withText(R.string.cancel), isDialog()); closed()
        Thread.sleep(1500); assertFalse("после ухода с экрана", now.playing)
    }

    /** Поворот закрывает окно, а это не уход с экрана: книга продолжает. */
    @Test fun bookGoesOnAfterRotation() = reader(*long) {
        read()
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        main { a.recreate() }
        waitFor("читает") { now.playing }
    }

    private fun turn() {
        val old = a; main { a.recreate() }
        waitFor("экран пересоздан") { main { (ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() as? ReaderActivity)?.let { a = it }; a !== old && pv.page != null } }
    }

    /** Поворот и смена темы: окно открывается снова с набранным словом, фразой, ударением, разделом и областью. Записанное и
     * отмененное не возвращается. */
    @Test fun choiceOutlivesRotation() = reader {
        val at = paras[0].text.indexOf("замок")
        fix("замок", 0); tapVowel(at, 3); addWord("Старый"); tapOn(withId(R.id.scopeBook), isDialog())
        tapOn(withId(R.id.modeReplace), isDialog()); type("крепость")
        turn(); waitFor("окно") { main { a.pronouncing?.dialog?.isShowing } == true }
        title("Старый замок"); assertEquals("крепость", field()); assertEquals("ударение", 3, checked(at))
        assertEquals("область", R.id.scopeBook, main { a.pronouncing!!.dialog.findViewById<android.widget.RadioGroup>(R.id.scopes)!!.checkedRadioButtonId })
        save(); waitFor("записано") { store.all().single().edits.map { it.word to it.replacement } == listOf("старый замок" to "крепость") }
        turn(); Thread.sleep(1000); assertNull("вернулось записанное", main { a.pronouncing })
        fix("ёлка", 2); tapOn(withText(R.string.cancel), isDialog()); closed()
        turn(); Thread.sleep(1000); assertNull("вернулось отмененное", main { a.pronouncing })
    }

    /** Соседние слова добавляются и убираются, выбор и текст человека остаются. */
    @Test fun phraseGrowsAndShrinks() = reader {
        val at = paras[0].text.indexOf("замок")
        fix("замок", 0); tapVowel(at, 3)
        addWord("Старый"); assertEquals("Старый замок", words()); assertEquals("выбор", 3, checked(at))
        assertNull("начало абзаца", main { a.pronouncing!!.dialog.findViewById<View>(R.id.addBefore)!!.takeIf { it.isShown } })
        addWord("стоял"); assertEquals("Старый замок стоял", words()); assertEquals(3, checked(at))
        dropWord("Старый"); assertEquals("замок стоял", words())
        dropWord("стоял"); assertEquals("замок", words()); assertEquals(3, checked(at))
        tapOn(withId(R.id.modeReplace), isDialog()); assertEquals("замок", field())
        type("крепость"); addWord("Старый"); assertEquals("Старый крепость", field())
        dropWord("Старый"); assertEquals("крепость", field())
        addWord("Старый"); type("Старая крепость"); dropWord("Старый"); assertEquals("тронутое осталось", "Старая крепость", field())
    }

    /** Фраза во всех книгах: одна строка замен, другая фраза с тем же словом читается по-старому. */
    @Test fun phraseEverywhere() = reader("Старый замок виден издали.", "Древний замок виден издали.", "Кто-то нарядил ёлка, вот так.") {
        val at = paras[0].text.indexOf("замок")
        fix("замок", 0); addWord("Старый")
        listenFrom(); tapVowel(at, 3)
        heard().let { assertTrue("звучит вся фраза: $it", "зам+ок" in it && "старый" in it.replace("+", "") && "виден" !in it.replace("+", "")) }
        tapOn(withId(R.id.scopeAll), isDialog()); Thread.sleep(500); warned(null); save()
        waitFor("записано") { replace.readText().isNotEmpty() }
        assertTrue(replace.readText(), Regex("старый замок = ст\\+?ар\\+?ый зам\\+ок\n").matches(replace.readText())); assertEquals("", stress.readText())
        val m = model(); assertTrue(m, "зам+ок" in m); assertTrue(m, "з+амок" in m.substringAfter("зам+ок"))
    }

    /** Звездочка вместо слова: правка на всю книгу подходит к любому слову, открывается с нею же и снимается целиком. */
    @Test fun starForAnyWord() = reader("Старый ржавый замок виден издали.", "Старый медный замок виден издали.", "Кто-то нарядил ёлка, вот так.") {
        val at = paras[0].text.indexOf("замок"); fun para() = main { a.pronouncing!!.dialog.findViewById<View>(R.id.scopePara)!!.isEnabled }
        fix("замок", 0); addWord("ржавый"); addWord("Старый"); tapVowel(at, 1); assertTrue(para())
        starWord("ржавый"); assertEquals("Старый * замок", words()); assertFalse("только здесь - незачем", para()); assertEquals(1, checked(at))
        seen(withText(R.string.pron_star_hint), isDialog()); assertEquals(R.id.scopeBook, main { a.pronouncing!!.dialog.findViewById<RadioGroup>(R.id.scopes)!!.checkedRadioButtonId })
        turn(); tryFor { assertEquals("Старый * замок", words()) }
        tapOn(withId(R.id.modeReplace), isDialog()); assertEquals("Старый * замок", field())
        wordMenu(str(R.string.pron_starred, "ржавый"), str(R.string.pron_unstar, "ржавый")); assertEquals("Старый ржавый замок", field()); assertTrue(para())
        starWord("ржавый"); type("Старый * дворец"); save()
        waitFor("правка") { store.all().single().edits.singleOrNull()?.let { it.word == "старый * замок" && it.replacement == "Старый * дворец" } == true }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        val m = model().replace("+", ""); assertTrue(m, "ржавый дворец" in m && "медный дворец" in m)
        fix("медный", 1, "Старый * замок"); tryFor { assertEquals("Старый * дворец", field()) }
        onView(withId(R.id.remove)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo()); tapOn(withId(R.id.remove), isDialog()); waitFor("снята") { store.all().single().edits.isEmpty() }
    }

    /** Звездочка во всех книгах: строка замен с маской, крайнее слово тоже можно. */
    @Test fun starEverywhere() = reader("Старый замок виден издали.", "Старый забор скрывает замок.", "Кто-то нарядил ёлка, вот так.") {
        fix("замок", 0); addWord("Старый"); starWord("замок")   // второй звездочки уже не поставить
        tapOn(withContentDescription("Старый"), isDialog()); onView(withText(str(R.string.pron_star) + " (*)")).inRoot(isPlatformPopup()).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        onView(isRoot()).inRoot(isPlatformPopup()).perform(androidx.test.espresso.action.ViewActions.pressBack())
        tapOn(withId(R.id.modeReplace), isDialog()); type("Древний *"); tapOn(withId(R.id.scopeAll), isDialog()); Thread.sleep(500); warned(null); save()
        waitFor("записано") { replace.readText().isNotEmpty() }; assertEquals("старый * = Древний *\n", replace.readText())
        val m = model().replace("+", ""); assertTrue(m, "древний замок" in m && "древний забор" in m)
    }

    /** Прежняя правка слова внутри новой фразы: видна, заменяется, "Отменить" ее возвращает. Слово открывается вместе с фразой. */
    @Test fun phraseOverOldEdit() = reader {
        val at = paras[0].text.indexOf("замок")
        fix("замок", 0); tapVowel(at, 3); save()
        waitFor("слово") { store.all().single().edits.singleOrNull()?.replacement == "зам+ок" }
        val old = store.all().single().edits
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        fix("замок", 0); tryFor { assertEquals(3, checked(at)) }
        addWord("Старый"); tapOn(withId(R.id.modeReplace), isDialog()); type("Древняя крепость"); save()
        waitFor("фраза") { store.all().single().edits.singleOrNull()?.replacement == "Древняя крепость" }
        waitFor("строка") { bar() == str(R.string.pron_saved, "Древняя крепость") }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        val p = paras[0]; main { pv.onLongPress!!(p.start + at + 1, pv.width / 2f, pv.height / 2f) }
        chosen(a, R.string.reader_stress)
        tryFor { assertEquals("Старый замок", words()); assertEquals("Древняя крепость", field()) }
        tapOn(withText(R.string.cancel), isDialog()); closed()
        waitFor("строка на месте") { bar() != null }
        undo(); waitFor("вернулась") { store.all().single().edits == old }
    }

    /** Сохранить фразу "Старый замок" с ударениями и дождаться, пока окно закроется. */
    private fun savePhrase() {
        val p = paras[0]; val at = p.text.indexOf("замок")
        fix("замок", 0); addWord("Старый"); tapVowel(0, 4); tapVowel(at, 3); save()
        waitFor("фраза") { store.all().single().edits.singleOrNull()?.replacement == "Стар+ый зам+ок" }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
    }
    /** Долгое нажатие на [word], который откроется уже внутри прежней фразы. */
    private fun openIn(word: String, whole: String) {
        val p = paras[0]; val old = a.pronouncing
        main { pv.onLongPress!!(p.start + p.text.indexOf(word) + 1, pv.width / 2f, pv.height / 2f) }
        chosen(a, R.string.reader_stress)
        waitFor("окно") { main { a.pronouncing !== old } }; tryFor { assertEquals(whole, words()) }
    }

    /** Долгое нажатие без меню: окно произношения сразу, а где слова нет - меню; или чтение с этого предложения. */
    @Test fun holdDoesChosen() = reader(*long) {
        fun hold(at: Int) = main { pv.onLongPress!!(at, pv.width / 2f, pv.height / 2f) }
        val prefs = ReadingPrefs(ctx); val at = paras[1].start + paras[1].text.indexOf("замок")
        prefs.holdText = HoldText.FIX
        hold(at + 1); title("замок"); tapOn(withText(R.string.cancel), isDialog()); closed()
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        hold(paras[1].start + paras[1].text.length); seen(withText(R.string.reader_read_from_here), isPlatformPopup()); main { a.closeWindows() }
        prefs.holdText = HoldText.READ
        hold(at + 1); waitFor("читает отсюда", 90_000) { now.playing && now.offset >= paras[1].start }
    }

    /** Слово сохраненной фразы убрали и вернули: окно цело, чтение то же. */
    @Test fun savedWordDropsAndReturns() = reader {
        savePhrase(); openIn("замок", "Старый замок")
        dropWord("Старый"); addWord("Старый"); assertEquals("Старый замок", words()); assertEquals(4, checked(0))
        dropWord("замок"); addWord("замок"); assertEquals("Старый замок", words())
    }

    /** Из сохраненной фразы убрали слово и записали другое: правка убранного жива, "Отменить" возвращает фразу. */
    @Test fun droppedWordKeepsEdit() = reader {
        savePhrase(); val was = store.all().single().edits
        openIn("замок", "Старый замок"); dropWord("Старый"); tapVowel(paras[0].text.indexOf("замок"), 1); save()
        waitFor("обе") { store.all().single().edits.sortedBy { it.from }.map { it.replacement } == listOf("Стар+ый", "з+амок") }
        waitFor("строка") { bar() == str(R.string.pron_saved, "з\u0430\u0301мок") }
        undo(); waitFor("фраза вернулась") { store.all().single().edits == was }
    }

    /** Чтение всей фразы на слова не делится: о том, что оно пропадет, сказано до записи. */
    @Test fun lostReadingIsTold() = reader {
        fix("замок", 0); addWord("Старый"); tapOn(withId(R.id.modeReplace), isDialog()); type("Древняя крепость"); save()
        waitFor("фраза") { store.all().single().edits.singleOrNull()?.replacement == "Древняя крепость" }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        openIn("замок", "Старый замок"); warned(null)
        dropWord("Старый"); warned(str(R.string.pron_lost, "Старый замок", "Древняя крепость"))
        addWord("Старый"); warned(null)
    }

    /** Гласную нажали, как только окно появилось: прежняя фраза все равно на месте. */
    @Test fun earlyTapKeepsPhrase() = reader {
        savePhrase()
        val p = paras[0]; val at = p.text.indexOf("замок"); val old = a.pronouncing
        main { pv.onLongPress!!(p.start + at + 1, pv.width / 2f, pv.height / 2f) }
        chosen(a, R.string.reader_stress)
        waitFor("окно") { main { a.pronouncing.let { w -> w !== old && w!!.dialog.findViewById<ViewGroup>(R.id.stresses)!!.findRow(at)!!.children.first().performClick() } } }
        Thread.sleep(1500); assertEquals("Старый замок", words()); save()
        waitFor("записано") { store.all().single().edits.singleOrNull()?.replacement == "Стар+ый з+амок" }
    }

    /** Окно потеряло звук, но книгу запустили снова: следующее касание ее останавливает, закрытие - продолжает. */
    @Test fun bookStartedAgainGoesOn() = reader(*long) {
        read()
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        main { a.pronouncing!!.leave() }
        // с гарнитуры: кнопка экрана под окном недоступна
        val link = main { PlayerLink(ctx).also { l -> l.run { it.play() } } }
        try { waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset } } finally { main { link.release() } }
        tapVowel(1); waitFor("пауза") { !now.playing }
        tapOn(withText(R.string.cancel), isDialog()); waitFor("читает") { now.playing }
    }

    /** Книга ждет, пока плеер возьмет новую правку: прежнее чтение не мелькнет. */
    @Test fun bookWaitsForNewEdit() = reader(*long) {
        read()
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        val gate = java.util.concurrent.CountDownLatch(1)
        PlayerService.ioForTest { gate.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        try { save(); closed(); Thread.sleep(2000); assertFalse("читает без правки", now.playing) } finally { gate.countDown() }
        waitFor("читает") { now.playing }
    }

    /** "Только в этой книге": звучит и в другом абзаце, у другого места окно открывается уже с ней, "Убрать правку" снимает ее и
     * отменяется. */
    @Test fun editOfWholeBook() = reader {
        fix("замок", 0); onView(withId(R.id.remove)).inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.GONE)))
        tapVowel(3); tapOn(withId(R.id.scopeBook), isDialog()); save()
        waitFor("записано") { store.all().single().edits.singleOrNull()?.whole == true }
        assertEquals("", stress.readText() + replace.readText())
        val edits = store.all().single().edits; val m = model()
        assertEquals(m, 2, Regex("зам\\+ок").findAll(m).count()); assertFalse(m, "з+амок" in m)
        main { a.findViewById<View>(R.id.play).performClick() }
        fix("замок", 1); vowel(3).check(matches(isChecked())); onView(withId(R.id.scopeBook)).inRoot(isDialog()).check(matches(isChecked()))
        tapOn(withId(R.id.remove), isDialog()); closed()
        waitFor("убрана") { store.all().single().edits.isEmpty() && bar() == str(R.string.pron_removed) }
        undo(); waitFor("вернулась") { store.all().single().edits == edits }
    }

    /** Свой список для ударений: в него пишется, из него отменяется, выбор помнится; один список - выбирать не из чего. */
    @Test fun savedToChosenList() = reader {
        val mine = Dicts.file(root, Dicts.Kind.STRESS, "Мои").apply { writeText("дом д+ом\n") }
        fun row() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.list)!!.let { if (it.visibility == View.VISIBLE) it.text.toString() else null } }
        fun warn() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.warn)!!.let { if (it.visibility == View.VISIBLE) it.text.toString() else "" } }
        fix("замок", 0); tapVowel(3); assertNull(row()); tapOn(withId(R.id.scopeAll), isDialog()); assertEquals(str(R.string.pron_list, ctx.dictLabel(Dicts.MAIN)), row())
        tapOn(withId(R.id.list), isDialog()); tapOn(withText("Мои"), isDialog()); waitFor("выбран") { row() == str(R.string.pron_list, "Мои") }
        save(); waitFor("записано") { mine.readText() == "дом д+ом\nзамок зам+ок\n" }; assertEquals("", stress.readText())
        undo(); waitFor("отменено") { mine.readText() == "дом д+ом\n" }
        Prefs(ctx).setOff(Dicts.Kind.STRESS, setOf("Мои"))
        fix("замок", 1); tapVowel(3); tapOn(withId(R.id.scopeAll), isDialog()); assertEquals("помнит", str(R.string.pron_list, "Мои"), row())
        waitFor("сказано, что выключен") { str(R.string.pron_main_off, "Мои") in warn() }
        tapOn(withId(R.id.modeReplace), isDialog()); type("крепость"); waitFor("список замен один") { row() == null }
        tapOn(withText(R.string.cancel), isDialog()); closed()
        mine.delete(); assertEquals(Dicts.MAIN, Prefs(ctx).fixDict(Dicts.Kind.STRESS))
    }

    /** Правки книги в словари: ударение и замена каждая в свой список, правка одного места остается; отмена возвращает все. */
    @Test fun bookFixesMoveToDict() = reader {
        val mine = Dicts.file(root, Dicts.Kind.STRESS, "Мои").apply { writeText("") }
        fun whole(w: String, say: String) = ru.kost.ruvoice.player.ParaEdit(ru.kost.ruvoice.player.ParaEdit.BOOK, 0, 0, say, w)
        val place = ru.kost.ruvoice.player.ParaEdit(paras[2].start, 0, 6, "кто", "Кто-то"); val all = listOf(whole("замок", "зам+ок"), whole("древний", "старинный"), place, whole("реки", "речки"))
        val uri = store.all().single().uri; store.update(uri) { it.copy(edits = all) }
        fun edits() = store.get(uri)!!.edits
        fun move() { openFixes(); tapOn(withText(R.string.fixes_move), isDialog()); seen(withText(R.string.fixes_move_ok), isDialog()) }
        move(); tapOn(withText(containsString("реки")), isDialog()); tapOn(withText(R.string.fixes_move_ok), isDialog())
        seen(withText(R.string.fixes_move_stress), isDialog()); tapOn(withText(R.string.cancel), isDialog()); Thread.sleep(500); assertEquals("передумали", all, edits())
        move(); tapOn(withText(containsString("реки")), isDialog()); tapOn(withText(R.string.fixes_move_ok), isDialog()); tapOn(withText("Мои"), isDialog())
        waitFor("перенесены") { edits() == listOf(place, all[3]) && bar() == ctx.resources.getQuantityString(R.plurals.fixes_moved, 2, 2) }
        assertEquals("замок зам+ок\n", mine.readText()); assertEquals("древний = старинный\n", replace.readText()); assertEquals("", stress.readText())
        undo(); waitFor("отменено") { edits().toSet() == all.toSet() }; assertEquals("", mine.readText() + replace.readText())
    }

    // --- остальные падежи ---

    /** Имя, которого движок не знает: "Кулибр+ант", но "Кул+ибранта". */
    private val name = arrayOf("Кулибрант вошёл в замок.", "Кулибранта узнал замок, дали Кулибранту кулич.", "Кто-то нарядил ёлка, вот так.")
    private fun formsShown() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.forms)!!.let { it.visibility == View.VISIBLE && it.isEnabled } }
    /** Строки окна: отмечена ли и что написано. */
    private fun formRows() = main { a.pronouncing!!.forms!!.dialog.findViewById<RecyclerView>(R.id.hits)!!.children.map { it.findViewById<android.widget.CheckBox>(R.id.form).run { isChecked to text.toString() } }.toList() }
    /** Окно падежей имени, ударение на последнем слоге, правка действует в [scope]. */
    private fun openForms(scope: Int) {
        fix("Кулибрант", 0); tapVowel(6); tapOn(withId(scope), isDialog())
        waitFor("посчитано", 90_000) { formsShown() }; tapOn(withId(R.id.forms), isDialog())
        waitFor("падежи") { main { a.pronouncing!!.forms?.dialog?.isShowing == true } && formRows().isNotEmpty() }
    }
    private val inBook get() = ctx.resources.getQuantityString(R.plurals.pron_forms_times, 1, 1)

    /** Во всех книгах: слово и падежи пишутся разом, слышны и уходят одной отменой. */
    @Test fun formsForAllBooks() = reader(*name) {
        stress.writeText("берег б+ерег\n")
        openForms(R.id.scopeAll)
        val rows = formRows()
        for (w in listOf("Кулибра\u0301нта", "Кулибра\u0301нту")) assertTrue("$w: $rows", true to "$w\n$inBook" in rows)
        assertTrue("чужих нет: $rows", rows.none { "кулич" in it.second }); assertEquals("берег б+ерег\n", stress.readText())
        listenFrom(); tapOn(withContentDescription(str(R.string.pron_forms_listen, "Кулибра\u0301нта")), isDialog())
        heard().let { assertTrue(it, "кулибр+анта" in it) }; SynthJob.toModel = null
        save(); closed()
        waitFor("строка") { bar()?.contains(str(R.string.pron_saved_forms, "", rows.count { it.first }).takeLast(12)) == true }
        val lines = stress.readText().trim().split("\n")
        assertEquals(listOf("берег б+ерег", "кулибрант кулибр+ант"), lines.take(2)); assertEquals(rows.count { it.first }, lines.size - 2)
        assertTrue("$lines", lines.containsAll(listOf("кулибранта кулибр+анта", "кулибранту кулибр+анту"))); assertEquals("", replace.readText())
        assertEquals("недавняя - само слово", listOf("кулибрант"), Dicts.recent(root, Dicts.Kind.STRESS).map { it.key })
        undo(); waitFor("ушло все") { stress.readText() == "берег б+ерег\n" }
    }

    /** В этой книге: только падежи, которые в ней есть; снятый не пишется; книга их читает. Без окна падежей пишется одно слово. */
    @Test fun formsForThisBook() = reader(*name) {
        fix("Кулибрант", 0); tapVowel(6); Thread.sleep(1500); assertFalse("только здесь", formsShown()); tapOn(withText(R.string.cancel), isDialog()); closed()
        openForms(R.id.scopeBook)
        assertEquals(setOf("Кулибра\u0301нта\n$inBook", "Кулибра\u0301нту\n$inBook"), formRows().map { it.second }.toSet())
        tapOn(withText(containsString("нту")), isDialog()); save(); closed()
        waitFor("записано") { store.all().single().edits.map { it.word }.toSet() == setOf("кулибрант", "кулибранта") }
        assertTrue(store.all().single().edits.all { it.whole }); assertEquals("", stress.readText() + replace.readText())
        waitFor("строка") { bar() != null }; undo(); waitFor("ушло все") { store.all().single().edits.isEmpty() }
        waitFor("строка ушла") { bar() == null }
        openForms(R.id.scopeBook); tapOn(withText(R.string.cancel), isDialog()); assertTrue(main { a.pronouncing!!.dialog.isShowing }); save()
        waitFor("одно слово") { store.all().single().edits.map { it.word } == listOf("кулибрант") }
    }

    /** Список не записался: правки книги, снятые ради него, на месте, а окно вернулось с выбранным. */
    @Test fun formsAllOrNothing() = reader(*name) {
        openForms(R.id.scopeBook); save(); waitFor("записано") { store.all().single().edits.size == 3 }
        val was = store.all().single().edits.toSet(); File(stress.path + ".tmp").mkdir()
        waitFor("строка") { bar() != null }; main { a.closeWindows() }
        fix("Кулибрант", 0); tapOn(withId(R.id.scopeAll), isDialog()); waitFor("посчитано", 90_000) { formsShown() }
        tapOn(withId(R.id.forms), isDialog()); waitFor("падежи") { main { a.pronouncing!!.forms?.dialog?.isShowing == true } }
        val w = a.pronouncing!!; save(); waitFor("окно вернулось") { main { !w.dialog.isShowing && a.pronouncing !== w && a.pronouncing!!.dialog.isShowing } }
        title("Кулибрант"); assertEquals(6, checked(0)); assertEquals(R.id.scopeAll, main { a.pronouncing!!.dialog.findViewById<android.widget.RadioGroup>(R.id.scopes)!!.checkedRadioButtonId })
        Thread.sleep(2000); assertEquals("", stress.readText()); assertEquals(was, store.all().single().edits.toSet())
    }

    /** Книга читала, а правка не записалась: молчит и под вернувшимся окном, продолжает, когда закроют его. */
    @Test fun bookWaitsForReturnedWindow() = reader(*long) {
        read()
        fix("замок", 0); tapVowel(3); waitFor("пауза") { !now.playing }
        waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
        tapOn(withId(R.id.scopeAll), isDialog()); File(stress.path + ".tmp").mkdir()
        val w = a.pronouncing!!; save(); waitFor("окно вернулось") { main { a.pronouncing !== w && a.pronouncing!!.dialog.isShowing } }
        Thread.sleep(2000); assertFalse("читает под окном", now.playing)
        tapOn(withText(R.string.cancel), isDialog()); waitFor("читает после отмены") { now.playing }
    }

    // --- почему так читается ---

    private fun why() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.why)!!.text.toString() }
    private fun reads(said: String) = waitFor("читается $said", 60_000) { why().startsWith(str(R.string.why_now, accents(said))) }
    private fun line() = main { a.pronouncing!!.dialog.findViewById<TextView>(R.id.whyLine)?.text?.toString() }
    // те же кнопки есть у строк спорящих, пока спрятанных
    private val shownSwitch = allOf(withId(R.id.whySwitch), withEffectiveVisibility(Visibility.VISIBLE))
    private val shownOpen = allOf(withId(R.id.whyOpen), withEffectiveVisibility(Visibility.VISIBLE))

    /** Своя строка названа вместе со списком; выключили - чтение и книга меняются, строка цела; включили - как было. */
    @Test fun whyOwnRowSwitches() {
        stress.writeText("замок зам+ок\n")
        reader {
            listenFrom(); fix("замок", 0); reads("зам+ок")
            assertEquals(str(R.string.why_own, ctx.dictLabel(Dicts.MAIN), accents("зам+ок")), line())
            assertTrue("окно заговорило", sent.isEmpty())
            onView(shownSwitch).inRoot(isDialog()).check(matches(withContentDescription(str(R.string.why_off_line, accents("зам+ок")))))
            tapOn(shownSwitch, isDialog()); reads("з+амок")
            assertEquals("#off замок зам+ок\n", stress.readText()); assertEquals(str(R.string.why_is_off, accents("зам+ок")), line())
            onView(shownOpen).inRoot(isDialog()).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
            tapOn(withText(R.string.cancel), isDialog()); closed()
            val m = model(); assertFalse(m, "зам+ок" in m); main { a.findViewById<View>(R.id.play).performClick() }
            // окно закрыли - включить строку можно из списка исправлений книги
            openFixes(); tapOn(withText(containsString(accents("зам+ок"))), isDialog())
            waitFor("включена") { stress.readText() == "замок зам+ок\n" }
        }
    }

    /** Два своих списка спорят о слове: видно, чья строка действует; ее выключили - действует другая, и список об этом сразу новый. */
    @Test fun whyRivals() {
        stress.writeText("замок зам+ок\n"); Dicts.file(root, Dicts.Kind.STRESS, "Альфа").writeText("замок з+амок\n")
        fun shown() = main { a.pronouncing!!.dialog.findViewById<ViewGroup>(R.id.whyRivals)!!.let { g -> if (!g.isShown) emptyList() else g.children.drop(1).map { it.findViewById<TextView>(R.id.whyLine).text.toString() }.toList() } }
        fun row(list: String, said: String) = str(R.string.tab_stress) + ". " + str(R.string.why_own, ctx.dictLabel(list), accents(said))
        reader {
            fix("замок", 0); reads("зам+ок"); assertEquals(emptyList<String>(), shown())
            tapOn(withId(R.id.whyMore), isDialog())
            waitFor("соперники") { shown().take(2) == listOf(str(R.string.why_acting, row(Dicts.MAIN, "зам+ок")), row("Альфа", "з+амок")) }
            tapOn(shownSwitch, isDialog()); reads("з+амок")
            assertFalse("выключенная не спорит", shown().any { accents("зам+ок") in it })
        }
    }

    /** Своя замена сильнее своего ударения: проигравшее видно, и сказано, почему. */
    @Test fun whyLostToReplacement() {
        stress.writeText("замок зам+ок\n"); replace.writeText("замок = з+амок\n")
        reader {
            fix("замок", 0); reads("з+амок"); tapOn(withId(R.id.whyMore), isDialog())
            tryFor { onView(withText(R.string.why_order)).inRoot(isDialog()).check(matches(isDisplayed())) }
            onView(allOf(withId(R.id.whyLine), withText(str(R.string.tab_stress) + ". " + str(R.string.why_own, ctx.dictLabel(Dicts.MAIN), accents("зам+ок"))))).inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
        }
    }

    /** Строку системного списка править нельзя: "Открыть" находит ее поиском, даже если искали только в своих. */
    @Test fun whyOpensSystemRow() {
        Dicts.file(root, Dicts.Kind.STRESS, Dicts.SYSTEM).writeText("замок зам+ок\n"); stress.writeText("замок з+амок\n")
        Prefs(ctx).setSearchScope(Dicts.Kind.STRESS, Dicts.Scope.USER)
        try { reader {
            fix("замок", 0); reads("з+амок"); tapOn(withId(R.id.whyMore), isDialog())
            tapOn(withContentDescription(str(R.string.why_open_line, accents("зам+ок"))), isDialog())
            waitFor("поиск") { main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull { it is SettingsActivity }?.window?.decorView?.let { d ->
                d.findViewById<TextView>(R.id.dictName)?.text?.toString() == ctx.dictLabel(Dicts.SYSTEM) && d.findViewById<TextView>(R.id.filter)?.text?.toString() == "замок" && d.findViewById<RecyclerView>(R.id.list)?.isShown == true } } == true }
            assertEquals(Dicts.Scope.USER, Prefs(ctx).searchScope(Dicts.Kind.STRESS))
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single { it is SettingsActivity }.finish() }
        } } finally { Prefs(ctx).setSearchScope(Dicts.Kind.STRESS, Dicts.Scope.ALL); Prefs(ctx).setCurrent(Dicts.Kind.STRESS, Dicts.MAIN) }
    }

    /** "Открыть строку": редактор своего списка сразу с этой строкой, "назад" - в книгу. */
    @Test fun whyOpensRow() {
        stress.writeText("берег б+ерег\nзамок зам+ок\n")
        reader {
            fix("замок", 0); reads("зам+ок"); tapOn(shownOpen, isDialog())
            tryFor { onView(withId(R.id.word)).inRoot(isDialog()).check(matches(withText("замок"))) }
            assertEquals("берег б+ерег\nзамок зам+ок\n", stress.readText())
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single { it is SettingsActivity }.finish() }
            waitFor("снова книга") { main { a.hasWindowFocus() } }
        }
    }

    /** "Править в словаре": окно новой замены с фразой из книги; звездочка вместо слова уходит и в замену, без "Сохранить" список прежний. */
    @Test fun editsInDictionary() {
        val prefs = ru.kost.ruvoice.Prefs(ctx); val was = prefs.replaceStressOpen; val sample = prefs.replaceSampleOpen
        prefs.replaceStressOpen = true; prefs.replaceSampleOpen = true   // окно во весь экран: "Сохранить" обязана остаться над клавиатурой
        try { reader {
            fix("замок", 0); addWord("Старый"); tapOn(withId(R.id.modeReplace), isDialog()); type("старый зам+ок"); tapOn(withId(R.id.scopeAll), isDialog()); tapOn(withId(R.id.inList), isDialog())
            tryFor { onView(withId(R.id.key)).inRoot(isDialog()).check(matches(withText("старый замок"))) }
            onView(withId(R.id.value)).inRoot(isDialog()).check(matches(withText("старый зам+ок"))); assertEquals("", replace.readText())
            onView(withId(R.id.key)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.click()).check { v, _ -> (v as android.widget.EditText).setSelection(3) }
            tapOn(withId(R.id.star), isDialog())
            onView(withId(R.id.key)).inRoot(isDialog()).check(matches(withText("* замок"))); onView(withId(R.id.value)).inRoot(isDialog()).check(matches(withText("* зам+ок")))
            // удаление вперед курсора не двигает, а чипы уже по новому слову
            onView(withId(R.id.value)).inRoot(isDialog()).check { v, _ -> (v as android.widget.EditText).run { setSelection(2); text.delete(2, 3) } }
                .check { v, _ -> (v.rootView.findViewById<ViewGroup>(R.id.stressChips).children.first() as com.google.android.material.chip.Chip).performClick(); assertEquals("* +амок", (v as android.widget.EditText).text.toString()); v.setText("* зам+ок") }
            save(); tryFor { assertEquals("* замок = * зам+ок", replace.readText().trim()) }
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single { it is SettingsActivity }.finish() }
            waitFor("снова книга") { main { a.hasWindowFocus() } }
        } } finally { prefs.replaceStressOpen = was; prefs.replaceSampleOpen = sample }
    }

    /** Редактор открыт, а строку того же списка тем временем выключили из книги (разделенный экран): "Сохранить" ее не затирает.
     * Другую выключают, пока список перечитывается: уход из настроек не затирает и ее. */
    @Test fun editorKeepsRowSwitchedInBook() {
        stress.writeText("берег б+ерег\nзамок зам+ок\n")
        reader {
            fix("замок", 0); reads("зам+ок"); tapOn(shownOpen, isDialog())
            tryFor { onView(withId(R.id.word)).inRoot(isDialog()).check(matches(withText("замок"))) }
            tryFor { onView(withText(R.string.save)).inRoot(isDialog()).check(matches(androidx.test.espresso.matcher.ViewMatchers.isEnabled())) }   // ударение строки отмечено
            assertTrue(Dicts.switchLine(ctx.filesDir, Dicts.Kind.STRESS, Dicts.MAIN, "берег б+ерег", false))
            val set = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single { it is SettingsActivity } }
            fun lists(v: View): List<RecyclerView> = if (v is RecyclerView && v.id == R.id.list) listOf(v) else (v as? ViewGroup)?.children?.flatMap { lists(it) }?.toList().orEmpty()
            main { lists(set.window.decorView).first { it.getGlobalVisibleRect(android.graphics.Rect()) }.adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() { Dicts.switchLine(ctx.filesDir, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок", false) }
            }) }
            tapOn(withText(R.string.save), isDialog()); tryFor { onView(withText(R.string.dict_changed)).check(matches(isDisplayed())) }
            assertEquals("#off берег б+ерег\n#off замок зам+ок\n", stress.readText())
            main { set.finish() }
            waitFor("снова книга") { main { a.hasWindowFocus() } }
            assertEquals("#off берег б+ерег\n#off замок зам+ок\n", stress.readText().trimEnd() + "\n")
        }
    }

    /** Правка этой книги названа; список ее строк не показывает. */
    @Test fun whyNamesEdit() = reader {
        fix("замок", 0); tapVowel(3); save(); waitFor("записано") { store.all().single().edits.size == 1 }; closed()
        fix("замок", 0); reads("зам+ок"); assertTrue(why(), str(R.string.why_edit) in why()); assertNull(line())
    }

    /** Место в скобках молчит по настройке на все книги, а не по правилу этой: так и сказано. */
    @Test fun whyNamesBrackets() {
        PlayerPrefs(ctx).skipBrackets = 1
        reader("Старый (замок) стоял на горе.", "Древний замок стоял у реки.", "Кто-то нарядил ёлка.") {
            fix("замок", 0); waitFor("молчит", 60_000) { why() == str(R.string.why_silent) + "\n" + str(R.string.why_brackets) }
            tapOn(withText(R.string.cancel), isDialog()); closed(); fix("замок", 1); reads("з+амок")
        }
    }

    // --- исправления в этой книге ---

    private fun openFixes() { main { a.findViewById<View>(R.id.menu).performClick() }; extras(); tapOn(withText(R.string.fixes_title), isPlatformPopup()) }
    private fun found(text: String) {
        val t = android.os.SystemClock.elapsedRealtime(); var was: String? = null
        while (true) {
            was = main { a.fixing?.dialog?.findViewById<TextView>(R.id.found)?.text?.toString() }
            val ms = android.os.SystemClock.elapsedRealtime() - t
            if (was == text) { android.util.Log.i("WHY", "счет исправлений: $ms мс"); return }
            if (ms > 60_000) org.junit.Assert.fail("ждали: $text, на экране: $was"); Thread.sleep(50)
        }
    }

    /** Частые сверху, у каждой число; касание - места, оттуда в книгу; "назад" - к списку. Книга при этом молчит. */
    @Test fun fixesCountedAndGo() {
        stress.writeText("замок зам+ок\n"); replace.writeText("реки = речки\nслона = слоны\n")
        reader {
            openFixes(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 2, 2))
            val rows = main { a.fixing!!.dialog.findViewById<RecyclerView>(R.id.hits)!!.children.map { (it as TextView).text.toString() }.toList() }
            assertEquals(rows.toString(), 2, rows.size)
            assertTrue(rows[0], accents("зам+ок") in rows[0] && ctx.resources.getQuantityString(R.plurals.fixes_times, 2, 2) in rows[0])
            assertTrue(rows[1], "реки" in rows[1])
            tapOn(withText(rows[0]), isDialog()); tryFor { onView(withText(containsString("Древний замок"))).inRoot(isDialog()).check(matches(isDisplayed())) }
            androidx.test.espresso.Espresso.pressBack(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 2, 2))
            tapOn(withText(rows[0]), isDialog()); tapOn(withText(containsString("Древний замок")), isDialog())
            waitFor("у места") { now.offset == paras[1].start }
            assertFalse(now.playing)
        }
    }

    /** Списка под строкой нет или он короткий: ни проценты, ни итог не обрезаны. Окно по содержимому система меряет и его же высотой, но
     * остановиться может на любом проходе, поэтому такой проход повторяем сами. */
    @Test fun fixesTextWhole() {
        fun whole(what: String) = main {
            val text = a.fixing!!.dialog.findViewById<TextView>(R.id.found)!!; val low = text.parent as View; val box = low.parent as View
            repeat(3) { text.requestLayout(); box.measure(View.MeasureSpec.makeMeasureSpec(box.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(box.measuredHeight, View.MeasureSpec.AT_MOST)) }
            assertTrue("$what: нужно ${text.measuredHeight}, видно ${low.measuredHeight}", low.measuredHeight >= text.measuredHeight)
        }
        reader {
            openFixes(); found(str(R.string.fixes_none)); whole("итог")
            main { a.fixing!!.dialog.findViewById<TextView>(R.id.found)!!.text = str(R.string.fixes_counting, 7) }; whole("проценты")   // счет короткой книги мигает
        }
        stress.writeText("замок зам+ок\n")
        reader {
            openFixes(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 1, 1)); whole("число строк")
            tapOn(withText(containsString(accents("зам+ок"))), isDialog()); tapOn(withText(R.string.why_off), isDialog()); found(str(R.string.fixes_done)); whole("строка выключена")
        }
    }

    /** Строку выключили: числа остальных прежние, и сказано это, пока не посчитают заново, даже после мест другой строки. */
    @Test fun fixesCountAgain() {
        stress.writeText("замок зам+ок\n"); replace.writeText("реки = речки\n")
        reader {
            openFixes(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 2, 2))
            tapOn(withText(containsString("реки")), isDialog()); tapOn(withText(R.string.why_off), isDialog()); found(str(R.string.fixes_done))
            assertEquals("#off реки = речки\n", replace.readText())
            tapOn(withText(containsString(accents("зам+ок"))), isDialog()); tapOn(withText(R.string.fixes_back), isDialog()); found(str(R.string.fixes_done))
            tapOn(withText(R.string.fixes_again), isDialog()); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 1, 1))
            onView(withText(R.string.fixes_again)).inRoot(isDialog()).check(doesNotExist())
        }
    }

    private fun changed(w: () -> ChangesDialog?): String { waitFor("посчитано", 90_000) { main { w()?.dialog?.findViewById<TextView>(R.id.found)?.text }.let { it != null && "%" !in it } }; return main { w()!!.dialog.findViewById<TextView>(R.id.found)!!.text.toString() } }

    /** "Во всех книгах": видно обе главы с замком до записи; послушали - книга ждет, закрыли оба окна - читает. Из исправлений - строка перед выключением. */
    @Test fun changesFromBook() {
        stress.writeText("замок з+амок\n")   // свое слово сильнее фраз системного: оба замка сейчас такие
        reader(*long) {
            read(); fix("замок", 0); tapVowel(3); waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }
            onView(withId(R.id.changes)).inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.GONE)))
            tapOn(withId(R.id.scopeAll), isDialog()); onView(withId(R.id.changes)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo()); tapOn(withId(R.id.changes), isDialog())
            changed { a.pronouncing!!.changes }.let { assertTrue(it, ctx.resources.getQuantityString(R.plurals.changes_places, 2, 2) in it) }
            assertEquals("замок з+амок\n", stress.readText()); tapOn(withText(R.string.close), isDialog()); assertTrue("окно правки на месте", main { a.pronouncing!!.dialog.isShowing })
            tapOn(withText(R.string.cancel), isDialog()); closed(); waitFor("читает") { now.playing }
        }
        stress.writeText(""); replace.writeText("реки = речки\n")
        reader {
            openFixes(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 1, 1))
            tapOn(withText(containsString("реки")), isDialog()); tapOn(withText(R.string.changes_without), isDialog())
            changed { a.fixing!!.changes }.let { assertTrue(it, ctx.resources.getQuantityString(R.plurals.changes_places, 1, 1) in it) }
            assertEquals("реки = речки\n", replace.readText())
            tapOn(withText(R.string.why_off), isDialog()); found(str(R.string.fixes_done)); assertEquals("#off реки = речки\n", replace.readText())
        }
    }

    /** Окно закрыли посреди счета: ни падения, ни окна; правила с регуляркой видны той же строкой. */
    @Test fun fixesStopWithWindow() {
        replace.writeText("~трол(л)ь = великан\n")   // не "замок": его раньше берут фразы системного списка
        reader(*paras(400).toTypedArray(), "Старый тролль стоял на горе.") {
            openFixes(); waitFor("окно") { main { a.fixing?.dialog?.isShowing == true } }
            main { a.fixing!!.dialog.dismiss() }
            waitFor("счет брошен", 5000) { Thread.getAllStackTraces().keys.none { it.name == "book-fixes" } }
            openFixes(); found(ctx.resources.getQuantityString(R.plurals.fixes_lines, 1, 1))
        }
    }

    // --- омографы главы ---

    private fun openHomos() { main { a.findViewById<View>(R.id.menu).performClick() }; extras(); tapOn(withText(R.string.homos_title), isPlatformPopup()) }
    private fun homosFound() = main { a.homos?.dialog?.findViewById<TextView>(R.id.found)?.text?.toString() }.orEmpty()
    private fun homoRows() = main { a.homos!!.dialog.findViewById<RecyclerView>(R.id.hits)!!.children.map { ((it as? TextView) ?: it.findViewById(R.id.homoText)).text.toString() }.toList() }

    /** Замок дверной и средневековый рядом с разным чтением; послушали - книга ждет, закрыли - читает с того же места; исправили - чтение в списке новое. */
    @Test fun homographsOfChapter() {
        PlayerPrefs(ctx).pauseBack = 0
        replace.writeText("дверной замок = дверной зам+ок\nсредневековый замок = средневековый з+амок\n")
        reader(long[0].replace("Старый", "Большой"), "Дверной замок щёлкнул. Кто-то вошёл.", "Средневековый замок стоял у реки.") {
            read(); openHomos(); waitFor("нашлись", 120_000) { homoRows().any { "замок:" in it } }
            assertTrue("искать не мешает книге", now.playing)
            val row = homoRows().first { it.startsWith("замок:") }; assertTrue(row, accents("зам+ок") in row && accents("з+амок") in row)
            tapOn(withText(row), isDialog()); waitFor("предложения") { homoRows().any { it.startsWith("Дверной") } }
            val i = homoRows().indexOfFirst { it.startsWith("Дверной") }; assertTrue(homoRows()[i], homoRows()[i].endsWith(str(R.string.homos_said, accents("зам+ок"))) && "вошёл" !in homoRows()[i])
            fun tap(id: Int) = main { a.homos!!.dialog.findViewById<RecyclerView>(R.id.hits)!!.let { l -> l.children.first { it.findViewById<TextView>(R.id.homoText)?.text?.startsWith("Дверной") == true }.findViewById<View>(id).performClick() } }
            sent.clear(); SynthJob.toModel = { sent += it.lowercase() }
            tap(R.id.homoListen); waitFor("книга ждет") { !now.playing }; val at = now.offset
            sent.clear(); waitFor("прозвучало", 90_000) { main { a.trial?.loop } == null }
            assertEquals("место прежнее", at, now.offset)
            tap(R.id.homoFix); title("замок"); tapVowel(1); save(); closed()
            waitFor("чтение новое", 60_000) { homoRows().any { it.startsWith("Дверной") && it.endsWith(str(R.string.homos_said, accents("з+амок"))) } }
            assertFalse("книга ждет закрытия списка", now.playing)
            val n = states.size; tapOn(withText(R.string.close), isDialog()); waitFor("читает дальше") { now.playing }
            assertEquals("с того же места", at, states.drop(n).first { it.playing }.offset)
        }
    }

    /** Глава без омографов так и говорит; закрыли посреди поиска - он брошен. */
    @Test fun homographsNoneAndCancel() {
        reader("Кот пил чай.", "Кто-то нарядил ёлка.", "Кот пил чай.") {
            openHomos(); waitFor("ответ", 60_000) { homosFound().let { it.isNotEmpty() && "%" !in it } }
            assertTrue(homosFound(), homosFound().endsWith(str(R.string.homos_none, "").removePrefix(". "))); assertEquals(0, homoRows().size)
        }
        reader(*paras(400).toTypedArray(), "Старый замок стоял на горе.") {
            openHomos(); waitFor("окно") { main { a.homos?.dialog?.isShowing == true } }
            tapOn(withText(R.string.cancel), isDialog())
            waitFor("поиск брошен", 15_000) { Thread.getAllStackTraces().keys.none { it.name == "book-homos" } }
        }
    }

    /** Пунктир: выключен - нет ничего; включен - только под своим словом; строку выключили - уходит. Чтецу страница та же. */
    @Test fun ownWordsUnderlined() {
        stress.writeText("берег б+ерег\nзамок зам+ок\n")
        fun nodes() = main { pv.nodeIds.map { pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(it)?.run { "$text $stateDescription" } } }
        fun lines() = main { android.graphics.PathMeasure(pv.fixPath, false).run { if (pv.fixPath.isEmpty) 0 else generateSequence(1) { it + 1 }.takeWhile { nextContour() }.count() + 1 } }
        lateinit var plain: List<String?>
        reader { Thread.sleep(1500); assertEquals(0, lines()); plain = nodes() }
        ReadingPrefs(ctx).markFixes = true
        reader {
            waitFor("два замка", 60_000) { lines() == 2 }
            assertEquals(plain, nodes())
            assertTrue(Dicts.switchLine(ctx.filesDir, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок", false)); main { PlayerService.refresh() }
            waitFor("ушел", 60_000) { lines() == 0 }
            fix("замок", 1); tapVowel(3); save()
            waitFor("правка книги", 60_000) { lines() == 1 }
        }
    }

    /** Омограф во всех книгах: совет добавить соседнее слово; с ним совета нет. Записи совет не мешает. */
    @Test fun homographAdvised() = reader {
        fun advice(on: Boolean) = tryFor { onView(withId(R.id.twoWays)).inRoot(isDialog()).check(matches(withEffectiveVisibility(if (on) Visibility.VISIBLE else Visibility.GONE))) }
        fix("замок", 0); tapVowel(3); advice(false)
        tapOn(withId(R.id.scopeAll), isDialog()); advice(true)
        onView(withText(R.string.save)).inRoot(isDialog()).check(matches(isEnabled()))
        addWord("Старый"); advice(false)
    }

    /** Окно "замок" на экране с таким поворотом и шрифтом. Крупный шрифт - только в ресурсах экрана, не в настройках телефона. */
    private inner class Win(val d: androidx.appcompat.app.AlertDialog, val what: String) {
        val scroll = v(R.id.phrase).parent.parent as android.widget.ScrollView
        fun v(id: Int): View = d.findViewById(id)!!
        fun y(v: View) = main { IntArray(2).also(v::getLocationOnScreen)[1] }
        val mode get() = y(v(R.id.mode))
        /** Верх окна и место переключателя без учета прокрутки. */
        fun at() = y(d.window!!.decorView) to mode + main { scroll.scrollY }
        fun click(id: Int) { main { v(id).performClick() }; Thread.sleep(400) }
        fun scrollTo(y: Int) { main { scroll.scrollTo(0, y) }; Thread.sleep(300) }
        fun whole(v: View) = main { android.graphics.Rect().let { v.getGlobalVisibleRect(it) && it.height() == v.height } }
        fun buttons(step: String) { for (b in listOf(-1, -2)) assertTrue("$what $step: кнопки", whole(d.getButton(b))) }
        private fun keys() = main { androidx.core.view.ViewCompat.getRootWindowInsets(d.window!!.decorView)!!.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) }
        fun keys(on: Boolean) {
            val m = ctx.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            main { v(R.id.readAs).let { if (on) { it.requestFocus(); m.showSoftInput(it, 0) } else m.hideSoftInputFromWindow(it.windowToken, 0) } }
            keysAre(on)
        }
        fun keysAre(on: Boolean) { waitFor("$what клавиатура $on", 10_000) { keys() == on }; Thread.sleep(700) }
    }
    private fun window(land: Boolean, font: Float, test: Win.() -> Unit) {
        ReadingPrefs(ctx).orientation = if (land) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
        reader {
            main { redress(a) { fontScale = font } }
            val p = paras[0]
            // как с чтецом или клавиатурой: фокус достается окну сразу, а открыться оно должно с начала
            ins.setInTouchMode(false)
            main { pv.onPronounce!!(p.start, listOf(p.text.indexOf("замок").let { p.start + it until p.start + it + 5 })) }
            waitFor("окно") { main { a.pronouncing?.dialog?.isShowing == true } }; waitFor("источник", 60_000) { why() != str(R.string.why_wait) }; Thread.sleep(1500)   // выехало, словари ответили
            Win(a.pronouncing!!.dialog, "$land $font").run {
                main { assertEquals("$what с начала", 0, scroll.scrollY); assertTrue("$what фокус ${d.currentFocus}", d.currentFocus?.parent === v(R.id.phrase)) }
                ins.setInTouchMode(true); test(); main { d.dismiss() }
            }
        }
    }

    /** Окно по центру, и разделы его не двигают: верх, переключатель и высота те же, прокрутили - переключатель под пальцем. Совет
     * двигает только низ. С клавиатурой окно поднимается, закрыли - возвращается. */
    @Test fun windowKeepsPlace() {
        for (land in listOf(false, true)) for (font in listOf(1f, 2f)) window(land, font) {
            val decor = d.window!!.decorView
            fun place() = at() to main { decor.height }
            val was = place()
            val free = main { android.graphics.Rect().also(decor::getWindowVisibleDisplayFrame) }
            val above = was.first.first - free.top; val below = free.bottom - was.first.first - was.second
            assertTrue("$what по центру: $above и $below", kotlin.math.abs(above - below) <= 2)
            val modes = listOf(R.id.modeReplace to R.id.readAs, R.id.modeSkip to R.id.skipBox, R.id.modeStress to R.id.stresses)
            fun same(step: String) { assertEquals("$what $step", was, place()); buttons(step) }
            for ((id, box) in modes) {
                click(id); same("раздел"); assertEquals("$what прокрутка", 0, main { scroll.scrollY })
                main { for ((_, b) in modes) assertEquals("$what: виден один раздел", b == box, v(b).isShown) }
            }
            click(R.id.modeReplace); keys(true); buttons("клавиатура")
            if (!land) { assertTrue("$what поле", whole(v(R.id.readAsBox))); if (font == 1f) assertTrue("$what поднялось", at().first < was.first.first) }
            keys(false); same("клавиатуру закрыли")
            keys(true); click(R.id.modeSkip); keysAre(false); same("ушли с замены"); assertFalse("$what фокус", main { v(R.id.readAs).isFocused })
            scrollTo(v(R.id.mode).top); val there = mode
            for ((id, _) in modes) { click(id); assertEquals("$what прокручено", there, mode); same("прокручено") }
            scrollTo(0); click(R.id.scopeAll); buttons("совет")
            // под советом бывают еще кнопки: окно выше прежнего, только если снизу места не осталось
            if (at() != was.first) main { android.graphics.Rect().also(decor::getWindowVisibleDisplayFrame).bottom }.let { b -> val low = at().first + main { decor.height }; assertTrue("$what совет: низ $low из $b", at().first < was.first.first && b - low <= 2) }
        }
    }

    /** Окно выше экрана с клавиатурой: поле видно и до низа можно докрутить. Закрыли - высота прежняя. */
    @Test fun scrolledWindowMakesRoomForKeyboard() = window(false, 2f) {
        for (id in listOf(R.id.addBefore, R.id.addAfter)) click(id)   // иначе "Ударение" влезает целиком
        scrollTo(dp(24)); assertEquals("прокрутилось", dp(24), main { scroll.scrollY }); val there = mode
        click(R.id.modeReplace); assertEquals("переключатель", there, mode)
        val was = at(); val full = main { scroll.height }
        keys(true)
        assertTrue("поле видно", whole(v(R.id.readAsBox))); buttons("клавиатура")
        scrollTo(9999); assertTrue("низ виден", whole(v(R.id.scopeAll))); buttons("докрутили")
        scrollTo(dp(24)); main { (v(R.id.readAs) as TextView).text = "замок." }; Thread.sleep(400)   // поле сейчас выше края, пальцем в него не попасть
        keys(false); assertEquals("высота вернулась", full, main { scroll.height }); assertEquals("место", was, at())
        // ушли с "Замены" при клавиатуре: она закрывается сама
        keys(true); click(R.id.modeSkip); keysAre(false); assertEquals("место", was, at())
    }
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    /** Подписи для чтеца и видимость кнопок окна. */
    @Test fun spokenLabels() = reader {
        fix("замок", 0)
        for (id in listOf(R.string.save, R.string.cancel)) onView(withText(id)).inRoot(isDialog()).check(matches(isDisplayed()))
        addWord("Старый")
        onView(withContentDescription("Старый")).inRoot(isDialog()).check(matches(withText("Старый")))
        onView(withContentDescription("замок")).inRoot(isDialog()).check(matches(withText("замок")))
        onView(withContentDescription(str(R.string.pron_add, "стоял"))).inRoot(isDialog()).check(matches(withText("стоял")))
    }

    private fun warned(text: String?) = tryFor { onView(withId(R.id.warn)).inRoot(isDialog())
        .check(matches(if (text == null) withEffectiveVisibility(Visibility.GONE) else withText(text))) }

    /** Правило, которого не будет слышно, говорит об этом до записи: свое и системное, которое длиннее. */
    @Test fun blockedRuleIsTold() {
        replace.writeText("замок = крепость\n")
        reader("Старый замок стоял на горе.", "Щелкнет замок на двери.", "Кто-то нарядил ёлка.") {
            fix("замок", 0); tapVowel(3)
            tapOn(withId(R.id.scopeAll), isDialog()); warned(str(R.string.pron_blocked, "замок"))
            tapOn(withId(R.id.scopePara), isDialog()); warned(null)
            tapOn(withText(R.string.cancel), isDialog())
            replace.writeText("")
            fix("замок", 1); tapVowel(1)
            // своя фраза короче системной "щелкнет замок"
            addWord("на"); tapOn(withId(R.id.scopeAll), isDialog()); warned(str(R.string.pron_blocked, "щелкнет замок"))
        }
    }

    /** Пишется то, что стоит в открытом разделе; следующее окно открывается на записанном. */
    @Test fun modeDecides() = reader {
        fix("замок", 0); tapVowel(3)
        tapOn(withId(R.id.modeReplace), isDialog()); type("крепость"); save()
        waitFor("замена") { store.all().single().edits.singleOrNull()?.replacement == "крепость" }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        fix("замок", 0); tryFor { assertEquals("крепость", field()); onView(withId(R.id.readAs)).inRoot(isDialog()).check(matches(isDisplayed())) }
        tapOn(withId(R.id.modeStress), isDialog())
        onView(withText(R.string.save)).inRoot(isDialog()).check(matches(not(isEnabled())))
        tapVowel(1); tapVowel(1); vowel(1).check(matches(isChecked()))   // касание отмеченной гласной выбор не снимает
        save()
        waitFor("ударение") { store.all().single().edits.singleOrNull()?.replacement == "з+амок" }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        fix("замок", 0); tryFor { vowel(1).check(matches(isChecked())) }
        tapOn(withId(R.id.modeSkip), isDialog()); save()
        waitFor("не читать") { store.all().single().edits.singleOrNull()?.replacement == "" }
    }

    /** Нажали "Прослушать" и сразу ушли с экрана, пока сверялись списки: в фоне не зазвучит, кнопка вернется. */
    @Test fun leavingCancelsPendingPreview() {
        replace.writeText("замок = крепость\n")
        reader {
            fix("замок", 0); tapVowel(3)
            tapOn(withId(R.id.scopeAll), isDialog()); warned(str(R.string.pron_blocked, "замок"))   // списки прочитаны
            val w = a.pronouncing!!; val listen = w.dialog.findViewById<Button>(R.id.listen)!!
            waitFor("слово дозвучало", 90_000) { main { w.preview } == null }
            main { listen.performClick(); assertNull(w.preview); w.leave() }   // leave зовет onStop
            Thread.sleep(1500)
            main { assertNull(w.preview); assertTrue(listen.isEnabled); assertEquals(str(R.string.pron_listen), listen.text.toString()) }
        }
    }

    /** Список пропал, пока открывали окно: подсказки нет, а выбрать и записать можно. */
    @Test fun lostListLeavesManualInput() = reader {
        File(root, "dicts/stress/Чужой.txt").mkdirs()   // каталог вместо файла: чтение бросит IOException
        File(root, "dicts/stress/${Dicts.SYSTEM}.txt").run { delete(); mkdirs() }
        fix("замок", 0); tapVowel(3); save()
        waitFor("записано") { store.all().single().edits.singleOrNull()?.replacement == "зам+ок" }
    }

    /** Android 6-7: фокус просится по-старому. Настоящий запрос, звук выключен. */
    @Test fun previewWithOldFocus() {
        SoundTrial.testOldFocus = true
        val audio = ctx.getSystemService(android.media.AudioManager::class.java)
        var lost = 0
        val other = android.media.AudioManager.OnAudioFocusChangeListener { lost = it }
        reader(*long) {
            read()
            fix("замок", 0); tapVowel(3); tapOn(withId(R.id.listen), isDialog())
            waitFor("звучит") { runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(R.string.pron_stop))) }.isSuccess }
            // фокус забрали - прослушивание встало
            @Suppress("DEPRECATION") main { audio.requestAudioFocus(other, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) }
            try { waitFor("остановлено", 5000) { runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(R.string.pron_listen))) }.isSuccess } }
            finally { @Suppress("DEPRECATION") main { audio.abandonAudioFocus(other) } }
            // звук забрали, пока книга ждала: после закрытия она сама не начинает
            tapOn(withText(R.string.cancel), isDialog()); closed()
            Thread.sleep(1500); assertFalse(now.playing)
        }
        assertEquals(0, lost)
    }

    /** Звук забрали, как при звонке, и он сразу вернулся. */
    private fun call(quiet: () -> Boolean) {
        val audio = ctx.getSystemService(android.media.AudioManager::class.java); val other = android.media.AudioManager.OnAudioFocusChangeListener {}
        @Suppress("DEPRECATION") main { audio.requestAudioFocus(other, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) }
        try { waitFor("остановлено", 5000, quiet) } finally { @Suppress("DEPRECATION") main { audio.abandonAudioFocus(other) } }
    }

    /** Книга встала из-за нижнего окна, а звонок застал пробу в верхнем: закрыли оба - сама не начинает. */
    @Test fun callOverUpperWindowStopsBook() {
        SoundTrial.testOldFocus = true
        stress.writeText("замок з+амок\n")
        reader(*long) {
            read(); fix("замок", 0); tapVowel(3); waitFor("слово дозвучало", 90_000) { main { a.pronouncing!!.preview } == null }; assertFalse(now.playing)
            tapOn(withId(R.id.scopeAll), isDialog()); onView(withId(R.id.changes)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo()); tapOn(withId(R.id.changes), isDialog()); changed { a.pronouncing!!.changes }
            main { a.pronouncing!!.changes!!.run { dialog.findViewById<RecyclerView>(R.id.hits)!!.getChildAt(0).findViewById<View>(R.id.homoListen).performClick(); assertNotNull(sounding) } }
            call { main { a.pronouncing!!.changes!!.sounding } == null }
            tapOn(withText(R.string.close), isDialog()); tapOn(withText(R.string.cancel), isDialog()); closed()
            Thread.sleep(1500); assertFalse("что изменится", now.playing)

            read(); openHomos(); waitFor("нашлись", 120_000) { homoRows().any { it.startsWith("замок:") } }
            tapOn(withText(homoRows().first { it.startsWith("замок:") }), isDialog()); waitFor("предложения") { homoRows().any { it.startsWith("Старый") } }
            fun tap(id: Int) = main { a.homos!!.dialog.findViewById<RecyclerView>(R.id.hits)!!.children.first { it.findViewById<TextView>(R.id.homoText)?.text?.startsWith("Старый") == true }.findViewById<View>(id).performClick() }
            tap(R.id.homoListen); waitFor("книга ждет") { !now.playing }
            tap(R.id.homoFix); title("замок"); tapOn(withId(R.id.listen), isDialog()); waitFor("звучит", 90_000) { main { a.pronouncing!!.preview } != null }
            call { main { a.pronouncing!!.preview } == null }
            tapOn(withText(R.string.cancel), isDialog()); closed(); tapOn(withText(R.string.close), isDialog())
            Thread.sleep(1500); assertFalse("омографы главы", now.playing)
        }
    }
}
