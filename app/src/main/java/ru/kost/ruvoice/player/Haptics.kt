package ru.kost.ruvoice.player

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object Haptics {
    /** Короткая вибрация 40 мс (подтверждение сброса таймера сна). Атрибуты как у отклика на действие
     * пользователя: API 33+ USAGE_ACCESSIBILITY (не TOUCH: его выключает системный "Вибрация при касании", который часто выключают с TalkBack), ниже USAGE_ASSISTANCE_ACCESSIBILITY (обе категории система не
     * глушит режимом "не беспокоить", а без атрибутов вибрация идет как USAGE_UNKNOWN и может быть заглушена). [twice] - две
     * подряд: не вышло. */
    @Suppress("DEPRECATION")
    fun tick(ctx: Context, twice: Boolean = false) {
        val v = if (Build.VERSION.SDK_INT >= 31)
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (v == null || !v.hasVibrator()) return
        val aa = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        val two = longArrayOf(0, 40, 120, 40)
        if (Build.VERSION.SDK_INT < 26) { if (twice) v.vibrate(two, -1, aa) else v.vibrate(40, aa); return }
        val e = if (twice) VibrationEffect.createWaveform(two, -1) else VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)
        if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY)) else v.vibrate(e, aa)
    }
}
