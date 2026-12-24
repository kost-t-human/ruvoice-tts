package ru.kost.ruvoice.reader

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.kost.ruvoice.R
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.player.PlacesFolder

/** Окно "Общая папка мест и закладок" ([PlacesFolder]): выбрать, сменить, выключить. Заводить полем экрана: он ждет ответа системного
 * окна. [done] - что вышло; экрана к этому времени может не быть. [say] - слова для человека. */
class PlacesDialog(private val a: AppCompatActivity, private val say: (String) -> Unit, private val done: () -> Unit) {
    private val picker: ActivityResultLauncher<Uri?> = a.registerForActivityResult(PickFolder()) { tree ->
        if (tree != null) PlacesFolder.choose(a, tree) { finish(it, a.getString(R.string.places_folder_set, PlacesFolder.name(a))) }
    }

    fun show() {
        val name = PlacesFolder.name(a)
        MaterialAlertDialogBuilder(a).setTitle(R.string.places_folder).setMessage(if (name == null) a.getString(R.string.places_folder_ask) else a.getString(R.string.places_folder_on, name))
            .setPositiveButton(if (name == null) R.string.places_folder_pick else R.string.places_folder_other) { _, _ ->
                try { picker.launch(null) } catch (e: ActivityNotFoundException) { say(a.getString(R.string.books_no_picker)) } }
            .apply { if (name == null) setNeutralButton(R.string.help_title) { _, _ -> Help.show(a, Help.twoPhones(a)) }
                else setNeutralButton(R.string.places_folder_off) { _, _ -> PlacesFolder.off(a) { finish(it, a.getString(R.string.places_folder_stopped)) } } }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun finish(r: Result<Unit>, said: String) {
        if (a.isDestroyed) return
        done()
        if (r.isFailure || PlacesFolder.trouble == null) say(r.fold({ said }, { a.errorText(it) }))
    }
}
