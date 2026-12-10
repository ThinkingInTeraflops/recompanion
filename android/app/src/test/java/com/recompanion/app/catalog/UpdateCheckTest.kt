package com.recompanion.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    private fun entry(id: String, tag: String?) = CatalogEntry(
        id = id, name = "Game $id", platform = "N64", kind = "port", repo = "o/$id", homepage = "",
        packageName = null, description = null, requires = "", stars = null, archived = false, needsNsp = false,
        release = tag?.let { Release(it, it, "2026-12-01T00:00:00Z", false, "https://github.com/o/$id", emptyList()) },
    )

    private val entries = listOf(entry("a", "v2"), entry("b", "v5"), entry("c", null), entry("d", "v1"))

    @Test
    fun reportsOnlyInstalledPortsWithADifferentRelease() {
        val updates = UpdateCheck.findUpdates(entries, mapOf("a" to "v1", "b" to "v5", "c" to "v1"), emptyMap())
        assertEquals(listOf(PortUpdate("a", "Game a", "v1", "v2")), updates)
    }

    @Test
    fun doesNotRepeatAnUpdateAlreadyNotified() {
        assertTrue(UpdateCheck.findUpdates(entries, mapOf("a" to "v1"), mapOf("a" to "v2")).isEmpty())
        // ...but a later release is reported again.
        assertEquals(1, UpdateCheck.findUpdates(entries, mapOf("a" to "v0"), mapOf("a" to "v1")).size)
    }

    @Test
    fun ignoresPortsInstalledOutsideTheApp() {
        // No known tag (or an empty one) means we cannot tell what version is installed.
        assertTrue(UpdateCheck.findUpdates(entries, mapOf("a" to ""), emptyMap()).isEmpty())
        assertTrue(UpdateCheck.findUpdates(entries, emptyMap(), emptyMap()).isEmpty())
    }
}
