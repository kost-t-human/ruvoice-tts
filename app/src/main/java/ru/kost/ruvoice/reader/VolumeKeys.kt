package ru.kost.ruvoice.reader

import android.view.KeyEvent
import ru.kost.ruvoice.player.HeadsetAct

/** Что делают кнопки громкости, пока книга читает вслух; [act] - шаг нижней кнопки, у верхней - обратный. */
enum class VolumeAloud(val act: HeadsetAct?) { VOLUME(null), SENTENCE(HeadsetAct.FORWARD), PARAGRAPH(HeadsetAct.PARA_FORWARD) }

/** Кнопки громкости на экране книги: нажатие - громкость, лист или шаг чтения. Удержание листает дальше, а шаг делает один. */
class VolumeKeys {
    enum class Does { VOLUME, TURN, STEP, NOTHING }

    /** Клавиша, нажатие которой ушло на шаг: до отпускания она наша, даже если книга тем временем замолчала. */
    private var held = 0

    /** [turns] - листает молчащую книгу, [steps] - водит читающую. */
    fun down(key: Int, repeat: Int, playing: Boolean, turns: Boolean, steps: Boolean): Does {
        if (repeat > 0 && key == held) return Does.NOTHING
        held = 0
        val does = does(key, playing, turns, steps)
        if (does != Does.STEP) return does
        held = key
        return if (repeat > 0) Does.NOTHING else does   // держали еще до чтения: листали или меняли громкость
    }

    /** true - отпускание системе не отдавать. */
    fun up(key: Int, playing: Boolean, turns: Boolean, steps: Boolean): Boolean =
        if (key == held) { held = 0; true } else does(key, playing, turns, steps) != Does.VOLUME

    private fun does(key: Int, playing: Boolean, turns: Boolean, steps: Boolean) = when {
        key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN -> Does.VOLUME
        playing -> if (steps) Does.STEP else Does.VOLUME
        else -> if (turns) Does.TURN else Does.VOLUME
    }
}
