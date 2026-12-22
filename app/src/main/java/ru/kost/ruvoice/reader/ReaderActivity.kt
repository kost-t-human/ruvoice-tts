package ru.kost.ruvoice.reader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import ru.kost.ruvoice.player.PlayerService

/** Экран книги: пока только открывает ее в плеере, без звука. */
class ReaderActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); if (savedInstanceState == null) take(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }
    private fun take(i: Intent) { i.data?.let { PlayerService.open(this, it, i.getIntExtra(FROM, -1).takeIf { o -> o >= 0 }, false) } }

    companion object {
        private const val FROM = "from"

        /** Открыть книгу [uri] на экране, без звука; [fromOffset] null - с сохраненного места. */
        fun open(ctx: Context, uri: Uri, fromOffset: Int? = null) =
            ctx.startActivity(Intent(ctx, ReaderActivity::class.java).setData(uri).putExtra(FROM, fromOffset ?: -1))
    }
}
