package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.Trouble
import kotlin.concurrent.thread

/** Ярлык "Слушать в фоне": последняя книга читается дальше, а экрана не видно. Окно, хоть и
 * прозрачное, нужно: из фона система начать звук не дает. Пошло чтение или экрана коснулись - уходит. Не пошло -
 * открывает экран книги, он скажет, почему тихо. */
class ListenActivity : AppCompatActivity() {
    private var unwatch: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (saved != null) { finish(); return }
        val app = applicationContext
        // чтец называет ярлык: первая фраза не должна лечь на его голос
        val calm = if (getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) 700L else 0
        thread(name = "listen") {
            val last = PlayerService.store(app).last()
            main.postDelayed({ if (!isFinishing && !isDestroyed) { if (last == null) { BooksActivity.open(this); finish() } else play(Uri.parse(last.uri)) } }, calm)
        }
    }

    private fun play(uri: Uri) {
        if (PlayerService.reading) { finish(); return }
        if (!PlayerService.opened) Toast.makeText(this, R.string.player_opening, Toast.LENGTH_SHORT).show()   // большая книга открывается секунды
        var old = true   // первый ответ - то, что было до нажатия
        unwatch = PlayerService.watch { s -> if (old) old = false else onState(s, uri) }
        PlayerService.listen(this, uri)
        main.postDelayed(::show, WAIT_MS)
    }

    private fun onState(s: LiveState, uri: Uri) {
        if (s.playing && s.uri != null) finish()
        else if (s.trouble != null && s.trouble != Trouble.OTHER_VOICE || PlayerService.failure(uri) != null) show()
    }

    private fun show() { if (!isFinishing) { startActivity(Intent(this, ReaderActivity::class.java)); finish() } }

    override fun onTouchEvent(e: MotionEvent): Boolean { finish(); return true }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) finish() }
    override fun onDestroy() { super.onDestroy(); main.removeCallbacksAndMessages(null); unwatch?.invoke() }

    private companion object { const val WAIT_MS = 15_000L }
}
