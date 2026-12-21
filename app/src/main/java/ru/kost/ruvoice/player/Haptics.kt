package ru.kost.ruvoice.player

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

object Haptics {
    /** Короткая вибрация 40 мс (подтверждение сброса таймера сна). */
    @Suppress("DEPRECATION")
    fun tick(ctx: Context) {
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (!v.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        else v.vibrate(40)
    }
}
