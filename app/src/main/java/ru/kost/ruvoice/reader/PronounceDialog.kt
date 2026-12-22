package ru.kost.ruvoice.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SpeechListener
import ru.kost.ruvoice.player.SpeechLoop
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.showStress
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Как читать слово: ударение чипом, своими словами или не читать вовсе; где это действует. "Прослушать" читает предложение
 * с этим словом и дальше до конца абзаца тем же путем, что книгу, ничего не записывая. [edits] - правки этой книги с диска,
 * [pause] - остановить чтение книги, [save] - записать: как читать и где. */
class PronounceDialog(private val ctx: Context, private val doc: BookDoc, private val p: Pronounce, private val edits: () -> List<ParaEdit>,
                      private val pause: () -> Unit, private val save: (Pronounce.Scope, String) -> Unit) {
    private val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_pronounce, null)
    private val chips: ChipGroup = view.findViewById(R.id.chips)
    private val readAs: TextView = view.findViewById(R.id.readAs)
    private val skip: MaterialCheckBox = view.findViewById(R.id.skip)
    private val scopes: RadioGroup = view.findViewById(R.id.scopes)
    private val warn: TextView = view.findViewById(R.id.warn)
    private val listen: Button = view.findViewById(R.id.listen)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(ctx)
    private val work = Executors.newSingleThreadExecutor()
    private var known = emptyList<ParaEdit>()
    /** Включенные списки: чье правило здесь сильнее. null - еще читаются или не прочитались. */
    private var rules: PronounceCheck? = null
    /** Включен ли "Основной", куда пойдет строка. */
    private var mainOff = emptySet<Dicts.Kind>()
    /** Человек уже выбрал сам: подсказка словаря его выбор не трогает. */
    private var touched = false
    /** Номер последнего изменения: ответ проверки на прежнее опоздал. */
    private var turn = 0
    @VisibleForTesting internal var preview: SpeechLoop? = null; private set
    val dialog: AlertDialog

    init {
        val vowels = DictLines.vowelPositions(p.word)
        for (pos in vowels) (LayoutInflater.from(ctx).inflate(R.layout.item_chip, chips, false) as Chip).let {
            it.id = View.generateViewId(); it.showStress(p.word, pos); it.tag = pos
            chips.addView(it)
        }
        if (vowels.isEmpty()) for (id in listOf(R.id.chipsLabel, R.id.chips)) view.findViewById<View>(id).visibility = View.GONE
        view.findViewById<RadioButton>(R.id.scopePair).run { if (p.pair == null) visibility = View.GONE else text = ctx.getString(R.string.pron_pair, p.pair) }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(ctx.getString(R.string.pron_title, p.word)).setView(view)
            .setPositiveButton(R.string.save) { _, _ -> say()?.let { save(scope(), it) } }.setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { stop(); work.shutdown() }.show()
        // свое написание с "ё": она и ударная, если слово не составное
        check(p.word.lowercase().let { w -> w.indexOf('ё').takeIf { it >= 0 && '-' !in w } } ?: vowels.singleOrNull())
        // действует последнее, что сделал человек, и это видно: чип стирает поле, буквы в поле снимают чип
        chips.setOnCheckedStateChangeListener { _, ids -> if (ids.isNotEmpty()) readAs.text = ""; touched = true; changed() }
        readAs.doAfterTextChanged { if (!it.isNullOrBlank()) chips.clearCheck(); touched = true; changed() }
        skip.setOnCheckedChangeListener { _, on -> readAs.isEnabled = !on; for (c in chipViews()) c.isEnabled = !on; touched = true; changed() }
        scopes.setOnCheckedChangeListener { _, _ -> changed() }
        listen.setOnClickListener { if (preview == null) play() else stop() }
        changed()
        work.execute {
            // список могли удалить прямо сейчас: без подсказки, но выбрать и записать можно
            val e = runCatching(edits).getOrDefault(emptyList())
            val v = hint { variants(e) }.orEmpty(); val r = hint { load(e) }
            main.post { if (dialog.isShowing) { known = e; if (r != null) { rules = r.first; mainOff = r.second }; suggest(p.here(e).firstOrNull()?.replacement, v); changed() } }
        }
    }

    private fun <T> hint(f: () -> T): T? = try { f() } catch (e: IOException) { Log.w("RuVoice", "подсказка произношения", e); null }

    private fun lang() = Speaker.lang(PlayerPrefs(ctx).voice.ifEmpty { Voices.currentName(ctx).orEmpty() }, Voices.packs(ctx))

    /** Списки голоса книги по порядку чтения. "Основного" еще нет - его место все равно известно, строка его заведет. */
    private fun load(e: List<ParaEdit>): Pair<PronounceCheck, Set<Dicts.Kind>> {
        val lang = lang()
        val off = Dicts.Kind.values().filterTo(HashSet()) { Dicts.MAIN in prefs.off(it) }
        fun files(k: Dicts.Kind) = (prefs.langDictFiles(k, lang) + Dicts.file(ctx.filesDir, k, Dicts.MAIN)).distinct()
            .sortedWith(compareBy<File> { !Dicts.isSystem(Dicts.name(it)) }.thenBy(Dicts.COLLATOR) { Dicts.name(it) })
        fun read(l: List<File>) = l.map { Dicts.name(it) to if (it.exists()) it.readLines() else emptyList() }
        val replace = prefs.langDictFiles(Dicts.Kind.REPLACE, lang); val stress = prefs.langDictFiles(Dicts.Kind.STRESS, lang)
        return PronounceCheck(p, doc, e, DictCache.userWords(replace, stress), read(files(Dicts.Kind.REPLACE)),
            read(files(Dicts.Kind.STRESS).dropWhile { Dicts.name(it) != Dicts.MAIN }.drop(1))) to off
    }

    private fun chipViews() = (0 until chips.childCount).map { chips.getChildAt(it) as Chip }
    private fun check(pos: Int?) { chipViews().firstOrNull { it.tag == pos }?.isChecked = true }
    private fun vowel(): Int? = chips.checkedChipId.takeIf { it != View.NO_ID }?.let { chips.findViewById<Chip>(it)?.tag as? Int }
    private fun scope() = when (scopes.checkedRadioButtonId) { R.id.scopePair -> Pronounce.Scope.PAIR; R.id.scopeAll -> Pronounce.Scope.ALL; else -> Pronounce.Scope.PARA }

    /** Как читать: "" - не читать, null - еще ничего не выбрано. */
    private fun say(): String? = when {
        skip.isChecked -> ""
        readAs.text.isNotBlank() -> readAs.text.toString().trim().filter { it != '=' && it != '\n' }.ifBlank { null }
        else -> vowel()?.let(p::stressed)
    }

    /** Чтения слова, которые уже известны: прежняя правка этого места, свои и системный списки, омографы и словарь ударений. */
    private fun variants(e: List<ParaEdit>): List<String> {
        val key = p.word.lowercase(); val lang = lang()
        val d = if (lang == "ru") SileroModels.shared(ctx).data else null
        return (listOfNotNull(p.here(e).firstOrNull()?.replacement, prefs.userDict(lang)[key]) +
            d?.homodict?.get(key).orEmpty() + listOfNotNull(d?.exceptions?.get(key)?.let { x -> val w = if (x[1] < 0) key else key.replaceRange(x[1], x[1] + 1, "ё"); w.substring(0, x[0]) + "+" + w.substring(x[0]) }))
            .filter { it.isNotEmpty() }.distinct()
    }

    /** [before] - прежняя правка этого места, она же первая в [v]; пустая - "не читать". */
    private fun suggest(before: String?, v: List<String>) {
        val shown = view.findViewById<TextView>(R.id.inDict)
        if (v.isNotEmpty()) { shown.text = ctx.getString(R.string.pron_in_dict, v.joinToString(", ", transform = DictLines::accentDisplay)); shown.visibility = View.VISIBLE }
        if (touched) return
        val first = before ?: v.firstOrNull() ?: return
        if (first.isEmpty()) skip.isChecked = true
        else if ('+' in first && first.replace("+", "").equals(p.word, true)) check(first.indexOf('+')) else readAs.text = first
        touched = false
    }

    private fun changed() {
        val s = say(); val at = ++turn
        listen.isEnabled = s != null || preview != null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = s != null
        if (s == null || scope() == Pronounce.Scope.PARA) { tell(null); return }
        blocked(s) { if (at == turn) tell(it) }
    }

    private fun tell(text: String?) {
        warn.visibility = if (text == null) View.GONE else View.VISIBLE
        if (warn.text.toString() != text.orEmpty()) warn.text = text
    }

    /** Почему запись здесь не прозвучит, словами; null - прозвучит или неизвестно. Правил сотни, поэтому не на главном потоке. */
    private fun blocked(say: String, then: (String?) -> Unit) {
        val r = rules; val scope = scope()
        if (r == null || scope == Pronounce.Scope.PARA) { then(null); return }
        val (kind, line) = p.line(scope, say)
        if (kind in mainOff) { then(ctx.getString(R.string.pron_main_off, ctx.dictLabel(Dicts.MAIN))); return }
        work.execute {
            val by = r.blocker(kind, line, say)
            main.post { if (dialog.isShowing) then(by?.let { if (it.isEmpty()) ctx.getString(R.string.pron_book_stress) else ctx.getString(R.string.pron_blocked, it) }) }
        }
    }

    // --- прослушать ---

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { if (it < 0) stop() }
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(focusListener, main).build()
    }
    private val old = Build.VERSION.SDK_INT < 26 || testOldFocus
    /** Тест без звука обходится без фокуса, кроме проверки старой ветки. */
    private val needsFocus = !PlayerService.testMute || testOldFocus

    @Suppress("DEPRECATION")
    private fun requestFocus() = !needsFocus || AudioManager.AUDIOFOCUS_REQUEST_GRANTED ==
        if (old) audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) else audio.requestAudioFocus(focusRequest)
    @Suppress("DEPRECATION")
    private fun abandonFocus() { if (needsFocus) { if (old) audio.abandonAudioFocus(focusListener) else audio.abandonAudioFocusRequest(focusRequest) } }

    /** Читает то же, что прочтет книга после записи: правку, а если здесь сильнее другое правило - без нее, и говорит, какое.
     * ponytail: правка списка звучит подстановкой в этом месте, а не через временный список. */
    private fun play() {
        val say = say() ?: return; val at = turn
        listen.isEnabled = false   // пока сверяется со списками
        blocked(say) { by ->
            if (at != turn) return@blocked   // выбрали другое: кнопку включил changed()
            listen.isEnabled = true; tell(by); start(known - p.here(known).toSet() + listOfNotNull(p.edit(say).takeIf { by == null }))
        }
    }

    private fun start(all: List<ParaEdit>) {
        pause()
        if (!requestFocus()) { tell(ctx.getString(R.string.reader_trouble_focus)); return }
        val next = doc.chapters.flatMap { it.paras }.firstOrNull { it.start > p.para.start }?.start ?: -1
        lateinit var l: SpeechLoop
        fun over(e: Throwable? = null) = main.post { if (preview === l) { stop(); if (e != null) { turn++; tell(ctx.getString(R.string.reader_trouble_failed)) } } }
        l = SpeechLoop(ctx, doc, PlayerPrefs(ctx), { all }, object : SpeechListener {
            override fun onWord(bookStart: Int, bookEnd: Int) {}
            override fun onSentence(bookStart: Int, bookEnd: Int) {}
            override fun onProgress(chars: Int, audioMs: Long) {}
            override fun onEnd() { over() }
            override fun onError(e: Throwable) { over(e) }
        }, capacityMs = 10_000)
        val at = p.para.start + p.range.first
        // читать нечего - чтение ушло бы в следующий абзац
        if (TtsTexts.build(p.para, l.sentenceStart(at) - p.para.start, doc, false, all, "", "", "").text.none { it.isLetterOrDigit() }) {
            l.stop(); abandonFocus(); tell(ctx.getString(R.string.pron_silent)); return
        }
        if (PlayerService.testMute) l.volume = PlayerService.TEST_GAIN
        l.stopAt = next
        preview = l
        l.play(at)
        listen.setText(R.string.pron_stop)
    }

    fun stop() {
        val l = preview ?: return run { if (dialog.isShowing) changed() }   // еще сверялось со списками: начать уже не даст
        preview = null
        l.stop(); abandonFocus()
        listen.setText(R.string.preview); changed()
    }

    companion object {
        /** Проверка ветки Android 6-7: фокус просится по-старому и по-настоящему, звук при этом выключен. */
        @VisibleForTesting internal var testOldFocus = false
    }
}
