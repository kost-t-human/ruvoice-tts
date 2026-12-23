package ru.kost.ruvoice

import ru.kost.ruvoice.text.*
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Половина tools/compare_versions.py на JVM: абзацы через полный разбор той версии, с которой собрана. В сборку приложения не
 * входит: скрипт кладет файл в тесты своей временной копии. Поэтому здесь только то, что есть и у старых версий (не раньше 1.1.0).
 *
 * Запуск: CompareProbeKt <assets> <папка для списков> <вход "номер TAB абзац"> <выход> <потоков> <digest|ask>
 * digest: вместо нейросетей заглушка, на строку - хеш всего, что ушло в модель, и всех вопросов к нейросетям.
 * ask: акцентор и омографы спрашиваются у скрипта (вопрос в stdout, ответ в stdin), на строку - куски абзаца.
 */
private const val SEP = "\u0001"

private class Asked : StressModels {
    var log = StringBuilder()
    override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> {
        log.append("A").append(words)
        return Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) })
    }
    override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray {
        log.append("H").append(ids.map { it.toList() })
        return FloatArray(ids.size)
    }
}

private object Real : StressModels {
    private fun ask(q: String): String = synchronized(this) { println(q); System.out.flush(); readLine() ?: error("скрипт не ответил") }
    private fun rows(s: String) = s.split(';').map { r -> if (r.isEmpty()) FloatArray(0) else r.split(' ').map { it.toFloat() }.toFloatArray() }.toTypedArray()
    override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> =
        ask("A\t" + words.joinToString(SEP)).split('|').let { rows(it[0]) to rows(it[1]) }
    override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray): FloatArray =
        rows(ask("H\t" + listOf(ids.joinToString(";") { it.joinToString(" ") }, starts.joinToString(" "), ends.joinToString(" ")).joinToString("|")))[0]
}

fun main(a: Array<String>) {
    val assets = File(a[0]); val home = File(a[1]); val digest = a[5] == "digest"
    fun asset(p: String) = File(assets, p)
    val d = SileroData(asset("silero/silero_ru.json").readText())
    // общие таблицы - как SileroModels.data()
    Normalizer.morph = Morph.open(asset("morph.bin"))
    YoDict.shared = asset("eyo_safe.txt").bufferedReader().useLines { YoDict(it) }
    HardE.shared = HardE(asset("hard_e.txt").readLines())
    Emoji.shared = asset("emoji_ru.tsv").bufferedReader().useLines { Emoji(it) }
    SymbolNames.cldr = asset("symbols_ru.tsv").bufferedReader().useLines { SymbolNames.parse(it) }
    // списки - как у только что поставленного приложения
    Dicts.migrate(home, Prefs.DEFAULT_REPLACE)
    Dicts.installSystem(home) { p -> asset(p).takeIf { it.isFile }?.readText() }
    fun files(kind: Dicts.Kind) = Dicts.forLang(Dicts.files(home, kind).filter { Dicts.name(it) != Dicts.REMOVED }, "ru")
    val dict = DictCache.stress(files(Dicts.Kind.STRESS))
    val replace = DictCache.replacements(files(Dicts.Kind.REPLACE), stress = files(Dicts.Kind.STRESS))
    val rules = Rules()

    class Worker { val asked = Asked(); val stress = Stress(d, if (digest) asked else Real, dict, rules) }
    val own = ThreadLocal.withInitial { Worker() }

    /** Кусок: пауза после него, тип фразы, пометки слов, реплика ли - и текст, каким его получает модель. */
    fun said(seg: Segment, s: Stress): String {
        var t = if (rules.on("exclaim")) Marks.exclaim(seg.text) else seg.text
        if (rules.on("question") && SentenceType.classify(t, d, rules) == "general_q") t = Marks.question(t)
        val marks = Marks.parse(t, rules.focusLevel)
        val (end, dot) = s.modelEnd(Pipeline.accent(seg.text, d, s, d.allowed, rules))
        val strong = marks.words.filter { it.second != Marks.NONE }.joinToString(" ") { "${it.first}=${it.second}" }
        return listOf(seg.breakMs, SentenceType.classify(marks.text, d, rules), seg.speech, dot, strong, s.forModel(s.stretchShort(end))).joinToString("\u0002")
    }
    fun line(l: String): String {
        val id = l.substringBefore('\t'); val w = own.get(); w.asked.log = StringBuilder()
        val out = try { Pipeline.plan(l.substringAfter('\t'), d, 100, 300, replace, rules).joinToString(SEP) { said(it, w.stress) } }
            catch (e: Exception) { "ОШИБКА ${e.javaClass.simpleName}" }
        return id + "\t" + (if (digest) java.security.MessageDigest.getInstance("MD5").digest((out + w.asked.log).toByteArray()).joinToString("") { "%02x".format(it) } else out)
    }

    val pool = Executors.newFixedThreadPool(a[4].toInt())
    File(a[3]).bufferedWriter().use { w ->
        File(a[2]).useLines { all ->
            for (big in all.chunked(20000)) for (f in big.chunked(100).map { c -> pool.submit(Callable { c.map(::line) }) }) for (r in f.get()) { w.write(r); w.write("\n") }
        }
    }
    pool.shutdown()
}
