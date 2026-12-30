package ru.kost.ruvoice.reader

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService

/** Касание уведомления плеера: что открыть, решает [PlayerPrefs.noteOpens]. Сюда же ведет getLaunchIntentForPackage (категория INFO в манифесте):
 * часть прошивок открывает из своего "островка" не то, что просит уведомление, а программу вообще, и попадала в настройки движка. */
class OpenActivity : AppCompatActivity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        // программу открывают мимо уведомления и когда книги нет: тогда, как по значку, движок
        if (saved == null) startActivity(where(this, intent.action == NOTE || PlayerService.doc != null))
        finish()
    }

    companion object {
        private const val NOTE = "ru.kost.ruvoice.NOTE"
        fun note(ctx: Context): Intent = Intent(NOTE).setClass(ctx, OpenActivity::class.java)

        internal fun where(ctx: Context, book: Boolean): Intent {
            fun icon(name: String) = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(ctx, name)
            return when (if (book) PlayerPrefs(ctx).noteOpens else 2) {
                0 -> Intent(ctx, ReaderActivity::class.java)
                1 -> icon("ru.kost.ruvoice.Books")
                else -> icon(SettingsActivity::class.java.name)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
