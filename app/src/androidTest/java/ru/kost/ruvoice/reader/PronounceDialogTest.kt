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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SynthJob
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
        for (k in Dicts.Kind.values()) Prefs(ctx).setOff(k, emptySet())
    }
    @After fun dropLists() { SynthJob.toModel = null; Dicts.testRoot = null; PronounceDialog.testOldFocus = false; root.deleteRecursively() }

    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)
    private fun reader(vararg book: String = arrayOf("Старый замок стоял на горе.", "Древний замок стоял у реки.", "Кто-то нарядил ёлка, вот так."), test: () -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java)
        .setData(file("p.fb2", fb2("Книга", listOf(book.toList()))))).use { sc ->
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
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Прочитать книгу до третьего абзаца: что ушло в модель. */
    private fun model(): String {
        sent.clear(); SynthJob.toModel = { sent += it.lowercase() }
        main { a.findViewById<View>(R.id.play).performClick() }
        waitFor("третий абзац", 120_000) { now.offset >= paras[2].start }
        return sent.joinToString(" ")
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
        stress.appendText("мука мук+а\n")   // дописали, пока видна "Отменить"
        undo(); waitFor("убрана только своя") { stress.readText() == "берег б+ерег\nмука мук+а\n" }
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
        sent.clear(); SynthJob.toModel = { sent += it.lowercase() }
        tapOn(withId(R.id.listen), isDialog())
        waitFor("пауза") { !now.playing }
        val at = now.offset
        fun label(t: Int) = runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(t))) }.isSuccess
        waitFor("звучит") { label(R.string.pron_stop) }
        waitFor("дочитано", 90_000) { label(R.string.preview) }
        val m = sent.joinToString(" ")
        assertTrue(m, "зам+ок" in m)
        assertEquals(at, now.offset); assertFalse(now.playing)
        assertTrue(store.all().single().edits.isEmpty()); assertEquals("", stress.readText() + replace.readText())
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
            tapOn(withId(R.id.scopePair), isDialog()); warned(str(R.string.pron_blocked, "щелкнет замок"))
        }
    }

    /** Действует последнее, что сделал человек: чип стирает поле, буквы снимают чип. */
    @Test fun lastChoiceWins() = reader {
        fun field(t: String) = tryFor { onView(withId(R.id.readAs)).inRoot(isDialog()).check(matches(withText(t))) }
        fix("замок", 0); tapVowel(3)
        onView(withId(R.id.readAs)).inRoot(isDialog()).perform(replaceText("крепость"))
        vowel(3).check(matches(isNotChecked())); save()
        waitFor("поле") { store.all().single().edits.singleOrNull()?.replacement == "крепость" }
        waitFor("окно закрыто") { main { a.hasWindowFocus() } }
        fix("замок", 0); field("крепость")
        tapVowel(1); field("")
        tapVowel(1); vowel(1).check(matches(isChecked()))   // касание отмеченной гласной выбор не снимает
        save()
        waitFor("чип") { store.all().single().edits.singleOrNull()?.replacement == "з+амок" }
    }

    /** Нажали "Прослушать" и сразу ушли с экрана, пока сверялись списки: в фоне не зазвучит, кнопка вернется. */
    @Test fun leavingCancelsPendingPreview() {
        replace.writeText("замок = крепость\n")
        reader {
            fix("замок", 0); tapVowel(3)
            tapOn(withId(R.id.scopeAll), isDialog()); warned(str(R.string.pron_blocked, "замок"))   // списки прочитаны
            val w = a.pronouncing!!; val listen = w.dialog.findViewById<Button>(R.id.listen)!!
            main { listen.performClick(); assertNull(w.preview); w.stop() }   // stop зовет onStop
            Thread.sleep(1500)
            main { assertNull(w.preview); assertTrue(listen.isEnabled); assertEquals(str(R.string.preview), listen.text.toString()) }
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
        PronounceDialog.testOldFocus = true
        val audio = ctx.getSystemService(android.media.AudioManager::class.java)
        var lost = 0
        val other = android.media.AudioManager.OnAudioFocusChangeListener { lost = it }
        reader {
            fix("замок", 0); tapVowel(3); tapOn(withId(R.id.listen), isDialog())
            waitFor("звучит") { runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(R.string.pron_stop))) }.isSuccess }
            // фокус забрали - прослушивание встало
            @Suppress("DEPRECATION") main { audio.requestAudioFocus(other, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) }
            try { waitFor("остановлено", 5000) { runCatching { onView(withId(R.id.listen)).inRoot(isDialog()).check(matches(withText(R.string.preview))) }.isSuccess } }
            finally { @Suppress("DEPRECATION") main { audio.abandonAudioFocus(other) } }
        }
        assertEquals(0, lost)
    }
}
