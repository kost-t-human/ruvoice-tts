package ru.kost.ruvoice.library

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.reader.BooksActivity

/** Держит процесс, процессор и уведомление, пока идет [Unpack]; устроена, как [LibraryService]. */
class UnpackService : Service() {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:unpack").apply { setReferenceCounted(false) } }
    private var shownAt = 0L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) Unpack.stop()
        val s = Unpack.state
        if (Unpack.watch != null) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT >= 26) notes.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.archive_title), NotificationManager.IMPORTANCE_LOW))
        if (s == null || !Unpack.busy) {   // маленький архив распаковался раньше, чем служба поднялась
            if (s != null && intent?.action == null) show(s) else stopSelf()
            return START_NOT_STICKY
        }
        notes.cancel(END_ID)
        try { ServiceCompat.startForeground(this, ID, note(s), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0) }
        catch (e: RuntimeException) { SileroTtsService.note("распаковка: startForeground не дали: ${e.javaClass.simpleName}") }   // работа идет и так, пока процесс жив
        wake.acquire(WAKE_MS)
        Unpack.watch = ::show
        return START_NOT_STICKY
    }

    private fun show(s: Unpack.State) {
        if (s.end != null) {
            release(); notes.notify(END_ID, note(s))
            if (!notes.enabled()) Toast.makeText(this, s.text(this), Toast.LENGTH_LONG).show()
            stopSelf()
        } else SystemClock.elapsedRealtime().let { if (it - shownAt > 500) { shownAt = it; notes.notify(ID, note(s)) } }   // чаще система уведомления роняет
    }
    private fun NotificationManager.enabled() = Build.VERSION.SDK_INT < 24 || areNotificationsEnabled()

    private fun release() {
        Unpack.watch = null
        if (wake.isHeld) wake.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /** Android 15: шесть часов за сутки вышли. */
    override fun onTimeout(startId: Int, fgsType: Int) { Unpack.stop(); release(); stopSelf() }
    override fun onDestroy() { release(); super.onDestroy() }

    private fun note(s: Unpack.State) = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.archive_title))
        .setContentText(s.text(this)).setStyle(NotificationCompat.BigTextStyle().bigText(s.text(this))).setSilent(true)
        .setContentIntent(PendingIntent.getActivity(this, ID, Intent(this, BooksActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).apply {
            if (s.end != null) setAutoCancel(true)
            else setOngoing(true).setProgress(s.all, s.done + s.was + s.failed, s.all == 0)
                .addAction(R.drawable.ic_close, getString(R.string.cancel), PendingIntent.getService(this@UnpackService, 0, Intent(this@UnpackService, UnpackService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE))
        }.build()

    companion object {
        private const val CANCEL = "cancel"
        private const val CHANNEL = "unpack"
        private const val ID = 11
        private const val END_ID = 12
        /** Страховка: дольше процессор не держать. */
        private const val WAKE_MS = 2 * 60 * 60_000L
    }
}
