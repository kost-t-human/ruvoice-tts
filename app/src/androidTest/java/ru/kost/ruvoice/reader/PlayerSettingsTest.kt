package ru.kost.ruvoice.reader

import android.content.Intent
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import org.hamcrest.Matchers.sameInstance
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Tone
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.BookSound
import ru.kost.ruvoice.audio.ChapterSound
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.audio.Wav
import ru.kost.ruvoice.player.Ahead
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.HeadsetKey
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.ShadePart
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.uiLocale
import ru.kost.ruvoice.text.Signs
import java.io.File

/** Настройки плеера: каждая строка пишет свое значение, чтение берет его на ходу. Prefs пользователя возвращает BookScreen. */
@RunWith(AndroidJUnit4::class)
class PlayerSettingsTest : BookScreen() {
    private lateinit var a: PlayerSettingsActivity
    private val p by lazy { PlayerPrefs(ctx) }
    private val r by lazy { ReadingPrefs(ctx) }
    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)

    private val VOICE = 0; private val TIMER = 1; private val CONTROL = 2; private val TEXT = 3; private val SCREEN = 4; private val BOOKS = 5

    private fun settings(tab: Int = VOICE, more: Boolean = false, test: (ActivityScenario<PlayerSettingsActivity>) -> Unit) =
        ActivityScenario.launch(PlayerSettingsActivity::class.java).use { sc ->
            sc.onActivity { a = it }
            tab(tab); if (more) more()
            test(sc)
        }
    private fun tab(i: Int) { main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(i)) } }; ins.waitForIdleSync() }
    private fun more() = main { a.findViewById<View>(R.id.more_settings).performClick() }

    private fun <V : View> all(root: View, type: Class<V>): List<V> =
        (if (type.isInstance(root)) listOf(type.cast(root)!!) else emptyList()) + ((root as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it), type) } } ?: emptyList())
    /** Строка с названием [title]. */
    private fun row(title: Int): View = a.findViewById<View>(R.id.rows).findViewWithTag(title)
    private fun shown(title: Int) = main { row(title).isShown }
    private fun flip(title: Int) = main { row(title).performClick() }
    private fun slide(title: Int, v: Float) = main { row(title).findViewById<Slider>(R.id.slider).value = v }
    private fun step(title: Int, button: Int) = main { row(title).findViewById<View>(button).performClick() }
    private fun value(title: Int) = main { row(title).findViewById<TextView>(R.id.hint).text.toString() }
    private fun pick(title: Int, i: Int) {
        main { row(title).performClick() }; choice(i, str(title))
    }
    /** Нажать строку [i] списка в окне. Не onData: тот докручивает список плавно и до последней строки длинного мог не доехать никогда. */
    private fun choice(i: Int, what: String = "$i") {
        lateinit var list: ListView
        waitFor("окно со списком: $what") { runCatching { onView(isAssignableFrom(ListView::class.java)).inRoot(isDialog()).check { v, e -> if (e != null) throw e; list = v as ListView } }.isSuccess }
        main { list.setSelection(i) }
        var row: View? = null
        waitFor("строка $i из ${list.count}: $what", 5000) { row = main { list.getChildAt(i - list.firstVisiblePosition) }; row != null }
        tapOn(sameInstance(row!!), isDialog())
    }

    @Test fun voiceSettingsPersist() = settings {
        assertNull("реплики книга читает по общему правилу", main { a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.quote_voice) })
        pick(R.string.ps_voice, 1); assertTrue(p.voice.isNotEmpty()); pick(R.string.ps_voice, 0); assertEquals("", p.voice)
        slide(R.string.reader_tempo, 1.45f); waitFor("темп") { p.tempo == 1.45f }
        step(R.string.reader_tempo, R.id.less); waitFor("темп на шаг") { p.tempo == 1.4f }
        slide(R.string.ps_loud, 0.1f); assertEquals("тише обычного", 0.1f, p.sound.gain); slide(R.string.ps_loud, 2.3f); assertEquals(2.3f, p.loudness); assertEquals("×${ReaderRules.tempo(2.3f, a.uiLocale)}", main { row(R.string.ps_loud).findViewById<TextView>(R.id.value).text.toString() })
        flip(R.string.ps_clear); assertTrue(p.clearVoice)
        flip(R.string.reader_read_notes); assertFalse(p.footnotes)
        flip(R.string.ps_tidy); assertTrue(r.tidySpaces)
    }

    /** Комната и мягкость: готовая сила и своя, число видно в строке и остается в списке. */
    @Test fun roomAndSoftness() = settings {
        assertEquals(str(R.string.ps_warn_none), value(R.string.ps_room))
        pick(R.string.ps_room, 2); assertEquals(22, p.room); assertEquals("${str(R.string.ps_room_medium)}, ${str(R.string.books_percent, 22)}", value(R.string.ps_room))
        main { row(R.string.ps_room).performClick() }; tapOn(withText(R.string.ps_power_enter), isDialog())
        onView(isAssignableFrom(android.widget.EditText::class.java)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.replaceText("28")); tapOn(withText(R.string.save), isDialog())
        waitFor("своя сила") { p.room == 28 }; assertEquals(str(R.string.books_percent, 28), value(R.string.ps_room)); assertEquals(28, p.sound.room)
        pick(R.string.ps_room, 0); assertEquals(0, p.room)
        pick(R.string.ps_soft, 1); assertEquals(4, p.softVoice); assertEquals(4, p.sound.soft)
    }

    /** Редкое на вкладке голоса. Кнопки темпа - одни на лист и настройки. */
    @Test fun voiceRarePersist() = settings(more = true) {
        fun chips() = main { all(a.findViewById(R.id.rows), com.google.android.material.chip.Chip::class.java).map { it.text.toString() } }
        fun words(all: List<Float>) = all.map { ReaderRules.tempo(it, a.uiLocale) }
        assertEquals(words(PlayerRules.TEMPOS), chips())
        main { row(R.string.ps_tempos).performClick() }; type("9"); tapOn(withText(R.string.save), isDialog())
        onView(withText(R.string.ps_tempos_bad)).inRoot(isDialog()).check(matches(isDisplayed())); assertEquals(PlayerRules.TEMPOS, p.tempos)
        type("1,6; 0,9"); tapOn(withText(R.string.save), isDialog()); waitFor("окно закрыто") { chips() == words(listOf(0.9f, 1.6f)) }
        assertEquals(listOf(0.9f, 1.6f), p.tempos); assertTrue(marked(R.string.ps_tempos))
        pick(R.string.ps_tempo_step, 2); assertEquals(0.25f, p.tempoStep)
        flip(R.string.ps_tempo_shared); assertTrue(p.tempoShared)
        pick(R.string.ps_note_words, 2); assertEquals(2, p.noteWords); assertEquals(str(R.string.ps_note_none), value(R.string.ps_note_words))
        assertEquals(str(R.string.ps_note_voice_same), value(R.string.ps_note_voice))
        val main = Voices.currentName(ctx)!!; val near = Voices.voiceNames(ctx).filter { it.substringBefore('/', "") == main.substringBefore('/', "") }
        pick(R.string.ps_note_voice, 1); assertEquals(near[0], p.noteVoice); assertEquals(Speaker.label(near[0]), value(R.string.ps_note_voice))
        slide(R.string.ps_note_tempo, 1.25f); assertEquals(1.25f, p.noteTempo); slide(R.string.ps_note_pitch, 0.8f); assertEquals(0.8f, p.notePitch)
        flip(R.string.reader_read_notes); for (t in listOf(R.string.ps_note_words, R.string.ps_note_voice, R.string.ps_note_tempo, R.string.ps_note_pitch)) assertFalse("сноски не читают, а строка о них видна", shown(t)); flip(R.string.reader_read_notes)
        pick(R.string.ps_image_words, 1); assertEquals(3, p.imageWords); pick(R.string.ps_image_words, 2); assertEquals(1, p.imageWords)
        pick(R.string.ps_brackets, 3); assertEquals(listOf(SkipRule.Brackets(false), SkipRule.Brackets(true)), p.brackets)
        assertEquals(str(R.string.signs_chess_auto), value(R.string.signs_chess))
        pick(R.string.signs_pairs, Signs.SCORE); pick(R.string.signs_math, Signs.MATH_OFF); pick(R.string.signs_chess, Signs.CHESS_ON); assertEquals(Signs(Signs.SCORE, Signs.MATH_OFF, Signs.CHESS_ON), p.signs)
        assertEquals(str(R.string.signs_score), value(R.string.signs_pairs))
        pick(R.string.ps_breaks, 2); assertEquals(2, p.breakPauses)
        assertEquals(str(R.string.ps_lead_auto), value(R.string.ps_lead)); pick(R.string.ps_lead, 1); assertEquals(0, p.leadIn); pick(R.string.ps_lead, 5); assertEquals(1500, p.leadIn); assertEquals(str(R.string.ps_ms, 1500), value(R.string.ps_lead))
        var sheet: android.app.Dialog? = null; var got = 0f
        try {
            main { sheet = ReaderSheets.tempo(a, 1f, {}) { got = it } }
            main { all(sheet!!.findViewById(R.id.tempos), Button::class.java).run { assertEquals(words(listOf(0.9f, 1.6f)).map { "×$it" }, map { it.text.toString() }) }
                sheet!!.findViewById<View>(R.id.faster).run { assertEquals(str(R.string.reader_faster, ReaderRules.tempo(0.25f, a.uiLocale)), contentDescription.toString()); performClick() } }
            waitFor("темп с листа") { got == 1.25f }
        } finally { main { sheet?.dismiss() } }
    }

    /** Свое число вместо готовых: в списке оно на своем месте и отмечено, за границей - ошибка у поля. У ползунка то же по нажатию на
     * название или значение, и между делениями. */
    @Test fun ownNumber() {
        fun sec(n: Int) = ctx.resources.getQuantityString(R.plurals.ps_seconds, n, n)
        fun bad(lo: Float, hi: Float) = str(R.string.ps_power_bad, ReaderRules.tempo(lo, ctx.uiLocale), ReaderRules.tempo(hi, ctx.uiLocale))
        p.motion = true
        settings(TIMER, more = true) {
            main { row(R.string.ps_shake_wait).performClick() }; tapOn(withText(R.string.ps_power_enter), isDialog())
            type("4"); tapOn(withText(R.string.save), isDialog()); onView(withText(bad(5f, 3600f))).inRoot(isDialog()).check(matches(isDisplayed()))
            type("45"); tapOn(withText(R.string.save), isDialog()); assertEquals(45, p.shakeSec); assertEquals(sec(45), value(R.string.ps_shake_wait))
            main { row(R.string.ps_shake_wait).performClick() }; onView(withText(sec(45))).inRoot(isDialog()).check(matches(isChecked()))
            choice(0); assertEquals("после своего - готовое", 30, p.shakeSec)
        }
        // деления у длинной паузы неровные, а вводят миллисекунды; "исходное" и у строки без имени ключа
        p.engineTone = false
        fun num(title: Int) = main { row(title).findViewById<TextView>(R.id.value).text.toString() }
        settings(VOICE) {
            main { row(R.string.ps_pause_paragraph).findViewById<View>(R.id.head).performClick() }
            type("720"); tapOn(withText(R.string.save), isDialog()); assertEquals(720, p.pauseParagraph); assertTrue(num(R.string.ps_pause_paragraph), "720" in num(R.string.ps_pause_paragraph))
            main { row(R.string.ps_pause_paragraph).findViewById<View>(R.id.head).performClick() }
            tapOn(withText(R.string.ps_terms_default), isDialog()); tapOn(withText(R.string.save), isDialog()); assertEquals(ru.kost.ruvoice.player.BooksFile.PLAYER_DEFAULTS.getValue("pauseParagraph"), p.pauseParagraph)
            main { row(R.string.reader_tempo).findViewById<View>(R.id.head).performClick() }; type("1,23"); tapOn(withText(R.string.save), isDialog()); assertEquals(1.23f, p.tempo)
        }
        settings(TEXT) {
            main { row(R.string.ps_lines).findViewById<View>(R.id.head).performClick() }
            type("1,27"); tapOn(withText(R.string.save), isDialog()); assertEquals(1.27f, r.lineSpacing)
            assertEquals(ReaderRules.tempo(1.27f, ctx.uiLocale), main { row(R.string.ps_lines).findViewById<TextView>(R.id.value).text.toString() })
        }
    }

    /** Готовый звук удаляют кнопкой: файлов нет, кнопки тоже, настройка остается. */
    @Test fun readyAudioIsDeleted() {
        val root = File(ctx.cacheDir, "test-ahead"); Ahead.testRoot = root; p.aheadMinutes = 60
        fun drop() = a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.ps_ahead_drop)
        try {
            File(root, "x").apply { mkdirs() }.resolve("0.k").writeBytes(ByteArray(3_000_000))
            settings(BOOKS) {
                waitFor("кнопка") { main { drop().visibility == View.VISIBLE } }
                main { drop().performClick() }; waitFor("удалено") { !root.exists() && main { drop().visibility == View.GONE } }
                assertEquals(60, p.aheadMinutes)
            }
        } finally { Ahead.testRoot = null; root.deleteRecursively() }
    }

    /** Звук впрок: выключен, со сроком и строкой о готовом, пока включен; выключили - файлов нет. */
    @Test fun aheadSettingPersists() {
        val root = File(ctx.cacheDir, "test-ahead"); Ahead.testRoot = root
        try {
            settings(BOOKS) {
                assertEquals(0, p.aheadMinutes); assertFalse(shown(R.string.ps_ahead_term)); assertFalse(shown(R.string.ps_ahead_ready))
                flip(R.string.ps_ahead); assertEquals(60, p.aheadMinutes); assertEquals(ctx.resources.getQuantityString(R.plurals.ps_hours, 1, 1), value(R.string.ps_ahead_term))
                waitFor("сколько готово") { main { a.findViewById<View>(R.id.rows).findViewWithTag<TextView>(R.string.ps_ahead_ready).text.toString() } == str(R.string.ps_ahead_ready, 0, 0) }
                pick(R.string.ps_ahead_term, 0); assertEquals(30, p.aheadMinutes); pick(R.string.ps_ahead_term, 3); assertEquals(480, p.aheadMinutes)
                // служба пишет, пока настройки открыты: число меняется само, и от нового файла в той же папке тоже
                for (n in 1..2) {
                    File(root, "x").apply { mkdirs() }.resolve("$n.k").writeBytes(java.nio.ByteBuffer.allocate(3_000_000).putInt(0).putInt(120_000).array())
                    waitFor("готового $n") { main { a.findViewById<View>(R.id.rows).findViewWithTag<TextView>(R.string.ps_ahead_ready).text.toString() } == str(R.string.ps_ahead_ready, 2 * n, 3 * n) }
                }
                flip(R.string.ps_ahead); assertEquals(0, p.aheadMinutes); assertFalse(shown(R.string.ps_ahead_term))
                waitFor("готовое удалено") { !root.exists() }
            }
        } finally { Ahead.testRoot = null; root.deleteRecursively() }
    }

    private fun marked(title: Int) = main { row(title).findViewById<TextView>(R.id.title).run { assertEquals(contentDescription != null, "●" in text); contentDescription?.toString() } } == str(R.string.ps_changed, str(title))
    /** Прошлая плашка могла еще уезжать, а "Отменить" есть и на ней. */
    private fun undo() { Thread.sleep(700); tapOn(withText(R.string.undo), RootMatchers.DEFAULT) }
    private fun raw() = listOf("player", "reading").flatMap { n -> ctx.getSharedPreferences(n, android.content.Context.MODE_PRIVATE).all.entries.map { it.key to it.value } }.toMap()

    /** Точка и слово "изменено", пока значение не исходное; долгое нажатие и действие чтеца возвращают, "Отменить" - обратно. */
    @Test fun changedRowGoesBack() = settings {
        assertFalse(marked(R.string.ps_clear)); assertFalse(main { row(R.string.ps_clear).isLongClickable })
        flip(R.string.ps_clear); assertTrue(marked(R.string.ps_clear))
        main { row(R.string.ps_clear).performLongClick() }; assertFalse(p.clearVoice); assertFalse(marked(R.string.ps_clear))
        undo(); assertTrue(p.clearVoice); assertTrue(marked(R.string.ps_clear))
        flip(R.string.ps_clear); assertFalse("вернули сами", marked(R.string.ps_clear))
        // ползунок: жмут на название, чтецу слово в имени ползунка, а действие у кнопок по бокам
        slide(R.string.ps_loud, 2f); assertTrue(marked(R.string.ps_loud))
        fun said() = main { row(R.string.ps_loud).findViewById<View>(R.id.slider).contentDescription.toString() }
        assertEquals(str(R.string.ps_changed, str(R.string.ps_loud)), said())
        fun action(v: Int) = main { row(R.string.ps_loud).findViewById<View>(v).let { b -> b.createAccessibilityNodeInfo().actionList.firstOrNull { it.label?.toString() == str(R.string.ps_back) }?.let { b.performAccessibilityAction(it.id, null) } } }
        assertEquals(true, action(R.id.less)); assertEquals(1f, p.loudness); assertEquals(str(R.string.ps_loud), said()); assertNull("нечего возвращать", action(R.id.greater))
        // темп уходит и плееру
        slide(R.string.reader_tempo, 1.5f); assertTrue(marked(R.string.reader_tempo)); main { row(R.string.reader_tempo).findViewById<View>(R.id.head).performLongClick() }; assertEquals(1f, p.tempo)
        undo(); assertEquals(1.5f, p.tempo)
    }

    /** Все настройки не такие, как были: отмечена каждая строка, кроме голоса, жестов и измеренных сил; вкладка целиком возвращается к
     * исходному, а "Отменить" - до последнего ключа, хотя из-за темы экран построен заново. */
    @Test fun wholeTabGoesBack() {
        val names = Voices.voiceNames(ctx)
        p.run { voice = names[0]; tempo = 1.5f; loudness = 2f; clearVoice = true; room = 22; softVoice = 6; withMusic = true; navigatorPause = true; headset = HeadsetKey.entries.associateWith { HeadsetAct.MARK }; headsetMarkSound = false
            skipShort = 3; skipLong = 20; footnotes = false; highlightWord = true; timerTerms = listOf(5, 50); timerMinutes = 5; timerEveryStart = true; timerNight = true; timerNightFrom = 21; timerNightTo = 7; timerSeconds = false
            timerWarning = 0; timerPause = true; motion = false; motionThreshold = 0.4f; stirThreshold = 0.2f; motionMode = 1; motionVibrate = false; resumeFromAsleep = false; illustrationArtwork = false; keepBooks = false; covers = false; coverSize = 200; aboutLines = 3; fullTitles = true; keepFilter = true; openList = true; readShared = true; nextFile = false; nextSeries = PlayerRules.SERIES_NEVER; recordKbps = 48
            aheadMinutes = 30; aheadMb = 200; aheadDays = 3; secondPress = true; secondPressSec = 30; asleepBack = 5; asleepBackMin = 3
            engineTone = false; pauseSentence = 500; pauseParagraph = 12_000; pauseComma = 0; pauseDash = 0; pitch = 0.8f; timerChapterMin = 5; pressExtends = false; imageStop = -1; faceDownPause = true; whereAloud = true; barChapter = true; sayNote = true
            duckPercent = 10; callResume = false; pauseBack = 3; markBack = 2; markVibrate = false; holdMinutes = 60; backCloses = true; otherCloses = true; backSeconds = -1; backOver = 0; returnMin = 15; readingSeconds = 10; shadeFirst = HeadsetAct.TEMPO; shadeSecond = HeadsetAct.NOTHING; noteOpens = 2; shadeLine = setOf(ShadePart.LEFT); sideShort = HeadsetAct.PARA_FORWARD; sideLong = HeadsetAct.NEXT_CHAPTER; panelTimer = true
            tempos = listOf(1f, 3f); tempoStep = 0.1f; tempoShared = true; noteWords = 1; noteVoice = names[1]; noteTempo = 1.2f; notePitch = 0.8f; imageWords = 2; skipBrackets = 3; signPairs = 3; signMath = 2; signChess = 2; breakPauses = 0; chapterSound = "нет.wav"; leadIn = 1000
            timerWarnSec = 30; timerMoreMin = 5; timerTouch = 1; timerVolume = false; shakeSec = 30; timerAgain = true }
        r.run { fontSizeSp = 30f; typeface = "mono"; lineSpacing = 1.5f; paraSpacingEm = 0.6f; headGapEm = 2f; headBreak = false; marginDp = 30; marginTopDp = 2; marginBottomDp = 2; redLineEm = 0f; justify = false; justifyShort = true; bold = true; large = true; letterSpacingEm = 0.06f; widows = false
            hyphenation = Hyphenation.NONE; theme = ReaderTheme.OWN; ownBg = 0xFF14213A.toInt(); ownText = 0xFFFFFFFF.toInt(); ownMark = 0xFFFFFF00.toInt(); paperDay = "101010-000000-202020-1.jpg"; paperNight = paperDay; paperTile = true; paperVeil = 50; highlightDay = 2; highlightNight = HIGHLIGHT_PLAIN; selectDay = 1; selectNight = 4; markingDay = Marking.WEAK; markingNight = Marking.WEAK; head = listOf(HeadPart.BOOK); brightness = 0.5f; orientation = ScreenOrientation.LOCKED; keepScreenOn = KeepScreenOn.ALWAYS; volumeKeysTurnPages = false; dimImagesAtNight = false
            volumeKeysAloud = VolumeAloud.PARAGRAPH; volumeKeysWithReader = true; pageNotes = true; noteSize = 95; tidySpaces = true; tapZonesMirrored = true; sleptBar = false; markNotes = true; markOrder = MarkOrder.NEW; searchNear = true; markFixes = true; wordApps = true; spellWord = true; fixScope = 3; headings = Headings.LARGER; pinchFont = true
            headButtons = listOf(BookAct.AUTO); holdMs = 300; tapCenter = TapCenter.PANEL; tapSides = TapSides.FORWARD; tapEdge = 4; tapTop = TapBand.PREV; tapBottom = TapBand.NEXT; tapBand = 3; holdText = HoldText.FIX; readFromWord = true; doubleTap = true; edgeLight = EdgeLight.NONE; edgeThirds = 3; twoFingers = TwoFingers.BOTH; swipePanel = false; swipeUp = false; panelHidden = true
            scroll = true; scrollFollow = ScrollFollow.CENTER; scrollSmooth = false; scrollWhole = true; turnLook = TurnLook.CURL; turnMs = 700; turnVoice = false; fullScreen = true; hideHeader = true; headerPlace = HeaderPlace.BELOW; screenMinutes = 45; autoSpeed = 300 }
        // исходное у стиля - "как в системе", отметка у него; ворочание замечают, как и было; остальное не сбрасывается
        val plain = setOf(R.string.ps_voice, R.string.ps_equalizer, R.string.ps_lead_try, R.string.help_title, R.string.ps_tune, R.string.ps_stir, R.string.ps_bright, R.string.reader_night, R.string.signs_book, R.string.places_folder, R.string.fe_title, R.string.ps_bars, R.string.ui_look)
        Ahead.testRoot = File(ctx.cacheDir, "test-ahead")
        try {
            settings { for (t in VOICE..BOOKS) {
                tab(t)
                fun views() = all(a.findViewById(R.id.rows), View::class.java).filter { it.tag is Int && it.findViewById<View>(R.id.title) != null }
                fun rows() = main { views().map { it.tag as Int } }
                // одним заходом: по строке за раз медленный телефон не успевал до конца плашки "Отменить"
                fun own() = main { views().filter { it.findViewById<View>(R.id.title).contentDescription == str(R.string.ps_changed, str(it.tag as Int)) }.map { it.tag as Int } }
                own().let { mine -> assertEquals("вкладка $t", emptyList<String>(), rows().filter { (it in mine) == it in plain }.map { str(it) }) }
                val was = raw(); val old = a
                // тема книги темная, исходная светлая: экран строится заново и на возврате, и на отмене
                val rebuilt = t == SCREEN && main { ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES }
                fun again(old: PlayerSettingsActivity) { if (rebuilt) waitFor("построен заново") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== old }?.also { a = it } != null } }
                main { a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.ps_reset).performClick() }
                assertEquals(rows().count { it !in plain }, main { (a.dialog as AlertDialog).listView.count })
                tapOn(withText(R.string.ps_reset_do), isDialog())
                again(old)
                assertEquals("вкладка $t", emptyList<String>(), own().map { str(it) })
                assertEquals(names[0], p.voice)
                val light = a; undo(); waitFor("вкладка $t: все как было") { raw() == was }; again(light)
            } }
        } finally { Ahead.testRoot!!.deleteRecursively(); Ahead.testRoot = null }
    }

    /** Галочка снята - строка остается; измеренная сила движений не сбрасывается; менять нечего - так и сказано. */
    @Test fun resetAsksAndSparesCalibration() {
        p.motion = true; p.motionThreshold = 1.3f; p.stirThreshold = 0.33f
        settings(TIMER) {
            flip(R.string.ps_timer_every); pick(R.string.ps_warn, 1); assertFalse(marked(R.string.ps_power)); assertFalse(marked(R.string.ps_stir_power))
            main { a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.ps_reset).performClick() }
            choice(1); tapOn(withText(R.string.ps_reset_do), isDialog())
            assertFalse(p.timerEveryStart); assertEquals("галочку сняли", 1, p.timerWarning); assertEquals(1.3f, p.motionThreshold); assertEquals(0.33f, p.stirThreshold)
            pick(R.string.ps_warn, 2)
            main { a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.ps_reset).performClick() }
            waitFor("нечего возвращать") { main { all(a.window.decorView, TextView::class.java).any { it.text == str(R.string.ps_reset_none) } } }
        }
    }

    /** Свой список сроков без обычных 30 минут: исходный срок - ближайший; вернули список - срок снова из него. Кнопки наушников - по одной. */
    @Test fun compositeRowsGoBack() = settings(TIMER, more = true) {
        p.timerTerms = listOf(5, 25, 100); p.timerMinutes = 100; main { a.recreate() }; waitFor("заново") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== a }?.also { a = it } != null }
        assertTrue(marked(R.string.ps_timer)); main { row(R.string.ps_timer).performLongClick() }; assertEquals(25, p.timerMinutes); assertFalse(marked(R.string.ps_timer))
        main { row(R.string.ps_terms).performLongClick() }; assertEquals(PlayerRules.TIMER_TERMS, p.timerTerms); assertTrue(p.timerMinutes in p.timerTerms)
        undo(); assertEquals(listOf(5, 25, 100), p.timerTerms); assertEquals(25, p.timerMinutes)
        tab(CONTROL)
        pick(R.string.ps_headset_next, act(HeadsetAct.MARK)); pick(R.string.ps_headset_previous, act(HeadsetAct.NOTHING))
        main { row(R.string.ps_headset_next).performLongClick() }
        assertEquals(HeadsetAct.FORWARD, p.headset[HeadsetKey.NEXT]); assertEquals("чужая кнопка сброшена", HeadsetAct.NOTHING, p.headset[HeadsetKey.PREVIOUS])
    }

    /** Набрать [word] в поиске; строки ответа. */
    private fun search(word: String): List<TextView> {
        main { a.findViewById<View>(R.id.settings_search).performClick() }
        val d = a.dialog as AlertDialog; val said = d.findViewById<TextView>(R.id.found)!!; val list = d.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hits)!!
        assertEquals(str(R.string.ps_find_hint), main { said.text.toString() })
        type(word); waitFor("ответ на '$word'") { main { said.text.toString() } != str(R.string.ps_find_hint) }; ins.waitForIdleSync()
        val n = main { list.adapter!!.itemCount }
        assertEquals(if (n == 0) str(R.string.ps_found_none) else ctx.resources.getQuantityString(R.plurals.ps_found, n, n), main { said.text.toString() })
        waitFor("строки") { main { list.childCount > 0 } || n == 0 }
        return main { (0 until list.childCount).map { list.getChildAt(it) as TextView } }
    }
    private fun List<TextView>.of(title: Int) = main { first { it.text.startsWith(str(title) + "\n") } }
    private fun at() = main { a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition }
    private fun inView(title: Int) = waitFor("на экране: ${str(title)}", 3000) { main { val v = row(title); val r = android.graphics.Rect(); v.isShown && v.getGlobalVisibleRect(r) && r.height() == v.height && v.alpha == 1f } }

    /** Нашли на другой вкладке под "Дополнительно" - вкладка открыта, раскрыта и прокручена к строке. Скрытая - с причиной, и нажатие
     * ведет к той, что ее прячет. */
    @Test fun searchLeadsToRow() = settings {
        tapOn(sameInstance(search(str(R.string.ps_timer_seconds)).of(R.string.ps_timer_seconds)), isDialog())
        waitFor("вкладка таймера") { at() == TIMER }; inView(R.string.ps_timer_seconds)
        val night = search(str(R.string.ps_night_from)).of(R.string.ps_night_from)
        assertTrue(main { night.text.toString() }, str(R.string.ps_need_on, str(R.string.ps_night)) in main { night.text.toString() })
        tapOn(sameInstance(night), isDialog()); inView(R.string.ps_night)
        // у строки свои слова: "звонок" - это про музыку
        val call = str(R.string.ps_find_hint).split(':', '：', ',', '、')[1]
        tapOn(sameInstance(search(call).of(R.string.ps_music)), isDialog()); waitFor("управление") { at() == CONTROL }; inView(R.string.ps_music)
        // жалоба словами человека: "запускается само", "выскакивает"
        search(str(R.string.ps_words_center).split(", ")[3]).of(R.string.ps_tap_center); tapOn(withText(R.string.close), isDialog())
        search(str(R.string.ps_words_edges).split(", ").last()).of(R.string.ps_swipe_up); tapOn(withText(R.string.close), isDialog())
        assertEquals(0, search("ъъъ").size); tapOn(withText(R.string.close), isDialog())
    }

    /** Галочка "Только изменённые": без слова - все, что меняли, со словом - только среди них. */
    @Test fun searchOnlyChanged() {
        for (n in listOf("player", "reading")) ctx.getSharedPreferences(n, android.content.Context.MODE_PRIVATE).edit().clear().commit()   // часть уже сменил setUpScreen
        settings(BOOKS) {
            fun answer(open: AlertDialog) = main { open.findViewById<TextView>(R.id.found)!!.text.toString() }
            main { a.findViewById<View>(R.id.settings_search).performClick() }
            val empty = a.dialog as AlertDialog
            main { empty.findViewById<View>(R.id.onlyChanged)!!.performClick() }; assertEquals(main { all(empty.findViewById(R.id.hits)!!, TextView::class.java).joinToString { it.text } }, str(R.string.ps_find_unchanged), answer(empty)); main { empty.dismiss() }
            flip(R.string.ps_keep_books)
            main { a.findViewById<View>(R.id.settings_search).performClick() }
            val d = a.dialog as AlertDialog
            main { d.findViewById<View>(R.id.onlyChanged)!!.performClick() }; assertEquals(ctx.resources.getQuantityString(R.plurals.ps_found, 1, 1), answer(d))
            type(str(R.string.ps_timer)); waitFor("среди изменённых таймера нет") { answer(d) == str(R.string.ps_found_none) }
            main { d.dismiss() }
        }
    }

    /** "Настроить" в листах темпа и таймера открывает настройки сразу на своей строке. */
    @Test fun sheetsLeadToTheirRows() {
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("a.fb2", fb2("Старый мост", listOf(paras(12)))))).use {
            for ((button, link, tab, title) in listOf(listOf(R.id.timer, R.id.timerSettings, TIMER, R.string.ps_timer), listOf(R.id.tempo, R.id.tempoSettings, VOICE, R.string.reader_tempo))) {
                waitFor("страница") { (resumed() as? ReaderActivity)?.let { b -> main { b.pv.page != null } } == true }
                val book = resumed()!!; main { book.findViewById<View>(button).performClick() }
                onView(withId(link)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo()); tapOn(withId(link), isDialog())
                waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
                assertEquals(tab, at()); inView(title)
                main { a.finish() }
            }
        }
    }

    /** Список остается в памяти до смены файла: запись та же самая, а не равная. */
    @Test fun keepBooksPersists() = settings(BOOKS) {
        fun kept(): Boolean { store.put(BookEntry("content://a", "Мост", "", 0, 1, emptyList(), null, false, emptyList())); return store.get("content://a") === store.get("content://a") }
        assertTrue(kept()); flip(R.string.ps_keep_books); assertFalse(p.keepBooks); assertFalse(kept())
        flip(R.string.ps_keep_books); assertTrue(kept())
        assertFalse(p.keepFilter); flip(R.string.ps_keep_filter); assertTrue(p.keepFilter)
        assertFalse(p.readShared); flip(R.string.ps_shared); assertTrue(p.readShared)
        pick(R.string.ps_icon, 1); assertTrue(p.openList); pick(R.string.ps_icon, 0); assertFalse(p.openList)
        more(); assertTrue(p.nextFile); pick(R.string.ps_next_file, 1); assertFalse(p.nextFile)
        assertEquals(PlayerRules.SERIES_OFFER, p.nextSeries); pick(R.string.ps_next_series, 1); assertEquals(PlayerRules.SERIES_SELF, p.nextSeries); pick(R.string.ps_next_series, 2); assertEquals(PlayerRules.SERIES_NEVER, p.nextSeries)
        assertEquals(64, p.recordKbps); assertEquals(str(R.string.ps_record_kbps, 64, 30), value(R.string.ps_record)); pick(R.string.ps_record, 0); assertEquals(48, p.recordKbps)
        assertFalse(r.markNotes); flip(R.string.ps_mark_notes); assertTrue(r.markNotes)
        assertFalse(r.markFixes); flip(R.string.ps_mark_fixes); assertTrue(r.markFixes)
        assertFalse(r.wordApps); flip(R.string.reader_word_apps); assertTrue(r.wordApps)
        assertFalse(r.spellWord); flip(R.string.reader_signs); assertTrue(r.spellWord)
        assertTrue(p.covers); flip(R.string.ps_covers); assertFalse(p.covers); pick(R.string.ps_cover_size, 2); assertEquals(200, p.coverSize); flip(R.string.ps_full_titles); assertTrue(p.fullTitles)
    }

    /** Группы на каждой вкладке - заголовки для чтеца; у группы, где все скрыто, заголовка нет. */
    @Test fun groupsAreHeadings() = settings {
        fun heads() = main { all(a.findViewById(R.id.rows), TextView::class.java).filter { it.isShown && androidx.core.view.ViewCompat.isAccessibilityHeading(it) }.map { it.text.toString() } }
        for ((t, want) in mapOf(VOICE to R.string.ps_group_sound, TIMER to R.string.ps_group_asleep, CONTROL to R.string.ps_group_page, TEXT to R.string.ps_group_lines, SCREEN to R.string.ps_group_light, BOOKS to R.string.ps_group_list)) {
            tab(t); assertTrue("вкладка $t: ${heads()}", str(want) in heads())
        }
        tab(CONTROL); assertFalse("свернуто, а заголовок виден", str(R.string.ps_group_shade) in heads()); more(); assertTrue(str(R.string.ps_group_shade) in heads())
    }

    @Test fun controlSettingsPersist() = settings(CONTROL, more = true) {
        slide(R.string.ps_skip_short, 5f); assertEquals(5, p.skipShort); slide(R.string.ps_skip_long, 50f); assertEquals(50, p.skipLong)
        // кнопками до любого значения: жест чтеца на таком ползунке прыгает через два
        step(R.string.ps_skip_long, R.id.greater); assertEquals("за краем", 50, p.skipLong)
        step(R.string.ps_skip_long, R.id.less); assertEquals(49, p.skipLong); step(R.string.ps_skip_long, R.id.greater); assertEquals(50, p.skipLong)
        assertEquals(str(R.string.ps_navigator_quiet), value(R.string.ps_navigator))
        for ((i, n) in listOf(50, 20, 10).withIndex()) { pick(R.string.ps_navigator, i); assertEquals(n, p.duckPercent); assertFalse(p.navigatorPause) }
        pick(R.string.ps_navigator, 3); assertTrue(p.navigatorPause)
        for ((i, n) in listOf(-1, -2, 0, 1, 2, 3, 5, 10).withIndex().reversed()) { pick(R.string.ps_pause_back, i); assertEquals(n, p.pauseBack) }
        flip(R.string.ps_call_resume); assertFalse(p.callResume)
        for (i in 2 downTo 0) { pick(R.string.ps_mark_back, i); assertEquals(i, p.markBack) }
        flip(R.string.ps_mark_vibrate); assertFalse(p.markVibrate)
        for ((i, n) in listOf(10, 30, 60, 180).withIndex().reversed()) { pick(R.string.ps_hold, i); assertEquals(n, p.holdMinutes) }
        for ((i, a) in HeadsetAct.SIDES.withIndex().reversed()) { pick(R.string.ps_side_short, i); assertEquals(a, p.sideShort); pick(R.string.ps_side_long, i); assertEquals(a, p.sideLong) }
        flip(R.string.ps_panel_timer); assertTrue(p.panelTimer)
        slide(R.string.auto_speed, 300f); assertEquals(300, r.autoSpeed); flip(R.string.auto_button); assertEquals(BookAct.AUTO, r.headButtons.last()); flip(R.string.auto_button); assertFalse(BookAct.AUTO in r.headButtons)
        for ((i, a) in HeadsetAct.SHADE.withIndex().reversed()) { pick(R.string.ps_shade_first, i); assertEquals(a, p.shadeFirst); pick(R.string.ps_shade_second, i); assertEquals(a, p.shadeSecond) }
        for (i in 2 downTo 0) { pick(R.string.ps_note_opens, i); assertEquals(i, p.noteOpens) }
        main { row(R.string.ps_shade_line).performClick() }; tapOn(withText(R.string.ps_shade_left), isDialog()); tapOn(withText(R.string.save), isDialog()); assertEquals(ShadePart.entries.toSet() - ShadePart.SAY, p.shadeLine)
        for (i in 2 downTo 0) { pick(R.string.ps_back_over, i); assertEquals(i, p.backOver); for (t in listOf(R.string.ps_back_shown, R.string.ps_reading_shown)) assertEquals("срок кнопки, которой нет", i != 2, shown(t)) }
        for ((i, n) in listOf(5, 10, 30, -1).withIndex().reversed()) { pick(R.string.ps_back_shown, i); assertEquals(n, p.backSeconds) }
        for ((i, n) in listOf(5, 10, 30, -1).withIndex()) { pick(R.string.ps_reading_shown, i); assertEquals(n, p.readingSeconds) }
        for ((i, n) in listOf(0, 1, 5, 15, -1).withIndex()) { pick(R.string.ps_return, i); assertEquals(n, p.returnMin) }
        flip(R.string.ps_music); assertTrue(p.withMusic); assertFalse("без фокуса о подсказках не узнать", shown(R.string.ps_navigator))
        assertEquals("строка про чтец без него", ScreenReaders.anyActive(ctx), shown(R.string.ps_volume_reader))
        flip(R.string.ps_volume_reader); assertTrue(r.volumeKeysWithReader)
        flip(R.string.ps_volume); assertFalse(r.volumeKeysTurnPages); assertFalse(shown(R.string.ps_volume_reader))
        assertEquals(str(R.string.ps_volume_aloud_usual), value(R.string.ps_volume_aloud))
        for (v in VolumeAloud.entries.reversed()) { pick(R.string.ps_volume_aloud, v.ordinal); assertEquals(v, r.volumeKeysAloud); assertEquals("чтецу есть о чем", v.act != null && ScreenReaders.anyActive(ctx), shown(R.string.ps_volume_reader)) }
        pick(R.string.ps_volume_aloud, 1); assertEquals("шаг короткой перемотки", str(R.string.ps_volume_aloud_step, ctx.resources.getQuantityString(R.plurals.ps_sentences, 5, 5)), value(R.string.ps_volume_aloud))
        for ((i, n) in listOf(0, 5, 10, -1).withIndex().reversed()) { pick(R.string.ps_image, i); assertEquals(n, p.imageStop) }
        flip(R.string.ps_face_down); assertTrue(p.faceDownPause)
        pick(R.string.ps_bar, 1); assertTrue(p.barChapter); assertEquals(str(R.string.ps_bar_chapter), value(R.string.ps_bar))
        flip(R.string.ps_mirror); assertTrue(r.tapZonesMirrored)
        assertFalse(r.pinchFont); flip(R.string.ps_pinch); assertTrue(r.pinchFont)
        for (t in TwoFingers.entries.reversed()) { pick(R.string.ps_two, t.ordinal); assertEquals(t, r.twoFingers) }
        for (c in TapCenter.entries.reversed()) { pick(R.string.ps_tap_center, c.ordinal); assertEquals(c, r.tapCenter) }
        for (h in HoldText.entries.reversed()) { pick(R.string.ps_hold_text, h.ordinal); assertEquals(h, r.holdText) }
        pick(R.string.ps_tap_center, TapCenter.WORD.ordinal); assertFalse("одно касание уже открывает меню", shown(R.string.ps_double)); pick(R.string.ps_tap_center, 0)
        assertEquals(0, r.holdMs); pick(R.string.ps_hold_ms, 2); assertEquals(300, r.holdMs)
        assertFalse(r.readFromWord); flip(R.string.ps_from_word); assertTrue(r.readFromWord)
        assertFalse(r.doubleTap); flip(R.string.ps_double); assertTrue(r.doubleTap)
        for (e in EdgeLight.entries.reversed()) { pick(R.string.ps_edge_light, e.ordinal); assertEquals(e, r.edgeLight) }
        assertEquals(1, r.edgeThirds); pick(R.string.ps_edge_high, 2); assertEquals(3, r.edgeThirds)
        assertFalse(shown(R.string.ps_follow)); assertFalse(shown(R.string.ps_smooth)); flip(R.string.ps_swipe_panel); assertFalse(r.swipePanel); flip(R.string.ps_swipe_up); assertFalse(r.swipeUp)
        assertFalse("без анимации, а срок виден", shown(R.string.ps_flip_ms)); for (l in TurnLook.entries) { pick(R.string.ps_flip, l.ordinal); assertEquals(l, r.turnLook) }
        assertEquals(300, r.turnMs); pick(R.string.ps_flip_ms, 2); assertEquals(500, r.turnMs); assertTrue(r.turnVoice); flip(R.string.ps_flip_voice); assertFalse(r.turnVoice)
        pick(R.string.ps_paging, 1); assertTrue(r.scroll); assertFalse("у свитка страниц нет", shown(R.string.ps_flip) || shown(R.string.ps_flip_ms)); assertFalse("свитку движение вниз не для кнопок", main { row(R.string.ps_swipe_panel).isEnabled })
        pick(R.string.ps_follow, 1); assertEquals(ScrollFollow.CENTER, r.scrollFollow); flip(R.string.ps_smooth); assertFalse(r.scrollSmooth); assertFalse(r.scrollWhole); flip(R.string.ps_whole); assertTrue(r.scrollWhole)
        pick(R.string.ps_paging, 0); assertFalse(r.scroll); assertTrue(main { row(R.string.ps_swipe_panel).isEnabled })
        pick(R.string.ps_tap_edge, 1); assertEquals(4, r.tapEdge)
        pick(R.string.ps_tap_sides, 2); assertEquals(TapSides.NOTHING, r.tapSides); assertFalse(shown(R.string.ps_tap_edge)); assertFalse(shown(R.string.ps_mirror))
        pick(R.string.ps_tap_sides, 3); assertEquals(TapSides.CENTER, r.tapSides); assertEquals(str(R.string.ps_tap_sides_center_still), value(R.string.ps_tap_sides)); assertFalse(shown(R.string.ps_tap_edge))
        pick(R.string.ps_tap_sides, 1); assertEquals(TapSides.FORWARD, r.tapSides); assertTrue(shown(R.string.ps_tap_edge)); assertFalse("обе вперед", shown(R.string.ps_mirror))
        assertEquals(TapBand.REST, r.tapBottom); assertTrue("низ не пускает, а высоты нет", shown(R.string.ps_tap_band))
        for (b in TapBand.entries.reversed()) { pick(R.string.ps_tap_bottom, b.ordinal); assertEquals(b, r.tapBottom); pick(R.string.ps_tap_top, b.ordinal); assertEquals(b, r.tapTop) }
        assertFalse("полос нет, а высота видна", shown(R.string.ps_tap_band))
        pick(R.string.ps_tap_bottom, TapBand.NEXT.ordinal); pick(R.string.ps_tap_band, 2); assertEquals(5, r.tapBand)
        assertTrue(shown(R.string.help_title))
        assertFalse("выключено, а срок виден", shown(R.string.ps_second_sec)); flip(R.string.ps_second); assertTrue(p.secondPress); assertTrue(shown(R.string.ps_second_sec))
        assertEquals(ctx.resources.getQuantityString(R.plurals.ps_seconds, 10, 10), value(R.string.ps_second_sec)); pick(R.string.ps_second_sec, 3); assertEquals(30, p.secondPressSec)
        flip(R.string.ps_say_note); assertTrue(p.sayNote)
        flip(R.string.ps_art); assertFalse(p.illustrationArtwork)
    }

    /** У каждой кнопки наушников свое действие, остальные кнопки оно не трогает; про звук закладки - только если ее кто-то ставит. */
    @Test fun headsetButtonsPersist() = settings(CONTROL, more = true) {
        slide(R.string.ps_skip_short, 5f)
        assertEquals(ctx.resources.getQuantityString(R.plurals.player_back, 5, 5), value(R.string.ps_headset_previous)); assertFalse(shown(R.string.ps_headset_sound))
        pick(R.string.ps_headset_previous, act(HeadsetAct.MARK)); assertEquals(str(R.string.player_mark), value(R.string.ps_headset_previous))
        flip(R.string.ps_headset_sound); assertFalse(p.headsetMarkSound)
        pick(R.string.ps_headset_rewind, act(HeadsetAct.NOTHING))
        assertEquals(HeadsetKey.entries.associateWith { it.act } + (HeadsetKey.PREVIOUS to HeadsetAct.MARK) + (HeadsetKey.REWIND to HeadsetAct.NOTHING), p.headset)
        assertEquals(str(R.string.player_pause), value(R.string.ps_headset_stop))
        // "Где я" в списке, только пока включено; выключили - кнопка снова делает свое обычное
        flip(R.string.ps_where); assertTrue(p.whereAloud)
        pick(R.string.ps_headset_next, act(HeadsetAct.WHERE)); assertEquals(HeadsetAct.WHERE, p.headset[HeadsetKey.NEXT]); assertEquals(str(R.string.reader_where), value(R.string.ps_headset_next))
        flip(R.string.ps_where); assertEquals(HeadsetAct.FORWARD, p.headset[HeadsetKey.NEXT]); assertEquals(HeadsetAct.MARK, p.headset[HeadsetKey.PREVIOUS])
        assertEquals(ctx.resources.getQuantityString(R.plurals.player_forward, 5, 5), value(R.string.ps_headset_next))
    }
    /** Номер действия в списке кнопки. */
    private fun act(a: HeadsetAct) = HeadsetAct.entries.filter { it != HeadsetAct.WHERE || p.whereAloud }.indexOf(a)

    /** Паузы и высота книг: выключили "как в RuVoice" - начинают с тех, что звучат; включили - свои не забыты. */
    @Test fun ownTonePersists() = settings {
        val engine = Prefs(ctx).tone
        assertTrue(p.engineTone); assertFalse(shown(R.string.ps_pause_sentence)); assertFalse(shown(R.string.ps_pitch))
        flip(R.string.ps_tone); assertFalse(p.engineTone); assertEquals(engine, p.tone); assertTrue(shown(R.string.ps_pause_dash))
        slide(R.string.ps_pause_sentence, 5f); slide(R.string.ps_pause_paragraph, 18f); slide(R.string.ps_pause_comma, 50f); slide(R.string.ps_pause_dash, 0f); slide(R.string.ps_pitch, 0.9f)
        assertEquals(Tone(250, 900, 50, 0, 0.9f), p.tone)
        assertEquals(str(R.string.ps_ms, 250), main { row(R.string.ps_pause_sentence).findViewById<TextView>(R.id.value).text.toString() })
        flip(R.string.ps_tone); assertEquals(engine, p.tone); assertFalse(shown(R.string.ps_pause_sentence))
        flip(R.string.ps_tone); assertEquals(Tone(250, 900, 50, 0, 0.9f), p.tone)
    }

    /** Предложение и абзац - до 20 с: до трех секунд деление 50 мс, дальше секунда, и чтец слышит секунды, а не тысячи миллисекунд. */
    @Test fun longPauses() {
        p.engineTone = false; p.pauseSentence = 2950
        settings {
            fun said() = main { row(R.string.ps_pause_sentence).findViewById<TextView>(R.id.value).text.toString() }
            fun sec(n: Int) = ctx.resources.getQuantityString(R.plurals.ps_seconds, n, n)
            step(R.string.ps_pause_sentence, R.id.greater); assertEquals(3000, p.pauseSentence); assertEquals(str(R.string.ps_ms, 3000), said())
            step(R.string.ps_pause_sentence, R.id.greater); step(R.string.ps_pause_sentence, R.id.greater); assertEquals(5000, p.pauseSentence); assertEquals(sec(5), said())
            slide(R.string.ps_pause_sentence, PlayerRules.PAUSE_STEPS.toFloat()); assertEquals(20_000, p.pauseSentence); assertEquals(sec(20), said())
            step(R.string.ps_pause_sentence, R.id.greater); assertEquals("дальше некуда", 20_000, p.pauseSentence)
            slide(R.string.ps_pause_paragraph, 62f); assertEquals(5000, p.pauseParagraph)
        }
    }

    /** Настройки движка - одним нажатием с любой вкладки; чтец называет кнопку полностью. */
    @Test fun engineSettingsFromEveryTab() = settings {
        for (t in VOICE..BOOKS) {
            tab(t)
            onView(withId(R.id.engine_settings)).check(matches(isCompletelyDisplayed())).check(matches(withContentDescription(R.string.ps_synth))).perform(click())
            waitFor("настройки движка") { resumed() is SettingsActivity }
            resumed()!!.let { main { it.finish() } }
            waitFor("обратно") { resumed() === a }
            assertEquals("вкладка та же", t, main { a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition })
        }
    }

    @Test fun timerSettingsPersist() = settings(TIMER, more = true) {
        pick(R.string.ps_timer, 1); assertEquals(15, p.timerMinutes); assertEquals(ReaderSheets.term(ctx, 15), value(R.string.ps_timer))
        pick(R.string.ps_timer, 8); assertEquals(-1, p.timerMinutes)
        assertFalse("ночь выключена, а часы видны", shown(R.string.ps_night_from))
        flip(R.string.ps_night); assertTrue(p.timerNight); assertEquals("22:00", value(R.string.ps_night_from)); assertEquals("6:00", value(R.string.ps_night_to))
        pick(R.string.ps_night_from, 23); assertEquals(23, p.timerNightFrom); pick(R.string.ps_night_to, 0); assertEquals(0, p.timerNightTo)
        assertEquals(str(R.string.ps_night_hint), value(R.string.ps_night))
        flip(R.string.ps_again); assertTrue(p.timerAgain)
        flip(R.string.ps_timer_every); assertTrue(p.timerEveryStart); assertFalse("и так заводится", shown(R.string.ps_again))
        // при каждом запуске - ночной лишний: строка говорит почему, а нажатие (и чтецом) ничего не меняет
        assertEquals(str(R.string.ps_night_idle), value(R.string.ps_night)); assertFalse(main { row(R.string.ps_night).isEnabled }); assertFalse(shown(R.string.ps_night_from))
        flip(R.string.ps_night); assertTrue(p.timerNight)
        flip(R.string.ps_timer_seconds); assertFalse(p.timerSeconds)
        assertTrue(p.pressExtends); flip(R.string.ps_press); assertFalse(p.pressExtends)
        pick(R.string.ps_warn, 1); assertEquals(1, p.timerWarning); assertFalse("звук не затихает, а строка про это видна", shown(R.string.ps_press))
        pick(R.string.ps_warn_ahead, 0); assertEquals(15, p.timerWarnSec); pick(R.string.ps_warn_ahead, 4); assertEquals(300, p.timerWarnSec); assertEquals(ctx.resources.getQuantityString(R.plurals.ps_minutes, 5, 5), value(R.string.ps_warn_ahead).lines()[0])
        pick(R.string.ps_warn, 0); assertFalse("предупреждения нет, а срок виден", shown(R.string.ps_warn_ahead)); pick(R.string.ps_warn, 1)
        pick(R.string.ps_touch, 2); assertEquals(2, p.timerTouch); flip(R.string.ps_timer_volume); assertFalse(p.timerVolume)
        pick(R.string.ps_extend, 1); assertEquals(10, p.timerMoreMin); pick(R.string.ps_extend, 0); assertEquals(5, p.timerMoreMin)
        pick(R.string.ps_fire, 1); assertTrue(p.timerPause)
        assertEquals(str(R.string.ps_warn_none), value(R.string.ps_timer_chapter)); pick(R.string.ps_timer_chapter, 3); assertEquals(15, p.timerChapterMin)
        assertFalse("датчик выключен, а строки силы видны", shown(R.string.ps_power))
        flip(R.string.ps_shake); assertTrue(p.motion); assertTrue(shown(R.string.ps_power))
        pick(R.string.ps_mode, 1); assertEquals(1, p.motionMode)
        flip(R.string.ps_vibrate); assertFalse(p.motionVibrate)
        pick(R.string.ps_shake_wait, 3); assertEquals(300, p.shakeSec)
        // с датчиком в строке есть и встряхивание, без него - только касание; на сколько раньше - живое число из ползунка
        fun spoken() = main { all(row(R.string.ps_from), TextView::class.java).joinToString("\n") { it.text } }
        fun earlier(n: Int) = str(R.string.ps_from_back_hint, ctx.resources.getQuantityString(R.plurals.ps_sentences, n, n))
        assertTrue(str(R.string.ps_from_shake_hint, earlier(2)) in spoken())
        slide(R.string.ps_asleep_back, 7f); assertEquals(7, p.asleepBack); assertTrue(str(R.string.ps_from_shake_hint, earlier(7)) in spoken())
        // минуты действуют вместо предложений
        for ((i, n) in listOf(1, 3, 5, 10).withIndex()) {
            pick(R.string.ps_asleep_back_min, i + 1); assertEquals(n, p.asleepBackMin); assertFalse(shown(R.string.ps_asleep_back))
            assertTrue(str(R.string.ps_from_shake_hint, str(R.string.ps_from_back_hint, ctx.resources.getQuantityString(R.plurals.ps_minutes_back, n, n))) in spoken())
        }
        pick(R.string.ps_asleep_back_min, 0); assertEquals(0, p.asleepBackMin); assertTrue(shown(R.string.ps_asleep_back)); assertTrue(str(R.string.ps_from_shake_hint, earlier(7)) in spoken())
        slide(R.string.ps_asleep_back, 0f); assertEquals(0, p.asleepBack); assertTrue(str(R.string.ps_from_shake_hint, "") in spoken())
        assertEquals(str(R.string.ps_from_touch_shake), value(R.string.ps_from))
        flip(R.string.ps_shake); assertEquals(str(R.string.ps_from_touch), value(R.string.ps_from)); assertTrue(str(R.string.ps_from_touch_hint, "") in spoken())
        assertTrue(str(R.string.ps_from_other_hint, str(R.string.reader_asleep)) in spoken())
        pick(R.string.ps_from, 1); assertFalse(p.resumeFromAsleep); assertFalse(shown(R.string.ps_asleep_back)); assertFalse(shown(R.string.ps_asleep_back_min))
        assertEquals(str(R.string.ps_from_stop), value(R.string.ps_from)); assertTrue(str(R.string.ps_from_stop_hint) in spoken())
        pick(R.string.ps_from, 0); assertTrue(p.resumeFromAsleep)
        assertTrue(r.sleptBar); flip(R.string.ps_slept_bar); assertFalse(r.sleptBar)
        // замечать ворочание: место другое, и слова про него другие; встряхивание для этого не нужно
        assertFalse(shown(R.string.ps_stir_power)); flip(R.string.ps_stir); assertEquals(PlayerPrefs.STIR, p.stirThreshold)
        assertEquals(str(R.string.ps_from_quiet), value(R.string.ps_from)); assertTrue(str(R.string.ps_from_quiet_hint, "") in spoken())
        pick(R.string.ps_stir_power, 2); assertEquals(0.75f, p.stirThreshold); assertEquals(str(R.string.ps_stir_plain), value(R.string.ps_stir_power))
        flip(R.string.ps_stir); assertEquals(0f, p.stirThreshold)
    }

    private val only get() = withText(R.string.ps_voice_only)
    private fun voiceWindow() = main { row(R.string.ps_voice).performClick() }
    private fun openBook() { PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(2)))), null, false); waitFor("книга открыта", 90_000) { now.uri != null } }

    /** Галка "Только для этой книги": с ней голос пишется книге, без нее - всем, а свой стирается. */
    @Test fun voiceForThisBookOnly() {
        val names = Voices.voiceNames(ctx); val label = { i: Int -> Speaker.label(names[i - 1]) }
        fun own() = PlayerService.store(ctx).all().single().voice
        settings {
            voiceWindow(); onView(withText(R.string.cancel)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(only).inRoot(isDialog()).check(doesNotExist()); tapOn(withText(R.string.cancel), isDialog())
            openBook()
            pick(R.string.ps_voice, 1); assertEquals(names[0], p.voice); assertEquals("", PlayerService.ownVoice); assertEquals(label(1), value(R.string.ps_voice))

            voiceWindow(); onView(only).inRoot(isDialog()).check(matches(isNotChecked()))
            fun first() = main { (a.dialog as AlertDialog).listView.run { adapter.getItem(0).toString() to checkedItemPosition } }
            assertEquals(str(R.string.ps_voice_main, Speaker.label("xenia")) to 1, first())
            tapOn(only, isDialog()); waitFor("галка меняет первую строку", 2000) { first() == str(R.string.ps_voice_pin, Speaker.label("xenia")) to 1 }
            choice(2)
            assertEquals("голос книг прежний", names[0], p.voice); waitFor("записан книге") { own() == names[1] }
            assertEquals(str(R.string.ps_voice_own, label(2)), value(R.string.ps_voice))

            // "Из общих настроек" для одной книги - имя нынешнего общего
            pick(R.string.ps_voice, 0); waitFor("записан общий") { own() == "xenia" }; assertEquals(names[0], p.voice)

            fun marked() = main { (a.dialog as AlertDialog).listView.checkedItemPosition }
            voiceWindow(); onView(only).inRoot(isDialog()).check(matches(isChecked()))
            assertEquals(names.indexOf("xenia") + 1, marked()); tapOn(only, isDialog()); assertEquals("отмечен голос книг", 1, marked())
            choice(3); assertEquals(names[2], p.voice); waitFor("свой стерт") { own() == "" }; assertEquals(label(3), value(R.string.ps_voice))

            main { PlayerService.setOwnVoice("net_paka/golos") }
            voiceWindow(); assertEquals("отмечать нечего", -1, marked()); tapOn(only, isDialog()); assertEquals(3, marked()); tapOn(only, isDialog()); assertEquals(-1, marked())
            choice(3); assertEquals(names[2], PlayerService.ownVoice)
        }
        main { PlayerService.setOwnVoice("net_paka/golos") }
        settings { assertEquals(str(R.string.ps_voice_missing, Speaker.label("net_paka/golos"), label(3)), value(R.string.ps_voice)) }
    }

    /** "Прослушать" у голоса: предложение с места книги, выбор и место прежние; книга ждет закрытия окна. */
    @Test fun voiceSample() {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun row(i: Int): View? = main { (a.dialog as AlertDialog).listView.run { getChildAt(i - firstVisiblePosition) } }
        fun button(i: Int): Button { waitFor("строка $i") { row(i) != null }; return row(i)!!.findViewById(R.id.listen) }
        fun loop() = main { a.trial!!.loop }
        fun words(s: String) = s.lowercase().replace("+", "").replace('ё', 'е').split(Regex("[^а-я]+")).filter { it.isNotEmpty() }
        try {
            settings {
                voiceWindow(); ru.kost.ruvoice.SynthJob.toModel = { sent += it }
                tapOn(sameInstance(button(1)), isDialog()); waitFor("готовая фраза без книги", 90_000) { sent.isNotEmpty() && loop() == null }
                assertEquals("поздним", words(sent.joinToString(" ")).first()); assertEquals("", p.voice)
                tapOn(withText(R.string.cancel), isDialog())

                openBook(); PlayerService.open(ctx, uriOf("a.fb2"), 200, false); waitFor("место") { now.offset in 100..200 }
                val at = now.offset; val said = main { ReaderRules.text(PlayerService.doc!!, PlayerService.phrases(at).first()) }
                voiceWindow(); sent.clear()
                assertEquals(str(R.string.voice_try, Speaker.label(Voices.voiceNames(ctx)[1])), button(2).contentDescription)
                tapOn(sameInstance(button(2)), isDialog()); assertEquals(str(R.string.voice_hush, Speaker.label(Voices.voiceNames(ctx)[1])), button(2).contentDescription)
                waitFor("прозвучало", 90_000) { sent.isNotEmpty() && loop() == null }
                assertEquals(said, words(said), words(sent.joinToString(" ")))
                assertEquals(str(R.string.voice_try, Speaker.label(Voices.voiceNames(ctx)[1])), button(2).contentDescription)
                assertTrue("окно открыто", main { a.dialog!!.isShowing }); assertEquals("", p.voice); assertEquals(at, now.offset)
                tapOn(sameInstance(button(1)), isDialog()); assertNotNull(loop()); tapOn(sameInstance(button(1)), isDialog()); assertNull("второе касание - тишина", loop())
                tapOn(withText(R.string.cancel), isDialog()); Thread.sleep(1000); assertFalse("стояла на паузе", now.playing)

                fun read() { PlayerService.goOn(); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset } }
                read(); voiceWindow(); Thread.sleep(300); assertTrue("окно само книгу не трогает", now.playing)
                tapOn(sameInstance(button(1)), isDialog()); waitFor("пауза") { !now.playing }
                tapOn(withText(R.string.cancel), isDialog()); waitFor("читает после отмены") { now.playing }
                voiceWindow(); tapOn(sameInstance(button(1)), isDialog()); waitFor("пауза") { !now.playing }
                choice(1); waitFor("читает после выбора") { now.playing }; assertEquals(Voices.voiceNames(ctx)[0], p.voice)
                voiceWindow(); tapOn(sameInstance(button(1)), isDialog()); waitFor("пауза") { !now.playing }
                main { a.trial!!.leave() }   // onStop зовет его, когда уходят с экрана
                tapOn(withText(R.string.cancel), isDialog()); Thread.sleep(1000); assertFalse("после ухода с экрана", now.playing)
                read(); voiceWindow(); tapOn(sameInstance(button(1)), isDialog()); waitFor("пауза") { !now.playing }
                it.recreate(); waitFor("читает после поворота") { now.playing }
            }
        } finally { ru.kost.ruvoice.SynthJob.toModel = null }
    }

    /** Эквалайзер есть - строка видна, нет - поиск говорит почему. Само чужое окно не открываем. */
    @Test fun equalizerRowOnlyWithEqualizer() = settings {
        val has = ru.kost.ruvoice.player.EffectSession.has(ctx)
        assertEquals(has, main { row(R.string.ps_equalizer).visibility == View.VISIBLE })
        val hit = search(str(R.string.ps_equalizer)).of(R.string.ps_equalizer)
        assertEquals(!has, str(R.string.ps_need_equalizer) in main { hit.text.toString() }); tapOn(withText(R.string.close), isDialog())
    }

    /** "Подобрать на слух": число до ответа не показано, книга ждет закрытия окна, срок записан только по "Оставить". */
    @Test fun leadByEar() {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        LeadTrial.QUIET_MS = 300
        try {
            settings(more = true) {
                openBook(); PlayerService.goOn(); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
                fun open() { main { row(R.string.ps_lead_try).performClick() }; ins.waitForIdleSync() }
                fun texts() = main { all(a.dialog!!.window!!.decorView, TextView::class.java).filter { it.isShown }.joinToString("\n") { it.text } }
                fun ok() = main { (a.dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled }
                fun ask(): Pair<Int, Int> { waitFor("вопрос", 60_000) { main { a.leading!!.asked } != null }; return main { a.leading!!.asked!! } }
                fun answers(whole: (Int) -> Boolean) = List(5) {
                    val (ms, n) = ask(); assertFalse("число видно до ответа", Regex("\\b$n\\b") in texts().replace(str(R.string.lead_step, 1, 5), "")); assertFalse(ok())
                    tapOn(withText(if (whole(ms)) R.string.lead_whole else R.string.lead_eaten), isDialog()); ms to n
                }
                open(); waitFor("книга ждет") { !now.playing }; assertTrue(sent.isEmpty())
                ru.kost.ruvoice.SynthJob.toModel = { sent += it.replace("+", "") }
                val first = ask(); tapOn(withText(R.string.lead_again), isDialog()); assertNotEquals("повтор другим числом", first.second, ask().second)
                val asked = answers { it >= 600 }
                assertEquals(PlayerRules.LEAD_INS.filter { it >= 0 }, asked.map { it.first }.sorted()); assertEquals("числа не повторились", 5, asked.map { it.second }.toSet().size)
                waitFor("срок подобран") { ok() }; assertTrue(texts(), str(R.string.lead_best, 600) in texts())
                waitFor("предложение книги", 60_000) { main { a.trial!!.loop } == null && sent.size > 6 }
                assertTrue("$sent", sent.none { s -> s.any(Char::isDigit) }); assertEquals("еще не записано", -1, p.leadIn)
                tapOn(withText(R.string.lead_keep), isDialog()); assertEquals(600, p.leadIn); waitFor("читает дальше") { now.playing }
                assertEquals(str(R.string.ps_ms, 600), value(R.string.ps_lead))

                open(); answers { false }; waitFor("не подошло") { str(R.string.lead_none) in texts() }; assertFalse(ok())
                tapOn(withText(R.string.lead_again), isDialog()); ask()   // сначала
                main { a.trial!!.leave() }; tapOn(withText(R.string.cancel), isDialog()); Thread.sleep(1000)
                assertFalse("ушли с экрана", now.playing); assertEquals(600, p.leadIn)
            }
        } finally { ru.kost.ruvoice.SynthJob.toModel = null; LeadTrial.QUIET_MS = 6000 }
    }

    @Test fun screenSettingsPersist() = settings(SCREEN, more = true) {
        pick(R.string.ps_marking_day, Marking.LINE.ordinal); assertEquals(Marking.LINE, r.markingDay); assertEquals(Marking.NORMAL, r.markingNight)
        pick(R.string.ps_marking_night, Marking.WEAK.ordinal); assertEquals(Marking.WEAK, r.markingNight)
        pick(R.string.ps_highlight, 0); assertFalse(r.highlight); assertFalse(shown(R.string.ps_mark_color_day)); assertFalse(shown(R.string.ps_marking_day))
        pick(R.string.ps_highlight, 2); assertTrue(r.highlight); assertTrue(p.highlightWord)
        pick(R.string.ps_highlight, 1); assertTrue(r.highlight); assertFalse(p.highlightWord)
        pick(R.string.ps_mark_color_day, 3); assertEquals(3, r.highlightDay); assertEquals(0, r.highlightNight); pick(R.string.ps_mark_color_night, HIGHLIGHT_PLAIN); assertEquals(HIGHLIGHT_PLAIN, r.highlightNight)
        pick(R.string.ps_select_day, 2); assertEquals(2, r.selectDay); assertEquals(0, r.selectNight); pick(R.string.ps_select_night, HIGHLIGHT_PLAIN); assertEquals(HIGHLIGHT_PLAIN, r.selectNight)
        assertFalse(shown(R.string.ps_bright)); flip(R.string.ps_bright_system); assertTrue(shown(R.string.ps_bright))
        slide(R.string.ps_bright, -30f); assertEquals(-0.3f, r.brightness, 1e-4f)   // первым: ползунок начинает с яркости телефона, и 40 у него могло стоять уже
        slide(R.string.ps_bright, 40f); assertEquals(0.4f, r.brightness, 1e-4f); assertEquals(0.4f, main { a.window.attributes.screenBrightness } / glow, 1e-4f)
        flip(R.string.ps_bright_system); assertEquals(-1f, r.brightness)
        pick(R.string.ps_turn, 2); assertEquals(ScreenOrientation.LANDSCAPE, r.orientation)
        pick(R.string.ps_screen_min, 2); assertEquals(5, r.screenMinutes)
        pick(R.string.ps_screen, 1); assertEquals(KeepScreenOn.ALWAYS, r.keepScreenOn); assertFalse("и так не гаснет", shown(R.string.ps_screen_min))
        flip(R.string.ps_dim_images); assertFalse(r.dimImagesAtNight)
        r.large = true
        pick(R.string.ps_theme, ReaderTheme.WHITE_ON_BLACK.ordinal - 1); assertEquals(ReaderTheme.WHITE_ON_BLACK, r.theme)   // прежней "Крупно" в списке нет
        assertTrue("тема шрифт не меняет", r.large)
    }

    /** Экран "Шапка и колонтитул", вкладка [tab]. */
    private fun bars(tab: Int, test: (ActivityScenario<PlayerSettingsActivity>) -> Unit) =
        ActivityScenario.launch<PlayerSettingsActivity>(Intent(ctx, PlayerSettingsActivity::class.java).putExtra("bars", true)).use { sc -> sc.onActivity { a = it }; tab(tab); test(sc) }
    private val barTitle get() = main { a.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).title }

    /** Шапка: каждая строка пишет свое, у каждой своя отметка, стрелка двигает кнопку, и все это сразу видно в образце. */
    @Test fun headerParts() = bars(0) {
        fun sample() = main { a.findViewById<TextView>(R.id.pageNumber).text.toString() }
        assertEquals(str(R.string.ps_bars), barTitle); waitFor("образец") { "855" in sample() }
        flip(R.string.ps_head_chapter); flip(R.string.ps_head_page); assertEquals(listOf(HeadPart.PERCENT, HeadPart.CHAPTER), r.head)
        assertTrue(marked(R.string.ps_head_page)); assertFalse(marked(R.string.ps_head_percent)); assertFalse("855" in sample()); assertTrue("12" in sample())
        flip(R.string.ps_head_percent); flip(R.string.ps_head_chapter); assertEquals(emptyList<HeadPart>(), r.head)
        val was = main { a.findViewById<TextView>(R.id.pageNumber).textSize }; flip(R.string.ps_head_page); slide(R.string.ps_bar_size, 12f); assertEquals(12, r.headSize); assertTrue(main { a.findViewById<TextView>(R.id.pageNumber).textSize } < was)
        assertEquals(listOf(BookAct.VOICE, BookAct.TIMER, BookAct.CONTENTS), r.headButtons)
        fun up(act: BookAct) = main { all(row(R.string.ps_buttons), View::class.java).single { it.contentDescription == str(R.string.ps_act_up, str(act.label)) }.performClick() }
        fun switch(act: BookAct) = main { (all(row(R.string.ps_buttons), TextView::class.java).single { it.text == str(act.label) }.parent.parent as View).performClick() }
        switch(BookAct.DICT); up(BookAct.DICT)
        up(BookAct.DICT); assertEquals(listOf(BookAct.VOICE, BookAct.DICT, BookAct.TIMER, BookAct.CONTENTS), r.headButtons)
        switch(BookAct.FIND); switch(BookAct.TIMER); assertEquals(listOf(BookAct.VOICE, BookAct.DICT, BookAct.CONTENTS, BookAct.FIND), r.headButtons); assertTrue(marked(R.string.ps_buttons))
        ins.waitForIdleSync(); assertEquals("в образце те же", listOf(R.id.picture, R.id.tempo, R.id.dicts, R.id.contents, R.id.find, R.id.menu), main { (a.findViewById<View>(R.id.pageNumber).parent as ViewGroup).let { g -> (1 until g.childCount).map(g::getChildAt).filter { it.isShown }.map { it.id } } })
    }

    /** В образце шапки таймер заведен: остаток минутами или с секундами, как выбрано. */
    @Test fun headerTimer() {
        fun timer() = main { a.findViewById<TextView>(R.id.timer).text.toString() }
        r.head = listOf(HeadPart.PERCENT)
        for ((on, text) in listOf(true to "25:00", false to str(R.string.reader_timer_min, "25"))) { p.timerSeconds = on; bars(0) { waitFor(text) { timer() == text } } }
        p.panelTimer = true; bars(0) { assertNull("таймер под кнопками чтения", main { a.findViewById<TextView>(R.id.timer) }) }; p.panelTimer = false
        // тесно: подпись уступает номеру страницы, как в книге
        r.head = HeadPart.entries; r.headSize = 24; r.headButtons = BookAct.entries; bars(0) { waitFor("коротко") { timer() == "25" } }
    }

    /** Шапка, колонтитул и быстрое меню: вкладка целиком возвращается к исходному, соседнюю не трогает; "Отменить" - как было. */
    @Test fun barsGoBack() {
        fun set() = r.run { headerPlace = HeaderPlace.BELOW; hideHeader = true; headSize = 20; headBold = true; headOwn = true; head = listOf(HeadPart.BOOK); headButtons = listOf(BookAct.FIND, BookAct.QUICK)
            footPlace = FootPlace.TOP; footAlways = true; footSize = 20; footPad = 9; footTop = 30; footBottom = 20; footBold = true; footLine = FootLine.NONE; foot = listOf(FootPart.TITLE); quick = listOf(BookAct.NIGHT) }
        val usual = ReadingPrefs(ctx).run { listOf(listOf(headerPlace, hideHeader, headSize, headBold, headOwn, head, headButtons), listOf(footPlace, footAlways, footSize, footPad, footTop, footBottom, footBold, footLine, foot), listOf(quick)) }
        fun now() = r.run { listOf(listOf(headerPlace, hideHeader, headSize, headBold, headOwn, head, headButtons), listOf(footPlace, footAlways, footSize, footPad, footTop, footBottom, footBold, footLine, foot), listOf(quick)) }
        for (t in 0..2) {
            set(); val was = now()
            bars(t) {
                main { a.findViewById<View>(R.id.rows).findViewWithTag<View>(R.string.ps_reset).performClick() }; tapOn(withText(R.string.ps_reset_do), isDialog())
                assertEquals("вкладка $t", usual[t], now()[t])
                if (t < 2) assertEquals("соседняя", was[1 - t], now()[1 - t])
                undo(); waitFor("вкладка $t: все как было") { now() == was }
            }
        }
    }

    /** Колонтитул: строки пишут свое, выключенный прячет остальное; значки быстрого меню; строка "Экрана" ведет сюда, поиск находит. */
    @Test fun footerParts() {
        bars(1) {
            fun foot() = main { all(a.findViewById(R.id.sample), FootView::class.java).singleOrNull()?.height ?: 0 }
            waitFor("образец") { foot() > 0 }; val was = foot(); slide(R.string.ps_bar_size, 20f); assertEquals(20, r.footSize); waitFor("выше") { foot() > was }
            val dp = ctx.resources.displayMetrics.density; var high = foot()
            slide(R.string.ps_foot_pad, 10f); assertEquals(10, r.footPad); waitFor("поля") { foot() - high in (14 * dp - 2).toInt()..(14 * dp + 2).toInt() }; high = foot()
            slide(R.string.ps_foot_top_gap, 30f); assertEquals(30, r.footTop); assertEquals("стоит внизу", high, foot())
            slide(R.string.ps_foot_bottom_gap, 40f); assertEquals(40, r.footBottom); waitFor("отступ") { foot() - high in (40 * dp - 2).toInt()..(40 * dp + 2).toInt() }
            flip(R.string.ps_bar_bold); assertTrue(r.footBold); assertFalse("у шапки свой", r.headBold)
            pick(R.string.ps_foot_line, 0); assertEquals(FootLine.NONE, r.footLine); pick(R.string.ps_foot_when, 1); assertTrue(r.footAlways)
            flip(R.string.foot_title); flip(R.string.foot_time); assertEquals(listOf(FootPart.BATTERY, FootPart.TITLE, FootPart.NAME, FootPart.PAGE), r.foot)
            pick(R.string.ps_foot_place, 2); assertEquals(FootPlace.OFF, r.footPlace); assertFalse(shown(R.string.ps_bar_bold)); waitFor("нет") { foot() == 0 }
        }
        bars(2) { flip(R.string.ps_quick_button); assertEquals(BookAct.QUICK, r.headButtons.last()); assertFalse(BookAct.QUICK in r.quick) }
        settings(SCREEN) {
            main { row(R.string.ps_bars).performClick() }; waitFor("экран шапки") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== a }?.also { a = it } != null }
            assertEquals(str(R.string.ps_bars), barTitle)
        }
        ActivityScenario.launch<PlayerSettingsActivity>(Intent(ctx, PlayerSettingsActivity::class.java).putExtra("row", R.string.ps_quick)).use { sc -> sc.onActivity { a = it }; assertEquals(str(R.string.ps_bars), barTitle); assertEquals(2, at()); assertTrue(shown(R.string.ps_quick)) }
    }

    /** Своя тема: строки цветов только у нее, образец и ползунки, предупреждение без запрета; темный фон - темный и экран. */
    @Test fun ownThemeColors() = settings(SCREEN, more = true) {
        fun note(title: Int) = main { all(row(title), TextView::class.java).last().text.toString() }
        /** Окно цвета: нажать образец [name], подвинуть [slide], [note] - что оно сказало; "Готово". */
        fun color(title: Int, name: Int, note: String, slide: Pair<Int, Float>? = null) {
            main { row(title).performClick() }
            main { val root = a.dialog!!.window!!.decorView
                all(root, com.google.android.material.chip.Chip::class.java).first { it.text.toString() == str(name) }.performClick()
                slide?.let { (s, v) -> all(root, Slider::class.java).first { it.tag == s }.value = v }
                assertTrue(note, all(root, TextView::class.java).any { it.isShown && it.text.toString() == note }) }
            main { (a.dialog as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }   // не касанием: образец бледный нарочно, проверки доступности его не пропустят
        }
        assertFalse(shown(R.string.ps_own_bg)); assertTrue(shown(R.string.ps_mark_color_day))
        pick(R.string.ps_theme, ReaderTheme.OWN.ordinal - 1); assertEquals(ReaderTheme.OWN, r.theme)
        assertTrue(shown(R.string.ps_own_bg)); assertTrue(shown(R.string.ps_own_text)); assertTrue(shown(R.string.ps_own_mark)); assertFalse("цвет подсветки здесь свой", shown(R.string.ps_mark_color_day))
        color(R.string.ps_own_text, R.string.ps_color_light_gray, str(R.string.ps_own_faint)); waitFor("цвет текста") { r.ownText == 0xFFD6D6D6.toInt() }
        assertEquals(str(R.string.ps_color_light_gray), value(R.string.ps_own_text)); assertEquals(str(R.string.ps_own_faint), note(R.string.ps_own_text))
        color(R.string.ps_own_mark, R.string.ps_color_black, str(R.string.ps_own_mark_faint), R.string.ps_own_light to 98f); waitFor("подсветка") { r.ownMark == 0xFFFAFAFA.toInt() }
        assertEquals(str(R.string.ps_own_other, "#FAFAFA"), value(R.string.ps_own_mark))
        val old = a; val night = main { a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES }
        color(R.string.ps_own_bg, R.string.ps_color_night, str(R.string.ps_own_fine)); waitFor("фон") { r.ownBg == 0xFF14213A.toInt() }
        if (!night) waitFor("экран темный") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== old }?.also { a = it } != null }
        assertEquals(str(R.string.ps_own_fine), note(R.string.ps_own_text))
    }

    /** Темная тема книги - темные и настройки, светлая - как в системе; экран строится заново один раз и на той же вкладке. */
    @Test fun darkWithBook() = settings(SCREEN) {
        fun night() = main { a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES }
        val system = night()
        for ((theme, want) in listOf(ReaderTheme.BLACK to true, ReaderTheme.GRAY to true, ReaderTheme.SEPIA to system)) {
            val old = a; val was = night()
            pick(R.string.ps_theme, theme.ordinal); assertEquals(theme, r.theme)
            if (was != want) waitFor("$theme: заново") { (resumed() as? PlayerSettingsActivity)?.takeIf { it !== old }?.also { a = it } != null }
            Thread.sleep(1000); assertSame("$theme: строится по кругу", a, resumed()); assertEquals("$theme", want, night())
            assertEquals(SCREEN, main { a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition })
        }
    }

    @Test fun textSettingsPersist() = settings(TEXT, more = true) {
        slide(R.string.ps_size, 31f); assertEquals(31f, r.fontSizeSp)
        pick(R.string.ps_font, 2); assertEquals("mono", r.typeface)
        flip(R.string.ps_bold); assertTrue(r.bold)
        slide(R.string.ps_lines, 1.5f); assertEquals(1.5f, r.lineSpacing, 1e-4f)
        slide(R.string.ps_sides, 30f); assertEquals(30, r.marginDp)
        slide(R.string.ps_top, 2f); assertEquals(2, r.marginTopDp); slide(R.string.ps_bottom, 4f); assertEquals(4, r.marginBottomDp)
        assertEquals(str(R.string.ps_head_gap_none), main { row(R.string.ps_head_gap).findViewById<TextView>(R.id.value).text.toString() }); slide(R.string.ps_head_gap, 1.5f); assertEquals(1.5f, r.headGapEm, 1e-4f)
        slide(R.string.ps_para, 0.7f); assertEquals(0.7f, r.paraSpacingEm, 1e-4f); slide(R.string.ps_red, 0f); assertEquals(0f, r.redLineEm)
        r.fontSizeSp = 16f; r.typeface = "serif"; r.marginDp = 8; r.bold = false; flip(R.string.ps_widows); flip(R.string.ps_widows)   // строка узнает о смене по любой правке
        assertFalse(main { row(R.string.ps_justify).findViewById<View>(R.id.hint).isShown })
        slide(R.string.ps_size, 48f); assertEquals("не действует и почему", str(R.string.ps_justify_large), value(R.string.ps_justify)); assertTrue(main { row(R.string.ps_justify).isEnabled })
        flip(R.string.ps_head_break); assertFalse(r.headBreak)
        flip(R.string.ps_justify_short); assertTrue(r.justifyShort); assertFalse("действует", main { row(R.string.ps_justify).findViewById<View>(R.id.hint).isShown })
        flip(R.string.ps_justify); assertFalse(r.justify); assertFalse("нечего и коротким", shown(R.string.ps_justify_short))
        pick(R.string.ps_hyphens, 2); assertEquals(Hyphenation.FULL, r.hyphenation)
        flip(R.string.ps_widows); assertFalse(r.widows)
        assertEquals(str(R.string.ps_headings_normal), value(R.string.ps_headings)); pick(R.string.ps_headings, 2); assertEquals(Headings.TEXT, r.headings); assertTrue(marked(R.string.ps_headings))
        assertFalse("сносок внизу нет", shown(R.string.ps_note_size)); flip(R.string.ps_page_notes); assertTrue(r.pageNotes)
        assertTrue(shown(R.string.ps_note_size)); slide(R.string.ps_note_size, 95f); assertEquals(95, r.noteSize)
        slide(R.string.ps_letters, 0.06f); assertEquals(0.06f, r.letterSpacingEm, 1e-4f)
        // у крупного шрифта свои нижние границы: ползунки с них и начинаются, "Жирнее" ничего бы не меняло
        r.fontSizeSp = 14f; r.lineSpacing = 1f
        flip(R.string.ps_large); assertTrue(r.large)
        assertEquals(28f, main { row(R.string.ps_size).findViewById<Slider>(R.id.slider).run { assertEquals(28f, valueFrom); value } })
        assertFalse(shown(R.string.ps_bold)); assertEquals("свой размер цел", 14f, r.fontSizeSp)
        flip(R.string.ps_large); assertTrue(shown(R.string.ps_bold))
    }

    private fun minutes(n: Int) = ctx.resources.getQuantityString(R.plurals.ps_minutes, n, n)
    private fun type(s: String) = onView(isAssignableFrom(EditText::class.java)).inRoot(isDialog()).perform(replaceText(s), closeSoftKeyboard())

    /** Свой список сроков: ошибка у поля, выбранный срок остается ближайшим, список один на настройки и лист в книге. */
    @Test fun ownTimerTerms() = settings(TIMER) {
        main { row(R.string.ps_timer).performClick() }; tapOn(withText(R.string.ps_terms_edit), isDialog())
        type("10, пять"); tapOn(withText(R.string.save), isDialog())
        onView(withText(R.string.ps_terms_bad)).inRoot(isDialog()).check(matches(isDisplayed()))
        assertEquals("негодный список записан", PlayerRules.TIMER_TERMS, p.timerTerms)
        type("50 21; 1"); tapOn(withText(R.string.save), isDialog())
        assertEquals(listOf(1, 21, 50), p.timerTerms); assertEquals("ближайший к 30", 21, p.timerMinutes); assertEquals(minutes(21), value(R.string.ps_timer))
        pick(R.string.ps_timer, 3); assertEquals("до конца главы", -1, p.timerMinutes)
        p.timerMinutes = -3; pick(R.string.ps_timer, 4); assertEquals("главы из листа не потеряны", -3, p.timerMinutes); assertEquals(ReaderSheets.term(a, -3), value(R.string.ps_timer))

        // лист из книги: те же сроки, правка списка оттуда же и сразу видна
        var set = 0
        val sheet = main { ReaderSheets.timer(a, 60_000, p, { set = it }, {}) }
        try {
            fun shown() = main { all(sheet.findViewById(R.id.minutes), Button::class.java).map { it.contentDescription.toString() } }
            assertEquals(listOf(1, 21, 50).map(::minutes), shown())
            tapOn(withId(R.id.editTerms), isDialog())
            tapOn(withText(R.string.ps_terms_default), isDialog()); assertEquals("записано до \"Сохранить\"", listOf(1, 21, 50), p.timerTerms)
            tapOn(withText(R.string.save), isDialog())
            assertEquals(PlayerRules.TIMER_TERMS, p.timerTerms); assertEquals(PlayerRules.TIMER_TERMS.map(::minutes), shown())
            assertEquals("три главы остались", -3, p.timerMinutes)
            tapOn(withContentDescription(minutes(90)), isDialog()); assertEquals(90, set)
        } finally { main { sheet.dismiss() } }

        // заведен по главам: оставшееся число отмечено, заголовок и "еще глава" о главах
        var more = 0
        val byChapters = main { ReaderSheets.timer(a, -2, p, { set = it }, { more++ }) }
        try {
            main {
                assertEquals(ReaderSheets.chapters(a, -2), byChapters.findViewById<TextView>(R.id.timerTitle)!!.text.toString())
                val all = all(byChapters.findViewById(R.id.chapters), Button::class.java) as List<com.google.android.material.button.MaterialButton>
                assertEquals((2..5).map { ReaderSheets.term(a, -it) }, all.map { it.text.toString() }); assertEquals(listOf(true, false, false, false), all.map { it.isChecked })
                assertEquals(a.getString(R.string.player_timer_chapter), byChapters.findViewById<Button>(R.id.timerMore)!!.text.toString())
                all[2].performClick()
            }
            assertEquals(-4, set)
            assertEquals("закладок впереди нет", View.GONE, main { byChapters.findViewById<View>(R.id.toMark)!!.visibility })
        } finally { main { byChapters.dismiss() } }

        // до закладки: отмечено, прибавить нечего
        val byMark = main { ReaderSheets.timer(a, PlayerRules.TO_MARK.toLong(), p, { set = it }, {}, markAhead = true) }
        try {
            main {
                assertEquals(a.getString(R.string.reader_timer_desc_mark), byMark.findViewById<TextView>(R.id.timerTitle)!!.text.toString())
                assertEquals(View.GONE, byMark.findViewById<View>(R.id.timerMore)!!.visibility)
                byMark.findViewById<com.google.android.material.button.MaterialButton>(R.id.toMark)!!.run { assertTrue(isShown && isChecked); performClick() }
            }
            assertEquals(PlayerRules.TO_MARK, set)
        } finally { main { byMark.dismiss() } }
    }

    /** Образец верстается заново при каждой правке. */
    @Test fun sampleFollowsSettings() = settings(TEXT) {
        val pv = main { all(a.findViewById(R.id.sample), PageView::class.java).single() }
        fun size() = main { pv.chapterLayout?.layouts?.get(0)?.paint?.textSize ?: 0f }
        waitFor("образец") { main { pv.page != null } }
        val was = size()
        slide(R.string.ps_size, 40f)
        waitFor("крупнее") { size() > was * 1.8f }
        assertFalse("образец мешает чтецу", main { pv.isImportantForAccessibility })
        for (t in VOICE..BOOKS) { tab(t); assertEquals("вкладка $t", t == TEXT || t == SCREEN, main { pv.isShown }) }
    }

    /** Датчик подменен: тестовые значения идут в тот же слушатель. */
    private fun shake(force: Float) = main { a.probe!!.run { stop(); feed(floatArrayOf(0f, 0f, 9.8f)); feed(floatArrayOf(force, 0f, 9.8f)); feed(floatArrayOf(force + 0.5f, 0f, 9.8f)) } }

    /** Два шага: ворочание меряют оба датчика, встряхивание - один; пороги пишутся только из готового итога. */
    @Test fun calibrationSavesBoth() {
        p.motion = true; p.stirThreshold = PlayerPrefs.STIR
        settings(TIMER) {
            main { row(R.string.ps_tune).performClick() }
            fun save() = main { (a.dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled }
            assertFalse("сохранять нечего", save())
            waitFor("шаг 1") { a.weak != null }
            val first = a.probe
            Thread.sleep(500)   // датчики включаются после вибрации
            main { a.weak!!.run { stop(); feed(floatArrayOf(0f, 0f, 9.8f), 1000); feed(floatArrayOf(0.9f, 0f, 9.8f), 1200) } }
            shake(1.3f)
            waitFor("шаг 2", 15_000) { a.probe !== first && a.probe != null }
            assertFalse(save()); assertNull(a.weak)
            Thread.sleep(500)
            shake(3.1f)
            waitFor("итог", 15_000) { save() }
            assertNull("датчик не отпущен", a.probe)
            tapOn(withText(R.string.save), isDialog())
            assertEquals(0.3f, p.stirThreshold, 1e-3f); assertEquals(2.2f, p.motionThreshold, 1e-3f)
            assertEquals(str(R.string.ps_power_own, ReaderRules.tempo(p.motionThreshold, a.resources.configuration.locales[0])), value(R.string.ps_power))
        }
    }

    /** Порог числом у обоих датчиков: негодное число не пишется, после сохранения силу сразу пробуют. */
    @Test fun strengthByNumber() {
        p.motion = true; p.stirThreshold = PlayerPrefs.STIR; p.motionThreshold = 2.5f
        settings(TIMER) {
            fun own(v: Float) = str(R.string.ps_power_own, ReaderRules.tempo(v, a.resources.configuration.locales[0]))
            fun bad(max: Float) = a.resources.configuration.locales[0].let { str(R.string.ps_power_bad, ReaderRules.tempo(0.2f, it), ReaderRules.tempo(max, it)) }
            main { row(R.string.ps_power).performClick() }; tapOn(withText(R.string.ps_power_enter), isDialog())
            assertNull("датчик не отпущен", a.probe)
            type("0,1"); tapOn(withText(R.string.save), isDialog())
            onView(withText(bad(20f))).inRoot(isDialog()).check(matches(isDisplayed())); assertEquals(2.5f, p.motionThreshold)
            type("1,35"); tapOn(withText(R.string.save), isDialog())
            assertEquals(1.35f, p.motionThreshold)
            onView(withText(own(1.35f))).inRoot(isDialog()).check(matches(isChecked()))
            shake(1.2f); onView(withText(R.string.ps_power_try)).inRoot(isDialog()).check(matches(isDisplayed()))
            shake(1.6f); onView(withText(R.string.ps_power_hit)).inRoot(isDialog()).check(matches(isDisplayed()))
            tapOn(withText(R.string.ps_done), isDialog()); assertEquals(own(1.35f), value(R.string.ps_power))

            main { row(R.string.ps_stir_power).performClick() }; tapOn(withText(R.string.ps_power_enter), isDialog())
            type("1.5"); tapOn(withText(R.string.save), isDialog())
            onView(withText(bad(1.35f))).inRoot(isDialog()).check(matches(isDisplayed()))
            type("0.33"); tapOn(withText(R.string.save), isDialog()); tapOn(withText(R.string.ps_done), isDialog())
            assertEquals(0.33f, p.stirThreshold); assertEquals(own(0.33f), value(R.string.ps_stir_power))
        }
    }

    @Test fun strengthByWordsWithTrial() {
        p.motion = true
        settings(TIMER) {
            pick(R.string.ps_power, 2)
            assertEquals(2.5f, p.motionThreshold)
            shake(1.3f)
            onView(withText(R.string.ps_power_try)).inRoot(isDialog()).check(matches(isDisplayed()))
            shake(3f)
            onView(withText(R.string.ps_power_hit)).inRoot(isDialog()).check(matches(isDisplayed()))
            tapOn(withText(R.string.ps_done), isDialog())
            assertEquals(str(R.string.ps_power_strong), value(R.string.ps_power))
        }
    }

    @Test fun readingTakesSettingsOnTheGo() {
        p.timerEveryStart = true
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(12)))), null, true)
        waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        assertTrue("таймер", now.timerLeftMs > 0); assertFalse("датчик выключен", main { PlayerService.motionForTest() })
        settings {
            slide(R.string.reader_tempo, 1.5f); tab(TIMER)
            waitFor("темп у плеера, хоть вкладку и сменили") { now.tempo == 1.5f }
            flip(R.string.ps_shake); waitFor("датчик включился на ходу") { main { PlayerService.motionForTest() } }
            flip(R.string.ps_shake); waitFor("датчик выключился на ходу") { !main { PlayerService.motionForTest() } }
            tab(VOICE); slide(R.string.ps_loud, 2f); flip(R.string.ps_clear)
            assertNotEquals(BookSound(), p.sound)
            waitFor("громкость и тембр у чтения") { PlayerService.selfForTest?.loop?.sound == p.sound }; assertTrue(now.playing)
            pick(R.string.ps_voice, 1)
            val n = states.size
            waitFor("читает новым голосом", 90_000) { now.playing && states.drop(n).map { it.offset }.distinct().size > 5 }
        }
    }

    @Test fun ownFontAddedRefusedDeleted() {
        val dir = File(ctx.filesDir, "fonts"); val before = Fonts.list(dir).toSet()
        val font = file("Проба.ttf", File("/system/fonts").listFiles()!!.first { it.name.startsWith("Roboto") && it.extension == "ttf" && it.length() < Fonts.MAX }.readBytes())
        try {
            settings(TEXT) {
                main { a.addFont(font) }
                waitFor("шрифт") { r.typeface.endsWith(".ttf") }
                val f = File(r.typeface)
                assertTrue(f.exists() && f.parentFile == dir)
                waitFor("строка") { value(R.string.ps_font) == Fonts.name(f.path) }
                main { a.addFont(file("bad.ttf", "это не шрифт")) }
                // отказ ждет, пока уедет "шрифт добавлен": сборка мусора в эту минуту не должна его терять
                waitFor("отказ") { Runtime.getRuntime().gc(); main { all(a.window.decorView, TextView::class.java).any { it.text == str(R.string.ps_font_bad) } } }
                assertEquals(f.path, r.typeface)
                main { all(a.findViewById(R.id.rows), Button::class.java).single { it.text == str(R.string.ps_font_delete) }.performClick() }
                tapOn(withText(R.string.delete), isDialog())
                assertEquals("serif", r.typeface); assertFalse(f.exists())
            }
        } finally { (Fonts.list(dir) - before).forEach { it.delete() } }
    }

    /** Звук между главами: выбрали - имя в строке и "Прослушать", которое звучит и обрывается вторым нажатием; длинный взят не весь, не звук не
     * взят вовсе; "Нет" прячет кнопку, а "Отменить" возвращает. */
    @Test fun ownChapterSound() {
        val dir = File(ctx.cacheDir, "test-sounds"); ChapterSound.testDir = dir
        fun tone(sec: Int) = Wav.build(Pcm.toPcm16(FloatArray(8000 * sec) { 0.3f * kotlin.math.sin(it * 0.3f) }), 8000)
        fun told(text: String) = waitFor(text) { Runtime.getRuntime().gc(); main { all(a.window.decorView, TextView::class.java).any { it.text == text } } }
        fun play() = main { all(a.findViewById(R.id.rows), Button::class.java).single { it.text == str(R.string.ps_chapter_play) } }
        try {
            settings(more = true) {
                assertEquals(str(R.string.ps_warn_none), value(R.string.ps_chapter)); assertFalse(main { play().isShown })
                main { a.addChapterSounds(listOf(file("гонг.wav", tone(2)))) }
                waitFor("звук") { p.chapterSound == "гонг.wav" }; told(str(R.string.ps_chapter_added, "гонг"))
                assertEquals("гонг", value(R.string.ps_chapter)); assertTrue(marked(R.string.ps_chapter)); assertTrue(main { play().isShown })
                main { play().performClick() }; assertNotNull("звучит", a.sounding); waitFor("дозвучал", 10_000) { a.sounding == null }
                main { play().performClick(); play().performClick() }; assertNull("второе нажатие обрывает", a.sounding)
                main { a.addChapterSounds(listOf(file("bad.mp3", "это не звук"))) }; told(str(R.string.ps_chapter_bad)); assertEquals("гонг.wav", p.chapterSound)
                main { a.addChapterSounds(listOf(file("долгий.wav", tone(12)))) }; told(str(R.string.ps_chapter_cut, "долгий")); assertEquals("долгий.wav", p.chapterSound)
                fun choose(text: String) { main { row(R.string.ps_chapter).performClick() }; tapOn(withText(text), isDialog()) }
                choose(str(R.string.ps_warn_none)); assertEquals("", p.chapterSound); assertFalse(main { play().isShown }); assertFalse(marked(R.string.ps_chapter))
                choose("гонг"); assertEquals("прошлый еще здесь", "гонг.wav", p.chapterSound)
                choose(str(R.string.ps_chapter_turns)); assertEquals("*", p.chapterSound); assertEquals(str(R.string.ps_chapter_turns), value(R.string.ps_chapter))
                main { a.addChapterSounds(listOf(file("третий.wav", tone(1)), file("bad2.mp3", "нет"))) }; told(str(R.string.ps_chapter_some, 1, 2) + ". " + str(R.string.ps_chapter_bad)); assertEquals("очередь осталась", "*", p.chapterSound)
                main { row(R.string.ps_chapter).performClick() }; tapOn(withContentDescription(str(R.string.ps_chapter_hear, "третий")), isDialog()); assertNotNull(a.sounding); waitFor("дозвучал", 10_000) { a.sounding == null }
                tapOn(withContentDescription(str(R.string.ps_chapter_delete, "третий")), isDialog()); tapOn(withText(R.string.delete), isDialog()); waitFor("удален") { !File(dir, "третий.wav").exists() }; tapOn(withText("долгий"), isDialog())
                assertEquals("долгий.wav", p.chapterSound)
                main { row(R.string.ps_chapter).performLongClick() }; assertEquals("", p.chapterSound)
                undo(); waitFor("вернулся") { p.chapterSound == "долгий.wav" && value(R.string.ps_chapter) == "долгий" }
                File(dir, "долгий.wav").delete(); main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(TIMER)); selectTab(getTabAt(VOICE)) } }
                assertEquals("пропал - нет", str(R.string.ps_warn_none), value(R.string.ps_chapter))
            }
        } finally { ChapterSound.testDir = null; dir.deleteRecursively() }
    }

    /** Картинка под страницей: выбрали - она на образце, строки о ней появились; не картинка - сказано, прежняя на месте; сброс и "Отменить". */
    @Test fun pictureBehindPage() {
        val dir = File(ctx.cacheDir, "papers-test").apply { deleteRecursively() }; Paper.testDir = dir; val r = ReadingPrefs(ctx); r.theme = ReaderTheme.PAPER
        fun png(color: Int) = java.io.ByteArrayOutputStream().also { android.graphics.Bitmap.createBitmap(50, 80, android.graphics.Bitmap.Config.ARGB_8888).run { eraseColor(color); compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }.toByteArray()
        fun told(text: String) = waitFor(text) { main { all(a.window.decorView, TextView::class.java).any { it.text == text } } }
        fun sheet() = main { all(a.findViewById(R.id.sample), PageView::class.java).single().sheet }
        try {
            settings(SCREEN) {
                assertEquals(str(R.string.ps_warn_none), value(R.string.ps_paper_day)); assertFalse(shown(R.string.ps_paper_night)); assertFalse(shown(R.string.ps_paper_veil)); assertFalse(shown(R.string.ps_paper_tile))
                main { a.addPaper(file("синяя.png", png(0xFF2040C0.toInt())), night = false) }; waitFor("картинка") { r.paperDay != "" && sheet() != null }
                assertEquals(str(R.string.ps_paper_own), value(R.string.ps_paper_day)); assertTrue(shown(R.string.ps_paper_veil) && shown(R.string.ps_paper_tile))
                val first = r.paperDay
                main { a.addPaper(file("bad.png", "это не картинка"), night = false) }; told(str(R.string.ps_paper_bad)); assertEquals(first, r.paperDay)
                flip(R.string.ps_paper_tile); assertTrue(r.paperTile); pick(R.string.ps_paper_veil, 0); assertEquals(50, r.paperVeil)
                pick(R.string.ps_paper_day, 0); assertEquals("", r.paperDay); waitFor("ровный фон") { sheet() == null }; r.paperDay = first
                main { row(R.string.ps_paper_day).performLongClick() }; assertEquals("", r.paperDay); undo(); waitFor("вернулась") { r.paperDay == first && sheet() != null }
            }
            // подряд: обе целы, из двух для одной строки остается последняя; экран пересоздали, пока копировали, - новый все равно узнает
            settings(SCREEN) { sc ->
                val (red, green, blue) = listOf(0xFFFF0000, 0xFF00FF00, 0xFF0000FF).mapIndexed { i, c -> file("$i.png", png(c.toInt())) }
                main { a.addPaper(red, night = true); a.addPaper(green, night = false); a.addPaper(blue, night = false) }
                waitFor("последняя") { Paper.tones(r.paperDay)?.mid?.and(255)?.let { it > 200 } == true }
                assertTrue(Paper.file(dir, r.paperDay) != null && Paper.file(dir, r.paperNight) != null); assertTrue("старые не убраны", dir.list()!!.size <= 3); waitFor("на образце") { sheet() != null }
                val go = java.util.concurrent.CountDownLatch(1); Paper.queue { go.await(20, java.util.concurrent.TimeUnit.SECONDS) }
                main { a.addPaper(file("bad.png", "это не картинка"), night = false) }; sc.recreate(); sc.onActivity { a = it }; go.countDown(); told(str(R.string.ps_paper_bad))
                // плитку включили и выключили: лист от прежней просьбы не остается
                r.paperTile = true; sc.recreate(); sc.onActivity { a = it }; Thread.sleep(500); flip(R.string.ps_paper_tile); flip(R.string.ps_paper_tile); flip(R.string.ps_paper_tile); assertFalse(r.paperTile)
                // вид страницы сменили, пока экрана не было видно
                waitFor("лист") { sheet() != null }; sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); r.paperDay = ""; sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); waitFor("образец прежний") { sheet() == null }
            }
            // спрятанную строку поиск объясняет тем, что ее прячет: картинку другой половины - темой, вуаль и плитку - картинкой этой, а с контуром и ее темой
            r.paperNight = ""
            fun leads(theme: ReaderTheme, row: Int, to: Int) { r.theme = theme; settings(SCREEN) {
                val hit = search(str(row)).of(row); assertTrue("$theme: ${main { hit.text }}", str(R.string.ps_need_other, str(to)) in main { hit.text.toString() }); tapOn(sameInstance(hit), isDialog()); inView(to)
            } }
            leads(ReaderTheme.BLACK, R.string.ps_paper_day, R.string.ps_theme); leads(ReaderTheme.BLACK, R.string.ps_paper_veil, R.string.ps_paper_night); leads(ReaderTheme.CONTRAST, R.string.ps_paper_tile, R.string.ps_theme)
        } finally { Paper.testDir = null; dir.deleteRecursively() }
    }

    /** Ночь включили чтецом: фокус остается на выключателе, не на теме. Если телефон днем светлый, экран при этом строится заново. */
    @Test fun nightKeepsFocus() = asReader { r.theme = ReaderTheme.PAPER; settings(SCREEN) {
        val was = a; val anew = !main { a.systemNight() }
        main { row(R.string.reader_night).run { requestRectangleOnScreen(android.graphics.Rect(0, 0, width, height), true); performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) } }
        flip(R.string.reader_night); waitFor("экран заново") { (resumed() as? PlayerSettingsActivity)?.takeIf { !anew || it !== was }?.also { a = it } != null }
        waitFor("фокус на выключателе", 5000) { main { row(R.string.reader_night).isAccessibilityFocused } }
    } }

    /** Книга начинает фразу заново только из-за того, что слышно в ней. */
    @Test fun bookStampFollowsOnlySound() {
        val q = Prefs(ctx); val was = q.bookStamp()
        q.previewText = "проба"; q.dictPreviewText = "проба"; q.setCurrent(Dicts.Kind.STRESS, Dicts.NAMES); q.setSearchScope(Dicts.Kind.STRESS, Dicts.Scope.CURRENT)
        q.auditSortAlpha = !q.auditSortAlpha; q.accentBookTxt = !q.accentBookTxt; q.srRate = 1.7f; q.srMaxRate = 2.5f
        for (k in listOf("sr_symbols", "sr_pauses_off", "en_proxy_sr")) q.setRule(k, !q.rules().on(k))
        q.commaPauseMs = q.commaPauseMs; q.pitch = q.pitch; q.quoteRate = q.quoteRate   // умолчания впервые записаны в файл
        assertEquals(was, q.bookStamp())
        for (change in listOf<() -> Unit>({ q.voice = if (q.voice == "baya") "xenia" else "baya" }, { q.sampleRate = 72000 - q.sampleRate }, { q.commaPauseMs += 10 }, { q.quoteOn = !q.quoteOn }, { q.setOff(Dicts.Kind.STRESS, q.off(Dicts.Kind.STRESS).let { if (Dicts.SYSTEM in it) it - Dicts.SYSTEM else it + Dicts.SYSTEM }) })) {
            val old = q.bookStamp(); change(); assertNotEquals(old, q.bookStamp())
        }
        val dir = File(ctx.filesDir, "packs/zz_test"); val without = q.bookStamp()
        try {
            dir.mkdirs(); for (f in Packs.MODEL_FILES) File(dir, f).createNewFile()
            val json = JSONObject(ins.context.assets.open("golden_pack.json").bufferedReader().readText()).getJSONObject("pack").put("id", dir.name)
            File(dir, "pack.json").writeText(json.toString())
            assertNotEquals("пак поставлен", without, q.bookStamp())
        } finally { dir.deleteRecursively() }
        assertEquals("пак удален", without, q.bookStamp())
    }

    /** Экран книги, вернувшись из настроек, показывает страницу по новым, а без нужды не перестраивается. */
    @Test fun readerTakesNewLook() {
        lateinit var book: ReaderActivity
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("a.fb2", fb2("Старый мост", listOf(paras(12)))))).use {
            // соседний тест мог оставить экран на боку: книга просит портрет, и система строит ее окно второй раз
            waitFor("страница стоя") {
                val now = resumed() as? ReaderActivity
                now != null && main { now.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && now.pv.page != null }.also { if (it) book = now }
            }
            val was = main { book.pv.page }
            main { PlayerSettingsActivity.open(book) }
            waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
            tab(TIMER); flip(R.string.ps_timer_every)
            main { a.finish() }
            waitFor("снова книга") { resumed() is ReaderActivity }; Thread.sleep(500)
            assertSame("экран книги перестроен зря", book, resumed())
            main { PlayerSettingsActivity.open(book) }
            waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
            tab(TEXT); slide(R.string.ps_size, 36f)
            main { a.finish() }
            waitFor("экран заново") { (resumed() as? ReaderActivity)?.takeIf { it !== book }?.also { book = it } != null }
            waitFor("страница крупнее") { main { book.pv.page }.let { it != null && it != was } }
        }
    }

    /** Сноски внизу страницы включили посреди книги: страницы другие, место то же; выключили - прежние. */
    @Test fun pageNotesSwitchRelaysBook() {
        val ps = paras(24).mapIndexed { i, t -> "Слово<a l:href=\"#n$i\" type=\"note\">[$i]</a>. $t" }
        val notes = "<body name=\"notes\">${ps.indices.joinToString("") { "<section id=\"n$it\"><p>${paras(1, 2, it).single()}</p></section>" }}</body>"
        lateinit var book: ReaderActivity
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("n.fb2", fb2("Сноски", listOf(ps), notes)))).use {
            fun ready() = waitFor("страница") { (resumed() as? ReaderActivity)?.takeIf { b -> main { b.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && b.pv.page != null } }?.also { book = it } != null }
            ready(); waitFor("сверстано") { main { book.kept.pages?.estimated() == false } }
            repeat(3) { main { book.pv.onZone!!(Zone.NEXT) } }
            val was = main { book.pv.page!! }; assertTrue(was.startOffset > 0); assertTrue(main { book.pv.feet }.isEmpty())
            fun switch() {
                main { PlayerSettingsActivity.open(book) }
                waitFor("настройки") { (resumed() as? PlayerSettingsActivity)?.also { a = it } != null }
                tab(TEXT); flip(R.string.ps_page_notes)
                val old = book; main { a.finish() }
                waitFor("экран заново") { resumed().let { it is ReaderActivity && it !== old } }; ready()
            }
            switch(); assertTrue(r.pageNotes)
            waitFor("сноски внизу") { main { book.pv.feet }.isNotEmpty() }
            val now = main { book.pv.page!! }; assertNotEquals(was.span, now.span); assertTrue("$was -> $now", was.startOffset in now.startOffset until now.endOffset)
            switch(); assertFalse(r.pageNotes)
            waitFor("прежняя страница") { main { book.pv.page } == was }; assertTrue(main { book.pv.feet }.isEmpty())
        }
    }
    private fun resumed() = main { androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull() }

    private fun sh(c: String) = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(c)).use { it.readBytes().decodeToString().trim() }

    /** Как слышит чтец, размер целей и целые подписи; при обычном шрифте и 200 %, стоя и лежа. Проверки ATF идут на касаниях. */
    @Test fun spokenAndWhole() {
        val rare = mapOf(VOICE to R.string.ps_tempo_step, TIMER to R.string.ps_timer_seconds, CONTROL to R.string.ps_headset_stop, TEXT to R.string.ps_widows, SCREEN to R.string.ps_marking_night, BOOKS to R.string.ps_next_series)
        p.motion = true; p.stirThreshold = PlayerPrefs.STIR; r.brightness = 0.5f; openBook()
        val tall = ArrayList<String>()
        // после поворота строки на телефоне докладываются не сразу, и первая прокрутка бывает мимо
        fun more() {
            val b = { main { a.findViewById<View>(R.id.more_settings).let { v -> val r = android.graphics.Rect(); "${ctx.resources.configuration.fontScale} ${a.resources.configuration.orientation} вкладка ${a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition} фокус окна ${a.hasWindowFocus()} видно ${v.isShown} ${v.getGlobalVisibleRect(r)} $r, ${v.width}x${v.height}, прокрутка ${a.findViewById<View>(R.id.scroll).let { "${it.scrollY} из ${a.findViewById<View>(R.id.rows).height}, окно ${it.height}" }}" } } }
            val end = System.currentTimeMillis() + 10_000; var e: Throwable? = null
            while (true) { e = runCatching { onView(withId(R.id.more_settings)).perform(androidx.test.espresso.action.ViewActions.scrollTo()) }.exceptionOrNull() ?: break; assertTrue("${b()}\n${e.cause ?: e}", System.currentTimeMillis() < end) }
            onView(withId(R.id.more_settings)).perform(click())
        }
        val scale = sh("settings get system font_scale")
        try {
            for (s in listOf("1.0", "2.0")) {
                sh("settings put system font_scale $s"); waitFor("шрифт") { ctx.resources.configuration.fontScale == s.toFloat() }
                for (t in 0..2) bars(t) { ins.waitForIdleSync(); main { check("шрифт $s, шапка и колонтитул, вкладка $t") } }
                for (land in listOf(false, true)) for (t in VOICE..BOOKS) settings(t, more = t in rare) { sc ->
                    // и стоя явно: после прохода лежа экран так и остается на боку
                    val turn = if (land) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    sc.onActivity { it.requestedOrientation = if (land) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                    waitFor("поворот") { (resumed() as? PlayerSettingsActivity)?.takeIf { it.resources.configuration.orientation == turn }?.also { a = it } != null }
                    assertEquals("вкладка после поворота", t, main { a.findViewById<TabLayout>(R.id.tabs).selectedTabPosition })
                    rare[t]?.let {
                        assertTrue("раскрытое после поворота", shown(it))
                        // касание прокручивает к кнопке и запускает проверки доступности всего окна
                        more()
                        ins.waitForIdleSync(); assertFalse(shown(it))
                    }
                    // без "Дополнительно" не длиннее двух экранов
                    if (s == "1.0" && !land) main { val h = a.findViewById<View>(R.id.rows).height; val screen = a.findViewById<View>(R.id.scroll).height; if (h > 2 * screen) tall += "вкладка $t: $h при экране $screen" }
                    if (t in rare) { more(); ins.waitForIdleSync() }
                    main { check("шрифт $s, лежа $land, вкладка $t") }
                    if (t == TIMER) {
                        main { row(R.string.ps_power).performClick() }; tapOn(withText(R.string.ps_done), isDialog())   // обрезанную кнопку Espresso не нажмет
                        main { row(R.string.ps_timer).performClick() }
                        onView(withText(R.string.ps_terms_edit)).inRoot(isDialog()).check(matches(isCompletelyDisplayed())); tapOn(withText(R.string.cancel), isDialog())
                        timerSheet("шрифт $s, лежа $land")
                    }
                    if (t == VOICE) {
                        voiceWindow(); onView(only).inRoot(isDialog()).check(matches(isCompletelyDisplayed()))
                        main { (a.dialog as AlertDialog).listView.let { l ->
                            assertTrue("шрифт $s, лежа $land: список ${l.height}", l.height >= 96 * a.resources.displayMetrics.density)
                            for (v in all(l, VoiceRow::class.java)) {
                                val n = v.getChildAt(0) as TextView; val b = v.getChildAt(1); val min = 48 * a.resources.displayMetrics.density - 1
                                assertTrue("шрифт $s, лежа $land: ${n.text}, кнопка ${b.width}x${b.height}", b.width >= min && b.height >= min && b.right <= v.width && b.bottom <= v.height)
                                assertFalse("слово разорвано: ${n.text}", (1 until n.lineCount).map { n.layout.getLineStart(it) }.any { n.text[it - 1].isLetter() && n.text[it].isLetter() })
                                v.createAccessibilityNodeInfo().let { i -> assertEquals(n.text.toString(), i.text.toString()); assertTrue(i.isCheckable); assertEquals(v.isChecked, i.isChecked) }
                            }
                        } }
                        choice(Voices.voiceNames(ctx).size)
                    }
                }
            }
            assertEquals("длинные вкладки", emptyList<String>(), tall)
        } finally { if (scale == "null" || scale.isEmpty()) sh("settings delete system font_scale") else sh("settings put system font_scale $scale") }
    }

    /** Лист таймера с самым длинным списком: цифры целиком, кнопки крупные и не за краем, до нижней строки можно дойти. */
    private fun timerSheet(where: String) {
        val was = p.timerTerms; p.timerTerms = (1429..1440).toList()
        val sheet = main { ReaderSheets.timer(a, 60_000, p, {}, {}, markAhead = true) }
        try {
            onView(withId(R.id.editTerms)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo())
            main {
                val grid = sheet.findViewById<ViewGroup>(R.id.minutes)!!; val min = 48 * a.resources.displayMetrics.density - 1
                val all = all(grid, Button::class.java)
                assertEquals(where, 12, all.size)
                for (b in all) assertTrue("$where: ${b.text}, ${b.width}x${b.height}, строк ${b.lineCount}", b.width >= min && b.height >= min && b.lineCount == 1 &&
                    b.layout.getLineWidth(0) <= b.width - b.compoundPaddingLeft - b.compoundPaddingRight && b.right <= (b.parent as View).width)
                assertEquals("$where: кнопки разной ширины", 1, all.map { (it.width + 1) / 3 }.toSet().size)
                for (b in all(sheet.findViewById(R.id.chapters), Button::class.java)) assertTrue("$where: ${b.text}, ${b.width}x${b.height}, строк ${b.lineCount}",
                    b.height >= min && b.lineCount == 1 && b.layout.getLineWidth(0) <= b.width - b.compoundPaddingLeft - b.compoundPaddingRight && b.right <= (b.parent as View).width)
                for (id in listOf(R.id.toChapterEnd, R.id.toMark, R.id.timerMore, R.id.timerOff, R.id.editTerms, R.id.timerSettings)) sheet.findViewById<Button>(id)!!.let { b ->
                    assertTrue("$where: ${b.text} обрезана", b.lineCount > 1 || b.paint.measureText(b.text.toString()) <= b.width - b.compoundPaddingLeft - b.compoundPaddingRight)
                }
            }
            // окно списка: кнопки целиком и не прокручены, до "Вернуть обычный" можно дойти
            tapOn(withId(R.id.editTerms), isDialog())
            onView(withText(R.string.ps_terms_default)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.scrollTo())
            onView(withText(R.string.save)).inRoot(isDialog()).check(matches(isCompletelyDisplayed()))
            tapOn(withText(R.string.cancel), isDialog())
        } finally { main { sheet.dismiss() }; p.timerTerms = was }
    }

    /** Касания ловит и вокруг себя. */
    private fun widened(v: View, min: Float) = android.os.Build.VERSION.SDK_INT >= 29 && (v.parent as View).touchDelegate?.touchDelegateInfo?.let { d -> (0 until d.regionCount).any { i -> d.getRegionAt(i).bounds.let { it.height() >= min && it.width() >= min } } } == true
    private fun check(where: String) {
        val min = 48 * a.resources.displayMetrics.density - 1
        val rows = a.findViewById<View>(R.id.rows)
        val bad = ArrayList<String>()
        for (v in all(rows, View::class.java)) if (v.isShown && (v.isClickable || v is Slider)) {
            if ((v.height < min || v.width < min) && !widened(v, min)) bad += "мала цель: $v"
            if (!v.isFocusable) bad += "без фокуса: $v"
            if (v.right > (v.parent as View).width) bad += "за краем: $v"
        }
        for (v in all(rows, TextView::class.java)) if (v.isShown && v !is EditText && v.layout != null)
            if (v.layout.getLineTop(v.lineCount) > v.height - v.compoundPaddingTop - v.compoundPaddingBottom + 1) bad += "обрезано: ${v.text}"
            else if ((1 until v.lineCount).map { v.layout.getLineStart(it) }.any { v.text[it - 1].isLetter() && v.text[it].isLetter() }) bad += "слово разорвано: ${v.text}"
        for (s in all(rows, Slider::class.java)) if (s.isShown) {
            if (s.contentDescription.isNullOrEmpty()) bad += "ползунок без названия"
            if (s.accessibilityNodeProvider != null || AccessibilityNodeInfoCompat.wrap(s.createAccessibilityNodeInfo()).stateDescription.isNullOrEmpty()) bad += "у ползунка два узла или нет значения: ${s.contentDescription}"
            val head = (s.parent.parent as ViewGroup).getChildAt(0)
            if (all(head, TextView::class.java).any { it.isImportantForAccessibility }) bad += "у ползунка второй узел: ${s.contentDescription}"
        }
        for (s in all(rows, MaterialSwitch::class.java)) if (s.isShown && (s.isImportantForAccessibility || (s.parent as View).createAccessibilityNodeInfo().className != Switch::class.java.name)) bad += "тумблер отдельно от строки"
        assertEquals(where, emptyList<String>(), bad)
    }
}
