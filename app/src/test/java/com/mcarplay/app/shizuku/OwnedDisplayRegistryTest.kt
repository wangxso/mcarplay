package com.mcarplay.app.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnedDisplayRegistryTest {
    private val disposed = mutableListOf<Any>()
    private val registry = OwnedDisplayRegistry<Any> { disposed.add(it) }

    @Test
    fun `legacy displays remain explicitly releasable but are not owned`() {
        val display = Any()
        registry.register(7, display)

        assertSame(display, registry.get(7))
        assertNull(registry.get(7, ownedOnly = true))
        assertTrue(registry.release(7))
        assertFalse(registry.release(7))
        assertEquals(listOf(display), disposed)
    }

    @Test
    fun `owner death removes and disposes its display once`() {
        val display = Any()
        val owner = FakeOwner()
        registry.register(7, display, owner::link)

        assertSame(display, registry.get(7, ownedOnly = true))
        owner.die()
        owner.die()

        assertNull(registry.get(7))
        assertFalse(registry.release(7))
        assertEquals(1, owner.unlinks)
        assertEquals(listOf(display), disposed)
    }

    @Test
    fun `in-flight death from a released display cannot dispose a reused ID`() {
        val first = Any()
        val next = Any()
        val firstOwner = FakeOwner()
        val nextOwner = FakeOwner()
        registry.register(7, first, firstOwner::link)

        assertTrue(registry.release(7))
        assertEquals(1, firstOwner.unlinks)
        registry.register(7, next, nextOwner::link)
        firstOwner.die()

        assertSame(next, registry.get(7, ownedOnly = true))
        assertEquals(listOf(first), disposed)
        nextOwner.die()
        assertEquals(listOf(first, next), disposed)
    }

    @Test
    fun `owner death during registration disposes the newly created display`() {
        val display = Any()
        val error = IllegalStateException("already dead")

        assertSame(error, assertThrows(IllegalStateException::class.java) { registry.register(7, display) { throw error } })
        assertNull(registry.get(7))
        assertEquals(listOf(display), disposed)
    }

    @Test
    fun `unlink failure still disposes the display`() {
        val display = Any()
        val error = IllegalStateException("could not unlink")
        registry.register(7, display) { { throw error } }

        assertSame(error, assertThrows(IllegalStateException::class.java) { registry.release(7) })
        assertNull(registry.get(7))
        assertEquals(listOf(display), disposed)
    }

    private class FakeOwner {
        private lateinit var onDeath: () -> Unit
        var unlinks = 0
            private set

        fun link(callback: () -> Unit): () -> Unit {
            onDeath = callback
            return { unlinks++ }
        }

        // Invoked even after unlink to model a Binder callback already dispatched.
        fun die() = onDeath()
    }
}
