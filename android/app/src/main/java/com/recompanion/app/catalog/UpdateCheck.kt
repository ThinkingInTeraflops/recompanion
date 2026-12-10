package com.recompanion.app.catalog

// Pure Kotlin (no Android imports) so it runs in unit tests.

/** An installed port with a newer release in the catalog. */
data class PortUpdate(val entryId: String, val name: String, val installedTag: String, val latestTag: String)

object UpdateCheck {
    /**
     * Ports worth telling the user about.
     * [installedTags]: the release each port was installed from (only ports installed through this app).
     * [alreadyNotified]: the release we last notified about per port, so nobody is told twice.
     */
    fun findUpdates(
        entries: List<CatalogEntry>,
        installedTags: Map<String, String>,
        alreadyNotified: Map<String, String>,
    ): List<PortUpdate> = entries.mapNotNull { entry ->
        val installed = installedTags[entry.id]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val latest = entry.release?.tag?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        if (installed == latest || alreadyNotified[entry.id] == latest) null
        else PortUpdate(entry.id, entry.name, installed, latest)
    }
}
