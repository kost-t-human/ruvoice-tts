package ru.kost.ruvoice.player

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Зовет [AheadMaker], когда телефон на зарядке. Система дает службе минуты, остальное - в следующие запуски. */
class AheadJob : JobService() {
    private val makers = HashMap<Int, AheadMaker>()

    override fun onStartJob(p: JobParameters): Boolean {
        val m = AheadMaker(applicationContext, PlayerService.openUri?.let { u -> PlayerService.doc(u)?.let { u to it } }); makers[p.jobId] = m
        thread(name = "ahead") { val more = m.run(); if (!m.stopped) { jobFinished(p, more); if (!more) planOld(applicationContext) } }
        return true
    }

    /** Зарядку вынули, вышло время или задачу сняли; снятую система заново не позовет. */
    override fun onStopJob(p: JobParameters): Boolean { makers[p.jobId]?.cancel(); return true }

    companion object {
        internal const val ID = 1
        /** Проверка, не забыта ли книга ([PlayerPrefs.aheadDays]). */
        internal const val OLD = 2
        /** Короткая пауза - не повод занимать процессор: чтение вот-вот продолжат. */
        private const val PAUSE_MS = 60_000L

        /** Поставить или, если настройка выключена, снять. */
        fun plan(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java)
            if (PlayerPrefs(ctx).aheadMinutes == 0) { js.cancel(ID); js.cancel(OLD); return }
            js.schedule(JobInfo.Builder(ID, ComponentName(ctx, AheadJob::class.java)).setRequiresCharging(true).setMinimumLatency(PAUSE_MS)
                .setBackoffCriteria(10_000L, JobInfo.BACKOFF_POLICY_LINEAR)
                .apply { if (Build.VERSION.SDK_INT >= 26) setRequiresStorageNotLow(true) }.build())
        }

        /** Готовое лежит, а книгу могут больше не открыть: зайти через выбранный срок. */
        // ponytail: перезагрузку такая задача не переживает (нужно разрешение на запуск с телефоном), тогда уберет следующее чтение или система
        private fun planOld(ctx: Context) {
            val left = AheadMaker.left(PlayerService.store(ctx).last() ?: return, PlayerPrefs(ctx)) ?: return
            if (Ahead.root(ctx).exists()) ctx.getSystemService(JobScheduler::class.java).schedule(JobInfo.Builder(OLD, ComponentName(ctx, AheadJob::class.java))
                .setRequiresCharging(true).setMinimumLatency(maxOf(left, 0) + PAUSE_MS).build())
        }

        /** Сменили настройки готового звука; выключили - он не нужен, уменьшили предел - лишнее удалить. */
        fun changed(ctx: Context) {
            plan(ctx); val app = ctx.applicationContext
            thread(name = "ahead-clear") { synchronized(Ahead) { PlayerPrefs(app).run { if (aheadMinutes == 0) Ahead.clear(Ahead.root(app)) else Ahead.trim(Ahead.root(app), aheadLimit) } } }
        }

        /** Удалить готовое сейчас; снова начнет готовить следующая пауза чтения. [done] - на своем потоке. */
        fun drop(ctx: Context, done: () -> Unit) {
            val app = ctx.applicationContext
            app.getSystemService(JobScheduler::class.java).run { cancel(ID); cancel(OLD) }
            AheadMaker.stop()
            thread(name = "ahead-clear") { synchronized(Ahead) { Ahead.clear(Ahead.root(app)) }; done() }
        }
    }
}

/** Считает звук последней книги вперед от места чтения, столько, сколько выбрано в [PlayerPrefs.aheadMinutes], тем же циклом, что
 * чтение ([BookSynth.Run]), и складывает в [Ahead]. [open] - uri и текст книги, открытой в плеере: ее не разбирать. */
class AheadMaker(private val app: Context, private val open: Pair<String, BookDoc>?) {
    @Volatile var stopped = false; private set
    @Volatile private var run: BookSynth.Run? = null
    fun cancel() { stopped = true; run?.cancel() }

    private val power = app.getSystemService(PowerManager::class.java)
    private val hot get() = Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    /** Дальше сейчас нельзя: сняли, читают книгу или пишут ее в файл, телефон греется или бережет заряд. */
    private val off get() = stopped || PlayerService.reading || BookRecording.running || hot || power.isPowerSaveMode
    /** Моделью чтеца и читалок только что пользовались. */
    private val spoken get() = SileroModels.shared(app).let { it.gate.spoken(QUIET_MS) || SystemClock.elapsedRealtime() - it.lastUseAt < QUIET_MS } ||
        SileroTtsService.otherSpoke(QUIET_MS)

    /** Все, что успеется, на своем потоке. true - позвать еще раз; встали из-за чтения - позовет его пауза. */
    fun run(): Boolean = synchronized(AheadMaker) {
        val prefs = PlayerPrefs(app); val root = Ahead.root(app)
        if (prefs.aheadMinutes == 0) { synchronized(Ahead) { Ahead.clear(root) }; return false }
        if (off) return !PlayerService.reading
        if (Prefs(app).let { it.fgAloud && EnglishProxy.reader(app, it, true) != null }) return false   // книгу читает движок, который играет сам: впрок нечего
        val e = PlayerService.store(app).last() ?: return false
        if ((left(e, prefs) ?: 1) <= 0) { synchronized(Ahead) { Ahead.clear(root) }; return false }   // забыта
        val models = SileroModels.player(app); val engine = Prefs(app); val pool = Executors.newSingleThreadExecutor { Thread(it, "ahead-pool").apply { isDaemon = true } }
        val stats = LoopStats(); var made = 0
        models.hold(); now = this
        try {
            val doc = open?.takeIf { it.first == e.uri }?.second ?: BookFiles.load(app, Uri.parse(e.uri), e.title).also { it.close() }.doc
            val ahead = Ahead(root, doc, prefs.aheadLimit)
            val book = BookSynth(app, doc, engine, engine.sampleRate, { prefs.footnotes }, { e.edits }, { PlayerRules.voice(e.voice, prefs.voice) { Voices.known(app, it) } }, stats, pool, signs = { e.signs }) { e.skips + prefs.brackets }
            val plan = plan(book, ahead, e, prefs)
            synchronized(Ahead) {
                if (stopped) return true
                if (PlayerService.store(app).get(e.uri) == null) return true   // убрали, пока готовились: очередь следующей
                ahead.keep(plan.map { (i, key) -> book.paras[i].start to key }, e.uri)
            }
            for ((i, key) in plan) {
                val p = book.paras[i]
                if (ahead.ms(p.start, key) != null || p.text.length > LONG || book.startsOf(i).size * prefs.tone.sentenceMs > LONG_MS || key in failed) continue
                if (off) return !PlayerService.reading
                while (!ahead.room) if (synchronized(Ahead) { !ahead.makeRoom(p.start) }) return false
                val missed = stats.enMissed
                val chunks = synth(book, i, engine.sampleRate)?.takeIf { stats.enMissed == missed }
                if (chunks == null) { if (off) return !PlayerService.reading; failed += key; continue }
                val file = ahead.pack(chunks, engine.sampleRate)
                synchronized(Ahead) {
                    if (stopped) return true
                    if (prefs.aheadMinutes == 0) return false
                    if (Ahead.owner(root) != e.uri) return true   // книгу убрали из списка
                    if (book.key(i) != key) return true   // настройки сменили на ходу: план уже не тот
                    if (!ahead.write(p.start, key, file)) return false
                }
                made++
            }
            failed.clear()   // дошли до конца: следующая пауза книги даст им еще попытку
            return false
        } catch (x: Throwable) {   // и нехватка памяти: рядом может быть экранный чтец
            Log.e(SileroModels.TAG, BookSynth.failure("звук впрок", x)); return false
        } finally {
            pool.shutdown(); now = null
            models.unhold(); SpeechLoop.unloadLater(app, engine)
            if (!PlayerService.opened) EnglishProxy.releasePlayer(app)   // как после закрытия книги
            SileroTtsService.note("звук впрок: посчитано абзацев $made, готово ${Ahead.total(root).let { "${it.ms / 60_000} мин, ${it.bytes shr 20} МБ" }}")
        }
    }

    /** Какие абзацы нужны и с каким ключом. Место - откуда пойдет чтение: уснувшего вернут назад. Срок по готовым точный, по остальным
     * прикинут по числу знаков. */
    private fun plan(book: BookSynth, ahead: Ahead, e: BookEntry, prefs: PlayerPrefs): List<Pair<Int, String>> {
        val from = if (e.stoppedByTimer && prefs.resumeFromAsleep) e.slept?.first ?: e.position else e.position
        var left = prefs.aheadMinutes * 60_000L; val plan = ArrayList<Pair<Int, String>>(); val perMin = prefs.charsPerMin; val sound = book.sound()
        if (book.paras.isNotEmpty()) for (i in book.paraIndex(from)..book.paras.lastIndex) {
            if (left <= 0 || stopped) break
            val key = book.key(i, sound) ?: continue; val p = book.paras[i]
            left -= ahead.ms(p.start, key) ?: (p.text.length * 60_000L / perMin)
            plan += i to key
        }
        return plan
    }

    /** Абзац [i] целиком; null - сняли или что то в нем не прочиталось: таким его озвучит само чтение. */
    private fun synth(book: BookSynth, i: Int, sampleRate: Int): List<Chunk>? {
        val q = AudioQueue(Int.MAX_VALUE, sampleRate); val at = book.paras[i].start
        val r = book.Run(q, at, until = at + 1, fast = false, strict = true, onSegment = { while (spoken && !off) Thread.sleep(POLL_MS); if (off) run?.cancel() })
        run = r
        if (stopped) return null
        r.run()
        val all = generateSequence { q.take() }.toList()
        all.lastOrNull()?.error?.let { if (it is Error || it is NoVoiceException) throw it }
        return all.filter { !it.paraEnd && !it.last }.takeIf { all.lastOrNull()?.run { last && error == null } == true && all.none { it.skip } }
    }

    companion object {
        @Volatile private var now: AheadMaker? = null
        /** Началось чтение, [PlayerService.reading] это уже говорит: недосчитанное предложение держало бы модели до конца. */
        fun giveWay() { now?.run?.cancel() }
        /** Готовое удаляют: нынешнее не дописывать. */
        fun stop() { now?.cancel() }
        /** Сколько мс осталось готовому звуку книги [e], если ее не откроют; null - не удалять. */
        internal fun left(e: BookEntry, prefs: PlayerPrefs, now: Long = System.currentTimeMillis()): Long? =
            if (prefs.aheadDays == 0) null else maxOf(PlayerRules.readAt(e), e.openedAt) + prefs.aheadDays * 86_400_000L - now

        /** Ключи абзацев, которые не вышли: сбой или английский, прочитанный по-русски вместо другого движка. Озвучит их само чтение, а
         * здесь до конца плана не повторяются: иначе каждый запуск службы ушел бы на них же. Под замком [run]. */
        private val failed = HashSet<String>()
        private const val POLL_MS = 200L
        /** Столько тишины после речи экранного чтеца. */
        private const val QUIET_MS = 5_000L
        /** Абзац держится в памяти целиком: этот - минут шесть, 35 МБ. */
        // ponytail: длиннее не готовим, читаются синтезом; понадобятся - писать файл по куску
        private const val LONG = 5_000
        /** Столько же памяти, но пауз между предложениями. */
        private const val LONG_MS = 6 * 60_000
    }
}
