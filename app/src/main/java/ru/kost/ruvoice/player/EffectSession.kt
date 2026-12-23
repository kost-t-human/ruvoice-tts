package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import ru.kost.ruvoice.SileroTtsService

/** Звук книги, объявленный эквалайзерам: открыт, пока книга читается, закрыт на паузе и в конце. Повтор не шлется: система
 * второе открытие и лишнее закрытие отвергает. [send] - сказать системе, true - открыт; ее отказ ([failed]) книгу не трогает. */
class EffectSession(private val failed: (RuntimeException) -> Unit, private val send: (Boolean) -> Unit) {
    private var open = false

    fun set(on: Boolean) {
        if (on == open) return
        open = on
        try { send(on) } catch (e: RuntimeException) { failed(e) }
    }

    companion object {
        private var made = 0

        /** Номер сеанса, один на процесс: трек на каждом переходе новый, а эквалайзер держится за номер. 0 - система не дала, трек возьмет свой. */
        @Synchronized fun id(ctx: Context): Int {
            if (made <= 0) made = ctx.getSystemService(AudioManager::class.java).generateAudioSessionId().coerceAtLeast(0)
            return made
        }

        /** Без адресата: по нему AudioService пропустил бы сообщение, а так сам передает его эквалайзеру телефона. */
        fun of(ctx: Context) = EffectSession({ SileroTtsService.note("плеер: эквалайзер: ${it.javaClass.simpleName}") }) { on ->
            val id = id(ctx)
            if (id > 0) ctx.sendBroadcast(about(ctx, if (on) AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION else AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, id))
        }

        /** Окно эквалайзера телефона; открывать через startActivityForResult, по нему эквалайзер узнает, чей это звук. */
        fun panel(ctx: Context): Intent = about(ctx, AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL, id(ctx))

        /** Есть ли чем открыть [panel]. */
        fun has(ctx: Context): Boolean = ctx.packageManager.queryIntentActivities(Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL), 0).any { it.activityInfo.exported }

        private fun about(ctx: Context, action: String, id: Int) = Intent(action).putExtra(AudioEffect.EXTRA_AUDIO_SESSION, id)
            .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, ctx.packageName).putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
    }
}
