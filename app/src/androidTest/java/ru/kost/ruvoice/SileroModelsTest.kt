package ru.kost.ruvoice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.text.SentenceType
import ru.kost.ruvoice.text.Stress
import org.json.JSONArray
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class SileroModelsTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx = InstrumentationRegistry.getInstrumentation().context

    /** Звук окнами тот же, что целиком, на всех частотах; части по порядку складываются в него же. */
    @Test fun windowsSameSound() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val m = SileroModels(ctx); m.ensureLoaded(null)
        val seq = m.data.sym.sequence("п+оздним в+ечером ст+арый смотр+итель з+апер вор+ота, над рек+ой поднин+ался тум+ан, соб+ака л+аяла у сар+ая."); val n = seq.size
        fun say(sr: Int, parts: SileroModels.Parts?) = m.synthesize(seq, 4, sr, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap(), parts = parts).audio
        for (sr in listOf(48000, 24000, 8000)) {
            val whole = say(sr, null); val got = ArrayList<FloatArray>(); var frames = 0
            val all = say(sr, SileroModels.Parts({ _, f -> frames = f }, { 40 }, { got += it }))
            assertEquals(whole.size, frames * (sr / 80)); assertTrue("${got.size}", got.size > 3)
            val joined = got.fold(FloatArray(0)) { a, b -> a + b }
            assertEquals(whole.size, joined.size)
            val d = whole.indices.maxOf { maxOf(kotlin.math.abs(whole[it] - all[it]), kotlin.math.abs(whole[it] - joined[it])) }
            android.util.Log.i("RuVoiceTest", "BENCH окна $sr: расхождение $d, частей ${got.size}")
            assertTrue("$sr: $d", d < 1e-3f)
        }
        m.release()
    }

    @Test fun loadsAndSynthesizes() {
        val m = SileroModels(ctx)
        val t0 = System.currentTimeMillis(); m.ensureLoaded(); val loadMs = System.currentTimeMillis() - t0
        val seq = m.data.sequence("прив+ет, м+ир.")
        val n = seq.size
        val t1 = System.currentTimeMillis()
        val audio = m.synthesize(seq, 4, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap()).audio
        val synthMs = System.currentTimeMillis() - t1
        val t2 = System.currentTimeMillis()
        m.synthesize(seq, 4, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap())
        val warmMs = System.currentTimeMillis() - t2
        android.util.Log.i("RuVoiceTest", "load=${loadMs}ms synth=${synthMs}ms warm=${warmMs}ms len=${audio.size / 48}ms rtf=${warmMs * 48f / audio.size}")
        // эталон с десктопа (tools/export_silero.py); backbone.pte в XNNPACK на ARM даёт до 6e-3 разницы
        val ref = testCtx.assets.open("golden_audio.f32").readBytes().let { b ->
            FloatArray(b.size / 4).also { java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) } }
        assertEquals(ref.size, audio.size)
        var d = 0f; for (i in ref.indices) d = maxOf(d, Math.abs(ref[i] - audio[i]))
        assertTrue("maxdiff $d", d < 0.02f)
        m.release(); assertFalse(m.isLoaded)
    }

    /** Копия бэкбона от прошлой версии той же длины (обновление до 1.0) перекопируется из APK. */
    @Test fun staleBackboneRecopied() {
        val m = SileroModels(ctx); m.ensureLoaded(); m.release()
        val f = java.io.File(ctx.filesDir, "backbone.pte")
        assertTrue(f.setLastModified(1000L))
        m.ensureLoaded(); m.release()
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        assertTrue("mtime ${f.lastModified()} < $installed", f.lastModified() >= installed)
    }

    private val installed get() = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    private val backbone = java.io.File(ctx.filesDir, "backbone.pte")
    private fun inode(f: java.io.File) = android.system.Os.stat(f.path).st_ino
    private fun synth(m: SileroModels, text: String = "прив+ет, м+ир."): FloatArray = synchronized(m) {
        val seq = m.data.sequence(text); val n = seq.size
        m.synthesize(seq, 4, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap()).audio
    }

    /** Свежесть копии бэкбона не зависит от часов телефона: время файла равно времени установки APK, и вторая загрузка
     * файл не трогает. Раньше сравнивалось с временем записи: часы перевели назад, и копия шла на каждой загрузке. */
    @Test fun backboneFreshnessIgnoresClock() {
        val m = SileroModels.player(ctx)
        m.release(); backbone.delete()
        try {
            m.ensureLoaded(); m.release()
            assertEquals("время файла", installed / 1000, backbone.lastModified() / 1000)
            val was = inode(backbone)
            m.ensureLoaded()
            assertEquals("переписан при второй загрузке", was, inode(backbone))
            assertEquals(installed / 1000, backbone.lastModified() / 1000)
        } finally { m.release() }
    }

    /** Одна тройка читает отображенный файл, вторая находит его устаревшим: новая копия под новым inode, старое отображение цело. */
    @Test fun recopyKeepsMappedFile() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        s.release(); p.release()
        try {
            p.ensureLoaded()
            val ref = synth(p); val was = inode(backbone)
            assertTrue(backbone.setLastModified(1000L))
            s.ensureLoaded()
            assertNotEquals("файл переписан на месте, под чужим отображением", was, inode(backbone))
            assertArrayEquals(ref, synth(p), 0f); assertArrayEquals(ref, synth(s), 0f)
        } finally { s.release(); p.release() }
    }

    /** Обе тройки грузятся разом: файла нет, потом лежит устаревший той же длины (с чужим содержимым) и брошенная копия. */
    @Test fun coldLoadsOfBothTriples() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        s.release(); p.release()
        try {
            s.ensureLoaded(); val ref = synth(s); val len = backbone.length()
            for (stale in listOf(false, true)) repeat(3) { n ->
                s.release(); p.release(); backbone.delete()
                if (stale) {
                    java.io.RandomAccessFile(backbone, "rw").use { it.setLength(len) }
                    assertTrue(backbone.setLastModified(1000L))
                    java.io.File(ctx.filesDir, "backbone123.tmp").writeText("обрывок")
                }
                val go = java.util.concurrent.CyclicBarrier(2)
                val errs = java.util.Collections.synchronizedList(ArrayList<Throwable>())
                val out = arrayOfNulls<FloatArray>(2)
                listOf(s, p).mapIndexed { i, m -> Thread {
                    go.await()
                    try { m.ensureLoaded(); out[i] = synth(m) } catch (e: Throwable) { errs += e }
                }.apply { start() } }.forEach { it.join(120_000) }
                assertTrue("stale=$stale $n: $errs", errs.isEmpty())
                for (o in out) assertArrayEquals("stale=$stale $n", ref, o, 0f)
                assertEquals(len, backbone.length())
                assertEquals("остались копии", listOf("backbone.pte"), ctx.filesDir.list()!!.filter { it.startsWith("backbone") })
            }
        } finally { s.release(); p.release() }
    }

    /** nice потоков процесса по tid. */
    private fun nices(): Map<Int, Int> = java.io.File("/proc/self/task").list()!!.mapNotNull { tid ->
        runCatching { tid.toInt() to java.io.File("/proc/self/task/$tid/stat").readText().substringAfterLast(')').trim().split(' ')[16].toInt() }.getOrNull()
    }.toMap()

    /** Рабочие потоки пулов наследуют nice создавшего потока: созданные задачей книги (nice 9) не должны замедлить фразы
     * чтеца (пулы PyTorch Lite и ExecuTorch общие) и саму книгу (пул XNNPACK у каждой модели свой). */
    @Test fun threadPoolNotCreatedAtPlayerNice() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        s.ensureLoaded(); p.ensureLoaded()
        val was = SileroModels.threads.takeIf { it > 0 } ?: SileroModels.fastCores
        try {
            val before = nices().keys
            var own = 99; var err: Throwable? = null
            Thread {
                android.os.Process.setThreadPriority(9)
                try { SileroModels.useThreads(ctx, was + 2); synth(s); synth(p) } catch (e: Throwable) { err = e }
                own = android.os.Process.getThreadPriority(android.os.Process.myTid())
                val fresh = nices().filterKeys { it !in before && it != android.os.Process.myTid() }
                android.util.Log.i("RuVoiceTest", "новые потоки, nice: ${fresh.values}")
                if (err == null) err = runCatching {
                    assertTrue("новых потоков нет", fresh.isNotEmpty())
                    assertTrue("потоки пула с nice книги: $fresh", fresh.values.none { it > 0 })
                }.exceptionOrNull()
            }.apply { start(); join(120_000) }
            err?.let { throw it }
            assertEquals("приоритет вызвавшего потока", 9, own)
        } finally { SileroModels.useThreads(ctx, was); s.release(); p.release() }
    }

    /** Смена числа потоков, когда бэкбон одной тройки не грузится: вторая тройка обязана перейти на новое число,
     * а сломанная - выгрузиться целиком, чтобы следующий запрос загрузил ее заново. Сбой - пропавший файл: на .pte с
     * битым заголовком процесс падает в нативном коде, исключение ExecuTorch до Java не доходит. */
    @Test fun threadChangeSurvivesBrokenBackbone() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        s.release(); p.release()
        val dir = java.io.File(ctx.cacheDir, "broken_pack").apply { deleteRecursively(); mkdirs() }
        val was = SileroModels.threads.takeIf { it > 0 } ?: SileroModels.fastCores
        try {
            for (n in Packs.MODEL_FILES) ctx.assets.open("silero/$n").use { i -> java.io.File(dir, n).outputStream().use { i.copyTo(it) } }
            val json = JSONObject(testCtx.assets.open("golden_pack.json").bufferedReader().readText()).getJSONObject("pack").put("id", "broken_pack")
            val pack = Pack(json.toString(), dir)
            for (broken in listOf(s, p)) {
                val good = if (broken === s) p else s
                s.release(); p.release()
                broken.ensureLoaded(pack); good.ensureLoaded(); val ref = synth(good)
                assertTrue(java.io.File(dir, "backbone.pte").renameTo(java.io.File(dir, "gone")))
                SileroModels.useThreads(ctx, if (broken === s) was + 1 else was)
                assertFalse("сломанная тройка не выгружена", broken.loaded)
                assertTrue(good.loaded)
                assertEquals(ref.size, synth(good).size)
                broken.ensureLoaded(); assertEquals(ref.size, synth(broken).size)
                assertTrue(java.io.File(dir, "gone").renameTo(java.io.File(dir, "backbone.pte")))
            }
        } finally { SileroModels.useThreads(ctx, was); s.release(); p.release(); dir.deleteRecursively() }
    }

    /** Пак штатного голоса, у которого затерта сигнатура делегата XNNPACK номер [delegate] (их 10): бэкбон читается, но не собирается. */
    private fun brokenPack(delegate: Int): Pack {
        val dir = java.io.File(ctx.cacheDir, "broken_pack").apply { deleteRecursively(); mkdirs() }
        for (n in Packs.MODEL_FILES) ctx.assets.open("silero/$n").use { i -> java.io.File(dir, n).outputStream().use { i.copyTo(it) } }
        java.io.RandomAccessFile(java.io.File(dir, "backbone.pte"), "rw").use { f ->
            val b = f.channel.map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, f.length())
            val magic = "XH00".toByteArray()
            val at = (0..b.limit() - 4).asSequence().filter { i -> magic.indices.all { b.get(i + it) == magic[it] } }.elementAt(delegate)
            for (i in magic.indices) b.put(at + i, 0)
        }
        val json = JSONObject(testCtx.assets.open("golden_pack.json").bufferedReader().readText()).getJSONObject("pack").put("id", "broken_pack")
        return Pack(json.toString(), dir)
    }

    private fun assertBroken(m: SileroModels, pack: Pack) {
        val e = runCatching { m.ensureLoaded(pack) }.exceptionOrNull()
        android.util.Log.i("RuVoiceTest", "битый делегат: $e")
        assertNotNull("бэкбон с битым делегатом загрузился", e)
        assertFalse(m.loaded)
    }

    /** Делегат бэкбона не собирается: загрузка бросает исключение, а не роняет процесс из forward, и следующая загрузка
     * штатного голоса работает. */
    @Test fun brokenDelegateIsException() {
        val m = SileroModels.player(ctx); m.release()
        val pack = brokenPack(0)
        try {
            assertBroken(m, pack)
            m.ensureLoaded(); assertTrue(synth(m).isNotEmpty())
        } finally { m.release(); pack.dir.deleteRecursively() }
    }

    /** Файл бэкбона обрезан, остальные модули целы: ошибка, а не падение процесса; штатный с испорченным началом копируется заново. */
    @Test fun cutBackboneIsException() {
        val m = SileroModels.player(ctx); m.release(); val pack = brokenPack(0)
        fun cut(f: java.io.File, change: (java.io.RandomAccessFile) -> Unit) = java.io.RandomAccessFile(f, "rw").use(change)
        try {
            cut(java.io.File(pack.dir, "backbone.pte")) { it.setLength(it.length() / 2) }; assertBroken(m, pack)
            m.ensureLoaded(); val ref = synth(m); m.release(); SileroModels.shared(ctx).release()
            val at = backbone.lastModified(); cut(backbone) { it.write(ByteArray(64)) }; assertTrue(backbone.setLastModified(at))
            m.ensureLoaded(); assertArrayEquals(ref, synth(m), 0f)
        } finally { m.release(); pack.dir.deleteRecursively() }
    }

    /** Загрузка бэкбона плеера сорвалась на первом, среднем или последнем делегате, а чтец загружен: его следующий forward
     * дает тот же звук. Кэш весов XNNPACK у троек общий, и сбой оставлял его незавершенным: forward чтеца ронял процесс. */
    @Test fun brokenLoadKeepsNeighbour() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        p.release(); s.release()
        try {
            s.ensureLoaded(); val ref = synth(s)
            for (k in listOf(0, 5, 9)) { assertBroken(p, brokenPack(k)); assertArrayEquals("делегат $k", ref, synth(s), 0f) }
            p.ensureLoaded(); assertArrayEquals(ref, synth(p), 0f)
        } finally { p.release(); s.release(); java.io.File(ctx.cacheDir, "broken_pack").deleteRecursively() }
    }

    /** То же, но сбой приходит, пока чтец считает: forward идут подряд, загрузки плеера срываются поверх них. */
    @Test fun brokenLoadDuringNeighbourForward() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        p.release(); s.release()
        val text = "п+оздним в+ечером ст+арый смотр+итель з+апер вор+ота, над рек+ой поднимался тум+ан."
        val pack = brokenPack(5)
        val runs = java.util.Collections.synchronizedList(ArrayList<LongRange>())
        val fails = ArrayList<Long>()
        var stop = false; var bad: Throwable? = null
        try {
            s.ensureLoaded(); val ref = synth(s, text)
            val sr = Thread { try { while (!stop) { assertArrayEquals(ref, synth(s, text), 0f); runs += s.lastBackbone } } catch (e: Throwable) { bad = e } }.apply { start() }
            try { for (n in 0 until 12) { Thread.sleep(50L + n * 37); assertBroken(p, pack); fails += System.nanoTime() } }
            finally { Thread.sleep(500); stop = true; sr.join(60_000) }
            val hits = fails.count { f -> runs.any { f in it } }
            android.util.Log.i("RuVoiceTest", "сбой загрузки поверх forward соседа: фраз ${runs.size}, сбоев внутри бэкбона $hits из 12")
            assertNull(bad); assertTrue("ни один сбой не попал внутрь бэкбона", hits > 0)
        } finally { p.release(); s.release(); pack.dir.deleteRecursively() }
    }

    /** Сервис ушел в простой, пока плеер держал свою тройку: акцентор и BERT остались книге. Плеер отпустил свою, и они
     * сняты; тройку чтеца, если она загружена, плеер не трогает. */
    @Test fun playerReleaseFreesStress() {
        val s = SileroModels.shared(ctx); val p = SileroModels.player(ctx)
        s.release(); p.release()
        try {
            s.ensureLoaded(); p.hold(); p.ensureLoaded()
            assertTrue(s.releaseIfIdle())
            assertFalse(s.loaded); assertTrue("ударения нужны книге", s.stressLoaded)
            p.unhold(); assertTrue(p.releaseIfIdle())
            assertFalse("акцентор и BERT остались в памяти", s.stressLoaded)
            s.ensureLoaded(); p.ensureLoaded()
            assertTrue(p.releaseIfIdle())
            assertTrue("сняли тройку чтеца", s.loaded); assertTrue(s.stressLoaded)
        } finally { while (!p.releaseIfIdle()) p.unhold(); s.release() }
    }

    @Test fun goldenStressMatches() {
        val m = SileroModels(ctx); m.ensureLoaded()
        val golden = JSONArray(testCtx.assets.open("golden.json").bufferedReader().readText())
        val stress = Stress(m.data, m, rules = ru.kost.ruvoice.text.Rules(off = setOf("gram"))) // эталон — чистый Silero Stress
        val bad = ArrayList<String>()
        stress.apply(golden.getJSONObject(0).getString("prepared")) // прогрев
        var total = 0L; var chars = 0; var slowest = ""; var slowestMs = 0L
        for (i in 0 until golden.length()) {
            val o = golden.getJSONObject(i)
            val t = System.nanoTime()
            val got = stress.apply(o.getString("prepared"))
            val ms = (System.nanoTime() - t) / 1_000_000
            total += ms; chars += o.getString("prepared").length
            if (ms > slowestMs) { slowestMs = ms; slowest = o.getString("prepared").take(40) }
            if (got != o.getString("accented")) bad += "${o.getString("prepared")}\n  ожидалось: ${o.getString("accented")}\n  получено:  $got"
        }
        android.util.Log.i("RuVoiceTest", "stress: ${golden.length()} фраз, $chars симв., ${total} мс, самая долгая ${slowestMs} мс «$slowest»")
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** Пак cis_ru: zip заранее `adb push dist/ruvoice-pack-cis_ru.zip /data/local/tmp/` (без файла кейс пропускается).
     * Ставит пак в filesDir приложения, грузит его тройку, синтезирует golden-фразу, возвращается к штатной. */
    @Test fun packSynthesizesAndSwitchesBack() {
        val zip = java.io.File("/data/local/tmp/ruvoice-pack-cis_ru.zip")
        org.junit.Assume.assumeTrue("нет $zip", zip.isFile)
        val pack = zip.inputStream().use { Packs.install(it, ctx.filesDir) }
        val golden = org.json.JSONObject(testCtx.assets.open("golden_pack.json").bufferedReader().readText())
        val m = SileroModels(ctx)
        val t0 = System.currentTimeMillis(); m.ensureLoaded(pack); val loadMs = System.currentTimeMillis() - t0
        assertEquals("cis_ru", m.loadedPack)
        val seq = pack.sym.sequence(golden.getString("text"))
        val ids = golden.getJSONArray("ids").let { a -> LongArray(a.length()) { a.getLong(it) } }
        assertArrayEquals(ids, seq)
        val n = seq.size
        val t1 = System.currentTimeMillis()
        val out = m.synthesize(seq, pack.speakers.getValue(golden.getString("speaker")), 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap(), types = false)
        android.util.Log.i("RuVoiceTest", "pack load=${loadMs}ms synth=${System.currentTimeMillis() - t1}ms len=${out.audio.size / 48}ms")
        assertTrue(out.audio.size > 48000 / 2)   // «привет, мир» — больше полсекунды
        assertEquals(n, out.durs.size)
        assertTrue(out.audio.any { Math.abs(it) > 0.05f })
        // обратно на штатную: акцентор/BERT не перегружаются, тройка — штатная, эталон сходится
        m.ensureLoaded()
        assertNull(m.loadedPack)
        val seqRu = m.data.sequence("прив+ет, м+ир.")
        val ru = m.synthesize(seqRu, 4, 48000, FloatArray(seqRu.size) { 1f }, FloatArray(seqRu.size) { 1f }, LongArray(seqRu.size), LongArray(seqRu.size), emptyMap()).audio
        val ref = testCtx.assets.open("golden_audio.f32").readBytes().let { b ->
            FloatArray(b.size / 4).also { java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) } }
        assertEquals(ref.size, ru.size)
        m.release()
        Packs.delete(ctx.filesDir, "cis_ru")
    }

    /** Пак ru_voices (общий вокодер, голоса с bases): zip заранее `adb push dist/ruvoice-pack-ru_voices.zip /data/local/tmp/`.
     * Ставит пак (если его не было — потом удаляет), проверяет основы и синтезирует «я»-фразу голосом kazbek на aidar. */
    @Test fun voicesPackBasesAndSynth() {
        val zip = java.io.File("/data/local/tmp/ruvoice-pack-ru_voices.zip")
        org.junit.Assume.assumeTrue("нет $zip", zip.isFile)
        val had = Packs.installed(ctx.filesDir).any { it.id == "ru_voices" }
        val pack = zip.inputStream().use { Packs.install(it, ctx.filesDir) }
        assertEquals("aidar", pack.bases["kazbek"]); assertEquals("eugene", pack.bases["boris"]); assertNull(pack.bases["aidar"])
        val kazbek = Speaker.resolve("ru_voices/kazbek", SileroModels(ctx).data, listOf(pack))!!
        assertEquals("aidar", kazbek.base)
        val m = SileroModels(ctx); m.ensureLoaded(pack)
        val seq = pack.sym.sequence("– +я пош+ёл дом+ой.")
        val n = seq.size
        val out = m.synthesize(seq, kazbek.id, 48000, FloatArray(n) { 1f }, FloatArray(n) { 1f }, LongArray(n), LongArray(n), emptyMap(), types = true)
        assertTrue(out.audio.size > 48000 / 2); assertEquals(n, out.durs.size); assertTrue(out.audio.any { Math.abs(it) > 0.05f })
        m.release()
        if (!had) Packs.delete(ctx.filesDir, "ru_voices")
    }
}
