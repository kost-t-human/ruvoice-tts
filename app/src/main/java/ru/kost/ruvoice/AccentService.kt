package ru.kost.ruvoice

import android.app.Notification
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
import androidx.lifecycle.Observer

/** Держит процесс, процессор и уведомление, пока идет [AccentBatch.job]; устроена, как player/RecordService. */
class AccentService : Service() {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:accent").apply { setReferenceCounted(false) } }
    private var job: AccentRun? = null
    private var lastId = 0
    private var gone = false
    private val show = Observer<AccentBatch.State?> { if (it?.running == true) notes.notify(ID, progress(it)) }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastId = startId
        if (intent?.action == CANCEL) { AccentBatch.cancel(); if (job == null) stopSelf(startId); return START_NOT_STICKY }
        val j = AccentBatch.job
        if (j != null) begin(j, intent != null)
        // без intent службу подняла система: процесс умер посреди очереди
        else if (intent == null) AccentBatch.revive(this) {
            if (it != null && it.halt == null && !gone) begin(it, false)
            else {   // остановили раньше, чем начали: закончить проход все равно надо, иначе очередь осталась бы занятой им
                if (it != null) { it.stop(AccentQueue.Stop.OTHER); AccentBatch.run(applicationContext) {} }
                if (job == null) stopSelf(startId)
            }
        } else { stopSelf(startId); return START_NOT_STICKY }
        return START_STICKY
    }

    private fun begin(j: AccentRun, asked: Boolean) {
        if (j === job) return
        job = j
        if (Build.VERSION.SDK_INT >= 26) notes.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.accent_many_title), NotificationManager.IMPORTANCE_LOW))
        val s = AccentBatch.State(j.q, true)
        // текст, а не звук: и на Android 15 это dataSync ("local file processing"), у записи книг свой счет часов
        try { if (Build.VERSION.SDK_INT >= 29) startForeground(ID, progress(s), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, progress(s)) }
        catch (e: RuntimeException) {   // шесть часов за сутки уже вышли (Android 15) или мы уже в фоне
            SileroTtsService.note("разметка книг: startForeground не дали: ${e.javaClass.simpleName}")
            j.stop(if (Build.VERSION.SDK_INT >= 35 && asked) AccentQueue.Stop.TIME else AccentQueue.Stop.OTHER)
        }
        notes.cancel(END_ID)
        wake.acquire(WAKE_MS)
        AccentBatch.state.observeForever(show)
        AccentBatch.run(applicationContext) { finish(j, it) }
    }

    private fun finish(j: AccentRun, end: AccentQueue) {
        if (end.stop != AccentQueue.Stop.PAUSED) notes.notify(END_ID, note(AccentBatch.State(end, false)).setAutoCancel(true).build())
        if (job === j) { release(); stopSelf(lastId) }
    }

    /** Все, что держали; можно не раз. */
    private fun release() {
        job = null
        AccentBatch.state.removeObserver(show)
        if (wake.isHeld) wake.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notes.cancel(ID)
    }

    /** Android 15: службе дают шесть часов в сутки, и уйти надо за секунды. Очередь остановится сама после этого абзаца. */
    override fun onTimeout(startId: Int, fgsType: Int) { job?.stop(AccentQueue.Stop.TIME); release(); stopSelf() }

    override fun onDestroy() { gone = true; job?.stop(AccentQueue.Stop.OTHER); release(); super.onDestroy() }

    private fun note(s: AccentBatch.State): NotificationCompat.Builder = AccentBatch.text(resources, s).let { text ->
        NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.accent_many_title))
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            // свой номер: плитка профилей открывает тот же экран на другой вкладке, а дополнения намерения система не различает
            .setContentIntent(PendingIntent.getActivity(this, ID, SettingsActivity.audit(this), PendingIntent.FLAG_IMMUTABLE))
    }
    private fun progress(s: AccentBatch.State): Notification = note(s).setProgress(100, s.percent, false).setOngoing(true).setSilent(true)
        .addAction(R.drawable.ic_close, getString(R.string.accent_many_pause), PendingIntent.getService(this, 0, Intent(this, AccentService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)).build()

    companion object {
        private const val CANCEL = "cancel"
        private const val CHANNEL = "accent"
        private const val ID = 6
        private const val END_ID = 7
        /** Страховка: дольше система службу не держит. */
        private const val WAKE_MS = 24 * 60 * 60_000L
        /** Уведомление об итоге больше не про что. */
        fun forget(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(END_ID)
    }
}
