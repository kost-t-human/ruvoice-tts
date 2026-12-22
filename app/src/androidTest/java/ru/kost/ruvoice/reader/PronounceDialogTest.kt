package ru.kost.ruvoice.reader

import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.`is`
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.startsWith
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.player.PlayerService

/** Поправка произношения из книги. Списки "Основной" пользователя на время теста пустые, потом возвращаются как были. */
@RunWith(AndroidJUnit4::class)
class PronounceDialogTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val paras get() = PlayerService.doc!!.chapters[0].paras.filter { "амок" in it.text || "лка" in it.text }.takeLast(3)
    private val lists = Dicts.Kind.values().associateWith { Dicts.file(ctx.filesDir, it, Dicts.MAIN) }
    private val was = lists.mapValues { (_, f) -> f.takeIf { it.exists() }?.readBytes() }
    private val stress get() = lists.getValue(Dicts.Kind.STRESS)
    private val replace get() = lists.getValue(Dicts.Kind.REPLACE)

    @Before fun emptyLists() {
        for (f in lists.values) { f.parentFile!!.mkdirs(); f.writeText("") }
        for (k in Dicts.Kind.values()) assertTrue("Основной выключен", Prefs(ctx).enabledDictFiles(k).any { Dicts.name(it) == Dicts.MAIN })
        Prefs(ctx).setRule("verbose_log", true)
    }
    @After fun returnLists() { for ((k, f) in lists) was[k]?.let { f.writeBytes(it) } ?: f.delete() }

    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)
    private fun reader(test: () -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java)
        .setData(file("p.fb2", fb2("Книга", listOf(listOf("Старый замок стоял на горе.", "Древний замок стоял у реки.", "Кто-то нарядил ёлка, вот так.")))))).use { sc ->
        sc.onActivity { a = it }
        waitFor("страница") { main { pv.page } != null }
        test()
    }
    private fun tryFor(f: () -> Unit) { var last: Throwable? = null; for (i in 0..40) { last = runCatching(f).exceptionOrNull() ?: return; Thread.sleep(150) }; throw last!! }
    private fun title(word: String) = tryFor { onView(withText(str(R.string.pron_title, word))).inRoot(isDialog()).check(matches(isDisplayed())) }
    /** Долгое нажатие на слово и пункт меню о нем. */
    private fun fix(word: String, para: Int) {
        val p = paras[para]
        main { pv.onLongPress!!(p.start + p.text.indexOf(word) + 1, pv.width / 2f, pv.height / 2f) }
        tapOn(withText(str(R.string.pron_word, word)), isPlatformPopup())
        title(word)
    }
    private fun vowel(pos: Int) = onView(withTagValue(`is`(pos as Any))).inRoot(isDialog())
    private fun tapVowel(pos: Int) = tapOn(withTagValue(`is`(pos as Any)), isDialog())
    private fun save() = tapOn(withText(R.string.save), isDialog())
    private fun bar() = main { a.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
    private fun undo() = main { a.findViewById<Button>(com.google.android.material.R.id.snackbar_action).performClick() }
    private fun sent(from: Long) = SileroTtsService.journalSince(from).filter { "в модель: " in it }.joinToString(" ") { it.substringAfter("в модель: ").lowercase() }
    /** Прочитать книгу до третьего абзаца: что ушло в модель. */
    private fun model(): String {
        val from = SileroTtsService.journalSeq()
        main { a.findViewById<View>(R.id.play).performClick() }
        waitFor("третий абзац", 120_000) { now.offset >= paras[2].start }
        return sent(from)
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

    @Test fun undoReturnsFilesAndEdits() = reader {
        stress.writeText("берег б+ерег")
        fix("замок", 0); tapVowel(3); tapOn(withId(R.id.scopeAll), isDialog()); save()
        waitFor("строка") { bar()?.startsWith(str(R.string.pron_saved, "").trim()) == true }
        assertEquals("берег б+ерег\nзамок зам+ок\n", stress.readText())
        undo(); waitFor("список как был") { stress.readText() == "берег б+ерег" }
        waitFor("строка ушла") { bar() == null }
        fix("замок", 0); tapOn(withId(R.id.skip), isDialog()); save()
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

    /** "Прослушать" читает правку, но ничего не пишет и места не двигает; книга на это время на паузе. */
    @Test fun previewWritesNothing() = reader {
        main { a.findViewById<View>(R.id.play).performClick() }
        waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset }
        fix("замок", 0)
        tapVowel(3)
        val from = SileroTtsService.journalSeq()
        tapOn(withId(R.id.listen), isDialog())
        waitFor("пауза") { !now.playing }
        val at = now.offset
        fun label(t: Int) = runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(t))) }.isSuccess
        waitFor("звучит") { label(R.string.pron_stop) }
        waitFor("дочитано", 90_000) { label(R.string.preview) }
        val m = sent(from)
        assertTrue(m, "зам+ок" in m)
        assertEquals(at, now.offset); assertFalse(now.playing)
        assertTrue(store.all().single().edits.isEmpty()); assertEquals("", stress.readText() + replace.readText())
    }

    /** Правило, которого не будет слышно, говорит об этом до записи. */
    @Test fun blockedRuleIsTold() = reader {
        replace.writeText("замок = крепость\n")
        fix("замок", 0); tapVowel(3)
        tapOn(withId(R.id.scopeAll), isDialog())
        tryFor { onView(withId(R.id.warn)).inRoot(isDialog()).check(matches(withText(startsWith(str(R.string.pron_blocked, "").take(20))))) }
        onView(withId(R.id.readAs)).inRoot(isDialog()).perform(replaceText("крепость"))
        tryFor { onView(withId(R.id.warn)).inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.GONE))) }
    }
}
