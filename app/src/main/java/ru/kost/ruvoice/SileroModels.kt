package ru.kost.ruvoice

import android.content.Context
import android.os.Process
import android.util.Log
import org.pytorch.IValue
import com.facebook.soloader.nativeloader.NativeLoader
import com.facebook.soloader.nativeloader.SystemDelegate
import org.pytorch.LiteModuleLoader
import org.pytorch.LitePyTorchAndroid
import org.pytorch.Module
import org.pytorch.Tensor
import org.pytorch.executorch.EValue
import ru.kost.ruvoice.bin.StressBin
import ru.kost.ruvoice.text.AssetTable
import ru.kost.ruvoice.text.Emoji
import ru.kost.ruvoice.text.Morph
import ru.kost.ruvoice.text.Normalizer
import ru.kost.ruvoice.text.HardE
import ru.kost.ruvoice.text.YoDict
import ru.kost.ruvoice.text.StressModels
import ru.kost.ruvoice.text.SymbolNames
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp

/** [withStress] false — только тройка синтеза (тройка плеера, [player]): ударения книге считают акцентор и BERT [shared]. */
class SileroModels(private val context: Context, private val withStress: Boolean = true) : StressModels {
    val data: SileroData get() = data(context)
    // tts_mel (текст → мел) и head (голова вокодера, iSTFT) — TorchScript Lite; backbone (ConvNeXt вокодера,
    // 77 % времени forward) — ExecuTorch/XNNPACK, в 1,4 раза быстрее lite на A32 без потери точности.
    // Тройка либо штатная из assets, либо из папки пака (Pack).
    private var mel: Module? = null
    private var head: Module? = null
    private var backbone: org.pytorch.executorch.Module? = null
    private var acc: Module? = null
    private var homo: Module? = null
    /** Чей акцентор загружен: null — штатный русский из assets, иначе папка пака. */
    private var accLoadedDir: String? = null
    /** Папка тройки mel/backbone/head: null — штатная из assets, иначе каталог пака. */
    private var packDir: File? = null
    /** id загруженного пака, null — штатная модель (или ничего не загружено). */
    @Volatile var loadedPack: String? = null; private set
    val isLoaded get() = mel != null && head != null && backbone != null && acc != null

    /** Тройка синтеза — штатная (pack == null) или из папки пака — плюс акцентор и BERT ([ensureStress]). В памяти
     * одна тройка: другой пак или переход на штатную выгружает прежнюю, BERT живёт до release().
     * Акцентор ставим по паку: у пака со своим `accentor.ptl` — его, иначе штатный русский. */
    @Synchronized fun ensureLoaded(pack: Pack? = null) {
        val t = System.currentTimeMillis()
        try {
            if (mel != null && loadedPack != pack?.id) releaseTts()
            if (mel == null) {
                packDir = pack?.dir
                // модули друг о друге не знают; бэкбон здесь - пул его потоков берет nice у того, кто грузит
                val lite = aside { mel = loadLite(pack, "tts_mel.ptl"); head = loadLite(pack, "head.ptl") }
                val stress = if (withStress) aside { loadStress(pack) } else null
                val own = runCatching { backbone = loadBackbone() }
                // дождаться всех, и упавших: иначе модуль дописался бы уже после release()
                val rest = listOfNotNull(lite, stress).map { it() }
                own.getOrThrow(); rest.forEach { it.getOrThrow() }
                loadedPack = pack?.id
                SileroTtsService.note("модель ${if (withStress) "" else "плеера "}${pack?.id ?: "v5_5_ru"} загружена за ${System.currentTimeMillis() - t} мс")
            }
            if (withStress) loadStress(pack)
        } catch (e: Throwable) {   // и нехватка памяти: тройка без бэкбона так и осталась бы «загруженной»
            release()
            throw e
        }
    }

    /** Акцентор голоса [pack] (null — штатная модель: русский из assets) и у русских голосов BERT — без загрузки
     * тройки, чтобы не трогать её; «Книга с ударениями» зовёт заранее, пока в окне «загрузка». [player] - для книги плеера: закроют ее,
     * и они не нужны. */
    @Synchronized fun ensureStress(pack: Pack? = null, player: Boolean = false) { if (!player) stressAt = android.os.SystemClock.elapsedRealtime(); loadStress(pack) }
    /** Когда ударения считали не для плеера: акцентор может быть нужен, хоть тройки в памяти и нет (читает другой движок). */
    private var stressAt = 0L

    /** Под монитором, но бывает и на помощнике того, кто его держит ([ensureLoaded] ждет его). */
    private fun loadStress(pack: Pack?) {
        loadAccentor(pack?.takeIf { it.accentor }?.dir)
        // омографы BERT — русские: белорусскому голосу не нужны, русскому греем заранее, а не на первой фразе
        if ((pack?.lang ?: "ru") == "ru") loadHomo()
    }

    /** [f] на своем потоке с тем же nice; ответ - дождаться и взять исход. Прерывание ожидающего не бросает загрузку на полпути. */
    private fun <T> aside(f: () -> T): () -> Result<T> {
        val nice = android.os.Process.getThreadPriority(android.os.Process.myTid()); var r: Result<T>? = null
        // нет памяти на поток - грузим здесь: брошенный помощник дописал бы модуль уже после release()
        val t = try { Thread({ r = runCatching { android.os.Process.setThreadPriority(nice); f() } }, "load").apply { start() } } catch (e: OutOfMemoryError) { runCatching(f).let { return { it } } }
        return {
            var stopped = false
            while (true) try { t.join(); break } catch (e: InterruptedException) { stopped = true }
            if (stopped) Thread.currentThread().interrupt()
            r!!
        }
    }

    /** Акцентор [dir]: null — штатный русский из assets. Модуль один: акцентор другого языка заменяет прежний,
     * иначе белорусская фраза считалась бы русским акцентором и наоборот. */
    private fun loadAccentor(dir: File?) {
        if (acc != null && accLoadedDir == dir?.path) return
        acc?.destroy(); acc = null
        acc = if (dir == null) LiteModuleLoader.loadModuleFromAsset(context.assets, "silero/accentor.ptl")
            else LiteModuleLoader.load(File(dir, Packs.ACCENTOR).path)
        accLoadedDir = dir?.path
    }

    private fun loadLite(pack: Pack?, name: String): Module =
        if (pack == null) LiteModuleLoader.loadModuleFromAsset(context.assets, "silero/$name") else LiteModuleLoader.load(File(pack.dir, name).path)

    /** ExecuTorch грузит только с пути: ассет копируем в filesDir после каждой установки APK, файл пака берём из его папки.
     * Метод грузим сразу, а не первым forward: на его загрузке создается пул потоков модели, и nice у него должен быть
     * наш; ошибка делегатов здесь приходит исключением Java, а из forward роняет процесс (tools/build_executorch_aar.sh). */
    private fun loadBackbone(): org.pytorch.executorch.Module {
        val f = packDir?.let { File(it, "backbone.pte") } ?: builtinBackbone(context)
        if (!whole(f)) throw java.io.IOException("файл бэкбона обрезан: $f, ${f.length()} байт")
        return normalNice {
            val m = org.pytorch.executorch.Module.load(f.absolutePath, if (resident) org.pytorch.executorch.Module.LOAD_MODE_FILE else org.pytorch.executorch.Module.LOAD_MODE_MMAP, threads.takeIf { it > 0 } ?: fastCores)
            try { m.loadMethod("forward") } catch (e: Throwable) { m.destroy(); throw e }
            m
        }
    }

    /** true: бэкбон был, после смены настроек нужен [restoreBackbone]. */
    private fun dropBackbone(): Boolean { val had = backbone != null; backbone?.destroy(); backbone = null; return had }

    /** Не загрузился: снимаем тройку целиком, следующий ensureLoaded загрузит ее заново (или ответит ошибкой). */
    private fun restoreBackbone() = try { backbone = loadBackbone() } catch (e: Throwable) { Log.e(TAG, "бэкбон не перегрузился", e); release() }

    /** Бэкбон целиком в памяти (LOAD_MODE_FILE), а не отображением файла (MMAP): страницы отображения система
     * после простоя выкидывает, и первая фраза снова читает их с флеш-памяти. Дороже на размер бэкбона в памяти,
     * поэтому только пока работает экранный чтец (SileroTtsService.srHold). Смена — перезагрузка бэкбона. */
    var resident = false
        @Synchronized set(v) {
            if (v == field) return
            field = v
            if (dropBackbone()) { restoreBackbone(); SileroTtsService.note("бэкбон ${if (v) "в памяти" else "отображением файла"}") }
        }

    /** Когда начался последний synthesize (elapsedRealtime): выгрузка по простою плеера не выгружает модель, которой
     * только что пользовался сервис. */
    @Volatile var lastUseAt = 0L

    /** Загружена ли тройка синтеза (какого голоса — не важно). */
    val loaded: Boolean @Synchronized get() = mel != null

    /** Читает другой движок: тройка голоса не нужна, ударения остаются. Не трогаем, пока ей говорит чтец или только что пользовались. */
    @Synchronized fun releaseVoice() {
        if (mel == null || resident && !Prefs(context).fgSr || android.os.SystemClock.elapsedRealtime() - lastUseAt < VOICE_IDLE_MS) return
        releaseTts(); SileroTtsService.note("модель голоса выгружена: читает другой движок")
    }

    private fun releaseTts() {
        mel?.destroy(); head?.destroy(); backbone?.destroy()
        mel = null; head = null; backbone = null; packDir = null; loadedPack = null
    }

    /** Сколько задач плеера держат эту тройку ([player]).
     * Без монитора: плеер зовет с главного потока, а монитор занят на всю загрузку модели и на каждый forward (секунды на
     * A32). Выгрузка, уже прошедшая проверку, может снять модель сразу после hold(): следующая задача загрузит ее снова. */
    private val holds = AtomicInteger()
    fun hold() { holds.incrementAndGet() }
    fun unhold() { if (holds.decrementAndGet() < 0) holds.set(0) }

    /** Выгрузка по простою и при закрытии: false и ничего не делает, пока модели держит задача плеера. */
    @Synchronized fun releaseIfIdle(): Boolean {
        if (holds.get() > 0) return false
        // акцентором и BERT считает ударения и книга: пока плеер держит свою тройку, у чтеца снимаем только его тройку
        if (this === instance && (playerInstance?.holds?.get() ?: 0) > 0) { releaseTts(); return true }
        release()
        // сервис ушел в простой, пока мы держали свою тройку, и оставил акцентор с BERT книге: больше они никому не нужны
        if (this === playerInstance) instance?.releaseStress()
        return true
    }

    @Synchronized private fun releaseStress() {
        if (mel == null && holds.get() == 0 && !resident && (stressAt == 0L || android.os.SystemClock.elapsedRealtime() - stressAt > VOICE_IDLE_MS)) release()
    }

    /** Выгрузка по простою плеера: под тем же монитором, что synthesize, еще раз проверяет, что модель не держит
     * экранный чтец (resident) и что ей не пользовались последние [idleMs]. */
    @Synchronized fun releaseIfIdle(idleMs: Long, now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        if (resident || now - lastUseAt < idleMs) return false
        return releaseIfIdle()
    }

    /** Forward чтеца раньше forward книги (SynthJob). Берется до монитора this, не внутри него. */
    val gate = PriorityGate()

    /** Акцентор или BERT в памяти, для тестов. */
    @get:androidx.annotation.VisibleForTesting val stressLoaded: Boolean @Synchronized get() = acc != null || homo != null

    /** Начало и конец последнего forward бэкбона (nanoTime), для тестов. */
    @androidx.annotation.VisibleForTesting @Volatile var lastBackbone = 0L..0L; private set

    @Synchronized fun release() {
        releaseTts()
        acc?.destroy(); homo?.destroy(); acc = null; homo = null; accLoadedDir = null; stressAt = 0
    }

    /** Пак [id] поставлен заново или удалён: выгружаем, только если из него загружена тройка или акцентор — установка
     * чужого пака не должна заставлять TalkBack грузить модели заново. Морфология пака живёт в [Pack.morph]. */
    fun releasePack(id: String) {
        // тройка плеера из этого пака — до монитора this: порядок мониторов везде плеер, потом общий
        if (this === instance) playerInstance?.releasePack(id)
        synchronized(this) { if (loadedPack == id || accLoadedDir?.let { File(it).name } == id) release() }
    }

    /** BERT-омографы — только русские (ассет штатной модели). */
    private fun loadHomo() {
        if (homo == null) homo = LiteModuleLoader.loadModuleFromAsset(context.assets, "silero/homo.ptl")
    }

    // под монитором: release() из другого потока не снимет модуль посреди forward (монитор реентерабельный)
    @Synchronized override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> {
        // загруженный не меняем: его поставил ensureLoaded/ensureStress голоса; после release() — штатный русский
        if (acc == null) loadAccentor(null)
        return accentorOut(acc!!.forward(IValue.listFrom(*words.map { IValue.from(it) }.toTypedArray())))
    }

    @Synchronized override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray {
        loadHomo()
        if (ids.isEmpty()) return FloatArray(0)
        val b = ids.size; val len = ids.maxOf { it.size }
        val flat = LongArray(b * len) { data.bertPad.toLong() }
        for ((i, row) in ids.withIndex()) row.copyInto(flat, i * len)
        val logits = homo!!.forward(
            IValue.from(Tensor.fromBlob(flat, longArrayOf(b.toLong(), len.toLong()))),
            IValue.from(Tensor.fromBlob(starts, longArrayOf(b.toLong()))),
            IValue.from(Tensor.fromBlob(ends, longArrayOf(b.toLong())))
        ).toTensor().dataAsFloatArray
        return FloatArray(b) { (1.0 / (1.0 + exp(-logits[it].toDouble()))).toFloat() }
    }

    /** durs[i] — число фреймов, занятых i-м входным символом seq (включая sos/eos). */
    data class Synth(val audio: FloatArray, val durs: FloatArray)

    /** Куда отдавать звук, пока он считается. Бэкбон - свертки, кадр зависит от [REACH] соседних с каждой стороны, и звук окнами
     * совпадает с цельным до младшего бита. [begin] - длительности символов и сколько всего кадров, до звука; [size] - сколько кадров (по [FRAME_MS]) считать
     * дальше из оставшихся; [part] - готовый звук по порядку. Все на потоке счета. */
    class Parts(val begin: (durs: FloatArray, frames: Int) -> Unit, val size: (left: Int) -> Int, val part: (FloatArray) -> Unit)

    /** Сколько мс бэкбон считает кадр на этом телефоне, сглажено; 0 - еще не мерили. */
    @Volatile var frameCost = 0f; private set

    /**
     * rates/pitches — коэффициенты темпа и высоты по символам (durs_rate, pitch_coefs; высота 0 —
     * «робот»), focus — логическое ударение по символам (focus_mask, 0..3), symbDurs — явная
     * длительность символа в кадрах (symb_durs: индекс в seq → кадры по 12.5 мс), паузы модели.
     * [retime] видит длительности первого прохода mel и может поправить [rates]; вернул true — mel считается ещё раз
     * с новыми темпами (Stress.dashRetime: слово из одной гласной перед тире).
     */
    fun synthesize(seq: LongArray, speakerId: Int, sampleRate: Int, rates: FloatArray, pitches: FloatArray, typeIds: LongArray,
                   focus: LongArray, symbDurs: Map<Long, Long>, types: Boolean = true, cancelled: () -> Boolean = { false },
                   retime: ((FloatArray) -> Boolean)? = null, parts: Parts? = null): Synth {
        check(mel != null) { "модели не загружены" }   // ensureLoaded(pack) зовёт сервис — какой пак, знает только он
        lastUseAt = android.os.SystemClock.elapsedRealtime()
        val n = seq.size.toLong()
        val t = System.nanoTime()
        // 11 аргументов как у v5_ru; type_ids и focus_mask (12-й и 13-й) есть только у v5_5_ru
        val args = arrayListOf(
            IValue.from(Tensor.fromBlob(seq, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(longArrayOf(speakerId.toLong()), longArrayOf(1))),
            IValue.from(sampleRate.toLong()),
            if (symbDurs.isEmpty()) IValue.optionalNull() else IValue.dictLongKeyFrom(symbDurs.mapValues { IValue.from(it.value) }),
            IValue.from(Tensor.fromBlob(rates, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(pitches, longArrayOf(1, n))),
            IValue.optionalNull(),
            IValue.optionalNull(),
            IValue.from("cpu"),
            IValue.from(-1L),
            IValue.from(false))
        if (types) {
            args += IValue.from(Tensor.fromBlob(typeIds, longArrayOf(1, n)))
            args += if (focus.all { it == 0L }) IValue.optionalNull() else IValue.from(Tensor.fromBlob(focus, longArrayOf(1, n)))
        }
        fun mel(): Array<IValue> {
            if (cancelled()) throw java.util.concurrent.CancellationException()
            melCalls.incrementAndGet(); beforeMel?.invoke()
            return mel!!.forward(*args.toTypedArray()).toTuple()
        }
        var out = mel()
        if (retime != null && retime(out[1].toTensor().dataAsFloatArray)) {
            args[4] = IValue.from(Tensor.fromBlob(rates, longArrayOf(1, n)))
            out = mel()
        }
        val melT = out[0].toTensor()
        // forward не прерывается: фразу, которую чтец уже перебил, хотя бы не досчитываем бэкбоном (около половины времени)
        if (cancelled()) throw java.util.concurrent.CancellationException()
        val durs = out[1].toTensor().dataAsFloatArray
        val frames = melT.shape()[2].toInt()
        parts?.begin?.invoke(durs, frames)
        val tb = System.nanoTime(); var first = 0L; var windows = 0; var inBackbone = 0L
        val bands = melT.shape()[1].toInt(); val melA = melT.dataAsFloatArray
        val spf = sampleRate / 80   // сэмплов в кадре
        val audio = FloatArray(frames * spf)
        // hid - выход бэкбона с кадра base до done; звук отдан до кадра sent
        var hid = FloatArray(0); var base = 0; var done = 0; var sent = 0
        while (done < frames) {
            if (windows > 0 && cancelled()) throw java.util.concurrent.CancellationException()
            val left = frames - done
            // короткий остаток не отдельным окном: поля стоят дороже него
            val n1 = (parts?.size?.invoke(left) ?: left).let { if (it >= left || left - it < REACH) left else it }
            val to = done + n1; val a = maxOf(0, done - REACH); val b = minOf(frames, to + REACH)
            val x = if (a == 0 && b == frames) melA else FloatArray(bands * (b - a)).also { for (k in 0 until bands) System.arraycopy(melA, k * frames + a, it, k * (b - a), b - a) }
            val t1 = System.nanoTime()
            val h = backbone!!.forward(EValue.from(org.pytorch.executorch.Tensor.fromBlob(x, longArrayOf(1, bands.toLong(), (b - a).toLong()))))[0].toTensor()
            val spent = System.nanoTime() - t1; inBackbone += spent; windows++
            lastBackbone = tb..t1 + spent
            (spent / 1e6f / (b - a)).let { frameCost = if (frameCost == 0f) it else frameCost * 0.7f + it * 0.3f }
            val hA = h.dataAsFloatArray; val w = hA.size / (b - a)
            hid = if (done == base && a == done && b == to) hA else FloatArray((to - base) * w).also {
                System.arraycopy(hid, 0, it, 0, (done - base) * w); System.arraycopy(hA, (done - a) * w, it, (done - base) * w, n1 * w) }
            val y = head!!.forward(IValue.from(Tensor.fromBlob(hid, longArrayOf(1, (to - base).toLong(), w.toLong()))), IValue.from(sampleRate.toLong()),
                IValue.from(0.0), IValue.from(true)).toTensor().dataAsFloatArray
            // последние кадры окна iSTFT складывает со следующими: отдадим их с ним
            val end = if (to == frames) frames else to - HEAD_REACH
            System.arraycopy(y, (sent - base) * spf, audio, sent * spf, (end - sent) * spf)
            if (parts != null) {
                if (first == 0L) first = System.nanoTime()
                parts.part(if (sent == 0 && end == frames) audio else audio.copyOfRange(sent * spf, end * spf))
            }
            sent = end; done = to
            val from = maxOf(base, sent - HEAD_REACH)
            if (done < frames) hid = hid.copyOfRange((from - base) * w, hid.size)
            base = from
        }
        backboneMs.addAndGet(inBackbone / 1_000_000)
        liteMs.addAndGet((System.nanoTime() - t - inBackbone) / 1_000_000)
        Log.i(TAG, "forward ${(System.nanoTime() - t) / 1_000_000} мс, звук ${audio.size * 1000L / sampleRate} мс, $n симв." +
            if (windows > 1) ", окон $windows, первое через ${(first - t) / 1_000_000} мс (мел ${(tb - t) / 1_000_000})" else "")
        return Synth(audio, durs)
    }

    companion object {
        private const val VOICE_IDLE_MS = 20_000L
        private fun softmaxRows(t: Tensor): Array<FloatArray> {
            val rows = t.shape()[0].toInt(); val cols = t.shape()[1].toInt(); val d = t.dataAsFloatArray
            return Array(rows) { r ->
                val row = FloatArray(cols) { d[r * cols + it] }
                val max = row.max(); val e = row.map { exp((it - max).toDouble()) }; val s = e.sum()
                FloatArray(cols) { (e[it] / s).toFloat() }
            }
        }

        /** Выход акцентора: (ударение, «ё») по словам. Акцентор пака может отдать один тензор или кортеж с None
         * вторым (silero-stress bel/ukr: `(logits, None)`) — тогда «ё» пустые строки той же длины. */
        fun accentorOut(out: IValue): Pair<Array<FloatArray>, Array<FloatArray>> {
            val parts = if (out.isTuple) out.toTuple() else arrayOf(out)
            val stress = softmaxRows(parts[0].toTensor())
            val yo = parts.getOrNull(1)?.takeIf { it.isTensor }?.let { softmaxRows(it.toTensor()) } ?: Array(stress.size) { FloatArray(0) }
            return stress to yo
        }

        /** Время forward с запуска процесса: mel + head (TorchScript Lite) и бэкбон (ExecuTorch) — для Perf. */
        val liteMs = java.util.concurrent.atomic.AtomicLong()
        val backboneMs = java.util.concurrent.atomic.AtomicLong()
        /** Один экземпляр на процесс: сервис и настройки живут в одном процессе, и «Разбор» берёт те же
         * акцентор и BERT, что синтез, а не вторую копию на 50 МБ. Жизнью управляет сервис (выгрузка по
         * простою, onDestroy); release() лишь снимает модули, следующий ensure* грузит заново. */
        @Volatile private var instance: SileroModels? = null
        fun shared(context: Context): SileroModels =
            instance ?: synchronized(this) { instance ?: SileroModels(context.applicationContext).also { instance = it } }

        /** Тройка задач плеера книги, своя и при том же паке: forward не прерывается (~7 мс на символ на A32), и фраза
         * экранного чтеца ждала бы досчета куска книги (2,6 с против 0,4 на длинных предложениях). Жизнь — hold/unhold и
         * releaseIfIdle этого экземпляра; монитор свой, порядок мониторов: плеер, потом [shared].
         * Бэкбоны считают одновременно, потому что в нашем AAR у каждой модели своя рабочая память XNNPACK и свой пул потоков
         * (tools/executorch-1.5.0.patch): в штатном они общие на процесс, и бэкбон чтеца с книгой занимал до 0,8-1,6 с вместо 0,2.
         * Веса у двух троек одного пака общие. Проверяет SynthJobDeviceTest.srBackboneNotBlockedByBook. */
        @Volatile private var playerInstance: SileroModels? = null
        fun player(context: Context): SileroModels =
            playerInstance ?: synchronized(this) { playerInstance ?: SileroModels(context.applicationContext, withStress = false).also { playerInstance = it } }

        /** Сколько раз запускался mel, для тестов. */
        @androidx.annotation.VisibleForTesting val melCalls = java.util.concurrent.atomic.AtomicLong()

        /** Подмена сбоя forward в тестах: зовется перед каждым mel. */
        // PyTorch и ExecuTorch проверяют и ставят загрузчик библиотек каждый сам, без общего замка; второй раз он бросает исключение, и
        // класс не загрузится до конца процесса. Модули грузятся разом ([ensureLoaded]), поэтому ставим заранее.
        init { if (!NativeLoader.isInitialized()) NativeLoader.init(SystemDelegate()) }

        @androidx.annotation.VisibleForTesting @Volatile var beforeMel: (() -> Unit)? = null

        /** Потоки forward. Правило fast_cores (вкл. по умолчанию) — по числу быстрых ядер, выключено — все.
         * Redmi Note 13 5G (Dimensity 6080, 2×A76 + 6×A55, sysfs показывает 4 быстрых): forward на 1/2/4/6/8
         * потоках = 416/269/207/257/562 мс при 2,3/2,7/3,7/6,4/17 с процессорного времени на запрос —
         * медленные ядра только вредят. Galaxy A32 (2×A75 + 6×A55): 2 потока 1009 мс против 776 мс на всех,
         * процессорного времени 1,9 с против 4,7 с. Mobile-сборка PyTorch пересоздаёт pthreadpool на каждый
         * setNumThreads, менять можно между запросами; у ExecuTorch потоки задаются при загрузке — перегружаем backbone.
         * Число одно на процесс: пул PyTorch Lite и пул ExecuTorch для операций вне XNNPACK общие на все тройки, загрузка
         * бэкбона с другим числом пересоздает второй (_unsafe_reset_threadpool). У XNNPACK пул свой у каждой модели, числом он
         * берется с общего на загрузке метода. */
        @Volatile var threads = 0; private set
        fun useThreads(context: Context, n: Int) {
            if (n == threads) return
            val s = shared(context); val p = player(context)
            synchronized(p) { synchronized(s) {
                if (n == threads) return
                // прогрев грузит бэкбон при threads = 0, то есть на fastCores: первый запрос с тем же числом не перегружает его
                val was = threads.takeIf { it > 0 } ?: fastCores
                threads = n; normalNice { LitePyTorchAndroid.setNumThreads(n) }; SileroTtsService.note("потоков синтеза: $n")
                // сначала снять оба, потом грузить: свой пул XNNPACK у бэкбона остается прежнего размера до перезагрузки
                if (n != was) listOf(s, p).filter { it.dropBackbone() }.forEach { it.restoreBackbone() }
            } }
        }

        /** Потоки пулов ExecuTorch и PyTorch Lite наследуют nice потока, создавшего пул: поток книги (SynthJob.PLAYER_NICE) на
         * время создания возвращаем к обычному приоритету. Общие пулы нужны и чтецу, а свой пул книги с nice 9 на A32
         * чтецу почти ничего не дает и замедляет книгу (RTF 0,40 против 0,26). */
        private inline fun <T> normalNice(block: () -> T): T {
            val was = Process.getThreadPriority(Process.myTid())
            if (was <= 0) return block()
            Process.setThreadPriority(0)
            try { return block() } finally { Process.setThreadPriority(was) }
        }

        /** Программа ExecuTorch на месте целиком. Обрезанную библиотека встречает исключением C++, а оно до Java не доходит, и процесс
         * падает (tools/build_executorch_aar.sh). Заголовок (runtime/executor/program.cpp, extended_header): "ET12" с 4-го байта, "eh00"
         * с 8-го, начало сегментов с 24-го, их длина с 32-го, числа little endian. */
        internal fun whole(f: File): Boolean {
            val b = ByteArray(40)
            try { java.io.DataInputStream(f.inputStream()).use { it.readFully(b) } } catch (e: java.io.IOException) { return false }
            val n = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN); val head = String(b, 4, 8, Charsets.ISO_8859_1)
            val from = n.getLong(24); val size = n.getLong(32)
            return head == "ET12eh00" && from > 0 && size > 0 && from <= f.length() && size <= f.length() - from   // сумма двух Long переполнилась бы
        }

        /** Копия штатного бэкбона в filesDir. Одной длины мало: у вокодера 1.0 (общий, ru_voices) она та же, что у штатного
         * 17.09, и обновившиеся оставались со старым бэкбоном при новых head и tts_mel. Поэтому время файла ставим равным
         * времени установки APK и сверяем на равенство (в секундах: до Android 8 точнее не отдают), а не с часами телефона.
         * Замок один на процесс, готовая копия встает переименованием: другая тройка могла отобразить прежний файл, он живет
         * под старым inode. */
        private fun builtinBackbone(context: Context): File = synchronized(backboneLock) {
            val f = File(context.filesDir, "backbone.pte")
            val len = context.assets.openFd("silero/backbone.pte").use { it.length }
            if (!whole(f)) f.delete()   // длина и время те же, а внутри не то: копируем заново
            refreshCopy(f, len, Prefs.installTime(context), context.filesDir.usableSpace) { context.assets.open("silero/backbone.pte") }
            f
        }
        private val backboneLock = Any()
        /** Запас сверх размера копии: место занимают и другие, пока она пишется. */
        private const val SPARE_BYTES = 4L shl 20

        /** Приводит [f] к копии длиной [len] со временем [stamp]; [free] — свободное место в байтах. Прежний файл обычно лежит до
         * переименования новой копии (сорвется запись — старый цел); места на обе копии нет — удаляем его сразу. */
        internal fun refreshCopy(f: File, len: Long, stamp: Long, free: Long, open: () -> java.io.InputStream) {
            if (f.length() == len && f.lastModified() / 1000 == stamp / 1000) return
            val dir = f.parentFile!!
            // копии, брошенные убитым процессом
            dir.listFiles { x -> x.name.startsWith("backbone") && x.name.endsWith(".tmp") }?.forEach { it.delete() }
            // отображенный другой тройкой файл удаление переживает (место тогда вернется с ее выгрузкой)
            if (free < len + SPARE_BYTES) f.delete()
            val tmp = File.createTempFile("backbone", ".tmp", dir)
            try {
                open().use { i -> tmp.outputStream().use { i.copyTo(it); it.fd.sync() } }
                if (!tmp.setLastModified(stamp)) SileroTtsService.noteOnce("время файла ${f.name} не ставится: копия из APK на каждой загрузке модели")
                if (!tmp.renameTo(f)) throw java.io.IOException("не переименовать $tmp в $f")
            } finally { tmp.delete() }
        }

        /** Ядра быстрее самого медленного кластера (по cpuinfo_max_freq): 2 на A32, 4 на Dimensity 6080.
         * Все ядра, если кластер один или sysfs закрыт. Прибить потоки к ядрам из Java нельзя,
         * планировщик сам сажает тяжёлые потоки на быстрые. */
        val fastCores: Int by lazy {
            val freqs = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.mapNotNull { runCatching { File(it, "cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull() }
                ?: emptyList()
            val fast = freqs.minOrNull()?.let { m -> freqs.count { it > m } } ?: 0
            if (fast > 0) fast else Runtime.getRuntime().availableProcessors()
        }
        const val TAG = "RuVoice"
        /** Столько кадров с каждой стороны видит бэкбон: входная свертка и 8 блоков ConvNeXt, ядро у всех 7. */
        const val REACH = 27
        /** Столько соседних кадров складывает iSTFT (окно 4 шага) с запасом на фильтр 24 и 8 кГц. */
        private const val HEAD_REACH = 4
        const val FRAME_MS = 12.5f
        // json (2.5 МБ) разбирается один раз на процесс — не на каждый SileroModels(context).
        @Volatile private var shared: SileroData? = null
        /** Свой: замок companion нужен [shared] и [player] на главном потоке, а разбор - почти секунда. */
        private val dataLock = Any()
        // shared — только когда загружены и словари: кто получил data, сразу читает с «ё» и твёрдым «э».
        fun data(context: Context): SileroData = shared ?: synchronized(dataLock) {
            shared ?: run {
                val ctx = context.applicationContext
                val t = System.nanoTime()
                val d = SileroData(StressBin.File(asset(ctx, "silero/stress.bin")))
                Log.i(TAG, "stress.bin: ${(System.nanoTime() - t) / 1_000_000} мс")
                // Морфология для нормализатора — mmap ассета, один раз на процесс.
                Normalizer.morph = runCatching { Morph.open(ctx) }.onFailure { e -> Log.e(TAG, "morph.bin не открылся", e) }.getOrNull()
                YoDict.shared = YoDict(d.yo)
                HardE.shared = runCatching { HardE.open(ctx) }.onFailure { e -> Log.e(TAG, "hard_e.txt не открылся", e) }.getOrNull()
                Emoji.shared = runCatching { Emoji.open(ctx) }.onFailure { e -> Log.e(TAG, "emoji_ru.tsv не открылся", e) }.getOrNull()
                SymbolNames.cldr = runCatching { SymbolNames.open(ctx) }.onFailure { e -> Log.e(TAG, "symbols_ru.tsv не открылся", e) }.getOrNull()
                // белорусские и украинские имена эмодзи и знаков (по 170 КБ) читает слой своего языка при первом обращении:
                // русскому пользователю без паков они не нужны
                AssetTable.context = ctx
                d.also { shared = it }
            }
        }

        /** mmap несжатого ассета (build.gradle noCompress «bin»); сжатый — читаем целиком. */
        private fun asset(ctx: Context, name: String): java.nio.ByteBuffer = try {
            ctx.assets.openFd(name).use { fd -> fd.createInputStream().channel.use { it.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length) } }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "$name без mmap, читаем целиком: $e")
            java.nio.ByteBuffer.wrap(ctx.assets.open(name).use { it.readBytes() })
        }

        @Volatile private var speakerNames: Set<String>? = null
        /** Имена штатных голосов из заголовка stress.bin — без data(): система при подключении читалки спрашивает
         * голос по умолчанию и шлёт первую фразу только после ответа, а data() ещё и инициализирует Normalizer (~0,7 с). */
        fun speakers(context: Context): Set<String> = shared?.speakers?.keys ?: speakerNames
            ?: org.json.JSONObject(StressBin.File(asset(context.applicationContext, "silero/stress.bin")).head).getJSONObject("speakers")
                .keys().asSequence().toSet().also { speakerNames = it }
    }
}
