package ru.kost.ruvoice.player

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
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.reader.ReaderActivity
import ru.kost.ruvoice.reader.RecordedActivity

/** Держит процесс, процессор и уведомление, пока идет запись [BookRecording.job]. */
class RecordService : Service() {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:record").apply { setReferenceCounted(false) } }
    private var job: BookRecorder? = null
    private var lastId = 0
    private val show = Observer<RecordState> { if (it is RecordState.Running) { notes.notify(ID, progress(it)); wake.acquire(WAKE_MS) } }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastId = startId
        if (intent?.action == CANCEL) { job?.cancel() ?: stopSelf(startId); return START_NOT_STICKY }
        val j = BookRecording.job
        if (j == null || j === job) return START_NOT_STICKY
        job = j
        if (Build.VERSION.SDK_INT >= 26) notes.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.record_channel), NotificationManager.IMPORTANCE_LOW))
        val s = BookRecording.state.value as RecordState.Running
        // не ServiceCompat: он про mediaProcessing не знает и бит вырезает (core 1.13)
        try { if (Build.VERSION.SDK_INT >= 29) startForeground(ID, progress(s), type(Build.VERSION.SDK_INT)) else startForeground(ID, progress(s)) }
        catch (e: RuntimeException) {   // шесть часов за сутки уже вышли (Android 15) или мы уже в фоне
            SileroTtsService.note("запись: startForeground не дали: ${e.javaClass.simpleName}")
            j.expire(RecordError.OTHER)
        }
        notes.cancel(END_ID)
        wake.acquire(WAKE_MS)
        BookRecording.state.observeForever(show)
        BookRecording.run { finish(j, it) }
        return START_NOT_STICKY
    }

    private fun finish(j: BookRecorder, end: RecordState) {
        if (end !is RecordState.Idle) notes.notify(END_ID, note(j, end).setAutoCancel(true).apply { if (end is RecordState.Done) {
            for (share in listOf(false, true))
                addAction(R.drawable.ic_notification, getString(RecordedActivity.label(share)), PendingIntent.getActivity(this@RecordService, 0, RecordedActivity.intent(this@RecordService, share), PendingIntent.FLAG_IMMUTABLE))
            if (end.skipped > 0) PendingIntent.getActivity(this@RecordService, 0, ReaderActivity.missed(this@RecordService), PendingIntent.FLAG_IMMUTABLE).let { setContentIntent(it); addAction(R.drawable.ic_notification, getString(R.string.rec_missed_show), it) }
        } }.build())
        if (job === j) { release(); stopSelf(lastId) }
    }

    /** Все, что держали; можно не раз. */
    private fun release() {
        job = null
        BookRecording.state.removeObserver(show)
        if (wake.isHeld) wake.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notes.cancel(ID)   // передний план не дали: уведомление о ходе само не уйдет
    }

    /** Android 15: службе дают шесть часов в сутки, и уйти надо за секунды. Конец объявит поток записи. */
    override fun onTimeout(startId: Int, fgsType: Int) { job?.expire(RecordError.TIME); release(); stopSelf() }

    override fun onDestroy() { job?.cancel(); release(); super.onDestroy() }

    private fun note(j: BookRecorder?, s: RecordState): NotificationCompat.Builder = message(this, s).let { text ->
        NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(j?.title.orEmpty().ifBlank { getString(R.string.record_channel) })
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, ReaderActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    }

    private fun progress(s: RecordState.Running): Notification = note(job, s).setProgress(100, s.percent, false)
        .setOngoing(true).setSilent(true)
        .addAction(R.drawable.ic_close, getString(R.string.rec_cancel),
            PendingIntent.getService(this, 0, Intent(this, RecordService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)).build()

    companion object {
        private const val CANCEL = "cancel"
        private const val CHANNEL = "record"
        private const val ID = 4
        private const val END_ID = 5
        /** Страховка: дольше система службу не держит, а до Android 15 запись долгой книги идет и дольше. */
        private const val WAKE_MS = 24 * 60 * 60_000L

        /** Запись - обработка звука, а не обмен данными: свой тип для нее есть с Android 15. */
        internal fun type(sdk: Int) = if (sdk >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        /** Уведомление об итоге больше не про что. */
        fun forget(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(END_ID)

        /** Текст уведомления и плашки об итоге, теми же словами, что в окне записи; "" - записи нет. */
        fun message(ctx: Context, s: RecordState): String = when (s) {
            is RecordState.Idle -> ""
            is RecordState.Running -> if (s.waiting) ctx.getString(R.string.rec_waiting)
                else listOf(ctx.getString(R.string.rec_percent, s.percent), s.chapter).filter { it.isNotEmpty() }.joinToString("\n")
            is RecordState.Done -> listOfNotNull(if (s.request.split == RecordSplit.ONE) ctx.getString(R.string.rec_done) else ctx.resources.getQuantityString(R.plurals.rec_done_files, s.files, s.files),
                if (s.skipped > 0) ctx.getString(R.string.rec_skipped, s.skipped) else null).joinToString("\n")
            is RecordState.Stopped, is RecordState.Failed -> ctx.getString(R.string.rec_failed) + "\n" + unfinished(ctx, s)
        }

        /** Почему запись не закончена и что от нее осталось. */
        fun unfinished(ctx: Context, s: RecordState): String {
            val stopped = s as? RecordState.Stopped; val failed = s as? RecordState.Failed; val files = stopped?.files ?: failed?.files ?: 0
            val why = (stopped?.reason ?: failed?.reason)?.let { ctx.getString(when (it) {
                RecordError.NO_SPACE -> R.string.rec_no_space
                RecordError.NO_VOICE -> R.string.rec_no_voice
                RecordError.NO_ACCESS -> R.string.rec_no_access
                RecordError.BUSY -> R.string.rec_busy
                RecordError.CHANGED -> R.string.rec_changed
                RecordError.TIME -> R.string.rec_time
                RecordError.OTHER -> R.string.rec_other
            }) }
            val done = stopped?.let { if (it.chapter.isEmpty()) ctx.getString(R.string.rec_percent, it.percent) else ctx.getString(R.string.rec_until, it.percent, it.chapter) }
            return listOfNotNull(why, done, if (files > 0) ctx.getString(R.string.rec_ready, files) else null).joinToString("\n")
        }
    }
}
