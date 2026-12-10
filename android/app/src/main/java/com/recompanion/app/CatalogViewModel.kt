package com.recompanion.app

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.recompanion.app.catalog.ApkAsset
import com.recompanion.app.catalog.CatalogEntry
import com.recompanion.app.catalog.CatalogOrigin
import com.recompanion.app.catalog.CatalogRepository
import com.recompanion.app.catalog.DownloadState
import com.recompanion.app.catalog.InstalledInfo
import com.recompanion.app.catalog.Installer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class EntryStatus(
    val download: DownloadState = DownloadState.None,
    val installed: InstalledInfo? = null,
)

enum class ViewFilter(val label: String) { ALL("All"), INSTALLED("Installed"), FAVORITES("Favorites") }

data class CatalogUi(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val entries: List<CatalogEntry> = emptyList(),
    val generated: String? = null,
    val origin: CatalogOrigin = CatalogOrigin.BUNDLED,
    val canRefresh: Boolean = false,
    val query: String = "",
    val platform: String? = null,
    val view: ViewFilter = ViewFilter.ALL,
    val favorites: Set<String> = emptySet(),
    val status: Map<String, EntryStatus> = emptyMap(),
    val selectedId: String? = null,
    val freeSpace: Long = 0,
    val installersSize: Long = 0,
    val message: String? = null,
) {
    val platforms: List<String> get() = entries.map { it.platform }.distinct().sorted()

    fun statusOf(id: String): EntryStatus = status[id] ?: EntryStatus()

    /** True when we installed an older release than the catalog's latest. */
    fun hasUpdate(entry: CatalogEntry): Boolean {
        val known = statusOf(entry.id).installed?.knownTag ?: return false
        val latest = entry.release?.tag ?: return false
        return known.isNotEmpty() && known != latest
    }

    val visible: List<CatalogEntry>
        get() {
            val q = query.trim()
            return entries.filter { e ->
                (platform == null || e.platform == platform) &&
                    when (view) {
                        ViewFilter.ALL -> true
                        ViewFilter.INSTALLED -> statusOf(e.id).installed != null
                        ViewFilter.FAVORITES -> e.id in favorites
                    } &&
                    (q.isEmpty() || e.name.contains(q, ignoreCase = true) || e.platform.contains(q, ignoreCase = true) ||
                        e.repo.contains(q, ignoreCase = true))
            }
        }
}

class CatalogViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = CatalogRepository(application)
    private val installer = Installer(application)
    private val prefs = application.getSharedPreferences("catalog", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(
        CatalogUi(favorites = prefs.getStringSet(PREF_FAVORITES, emptySet())!!.toSet(), canRefresh = repository.canRefresh)
    )
    val ui: StateFlow<CatalogUi> = _ui
    private var poller: Job? = null

    init {
        viewModelScope.launch {
            try {
                val (catalog, origin) = withContext(Dispatchers.IO) { repository.loadLocal() }
                _ui.update { it.copy(loading = false, entries = catalog.entries, generated = catalog.generated, origin = origin) }
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, message = "The built-in catalog could not be read.") }
            }
            refreshStatus()
            if (repository.canRefresh) refresh(quiet = true)
        }
    }

    /** Fetches the newest catalog. [quiet] hides the error on the automatic start-up check. */
    fun refresh(quiet: Boolean = false) {
        if (_ui.value.refreshing) return
        _ui.update { it.copy(refreshing = true) }
        viewModelScope.launch {
            try {
                val catalog = withContext(Dispatchers.IO) { repository.refresh() }
                _ui.update { it.copy(entries = catalog.entries, generated = catalog.generated, origin = CatalogOrigin.FRESH) }
                refreshStatus()
            } catch (e: Exception) {
                if (!quiet) _ui.update { it.copy(message = "Could not update the catalog: ${e.message ?: "no connection"} Showing the saved list.") }
            } finally {
                _ui.update { it.copy(refreshing = false) }
            }
        }
    }

    fun setQuery(text: String) = _ui.update { it.copy(query = text) }
    fun setPlatform(platform: String?) = _ui.update { it.copy(platform = platform) }
    fun setView(view: ViewFilter) = _ui.update { it.copy(view = view) }
    fun select(id: String?) = _ui.update { it.copy(selectedId = id) }
    fun clearMessage() = _ui.update { it.copy(message = null) }

    fun toggleFavorite(id: String) {
        val next = _ui.value.favorites.let { if (id in it) it - id else it + id }
        prefs.edit().putStringSet(PREF_FAVORITES, next).apply()
        _ui.update { it.copy(favorites = next) }
    }

    // ------------------------------------------------------------ downloads

    fun download(entry: CatalogEntry, asset: ApkAsset) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { installer.start(entry, asset) }
            refreshStatus()
        }
    }

    fun cancelDownload(entry: CatalogEntry) = deleteInstaller(entry)

    fun deleteInstaller(entry: CatalogEntry) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { installer.deleteInstaller(entry.id) }
            refreshStatus()
        }
    }

    fun install(entry: CatalogEntry) {
        installer.install(entry)?.let { problem -> _ui.update { it.copy(message = problem) } }
    }

    fun launch(entry: CatalogEntry) {
        val info = _ui.value.statusOf(entry.id).installed ?: return
        val intent = installer.launchIntent(info)
        if (intent == null) {
            _ui.update { it.copy(message = "Android did not offer a way to open this app. Open it from your app drawer.") }
            return
        }
        runCatching { getApplication<Application>().startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Re-reads download progress, installed apps and free space; keeps polling while anything is downloading. */
    fun refreshStatus() {
        if (poller?.isActive == true) return
        poller = viewModelScope.launch {
            while (true) {
                val entries = _ui.value.entries
                val snapshot = withContext(Dispatchers.IO) {
                    Triple(
                        entries.associate { it.id to EntryStatus(installer.state(it.id), installer.installed(it)) },
                        installer.freeSpace,
                        installer.installersSize(),
                    )
                }
                _ui.update { it.copy(status = snapshot.first, freeSpace = snapshot.second, installersSize = snapshot.third) }
                if (snapshot.first.values.none { it.download is DownloadState.Running }) break
                delay(500)
            }
        }
    }

    private companion object {
        const val PREF_FAVORITES = "favorites"
    }
}
