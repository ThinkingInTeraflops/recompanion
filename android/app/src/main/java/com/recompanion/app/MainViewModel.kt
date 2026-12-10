package com.recompanion.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.recompanion.app.core.ExtractOptions
import com.recompanion.app.core.KeySet
import com.recompanion.app.core.NspException
import com.recompanion.app.core.NspExtractor
import com.recompanion.app.core.safeName
import com.recompanion.app.data.StorageInfo
import com.recompanion.app.data.UriSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/** A game already extracted into app storage. */
data class ExtractedItem(val name: String, val dir: File, val size: Long)

/** Everything the "before you extract" prompt needs to show. */
data class ConfirmInfo(
    val name: String,
    val fileCount: Int,
    val needed: Long,
    /** Free space at the destination, or null when Android can't report it. */
    val free: Long?,
    /** Size of an earlier extraction that will be replaced, which frees up as we go. */
    val replacing: Long,
    val destination: String,
    val slowFolder: Boolean,
    val notes: List<String>,
) {
    private val available: Long? get() = free?.plus(replacing)
    val enough: Boolean get() = available?.let { it >= needed + SAFETY_MARGIN } ?: true
    val shortBy: Long get() = available?.let { needed + SAFETY_MARGIN - it } ?: 0
    val freeAfter: Long? get() = available?.minus(needed)
    val tight: Boolean get() = enough && (freeAfter ?: Long.MAX_VALUE) < LOW_SPACE

    companion object {
        const val SAFETY_MARGIN = 100L * 1024 * 1024
        const val LOW_SPACE = 1024L * 1024 * 1024
    }
}

data class UiState(
    val keyCount: Int? = null,
    val nspUri: Uri? = null,
    val nspName: String? = null,
    val nspSize: Long? = null,
    val exefs: Boolean = true,
    val romfs: Boolean = true,
    val useFolder: Boolean = false,
    val folderUri: Uri? = null,
    val folderLabel: String? = null,
    val analyzing: Boolean = false,
    val confirm: ConfirmInfo? = null,
    val error: String? = null,
    val extracted: List<ExtractedItem> = emptyList(),
    val freeSpace: Long = 0,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Context = application
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val keysFile = File(app.filesDir, "prod.keys")
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private var prepared: PreparedJob? = null

    init {
        loadKeys()
        restoreFolder()
        refreshExtracted()
        viewModelScope.launch {
            ExtractionManager.state.collect { state ->
                if (state !is JobState.Running) refreshExtracted()
            }
        }
    }

    // ------------------------------------------------------------ keys

    private fun loadKeys() {
        viewModelScope.launch(Dispatchers.IO) {
            val count = if (keysFile.exists()) runCatching { KeySet.parse(keysFile.readText()).count }.getOrNull() else null
            _ui.update { it.copy(keyCount = count) }
        }
    }

    fun importKeys(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(MAX_KEYS_FILE + 1)
                    var n = 0
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    buf.copyOf(n)
                } ?: throw NspException("Could not open that file.")
                if (bytes.size > MAX_KEYS_FILE) throw NspException("That file is too large to be a keys file.")
                val keys = KeySet.parse(String(bytes, Charsets.UTF_8))
                if (!keys.has("header_key")) {
                    throw NspException("That doesn't look like prod.keys: it has no header_key. Pick the prod.keys file dumped from your Switch.")
                }
                keysFile.writeBytes(bytes)
                _ui.update { it.copy(keyCount = keys.count) }
            } catch (e: Exception) {
                showError(e)
            }
        }
    }

    fun removeKeys() {
        keysFile.delete()
        _ui.update { it.copy(keyCount = null) }
    }

    // ------------------------------------------------------------ choices

    fun setNsp(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            var name: String? = null
            var size: Long? = null
            runCatching {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst()) {
                            name = c.getString(0)
                            size = if (c.isNull(1)) null else c.getLong(1)
                        }
                    }
            }
            _ui.update { it.copy(nspUri = uri, nspName = name ?: "Selected file", nspSize = size) }
        }
    }

    fun setExefs(on: Boolean) = _ui.update { it.copy(exefs = on) }
    fun setRomfs(on: Boolean) = _ui.update { it.copy(romfs = on) }
    fun setUseFolder(on: Boolean) = _ui.update { it.copy(useFolder = on) }

    fun setFolder(uri: Uri) {
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        prefs.edit().putString(PREF_FOLDER, uri.toString()).apply()
        _ui.update { it.copy(useFolder = true, folderUri = uri, folderLabel = StorageInfo.treeLabel(uri)) }
    }

    private fun restoreFolder() {
        val saved = prefs.getString(PREF_FOLDER, null)?.let(Uri::parse) ?: return
        val stillAllowed = app.contentResolver.persistedUriPermissions.any { it.uri == saved && it.isWritePermission }
        if (stillAllowed) _ui.update { it.copy(folderUri = saved, folderLabel = StorageInfo.treeLabel(saved)) }
    }

    // ------------------------------------------------------------ extraction

    /** Step 1: read the NSP's file tables and work out size and free space, then ask the user. */
    fun analyze() {
        val s = _ui.value
        val uri = s.nspUri ?: return
        if (s.analyzing || ExtractionManager.state.value is JobState.Running) return
        _ui.update { it.copy(analyzing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            var source: UriSource? = null
            try {
                if (!keysFile.exists()) throw NspException("Import your prod.keys first.")
                if (!s.exefs && !s.romfs) throw NspException("Tick ExeFS, RomFS, or both.")
                if (s.useFolder && s.folderUri == null) throw NspException("Choose a folder, or switch to app storage.")

                val keys = KeySet.parse(keysFile.readText())
                source = UriSource(app, uri)
                val extractor = NspExtractor(source, keys)
                val plan = extractor.plan(ExtractOptions(exefs = s.exefs, romfs = s.romfs))
                if (plan.jobs.isEmpty()) {
                    throw NspException(plan.notes.joinToString(" ").ifEmpty { "There is nothing to extract with these options." })
                }

                val name = safeName((s.nspName ?: "game").removeSuffix(".nsp").removeSuffix(".NSP")).take(80)
                val destination: Destination
                val free: Long?
                var replacing = 0L
                if (s.useFolder && s.folderUri != null) {
                    destination = Destination.Folder(s.folderUri, s.folderLabel ?: "Chosen folder")
                    free = StorageInfo.freeSpaceForTree(s.folderUri)
                } else {
                    val root = StorageInfo.extractedRoot(app)
                    val dir = File(root, name)
                    destination = Destination.AppStorage(dir)
                    free = root.usableSpace
                    if (dir.exists()) replacing = StorageInfo.dirSize(dir)
                }

                prepared?.source?.close()
                prepared = PreparedJob(name, source, extractor, plan, destination)
                val info = ConfirmInfo(
                    name = name,
                    fileCount = plan.fileCount,
                    needed = plan.totalBytes,
                    free = free,
                    replacing = replacing,
                    destination = destination.label,
                    slowFolder = destination is Destination.Folder && plan.fileCount > 2000,
                    notes = plan.notes,
                )
                _ui.update { it.copy(analyzing = false, confirm = info) }
            } catch (e: Exception) {
                source?.close()
                _ui.update { it.copy(analyzing = false) }
                showError(e)
            }
        }
    }

    fun dismissConfirm() {
        prepared?.source?.close()
        prepared = null
        _ui.update { it.copy(confirm = null) }
    }

    /** Step 2: the user said yes. */
    fun startConfirmed() {
        val job = prepared ?: return
        prepared = null
        _ui.update { it.copy(confirm = null) }
        ExtractionManager.pending = job
        ExtractionManager.cancelRequested = false
        ExtractionManager.state.value = JobState.Running(job.name, 0, job.plan.totalBytes)
        try {
            ContextCompat.startForegroundService(app, Intent(app, ExtractionService::class.java))
        } catch (e: Exception) {
            ExtractionManager.pending = null
            job.source.close()
            ExtractionManager.state.value = JobState.Failed(job.name, "Android would not let the extraction start. Open the app and try again.")
        }
    }

    fun cancel() {
        ExtractionManager.cancelRequested = true
    }

    fun dismissResult() {
        if (ExtractionManager.state.value !is JobState.Running) ExtractionManager.state.value = JobState.Idle
    }

    // ------------------------------------------------------------ storage

    fun refreshExtracted() {
        viewModelScope.launch(Dispatchers.IO) {
            val root = StorageInfo.extractedRoot(app)
            val items = (root.listFiles() ?: emptyArray())
                .filter { it.isDirectory }
                .map { ExtractedItem(it.name, it, StorageInfo.dirSize(it)) }
                .sortedBy { it.name.lowercase() }
            _ui.update { it.copy(extracted = items, freeSpace = root.usableSpace) }
        }
    }

    fun delete(item: ExtractedItem) {
        viewModelScope.launch(Dispatchers.IO) {
            // Never touch anything outside our own extraction folder.
            val root = StorageInfo.extractedRoot(app).canonicalFile
            if (item.dir.canonicalFile.parentFile == root) item.dir.deleteRecursively()
            refreshExtracted()
        }
    }

    fun clearError() = _ui.update { it.copy(error = null) }

    private fun showError(e: Exception) {
        val message = if (e is NspException) e.message else null
        _ui.update { it.copy(error = message ?: "Something went wrong: ${e.message ?: e.javaClass.simpleName}") }
    }

    override fun onCleared() {
        prepared?.source?.close()
    }

    private companion object {
        const val PREF_FOLDER = "folder_uri"
        const val MAX_KEYS_FILE = 1024 * 1024
    }
}
