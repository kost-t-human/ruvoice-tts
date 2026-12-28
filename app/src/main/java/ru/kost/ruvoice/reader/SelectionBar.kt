package ru.kost.ruvoice.reader

import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.annotation.VisibleForTesting

/** Панель над выделенным на странице: системная плавающая, "Еще" и место у края экрана в ней готовые. [items] - пункты для куска книги. */
class SelectionBar(private val pv: PageView, private val items: (Menu, IntRange) -> Unit) {
    @VisibleForTesting internal var mode: ActionMode? = null; private set
    private var shown: IntRange? = null

    /** Выделение [r] сменилось; пока его тянут ([done] ложно), панели нет. */
    fun show(r: IntRange?, done: Boolean) {
        if (r == null || !done || r != shown) { mode?.finish(); mode = null; shown = null }
        if (r == null || !done) return
        mode?.let { it.invalidateContentRect(); return }
        shown = r
        mode = pv.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(m: ActionMode, menu: Menu): Boolean { items(menu, r); return true }
            override fun onPrepareActionMode(m: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(m: ActionMode, item: MenuItem) = false   // у каждого пункта свое действие
            override fun onDestroyActionMode(m: ActionMode) { if (mode === m) { mode = null; shown = null } }
            /** Выделенное ушло с экрана - панель сама прячется, пока оно не вернется. */
            override fun onGetContentRect(m: ActionMode, v: View, out: Rect) = out.set(pv.selectionRect() ?: Rect(0, -10_000, 1, -9_999))
        }, ActionMode.TYPE_FLOATING)
    }
}
