package ru.kost.ruvoice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import org.xmlpull.v1.XmlPullParser
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.reader.ReaderSheets
import ru.kost.ruvoice.reader.SoundTrial
import ru.kost.ruvoice.text.Layers
import java.util.Locale

/** "Читать другим движком" на вкладке "Голос": переключатель, движок, его голос и дверь к остальному ([ForeignFragment]). [onState] - включено ли. */
class ForeignBlock(private val f: Fragment, private val prefs: Prefs, private val box: LinearLayout, private val onState: (Boolean) -> Unit) {
    private val ctx = f.requireContext()
    private val ui = LayoutInflater.from(ctx)
    private val toggle: MaterialSwitch
    private val aloud: MaterialSwitch
    private val hint: TextView
    private val more = ArrayList<Pair<View, () -> String>>()
    private var asking = false

    init {
        box.removeAllViews()
        val head = ui.inflate(R.layout.item_rule, box, false).also(box::addView)
        head.findViewById<TextView>(R.id.title).setText(R.string.fe_title)
        hint = head.findViewById(R.id.hint); toggle = head.findViewById(R.id.toggle)
        head.asSwitchRow(toggle)
        toggle.isChecked = prefs.fgOn
        toggle.setOnCheckedChangeListener { _, on -> if (asking || on == prefs.fgOn) return@setOnCheckedChangeListener; if (on) confirm() else { prefs.fgOn = false; refresh() } }
        row(R.string.fe_engine, { engineText() }) { engines() }
        val own = ui.inflate(R.layout.item_rule, box, false).also(box::addView)
        own.findViewById<TextView>(R.id.title).setText(R.string.fe_aloud); aloud = own.findViewById(R.id.toggle); own.asSwitchRow(aloud)
        more += own to { ctx.getString(R.string.fe_aloud_hint) }
        aloud.setOnCheckedChangeListener { _, on ->
            if (asking || on == prefs.fgAloud) return@setOnCheckedChangeListener
            prefs.fgAloud = on; EnglishProxy.unmute(prefs.fgEngine); EnglishProxy.releaseLater(); refresh()
            if (!on) EnglishProxy.chosen(ctx, prefs.fgEngine)?.let(::probe)
        }
        row(R.string.fe_voice, { voiceText(ctx, prefs.fgVoice, R.string.fe_voice_default) }) { f.foreignVoices(prefs, R.string.fe_voice, prefs.fgVoice, R.string.fe_voice_default, { f.ownSettings(prefs, box) }) { prefs.fgVoice = it; refresh() } }
        row(R.string.fe_more, { f.stressText(prefs) }) { f.startActivity(Intent(ctx, RulesActivity::class.java).putExtra(RulesActivity.EXTRA_FOREIGN, true)) }
        refresh()
    }

    private fun row(title: Int, value: () -> String, open: () -> Unit) {
        val v = f.pickerRow(ui, box, title, R.string.fe_pick); box.addView(v); more += v to value
        v.setOnClickListener { open() }
    }

    fun refresh() {
        val on = prefs.fgOn
        asking = true; toggle.isChecked = on; aloud.isChecked = prefs.fgAloud; asking = false
        hint.setText(if (!on) R.string.fe_hint else if (EnglishProxy.reader(ctx, prefs, true) == null) R.string.fe_gone else if (!prefs.fgAloud && EnglishProxy.silent(prefs.fgEngine)) R.string.fe_silent_hint else R.string.fe_hint_on)
        for ((v, value) in more) { v.visibility = if (on) View.VISIBLE else View.GONE; v.findViewById<TextView>(R.id.hint).put(value()) }
        onState(on)
    }

    private fun engineText() = EnglishProxy.chosen(ctx, prefs.fgEngine)?.label ?: ctx.getString(R.string.fe_engine_gone)

    /** Весь текст уйдет в чужую программу: согласие - на этот движок, и на другой сам RuVoice не перейдет. */
    private fun confirm() {
        EnglishProxy.forget()
        val all = EnglishProxy.engines(ctx); val first = EnglishProxy.suggest(ctx, prefs.fgEngine)
        val dialog = MaterialAlertDialogBuilder(ctx).setTitle(R.string.fe_title)
        if (first == null) { refresh(); dialog.setMessage(R.string.fe_none).setPositiveButton(R.string.close, null).show(); return }
        var picked = first; var agreed = false
        // у окна со списком нет места сообщению: оно строкой над списком
        dialog.setView(ctx.choices(ctx.getText(R.string.fe_confirm), all.map { it.label }, all.indexOfFirst { it.pkg == first.pkg }) { picked = all[it] })
            .setPositiveButton(R.string.fe_enable) { _, _ -> agreed = true; choose(picked!!); prefs.fgOn = true; refresh() }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { if (!agreed) refresh() }.show()
    }

    private fun engines() {
        EnglishProxy.forget()
        val all = EnglishProxy.engines(ctx)
        if (all.isEmpty()) { refresh(); MaterialAlertDialogBuilder(ctx).setTitle(R.string.fe_engine).setMessage(R.string.fe_none).setPositiveButton(R.string.close, null).show(); return }
        MaterialAlertDialogBuilder(ctx).setTitle(R.string.fe_engine)
            .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOfFirst { it.pkg == prefs.fgEngine }) { d, i -> choose(all[i]); refresh(); d.dismiss() }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun choose(e: EnglishProxy.Engine) = chooseForeign(ctx, prefs, e, { f.isAdded && !f.isStateSaved }, refresh = ::refresh)
    private fun probe(e: EnglishProxy.Engine) = probeForeign(ctx, prefs, e, { f.isAdded && !f.isStateSaved }, refresh = ::refresh)
}

/** Голоса прежнего движка новому не подходят, и знак ударения у него свой: узнаем сами. Экран, пока он [alive], узнает об этом из [refresh]. */
internal fun chooseForeign(ctx: Context, prefs: Prefs, e: EnglishProxy.Engine, alive: () -> Boolean, own: (AlertDialog) -> Unit = {}, refresh: () -> Unit) {
    val silent = EnglishProxy.silent(e.pkg); EnglishProxy.unmute(e.pkg)
    if (e.pkg == prefs.fgEngine && (!silent || prefs.fgAloud)) return
    prefs.fgAloud = false; prefs.fgVoice = ""; prefs.fgQuoteVoice = ""; prefs.fgEngine = e.pkg; prefs.fgStress = Prefs.FG_ACUTE
    probeForeign(ctx, prefs, e, alive, own, refresh)
}

/** Отдает ли движок звук и какой знак ударения понимает. */
private fun probeForeign(ctx: Context, prefs: Prefs, e: EnglishProxy.Engine, alive: () -> Boolean, own: (AlertDialog) -> Unit = {}, refresh: () -> Unit) {
    val app = ctx.applicationContext; val locale = foreignLocale(app); val main = android.os.Handler(android.os.Looper.getMainLooper())
    Thread({
        val r = runCatching { StressProbe.run(app, e.pkg, "", locale) }.getOrNull()
        // звук играет сам, книгу он читал бы вместе с голосом RuVoice
        if (EnglishProxy.silent(e.pkg) && prefs.fgEngine == e.pkg && !prefs.fgAloud) {
            prefs.fgOn = false
            main.post { if (alive()) { refresh(); own(offerAloud(ctx, prefs, e) { refresh() }) } }
        }
        // пишем отсюда: экран могли уже закрыть
        if (r != null && prefs.fgEngine == e.pkg && prefs.fgStress == Prefs.FG_ACUTE) { prefs.fgStress = r.best; main.post { if (alive()) refresh() } }
    }, "stress-probe").start()
}

/** Движок играет звук сам: предложить читать им книги так, одним нажатием. */
private fun offerAloud(ctx: Context, prefs: Prefs, e: EnglishProxy.Engine, then: () -> Unit): AlertDialog =
    MaterialAlertDialogBuilder(ctx).setTitle(e.label).setMessage(R.string.fe_silent).setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.fe_enable) { _, _ -> if (prefs.fgEngine == e.pkg) { EnglishProxy.unmute(e.pkg); prefs.fgAloud = true; prefs.fgOn = true }; then() }.show()

/** Подпись - живая область: тот же текст чтец объявил бы заново. */
private fun TextView.put(s: String) { if (text.toString() != s) text = s }

/** Остальное про чужой движок: ударения, что в тексте оставить ему, темп, голос прямой речи, экранный чтец. Все пишется сразу. */
class ForeignFragment : Fragment() {
    private val prefs by lazy { Prefs(requireContext()) }
    private val values = ArrayList<() -> Unit>()
    private var sample: TextToSpeech? = null
    private var probing = false

    override fun onCreateView(inflater: LayoutInflater, parent: ViewGroup?, state: Bundle?): View {
        val ctx = inflater.context; values.clear()
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; val p = (16 * resources.displayMetrics.density).toInt(); setPadding(p, 0, p, p) }
        fun section(title: Int) = list.addView(TextView(ctx, null, 0, R.style.Section).apply { setText(title); asHeading() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = (24 * resources.displayMetrics.density).toInt() })
        fun pick(title: Int, value: () -> String, shown: () -> Boolean = { true }, open: () -> Unit): View = pickerRow(inflater, list, title, R.string.fe_pick).also { v ->
            list.addView(v); v.setOnClickListener { open() }
            values += { v.findViewById<TextView>(R.id.hint).put(value()); v.visibility = if (shown()) View.VISIBLE else View.GONE }
        }
        fun toggle(title: Int, hint: Int, get: () -> Boolean, shown: () -> Boolean = { true }, set: (Boolean) -> Unit) {
            val v = inflater.inflate(R.layout.item_rule, list, false).also(list::addView); val sw = v.findViewById<MaterialSwitch>(R.id.toggle)
            v.findViewById<TextView>(R.id.title).setText(title); v.findViewById<TextView>(R.id.hint).setText(hint)
            v.asSwitchRow(sw); sw.isChecked = get(); sw.setOnCheckedChangeListener { _, on -> if (on != get()) set(on) }
            values += { sw.isChecked = get(); v.visibility = if (shown()) View.VISIBLE else View.GONE }
        }
        val signs = { prefs.fgStress != Prefs.FG_OFF }

        section(R.string.fe_section_stress)
        pick(R.string.fe_stress, { stressText(prefs) }) { signDialog() }
        toggle(R.string.fe_homo, R.string.fe_homo_hint, { prefs.fgHomo }, signs) { prefs.fgHomo = it }
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }.also(list::addView)
        fun button(text: Int, run: (MaterialButton) -> Unit) = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { setText(text); setOnClickListener { run(this) } }
            .also { buttons.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() }) }
        button(R.string.fe_check) { check(it) }.also { b -> values += { b.visibility = if (prefs.fgAloud) View.GONE else View.VISIBLE } }   // слышит его только человек
        button(R.string.preview) { listen() }
        buttons.stackIfTight()

        section(R.string.fe_section_text)
        toggle(R.string.fe_latin, R.string.fe_latin_hint, { prefs.fgLatin }) { prefs.fgLatin = it }
        toggle(R.string.fe_abbr, R.string.fe_abbr_hint, { prefs.fgAbbr }) { prefs.fgAbbr = it }
        toggle(R.string.fe_hard_e, R.string.fe_hard_e_hint, { prefs.fgHardE }) { prefs.fgHardE = it }

        section(R.string.fe_section_sound)
        val sliders = inflater.inflate(R.layout.item_fg_sliders, list, false).also(list::addView)
        val gen = Profiles(ctx).gen
        fun slider(id: Int, valueId: Int, now: Float, label: Int, to: Float, put: (Float) -> Unit) {
            val set = { v: Float -> if (Profiles(ctx).gen == gen) put(v) }   // сменили профиль - страницу убирают, а значение было от прежнего
            val s = sliders.rateSlider(id, valueId, now, label, to = to); val save = Runnable { set(s.value) }
            // на каждое движение книга начинала бы фразу заново
            s.addOnChangeListener { _, _, _ -> s.removeCallbacks(save); s.postDelayed(save, 300) }
            s.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) { if (Math.abs(s.value - now) > 0.001f) set(s.value) }
            })
        }
        slider(R.id.fgRate, R.id.fgRateValue, prefs.fgRate, R.string.quote_rate, 2f) { prefs.fgRate = it }
        slider(R.id.fgPitch, R.id.fgPitchValue, prefs.fgPitch, R.string.quote_pitch, 2f) { prefs.fgPitch = it }
        slider(R.id.fgVolume, R.id.fgVolumeValue, prefs.fgVolume, R.string.volume, 3f) { prefs.fgVolume = it }
        pick(R.string.fe_quote_voice, { voiceText(requireContext(), prefs.fgQuoteVoice, R.string.fe_quote_same) }) {
            foreignVoices(prefs, R.string.fe_quote_voice, prefs.fgQuoteVoice, R.string.fe_quote_same, { ownSettings(prefs, list) }) { prefs.fgQuoteVoice = it; refresh() }
        }

        section(R.string.fe_section_other)
        toggle(R.string.fe_sr, R.string.fe_sr_hint, { prefs.fgSr }, { !prefs.fgAloud }) { prefs.fgSr = it }
        pick(R.string.fe_wait, { resources.getQuantityString(R.plurals.fe_wait_value, prefs.fgWaitS, prefs.fgWaitS) }) {
            ReaderSheets.number(requireContext(), R.string.fe_wait, R.string.fe_wait_unit, Prefs.FG_WAIT_MIN.toFloat(), Prefs.FG_WAIT_MAX.toFloat(), true, prefs.fgWaitS.toFloat(), Prefs.FG_WAIT_DEFAULT.toFloat()) { prefs.fgWaitS = it.toInt(); refresh() }
        }
        pick(R.string.fe_own_settings, { getString(R.string.fe_own_settings_hint) }) { ownSettings(prefs, list) }
        refresh()
        return NestedScrollView(ctx).apply { addView(list); layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT) }
    }

    override fun onStart() { super.onStart(); prefs.fgBack() }
    override fun onStop() { sample?.shutdown(); sample = null; if (prefs.fgAloud) trial.leave(); super.onStop() }
    private val trial: SoundTrial by lazy { SoundTrial(requireContext(), PlayerService::giveWay, PlayerService::goOn) { trial.close(); trial.goOn() } }
    private fun refresh() = values.forEach { it() }

    private fun signDialog() {
        val all = Prefs.FG_SIGNS
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.fe_stress)
            .setSingleChoiceItems(arrayOf(getString(R.string.fe_sign_acute), getString(R.string.fe_sign_plus), getString(R.string.fe_sign_own), getString(R.string.fe_sign_off)), all.indexOf(prefs.fgStress)) { d, i ->
                d.dismiss()
                if (all[i] == Prefs.FG_OWN) ownSign() else { prefs.fgStress = all[i]; refresh() }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    /** Свой знак: движков с непривычной разметкой немало, угадать все нельзя. */
    private fun ownSign() {
        val v = layoutInflater.inflate(R.layout.dialog_own_sign, null); val text = v.findViewById<EditText>(R.id.sign); val after = v.findViewById<MaterialSwitch>(R.id.after)
        text.setText(prefs.fgOwnSign); after.isChecked = prefs.fgOwnAfter
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.fe_sign_own).setView(v)
            .setPositiveButton(R.string.save) { _, _ ->
                val s = text.text.toString().trim()
                if (s.isNotEmpty()) { prefs.fgOwnSign = s; prefs.fgOwnAfter = after.isChecked; prefs.fgStress = Prefs.FG_OWN; refresh() }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun check(b: MaterialButton) {
        val e = EnglishProxy.chosen(requireContext(), prefs.fgEngine) ?: return say(getString(R.string.fe_gone))
        if (probing) return
        probing = true; b.setText(R.string.fe_checking); EnglishProxy.unmute(e.pkg)
        val app = requireContext().applicationContext; val voice = prefs.fgVoice; val locale = foreignLocale(app)
        Thread({
            val r = runCatching { StressProbe.run(app, e.pkg, voice, locale) { !isAdded } }.getOrNull()
            b.post {
                probing = false; b.setText(R.string.fe_check)
                if (!isAdded || isStateSaved) return@post
                if (r == null) return@post if (EnglishProxy.silent(e.pkg)) { offerAloud(requireContext(), prefs, e, ::refresh); Unit } else say(getString(R.string.fe_check_failed, e.label))
                prefs.fgStress = r.best; refresh()
                fun line(works: Boolean, aloud: Boolean) = getString(if (aloud) R.string.fe_check_aloud else if (works && r.sure) R.string.fe_check_works else if (works) R.string.fe_check_maybe else R.string.fe_check_ignored)
                say(listOfNotNull(getString(R.string.fe_check_acute, line(r.acute, r.acuteAloud)), getString(R.string.fe_check_plus, line(r.plus, r.plusAloud)), "",
                    getString(R.string.fe_check_set, stressText(prefs)), if (r.sure) null else getString(R.string.fe_check_listen)).joinToString("\n"))
            }
        }, "stress-probe").start()
    }

    private fun say(text: String) { MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.fe_check).setMessage(text).setPositiveButton(R.string.close, null).show() }

    /** Пример с омографами нашим движком: весь путь текста, как у книги. */
    private fun listen() {
        val app = requireContext().applicationContext; val text = getString(R.string.fe_sample)
        // сам он читает только нашему плееру
        if (prefs.fgAloud) { if (trial.loop == null && trial.take()) trial.play(trial.reader(SoundTrial.one(text, foreignLocale(app).language))) else trial.stop(); return }   // второе нажатие обрывает
        sample?.shutdown(); var t: TextToSpeech? = null
        t = TextToSpeech(app, { if (it == TextToSpeech.SUCCESS) view?.post { if (sample === t) t?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "fe") } }, app.packageName).apply { setAudioAttributes(SoundTrial.SAMPLE) }
        sample = t
    }
}

/** Язык действующего голоса RuVoice (выбранного может и не быть): на нем и читает чужой движок. */
internal fun foreignLocale(ctx: Context): Locale = Layers.of(Speaker.lang(Voices.currentName(ctx).orEmpty(), Voices.packs(ctx))).locale

internal fun Fragment.stressText(prefs: Prefs): String = when (prefs.fgStress) {
    Prefs.FG_ACUTE -> getString(R.string.fe_sign_acute); Prefs.FG_OFF -> getString(R.string.fe_sign_off)
    Prefs.FG_OWN -> getString(R.string.fe_sign_own_value, if (prefs.fgOwnAfter) "замо${prefs.fgOwnSign}к" else "зам${prefs.fgOwnSign}ок"); else -> getString(R.string.fe_sign_plus)
}

private fun voiceText(ctx: Context, name: String, usual: Int) = if (name.isEmpty()) ctx.getString(usual) else EnglishProxy.voiceTitle(name, null, ctx.uiLocale, ctx.getString(R.string.en_voice_word))

/** Окно с голосами чужого движка на языке нашего голоса, выбранный сразу слышно. [usual] - первый пункт, пустой голос. */
private fun Fragment.foreignVoices(prefs: Prefs, title: Int, now: String, usual: Int, settings: () -> Unit, set: (String) -> Unit) {
    val ctx = requireContext(); val app = ctx.applicationContext
    val engine = EnglishProxy.chosen(app, prefs.fgEngine) ?: run { MaterialAlertDialogBuilder(ctx).setTitle(title).setMessage(R.string.fe_gone).setPositiveButton(R.string.close, null).show(); return }
    val locale = foreignLocale(app)
    val wait = MaterialAlertDialogBuilder(ctx).setTitle(title).setMessage(R.string.en_voice_loading).setNegativeButton(R.string.cancel, null).show()
    Thread {
        // свой клиент: общий может быть занят чтением книги
        val voices = EnglishProxy.create(app, locale).let { p -> try { p.voices(engine.pkg) } finally { p.release() } }?.filterNot { it.made }
        activity?.runOnUiThread {
            if (!isAdded || !wait.isShowing) return@runOnUiThread
            wait.dismiss()
            if (voices.isNullOrEmpty()) {
                if (voices != null && now.isNotEmpty()) set("")   // выбранный прежде "ru-RU" ничего не менял
                MaterialAlertDialogBuilder(ctx).setTitle(title).setMessage(getString(R.string.fe_voices_none, engine.label))
                    .setPositiveButton(R.string.fe_own_settings) { _, _ -> settings() }.setNegativeButton(R.string.close, null).show()
                return@runOnUiThread
            }
            var picked = voices.indexOfFirst { it.name == now } + 1
            val sample = EnglishSample(app, engine.pkg, voices, prefs.fgRate, prefs.fgPitch, prefs.fgVolume, locale, foreignSample(locale))
            val auto = !ScreenReaders.anyActive(app)   // чтеца образец перебил бы
            MaterialAlertDialogBuilder(ctx).setTitle(title)
                .setSingleChoiceItems((listOf(getString(usual)) + voices.map { voiceLabel(it) }).toTypedArray(), picked) { _, i -> picked = i; if (auto) sample.play(i) }
                .setPositiveButton(R.string.en_voice_choose) { _, _ -> set(if (picked == 0) "" else voices[picked - 1].name) }
                .setNeutralButton(R.string.preview, null).setNegativeButton(R.string.cancel, null)
                .setOnDismissListener { sample.release() }.show()
                .getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener { sample.play(picked) }
        }
    }.start()
}

/** Образец на языке голоса, а не окна: русский голос английскую фразу не покажет. */
private fun foreignSample(l: Locale) = when (l.language) {
    "be" -> "Добры дзень! Так гэты голас будзе чытаць вашы кнігі."; "uk" -> "Добрий день! Так цей голос читатиме ваші книжки."; else -> "Добрый день! Так этот голос будет читать ваши книги."
}

/** Настройки самого движка: голоса он часто выбирает и качает только там. */
private fun Fragment.ownSettings(prefs: Prefs, anchor: View) {
    val ctx = requireContext(); val pkg = prefs.fgEngine; prefs.fgAway = true
    val own = runCatching { settingsOf(ctx, pkg) }.getOrNull()?.let { Intent().setClassName(pkg, it) }
    for (i in listOfNotNull(own, ctx.packageManager.getLaunchIntentForPackage(pkg))) if (runCatching { startActivity(i) }.isSuccess) return
    ctx.openSysTtsSettings(anchor)   // оттуда тоже попадают в настройки движка
}

/** Экран настроек, который движок назвал системе. */
private fun settingsOf(ctx: Context, pkg: String): String? {
    val pm = ctx.packageManager
    val s = pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(pkg), android.content.pm.PackageManager.GET_META_DATA).firstOrNull()?.serviceInfo ?: return null
    val x = s.loadXmlMetaData(pm, TextToSpeech.Engine.SERVICE_META_DATA) ?: return null
    x.use { while (it.next() != XmlPullParser.END_DOCUMENT) if (it.eventType == XmlPullParser.START_TAG)
        it.getAttributeValue("http://schemas.android.com/apk/res/android", "settingsActivity")?.let { n -> return if (n.startsWith(".")) pkg + n else n } }
    return null
}

/** Для окна: текст и под ним выбор одного из [labels]; [picked] - какой выбрали. */
internal fun Context.choices(text: CharSequence, labels: List<String>, on: Int = 0, picked: (Int) -> Unit): View {
    fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    val about = TextView(this).apply { this.text = text; setPadding(dp(24), dp(8), dp(24), 0) }
    val list = android.widget.RadioGroup(this).apply { setPadding(dp(16), dp(8), dp(16), 0) }
    labels.forEachIndexed { i, l ->
        list.addView(com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
            id = View.generateViewId(); this.text = l; minHeight = dp(48); setOnClickListener { picked(i) }
        }.also { if (i == on) it.isChecked = true }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    return NestedScrollView(this).apply { addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(about); addView(list) }) }
}
