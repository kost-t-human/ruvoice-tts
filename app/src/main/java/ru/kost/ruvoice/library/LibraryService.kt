package ru.kost.ruvoice.library

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.reader.BooksActivity

/** Держит процесс, процессор и уведомление, пока [Library] обходит большую библиотеку; устроена, как AccentService. Без нее
 * работа тоже идет, но свернутое приложение система останавливает. */
class LibraryService : Service(), Library.Watcher {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:library").apply { setReferenceCounted(false) } }
    private var unwatch: (() -> Unit)? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) Library.stop()
        if (!Library.busy) { finish(); return START_NOT_STICKY }
        if (unwatch != null) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT >= 26) notes.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.library_tab), NotificationManager.IMPORTANCE_LOW))
        try { ServiceCompat.startForeground(this, ID, note(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0) }
        catch (e: RuntimeException) {   // шесть часов за сутки вышли (Android 15) или мы уже в фоне
            SileroTtsService.note("библиотека: startForeground не дали: ${e.javaClass.simpleName}")
            finish(); return START_NOT_STICKY
        }
        wake.acquire(WAKE_MS)
        unwatch = Library.watch(this)
        return START_NOT_STICKY
    }

    override fun onIndex() {}
    override fun onScanned(news: Boolean) {}
    override fun onProgress() { if (Library.busy) notes.notify(ID, note()) else finish() }

    private fun finish() { release(); stopSelf() }
    private fun release() {
        unwatch?.invoke(); unwatch = null
        if (wake.isHeld) wake.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onTimeout(startId: Int, fgsType: Int) = finish()
    override fun onDestroy() { release(); super.onDestroy() }

    private fun note() = Library.progress.let { p -> val text = p?.text(this) ?: getString(R.string.library_scanning)
        NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.library_tab))
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setOngoing(true).setSilent(true)
            .setProgress(p?.all ?: 0, if (p != null && p.all > 0) p.found else 0, p == null || p.all == 0)
            .setContentIntent(PendingIntent.getActivity(this, ID, Intent(this, BooksActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(R.drawable.ic_close, getString(R.string.accent_many_pause), PendingIntent.getService(this, 0, Intent(this, LibraryService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)).build()
    }

    companion object {
        private const val CANCEL = "cancel"
        private const val CHANNEL = "library"
        private const val ID = 8
        /** Страховка: дольше процессор не держать. */
        private const val WAKE_MS = 2 * 60 * 60_000L
        /** Звать с открытого экрана. Короткой работе служба не нужна. */
        fun hold(ctx: Context) {
            if (Library.busyMs > 3000) try { ctx.startService(Intent(ctx, LibraryService::class.java)) } catch (e: IllegalStateException) { }   // экран уже закрыт
        }
    }
}
