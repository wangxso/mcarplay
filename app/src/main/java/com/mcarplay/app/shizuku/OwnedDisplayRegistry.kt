package com.mcarplay.app.shizuku

/** Registers a death callback and returns the operation that detaches it. */
internal typealias DisplayDeathLink = (onDeath: () -> Unit) -> (() -> Unit)

internal class OwnedDisplayRegistry<D : Any>(
    private val dispose: (D) -> Unit,
) {
    private class Entry<D>(
        val display: D,
        val owned: Boolean,
    ) {
        var unlinkDeath: (() -> Unit)? = null
    }

    private val entries = HashMap<Int, Entry<D>>()

    /** Takes ownership of [display], including if the death subscription cannot be installed. */
    fun register(
        id: Int,
        display: D,
        linkDeath: DisplayDeathLink? = null,
    ) {
        val entry = Entry(display, owned = linkDeath != null)
        try {
            synchronized(entries) {
                check(id !in entries) { "Display $id is already registered" }
                // Binder delivers death on another thread. Keep link and publication atomic so
                // an early callback cannot miss this entry.
                entry.unlinkDeath = linkDeath?.invoke { release(id, expected = entry) }
                entries[id] = entry
            }
        } catch (e: Exception) {
            runCatching { dispose(display) }.onFailure { if (it !== e) e.addSuppressed(it) }
            throw e
        }
    }

    fun get(
        id: Int,
        ownedOnly: Boolean = false,
    ): D? =
        synchronized(entries) {
            entries[id]?.takeIf { !ownedOnly || it.owned }?.display
        }

    fun release(id: Int): Boolean = release(id, expected = null)

    private fun release(
        id: Int,
        expected: Entry<D>?,
    ): Boolean {
        val entry =
            synchronized(entries) {
                val current = entries[id] ?: return false
                // An old death notification must not remove a new display with the same ID.
                if (expected != null && current !== expected) return false
                entries.remove(id)
                current
            }
        try {
            entry.unlinkDeath?.invoke()
        } finally {
            dispose(entry.display)
        }
        return true
    }
}
