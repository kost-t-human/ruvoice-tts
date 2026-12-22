package ru.kost.ruvoice.reader

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.android.material.button.MaterialButton
import com.google.common.util.concurrent.ListenableFuture
import ru.kost.ruvoice.R
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.PlayerService

/** Связь экрана с плеером: команда ждет подключения, на [release] еще не выполненные пропадают. Главный поток. */
class PlayerLink(private val ctx: Context) {
    private var future: ListenableFuture<MediaController>? = null
    /** Подключенный контроллер. */
    var controller: MediaController? = null; private set

    /** Подключиться (сервис поднимется, если его нет) и выполнить [f]. */
    fun run(f: (MediaController) -> Unit) {
        controller?.let { f(it); return }
        val fut = future ?: MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlayerService::class.java))).buildAsync().also { future = it }
        fut.addListener({ if (future === fut) runCatching { fut.get() }.getOrNull()?.let { controller = it; f(it) } }, ContextCompat.getMainExecutor(ctx))
    }

    fun release() { future?.let { MediaController.releaseFuture(it) }; future = null; controller = null }
}

/** Строка "Сейчас читается" (res/layout/now_reading) на списке книг и главном экране RuVoice. Появляется, пока идет
 * чтение; после паузы остается до ухода с экрана, чтобы кнопка не пропала из-под пальца и фокуса чтеца. */
class NowReading(private val strip: View) {
    private val link = PlayerLink(strip.context)
    private val label: TextView = strip.findViewById(R.id.nowTitle)
    private val button: MaterialButton = strip.findViewById(R.id.nowToggle)
    private var unwatch: (() -> Unit)? = null
    private var shown: Pair<Boolean, String?>? = null

    init {
        label.setOnClickListener { strip.context.startActivity(Intent(strip.context, ReaderActivity::class.java)) }
        label.clickLabel(strip.context.getString(R.string.now_open))
        button.setOnClickListener { val stop = shown?.first == true; link.run { if (stop) it.pause() else it.play() } }
    }

    fun start() { strip.visibility = View.GONE; shown = null; unwatch = PlayerService.watch(::onState) }
    fun stop() { unwatch?.invoke(); unwatch = null; link.release() }

    private fun onState(s: LiveState) {
        val title = PlayerService.doc?.title?.ifBlank { null }
        if (s.uri == null) { strip.visibility = View.GONE; shown = null; return }
        if (!s.playing && shown == null || shown == s.playing to title) return
        shown = s.playing to title
        val ctx = strip.context
        label.text = ctx.getString(if (s.playing) R.string.now_reading else R.string.now_paused, title ?: ctx.getString(R.string.player_no_title))
        button.setIconResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
        button.contentDescription = ctx.getString(if (s.playing) R.string.player_pause else R.string.player_play)
        strip.visibility = View.VISIBLE
    }
}
