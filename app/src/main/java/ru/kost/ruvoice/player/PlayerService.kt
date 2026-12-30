package ru.kost.ruvoice.player

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.Tone
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookChoice
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookImages
import ru.kost.ruvoice.book.ImageRef
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.reader.BookRules
import ru.kost.ruvoice.reader.Help
import ru.kost.ruvoice.reader.OpenActivity
import ru.kost.ruvoice.reader.ReaderActivity
import ru.kost.ruvoice.reader.ReaderRules
import ru.kost.ruvoice.reader.ReaderSheets
import ru.kost.ruvoice.reader.SoundTrial
import ru.kost.ruvoice.reader.hours
import ru.kost.ruvoice.text.Signs
import ru.kost.ruvoice.uiLocale
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Что сейчас с книгой, для экрана книги. [uri] null - книга не открыта. [offset], [wordEnd] - звучащее слово
 * (равны - слова нет), [sentence] - его предложение. [playing] - чтение включено, звук может еще готовиться.
 * [timerLeftMs]: 0 - таймер выключен, -1 - до конца главы, -3 - до конца третьей, считая эту, [PlayerRules.TO_MARK] - до закладки. [slept]: проспанное до остановки таймером, пока его не
 * прочли снова. [image]: последняя иллюстрация до этого места. [back]: откуда прыгнули, команда BACK вернет.
 * [skipped]: что пропущено после ошибок синтеза с открытия книги. [trouble]: почему тихо, до первого звука. [voice]: чей голос
 * читает вместо выбранного для книги, если того больше нет, иначе null.
 * [killed]: процесс умер во время прошлого чтения; приходит подписчикам один раз. [charsPerMin]: скорость чтения,
 * время до места - [PlayerService.timeLeft]. [asleep]: таймер остановил чтение больше минуты назад, и play продолжит не отсюда,
 * а с начала [slept]. [touch]: последнее касание перед сном; место раньше начала [slept] - после него еще ворочались.
 * [timerAt]: где завели таймер, пока он идет или проспанное еще не прочли.
 * [next]: книга кончилась, и play начнет следующую в серии или файл пачки; какую - готовой строкой. */
data class LiveState(
    val uri: String?, val offset: Int, val wordEnd: Int, val sentence: IntRange?, val chapter: Int, val playing: Boolean, val tempo: Float,
    val timerLeftMs: Long = 0, val slept: IntRange? = null, val image: ImageRef? = null,
    val back: BackPoint? = null, val skipped: Skipped? = null, val trouble: Trouble? = null, val killed: Killed? = null, val charsPerMin: Int = 0,
    val asleep: Boolean = false, val voice: String? = null, val touch: Int? = null, val next: String? = null, val timerAt: Int? = null,
    /** Откуда вернулись по [back]: шаг вперед. */ val ahead: BackPoint? = null,
)
/** Начало предложения, с которого прыгнули; [playing] - шло ли чтение. */
data class BackPoint(val offset: Int, val playing: Boolean)
/** Пропущенные предложения (или абзацы): сколько и место первого. */
data class Skipped(val count: Int, val first: Int)
enum class Trouble {
    /** Другой звук (звонок, плеер) не дает начать. */ FOCUS,
    /** Из фона телефон начать не дал. */ SERVICE,
    /** Голоса книги нет или его модель не грузится. */ VOICE,
    /** Не удалось прочитать: синтез или вывод. */ FAILED,
    /** Телефон не успевает считать звук: убавить темп. */ SLOW,
    /** Не тишина: выбранного голоса книги больше нет (удалили пак), читает [LiveState.voice]. */ OTHER_VOICE,
}
/** [at]: когда в последний раз точно читали (обычные часы). [reason]: ApplicationExitInfo.getReason, на Android до 11 и
 * если система не помнит - 0; [why] - ее getDescription. */
data class Killed(val at: Long, val reason: Int, val why: String = "")
/** Зовется на главном потоке: сразу при подписке и на каждую смену. */
fun interface Watcher { fun onState(s: LiveState) }

/** Воспроизведение книги: медиасессия, фокус, уведомление, место в книге, таймер сна. Чтением занят [SpeechLoop], media3 видит
 * [BookPlayer]. MediaLibraryService ради карточки в шторке, когда плеера нет: каталог из одной книги media3 отдает сама.
 * Все поля - главный поток, файлы - [io]. */
@OptIn(UnstableApi::class)
class PlayerService : MediaLibraryService() {
    internal lateinit var prefs: PlayerPrefs; private set
    private val main = Handler(Looper.getMainLooper())
    private lateinit var player: BookPlayer
    @VisibleForTesting internal val noteForTest get() = session.sessionActivity!!
    private lateinit var session: MediaLibrarySession

    // --- книга ---
    private var book: LoadedBook? = null
    internal var loop: SpeechLoop? = null; private set
    private var loopRate = 0
    /** С какими паузами и высотой книгу считали в последний раз. */
    private var toned: Any? = null
    /** Какой звук между главами взял [loop]. */
    private var chimed = emptyList<String>()
    private var ears: Ears? = null
    /** Правки книги для SpeechLoop: он читает их на каждый абзац из своего потока. */
    @Volatile private var edits: List<ParaEdit> = emptyList()
    /** Книга открыта или открывается. */
    internal var bookUri: Uri? = null; private set
    @Volatile private var loadId = 0
    /** Книга открывается; закрыли - разбор прерывается. */
    private var loading: Future<*>? = null
    /** Открытую книгу открывают снова, ее файл сверяется; любая команда за это время отменяет запрос. */
    private var reopening: Request? = null
    /** Просили играть, пока книга открывается. */
    private var playWhenLoaded = false
    /** Название файла пачки, который открывается сам или не открылся. */
    private var queued: String? = null
    /** Темп, который выбрали, пока книга открывается: он ей и достанется, а не тот, что в ее записи. */
    private var askedTempo: Float? = null
    /** Свой темп открытой книги, 0 - нет: при общем читают не на нем, но он цел. */
    private var ownTempo = 0f
    /** Темп был общим. */
    private var shared = false
    internal var metadata: MediaMetadata = MediaMetadata.EMPTY; private set
    internal var error: PlaybackException? = null; private set

    // --- место ---
    private var position = 0
    private var wordEnd = 0
    private var sentence: IntRange? = null
    private var chapter = 0
    private var para = -1
    /** Место выбрал человек (переход на паузе): продолжать с него, без отмотки. */
    private var chosen = false
    /** Слово, с которого просили читать ровно ([SEEK_WORD]), -1 нет. */
    private var exactAt = -1
    private var pausedAt = 0L
    /** Когда место сменили чтением или переходом ([BookEntry.readAt]). */
    private var readAt = 0L
    /** Сколько книга звучала с прошлой записи, мс, и до какого времени это сочтено. */
    private var heard = 0L
    private var heardAt = 0L
    private fun beat() { if (sounding) clock().let { heard += it - heardAt; heardAt = it } }
    /** Не раньше прежнего: место могло прийти с телефона, чьи часы спешат, и здешнее чтение ему бы проиграло. */
    private fun readNow() { readAt = maxOf(wall(), readAt + 1) }
    /** Запись книги, какой ее открыли. */
    private lateinit var entry: BookEntry
    private var back: BackPoint? = null
    /** Место, с которого вернулись ([userBack]); следующий прыжок его стирает. */
    private var ahead: BackPoint? = null
    /** Последний прыжок по часам [clock]: следующий в пределах [JUMPS_MS] - та же серия. */
    private var jumpedAt: Long? = null
    /** То же для больших шагов ([leaping]). */
    private var leapedAt: Long? = null
    private var killed: Killed? = null
    private val speed by lazy { ReadSpeed(prefs.pace, prefs.charsPerMin) }
    private var bar = ShadeBar()

    // --- чтение ---
    private var skipped: Skipped? = null
    /** Пропущенные места по порядку: прочитанное снова второй раз не считается. */
    private val skips = LinkedHashSet<Int>()
    private var trouble: Trouble? = null
    /** Последние недоборы звука по часам [clock]. */
    private var underruns = emptyList<Long>()
    private var playing = false
    /** Открыт ровно пока [playing]: оба места, где тот меняется, говорят и ему. */
    private val effects by lazy { EffectSession.of(this) }
    /** Речь после play или перехода пошла. */
    private var sounding = false
    private var stopped = false
    private var ended = false
    /** Следующая книга серии или файл пачки: что открыть и как назвать ([say]). Предлагается, пока книга кончилась и место не сменили ([offered]). */
    private class Following(val open: Request, val say: String)
    private var following: Following? = null
    private val offered get() = following.takeIf { ended }
    internal var focusPaused = false; private set
    /** Стоит на картинке и ждет человека ([PlayerPrefs.imageStop]). */
    private var atImage = false
    /** Человек слушает, хоть звука сейчас и нет: таймер сна идет. */
    private val listening get() = playing || focusPaused || atImage
    private var duck = 1f
    private var screenOn = true
    /** После паузы сервис еще [PlayerPrefs.holdMinutes] на переднем плане: кнопка гарнитуры и шторка запускают чтение сразу, из фона
     * система не дала бы. */
    private var holdForeground = false

    // --- таймер сна ---
    private val timer: SleepTimer = SleepTimer(::clock, object : SleepTimer.Listener {
        override fun onWarning() {
            if (finishChapter()) return
            warned = true
            if (prefs.timerWarning == 1) loop?.warnTimer(true, timer.warnMs)
            fade.run(); updateMotion()
        }
        override fun onFire() = fire()
        override fun onReset() = clearWarning()
    }) { prefs.timerWarnSec * 1000L }
    /** На сколько заведен: минуты, главы со знаком минус (-1 - до конца этой), [PlayerRules.TO_MARK] или 0. */
    private var timerSet = 0
    /** Срок в минутах, вместо которого таймер теперь до конца главы ([PlayerPrefs.timerChapterMin]): касание заводит его снова. 0 - нет. */
    private var finishing = 0
    /** Места закладок книги: какими были при последней записи на диск. */
    private var noted: List<Int> = emptyList()
    /** Сколько глав осталось дочитать, с этой; считается от главы [timerChapter], где было [timerCount]. */
    private var chaptersLeft = 0
    private var timerChapter = 0
    private var timerCount = 0
    /** Начало главы или закладка, перед которой встать; -1 - в этом файле такой нет. */
    private var timerStop = -1
    /** Остаток на момент паузы: на паузе время не идет. */
    private var timerLeft = 0L
    /** Вот-вот остановка: предупреждение прозвучало или громкость затихает. */
    private var warned = false
    private var faded = 1f
    /** Время вышло, дочитывается предложение. */
    private var firing = false
    private var marks: List<AwakeMark> = emptyList()
    private var slept: IntRange? = null
    private var timerAt: Place? = null
    private var stoppedByTimer = false
    private var motion: MotionListener? = null
    private var stir: MotionListener? = null
    private var faceDown: FaceDownListener? = null
    /** Когда чтение встало по таймеру: [PlayerPrefs.shakeSec] после этого встряхивание его продолжает. */
    private var shakeFrom: Long? = null
    /** На сколько был заведен таймер, который остановил чтение: вернуть его, когда читают дальше. Человек снял таймер - 0. */
    private var timerBack = 0
    /** Таймер "до конца главы" уже вставал на последней фразе файла: теперь она ведет к следующему файлу пачки. */
    private var passEnd = false
    private val shakeLock by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:shake").apply { setReferenceCounted(false) } }
    /** Пока книга открывается, чтобы играть: процессор передний план не держит. */
    @VisibleForTesting internal val loadLock by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ruvoice:load").apply { setReferenceCounted(false) } }
    /** Когда подключили аудиоустройство, null - при нас не подключали. */
    private var connectedAt: Long? = null
    /** Последнее нажатие play на гарнитуре, см. [PlayerPrefs.secondPress]. */
    private var pressedAt: Long? = null

    // --- картинки ---
    private var imageStarts = IntArray(0)
    private var image: ImageRef? = null
    private var art: ByteArray? = null
    /** Что показано или готовится: ключ картинки книги, "" обложка, null ничего. */
    private var artKey: String? = null

    internal val wantsPlay get() = playing || playWhenLoaded
    internal val playbackState: Int get() = when {
        error != null || stopped || bookUri == null -> Player.STATE_IDLE
        book == null -> Player.STATE_BUFFERING
        ended -> Player.STATE_ENDED
        playing && !sounding -> Player.STATE_BUFFERING
        else -> Player.STATE_READY
    }

    override fun onCreate() {
        super.onCreate()
        self = this
        prefs = PlayerPrefs(this)
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.player_channel), NotificationManager.IMPORTANCE_LOW))
        getSystemService(NotificationManager::class.java).cancel(SAID_ID)   // осталось от убитого процесса
        setMediaNotificationProvider(Notifications())
        // передний план после паузы держим и карточку убираем сами ([hold], [stop]): своих десяти минут и карточки остановленной книги не надо
        setForegroundServiceTimeoutMs(0); setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        player = BookPlayer(main.looper, this)
        val b = MediaLibrarySession.Builder(this, BookControls(player, prefs), Commands()).setBitmapLoader(CacheBitmapLoader(ArtLoader))
            .setPeriodicPositionUpdateEnabled(false)   // ход полосы система рисует сама, раз в три секунды напоминать незачем
        b.setSessionActivity(PendingIntent.getActivity(this, 0, OpenActivity.note(this), PendingIntent.FLAG_IMMUTABLE))
        session = b.build()
        showButtons()
        addSession(session)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        registerReceiver(system, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY); addAction(VOLUME_CHANGED) })
        audio.registerAudioDeviceCallback(devices, main)
        if (Build.VERSION.SDK_INT >= 26) audio.registerAudioPlaybackCallback(others as AudioManager.AudioPlaybackCallback, main)
        getSharedPreferences("ruvoice", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(engineRate)
        SileroTtsService.onOtherReads = { if (shakeFrom == null && watchers.isEmpty()) release.run() }
        io.execute { BookImageSource.cleanupStale(); BookFiles.cleanup(this) }
        thread(name = "record-clean") { BookRecording.recall(applicationContext) }   // не на io: сверка долгого файла задержала бы открытие книги
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // сервис поднят через startForegroundService и должен показать уведомление сразу, даже если играть нечего. Без action его
        // так поднимает сама media3: если прежний сервис в этот миг уже остановлен, запуск достается новому, и без уведомления система роняет процесс
        val bare = intent != null && intent.action == null
        if ((bare || intent?.action == Intent.ACTION_MEDIA_BUTTON && playKey(intent)) && !isPlaybackOngoing) showTemporary()
        val r = super.onStartCommand(intent, flags, startId)
        if (intent?.action == REPEAT) userRepeat(null)   // кнопка уведомления с текстом
        pending?.let { pending = null; openBook(it) }
        main.removeCallbacks(idleCheck); main.postDelayed(idleCheck, IDLE_CHECK_MS)
        return r
    }

    /** Подняли, а играть нечего (нет книг, фокус не дали, система перезапустила после смерти процесса). */
    private val idleCheck = Runnable {
        if (wantsPlay || holdForeground) return@Runnable
        onUpdateNotification(session, false)
        if (bookUri == null) stopSelf()
    }

    /** Без super: media3 1.9 гасит сервис и на паузе, а у нас он ждет кнопку наушников и конца звонка. */
    override fun onTaskRemoved(rootIntent: Intent?) { save(wait = true); if (!isPlaybackOngoing) stopSelf() }

    override fun onDestroy() {
        SileroTtsService.onOtherReads = null
        if (left && timerSet != 0) { leftTimer = Triple(bookUri, timerSet, timerLeft); leftAt = SystemClock.elapsedRealtime() }
        closeBook(wait = true)
        main.removeCallbacksAndMessages(null)
        unregisterReceiver(system); audio.unregisterAudioDeviceCallback(devices)
        if (Build.VERSION.SDK_INT >= 26) audio.unregisterAudioPlaybackCallback(others as AudioManager.AudioPlaybackCallback)
        getSharedPreferences("ruvoice", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(engineRate)
        session.release(); player.release()
        self = null
        getSystemService(NotificationManager::class.java).cancel(SAID_ID)
        push()   // с ним книга уже не открыта
        // выгрузка по простою бывает выключена, а чужой движок без книги держать незачем. Не в io: занятого движка ждали бы и место книги, и следующая книга
        val app = applicationContext; if (!BookRecording.running) Thread { if (!opened) EnglishProxy.releasePlayer(app) }.start()
        super.onDestroy()
    }

    // --- открытие книги ---

    /** [same]: содержимое файла уже сверено с открытой книгой. [pick]: какую книгу открыть из архива [uri]. [queued]: название
     * следующего файла пачки, который открывается сам. */
    private class Request(val uri: Uri, val from: Int?, val play: Boolean, val same: Boolean = false, val pick: String? = null, val queued: String? = null)

    /** Какую книгу открывают или открыли; его же смотрит io. */
    @Volatile private var wanted: Request? = null

    private fun openBook(r: Request) {
        val open = book
        if (open != null && r.uri == bookUri) {
            if (r.from == null && !r.same) { recheck(open, r); return }
            r.from?.let(::userSeek)
            if (r.play) userPlay() else changed()
            return
        }
        // уже открывается (экран погасили и включили): не начинать сначала
        if (open == null && error == null && r.uri == bookUri && r.from == null && r.pick == null) {
            if (r.play) playWhenLoaded = true
            stopped = false; changed(); return
        }
        dropTaps()
        closeBook()
        bookUri = r.uri; wanted = r; playWhenLoaded = r.play; queued = r.queued
        metadata = MediaMetadata.Builder().setTitle(r.queued ?: getString(R.string.player_opening)).setArtist(getString(R.string.app_name)).build()
        changed()
        val id = loadId; val app = applicationContext; val store = store(app)
        // отдельно от разбора: отмена прервала бы ожидание, а не чтение папки. Держим книгу только после него: ради места оттуда и ждали
        val turn = io.submit { PlacesFolder.pullFirst(app); heldUri = "${r.uri}"; if (id != loadId) heldUri = null }
        loading = loads.submit {
            val loaded = runCatching {
                turn.get()
                val b = BookFiles.load(app, r.uri, store.get(r.uri.toString())?.title, r.pick) { p ->
                    store.all().let { l -> PlayerRules.torn(l, p.content, p.doc.length, true, p.cut) || p.short && PlayerRules.shortCopy(l, p.uri, p.name, p.doc, p.content) }
                }
                try {
                    var o: PlayerRules.Opening? = null
                    // читать можно и без записи: место кончилось. Список есть, а не прочелся - нельзя: место в книге неизвестно
                    try { io.submit {
                        // отменили, пока разбиралась: книгу уже убрали из списка или открыли другую, последней должна остаться та
                        if (id != loadId) {
                            // копия присланной книги, которой нет в списке, так и осталась бы на диске. Ту же могли открыть снова: ее чтение
                            // начнется после нас, оно ждет очереди io
                            val next = wanted
                            if (b.uri != r.uri && !(next != null && (next.uri == b.uri || next.uri == r.uri && next.pick == r.pick)) && store.get(b.uri.toString()) == null) BookFiles.delete(app, b.uri)
                            throw InterruptedException()
                        }
                        store.opened { l ->
                            // запись могла прийти, пока разбирали
                            if (PlayerRules.torn(l, b.content, b.doc.length, b.doc.torn, b.cut)) throw BookError(BookError.Reason.DAMAGED, "прочлась не вся")
                            PlayerRules.open(l, b.uri.toString(), b.name, b.doc, getString(R.string.player_no_title), b.content, System.currentTimeMillis()).also { o = it }
                        }
                        written()
                        o!!.gone.forEach { BookFiles.delete(app, Uri.parse(it)) }
                    }.get() } catch (e: ExecutionException) { val x = (e.cause as? IOException)?.takeIf { o != null } ?: throw e.cause ?: e; Log.e(SileroModels.TAG, "плеер: книга не записана в список", x); notWritten(app, x) }
                    val e = o!!.entry
                    b.updated = o!!.updated
                    Triple(b, e, if (e.playing) exit(app, e.pausedAt).let { Killed(e.pausedAt, it?.reason ?: 0, it?.description.orEmpty()) } else null)
                } catch (x: Throwable) { b.close(); throw x }
            }
            main.post {
                if (id != loadId || self !== this) loaded.getOrNull()?.first?.close()
                else loaded.fold({ (b, e, k) -> killed = k; opened(b, e, r.from) }, { fail(it) })
            }
        }
    }

    /** Почему оборвалось чтение, которое в [at] еще шло: первая смерть после него, а не последняя - потом процесс могли поднимать и
     * закрывать не раз. Процессы PDF (book/PdfService) не в счет: они кончаются после каждой книги. */
    private fun exit(ctx: Context, at: Long): ApplicationExitInfo? = if (Build.VERSION.SDK_INT < 30) null else
        try { ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 0).filter { it.processName == ctx.packageName }.lastOrNull { it.timestamp >= at } } catch (e: RuntimeException) { null }

    /** Открытую книгу открывают снова, и не с места на ее же странице: файл по этому uri могли заменить. Файла уже нет -
     * остается то, что открыто. */
    private fun recheck(b: LoadedBook, r: Request) {
        reopening = r; keepLoading()
        val app = applicationContext
        loads.execute {
            val same = try { BookFiles.content(app, r.uri) == b.content } catch (e: Exception) { true }
            main.post {
                if (self !== this || book !== b) return@post
                val asked = reopening
                if (same && asked == null) return@post
                val go = asked?.play == true || !same && playing   // файл заменили посреди чтения - читаем дальше
                if (!same) closeBook()
                reopening = null
                openBook(Request(r.uri, null, go, same = true))
            }
        }
    }

    private fun opened(b: LoadedBook, e: BookEntry, from: Int?) {
        book = b; bookUri = b.uri; heldUri = "${b.uri}"; entry = e.copy(playing = false); noted = e.bookmarks.map { it.offset }
        edits = e.edits; mute = e.skips; signs = e.signs; pausedAt = e.pausedAt; readAt = e.readAt; marks = e.marks; slept = e.slept; timerAt = e.timerAt.takeIf { timerSet == 0 }; stoppedByTimer = e.stoppedByTimer; timerBack = e.timer; passEnd = false
        val asked = askedTempo; askedTempo = null
        ownTempo = e.tempo; shared = prefs.tempoShared
        if (asked != null) { prefs.tempo = asked; own(asked).let { t -> write { it.copy(tempo = t) } } }
        else if (e.tempo > 0 && !shared) prefs.tempo = e.tempo   // до newLoop: первый же кусок в темпе книги
        ownVoice = e.voice   // тоже до newLoop
        speed.tempo = prefs.pace   // и у книги без своего: темп для новых могли сменить мимо сервиса
        imageStarts = b.doc.images.filterValues { it.key.isNotEmpty() }.keys.sorted().toIntArray()
        val l = newLoop(b.doc)
        loop = l
        l.preload()
        moveTo(e.position.coerceIn(0, b.doc.length - 1))
        if (from != null) {
            val to = from.coerceIn(0, b.doc.length - 1)
            if (pausedAt > 0) jumping(to)   // книгу уже читали: место, где остановились, не теряется
            moveTo(to)
            chosen = true; stoppedByTimer = false; readNow(); write { it.copy(view = -1) }
        }
        leftTimer?.let { (uri, set, ms) -> leftTimer = null; if (uri == bookUri && timerSet == 0 && SystemClock.elapsedRealtime() - leftAt < LEFT_TIMER_MS) setTimer(set, ms) }
        val auto = queued != null; queued = null
        stopAfterChapter(if (auto) chaptersLeft else -timerSet)   // таймер до конца главы - теперь этой книги, а в пачке счет глав идет дальше
        if (playWhenLoaded && auto) {
            // не команда человека: таймер идет дальше, а не заново, и мог выйти за время загрузки
            placeAt(position).let { p -> write { it.copy(sessionStart = p) } }
            play(user = false)
            if (playing) { marks = AwakeMarks.add(marks, AwakeMark(position, wall())); timer.tick() }   // проспал - вернуться к началу этого файла
            changed()
        } else if (playWhenLoaded) userPlay() else changed()
        fixesCame()   // правки из общей папки могли влиться, пока запись шла сюда
    }

    private fun newLoop(doc: BookDoc): SpeechLoop {
        Prefs(this).let { loopRate = it.sampleRate; voiced = it.bookStamp() }; toned = prefs.heard
        val ears = Ears().also { this.ears = it }
        return SpeechLoop(this, doc, prefs, { edits }, ears, ownVoice = { ownVoice }, signs = { signs }, skips = { mute + prefs.brackets }).also { ears.mine = it; it.screenOn = screenOn; it.volume = volume(); loadChime(it) }
    }
    private fun chimeFiles() = ru.kost.ruvoice.audio.ChapterSound.run { chosen(dir(this@PlayerService), prefs.chapterSound).map { it.name } }
    private fun loadChime(l: SpeechLoop) { chimed = chimeFiles(); io.execute { l.loadChime() } }

    private fun closeBook(wait: Boolean = false) {
        endShake()
        if (listening) halt()
        save(wait)
        loop?.stop(); loop = null
        book?.let { b -> io.execute { b.close() } }   // ждет, если картинку как раз читают
        book = null
        loadId++; loading?.cancel(true); loading = null; reopening = null
        bookUri = null; wanted = null; heldUri = null; playWhenLoaded = false; askedTempo = null; queued = null; error = null; stopped = false; ended = false; following = null; chosen = false
        position = 0; wordEnd = 0; sentence = null; chapter = 0; para = -1
        edits = emptyList(); mute = emptyList(); pausedAt = 0; marks = emptyList(); slept = null; timerAt = null; stoppedByTimer = false; timerBack = 0; passEnd = false; ownVoice = ""
        back = null; ahead = null; jumpedAt = null; leapedAt = null; killed = null; skipped = null; skips.clear(); trouble = null; underruns = emptyList(); speed.jump()
        imageStarts = IntArray(0); image = null; art = null; artKey = null; bar = ShadeBar()
        hold(false); keepLoading()
    }

    /** Книга не открылась или, [reading], оборвалось чтение. В сообщении исключения бывает текст книги: в журнал оно не идет. */
    private fun fail(e: Throwable, reading: Boolean = false) {
        if (e !is BookChoice) {   // выбор книги из архива не сбой
            Log.e(SileroModels.TAG, SynthJob.playerFailure(if (reading) "чтение" else "открытие", e, "", emptyList(), null))
            SileroTtsService.note("плеер: ${e.javaClass.simpleName}")
        }
        val waited = wantsPlay
        if (playing) halt()
        playWhenLoaded = false; hold(false)
        trouble = if (e is NoVoiceException) Trouble.VOICE else Trouble.FAILED
        val text = if (reading) getString(R.string.tts_failed) else queued?.let { getString(R.string.player_next_failed, it, when (e) {
            is FileNotFoundException -> getString(R.string.reader_lost)
            is SecurityException -> getString(R.string.reader_denied)
            else -> errorText(e)
        }) } ?: errorText(e)
        error = PlaybackException(text, e.takeIf { !reading }, PlaybackException.ERROR_CODE_UNSPECIFIED)
        // экран погашен или звук ждали из другого приложения: почему тихо, видно в шторке
        if (waited) tellShade(text)
        changed()
    }

    private fun tellShade(text: String) = getSystemService(NotificationManager::class.java).notify(FAILED_ID, NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification).setContentTitle(metadata.title).setContentText(text).setAutoCancel(true)
        .setContentIntent(session.sessionActivity).build())

    // --- чтение ---

    /** [user] false: фокус вернулся сам. */
    private fun play(user: Boolean = true) {
        val b = book
        if (b == null) { playLater(); return }
        offered?.let { openBook(it.open); return }
        playWhenLoaded = false; reopening = null
        if (playing) { if (user) unduck(); return }
        // Android 15 дает фокус только сервису на переднем плане; уведомление плеера media3 покажет, когда пойдет чтение
        if (!isPlaybackOngoing && !showTemporary()) { tellShade(getString(R.string.reader_trouble_service)); denied(user, Trouble.SERVICE); return }
        if (!requestFocus()) { SileroTtsService.note("плеер: аудиофокус не дали"); denied(user, Trouble.FOCUS); return }
        renewLoop()
        val l = loop!!
        val now = wall()
        if (user && (pausedAt == 0L || now - pausedAt !in 0 until 60_000)) placeAt(position, now).let { p -> write { it.copy(sessionStart = p) } }
        val set = if (!user || atImage || timerSet != 0) 0 else if (prefs.timerEveryStart || atNight(now)) prefs.timerMinutes else if (prefs.timerAgain) resumed(timerBack) else 0
        if (user && justStopped(now)) { chosen = true; slept = null }   // не уснул: с места остановки, как и по встряхиванию
        val asleep = slept?.first?.takeIf { !ended && !chosen && fromAsleep }
        val last = set < 0 && timerBack < 0 && asleep == null && atEnd()
        val from = when {
            ended -> 0
            chosen || atImage -> position   // с картинки resume идет дальше нее
            asleep != null -> backAsleep(l, asleep)
            // отступ не уводит в дочитанную главу и за закладку: таймер до них сразу остановил бы книгу на том же месте
            else -> backFrom(l, position, if (pausedAt == 0L) 0 else PlayerRules.rewind(PlayerRules.pausedFor(pausedAt, now), prefs.pauseBack)).let {
                val t = if (set != 0) set else timerSet
                if (if (t == PlayerRules.TO_MARK) nextMark(it) != nextMark() else t < 0 && Chapters.at(b.doc, it) != chapter) position else it
            }
        }
        val jump = from != position
        moveTo(from)
        stoppedByTimer = false; timerBack = 0
        endShake()
        error = null; stopped = false; ended = false; chosen = false; focusPaused = false; atImage = false
        playing = true; sounding = false; duck = 1f
        effects.set(true)
        unshare()
        val tempo = own(prefs.tempo)
        write { it.copy(tempo = tempo, view = -1).run { if (from == 0) copy(finishedAt = 0, readAt = PlayerRules.again(it, now)) else this } }   // с начала - книгу читают заново
        l.volume = volume()
        if (jump || !l.resume()) l.play(position, exact = position == exactAt)
        hold(false)
        if (set != 0) { setTimer(set); passEnd = last; timed() }
        fade.run(); updateMotion()
        nextTick()
        getSystemService(NotificationManager::class.java).cancel(FAILED_ID)
        save()   // процесс может умереть раньше первого тика: на диске должно быть видно, что читали
        changed()
    }

    /** Начать не дали. На возврате после звонка ([user] false) это обычная пауза: фокус сам уже не вернется, и передний план
     * держится не дольше ее срока. Человек нажал play посреди звонка - продолжения после него ждем дальше. */
    private fun denied(user: Boolean, why: Trouble) {
        trouble = why
        if (focusPaused && !user) {
            focusPaused = false; timerLeft = timer.remainingMs
            main.removeCallbacks(tick); abandonFocus()
        }
        if (holdForeground) hold(true) else onUpdateNotification(session, false)
        changed()
    }

    /** Частоту в настройках сменили: у цикла чтения она своя на всю жизнь, нужен новый. true - заменен (стоит, играть с места). */
    private fun renewLoop(): Boolean {
        if (loopRate == Prefs(this).sampleRate) return false
        loop!!.stop(); loop = newLoop(book!!.doc)
        stopAfterChapter(chaptersLeft)
        return true
    }

    /** Первая минута после остановки таймером: человек еще не спит. */
    private fun justStopped(now: Long) = stoppedByTimer && now - pausedAt in 0..PlayerRules.JUST_MS
    /** Место - последняя фраза книги. */
    private fun atEnd() = loop!!.run { skipFrom(position, 1) == sentenceStart(position) }

    /** После остановки таймером читать с последней отметки, пока человек не выбрал место сам. */
    private val fromAsleep get() = stoppedByTimer && prefs.resumeFromAsleep

    /** Книга не открыта: дождаться ее, а если и не открывается - взять последнюю из списка. */
    private fun playLater() {
        if (bookUri != null && error == null) { playWhenLoaded = true; stopped = false; changed(); return }
        val last = store(this).last()
        if (last != null) openBook(Request(Uri.parse(last.uri), null, true)) else changed()
    }

    /** Чтение встало: место, фокус, уведомление. Причину (пауза, стоп, фокус, конец книги) дописывает вызывающий. */
    private fun halt(byFocus: Boolean = false) {
        reopening = null; dropTaps()
        val at = loop!!.pause()
        beat(); playing = false; sounding = false; firing = false; focusPaused = byFocus; atImage = false
        effects.set(false)
        if (!byFocus) { abandonFocus(); main.removeCallbacks(tick) }
        timerLeft = timer.remainingMs
        updateMotion()
        pausedAt = wall(); readNow()
        speed.jump(); speed.base?.let { prefs.charsPerMin = it }
        moveTo(at)
        hold(true)
        save()
        if (prefs.aheadMinutes > 0) AheadJob.plan(this)
    }

    /** Чтение встало на картинке: пауза, но таймер сна идет. Дальше - играть, ход по книге или погасший экран. */
    private fun waitAtImage() {
        halt()
        atImage = true; nextTick()
        if (!screenOn) leaveImage()
        changed()
    }
    private val pastImage = Runnable { if (atImage) play(user = false) }
    /** Экран погас: на картинку не смотрят. */
    private fun leaveImage() { shakeLock.acquire(IMAGE_MS + 1000); main.removeCallbacks(pastImage); main.postDelayed(pastImage, IMAGE_MS) }

    /** Пауза; во время паузы от звонка отменяет продолжение после него. */
    private fun pause() {
        playWhenLoaded = false; reopening = null; dropTaps()
        if (listening) halt()
        changed()
    }

    private fun stop() {
        playWhenLoaded = false; reopening = null; dropTaps()
        if (listening) halt()
        loop?.stop()
        stopped = true; ended = false; left = false
        hold(false)
        changed()
        stopSelf()   // пока подключен экран книги, сервис живет дальше
    }

    /** Переход по книге: чтение продолжается с нового места, на паузе и при остановленной книге звука нет. */
    private fun moveByUser(offset: Int, afterNote: Boolean = false, word: Boolean = false) {
        val l = loop ?: return
        reopening = null
        val doc = book!!.doc
        // смена сцены и то, что просили не читать, молчат: место - предложение после нее
        val to = l.sentenceStart(offset.coerceIn(0, doc.length - 1)).let { at -> val (c, p) = doc.paraAt(at); if (doc.chapters[c].paras[p].kind == ParaKind.SCENE || l.muted(at)) l.skipFrom(at, 1) else if (word && doc.chapters[c].paras[p].kind != ParaKind.IMAGE) offset.coerceIn(at, doc.length - 1) else at }
        exactAt = if (word && to == offset && to != l.sentenceStart(to)) to else -1; val exact = exactAt >= 0
        if (playing) { beat(); sounding = false; unduck(); if (afterNote) l.playAfterNote(offset) else l.play(to, exact) } else if (l.active) l.seekTo(to, exact)
        ended = false; stoppedByTimer = false; passEnd = false
        chosen = !playing   // на ходу - обычное чтение дальше, следующий play выбирает место сам
        speed.jump()
        moveTo(to); readNow()
        write { it.copy(view = -1) }   // страница, которую читали глазами, осталась у прежнего места
        save()
    }

    /** Начало звучащего предложения, на паузе - место паузы. */
    private fun here(): Int = if (playing) loop!!.sentenceStart(loop!!.heardOffset.coerceAtLeast(0)) else position

    private fun placeAt(offset: Int, now: Long = System.currentTimeMillis()): Place {
        val doc = book!!.doc
        val (c, p) = doc.paraAt(offset); val para = doc.chapters[c].paras[p]
        // books.json уходит в облачную копию: слов своего текста там нет, окно берет их из файла
        return Place(offset, now, if (OwnText.mine(book!!.uri.toString())) "" else PlayerRules.words(para.text, offset - para.start))
    }

    /** Примета книги у места [offset]; у своего текста ее нет, как и слов в [placeAt]. */
    private fun anchorAt(offset: Int): Place? = book!!.run { if (OwnText.mine(uri.toString())) null else PlayerRules.anchor(doc, offset, wall()) }

    /** Человек прыгает на [to]: место, откуда началась серия прыжков, - точка возврата, и в недавние места. */
    private fun jumping(to: Int) {
        val from = here(); val now = clock()
        if (from == loop!!.sentenceStart(to)) return
        ahead = null
        if (jumpedAt.let { it == null || now - it > JUMPS_MS }) {
            back = BackPoint(from, playing)
            placeAt(from).let { p -> write { it.copy(places = PlayerRules.addPlace(it.places, p)) } }
        } else back = back?.copy()   // точка та же, а прыжок новый: экран узнает о нем
        jumpedAt = now
    }

    /** Большой шаг на [to]. Точки возврата он не ставит: кнопка на экране закрывала бы текст при каждом. */
    private fun leaping(to: Int) {
        val from = here(); val now = clock()
        if (from == to) return
        if (leapedAt.let { it == null || now - it > JUMPS_MS }) placeAt(from).let { p -> write { it.copy(places = PlayerRules.addPlace(it.places, p, always = true)) } }
        leapedAt = now
    }

    private fun backFrom(l: SpeechLoop, offset: Int, sentences: Int) = AwakeMarks.resumeOffset(offset, l.startsBack(offset, sentences), sentences)
    /** Откуда читать после сна: раньше отметки [mark] на минуты или на предложения. */
    private fun backAsleep(l: SpeechLoop, mark: Int): Int = prefs.asleepBackMin.let {
        if (it > 0) backFrom(l, PlayerRules.minutesBack(mark, it, speed.perMin), 0) else backFrom(l, mark, prefs.asleepBack)
    }

    private val tick = object : Runnable {
        override fun run() {
            timer.tick()
            if (playing) { listenedMs += tickMs; save() }
            if (screenOn) retell()
            push()
            if (listening) nextTick()
        }
    }
    private var tickMs = TICK_MS
    /** Тик через 10 с, а если таймеру пора раньше - тогда: предупреждение за 15 с иначе приходило бы за 5. */
    private fun nextTick() { tickMs = minOf(TICK_MS, timer.nextMs); main.removeCallbacks(tick); main.postDelayed(tick, tickMs) }

    /** Колбэки SpeechLoop из его потоков и из-под его замка: только отправить на главный. */
    private inner class Ears : SpeechListener {
        @Volatile var mine: SpeechLoop? = null
        /** Событие, дождавшееся в очереди новой команды или другой книги, пропадает. */
        private fun post(f: (SpeechLoop) -> Unit) {
            val l = mine ?: return; val g = l.generation
            main.post { if (loop === l && l.generation == g) f(l) }
        }
        override fun onWord(bookStart: Int, bookEnd: Int) = post { if (playing) heard(bookStart, bookEnd) }
        override fun onSound() = post { speed.jump(); if (playing && !sounding) { sounding = true; heardAt = clock(); trouble = null; changed() } }
        override fun onSentence(bookStart: Int, bookEnd: Int) {}
        override fun onProgress(chars: Int, audioMs: Long) {}
        /** На главном потоке это эхо нашей же pause(). */
        override fun onEnd() { if (Looper.myLooper() != main.looper) post { l ->
            if (playing) { if (firing || l.waiting) timerStopped() else if (!l.active) finished() }
        } }
        override fun onError(e: Throwable) = post { if (!it.active) fail(e, reading = true) }
        /** Не команда и чтения не меняет: в счет и после паузы. */
        override fun onSkip(bookStart: Int) { val l = mine; main.post { if (loop === l) skippedAt(bookStart) } }
        override fun onUnderrun() = post { if (playing) underrun() }
        override fun onImage(waits: Boolean) = post { l ->
            speed.jump()   // тишина не чтение
            if (waits && playing && l.waiting) { if (firing) timerStopped() else waitAtImage() }
        }
    }

    /** Синтез не успевает за чтением несколько раз подряд: сказать об этом, помогает темп пониже. */
    private fun underrun() {
        val now = clock()
        underruns = underruns.filter { now - it < SLOW_MS } + now
        speed.jump()
        if (underruns.size >= SLOW_COUNT && trouble == null) { trouble = Trouble.SLOW; push() }
    }

    private fun skippedAt(offset: Int) {
        skips += offset
        skipped = Skipped(skips.size, skips.first())
        speed.jump(); push()
    }

    private fun heard(start: Int, end: Int) {
        val p = para; val c = chapter
        speed.word(start, SystemClock.elapsedRealtime())
        moveTo(start, end)
        slept?.let { if (start > it.last) slept = null }
        // обычно вывод встает сам перед первым звуком главы (stopAt), сюда - если таймер завели, когда она уже в треке
        if (timerSet < 0 && timerStop >= 0 && start >= timerStop) fire()
        if (para != p) save()
        if (screenOn || chapter != c) push()
    }

    /** Книга кончилась: дальше следующий файл пачки ([PlayerRules.next]) или книга серии, если не просили встать в конце главы, сами или
     * по play - как настроено ([PlayerRules.atEnd]). Пока список читается, плеер по-прежнему хочет играть. */
    private fun finished() {
        halt()
        pausedAt.let { now -> write { if (it.finishedAt > 0) it else it.copy(finishedAt = PlayerRules.finished(it, now)) } }
        playWhenLoaded = true; keepLoading()
        val b = book!!; val at = position; val store = store(this)
        io.execute {
            val all = store.all(); val next = PlayerRules.next(all, b.uri.toString())
            val then = if (next != null) Following(Request(Uri.parse(next.uri), null, true, queued = next.title), getString(R.string.player_next_file, next.title))
                else if (prefs.nextSeries == PlayerRules.SERIES_NEVER) null
                else inSeries(b.uri, all)?.let { Following(Request(Library.uri(it), null, true, queued = it.label), getString(R.string.player_next_series, it.label, LibRules.number(it.number!!, uiLocale))) }
            main.post {
                if (self !== this || book !== b || playing) return@post
                val go = playWhenLoaded; playWhenLoaded = false
                val sleep = timerSet < 0 && !passEnd && chaptersLeft <= 1 || timerSet > 0 && timer.remainingMs == 0L   // время вышло на последней фразе, а тика еще не было
                if (position == at && timerSet < 0 && !passEnd && !sleep) chaptersLeft--   // последняя глава файла дочитана, остальные - в следующем
                if (position != at) changed()   // ушли назад кнопкой
                else when (PlayerRules.atEnd(next != null, then != null, sleep, stopped, go, prefs.nextFile, prefs.nextSeries)) {
                    PlayerRules.AtEnd.STOP -> { ended = !stopped; if (sleep && ended) setTimer(0); following = null; hold(false); changed() }   // таймер сработал: следующей открытой книге он не достается
                    PlayerRules.AtEnd.OFFER -> { ended = true; following = then; hold(true); changed() }   // предложение живет, сколько пауза: без переднего плана система убрала бы сервис через минуту
                    // дальше есть файл, и книга не кончилась: "играть" продолжит с последней фразы, а после таймера, если так настроено,
                    // с последней отметки бодрствования, и дойдет до него. Уже поставили паузу или сняли наушники - встряхивания не ждать
                    PlayerRules.AtEnd.SLEEP -> timerStopped(shake = go)
                    PlayerRules.AtEnd.WAIT -> changed()
                    PlayerRules.AtEnd.GO -> openBook(then!!.open)
                }
            }
        }
    }

    /** Следующая книга серии: если не просили иначе, сама не начинается, ее называют шторка и экран, а включает play. */
    private fun inSeries(uri: Uri, all: List<BookEntry>): LibBook? {
        val file = Library.file(uri.toString()) ?: return null
        val books = Library.now(this).books; val b = books.firstOrNull { it.file == file } ?: return null
        val read = all.filter(BookRules::finished).mapNotNullTo(HashSet()) { Library.file(it.uri) }
        return PlayerRules.nextInSeries(b, books) { it.file in read }
    }

    /** Новое место: предложение, глава, метаданные. */
    private fun moveTo(offset: Int, end: Int = offset) {
        val doc = book!!.doc
        position = offset; wordEnd = end
        val next = sentence?.contains(offset) != true
        if (next) sentence = loop!!.sentenceAt(offset)
        if (next) tellSaid()
        val says = next && screenOn && ShadePart.SAY in prefs.shadeLine
        val (c, p) = doc.paraAt(offset)
        val start = doc.chapters[c].paras[p].start
        if (start == para) { if (says) describe(); return }
        val told = para >= 0; val was = chapter
        para = start
        chapter = Chapters.at(doc, start)
        if (told && timerSet < 0 && chapter != was) countChapters()
        image = PlayerRules.lastImage(imageStarts, start)?.let { doc.images[it] }
        loadArt()
        if (!told || chapter != was || says) describe()   // остальное скажут [changed] и тик
    }

    // --- таймер сна, метки бодрствования, движение ---

    private fun clock() = testNow?.invoke() ?: SystemClock.elapsedRealtime()
    /** Обычные часы: переживают смерть процесса. Тест двигает их вместе с [clock]. */
    private fun wall() = System.currentTimeMillis() + clock() - SystemClock.elapsedRealtime()

    private fun setTimer(minutes: Int, leftMs: Long = minutes * 60_000L) {
        timerSet = minutes; finishing = 0; passEnd = false
        keepReading(); clearWarning(); stopAfterChapter(); timerLeft = leftMs
        if (minutes > 0) timer.start(minutes, leftMs) else timer.cancel()
        showButtons()
        updateMotion()
    }

    /** Пора предупреждать, а глава вот-вот кончится: дальше таймер до ее конца, без затихания. false - остается как был. */
    private fun finishChapter(): Boolean {
        val doc = book?.doc ?: return false
        if (!PlayerRules.finishChapter(((Chapters.near(doc, position, 1) ?: doc.length) - position) * 60_000L / speed.perMin, prefs.timerChapterMin)) return false
        val was = timerSet
        setTimer(-1); finishing = was
        changed()
        return true
    }

    /** Кнопки контроллеров сверх обычных: закладка всегда первой, таймер второй - без него завести на прежний срок, с ним
     * добавить [PlayerPrefs.timerMoreMin] или главу; к "до закладки" добавить нечего, там снова прежний срок. */
    private fun showButtons() {
        fun button(icon: Int, name: String, command: SessionCommand) = CommandButton.Builder(icon).setDisplayName(name).setSessionCommand(command)
        fun plain(act: HeadsetAct, icon: Int, name: String = Help.act(this, act, prefs)) = button(CommandButton.ICON_UNDEFINED, name, SessionCommand(DO + act.name, Bundle.EMPTY)).setCustomIconResId(icon)
        fun of(act: HeadsetAct) = when (act) {
            HeadsetAct.MARK -> button(CommandButton.ICON_BOOKMARK_UNFILLED, getString(R.string.player_mark), SessionCommand(MARK, Bundle.EMPTY))
            HeadsetAct.TIMER -> when {
                timerSet == 0 || timerSet == PlayerRules.TO_MARK -> button(CommandButton.ICON_UNDEFINED, getString(R.string.player_timer_on, ReaderSheets.term(this, usual()).replaceFirstChar { it.lowercase() }), SessionCommand(TIMER_ON, Bundle.EMPTY))
                    .setCustomIconResId(R.drawable.ic_timer_on)
                timerSet > 0 -> prefs.timerMoreMin.let { button(CommandButton.ICON_UNDEFINED, getString(R.string.player_timer_more, it), SessionCommand(TIMER_MORE, Bundle().apply { putInt(ARG, it) })) }
                    .setCustomIconResId(if (prefs.timerMoreMin == 10) R.drawable.ic_timer_more else R.drawable.ic_timer_plus)   // на первом нарисовано "+10"
                else -> button(CommandButton.ICON_UNDEFINED, getString(R.string.player_timer_chapter), SessionCommand(TIMER_MORE, Bundle.EMPTY))
                    .setCustomIconResId(R.drawable.ic_timer_chapter)
            }
            HeadsetAct.NEXT_CHAPTER -> plain(act, R.drawable.ic_shade_chapter_next)
            HeadsetAct.PREVIOUS_CHAPTER -> plain(act, R.drawable.ic_shade_chapter_prev)
            HeadsetAct.LONG_FORWARD -> plain(act, R.drawable.ic_shade_forward)
            HeadsetAct.LONG_BACK -> plain(act, R.drawable.ic_shade_back)
            // на кнопке - каким темп станет: нынешний и так слышно
            HeadsetAct.TEMPO -> plain(act, R.drawable.ic_shade_tempo, getString(R.string.reader_tempo_desc, ReaderRules.tempo(nextTempo(), uiLocale)))
            else -> null
        }
        val list = listOf(prefs.shadeFirst, prefs.shadeSecond).distinct().mapNotNull { of(it)?.build() }   // одинаковые - одна кнопка
        if (list != session.mediaButtonPreferences) session.setMediaButtonPreferences(list)
    }

    /** Пора заводить таймер самому: ночь по местным часам. */
    private fun atNight(now: Long) = prefs.timerNight &&
        PlayerRules.nightHour(Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY), prefs.timerNightFrom, prefs.timerNightTo)

    /** Срок, на который таймер заводили в последний раз. */
    private fun usual() = prefs.timerMinutes.takeIf { it != 0 } ?: 30

    /** Время вышло: дочитать предложение. На паузе от звонка читать уже нечего, и возврат фокуса ее не продолжит. */
    private fun fire() {
        if (playing) { if (!firing) { firing = true; loop!!.stopAtSentenceEnd() } }
        else if (listening) timerStopped(shake = false)
    }

    /** Чтение встало по таймеру. [shake]: ждать встряхивания ([PlayerPrefs.shakeSec]), и только потом стоп - из фона, без уведомления,
     * система не дала бы ни датчика, ни запуска чтения. */
    private fun timerStopped(shake: Boolean = true) {
        val set = if (finishing > 0) finishing else timerSet
        halt()
        setTimer(0)
        stoppedByTimer = true; timerBack = set; slept = AwakeMarks.slept(marks, position, pausedAt)
        save()
        placeAt(position).let { p -> write { it.copy(places = PlayerRules.addPlace(it.places, p, always = true)) } }
        if (shake && prefs.motion) {
            shakeFrom = clock()
            shakeLock.acquire(shakeMs + 1000)
            main.postDelayed(shakeExpired, shakeMs)
            updateMotion()
        }
        if (shakeFrom == null && !prefs.timerPause) stop() else changed()
    }

    private val shakeMs get() = prefs.shakeSec * 1000L
    private val shakeExpired = Runnable { endShake(); if (!prefs.timerPause) stop() }

    /** Наушники сняли в эту минуту: из динамика в кармане книга играть не должна. ACTION_AUDIO_BECOMING_NOISY система
     * не шлет, когда звука нет и фокус никто не держит. */
    private val devices = object : AudioDeviceCallback() {
        private var first = true   // сразу после подписки приходит список уже подключенных
        override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
            if (first) first = false else if (added.any { it.isSink }) { connectedAt = clock(); unduck() }
        }
        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
            if (removed.none { it.isSink }) return
            unduck()
            if (shakeFrom != null) shakeExpired.run()
            else if (playWhenLoaded || atImage || reopening?.play == true) pause()   // книга открывается, стоит на картинке или читается следующий файл пачки
        }
    }

    /** Датчик больше не ждет: время вышло, сняли наушники или пришла команда. */
    private fun endShake() {
        if (shakeFrom == null) return
        shakeFrom = null
        main.removeCallbacks(shakeExpired); shakeLock.release()
        updateMotion()
    }

    /** Человек не спит, а предложение уже дочитывается последним: читать дальше. */
    private fun keepReading() {
        if (!playing) return
        if (timerSet < 0 && !firing && loop!!.waiting) return   // глава дочитана, onEnd уже в пути
        firing = false
        loop!!.cancelStop(); loop!!.resume()   // resume: вывод мог уже встать, а onEnd еще не дошел
    }

    /** Метка бодрствования там, где звучит, и таймер заново. На паузе меток нет: после остановки таймером последняя
     * метка - то место, где человек еще не спал. */
    private fun awakeMark(reset: Boolean = true) {
        endShake(); keepReading()
        if (listening) marks = AwakeMarks.add(marks, AwakeMark(position, wall()))
        if (reset) { if (finishing > 0) setTimer(finishing) else timer.reset() }
        stopAfterChapter()
    }

    /** Считать главы таймера отсюда: [count], с этой. Таймеру до закладки - найти ближайшую впереди; нет ее - снять. */
    private fun stopAfterChapter(count: Int = -timerSet) {
        val mark = timerSet == PlayerRules.TO_MARK
        timerChapter = chapter; timerCount = if (mark) 1 else count.coerceAtLeast(0); countChapters()
        timerStop = if (timerSet >= 0 || book == null) -1 else (if (mark) nextMark() else Chapters.near(book!!.doc, position, timerCount)) ?: -1
        loop?.stopAt = timerStop
        if (mark && timerStop < 0 && book != null) { setTimer(0); Toast.makeText(this, R.string.player_mark_none, Toast.LENGTH_LONG).show() }
    }
    private fun nextMark(at: Int = position): Int? = loop?.let { PlayerRules.nextMark(noted, at, it::sentenceStart) }
    /** Закладки на диске ([marks]) сменились: поставили, сняли, пришли с другого телефона. */
    private fun note(b: LoadedBook?, marks: List<Place>) = main.post {
        val all = marks.map { it.offset }
        if (book !== b || b == null || all == noted) return@post
        noted = all
        if (timerSet == PlayerRules.TO_MARK) stopAfterChapter()
        changed()   // метки закладок на странице
    }
    private fun countChapters() { chaptersLeft = (timerCount - (book?.let { Chapters.between(it.doc, timerChapter, chapter) } ?: 0)).coerceAtLeast(1) }

    private fun clearWarning() {
        if (!warned) return
        warned = false; faded = 1f
        loop?.warnTimer(false); loop?.volume = volume()
        updateMotion()
    }

    /** Время перед остановкой в режиме затихания. */
    private val fade = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!warned || !playing || prefs.timerWarning != 2) return
            faded = PlayerRules.fade(timer.remainingMs, timer.warnMs); loop?.volume = volume()
            main.postDelayed(this, 1000)
        }
    }

    /** Слабое движение: только отметка места, таймер, предупреждение и остановка идут своим чередом. */
    private fun onStir() { if (playing) marks = AwakeMarks.add(marks, AwakeMark(position, wall(), stir = true)) }

    /** Датчик слушаем, пока движение на что-то влияет: таймер идет (в режиме 1 только после предупреждения, чтобы его
     * не сбрасывал поворот во сне) или ждем встряхивания после его остановки. Слабое движение - все время, что идет таймер. */
    private fun updateMotion() {
        val feel = prefs.stirThreshold > 0 && playing && timerSet != 0
        if (feel != (stir != null)) {
            stir?.stop()
            stir = if (feel) MotionListener(this, minOf(prefs.stirThreshold, prefs.motionThreshold), ::onStir, gapMs = STIR_GAP_MS).also { it.start() } else null
        }
        val lies = prefs.faceDownPause && playing
        if (lies != (faceDown != null)) {
            faceDown?.stop()
            faceDown = if (lies) FaceDownListener(this) { if (playing) userPause() }.also { it.start() } else null
        }
        val want = prefs.motion && (shakeFrom != null || playing && timerSet != 0 && (prefs.motionMode == 0 || warned))
        if (want == (motion != null)) return
        motion?.stop()
        motion = if (want) MotionListener(this, prefs.motionThreshold, ::onMotion, window = prefs.motionMode == 1).also { it.start() } else null
    }

    /** Прежний срок [set] для продолжения. Встали у последней закладки - обычный: иначе книга читала бы до утра. */
    private fun resumed(set: Int) = if (set == PlayerRules.TO_MARK && nextMark() == null) usual() else set

    private fun onMotion() {
        if (playing) {
            // вибрация - ответ на встряхивание, а не на каждый шаг с телефоном в кармане
            val answer = warned || firing
            awakeMark()
            if (answer) { if (prefs.motionVibrate) Haptics.tick(this); changed() }
        } else if (PlayerRules.shakeResumes(shakeFrom, clock(), shakeMs)) {
            val set = resumed(timerBack); val last = set < 0 && atEnd()
            endShake()
            chosen = true   // с места остановки, не с метки
            play(user = false)
            if (!playing) { chosen = false; if (!prefs.timerPause) stop(); return }   // фокус не дали, а минута уже снята
            slept = null
            setTimer(set); passEnd = last; awakeMark()
            if (prefs.motionVibrate) Haptics.tick(this)
            save(); changed()
        } else if (shakeFrom != null) shakeExpired.run()
    }

    // --- команды человека ---

    internal fun userPlay() { if (away && !playing) { away = false; loop?.renew() }; play(); awakeMark(); changed() }
    /** Человек ушел в другое приложение ([leaving]). */
    private var away = false
    internal fun userPause() { awakeMark(); pause() }
    internal fun userStop() { awakeMark(); stop() }
    /** Что записать книге, когда читают на [tempo]: общий свой темп книги не затирает. */
    private fun own(tempo: Float): Float { if (!prefs.tempoShared || ownTempo <= 0) ownTempo = tempo; return ownTempo }
    /** Общий выключили при открытой книге: дальше на ее своем. */
    private fun unshare() {
        val was = shared; shared = prefs.tempoShared
        if (was && !shared && ownTempo > 0) { prefs.tempo = ownTempo; repace() }
    }
    private fun repace() { loop?.tempo = prefs.pace; speed.tempo = prefs.pace }
    /** Темп или громкость в настройках RuVoice сменили при открытой книге. Поле: система держит слушателя слабой ссылкой. */
    private val engineRate = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "rate") { repace(); changed() }
        if (key == null || key == "volume") loop?.sound = prefs.sound
        // страница настроек пишет свои поля подряд, профиль - все сразу: сверяем, когда запись кончилась
        main.removeCallbacks(revoice); main.postDelayed(revoice, SETTLE_MS)
    }
    /** [Prefs.bookStamp], с которым книга читается. */
    private var voiced: List<Any>? = null
    /** В настройках RuVoice сменили голос или другое, от чего зависит звук: книга дальше идет по новым сразу, откуда бы их ни сменили. */
    private val revoice: Runnable = Runnable { if (book != null && voiced != Prefs(this).bookStamp()) userRefresh() }
    private fun nextTempo() = PlayerRules.nextTempo(prefs.tempo, prefs.tempos)
    internal fun userTempo(tempo: Float) {
        awakeMark(); prefs.tempo = tempo; repace()
        val t = prefs.tempo
        if (book != null) own(t).let { o -> write { it.copy(tempo = o) } } else if (bookUri != null) askedTempo = t
        underruns = emptyList(); if (trouble == Trouble.SLOW) trouble = null
        changed()
    }
    /** По предложениям. Вперед из звучащей сноски - к тексту после ее метки; назад после конца книги считается от конца.
     * [long] - большой шаг: жмут их сериями и в перчатках, поэтому откуда началась серия, остается в недавних местах. */
    internal fun userSkip(n: Int, long: Boolean = false) {
        val l = loop ?: return
        val note = if (playing && n in 1..prefs.skipShort) l.inNote else null
        if (note != null) { userMove(note, afterNote = true); return }
        val to = l.skipFrom(if (playing) l.heardOffset else position, if (ended && n < 0) n + 1 else n)
        if (long) leaping(to)
        userMove(to)
    }
    private fun userMove(offset: Int, afterNote: Boolean = false, word: Boolean = false) { if (book != null) { endShake(); keepReading(); moveByUser(offset, afterNote, word); if (atImage) play(); awakeMark(); changed() } }
    private fun userPara(back: Boolean) {
        val b = book ?: return
        val l = loop!!; val from = if (ended) b.doc.length else l.sentenceStart(here())
        var to = PlayerRules.para(b.doc, from, back) ?: return
        // начало абзаца молчит: чтение встанет дальше него, и шаг назад вернул бы туда же, откуда ушли
        while (back && l.muted(to) && l.skipFrom(to, 1) >= from) to = PlayerRules.para(b.doc, to, true) ?: return
        userMove(to)
    }
    private fun userSeek(offset: Int, word: Boolean = false) { if (book != null) { jumping(offset.coerceIn(0, book!!.doc.length - 1)); userMove(offset, word = word) } }
    /** Туда, откуда началась серия прыжков; чтение или пауза остаются как сейчас. Место, с которого ушли, - в недавних. */
    private fun userBack() { back?.let { b -> back = null; ahead = BackPoint(here(), playing); swap(b.offset) } }
    /** Обратно вперед, после возврата; отсюда снова можно назад. */
    private fun userAhead() { ahead?.let { b -> ahead = null; back = BackPoint(here(), playing); swap(b.offset) } }
    private fun swap(to: Int) { jumpedAt = null; placeAt(here()).let { p -> write { it.copy(places = PlayerRules.addPlace(it.places, p)) } }; userMove(to) }
    /** Предложение ([at] null - звучащее) с начала; на паузе начинает читать. */
    private fun userRepeat(at: Int?) { if (book != null) { userMove(at ?: here()); if (!playing) userPlay() } }
    /** Закладка на предложение ([at] null - звучащее или раньше него, [PlayerPrefs.markBack]); еще одна на том же месте не
     * заводится. Место - на миг нажатия, а вибрация и ответ - когда записано: место закладки есть и в отказе, повтор ставит
     * туда же. [aloud] - и сигнал: телефон в кармане. null - книги нет. */
    private fun userBookmark(at: Int?, aloud: Boolean = false): ListenableFuture<SessionResult>? {
        val b = book ?: return null
        val p = placeAt(at?.coerceIn(0, b.doc.length - 1) ?: here().let { if (prefs.markBack > 0) loop!!.skipFrom(it, -prefs.markBack) else it })
        val e = entry; val store = store(this); val app = applicationContext; val f = SettableFuture.create<SessionResult>()
        io.execute {
            var code = SessionResult.RESULT_SUCCESS; var full = false
            try {
                var all = e.bookmarks
                store.update(e) { (PlayerRules.marked(it, p) ?: it.also { code = SessionResult.RESULT_ERROR_BAD_VALUE }).also { n -> all = n.bookmarks } }
                note(b, all); PlacesFolder.push(app)
            }
            catch (x: Exception) { Log.e(SileroModels.TAG, "плеер: закладка не записана", x); code = SessionResult.RESULT_ERROR_IO; full = full(app, x) }
            val ok = code == SessionResult.RESULT_SUCCESS
            onMain { if (!ok || prefs.markVibrate) Haptics.tick(app, twice = !ok); if (aloud) signal(ok); f.set(SessionResult(code, Bundle().apply { putInt(ARG, p.offset); putBoolean(FULL, full) })) }
        }
        awakeMark(); changed()
        return f
    }
    private fun userTimer(minutes: Int) {
        if (minutes != 0 && minutes != PlayerRules.TO_MARK) prefs.timerMinutes = minutes   // выключить на сегодня не значит забыть привычный срок
        awakeMark(); timerBack = 0; setTimer(minutes); timed(); save(); changed()
    }
    /** Запомнить, где завели таймер; выключили - место ни к чему. */
    private fun timed() {
        if (book == null) return
        val p = if (timerSet == 0) null else placeAt(position, wall())
        timerAt = p; write { if (p == null) it.copy(timerAt = null) else PlayerRules.timed(it, p) }
    }
    /** К остатку, а не заново: кнопка обещает минуты или главу. */
    private fun userTimerMore(minutes: Int) {
        if (timerSet == 0 || timerSet == PlayerRules.TO_MARK) return
        val chapters = chaptersLeft
        awakeMark(reset = false)
        if (timerSet < 0) { setTimer(-(chapters + 1).coerceAtMost(PlayerRules.MAX_CHAPTERS)); save() }
        else { timer.extend(minutes); timerLeft += minutes * 60_000L }
        changed()
    }
    /** "Где я" голосом книги ([SpeechLoop.tell]). На паузе чужая музыка на это время тише; в звонок не говорим. */
    @Suppress("DEPRECATION")
    private fun userWhere() {
        val l = loop ?: return
        if (book == null) return
        awakeMark(); changed()
        if (focusPaused || PlayerRules.inCall(testMode ?: audio.mode)) return
        if (playing || prefs.withMusic || testMute) { l.tell(whereText(l)); return }
        val quiet = AudioManager.OnAudioFocusChangeListener { if (it < 0 && it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) l.tell(null) }
        if (audio.requestAudioFocus(quiet, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        telling = true
        l.tell(whereText(l)) { audio.abandonAudioFocus(quiet); telling = false }
    }
    /** На паузе звучит своя фраза, а не другая программа. */
    @Volatile private var telling = false
    /** Глава, процент и остаток словами на языке книги: "Глава первая. 43 процента, до конца главы 5 минут, до конца книги 3 часа 20 минут." */
    private fun whereText(l: SpeechLoop): String {
        val doc = book!!.doc; val res = l.res; val at = here(); val toc = ReaderRules.toc(doc)
        val name = if (toc.isEmpty()) null else ReaderRules.chapterName(toc, ReaderRules.tocIndex(toc, at)) { res.getString(R.string.reader_chapter_n, it) }
        val percent = ReaderRules.percent(if (ended) doc.length else at, doc.length)
        fun left(end: Int, phrase: Int): String? {
            val min = if (ended) 0 else ReaderRules.leftMin(timeLeft(at, end))
            val words = listOf(min / 60 to R.plurals.ps_hours, min % 60 to R.plurals.ps_minutes).filter { it.first > 0 }.map { (n, s) -> res.getQuantityString(s, n, n) }
            return if (words.isEmpty()) null else res.getString(phrase, words.joinToString(" "))
        }
        val rest = listOfNotNull(res.getQuantityString(R.plurals.reader_percents, percent, percent),
            Chapters.near(doc, at, 1)?.let { left(it, R.string.reader_left_chapter) },   // последняя глава кончается вместе с книгой
            left(doc.length, if (entry.queue.isEmpty()) R.string.reader_left_book else R.string.reader_left_file))
        return listOfNotNull(name?.trimEnd('.'), rest.joinToString(", ")).joinToString(". ", postfix = ".")
    }
    @VisibleForTesting internal fun whereForTest() = whereText(loop!!)
    /** Коснулись страницы или громкости: человек не спит. [again] false: срок идет своим чередом, а место запоминается. */
    private fun touched(again: Boolean) {
        endShake()
        if (!playing && !atImage) return
        if (again) awakeMark() else marks = AwakeMarks.add(marks, AwakeMark(position, wall()))
        push()
    }
    private fun userChapter(step: Int) {
        book?.let { Chapters.near(it.doc, position, step) }?.let(::userSeek)
    }

    /** Сменили правки, голос или частоту: остаток книги считается заново с текущего предложения. [done] - новое взято. */
    private fun userRefresh(done: () -> Unit = {}) {
        val b = book ?: return done()
        awakeMark(); voiced = Prefs(this).bookStamp(); PlacesFolder.push(applicationContext)
        val store = store(this)
        io.execute {
            val e = store.get(b.uri.toString())
            main.post { if (e != null && book === b) reread(e); done() }
        }
    }
    /** Из общей папки пришли правки: то же, что [userRefresh], но человека рядом может не быть, и чтение без нужды не дергать.
     * Книга как раз открывается - спросят еще раз из [opened]. */
    private fun fixesCame() = io.execute { main.post { book?.let { b -> io.execute {
        val e = store(this).get(b.uri.toString()); val v = Prefs(this).bookStamp()
        main.post { if (e != null && book === b && (e.edits != edits || e.skips != mute || v != voiced)) { voiced = v; reread(e) } }
    } } } }
    /** Чтение сносок включили или выключили: со следующего предложения. Выключили посреди сноски - она кончается сразу. */
    private fun userNotes() {
        val l = loop ?: return
        if (book == null) return
        awakeMark()
        if (playing && !prefs.footnotes) l.inNote?.let { userMove(it, afterNote = true) }
        l.notesChanged()
        push()   // на паузе слов не будет, а карточке сноски пора уйти
    }
    private fun reread(e: BookEntry) {
        edits = e.edits; toned = prefs.heard
        val turned = signs != e.signs; signs = e.signs
        mute = e.skips; revision++; push()   // страница показывает, что молчит и что исправлено
        val l = loop!!
        if (playing && l.waiting) timerStopped()   // вывод уже встал по таймеру, а onEnd еще в очереди: новое чтение его отменит
        val at = here()
        if (renewLoop()) { if (playing) { beat(); sounding = false; loop!!.play(at); player.refresh() } }   // на паузе начнет play
        else if (turned) l.notesChanged()   // звучащая фраза доигрывает
        else if (l.active) l.refresh()
        if (firing) { firing = false; fire() }   // новое чтение просьбу дочитать не помнит
    }

    /** uid системного интерфейса без номера пользователя: у второго пользователя телефона тот же остаток. null - не найден. */
    private val systemUi: Int? by lazy { try { packageManager.getApplicationInfo(SYSTEM_UI, 0).uid % PER_USER } catch (e: PackageManager.NameNotFoundException) { null } }
    private fun isShade(uid: Int) = uid >= 0 && uid % PER_USER == systemUi

    /** Есть ли назвавшийся шторкой с чужим uid. */
    @VisibleForTesting internal fun impostor(all: List<MediaSession.ControllerInfo>) = all.any { it.packageName == SYSTEM_UI && !isShade(it.uid) }

    private inner class Commands : MediaLibrarySession.Callback {
        /** Команды плеера и каталог с названием книги - только своему приложению и системному интерфейсу; играть, паузу и
         * кнопки шторки ([showButtons]) может любой контроллер: часы, машина. Имя пакета и isTrusted не проверка: имя и pid контроллер
         * media3 присылает о себе сам, от системы только uid. */
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val mine = controller.uid == Process.myUid() || isShade(controller.uid)
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                // без каталога система не предложит продолжить книгу после закрытия плеера; спрашивает она это, пока он еще работает
                // (заведенную до backCloses карточку она держит сама, пока ее не смахнут; проверено на Android 13)
                .setAvailableSessionCommands((if (mine && !prefs.backCloses && !prefs.otherCloses) MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS else MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS).buildUpon()
                    .apply { (if (mine) COMMANDS + BUTTONS else BUTTONS).forEach { add(SessionCommand(it, Bundle.EMPTY)) } }.build()).build()
        }

        /** Книга для карточки в шторке, когда плеер не поднят (после перезагрузки). Только запись из списка: саму книгу откроет
         * play, см. [playLater]. Список пуст - отказ, карточки не будет. Отказ и пока подключен кто-то, назвавшийся шторкой: ему
         * media3 дает каталог, не спрашивая [onConnect] (MediaSessionImpl.onConnectOnHandler), а кто спросил, не говорит. */
        override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (impostor(session.connectedControllers)) return Futures.immediateFailedFuture(SecurityException())
            val app = applicationContext
            return Futures.submit(Callable {
                val e = store(app).last() ?: throw NoSuchElementException()
                val about = MediaMetadata.Builder().setTitle(e.title)
                    .setArtist(prefs.shadeLine.mapNotNull { p -> when (p) { ShadePart.PERCENT -> BookRules.percent(e)?.let { app.getString(R.string.books_percent, it) }; ShadePart.AUTHOR -> e.author.ifBlank { null }; else -> null } }.joinToString(" · ").ifEmpty { app.getString(R.string.books_app) })
                    .setArtworkData(runCatching { BookFiles.art(app, Uri.parse(e.uri)).readBytes() }.getOrNull(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK).setIsBrowsable(false).setIsPlayable(true).build()
                MediaSession.MediaItemsWithStartPosition(listOf(MediaItem.Builder().setMediaId(e.uri).setMediaMetadata(about).build()), 0, 0)
            }, io)
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            val v = (if (args.containsKey(ARG)) args else customCommand.customExtras).getInt(ARG)
            when (customCommand.customAction) {
                TIMER -> userTimer(v)
                TIMER_ON -> if (timerSet == 0 || timerSet == PlayerRules.TO_MARK) userTimer(usual())
                TIMER_MORE -> userTimerMore(if (v > 0) v else prefs.timerMoreMin)   // часы шлют команду без аргумента
                CHAPTER -> userChapter(v)
                SEEK -> userSeek(v)
                SEEK_WORD -> userSeek(v, word = true)
                REFRESH -> return SettableFuture.create<SessionResult>().also { f -> userRefresh { f.set(SessionResult(SessionResult.RESULT_SUCCESS)) } }
                BACK -> userBack()
                AHEAD -> userAhead()
                REPEAT -> userRepeat(v.takeIf { args.containsKey(ARG) })
                WHERE -> userWhere()
                MARK -> userBookmark(v.takeIf { args.containsKey(ARG) })?.let { return it }
                else -> headset(HeadsetAct.entries.firstOrNull { DO + it.name == customCommand.customAction } ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** true - кнопка съедена. Удержание не дергает паузу туда-сюда (кроме перемотки). Play, который
         * колонка или машина шлет сама при подключении, чтение не запускает; кнопки уведомления и приложения приходят контроллером
         * media3, шторка Android 13+ не кнопкой, а командой play, их правило не касается. */
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            val legacy = controllerInfo.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION && controllerInfo.packageName != packageName
            // кнопки наушников и машины шлет сама система или ее Bluetooth, часы и чужие пульты - программы со своим uid
            val outside = legacy && controllerInfo.uid % PER_USER < Process.FIRST_APPLICATION_UID
            val act = if (outside) HeadsetKey.of(key.keyCode)?.let(prefs.headset::getValue) else null
            if (key.repeatCount > 0 && (key.keyCode != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD && key.keyCode != KeyEvent.KEYCODE_MEDIA_REWIND || act?.step == false)) return true
            if (act != null) { if (key.action == KeyEvent.ACTION_DOWN) { endTaps(); headset(act) }; return true }
            // "стоп" на наушниках и в машине - пауза: таймер, место и карточка остаются. Смахнули карточку - тот же код, но от нас самих
            if (key.keyCode == KeyEvent.KEYCODE_MEDIA_STOP && controllerInfo.packageName != packageName) {
                if (key.action == KeyEvent.ACTION_DOWN) userPause()
                return true
            }
            if (outside && key.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE && key.action == KeyEvent.ACTION_DOWN && stillAwake()) return true
            // "играть" и "пауза" одним кодом - единственная кнопка: нажатия подряд считаем сами
            fun pass() = outside && (key.keyCode == KeyEvent.KEYCODE_HEADSETHOOK || key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) && key.action == KeyEvent.ACTION_DOWN && tap(key.keyCode)
            if (!legacy || !playKey(intent) || wantsPlay) return pass()
            if (taps > 0 && pass()) return true   // первое нажатие уже пропустили: машина это или человек, второй раз не решаем
            if (PlayerButtonReceiver.overSpeech()) return true
            val at = if (book != null) pausedAt else store(this@PlayerService).last()?.pausedAt ?: 0
            val again = prefs.secondPress; val down = key.action == KeyEvent.ACTION_DOWN   // отпускание - не нажатие
            val pressed = pressedAt?.takeIf { again && down }?.let { clock() - it }
            if (down) pressedAt = clock()
            if (PlayerRules.buttonMayStart(PlayerRules.pausedFor(at, System.currentTimeMillis()), connectedAt?.let { clock() - it },
                    if (again) prefs.secondPressSec * 1000L else 10_000, pressed)) return pass()
            SileroTtsService.note("плеер: play от ${controllerInfo.packageName} сразу после подключения пропущен")
            return true
        }
    }

    // --- кнопки наушников ---

    /** Сколько раз подряд нажата единственная кнопка. media3 понимает только два нажатия и третье принимает за паузу. После каждого ждем
     * следующего: беспроводные - сколько ждала она, провод - дольше, [HOOK_WAIT]. */
    private var taps = 0
    private val tapped = Runnable {
        val key = HeadsetKey.taps(taps); taps = 0
        if (key != null) headset(prefs.headset.getValue(key)) else if (!stillAwake()) Util.handlePlayPauseButtonAction(session.player)
    }
    /** Пауза с наушников пришла, пока книга затихает: срок заново, следующее нажатие - уже пауза. */
    private fun stillAwake(): Boolean = PlayerRules.pressExtends(prefs.pressExtends, playing, prefs.timerWarning, warned).also { if (it) { awakeMark(); changed() } }
    private fun tap(code: Int): Boolean {
        main.removeCallbacks(tapped)
        if (++taps == HeadsetKey.TAPS) tapped.run() else main.postDelayed(tapped, if (code == KeyEvent.KEYCODE_HEADSETHOOK) HOOK_WAIT else ViewConfiguration.getDoubleTapTimeout().toLong())
        return true
    }
    /** Книга встала сама или сменилась, пока ждали второго нажатия: одно из них пустило бы ее опять, уже через динамик. */
    private fun dropTaps() { main.removeCallbacks(tapped); taps = 0 }
    /** Нажали другую кнопку: ждать нечего. */
    private fun endTaps() { if (taps > 0) { main.removeCallbacks(tapped); tapped.run() } }

    private fun headset(act: HeadsetAct) = when (act) {
        HeadsetAct.FORWARD -> userSkip(prefs.skipShort)
        HeadsetAct.BACK -> userSkip(-prefs.skipShort)
        HeadsetAct.PARA_FORWARD -> userPara(back = false)
        HeadsetAct.PARA_BACK -> userPara(back = true)
        HeadsetAct.LONG_FORWARD -> userSkip(prefs.skipLong, long = true)
        HeadsetAct.LONG_BACK -> userSkip(-prefs.skipLong, long = true)
        HeadsetAct.NEXT_CHAPTER -> userChapter(1)
        HeadsetAct.PREVIOUS_CHAPTER -> userChapter(-1)
        HeadsetAct.MARK -> { userBookmark(null, aloud = prefs.headsetMarkSound); Unit }
        // уже идет - срок заново, как от касания
        HeadsetAct.TIMER -> { if (timerSet == 0) userTimer(usual()) else { awakeMark(); changed() }; Haptics.tick(this) }
        HeadsetAct.TEMPO -> userTempo(nextTempo())
        HeadsetAct.WHERE -> userWhere()
        HeadsetAct.PAUSE -> userPause()
        HeadsetAct.NOTHING -> {}
    }

    // --- фокус ---

    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val focusListener = AudioManager.OnAudioFocusChangeListener(::onFocus)
    /** Система узнает запрос по слушателю, поэтому каждый раз новый. На паузу от подсказок она должна звать нас, а не убавлять звук сама. */
    @RequiresApi(26) private fun focusRequest() =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setWillPauseWhenDucked(prefs.navigatorPause)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(focusListener, main).build()

    /** Настройки звука рядом с чужим, с которыми просили фокус в последний раз. */
    private var asked: Pair<Boolean, Boolean>? = null
    private fun beside() = prefs.withMusic to prefs.navigatorPause

    /** Можно ли начать. С "Играть вместе с музыкой" фокуса не просим, а звонок видим сами. */
    @Suppress("DEPRECATION")
    private fun requestFocus(): Boolean {
        asked = beside()
        if (prefs.withMusic) {
            if (PlayerRules.inCall(testMode ?: audio.mode)) return false   // пауза уже от звонка - его конца ждем по-прежнему
            abandonFocus(); watchCalls(true)
            // звонок мог начаться, пока не слушали
            if (PlayerRules.inCall(testMode ?: audio.mode)) { if (!focusPaused) watchCalls(false); return false }
            return true
        }
        watchCalls(false)
        return testFocus?.invoke() ?: (testMute || AudioManager.AUDIOFOCUS_REQUEST_GRANTED ==
            if (Build.VERSION.SDK_INT >= 26) audio.requestAudioFocus(focusRequest())
            else audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN))
    }

    /** Звонок без фокуса виден только по режиму звука. С Android 12 о смене говорит система, раньше - вопрос раз в секунду. */
    private var calls = false
    private fun watchCalls(on: Boolean) {
        if (on == calls) return
        calls = on; main.removeCallbacks(askMode)
        if (Build.VERSION.SDK_INT < 31) { if (on) main.postDelayed(askMode, MODE_MS) }
        else if (on) audio.addOnModeChangedListener(mainExecutor, modeListener) else audio.removeOnModeChangedListener(modeListener)
    }
    @get:RequiresApi(31) private val modeListener by lazy { AudioManager.OnModeChangedListener(::onMode) }
    private val askMode = object : Runnable { override fun run() { onMode(audio.mode); if (calls) main.postDelayed(this, MODE_MS) } }
    /** Решения те же, что у потери и возврата фокуса. */
    private fun onMode(mode: Int) {
        if (calls) if (PlayerRules.inCall(mode)) onFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) else if (focusPaused) onFocus(AudioManager.AUDIOFOCUS_GAIN)
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        watchCalls(false)
        if (testMute) return
        if (Build.VERSION.SDK_INT >= 26) audio.abandonAudioFocusRequest(focusRequest()) else audio.abandonAudioFocus(focusListener)
    }

    private fun onFocus(change: Int) {
        when (PlayerRules.onFocus(change, playing, firing, focusPaused, prefs.navigatorPause, prefs.callResume)) {
            PlayerRules.Focus.DUCK -> { duck = prefs.duckPercent / 100f; loop?.volume = volume() }
            PlayerRules.Focus.UNDUCK -> unduck()
            // паузу уже нажали, ждали второго нажатия: после чужого звука не продолжать
            PlayerRules.Focus.PAUSE -> { halt(byFocus = taps == 0); changed() }
            // время таймера могло выйти за время звонка, а процессор спал и тика не было
            PlayerRules.Focus.RESUME -> { timer.tick(); if (focusPaused) play(user = false) }
            PlayerRules.Focus.STOP -> { pause(); if (change == AudioManager.AUDIOFOCUS_LOSS) otherPlays() }
            PlayerRules.Focus.TIMER_STOP -> timerStopped(shake = false)
            PlayerRules.Focus.NONE -> {}
        }
    }

    /** Заиграл другой плеер: уйти, если так настроено ([PlayerPrefs.otherCloses]). */
    private fun otherPlays() { if (prefs.otherCloses && !prefs.withMusic && !telling && SoundTrial.loud == null && shakeFrom == null) release.run() }
    /** На паузе фокуса у книги нет, и о чужой музыке говорит только список играющих. Короче двух секунд - не музыка; за это же
     * время из списка уходит и своя затихшая дорожка. Чья она, система не говорит. До Android 8 списка нет. */
    private val others: Any? = if (Build.VERSION.SDK_INT < 26) null else object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            val on = configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }
            if (on == otherSeen) return
            otherSeen = on; main.removeCallbacks(stillOther)
            if (on) main.postDelayed(stillOther, 2000)
        }
    }
    private var otherSeen = false
    private val stillOther = Runnable { otherPlays() }

    /** Приглушение снять. Не только по AUDIOFOCUS_GAIN: он приходит не всегда, и книга осталась бы тихой. */
    private fun unduck() { duck = 1f; loop?.volume = volume() }

    private fun volume() = duck * faded * if (testMute) TEST_GAIN else 1f

    // --- уведомление и экран ---

    /** Остаток таймера; на паузе стоит. */
    private fun leftMs() = if (listening) timer.remainingMs else timerLeft
    /** Минут до сна в строке шторки, 0 - таймера в минутах нет. */
    private fun sleepMin() = if (timerSet > 0) ReaderRules.minutes(leftMs()).coerceAtLeast(1) else 0

    /** Вторая строка шторки: "сон через 24 мин · 43 % · Автор · Глава", что из этого - [PlayerPrefs.shadeLine]. Продолжение серии
     * есть всегда: это предложение, а не сведения. */
    private fun line(): String {
        val doc = book!!.doc; val at = if (ended) doc.length else position
        val sleep = if (timerSet == PlayerRules.TO_MARK) getString(R.string.player_sleep_mark) else if (timerSet < 0) { if (chaptersLeft == 1) getString(R.string.player_sleep_chapter) else resources.getQuantityString(R.plurals.player_sleep_chapters, chaptersLeft, chaptersLeft) } else sleepMin().takeIf { it > 0 }?.let { getString(R.string.player_sleep, it) }
        return (listOf(offer()) + prefs.shadeLine.map {
            when (it) {
                ShadePart.SLEEP -> sleep
                ShadePart.PERCENT -> getString(R.string.books_percent, ReaderRules.percent(at, doc.length))
                ShadePart.LEFT -> hours(ReaderRules.leftMin(timeLeft(at, doc.length))).ifEmpty { null }?.let { t -> getString(if (entry.queue.isEmpty()) R.string.reader_left_book else R.string.reader_left_file, t) }
                ShadePart.AUTHOR -> doc.author
                ShadePart.CHAPTER -> doc.chapters[chapter].title
                ShadePart.SAY -> if (ended) null else said()
            }
        }).filterNot { it.isNullOrBlank() }.joinToString(" · ")
    }

    /** Предложение ([s] - по умолчанию то, которое звучит) словами книги. */
    private fun said(s: IntRange? = sentence): String? = s?.let { book!!.doc.run { paraAt(s.first).let { (c, p) -> chapters[c].paras[p] } }.run { text.substring((s.first - start).coerceIn(0, text.length), (s.last + 1 - start).coerceIn(0, text.length)).trim() } }

    /** Что показано в уведомлении с текстом; null - его нет. */
    private var told: Pair<IntRange, Boolean>? = null

    /** Уведомление с читаемым текстом ([PlayerPrefs.sayNote]). Появляется с началом чтения, на паузе остается: ее и ставят, чтобы
     * дочитать. Без экрана стоит, на включении его догоняет [changed]. */
    private fun tellSaid() {
        val nm = getSystemService(NotificationManager::class.java)
        val s = sentence.takeIf { prefs.sayNote && book != null && !stopped && !ended && (playing || told != null) }
        if (s == null) { if (told != null) nm.cancel(SAID_ID); told = null; return }
        if (!screenOn || told == s to playing) return
        val now = said(s)?.ifBlank { null } ?: return   // картинка без подписи: остается прежнее
        told = s to playing
        val before = loop!!.skipFrom(s.first, -1).takeIf { it < s.first }?.let { said(loop!!.sentenceAt(it)) }.orEmpty()
        val both = SpannableStringBuilder().apply {
            if (before.isNotBlank()) append(SaidText.before(before)).append("\n")
            append(SaidText.now(now), StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // LOW прятало его под чужие уведомления; звука и вибрации нет
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(SAID_CHANNEL, getString(R.string.ps_say_note), NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
        fun view(text: CharSequence, lines: Int) = RemoteViews(packageName, R.layout.note_said).apply { setTextViewText(R.id.said, text); setInt(R.id.said, "setMaxLines", lines) }
        val n = NotificationCompat.Builder(this, SAID_CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(metadata.title).setContentText(now)   // часам и прошивкам, которые свой вид не показывают
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(view(SaidText.now(now), 2)).setCustomBigContentView(view(both, 12))
            .addAction(0, getString(R.string.reader_retry), PendingIntent.getService(this, 0, Intent(this, PlayerService::class.java).setAction(REPEAT), PendingIntent.FLAG_IMMUTABLE))
            .setContentIntent(session.sessionActivity).setOngoing(playing).setOnlyAlertOnce(true).setShowWhen(false).setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
        nm.notify(SAID_ID, n)
    }

    private fun offer() = offered?.say

    /** Книга (или ее глава, [PlayerPrefs.barChapter]) для системы: длительность и место, мс в нынешнем темпе; null - не открыта. */
    internal fun bar(): Pair<Long, Long>? = book?.doc?.let { doc ->
        val (from, to) = if (prefs.barChapter) Chapters.span(doc, position) else 0 to doc.length
        val at = bar.place((if (ended) to else position.coerceAtLeast(from)) - from, to - from, speed.perMin, speed.tempo,
            wantsPlay && playbackState == Player.STATE_READY, SystemClock.elapsedRealtime())
        bar.durationMs to at
    }

    private var toldMin = 0
    private var toldAt = 0L
    /** Чтение идет само: строка меняется вместе с минутой таймера, а без него не чаще раза в минуту - с нею в систему уходит и
     * картинка. Место на полосе поправляется, если разошлось ([ShadeBar]). */
    private fun retell() {
        if (book != null && (sleepMin() != toldMin || clock() - toldAt >= 60_000 && line() != metadata.artist)) describe() else player.refresh()
    }

    private fun describe() {
        val doc = book!!.doc
        toldMin = sleepMin(); toldAt = clock()
        val title = doc.title.ifBlank { getString(R.string.player_no_title) }
        val ch = doc.chapters[chapter].title
        metadata = MediaMetadata.Builder().setTitle(title).setAlbumTitle(ch.ifBlank { title })
            .setArtist(line())
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK).setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
        player.refresh()
    }

    /** Картинка сессии: последняя пройденная иллюстрация или обложка. JPEG до 512 px, иначе не пролезет в binder. */
    private fun loadArt() {
        val b = book!!
        val ref = image.takeIf { prefs.illustrationArtwork }
        val key = ref?.key ?: ""
        if (key == artKey) return
        artKey = key
        val file = BookFiles.art(this, b.uri)
        io.execute {
            val jpeg = try {
                val pic = ref?.let { b.images?.decode(it, ART_PX, ART_PX) } ?: b.doc.cover?.let { BookImages.decode(it, ART_PX, ART_PX) }
                pic?.let(BookImages::jpeg)
            } catch (e: OutOfMemoryError) { null }
            val tmp = File("$file.tmp")
            if (jpeg == null || !runCatching { tmp.writeBytes(jpeg); tmp.renameTo(file) }.getOrDefault(false)) file.delete()   // не вышло - карточка без картинки
            tmp.delete()
            main.post { if (book === b && artKey == key) { art = jpeg; describe() } }
        }
    }

    /** Состояние сменилось: контроллерам media3 и экрану книги. */
    private fun changed() { if (book != null && line() != metadata.artist) describe() else player.refresh(); tellSaid(); showButtons(); push(); keepLoading() }

    /** Книгу открывают, чтобы играть: до начала чтения процессор не спит. */
    private fun keepLoading() {
        val want = playWhenLoaded || reopening?.play == true
        if (want != loadLock.isHeld) { if (want) loadLock.acquire(LOAD_MS) else loadLock.release() }
    }

    /** Первая минута после остановки таймером вышла: "играть" теперь ведет к отметке. */
    private val minute = Runnable { push() }

    private fun push() {
        main.removeCallbacks(minute)
        val just = !playing && justStopped(wall())
        if (just) main.postDelayed(minute, PlayerRules.JUST_MS + 1 - (wall() - pausedAt))
        val s = if (self == null || book == null) LiveState(null, 0, 0, null, 0, wantsPlay && self != null, prefs.tempo)
            else LiveState(bookUri.toString(), position, wordEnd, sentence, chapter, playing, prefs.tempo,
                if (timerSet == PlayerRules.TO_MARK) timerSet.toLong() else if (timerSet < 0) -chaptersLeft.toLong() else if (timerSet == 0) 0 else leftMs(), slept, image,
                back, skipped, trouble ?: Trouble.OTHER_VOICE.takeIf { loop?.otherVoice != null }, killed, speed.perMin,
                asleep = !playing && fromAsleep && slept != null && !just, voice = loop?.otherVoice,
                touch = if (marks.lastOrNull()?.stir == true) marks.lastOrNull { !it.stir }?.offset else slept?.first, ahead = ahead, next = offer(),
                timerAt = timerAt?.offset?.takeIf { timerSet != 0 || slept != null || stoppedByTimer })
        val began = playing && !state.playing
        state = s
        if (began) AheadMaker.giveWay()
        if (watchers.isNotEmpty()) killed = null
        watchers.toList().forEach { it.onState(s) }
    }

    /** Экран погас: вывод спит дольше, а слова никому не нужны; включился - показать, где мы. */
    private val system = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                    screenOn = intent.action == Intent.ACTION_SCREEN_ON
                    loop?.screenOn = screenOn
                    if (screenOn) main.removeCallbacks(pastImage) else if (atImage) leaveImage()
                    if (screenOn) changed()   // без экрана строка шторки стояла
                }
                // наушники выдернули или сели: и во время звонка продолжать в динамик незачем
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> if (firing) timerStopped(shake = false) else if (shakeFrom != null) shakeExpired.run() else pause()
                // клавиша громкости - касание: экран при этом может быть погашен, а телефон в кармане
                VOLUME_CHANGED -> if (playing && timerSet != 0 && intent.getIntExtra(VOLUME_STREAM, -1) == AudioManager.STREAM_MUSIC &&
                    PlayerRules.volumeKey(intent.getIntExtra(VOLUME_WAS, 0), intent.getIntExtra(VOLUME_NOW, 0), connectedAt?.let { clock() - it })) touched(prefs.timerVolume)
            }
        }
    }

    private fun hold(on: Boolean) {
        holdForeground = on
        main.removeCallbacks(release)
        if (!stopped) main.postDelayed(release, testHoldMs ?: (prefs.holdMinutes * 60_000L))
    }
    /** Срок без чтения вышел или через движок заговорила чужая программа ([SileroTtsService.onOtherReads]): сервиса не
     * остается, и сессии тоже, дальше кнопку берет PlayerButtonReceiver. Уходить надо до ее первого звука: позже кнопка уже
     * у нас, и читалке система ее сама не вернет. Звонок бывает длиннее: без сервиса возврат фокуса слушать некому.
     * Открытый экран сервис держит, и дочитанная книга на нем по-прежнему начнется сначала. */
    private val release = Runnable { if (shakeFrom != null) hold(holdForeground) /* сначала дождаться встряхивания */ else if (!wantsPlay && !focusPaused && !stopped) { val e = ended; stop(); ended = e; left = true } }
    /** Ушли сами, а не по команде: таймер сна вернется с этой книгой ([leftTimer]). */
    private var left = false

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) =
        super.onUpdateNotification(session, startInForegroundRequired || holdForeground)

    /** false: на передний план не пустили, без него система чтение оборвет. */
    private fun showTemporary(): Boolean {
        val n: Notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(metadata.title ?: getString(R.string.player_opening)).setContentIntent(session.sessionActivity).setSilent(true).build()
        return try {
            testForeground?.invoke()
            ServiceCompat.startForeground(this, NOTIFICATION_ID, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            true
        } catch (e: RuntimeException) { SileroTtsService.note("плеер: startForeground не дали: ${e.javaClass.simpleName}"); false }
    }

    /** Картинка сразу, а не в фоне: дождавшись ее, media3 обновляет уведомление мимо [onUpdateNotification] и снимает на
     * паузе передний план. Она не больше 512 px, это миллисекунды и один раз на картинку. */
    private object ArtLoader : BitmapLoader {
        override fun supportsMimeType(mimeType: String) = true
        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
            BitmapFactory.decodeByteArray(data, 0, data.size)?.let { Futures.immediateFuture(it) } ?: Futures.immediateFailedFuture(IllegalArgumentException("не картинка"))
        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = Futures.immediateFailedFuture(UnsupportedOperationException())
    }

    /** Уведомление media3 (на Android до 13; дальше кнопки рисует система) с подписями для экранного чтеца. */
    private inner class Notifications : DefaultMediaNotificationProvider(this, { NOTIFICATION_ID }, CHANNEL, R.string.player_channel) {
        init { setSmallIcon(R.drawable.ic_notification) }
        override fun getMediaButtons(session: MediaSession, playerCommands: Player.Commands, mediaButtonPreferences: ImmutableList<CommandButton>, showPauseButton: Boolean): ImmutableList<CommandButton> {
            fun button(icon: Int, command: Int, name: String) = CommandButton.Builder(icon).setPlayerCommand(command).setDisplayName(name).build()
            val n = prefs.skipShort
            return ImmutableList.builder<CommandButton>()
                .add(button(CommandButton.ICON_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS, resources.getQuantityString(R.plurals.player_back, n, n)))
                .add(if (showPauseButton) button(CommandButton.ICON_PAUSE, Player.COMMAND_PLAY_PAUSE, getString(R.string.player_pause))
                    else button(CommandButton.ICON_PLAY, Player.COMMAND_PLAY_PAUSE, getString(R.string.player_play)))
                .add(button(CommandButton.ICON_NEXT, Player.COMMAND_SEEK_TO_NEXT, resources.getQuantityString(R.plurals.player_forward, n, n)))
                .addAll(mediaButtonPreferences).build()
        }
    }

    // --- место в списке книг ---

    /** [wait]: процесс могут убить сразу после возврата. Убирая книгу из списка, ее сначала закрывают ([remove]): запись открытой
     * заводится снова. */
    private fun save(wait: Boolean = false) {
        if (book == null) return
        val now = wall()
        val at = position; val marks = marks; val slept = slept; val byTimer = stoppedByTimer; val again = timerBack; val on = playing; val anchor = anchorAt(at)
        // во время чтения - последний раз, когда точно читали: убитый процесс паузу записать не успеет
        if (on) readNow()
        beat(); val more = heard; heard = 0
        val paused = if (on) now else pausedAt; val read = readAt
        // более позднее время в записи - от страницы, которую листали глазами, или с телефона, чьи часы спешат: место все равно новее
        val job = write(share = !on) { it.copy(position = at, pausedAt = paused, readAt = maxOf(if (on) it.readAt + 1 else it.readAt, read), marks = marks, slept = slept, stoppedByTimer = byTimer, timer = again, playing = on, anchor = anchor ?: it.anchor, heardMs = it.heardMs + more) }
        if (wait) try { job.get(2, TimeUnit.SECONDS) } catch (e: Exception) { Log.e(SileroModels.TAG, "плеер: место не записано вовремя", e) }
    }

    /** Поменять запись открытой книги на потоке файлов ([PlayerRules.change]). [share] - и рассказать другим телефонам. */
    private fun write(share: Boolean = false, change: (BookEntry) -> BookEntry): Future<*> {
        val e = entry; val b = book; val store = store(this); val app = applicationContext
        return io.submit { try { var all = e.bookmarks; store.update(e) { change(it).also { n -> all = n.bookmarks } }; note(b, all); written(); if (share) PlacesFolder.push(app) } catch (x: Exception) { Log.e(SileroModels.TAG, "плеер: место не записано", x); notWritten(app, x) } }
    }

    companion object {
        /** Команды сессии сверх обычных media3; значение - Int [ARG]. */
        const val CHAPTER = "ru.kost.ruvoice.CHAPTER"   // +1/-1
        const val SEEK = "ru.kost.ruvoice.SEEK"         // место в книге
        const val SEEK_WORD = "ru.kost.ruvoice.SEEK_WORD"   // то же, но читать прямо с этого слова, а не с начала предложения
        const val REFRESH = "ru.kost.ruvoice.REFRESH"   // правки, голос или частота сменились
        const val TIMER = "ru.kost.ruvoice.TIMER"       // минуты, 0 выключить, -1 до конца главы, -2 следующей, TO_MARK до закладки
        const val TIMER_MORE = "ru.kost.ruvoice.TIMER_MORE"   // еще минут к идущему таймеру; если он по главам - еще главу
        const val TIMER_ON = "ru.kost.ruvoice.TIMER_ON"       // на прежний срок, если не заведен
        const val BACK = "ru.kost.ruvoice.BACK"         // к LiveState.back, без значения
        const val AHEAD = "ru.kost.ruvoice.AHEAD"       // к LiveState.ahead, без значения
        const val REPEAT = "ru.kost.ruvoice.REPEAT"     // место предложения; без значения - звучащее
        const val WHERE = "ru.kost.ruvoice.WHERE"       // "Где я" голосом книги, без значения
        const val MARK = "ru.kost.ruvoice.MARK"        // закладка; место на странице, без значения - звучащее предложение; ответ - место закладки, когда она записана
        /** Действия кнопок шторки и экрана книги, у которых своей команды нет: дальше имя [HeadsetAct]. Часы шлют команду без значения, поэтому действие в имени. */
        const val DO = "ru.kost.ruvoice.DO_"
        const val ARG = "value"
        /** В отказе [MARK]: память телефона заполнена. */
        const val FULL = "full"
        private val COMMANDS = listOf(CHAPTER, SEEK, SEEK_WORD, REFRESH, TIMER, BACK, AHEAD, REPEAT, WHERE, DO + HeadsetAct.PARA_FORWARD, DO + HeadsetAct.PARA_BACK)
        /** Есть кнопками у любого контроллера. */
        private val BUTTONS = listOf(MARK, TIMER_MORE, TIMER_ON) + HeadsetAct.SHADE.map { DO + it.name }
        /** Скрытые AudioManager.VOLUME_CHANGED_ACTION и его поля: другого следа у клавиши громкости при погашенном экране нет. */
        private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val VOLUME_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val VOLUME_NOW = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val VOLUME_WAS = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        /** Прыжки ближе друг к другу - одна серия. */
        private const val JUMPS_MS = 10_000L
        private const val ART_PX = 512

        private const val SYSTEM_UI = "com.android.systemui"
        /** Столько uid у каждого пользователя телефона (UserHandle.PER_USER_RANGE). */
        private const val PER_USER = 100_000
        /** Провод отдает нажатие, когда кнопку уже отпустили: второе приходит позже на все время, что ее держали. Замерено до 480 мс. */
        private const val HOOK_WAIT = 550L
        private const val CHANNEL = "player"
        private const val NOTIFICATION_ID = 2
        private const val FAILED_ID = 3
        private const val SAID_CHANNEL = "saying"
        @VisibleForTesting internal const val SAID_ID = 21
        /** Столько недоборов за такое время - телефон не успевает. */
        private const val SLOW_COUNT = 3
        private const val SLOW_MS = 2 * 60_000L
        private const val TICK_MS = 10_000L
        /** Сколько еще стоять на картинке, когда экран погас. */
        private const val IMAGE_MS = 10_000L
        private const val MODE_MS = 1000L
        /** Сколько прочитано вслух, пока жив процесс. */
        @Volatile var listenedMs = 0L; private set
        /** Вечерний таймер не должен остановить книгу утром. */
        private const val LEFT_TIMER_MS = 60 * 60_000L
        private const val LOAD_MS = 5 * 60_000L
        private const val IDLE_CHECK_MS = 2_000L
        /** Правки настроек RuVoice пишутся подряд: столько тишины, и они считаются законченными. */
        private const val SETTLE_MS = 150L
        /** [open]: запуск обычный, уведомление не обещано. */
        private const val OPEN = "ru.kost.ruvoice.OPEN"

        private val io = Executors.newSingleThreadExecutor { Thread(it, "player-io") }
        /** Чтение книг: файл из облака отдает чужая программа, и она может молчать минутами. Место и закладки ([io]) ее не ждут, другая книга тоже. */
        private val loads = Executors.newCachedThreadPool { Thread(it, "player-load") }
        private var self: PlayerService? = null
        /** Таймер ушедшего сервиса ([left]): книга, на сколько заведен, остаток. До открытия книги, на диск не идет. */
        private var leftTimer: Triple<Uri?, Int, Long>? = null
        private var leftAt = 0L
        /** Ждет onStartCommand. Не в Intent: сервис открыт наружу, чужое приложение не должно подсовывать нам пути. */
        @Volatile private var pending: Request? = null
        private val watchers = ArrayList<Watcher>()
        @Volatile private var state = LiveState(null, 0, 0, null, 0, false, 1f)

        /** Для записи в файл ([BookRecorder]), с любого потока: книгу читают или вот-вот начнут; книга открыта. */
        val reading: Boolean get() = state.playing
        val opened: Boolean get() = state.uri != null
        /** Какая открыта, с любого потока. */
        val openUri: String? get() = state.uri
        /** Она же или та, что еще открывается: запись о ней уже могла быть прочитана, и чужое место, вписанное сейчас, плеер затер бы своим. */
        @Volatile var heldUri: String? = null; private set
        /** Ее место, с любого потока. */
        val openAt: Int get() = state.offset
        /** Книга [uri], если открыта она. Главный поток. */
        fun doc(uri: String): BookDoc? = self?.book?.takeIf { it.uri.toString() == uri }?.doc

        /** Открыть книгу: [fromOffset] null - с сохраненного места; [play] false - только открыть. Ошибка придет
         * контроллеру как Player.playerError, она же - [failure]. [pick] - какую книгу открыть из архива [uri] ([BookChoice]). */
        fun open(ctx: Context, uri: Uri, fromOffset: Int?, play: Boolean, pick: String? = null) {
            dropPack()
            pending = Request(uri, fromOffset, play, pick = pick)
            try { ctx.startService(Intent(ctx, PlayerService::class.java).setAction(OPEN)) }
            catch (e: IllegalStateException) { pending = null; SileroTtsService.note("плеер: сервис из фона не поднять") }
        }

        /** Слушать дальше без экрана книги: открытую, а нет ее - [last]. С экрана, хоть бы и прозрачного: из фона звук не дадут. Главный поток. */
        fun listen(ctx: Context, last: Uri) { self?.userPlay() ?: open(ctx, last, null, play = true) }

        /** Открытая книга, одна на процесс. Главный поток. */
        val doc: BookDoc? get() = self?.book?.doc
        /** Картинки открытой книги; закрываются вместе с ней. */
        val images: BookImageSource? get() = self?.book?.images
        /** Почему не открылась книга [uri]: контроллеру media3 исключение приходит без полей. Главный поток. */
        fun failure(uri: Uri?): Throwable? = self?.takeIf { uri != null && it.bookUri == uri }?.error?.cause
        /** Следующий файл пачки не открылся: причина и название в тексте ошибки плеера. Главный поток. */
        val stuck: Boolean get() = self?.run { queued != null && error != null } ?: false
        /** Файл открытой книги испорчен, и об этом еще не сказано: true один раз. Главный поток. */
        fun tellDamaged(): Boolean = self?.book?.run { damaged.also { damaged = false } } ?: false
        /** Скольких глав из скольких нет в файле открытой книги, если об этом еще не сказано: один раз. Главный поток. */
        fun tellGap(): Pair<Int, Int>? = self?.book?.run { gap.also { gap = null } }
        /** Файл открытой книги обновился, место перенесено, и об этом еще не сказано: true один раз. Главный поток. */
        fun tellUpdated(): Boolean = self?.book?.run { updated.also { updated = false } } ?: false

        /** Список книг не записывается: почему, строкой; [told] - уже сказано. */
        private class Unsaved(val text: Int) { var told = false }
        /** null - записывается. */
        @Volatile private var unsaved: Unsaved? = null
        private fun written() { unsaved = null }
        private fun notWritten(ctx: Context, e: Throwable) {
            if (unsaved != null) return
            unsaved = Unsaved(if (full(ctx, e)) R.string.player_unsaved_full else R.string.player_unsaved)
            onMain { self?.push() }
        }
        @VisibleForTesting internal var fullForTest = false
        internal fun full(ctx: Context, e: Throwable) = fullForTest || ctx.filesDir.usableSpace < 1 shl 20 || e.message?.contains("ENOSPC") == true
        /** Место и закладки не сохраняются, и об этом еще не сказано: почему. До первой удачной записи - один раз. Главный поток. */
        fun tellUnsaved(): Int? = unsaved?.takeIf { !it.told }?.run { told = true; text }

        fun store(ctx: Context) = BookStore(storeFileForTest ?: File(ctx.filesDir, "books.json"), PlayerPrefs(ctx).keepBooks)

        /** Закрыть книгу, если открыта одна из [uris]: место записывается, остальное цело. */
        fun close(uris: Collection<Uri>) = onMain { self?.takeIf { it.bookUri in uris }?.let { it.closeBook(); it.changed() } }

        /** Убрать книгу из списка вместе с ее копией; открытая закрывается. */
        fun remove(ctx: Context, uri: Uri) = remove(ctx, listOf(uri)) {}
        /** То же с несколькими. [done] - на главном потоке. */
        fun remove(ctx: Context, uris: Collection<Uri>, done: (Result<Unit>) -> Unit) = onMain {
            close(uris)   // раньше, чем io: закрываясь, книга пишет свое место
            val app = ctx.applicationContext; val store = store(app); val ids = uris.mapTo(HashSet()) { "$it" }
            io.execute {
                val r = runCatching {
                    val ahead = Ahead.root(app); fun forget() = ids.forEach { Ahead.forget(ahead, it) }
                    // сначала список: не записался - файлы целы. Диск полон - место дают звук впрок и кэш, потом копии книг; свой текст
                    // короткий и другого такого нет, он ждет записи списка
                    val free = listOf({ uris.forEach { BookFiles.dropCache(app, it) }; forget() },
                        { uris.forEach { if (it.scheme == "file" && !OwnText.mine("$it")) BookFiles.delete(app, it) } }).iterator()
                    while (true) try { store.remove(ids); break } catch (e: Exception) { if (!full(app, e) || !free.hasNext()) throw e; free.next()() }
                    uris.forEach { BookFiles.delete(app, it) }
                    forget()   // пока книга была в списке, звук впрок мог начаться заново
                }.onFailure { Log.e(SileroModels.TAG, "плеер: книга не убрана из списка", it) }
                onMain { done(r) }
            }
        }

        /** Начать книгу сначала ([PlayerRules.restart]); открытая закрывается, как у [remove]: ее место плеер держит у себя.
         * [done] на главном потоке, когда запись сменилась. */
        fun restart(ctx: Context, uri: Uri, done: (Result<Unit>) -> Unit) = onMain {
            self?.takeIf { it.bookUri == uri }?.let { it.closeBook(); it.changed() }
            val store = store(ctx.applicationContext)
            io.execute { val r = runCatching { store.update(uri.toString()) { PlayerRules.restart(it, System.currentTimeMillis()) } }; onMain { done(r) } }
        }

        /** Влить места и закладки из файла [f], с [settings] - и настройки из него. Открытая книга сперва записывает свое место;
         * если ее запись от файла сменится, книга закрывается, и экран откроет ее заново. Настройки - когда список книг записан.
         * [done] на главном потоке: сколько записей добавилось и сменилось. */
        fun merge(ctx: Context, f: BooksFile, settings: Boolean, done: (Result<Int>) -> Unit) = onMain {
            val app = ctx.applicationContext; val store = store(app)
            self?.save()
            io.execute {
                val touched = store.touched(f.books)
                onMain {
                    // книга, которая еще открывается, могла прочесть прежнюю запись. Открытая позже этой строки прочтет уже новую
                    self?.run { val open = book; if (bookUri != null && (open == null || open.uri.toString() in touched)) { closeBook(); changed() } }
                    io.execute {
                        val r = runCatching { store.merge(f.books) }
                        onMain {
                            if (settings && r.isSuccess) {
                                f.applyPrefs(app, tempo = self?.book == null)
                                AheadJob.changed(app)
                                if (self?.book != null) { refresh(); prefsChanged() }
                            }
                            done(r)
                        }
                    }
                }
            }
        }

        /** Настройки плеера из общего файла настроек. */
        fun restore(ctx: Context, o: org.json.JSONObject) = onMain {
            BooksFile.restore(ctx.applicationContext, o, tempo = self?.book == null)
            AheadJob.changed(ctx.applicationContext)
            if (self?.book != null) { refresh(); prefsChanged() }
        }

        /** Положить текст в список книг под названием [title]: load() берет название из записи. [done] - на главном потоке:
         * uri и откуда читать (null - с сохраненного места, дочитанный раньше - с начала). На том же потоке, что [remove]
         * и уборка времянок; книга, которую еще открывают, уступает: ее разбор держал бы текст в очереди. Главный поток. */
        fun addText(ctx: Context, text: String, title: String, done: (Result<Pair<Uri, Int?>>) -> Unit) {
            pending = null; dropPack()
            self?.run { if (book == null && bookUri != null && error == null) { closeBook(); changed() } }
            val app = ctx.applicationContext; val store = store(app)
            io.execute {
                val r = runCatching {
                    val uri = BookFiles.addText(app, text); val now = System.currentTimeMillis()
                    val old = store.get(uri.toString()); val again = old != null && BookRules.finished(old)
                    if (old == null) store.put(BookEntry(uri.toString(), title, "", 0, now, emptyList(), null, false, emptyList(), content = BookFiles.content(app, uri)))
                    else store.update(uri.toString()) { if (again) it.copy(openedAt = now, position = 0, pausedAt = 0, view = -1, finishedAt = 0, readAt = PlayerRules.again(it, now)) else it.copy(openedAt = now) }
                    uri to if (again) 0 else null
                }
                onMain { done(r) }
            }
        }

        /** [first] - что открыть; [over] файлов не вошло, [failed] не прочиталось. */
        class Added(val first: Uri, val over: Int, val failed: Int)

        /** Пачка, файлы которой читаются. Поток у каждой свой: облачный файл может не отдаваться минутами или никогда. */
        private class Pack(val done: (Result<Added>) -> Unit) { @Volatile var off = false; var thread: Thread? = null }
        @Volatile private var pack: Pack? = null
        /** Что пачки этого процесса взяли (права, копии), и оно еще не в списке; здесь же замок уборки. Убирает последняя: у
         * отмененной и новой файлы могут быть общие. */
        private val taken = HashSet<String>()
        /** Просят другую книгу: пачку не добавлять. */
        private fun dropPack() = onMain { pack?.let { pack = null; it.off = true; it.thread?.interrupt(); it.done(Result.failure(InterruptedException())) } }

        /** Добавить в список книг пачку файлов, которые читаются подряд; книги не разбираются. [done] - на главном потоке;
         * InterruptedException - раньше попросили другую книгу. Книга, которую еще открывают, уступает, как у [addText]. Главный поток. */
        fun addAll(ctx: Context, uris: List<Uri>, done: (Result<Added>) -> Unit) {
            pending = null; dropPack()
            self?.run { if (book == null && bookUri != null && error == null) { closeBook(); changed() } else save() }
            val app = ctx.applicationContext; val store = store(app)
            val p = Pack(done); pack = p
            p.thread = thread(name = "player-pack") {
                synchronized(taken) {}   // уборка отмененной уже идет - дождаться; следующая увидит эту пачку и уступит
                val held = BookFiles.held(app); val kept = ArrayList<PlayerRules.Picked>()
                fun took(uri: String) { if (uri !in held) synchronized(taken) { taken += uri } }
                val read = runCatching {
                    val files = uris.map { it to BookFiles.name(app, it) }.sortedWith(compareBy(PlayerRules.naturalOrder) { it.second })
                    val take = files.take(PlayerRules.MAX_QUEUE)
                    for ((uri, name) in take) if (!p.off) try { kept += BookFiles.keep(app, uri, name, ::took) }
                        catch (e: Exception) { SileroTtsService.note("плеер: файл пачки: ${e.javaClass.simpleName}") }
                    // не прочитался ни один - почему, скажет открытие первого
                    Added(kept.firstOrNull()?.let { Uri.parse(it.uri) } ?: files.first().first, files.size - take.size, take.size - kept.size)
                }
                io.execute {
                    val before = store.all().map { it.uri }
                    val r = read.mapCatching { a -> if (kept.isNotEmpty() && !p.off) store.edit { PlayerRules.addQueue(it, kept, System.currentTimeMillis()) }; a }
                    val listed = store.all().mapTo(HashSet()) { it.uri }
                    val gone = before.filter { it !in listed }   // эти книги теперь под другим uri
                    gone.forEach { BookFiles.delete(app, Uri.parse(it)) }
                    // не вошло в список: второй такой же файл, отмена, список не записался
                    synchronized(taken) { if (pack.let { it == null || it === p }) { (taken - listed).forEach { BookFiles.delete(app, Uri.parse(it)) }; taken.clear() } }
                    onMain {
                        self?.run { if (bookUri?.toString() in gone) { closeBook(); changed() } }   // иначе место писалось бы по прежнему uri
                        if (pack === p) { pack = null; done(r) }
                    }
                }
            }
        }

        /** Темп с экрана настроек: книге, которая открыта или открывается, а без нее - новым. */
        fun tempo(ctx: Context, v: Float) = onMain { self?.userTempo(v) ?: run { PlayerPrefs(ctx).tempo = v } }

        /** Свой голос открытой книги; "" - нет его или книги. */
        @Volatile var ownVoice = ""; private set
        /** Что в открытой книге не читается. */
        @Volatile var mute = emptyList<SkipRule>(); private set
        /** Свой выбор открытой книги для "10:10", математики и ходов партий. */
        @Volatile var signs = Signs(); private set
        /** Растет, когда книга начинает читаться по новым правкам, спискам или голосу ([REFRESH]). Главный поток. */
        var revision = 0; private set
        /** Предложения книги с [from] до [to]; пусто, если книга не открыта. С любого потока. */
        fun phrases(from: Int, to: Int = from + 1): List<IntRange> = self?.loop?.run { generateSequence(sentenceAt(from)) { r -> (r.last + 1).takeIf { it < to && it > r.first }?.let(::sentenceAt) }.toList() }.orEmpty()
        /** Каким голосом звучит открытая книга; null - голосом из общих настроек. С любого потока. */
        fun bookVoice(ctx: Context): String? = PlayerRules.voice(ownVoice, PlayerPrefs(ctx).voice) { Voices.known(ctx, it) }
        /** Дать открытой книге (и всей ее пачке) свой голос, "" - снять. Звучащее сменит [refresh]. */
        fun setOwnVoice(voice: String) = onMain { self?.run {
            val uri = book?.uri?.toString() ?: return@run
            PlayerService.ownVoice = voice
            val store = store(this)
            io.execute { try { store.edit { PlayerRules.voiced(it, uri, voice) } } catch (e: Exception) { Log.e(SileroModels.TAG, "плеер: голос книги не записан", e) } }
        } }

        /** Свой выбор открытой книги для "10:10", математики и ходов: записать и читать по нему со следующей фразы. */
        fun setSigns(s: Signs) = onMain { self?.run {
            val uri = book?.uri?.toString() ?: return@run
            val store = store(this)
            io.execute { try { store.update(uri) { it.copy(signs = s) } } catch (e: Exception) { Log.e(SileroModels.TAG, "плеер: выбор книги не записан", e) } }
            userRefresh()
        } }

        /** Главы открытой книги поделили иначе ([BookEntry.heads] уже записано): прочесть ее заново, с того же места. */
        fun reopen() = onMain { self?.run { book?.let { b -> val go = playing; closeBook(); openBook(Request(b.uri, null, go, same = true)) } } }

        /** С экранов RuVoice ушли в другое приложение, а не погасили экран. */
        fun leaving() = onMain { self?.run { away = getSystemService(PowerManager::class.java).isInteractive || away } }

        /** Касание экрана книги: человек не спит. */
        fun awake() = onMain { self?.run { touched(PlayerRules.touchExtends(prefs.timerTouch, warned || firing)) } }

        /** Сменились голос, частота, словари или правила: дальше читать по новым. То же, что команда [REFRESH]. */
        fun refresh(done: () -> Unit = {}) = onMain { self?.userRefresh(done) }

        /** Общая папка сменила правки книг или свои строки словарей. */
        fun fixesCame() = onMain { self?.fixesCame() }

        /** Окно настроек закрыли или сменили в нем вкладку: по новым читать, только если звук от правок другой (файлы словарей слушатель настроек не видит). */
        fun recheck() = onMain { self?.run { main.removeCallbacks(revoice); revoice.run() } }

        /** Окну нужен звук: остановить книгу; true - она читала или вот-вот начала бы. Продолжит [goOn]. Главный поток. */
        fun giveWay(): Boolean = self?.run { (playing || playWhenLoaded).also { if (it) pause() } } == true
        fun goOn() = onMain { self?.run { if (bookUri != null && error == null) userPlay() } }

        /** Сменилось [PlayerPrefs.footnotes]. */
        fun notesChanged() = onMain { self?.userNotes() }

        /** Сменились настройки плеера: датчик, картинка и подписи шторки - по новым сразу, а не со следующего запуска. */
        fun prefsChanged() = onMain { self?.run {
            motion?.stop(); motion = null; stir?.stop(); stir = null; updateMotion()
            loop?.sound = prefs.sound; if (book != null) unshare()
            if (prefs.heard != toned) { toned = prefs.heard; loop?.notesChanged() }
            if (chimeFiles() != chimed) loop?.let(::loadChime)
            // чтение не прерывается: фокус берется или отдается на ходу. На паузе от звонка - когда она кончится
            if (playing && asked != beside()) { unduck(); if (!requestFocus()) pause() }
            if (duck < 1f) { duck = prefs.duckPercent / 100f; loop?.volume = volume() }
            if (holdForeground) hold(true)   // срок паузы мог смениться
            if (book != null) loadArt()
            changed()
        } }

        /** Сколько мс читать от [offset] до [end] нынешним темпом; 0, если книга не открыта. Главный поток. */
        fun timeLeft(offset: Int, end: Int): Long = self?.let { (end - offset).coerceAtLeast(0) * 60_000L / it.speed.perMin } ?: 0

        /** То же до конца [n]-й главы, считая эту; 0 - столько глав в книге не осталось. Главный поток. */
        fun chaptersTime(n: Int): Long = self?.run { book?.let { Chapters.end(it.doc, position, n) }?.let { timeLeft(position, it) } } ?: 0

        /** Впереди есть закладка: таймеру "до закладки" есть где встать. Главный поток. */
        fun markAhead(): Boolean = self?.nextMark() != null
        /** Где в открытой книге закладки. Главный поток. */
        val marks: List<Int> get() = self?.takeIf { it.book != null }?.noted.orEmpty()
        /** Закладку сняли мимо сервиса: перечитать. */
        fun marksChanged() = onMain { self?.run { if (book != null) write { it } } }

        /** Начало первого предложения не раньше [offset]: "читать с этой страницы". Главный поток. */
        fun sentenceFrom(offset: Int): Int = self?.loop?.run { if (sentenceStart(offset) == offset) offset else skipFrom(offset, 1) } ?: offset

        /** Начало предложения, с которого пойдет чтение от [at]; [asleep] - это отметка бодрствования, от нее читают чуть раньше.
         * Главный поток. */
        fun readFrom(at: Int, asleep: Boolean): Int = self?.run { loop?.let { if (asleep) backAsleep(it, at) else backFrom(it, at, 0) } } ?: at

        /** Ушли с экрана по "Назад": на паузе закрыть, если так настроено. Не в счет пауза, которая кончится сама: от звонка, на картинке, после таймера в ожидании встряски. */
        fun leave() = onMain { self?.run { if (prefs.backCloses && !wantsPlay && !playWhenLoaded && !focusPaused && !atImage && shakeFrom == null) stop() } }

        /** Книгу [uri] читают глазами, и на экране страница с места [offset] (-1 - та же, где голос). */
        fun viewed(uri: String, offset: Int) = onMain { self?.takeIf { it.book?.uri?.toString() == uri && !it.playing }?.run { val at = wall(); val anchor = anchorAt(if (offset < 0) position else offset); write(share = true) { PlayerRules.viewed(it, offset, at, anchor) } } }

        fun watch(w: Watcher): () -> Unit {
            // при погашенном экране место рассылается раз в тик: вернувшемуся на экран - нынешнее
            onMain { watchers += w; self?.push() ?: w.onState(state) }
            return { onMain { watchers -= w } }
        }

        /** Сигнал поверх книги: два коротких - сделано, один низкий - не вышло. Тоны системные, громкость та же, что у книги. */
        private fun signal(ok: Boolean) {
            testSignal?.let { it(ok); return }
            if (testMute) return
            val t = try { ToneGenerator(AudioManager.STREAM_MUSIC, 80) } catch (e: RuntimeException) { return }   // свободного трека в системе нет
            t.startTone(if (ok) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK)
            Handler(Looper.getMainLooper()).postDelayed(t::release, 1000)
        }

        private fun onMain(f: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) f() else Handler(Looper.getMainLooper()).post(f) }

        private fun playKey(intent: Intent): Boolean = when (IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)?.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> true
            else -> false
        }

        @VisibleForTesting @Volatile var storeFileForTest: File? = null
        /** Без звука и без запроса фокуса. */
        @VisibleForTesting @Volatile var testMute = false
        /** Ответ на запрос фокуса вместо системы. */
        @VisibleForTesting @Volatile var testFocus: (() -> Boolean)? = null
        /** Вместо звука сигнала закладки. */
        @VisibleForTesting @Volatile var testSignal: ((Boolean) -> Unit)? = null
        /** Режим звука вместо системного, см. [modeForTest]. */
        @VisibleForTesting @Volatile var testMode: Int? = null
        /** Начался или кончился звонок. */
        @VisibleForTesting fun modeForTest(mode: Int) { testMode = mode; self!!.onMode(mode) }
        /** Перед startForeground: бросает, как система. */
        @VisibleForTesting @Volatile var testForeground: (() -> Unit)? = null
        @VisibleForTesting @Volatile var testHoldMs: Long? = null
        internal const val TEST_GAIN = 1e-4f   // не слышно, но смену громкости видно
        @VisibleForTesting internal val selfForTest get() = self
        /** Занять поток файлов. */
        @VisibleForTesting fun ioForTest(f: () -> Unit) { io.execute(f) }
        /** Часы SleepTimer. */
        @VisibleForTesting @Volatile var testNow: (() -> Long)? = null
        @VisibleForTesting val runningForTest get() = self != null
        @VisibleForTesting fun focusForTest(change: Int) { self!!.onFocus(change) }
        /** Громкость вывода без учета testMute. */
        @VisibleForTesting val volumeForTest get() = self!!.loop!!.volume / TEST_GAIN
        @VisibleForTesting fun tickForTest() = self!!.tick.run { self!!.main.removeCallbacks(this); run() }
        /** Защищенный broadcast приложение послать не может. */
        @VisibleForTesting fun noisyForTest(ctx: Context) = self!!.system.onReceive(ctx, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        /** Громкость потока [stream] сменилась, как это рассылает система. */
        @VisibleForTesting fun volumeForTest(ctx: Context, was: Int, now: Int, stream: Int = AudioManager.STREAM_MUSIC) = self!!.system.onReceive(ctx,
            Intent(VOLUME_CHANGED).putExtra(VOLUME_STREAM, stream).putExtra(VOLUME_WAS, was).putExtra(VOLUME_NOW, now))
        /** Подключили или отключили наушники. */
        @VisibleForTesting fun devicesForTest(on: Boolean) = self!!.run {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).let { if (on) devices.onAudioDevicesAdded(it) else devices.onAudioDevicesRemoved(it) }
        }
        /** Слушатель чтения открытой книги. */
        @VisibleForTesting val listenerForTest: SpeechListener get() = self!!.ears!!
        @VisibleForTesting fun screenForTest(ctx: Context, on: Boolean) = self!!.system.onReceive(ctx, Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        @VisibleForTesting fun buttonForTest(c: MediaSession.ControllerInfo, intent: Intent) = self!!.run { Commands().onMediaButtonEvent(session, c, intent) }
        @VisibleForTesting fun connectForTest(c: MediaSession.ControllerInfo) = self!!.run { Commands().onConnect(session, c) }
        /** Слегка двинуть телефон; false - слабых движений не ждут. */
        @VisibleForTesting fun stirForTest(): Boolean {
            val m = self!!.stir ?: return false; val t = self!!.clock() + 10_000
            for (i in 0..1) m.feed(floatArrayOf(i.toFloat(), 0f, 9.8f), t + i * 200)
            return true
        }
        /** Положить телефон экраном вниз на две секунды; [up] - сперва он экраном вверх. false - датчик выключен. */
        @VisibleForTesting fun faceDownForTest(up: Boolean = true): Boolean {
            val f = self!!.faceDown ?: return false; val t = SystemClock.elapsedRealtime()
            if (up) f.feed(floatArrayOf(0f, 0f, 9.8f), t)
            for (i in 1..10) f.feed(floatArrayOf(0f, 0f, -9.8f), t + i * 200)
            return true
        }
        @VisibleForTesting val marksForTest get() = self!!.marks
        /** Встряхнуть телефон; false - датчик выключен. */
        @VisibleForTesting fun motionForTest(): Boolean {
            val m = self!!.motion ?: return false
            var t = SystemClock.elapsedRealtime() + 10_000
            for (i in 0..6) { t += 50; if (self?.motion === m) m.feed(floatArrayOf(if (i % 2 == 0) 0f else 5f, 0f, 9.8f), t) }
            return true
        }
    }
}

/** Кнопка гарнитуры, когда сервиса нет: поднимает его, только если есть что продолжать. */
@OptIn(UnstableApi::class)
class PlayerButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (overSpeech() || PlayerService.store(context).last() == null) return
        // кнопка проводной гарнитуры: этот код media3 1.5.1 при подъеме сервиса теряла, play/pause понимает любая
        val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        val i = if (key?.keyCode != KeyEvent.KEYCODE_HEADSETHOOK) intent else Intent(intent).putExtra(Intent.EXTRA_KEY_EVENT,
            KeyEvent(key.downTime, key.eventTime, key.action, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, key.repeatCount))
        androidx.media3.session.MediaButtonReceiver().onReceive(context, i)
    }

    internal companion object {
        fun overSpeech() = PlayerRules.buttonOverSpeech(SileroTtsService.otherSpokeAt, SystemClock.elapsedRealtime())
            .also { if (it) SileroTtsService.note("плеер: кнопка пропущена, говорит другая программа") }
    }
}
