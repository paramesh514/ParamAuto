package com.parampilot.auto

import android.content.ComponentCallbacks2
import android.util.LruCache
import java.lang.ref.WeakReference
import java.util.Collections

/**
 * Play product requirements (enforced 2027-02-15): bitmap memory
 * P90 <=200 MB background/user-perceived, <=400 MB cached;
 * anonymous RSS+swap P90 ceilings >=1 GB background.
 *
 * In-memory tile caches are byte-bounded (24 MB bitmaps + 32 MB
 * tile bytes + 12 MB static images = 68 MB, far under ceilings),
 * but nothing released them in background. Caches register here;
 * ParamAuto.onTrimMemory trims them all.
 */
object MemoryTrimPolicy {
    private val caches = Collections.synchronizedList(mutableListOf<WeakReference<LruCache<*, *>>>())

    fun register(cache: LruCache<*, *>) {
        synchronized(caches) {
            caches.removeAll { val c = it.get(); c == null || c === cache }
            caches.add(WeakReference(cache))
        }
    }

    /** Trims all registered caches; returns retain fraction applied. */
    fun trimAll(level: Int): Double {
        val retain = retainFraction(level)
        if (retain >= 1.0) return retain
        val live = synchronized(caches) {
            val out = ArrayList<LruCache<*, *>>(caches.size)
            val it = caches.iterator()
            while (it.hasNext()) {
                val c = it.next().get()
                if (c == null) it.remove() else out.add(c)
            }
            out
        }
        // entryRemoved never recycles bitmaps (I-06), so trimming
        // while AA draws is safe; GC reclaims unreferenced frames.
        live.forEach { c ->
            val max = c.maxSize()
            if (max > 0) c.trimToSize((max * retain).toInt().coerceIn(0, max))
        }
        return retain
    }

    /**
     * Fraction retained. UI_HIDDEN keeps half: phone UI hidden
     * does not mean Android Auto projection stopped rendering.
     * BACKGROUND and beyond release all (disk caches refill).
     */
    @Suppress("DEPRECATION") // legacy RUNNING_* levels still delivered pre-API34
    fun retainFraction(level: Int): Double = when {
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 0.0
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 0.5
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> 0.25
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> 0.5
        else -> 1.0
    }

    fun targetBytes(maxBytes: Int, level: Int): Int {
        if (maxBytes <= 0) return 0
        return (maxBytes * retainFraction(level)).toInt().coerceIn(0, maxBytes)
    }
}
