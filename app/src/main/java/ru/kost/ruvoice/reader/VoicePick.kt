package ru.kost.ruvoice.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Packs
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.choices
import ru.kost.ruvoice.chooseForeign
import ru.kost.ruvoice.player.NoVoiceException
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService

/** Окна "Голос книги" и "Движок": в настройках плеера и прямо поверх книги. [change] меняет настройки, экран показывает новое. [shown] - окно открыто и чем в
 * нем слушают; без окна - закрыто. Со звуком экран прощается сам, как с любым [SoundTrial]. */
class VoicePick(private val a: Activity, private val change: (() -> Unit) -> Unit, private val shown: (AlertDialog?, SoundTrial?) -> Unit) {
    private val player = PlayerPrefs(a)
    fun voices() = Speaker.names(SileroModels.speakers(a), Packs.installed(a.filesDir))
    /** Голос из настроек RuVoice. */
    fun main() = Speaker.currentName(Prefs(a).voice, SileroModels.speakers(a), Packs.installed(a.filesDir))

    /** Голос книги: слушать можно каждый, галка дает его только этой книге. */
    fun voice() {
        val base = main() ?: run { a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SHOW_PACKS, true)); return }
        val all = listOf("") + voices()
        val only = if (PlayerService.doc == null) null else MaterialCheckBox(a).apply {
            setText(R.string.ps_voice_only); isChecked = PlayerService.ownVoice.isNotEmpty(); minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun at() = all.indexOf(if (only?.isChecked == true) PlayerService.ownVoice.ifEmpty { player.voice } else player.voice)
        // с галкой первая строка ведет себя иначе: дает книге нынешний голос насовсем, и дальше он от общего не зависит
        fun first() = a.getString(if (only?.isChecked == true) R.string.ps_voice_pin else R.string.ps_voice_main, Speaker.label(base))
        val names = all.map { if (it.isEmpty()) first() else Speaker.label(it) }.toTypedArray()
        var dialog: AlertDialog? = null; lateinit var list: VoiceList; lateinit var t: SoundTrial; var picked = false
        fun sound(row: Int) { dialog?.listView?.let { list.sound(it, row) } }
        t = SoundTrial(a, PlayerService::giveWay, PlayerService::goOn) { sound(-1) }
        dialog = MaterialAlertDialogBuilder(a).run {
            list = VoiceList(context, names) { i -> if (list.sounding == i) t.stop() else if (hear(t, all[i].ifEmpty { base })) sound(i) }
            if (only == null) setTitle(R.string.ps_voice) else setCustomTitle(titled(context, R.string.ps_voice, only))
            setSingleChoiceItems(list, at()) { d, i ->
                picked = true; d.dismiss(); t.close()
                change {
                    if (only?.isChecked == true) PlayerService.setOwnVoice(all[i].ifEmpty { base })
                    else { player.voice = all[i]; PlayerService.setOwnVoice("") }
                    PlayerService.refresh(t::goOn)   // книга ждала - дальше уже новым голосом
                }
            }
            setNegativeButton(R.string.cancel, null).setOnDismissListener { shown(null, null); t.close(); if (!picked) t.goOn() }.show()
        }
        shown(dialog!!, t)
        if (only == null) return
        dialog!!.setTitle(R.string.ps_voice)   // свой заголовок окну имени не дает, а чтец называет окно по нему
        only.setOnCheckedChangeListener { _, _ -> dialog!!.listView.run { names[0] = first(); (adapter as BaseAdapter).notifyDataSetChanged(); val i = at(); if (i < 0) { clearChoices(); invalidateViews() } else setItemChecked(i, true) } }
    }

    /** Чем читать: RuVoice или другим движком. Весь текст уйдет в чужую программу, об этом сказано над списком. Остальное про движок - по "Настроить". */
    fun engine() {
        EnglishProxy.forget()
        val prefs = Prefs(a); val all = EnglishProxy.engines(a); val now = EnglishProxy.reader(a, prefs, true)
        var i = all.indexOfFirst { it.pkg == now?.pkg } + 1
        val d = MaterialAlertDialogBuilder(a).setTitle(R.string.fe_engine)
            .setView(a.choices(a.getText(if (all.isEmpty()) R.string.fe_none else R.string.fe_confirm), listOf(a.getString(R.string.app_name)) + all.map { it.label }, i) { i = it })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val e = all.getOrNull(i - 1)
                change { if (e != null) chooseForeign(a, prefs, e, { !a.isDestroyed }, { shown(it, null) }) { change {}; PlayerService.recheck() }; prefs.fgOn = e != null }
                PlayerService.recheck()
            }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.ps_open) { _, _ -> a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, SettingsActivity.TAB_VOICE)) }.show()
        shown(d, null)
    }

    /** Предложение с нынешнего места книги, а без него готовая фраза. */
    fun sampleBook(): BookDoc {
        var at = 0; PlayerService.watch { at = ReaderRules.place(it) }()   // нынешнее состояние приходит сразу
        val doc = PlayerService.doc
        val text = doc?.let { d -> PlayerService.phrases(at).firstOrNull()?.let { ReaderRules.sample(d, it) } }
        return if (text != null) SoundTrial.one(text, doc.lang) else SoundTrial.one(a.getString(R.string.ps_sample).substringBefore('\n'), "ru")
    }

    /** Прочитать голосом [name] предложение из [sampleBook]; false - не звучит, и сказано почему. */
    fun hear(t: SoundTrial, name: String): Boolean {
        fun say(text: String) { Toast.makeText(a, text, Toast.LENGTH_LONG).show() }
        val absent = a.getString(R.string.voice_absent, Speaker.label(name))
        t.silence()
        if (!Voices.known(a, name)) { t.stop(); say(absent); return false }
        if (!t.take()) { t.stop(); say(a.getString(R.string.reader_trouble_focus)); return false }
        t.play(t.reader(sampleBook(), voice = { name }, ours = true) { say(if (it is NoVoiceException) absent else a.getString(R.string.reader_trouble_failed)) })
        return true
    }

    /** Заголовок окна, а под ним [under]: в самом списке строка сдвинула бы номера. */
    private fun titled(ctx: Context, title: Int, under: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(4))
        addView(TextView(context, null, com.google.android.material.R.attr.materialAlertDialogTitleTextStyle).apply { setText(title); ViewCompat.setAccessibilityHeading(this, true) })
        addView(under)
    }

    private fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
}
