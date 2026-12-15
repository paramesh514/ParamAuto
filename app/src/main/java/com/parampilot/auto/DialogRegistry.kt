package com.parampilot.auto

import android.app.Dialog
import java.util.Collections
import java.util.WeakHashMap

/** VI-1: every phone Dialog registers here; none shows while
 * driving lockout is active, all dismiss when it activates.
 * Weak set: dismissed dialogs are GC-eligible, no listener
 * overwrite. */
object DialogRegistry {
    private val active: MutableSet<Dialog> =
        Collections.synchronizedSet(
            Collections.newSetFromMap(WeakHashMap())
        )

    fun show(dialog: Dialog): Boolean {
        if (NavStateManager.phoneLockoutActive()) return false
        dialog.show()
        register(dialog)
        return true
    }

    fun register(dialog: Dialog) {
        synchronized(active) {
            active.removeAll { !it.isShowing }
            active.add(dialog)
        }
    }

    fun dismissAll() {
        synchronized(active) {
            active.toList().forEach {
                try { it.dismiss() } catch (_: Exception) {}
            }
            active.clear()
        }
    }
}
