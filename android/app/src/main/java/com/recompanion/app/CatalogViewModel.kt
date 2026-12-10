package com.recompanion.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.AndroidViewModel
import com.recompanion.app.catalog.FolderScanner
import com.recompanion.app.catalog.PortMatch
import com.recompanion.app.catalog.ScanResult
import com.recompanion.app.catalog.ScannedFile
import com.recompanion.app.data.StorageInfo
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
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
    val scanFolder: Uri? = null,
    val scanFolderLabel: String? = null,
    val scanning: Boolean = false,
    val scanSeen: Int = 0,
    val scan: ScanResult? = null,
    /** The port page opened most recently, so controller focus can return to its card. */
    val lastSelectedId: String? = null,
    val notifyUpdates: Boolean = false,
) {
    /** Game files from the last scan that could be used with this port. */
    fun filesFor(entryId: String): List<ScannedFile> =
        scan?.matched?.filter { file -> file.matches.any { it.entryId == entryId } }.orEmpty()

    fun entry(id: String): CatalogEntry? = entries.firstOrNull { it.id == id }

    /** Ports with a release in the last seven days, newest first. */
    fun newThisWeek(now: Instant = Instant.now()): List<CatalogEntry> =
        byReleaseDate().filter { (_, at) -> Duration.between(at, now).toDays() < 7 }.map { it.first }

    /** The most recent releases older than a week, to keep the landing page useful in a quiet week. */
    fun earlierReleases(now: Instant = Instant.now(), limit: Int = 8): List<CatalogEntry> =
        byReleaseDate().filter { (_, at) -> Duration.between(at, now).toDays() >= 7 }.take(limit).map { it.first }

    private fun byReleaseDate(): List<Pair<CatalogEntry, Instant>> =
        entries.mapNotNull { e ->
            val at = e.release?.publishedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return@mapNotNull null
            e to at
        }.sortedByDescending { it.second }

    /** True when the project itself (not just this release) appeared in the last 30 days. */
    fun isNewPort(entry: CatalogEntry, now: Instant = Instant.now()): Boolean {
        val created = entry.createdAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return false
        return Duration.between(created, now).toDays() < 30
    }

    val installedEntries: List<CatalogEntry> get() = entries.filter { statusOf(it.id).installed != null }
    val updates: List<CatalogEntry> get() = entries.filter { hasUpdate(it) }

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
        CatalogUi(
            favorites = prefs.getStringSet(PREF_FAVORITES, emptySet())!!.toSet(),
            canRefresh = repository.canRefresh,
            notifyUpdates = UpdateWorker.isEnabled(application),
        )
    )
    val ui: StateFlow<CatalogUi> = _ui
    private var poller: Job? = null
    private val scanner = FolderScanner(application.contentResolver)
    private var scanJob: Job? = null

    init {
        restoreScan()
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
    fun select(id: String?) = _ui.update { it.copy(selectedId = id, lastSelectedId = id ?: it.lastSelectedId) }

    /** The tab being shown. Lives here so the activity can switch tabs from controller buttons. */
    val tab = mutableIntStateOf(0)

    fun showTab(index: Int) {
        tab.intValue = index.coerceIn(0, TAB_COUNT - 1)
        _ui.update { it.copy(selectedId = null, lastSelectedId = null) }
    }

    /** Shoulder buttons: step one tab left or right, wrapping around. */
    fun stepTab(by: Int) = showTab((tab.intValue + by + TAB_COUNT) % TAB_COUNT)

    // ------------------------------------------------------------ update notifications

    fun setNotifyUpdates(enabled: Boolean) {
        UpdateWorker.setEnabled(getApplication(), enabled)
        _ui.update { it.copy(notifyUpdates = enabled) }
    }

    fun checkUpdatesNow() = UpdateWorker.checkNow(getApplication())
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

    // ------------------------------------------------------------ folder scan

    /** The user picked a folder: remember it and scan it. */
    fun setScanFolder(uri: Uri) {
        val app = getApplication<Application>()
        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putString(PREF_SCAN_FOLDER, uri.toString()).remove(PREF_SCAN_RESULT).apply()
        _ui.update { it.copy(scanFolder = uri, scanFolderLabel = StorageInfo.treeLabel(uri), scan = null) }
        rescan()
    }

    fun rescan() {
        val folder = _ui.value.scanFolder ?: return
        if (scanJob?.isActive == true) return
        val rules = _ui.value.entries.filter { !it.match.isEmpty }.associate { it.id to it.match }
        _ui.update { it.copy(scanning = true, scanSeen = 0) }
        scanJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = scanner.scan(
                    folder, rules,
                    onProgress = { seen -> _ui.update { it.copy(scanSeen = seen) } },
                    isCancelled = { !isActive },
                )
                if (isActive) {
                    saveScan(result)
                    _ui.update { it.copy(scan = result) }
                }
            } catch (e: Exception) {
                _ui.update { it.copy(message = "The folder could not be scanned. Pick it again from My Library.") }
            } finally {
                _ui.update { it.copy(scanning = false) }
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    fun forgetScan() {
        scanJob?.cancel()
        prefs.edit().remove(PREF_SCAN_FOLDER).remove(PREF_SCAN_RESULT).apply()
        _ui.update { it.copy(scanFolder = null, scanFolderLabel = null, scan = null) }
    }

    private fun saveScan(result: ScanResult) {
        val files = JSONArray()
        for (f in result.matched) {
            val matches = JSONArray()
            for (m in f.matches) matches.put(JSONObject().put("id", m.entryId).put("exact", m.exact))
            files.put(JSONObject().put("name", f.name).put("folder", f.folder).put("size", f.size).put("matches", matches))
        }
        val json = JSONObject().put("matched", files).put("unmatched", result.unmatched)
            .put("filesSeen", result.filesSeen).put("truncated", result.truncated)
        prefs.edit().putString(PREF_SCAN_RESULT, json.toString()).apply()
    }

    /** Brings back the last scan so the library isn't empty after restarting the app. */
    private fun restoreScan() {
        val app = getApplication<Application>()
        val folder = prefs.getString(PREF_SCAN_FOLDER, null)?.let(Uri::parse) ?: return
        if (app.contentResolver.persistedUriPermissions.none { it.uri == folder && it.isReadPermission }) return
        val result = prefs.getString(PREF_SCAN_RESULT, null)?.let { text ->
            runCatching {
                val json = JSONObject(text)
                val files = json.getJSONArray("matched")
                ScanResult(
                    matched = (0 until files.length()).map { i ->
                        val f = files.getJSONObject(i)
                        val ms = f.getJSONArray("matches")
                        ScannedFile(
                            f.getString("name"), f.optString("folder"), f.optLong("size"),
                            (0 until ms.length()).map { j -> ms.getJSONObject(j).let { PortMatch(it.getString("id"), it.optBoolean("exact")) } },
                        )
                    },
                    unmatched = json.optInt("unmatched"),
                    filesSeen = json.optInt("filesSeen"),
                    truncated = json.optBoolean("truncated"),
                )
            }.getOrNull()
        }
        _ui.update { it.copy(scanFolder = folder, scanFolderLabel = StorageInfo.treeLabel(folder), scan = result) }
    }

    companion object {
        const val TAB_COUNT = 4
        private const val PREF_FAVORITES = "favorites"
        private const val PREF_SCAN_FOLDER = "scan_folder"
        private const val PREF_SCAN_RESULT = "scan_result"
    }
}
