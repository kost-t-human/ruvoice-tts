package ru.kost.ruvoice

import android.content.Context
import ru.kost.ruvoice.audio.Wav
import java.util.Locale

/** Какой знак ударения понимает чужой движок: он читает слово с двумя ударениями, и звук сравнивается. */
object StressProbe {
    /** [plus], [acute] - знак меняет ударение и не читается вслух. [sure] false: движок каждый раз говорит чуть иначе, по звуку видно
     * только, что знак не читается вслух. */
    data class Result(val plus: Boolean, val acute: Boolean, val plusAloud: Boolean, val acuteAloud: Boolean, val sure: Boolean) {
        /** Что поставить: знак ударения движки понимают чаще плюса. */
        val best get() = if (acute) Prefs.FG_ACUTE else if (plus) Prefs.FG_PLUS else Prefs.FG_OFF
    }

    /** [plain] - слово без знака, дважды; [plus] и [acute] - со знаком на первом и на втором слоге. */
    fun judge(plain: Pair<ShortArray, ShortArray>, plus: Pair<ShortArray, ShortArray>, acute: Pair<ShortArray, ShortArray>): Result {
        val sure = plain.first.contentEquals(plain.second)
        val usual = maxOf(voiced(plain.first), voiced(plain.second)).coerceAtLeast(1)
        // "за плюс мок" вдвое длиннее, а место ударения и разброс Vosk меняют длину меньше чем на пятую часть
        fun aloud(p: Pair<ShortArray, ShortArray>) = minOf(voiced(p.first), voiced(p.second)) > usual * 1.3
        fun works(p: Pair<ShortArray, ShortArray>) = !aloud(p) && (!sure || !p.first.contentEquals(p.second))
        return Result(works(plus), works(acute), aloud(plus), aloud(acute), sure)
    }

    /** Длина без тишины по краям. */
    private fun voiced(a: ShortArray): Int { val i = a.indexOfFirst { it > QUIET || it < -QUIET }; return if (i < 0) 0 else a.indexOfLast { it > QUIET || it < -QUIET } - i + 1 }
    private const val QUIET = 300

    /** "мука" - слово с двумя ударениями и по-русски, и по-белорусски, и по-украински. */
    private fun phrases(lang: String): List<String> {
        val s = when (lang) { "be" -> "Гэта"; "uk" -> "Це"; else -> "Это" }
        return listOf("мука", "мука", "м+ука", "мук+а", "му\u0301ка", "мука\u0301").map { "$s $it." }
    }

    /** null - движок не ответил. Не с главного потока: движок отвечает секунды. */
    fun run(ctx: Context, pkg: String, voice: String, locale: Locale, stopped: () -> Boolean = { false }): Result? {
        val p = EnglishProxy.create(ctx, locale)
        try {
            val a = phrases(locale.language).map { p.synth(it, pkg, voice, 1f, 1f, EnglishProxy.BOOKS, null, stopped)?.pcm?.takeIf { x -> voiced(x) > 0 } ?: return null }
            return judge(a[0] to a[1], a[2] to a[3], a[4] to a[5])
        } finally { p.release() }
    }
}
