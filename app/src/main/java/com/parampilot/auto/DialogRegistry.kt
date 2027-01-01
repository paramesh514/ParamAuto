package com.parampilot.auto

import android.app.Dialog
import android.util.Log
import androidx.annotation.MainThread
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

    @MainThread
    fun show(dialog: Dialog): Boolean {
        if (NavStateManager.phoneLockoutActive()) return false
        // Lockout above = phone dialogs are parked-only.
        // Register before show: lockout during onShow must
        // still dismiss this dialog.
        register(dialog)
        return try {
            Motion.prepareDialog(dialog, Motion.Mode.PARKED)
            if (NavStateManager.phoneLockoutActive()) {
                Motion.resetDialog(dialog)
                synchronized(active) { active.remove(dialog) }
                return false
            }
            dialog.show()
            Motion.startDialog(dialog, Motion.Mode.PARKED)
            true
        } catch (e: Exception) {
            Log.w("ParamAuto", "dialog show failed", e)
            if (!dialog.isShowing) {
                Motion.resetDialog(dialog)
                synchronized(active) { active.remove(dialog) }
            }
            false
        }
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
