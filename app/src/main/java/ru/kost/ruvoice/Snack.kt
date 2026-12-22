package ru.kost.ruvoice

import android.view.View
import com.google.android.material.snackbar.Snackbar

/** Показывает плашку внизу экрана. Пока прежняя уезжает, Material держит новую только слабой ссылкой: сборка мусора в это время
 * убирала ее вместе с "Отменить". Поэтому последнюю держит корень окна, на котором лежит [view]. */
fun snack(view: View, text: CharSequence, length: Int = Snackbar.LENGTH_LONG, setup: Snackbar.() -> Unit = {}): Snackbar =
    Snackbar.make(view, text, length).apply(setup).also { view.rootView.setTag(R.id.snack, it); it.show() }
