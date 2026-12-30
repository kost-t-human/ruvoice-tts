package ru.kost.ruvoice.reader

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.ParaKind

/** SharedPreferences в памяти: Robolectric в проекте нет, а ReadingPrefs принимает prefs извне. */
class FakePrefs(val m: MutableMap<String, Any?> = HashMap()) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = HashMap(m)
    override fun getString(k: String, d: String?) = m[k] as? String ?: d
    @Suppress("UNCHECKED_CAST") override fun getStringSet(k: String, d: MutableSet<String>?) = m[k] as? MutableSet<String> ?: d
    override fun getInt(k: String, d: Int) = m[k] as? Int ?: d
    override fun getLong(k: String, d: Long) = m[k] as? Long ?: d
    override fun getFloat(k: String, d: Float) = m[k] as? Float ?: d
    override fun getBoolean(k: String, d: Boolean) = m[k] as? Boolean ?: d
    override fun contains(k: String) = m.containsKey(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val pending = HashMap<String, Any?>(); val removed = HashSet<String>(); var clear = false
        fun put(k: String, v: Any?) = apply { pending[k] = v; removed.remove(k) }
        override fun putString(k: String, v: String?) = put(k, v)
        override fun putStringSet(k: String, v: MutableSet<String>?) = put(k, v)
        override fun putInt(k: String, v: Int) = put(k, v)
        override fun putLong(k: String, v: Long) = put(k, v)
        override fun putFloat(k: String, v: Float) = put(k, v)
        override fun putBoolean(k: String, v: Boolean) = put(k, v)
        override fun remove(k: String) = apply { pending.remove(k); removed += k }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            if (clear) m.clear()
            m.keys.removeAll(removed); m.putAll(pending); return true
        }
        override fun apply() { commit() }
    }
}

class ReadingPrefsTest {
    private fun prefs(m: Map<String, Any?> = emptyMap()) = ReadingPrefs(null, FakePrefs(HashMap(m)))

    /** Картинка под страницей: у светлых тем своя, у темных своя; текст на ней виден, а сама тема остается какой была. */
    @Test fun paperTintsColors() {
        val dark = "202020-000000-404040-1.jpg"; val light = "f0e0c0-c0b090-ffffff-2.jpg"
        val p = prefs(mapOf("paperDay" to dark, "paperNight" to light)); val was = p.theme.colors
        p.colors(false).run {
            assertEquals(Paper.Look(dark, false, (178 shl 24) or 0xFAF7F0), paper); assertFalse(this.dark); assertTrue(contrast(text, bg) >= 4.5)
            assertTrue("фон между темой и картинкой", luminance(bg) < luminance(was.bg) && luminance(bg) > luminance(0xFF202020.toInt()))
        }
        assertFalse(p.faint(false)); p.paperVeil = 0; p.colors(false).run { assertEquals(0xFF202020.toInt(), bg); assertTrue(this.dark); assertTrue("текст посветлел", contrast(text, bg) >= 4.5) }
        assertFalse("тема та же, светлая", p.dark || p.night(false)); p.toggleNight(false); assertEquals(ReaderTheme.BLACK, p.theme); assertEquals(light, p.colors(false).paper!!.name); p.toggleNight(false); assertEquals(ReaderTheme.PAPER, p.theme)
        p.paperDay = "808080-000000-ffffff-3.jpg"; assertTrue("пестрая без пелены", p.faint(false)); p.paperVeil = 90; assertFalse(p.faint(false))
        p.theme = ReaderTheme.CONTRAST; assertSame(ReaderTheme.CONTRAST.colors, p.colors(false))
        p.theme = ReaderTheme.PAPER; for (bad in listOf("", "../x.jpg", "808080-000000-ffffff-3.jpg/..", "чужое.jpg")) { p.paperDay = bad; assertSame(was, p.colors(false)) }
    }

    /** Снимок с камеры ужимается до экрана, узор не растет, длинная полоса памяти не съедает. */
    @Test fun paperScale() {
        assertEquals(0.8f, Paper.scale(3000, 3000, 1080, 2400), 1e-3f); assertEquals(1f, Paper.scale(200, 300, 1080, 2400)); assertEquals(0.6f, Paper.scale(3000, 4000, 1080, 2400), 1e-3f)
        Paper.scale(500, 40000, 1080, 2400).let { assertTrue("$it", 500 * it * 40000 * it <= 2.51f * 1080 * 2400) }
    }

    @Test fun defaults() {
        val p = prefs()
        assertEquals(20f, p.fontSizeSp); assertEquals(1.15f, p.lineSpacing); assertEquals(0.3f, p.paraSpacingEm)
        assertEquals(1.5f, p.redLineEm); assertEquals(16, p.marginDp); assertEquals(16, p.marginTopDp); assertEquals(16, p.marginBottomDp)
        assertFalse(p.bold); assertEquals(ReaderTheme.PAPER, p.theme); assertEquals(0, p.highlightDay); assertEquals(0, p.highlightNight); assertEquals(Marking.NORMAL, p.markingDay); assertEquals(Marking.NORMAL, p.markingNight); assertEquals(80, p.noteSize)
        assertEquals(-1f, p.brightness); assertEquals(ScreenOrientation.SYSTEM, p.orientation)
        assertEquals(TurnLook.NONE, p.turnLook); assertEquals(300, p.turnMs); assertTrue(p.turnVoice)
        assertEquals(200, p.autoSpeed); p.autoSpeed = 5000; assertEquals(800, p.autoSpeed)
        assertEquals(0, p.screenMinutes); assertEquals(KeepScreenOn.WHILE_READING, p.keepScreenOn); assertTrue(p.volumeKeysTurnPages); assertEquals(VolumeAloud.VOLUME, p.volumeKeysAloud); assertFalse(p.volumeKeysWithReader)
        assertFalse(p.tapZonesMirrored); assertEquals(Hyphenation.NORMAL, p.hyphenation)
        assertEquals(TapCenter.PLAY, p.tapCenter); assertEquals(TapSides.TURN, p.tapSides); assertEquals(3, p.tapEdge); assertEquals(TapBand.SAME, p.tapTop); assertEquals(TapBand.REST, p.tapBottom); assertEquals(4, p.tapBand); assertTrue(p.swipeUp)
        assertEquals(HoldText.MENU, p.holdText); assertFalse(p.readFromWord); assertFalse(p.doubleTap); assertEquals(0, p.holdMs); assertEquals(EdgeLight.BOTH, p.edgeLight); assertEquals(1, p.edgeThirds); assertEquals(TwoFingers.NOTHING, p.twoFingers); assertFalse(p.textOnly); assertTrue(p.swipePanel)
        assertTrue(p.justify); assertTrue(p.widows)
        assertEquals("serif", p.typeface); assertEquals(0f, p.letterSpacingEm); assertFalse(p.large); assertTrue(p.highlight); assertTrue(p.dimImagesAtNight)
        assertFalse(p.pageNotes); assertFalse(p.tidySpaces); assertFalse(p.panelHidden); assertFalse(p.panelTold)
        // день и ночь без выбранных раньше тем
        p.toggleNight(false); assertEquals(ReaderTheme.BLACK, p.theme)
        prefs(mapOf("theme" to "GRAY")).run { toggleNight(false); assertEquals(ReaderTheme.PAPER, theme) }
    }

    /** Хеш вида лежит в books.json: в новом процессе он должен выйти тем же, поэтому число записано здесь. */
    @Test fun lookHashSameInEveryProcess() {
        val s = prefs().look(1f, 2.625f, 996, 1800, 50000)
        assertEquals("20.0|serif|0|1.15|0.3|16|16|16|1.5|true|false|true|NORMAL|headBreak|1.0|2.625|996|1800|50000", s)
        assertEquals(-2111881831, s.hashCode())
        assertNotEquals(s, prefs(mapOf("hyphenation" to "NONE")).look(1f, 2.625f, 996, 1800, 50000))
    }

    @Test fun rangesClampedOnWrite() {
        val p = prefs()
        p.fontSizeSp = 5f; assertEquals(12f, p.fontSizeSp); p.fontSizeSp = 100f; assertEquals(64f, p.fontSizeSp)
        p.lineSpacing = 0.1f; assertEquals(0.9f, p.lineSpacing); p.lineSpacing = 5f; assertEquals(2f, p.lineSpacing)
        p.paraSpacingEm = -1f; assertEquals(0f, p.paraSpacingEm); p.paraSpacingEm = 3f; assertEquals(1f, p.paraSpacingEm)
        p.redLineEm = -1f; assertEquals(0f, p.redLineEm); p.redLineEm = 9f; assertEquals(3f, p.redLineEm)
        p.marginDp = -4; assertEquals(0, p.marginDp); p.marginTopDp = 999; assertEquals(64, p.marginTopDp)
        p.marginBottomDp = -1; assertEquals(0, p.marginBottomDp)
        p.highlightDay = 9; assertEquals(HIGHLIGHT_PLAIN, p.highlightDay); p.highlightNight = -3; assertEquals(0, p.highlightNight)
    }

    @Test fun brightnessRanges() {
        val p = prefs()
        p.brightness = 0.5f; assertEquals(0.5f, p.brightness); assertEquals(0, p.dimAlpha())
        p.brightness = 0.001f; assertEquals(0.01f, p.brightness)
        p.brightness = 5f; assertEquals(1f, p.brightness)
        p.brightness = -0.3f; assertEquals(-0.3f, p.brightness); assertTrue(p.dimAlpha() in 1..255)
        p.brightness = -0.9f; assertEquals(-0.6f, p.brightness)
        val max = p.dimAlpha(); p.brightness = -0.3f
        assertTrue(max > p.dimAlpha())
        assertTrue("полной темноты быть не должно: $max", max < 230)
        p.brightness = -1f; assertEquals(-1f, p.brightness); assertEquals(0, p.dimAlpha())
        p.brightness = -7f; assertEquals(-1f, p.brightness)
    }

    @Test fun nightMigratesToTheme() {
        assertEquals(ReaderTheme.BLACK, prefs(mapOf("night" to true)).theme)
        assertEquals(ReaderTheme.PAPER, prefs(mapOf("night" to false)).theme)
        val fp = FakePrefs(hashMapOf("night" to true)); val p = ReadingPrefs(null, fp)
        p.theme
        assertFalse("старый ключ night остался", fp.contains("night"))
        assertEquals("BLACK", fp.getString("theme", null))
        assertEquals(ReaderTheme.WHITE, prefs(mapOf("night" to true, "theme" to "WHITE")).theme)
    }

    @Test fun hyphenateMigratesToHyphenation() {
        assertEquals(Hyphenation.NONE, prefs(mapOf("hyphenate" to false)).hyphenation)
        assertEquals(Hyphenation.NORMAL, prefs(mapOf("hyphenate" to true)).hyphenation)
        assertEquals(Hyphenation.FULL, prefs(mapOf("hyphenate" to false, "hyphenation" to "FULL")).hyphenation)
    }

    @Test fun badEnumFallsBackToDefault() {
        val p = prefs(mapOf("theme" to "NOPE", "orientation" to "X", "keepScreenOn" to "", "hyphenation" to "?", "tapCenter" to "play", "tapSides" to "", "tapEdge" to 0, "markingDay" to "RED"))
        assertEquals(TapCenter.PLAY, p.tapCenter); assertEquals(TapSides.TURN, p.tapSides); assertEquals("на ноль не делить", 3, p.tapEdge)
        assertEquals(Marking.NORMAL, p.markingDay)
        assertEquals(ReaderTheme.PAPER, p.theme); assertEquals(ScreenOrientation.SYSTEM, p.orientation)
        assertEquals(KeepScreenOn.WHILE_READING, p.keepScreenOn); assertEquals(Hyphenation.NORMAL, p.hyphenation)
    }

    /** Крупный шрифт отдельно от темы, а у выбравших прежнюю тему "Крупно" все как было, пока не выключат. */
    @Test fun largeApartFromTheme() {
        val old = prefs(mapOf("theme" to "LARGE")); assertTrue(old.large); assertEquals(28f, old.effFontSizeSp)
        assertEquals(listOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), listOf(old.theme.bg, old.theme.text))
        old.large = false; assertFalse(old.large); assertEquals(20f, old.effFontSizeSp); assertEquals(ReaderTheme.WHITE, old.theme)
        val p = prefs(); assertFalse(p.large); p.large = true; p.theme = ReaderTheme.YELLOW_ON_BLACK
        assertTrue(p.large); assertEquals(28f, p.effFontSizeSp); assertEquals(1.4f, p.effLineSpacing); assertTrue(p.effBold)
    }

    /** Расстояние между буквами меняет разбивку, а без него она прежняя ([lookHashSameInEveryProcess]). */
    /** Вид, взятый для верстки, живет сам по себе. */
    @Test fun stillKeepsLook() {
        val p = prefs(mapOf("fontSizeSp" to 20f, "typeface" to "sans", "widows" to false)); val was = p.layoutKey; val still = p.still(); assertEquals(was, still.layoutKey)
        p.fontSizeSp = 30f; p.typeface = "mono"; p.widows = true; p.marginDp = 40; p.hyphenation = Hyphenation.NONE; p.pageNotes = !p.pageNotes; p.headings = Headings.TEXT
        assertNotEquals(was, p.layoutKey); assertEquals(was, still.layoutKey); assertEquals(p.layoutKey, p.still().layoutKey)
    }

    @Test fun letterSpacingInLayoutKey() {
        val p = prefs(); val before = p.layoutKey
        p.headGapEm = 2f; assertNotEquals(before, p.layoutKey); p.headGapEm = 9f; assertEquals(4f, p.headGapEm); p.headGapEm = 0f; assertEquals("исходное страниц не пересчитывает", before, p.layoutKey)
        p.letterSpacingEm = 0.02f; assertNotEquals(before, p.layoutKey)
        p.letterSpacingEm = 1f; assertEquals(0.12f, p.letterSpacingEm); p.letterSpacingEm = -1f; assertEquals(before, p.layoutKey)
    }

    @Test fun pageNotesInLayoutKey() {
        val p = prefs(); assertFalse(p.pageNotes); val before = p.look()
        p.pageNotes = true; assertEquals("$before|notes", p.look())
        p.noteSize = 95; assertEquals("$before|notes|notes95", p.look()); p.noteSize = 80; assertEquals("обычный размер ключа не меняет", "$before|notes", p.look())
        p.noteSize = 95; p.pageNotes = false; assertEquals("сносок внизу нет", before, p.look())
        p.noteSize = 500; assertEquals(100, p.noteSize); assertEquals(80, prefs(mapOf("noteSize" to "крупно")).noteSize)
    }

    /** Выключка коротких строк пересчитывает страницы, только когда она есть. */
    @Test fun justifyShortInLayoutKey() {
        val p = prefs(); assertFalse(p.justifyShort); val before = p.look()
        p.justifyShort = true; assertEquals("$before|short", p.look())
        p.justify = false; val plain = p.look(); p.justifyShort = false; assertEquals(plain, p.look())
    }

    @Test fun headingsInLayoutKey() {
        val p = prefs(); assertEquals(Headings.NORMAL, p.headings); val before = p.look()
        p.headings = Headings.LARGER; assertEquals("$before|LARGER", p.look())
        p.headings = Headings.NORMAL; assertEquals("прежние страницы не пересчитываются", before, p.look())
        assertEquals("чужое значение", Headings.NORMAL, prefs(mapOf("headings" to "HUGE")).headings)
        assertEquals(1.3f, ParaStyles.sizeScale(ParaKind.TITLE, Headings.NORMAL)); assertEquals(1.1f, ParaStyles.sizeScale(ParaKind.SUBTITLE, Headings.NORMAL))
        for (h in Headings.entries) assertEquals(1f, ParaStyles.sizeScale(ParaKind.TEXT, h))
    }

    /** Включено сразу, и страницы прежних версий пересчитываются: разбивка другая. */
    @Test fun headBreakInLayoutKey() {
        val p = prefs(); assertTrue(p.headBreak); val before = p.look()
        p.headBreak = false; assertEquals(before.replace("|headBreak", ""), p.look()); assertNotEquals(before, p.look())
    }

    @Test fun tidySpacesInLayoutKey() {
        val p = prefs(); assertFalse(p.tidySpaces); val before = p.look()
        p.tidySpaces = true; assertEquals("$before|tidy", p.look())
        p.tidySpaces = false; assertEquals(before, p.look())
    }

    @Test fun largeThemeOverrides() {
        val p = prefs(); p.fontSizeSp = 18f; p.lineSpacing = 1.0f
        assertEquals(18f, p.effFontSizeSp); assertEquals(1.0f, p.effLineSpacing); assertFalse(p.effBold)
        p.theme = ReaderTheme.LARGE
        assertEquals(28f, p.effFontSizeSp); assertEquals(1.4f, p.effLineSpacing); assertTrue(p.effBold)
        assertEquals(18f, p.fontSizeSp)
    }

    @Test fun markOrders() {
        val all = listOf(20 to 3L, 5 to 9L, 70 to 1L).map { (o, at) -> ru.kost.ruvoice.player.Place(o, at, "") }
        assertEquals(listOf(listOf(5, 20, 70), listOf(70, 20, 5), listOf(5, 20, 70), listOf(70, 20, 5)), MarkOrder.entries.map { o -> o.sort(all).map { it.offset } })
    }

    /** Прежние один цвет и одна сила достаются и светлым, и темным темам, один раз; то же из старого файла настроек. */
    @Test fun highlightSplit() {
        val p = prefs(mapOf("highlightColor" to 2, "marking" to "STRONG"))
        assertEquals(listOf(2, 2), listOf(p.highlightDay, p.highlightNight)); assertEquals(listOf(Marking.STRONG, Marking.STRONG), listOf(p.markingDay, p.markingNight))
        p.highlightNight = 0; p.markingNight = Marking.WEAK
        assertEquals(2, p.highlightColor(false)); assertEquals(0, p.highlightColor(true)); assertEquals(Marking.STRONG, p.marking(false)); assertEquals(Marking.WEAK, p.marking(true))
        val old = org.json.JSONObject(ru.kost.ruvoice.player.BooksFile.build(emptyList(), emptyMap<String, Any>(), emptyMap<String, Any>())).put("reading", org.json.JSONObject(mapOf("highlightColor" to 3, "marking" to "LINE")))
        val none = java.io.File("нет такой")
        assertEquals(mapOf("highlightDay" to 3, "highlightNight" to 3, "markingDay" to "LINE", "markingNight" to "LINE"), ru.kost.ruvoice.player.BooksFile.parse(old.toString()).look(none, none))
    }

    @Test fun themePalettes() {
        assertEquals(ReaderTheme.BLACK, ReaderTheme.SYSTEM.resolve(true)); assertEquals(ReaderTheme.PAPER, ReaderTheme.SYSTEM.resolve(false))
        assertEquals(ReaderTheme.SEPIA, ReaderTheme.SEPIA.resolve(true))
        assertEquals(0xFFFFFFFF.toInt(), ReaderTheme.CONTRAST.bg); assertEquals(0xFF000000.toInt(), ReaderTheme.CONTRAST.text)
        assertTrue(ReaderTheme.CONTRAST.outline); assertFalse(ReaderTheme.PAPER.outline)
        assertTrue(ReaderTheme.BLACK.dark && !ReaderTheme.WHITE.dark)
        for ((t, ink) in listOf(ReaderTheme.WHITE_ON_BLACK to 0xFFFFFFFF.toInt(), ReaderTheme.YELLOW_ON_BLACK to 0xFFFFFF00.toInt())) {
            assertEquals(0xFF000000.toInt(), t.bg); assertEquals(ink, t.text); assertEquals(ink, t.accent); assertTrue(t.outline && t.dark)
        }
        assertEquals(HIGHLIGHT_PLAIN, HIGHLIGHT_COLORS.size); assertEquals(HIGHLIGHT_PLAIN, HIGHLIGHT_LABELS.lastIndex)
    }

    @Test fun markColorsReadableOnEveryTheme() {
        for (t in ReaderTheme.values()) for (h in 1 until HIGHLIGHT_COLORS.size) {
            val min = if (t.outline) 7.0 else 4.5
            val c = if (t.outline) t.accent else readableColor(HIGHLIGHT_COLORS[h], t.bg)
            val ratio = contrast(c, t.bg)
            assertTrue("$t пресет $h: контраст $ratio", ratio >= min)
        }
    }

    /** Шапка: порядок всегда один, пустая - тоже выбор, непонятное - как не записано. */
    @Test fun headParts() {
        val p = prefs(); assertEquals(listOf(HeadPart.PERCENT, HeadPart.PAGE), p.head)
        p.head = listOf(HeadPart.BOOK, HeadPart.PERCENT, HeadPart.BOOK); assertEquals(listOf(HeadPart.PERCENT, HeadPart.BOOK), p.head)
        p.head = emptyList(); assertEquals(emptyList<HeadPart>(), p.head)
        assertEquals(listOf(HeadPart.PERCENT, HeadPart.PAGE), prefs(mapOf("head" to "PAGE,CLOCK")).head)
        val take = ru.kost.ruvoice.player.BooksFile.READING["head"]!!
        assertEquals("PERCENT,CHAPTER", take("CHAPTER,PERCENT")); assertEquals("", take("")); assertNull(take("CLOCK")); assertNull(take(5))
    }

    /** Кнопки шапки: порядок свой, незнакомая пропущена, прежний выбор закладки среди подписей остается. */
    @Test fun headButtons() {
        val usual = listOf(BookAct.VOICE, BookAct.TIMER, BookAct.CONTENTS)
        val p = prefs(); assertEquals(usual, p.headButtons); p.headButtons = listOf(BookAct.FIND, BookAct.VOICE); assertEquals(listOf(BookAct.FIND, BookAct.VOICE), p.headButtons)
        p.headButtons = emptyList(); assertEquals(emptyList<BookAct>(), p.headButtons)
        val old = prefs(mapOf("head" to "PAGE,MARK")); assertEquals(usual.dropLast(1) + BookAct.MARK + BookAct.CONTENTS, old.headButtons); old.headButtons = usual; assertEquals(usual, old.headButtons)
        assertTrue(p.headImage); p.headImage = false; assertFalse(p.headImage); assertEquals(false, ru.kost.ruvoice.player.BooksFile.READING["headImage"]!!(false))
        assertEquals("выбранное прежде остается", listOf(BookAct.VOICE, BookAct.DICT), prefs(mapOf("headButtons" to "VOICE,DICT")).headButtons)
        assertEquals(listOf(BookAct.TIMER), prefs(mapOf("headButtons" to "TELEPORT,TIMER,TIMER")).headButtons)
        assertFalse(BookAct.QUICK in prefs(mapOf("quick" to "QUICK,FIND")).quick)
        assertEquals(listOf(FootPart.TIME, FootPart.PAGE), prefs(mapOf("foot" to "PAGE,WEATHER,TIME")).foot)
    }

    /** Своя тема: темная она или нет, решает фон; прочим темам ее цвета не достаются. */
    @Test fun ownTheme() {
        val p = prefs(mapOf("theme" to "OWN")); val c = p.colors(true)
        assertEquals(listOf(ReaderTheme.PAPER.bg, ReaderTheme.PAPER.text, HIGHLIGHT_COLORS[3]), listOf(c.bg, c.text, c.accent)); assertFalse(c.dark); assertFalse(p.dark)
        p.ownBg = 0x14213A; p.ownText = 0xFFE3F1E0.toInt(); p.ownMark = 0xFFFFFF00.toInt()
        assertEquals("прозрачного фона не бывает", 0xFF14213A.toInt(), p.ownBg); assertTrue(p.dark)
        assertEquals(listOf(p.ownBg, p.ownText, p.ownMark), p.colors(false).run { listOf(bg, text, accent) })
        for (t in ReaderTheme.entries - ReaderTheme.OWN) assertSame(t.resolve(true).colors, p.colors(true, t))
        // кнопка ночи: своя темная уходит на дневную и возвращается; фон посветлел - она уже дневная
        p.toggleNight(false); assertEquals(ReaderTheme.PAPER, p.theme); p.toggleNight(false); assertEquals(ReaderTheme.OWN, p.theme)
        p.toggleNight(false); p.ownBg = ReaderTheme.SEPIA.bg; p.toggleNight(false); assertEquals(ReaderTheme.BLACK, p.theme)
        assertEquals(ReaderTheme.OWN.bg, prefs(mapOf("ownBg" to "красный")).ownBg)
    }

    /** Фон человек берет любой, и метки сносок видны на каждом. */
    @Test fun markReadableOnAnyBackground() {
        for (r in 0..255 step 51) for (g in 0..255 step 51) for (b in 0..255 step 51) {
            val bg = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            for (c in HIGHLIGHT_COLORS.drop(1) + bg) assertTrue("%06X на %06X".format(c and 0xFFFFFF, bg and 0xFFFFFF), contrast(readableColor(c, bg), bg) >= 4.5)
        }
    }

    @Test fun gettersClampOldValues() {
        val p = prefs(mapOf("fontSizeSp" to 5f, "lineSpacing" to Float.NaN, "marginDp" to 500, "brightness" to Float.NaN, "redLineEm" to 9f))
        assertEquals(12f, p.fontSizeSp); assertEquals(1.15f, p.lineSpacing); assertEquals(64, p.marginDp)
        assertEquals(-1f, p.brightness); assertEquals(3f, p.redLineEm)
        assertEquals(-0.6f, prefs(mapOf("brightness" to -0.9f)).brightness)
    }

    @Test fun largeKeepsBiggerUserChoice() {
        val p = prefs(mapOf("theme" to "LARGE", "fontSizeSp" to 40f, "lineSpacing" to 1.8f))
        assertEquals(40f, p.effFontSizeSp); assertEquals(1.8f, p.effLineSpacing)
    }

    /** Кнопка "Ночь"/"День" возвращает ту тему, что была, а не первую попавшуюся; при "как в системе" смотрит, что сейчас. */
    @Test fun nightToggleRemembersThemes() {
        val p = prefs()
        p.theme = ReaderTheme.SEPIA
        p.toggleNight(false); assertEquals(ReaderTheme.BLACK, p.theme)
        p.theme = ReaderTheme.GRAY
        p.toggleNight(false); assertEquals(ReaderTheme.SEPIA, p.theme)
        p.toggleNight(false); assertEquals(ReaderTheme.GRAY, p.theme)
        p.theme = ReaderTheme.SYSTEM
        p.toggleNight(true); assertFalse(p.theme.resolve(true).dark)
        p.toggleNight(true); assertTrue(p.theme.resolve(true).dark)
        // дневной была "как в системе", а система с тех пор стемнела: все равно день
        p.theme = ReaderTheme.SYSTEM
        p.toggleNight(false); assertTrue(p.theme.dark)
        p.toggleNight(true); assertFalse(p.theme.resolve(true).dark)
    }
}
