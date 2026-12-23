package ru.kost.ruvoice.reader

import android.view.KeyEvent.KEYCODE_VOLUME_DOWN
import android.view.KeyEvent.KEYCODE_VOLUME_UP
import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.reader.VolumeKeys.Does.*

class VolumeKeysTest {
    private val k = VolumeKeys()
    private fun down(repeat: Int = 0, playing: Boolean = true, turns: Boolean = true, steps: Boolean = true, key: Int = KEYCODE_VOLUME_DOWN) = k.down(key, repeat, playing, turns, steps)
    private fun up(playing: Boolean = true, turns: Boolean = true, steps: Boolean = true, key: Int = KEYCODE_VOLUME_DOWN) = k.up(key, playing, turns, steps)

    /** Без настройки все как было: читает - громкость, молчит - листает, и удержание листает дальше. */
    @Test fun usual() {
        assertEquals(VOLUME, down(steps = false)); assertEquals(VOLUME, down(1, steps = false)); assertFalse(up(steps = false))
        for (r in 0..2) assertEquals(TURN, down(r, playing = false, steps = false)); assertTrue(up(playing = false, steps = false))
        assertEquals(VOLUME, down(playing = false, turns = false, steps = false)); assertFalse(up(playing = false, turns = false, steps = false))
        assertEquals("чужая клавиша", VOLUME, down(key = 4)); assertFalse(up(key = 4))
    }

    /** Удержание - один шаг, отпускание системе не достается. */
    @Test fun holdStepsOnce() {
        assertEquals(STEP, down()); for (r in 1..10) assertEquals(NOTHING, down(r)); assertTrue(up())
        assertEquals("следующее нажатие", STEP, down()); assertTrue(up())
        assertEquals(STEP, down(key = KEYCODE_VOLUME_UP)); assertTrue(up(key = KEYCODE_VOLUME_UP))
    }

    /** Книга замолчала или заговорила, пока клавишу держат: ни листов, ни скачка громкости, ни шага без нажатия. */
    @Test fun bookChangesUnderHold() {
        assertEquals(STEP, down()); assertEquals(NOTHING, down(1, playing = false)); assertTrue(up(playing = false, turns = false))
        assertEquals(TURN, down(playing = false)); assertEquals(NOTHING, down(1)); assertEquals(NOTHING, down(2, playing = false)); assertTrue(up())
        // отпускание ушло окну, открытому поверх книги
        assertEquals(STEP, down()); assertEquals("новое нажатие", TURN, down(playing = false)); assertTrue(up(playing = false))
    }

    @Test fun steps() {
        assertEquals(listOf(null, HeadsetAct.FORWARD, HeadsetAct.PARA_FORWARD), VolumeAloud.entries.map { it.act })
        assertEquals("верхняя - назад", listOf(HeadsetAct.BACK, HeadsetAct.PARA_BACK), VolumeAloud.entries.mapNotNull { it.act?.backward })
    }
}
