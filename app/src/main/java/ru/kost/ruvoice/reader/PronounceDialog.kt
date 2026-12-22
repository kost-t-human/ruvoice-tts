package ru.kost.ruvoice.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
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
import ru.kost.ruvoice.showStress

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
    private var known = emptyList<ParaEdit>()
    /** Свои включенные списки со строками: кто перекроет правку. null - еще читаются. */
    private var lists: Map<Dicts.Kind, List<Pair<String, List<String>>>>? = null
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
            .setOnDismissListener { stop() }.show()
        // свое написание с "ё": она и ударная, если слово не составное
        check(p.word.lowercase().let { w -> w.indexOf('ё').takeIf { it >= 0 && '-' !in w } } ?: vowels.singleOrNull())
        chips.setOnCheckedStateChangeListener { _, _ -> changed() }
        readAs.doAfterTextChanged { changed() }
        skip.setOnCheckedChangeListener { _, on -> readAs.isEnabled = !on; changed() }
        scopes.setOnCheckedChangeListener { _, _ -> changed() }
        listen.setOnClickListener { if (preview == null) play() else stop() }
        changed()
        Thread({
            val e = edits(); val v = variants(e)
            val l = Dicts.Kind.values().associateWith { k -> prefs.enabledDictFiles(k).filter { !Dicts.isSystem(Dicts.name(it)) }.map { Dicts.name(it) to it.readLines() } }
            main.post { if (dialog.isShowing) { known = e; lists = l; suggest(v); changed() } }
        }, "pronounce").start()
    }

    private fun check(pos: Int?) { (0 until chips.childCount).map { chips.getChildAt(it) as Chip }.firstOrNull { it.tag == pos }?.isChecked = true }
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
        val key = p.word.lowercase(); val packs = Voices.packs(ctx)
        val lang = Speaker.lang(PlayerPrefs(ctx).voice.ifEmpty { Voices.currentName(ctx).orEmpty() }, packs)
        val d = if (lang == "ru") SileroModels.shared(ctx).data else null
        return (listOfNotNull(e.firstOrNull { it.paraStart == p.para.start && it.from == p.range.first }?.replacement, prefs.userDict(lang)[key]) +
            d?.homodict?.get(key).orEmpty() + listOfNotNull(d?.exceptions?.get(key)?.let { x -> val w = if (x[1] < 0) key else key.replaceRange(x[1], x[1] + 1, "ё"); w.substring(0, x[0]) + "+" + w.substring(x[0]) }))
            .filter { it.isNotEmpty() }.distinct()
    }

    private fun suggest(v: List<String>) {
        val shown = view.findViewById<TextView>(R.id.inDict)
        if (v.isEmpty()) return
        shown.text = ctx.getString(R.string.pron_in_dict, v.joinToString(", ", transform = DictLines::accentDisplay)); shown.visibility = View.VISIBLE
        if (say() != null) return   // человек уже выбрал
        val first = v[0]
        if (first.replace("+", "").equals(p.word, true)) check(first.indexOf('+')) else readAs.text = first
    }

    private fun changed() {
        val s = say()
        listen.isEnabled = s != null || preview != null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = s != null
        val l = lists
        val text = if (s == null || l == null || scope() == Pronounce.Scope.PARA) null else p.line(scope(), s).let { (kind, line) ->
            if (l.getValue(kind).none { it.first == Dicts.MAIN } && Dicts.file(ctx.filesDir, kind, Dicts.MAIN).exists()) ctx.getString(R.string.pron_main_off, ctx.dictLabel(Dicts.MAIN))
            else Pronounce.blocker(kind, line, l.getValue(Dicts.Kind.STRESS), l.getValue(Dicts.Kind.REPLACE))?.let { ctx.getString(R.string.pron_blocked, ctx.dictLabel(it)) }
        }
        warn.visibility = if (text == null) View.GONE else View.VISIBLE
        if (warn.text.toString() != text.orEmpty()) warn.text = text
    }

    // --- прослушать ---

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val focus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener({ if (it < 0) stop() }, main).build()
    }

    /** ponytail: правка "во всех книгах" звучит подстановкой в этом месте, а не через временный список; перекроет ли ее другой
     * список, говорит [warn]. */
    private fun play() {
        val say = say() ?: return
        pause()
        if (!PlayerService.testMute && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { warn.setText(R.string.reader_trouble_focus); warn.visibility = View.VISIBLE; return }
        val all = Pronounce.with(known, p.edit(say))
        val next = doc.chapters.flatMap { it.paras }.firstOrNull { it.start > p.para.start }?.start ?: -1
        lateinit var l: SpeechLoop
        fun over(e: Throwable? = null) = main.post { if (preview === l) { stop(); if (e != null) { warn.setText(R.string.reader_trouble_failed); warn.visibility = View.VISIBLE } } }
        l = SpeechLoop(ctx, doc, PlayerPrefs(ctx), { all }, object : SpeechListener {
            override fun onWord(bookStart: Int, bookEnd: Int) {}
            override fun onSentence(bookStart: Int, bookEnd: Int) {}
            override fun onProgress(chars: Int, audioMs: Long) {}
            override fun onEnd() { over() }
            override fun onError(e: Throwable) { over(e) }
        }, capacityMs = 10_000)
        if (PlayerService.testMute) l.volume = PlayerService.TEST_GAIN
        l.stopAt = next
        preview = l
        l.play(p.para.start + p.range.first)
        listen.setText(R.string.pron_stop)
    }

    private fun stop() {
        val l = preview ?: return
        preview = null
        l.stop()
        if (!PlayerService.testMute) audio.abandonAudioFocusRequest(focus)
        listen.setText(R.string.preview); changed()
    }
}
