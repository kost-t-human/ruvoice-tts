package ru.kost.ruvoice

import android.content.ActivityNotFoundException
import android.view.View
import com.google.android.material.snackbar.Snackbar

/** Показывает плашку внизу экрана. Пока прежняя уезжает, Material держит новую только слабой ссылкой: сборка мусора в это время
 * убирала ее вместе с "Отменить". Поэтому последнюю держит корень окна, на котором лежит [view]. */
fun snack(view: View, text: CharSequence, length: Int = Snackbar.LENGTH_LONG, setup: Snackbar.() -> Unit = {}): Snackbar =
    Snackbar.make(view, text, length).apply(setup).also { view.rootView.setTag(R.id.snack, it); it.show() }

/** Открыть системный выбор файла: приложения для этого на телефоне может и не быть, тогда сказать. false - не открылось. */
internal fun View.picks(open: () -> Unit): Boolean = try { open(); true } catch (e: ActivityNotFoundException) { snack(this, context.getString(R.string.books_no_picker)); false }
