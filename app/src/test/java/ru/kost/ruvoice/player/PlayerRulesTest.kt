package ru.kost.ruvoice.player

import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.player.PlayerRules.Focus

class PlayerRulesTest {
    private val min = 60_000L

    @Test fun rewindByPauseLength() {
        assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3), listOf(0, min - 1, min, 10 * min - 1, 10 * min, 60 * min - 1, 60 * min, 9000 * min).map(PlayerRules::rewind))
        assertEquals("часы перевели назад", 0, PlayerRules.rewind(-5 * min))
    }

    /** Play, который машина шлет сама, едва подключившись, после долгой паузы не от человека. */
    @Test fun mediaButtonIgnoredRightAfterConnect() {
        assertFalse(PlayerRules.buttonMayStart(30 * min + 1, 0))
        assertFalse(PlayerRules.buttonMayStart(8 * 60 * min, 10_000))
        assertTrue("подключено давно", PlayerRules.buttonMayStart(8 * 60 * min, 10_001))
        assertTrue("пауза короткая", PlayerRules.buttonMayStart(30 * min, 0))
        assertTrue("сервис только поднялся", PlayerRules.buttonMayStart(8 * 60 * min, null))
    }

    private fun focus(change: Int, playing: Boolean = false, firing: Boolean = false, paused: Boolean = false) =
        PlayerRules.onFocus(change, playing, firing, paused)

    @Test fun focusWhilePlaying() {
        assertEquals(Focus.DUCK, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true))
        assertEquals(Focus.PAUSE, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true))
        assertEquals(Focus.STOP, focus(AudioManager.AUDIOFOCUS_LOSS, playing = true))
        assertEquals("конец приглушения", Focus.UNDUCK, focus(AudioManager.AUDIOFOCUS_GAIN, playing = true))
    }

    @Test fun focusReturns() {
        assertEquals("пауза была от звонка", Focus.RESUME, focus(AudioManager.AUDIOFOCUS_GAIN, paused = true))
        assertEquals("паузу поставил человек или таймер", Focus.UNDUCK, focus(AudioManager.AUDIOFOCUS_GAIN))
        assertEquals("другой плеер занял насовсем", Focus.STOP, focus(AudioManager.AUDIOFOCUS_LOSS, paused = true))
    }

    /** Таймер уже сработал и дочитывается предложение: любая потеря фокуса - остановка таймера, возврат не продолжает. */
    @Test fun focusLossAfterTimerIsTimerStop() {
        assertEquals(Focus.TIMER_STOP, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true, firing = true))
        assertEquals(Focus.TIMER_STOP, focus(AudioManager.AUDIOFOCUS_LOSS, playing = true, firing = true))
        assertEquals(Focus.DUCK, focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true, firing = true))
    }

    @Test fun fadeInLastMinute() {
        assertEquals(1f, PlayerRules.fade(min), 1e-4f)
        assertEquals(0.55f, PlayerRules.fade(min / 2), 1e-4f)
        assertEquals(0.1f, PlayerRules.fade(0), 1e-4f)
        assertEquals(1f, PlayerRules.fade(5 * min), 1e-4f)
    }

    @Test fun pausedForUnknownIsZero() {
        assertEquals(0, PlayerRules.pausedFor(0, 5_000_000))
        assertEquals(5 * min, PlayerRules.pausedFor(min, 6 * min))
        assertEquals(0, PlayerRules.pausedFor(6 * min, min))
    }

    /** Место, метки, проспанное и правки принадлежат содержимому, а не uri. */
    @Test fun entryOnOpen() {
        val old = BookEntry("u", "Т", "А", 500, 10, listOf(AwakeMark(1, 2)), 1..9, true, listOf(ParaEdit(0, 0, 1, "х")), 7, "h1")
        assertEquals("тот же файл скачан еще раз", old.copy(openedAt = 20), PlayerRules.entry(old, "u", "Т", "А", 20, "h1"))
        assertEquals("другое содержимое, даже с тем же названием", BookEntry("u", "Т", "А", 0, 20, emptyList(), null, false, emptyList(), 0, "h2"),
            PlayerRules.entry(old, "u", "Т", "А", 20, "h2"))
        assertEquals(0, PlayerRules.entry(null, "u", "Т", "А", 20, "h1").position)
    }

    /** Минуту после остановки по таймеру встряхивание продолжает чтение. */
    @Test fun shakeResumesForAMinuteAfterTimerStop() {
        assertTrue(PlayerRules.shakeResumes(1_000, 1_000))
        assertTrue("0:59", PlayerRules.shakeResumes(1_000, 60_000))
        assertFalse("1:01", PlayerRules.shakeResumes(1_000, 62_000))
        assertFalse("пауза рукой, фокус, наушники, конец книги", PlayerRules.shakeResumes(null, 1_000))
    }

    @Test fun lastImageBeforePosition() {
        val at = intArrayOf(100, 500, 900)
        assertEquals(listOf(null, 100, 100, 500, 900), listOf(99, 100, 499, 500, 5000).map { PlayerRules.lastImage(at, it) })
        assertNull(PlayerRules.lastImage(intArrayOf(), 5))
    }
}
