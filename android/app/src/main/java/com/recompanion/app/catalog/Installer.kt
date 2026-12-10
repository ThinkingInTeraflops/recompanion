package com.recompanion.app.catalog

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

sealed interface DownloadState {
    data object None : DownloadState
    data class Running(val downloaded: Long, val total: Long) : DownloadState
    /** The installer APK is on the device, ready to install. */
    data class Ready(val file: File) : DownloadState
    data class Failed(val reason: String) : DownloadState
}

/** [knownTag] is the release tag we installed, when the install went through this app. */
data class InstalledInfo(val packageName: String, val versionName: String?, val knownTag: String?)

/**
 * Downloads a port's APK with Android's DownloadManager, hands it to the system
 * installer, and keeps track of what is installed. One installer file per entry.
 */
class Installer(private val context: Context) {
    private val downloads = context.getSystemService(DownloadManager::class.java)
    private val prefs = context.getSharedPreferences("catalog", Context.MODE_PRIVATE)
    private val pm: PackageManager get() = context.packageManager
    private val failed = HashMap<String, String>()

    private val dir: File? get() = context.getExternalFilesDir(DIR)

    fun fileFor(entryId: String): File? = dir?.let { File(it, "$entryId.apk") }

    val freeSpace: Long get() = dir?.usableSpace ?: 0

    fun installersSize(): Long = dir?.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0

    /** Only ever download from GitHub release pages, whatever the catalog says. */
    fun isTrusted(asset: ApkAsset): Boolean = asset.url.startsWith("https://github.com/")

    fun start(entry: CatalogEntry, asset: ApkAsset) {
        val tag = entry.release?.tag ?: ""
        synchronized(failed) { failed.remove(entry.id) }
        if (!isTrusted(asset)) {
            fail(entry.id, "This download is not hosted on GitHub, so it was blocked.")
            return
        }
        val target = fileFor(entry.id)
        if (target == null) {
            fail(entry.id, "Device storage is not available right now.")
            return
        }
        cancel(entry.id)
        target.delete()
        val request = DownloadManager.Request(Uri.parse(asset.url))
            .setTitle(entry.name)
            .setDescription("Downloading with Recompanion")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, DIR, "${entry.id}.apk")
        val id = try {
            downloads.enqueue(request)
        } catch (e: Exception) {
            fail(entry.id, "Android could not start the download.")
            return
        }
        prefs.edit().putLong("dl_${entry.id}", id).putString("dltag_${entry.id}", tag).apply()
    }

    private fun fail(entryId: String, reason: String) {
        synchronized(failed) { failed[entryId] = reason }
    }

    fun state(entryId: String): DownloadState {
        val id = prefs.getLong("dl_$entryId", -1)
        if (id != -1L) {
            var finished = true
            runCatching {
                downloads.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) {
                        when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                            DownloadManager.STATUS_SUCCESSFUL -> {}
                            DownloadManager.STATUS_FAILED -> {
                                fail(entryId, "The download failed. Check your connection and try again.")
                                fileFor(entryId)?.delete()
                            }
                            else -> {
                                finished = false
                                return DownloadState.Running(
                                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                                )
                            }
                        }
                    }
                }
            }
            if (finished) prefs.edit().remove("dl_$entryId").apply()
        }
        synchronized(failed) { failed[entryId] }?.let { return DownloadState.Failed(it) }
        val file = fileFor(entryId)
        return if (file != null && file.isFile && file.length() > 0) DownloadState.Ready(file) else DownloadState.None
    }

    fun cancel(entryId: String) {
        val id = prefs.getLong("dl_$entryId", -1)
        if (id != -1L) {
            runCatching { downloads.remove(id) }
            prefs.edit().remove("dl_$entryId").apply()
        }
    }

    fun deleteInstaller(entryId: String) {
        cancel(entryId)
        fileFor(entryId)?.delete()
        synchronized(failed) { failed.remove(entryId) }
    }

    /** The catalog's package name is a hint; the APK itself is the authority once we have it. */
    private fun packageNameOf(entry: CatalogEntry): String? =
        prefs.getString("pkg_${entry.id}", null) ?: entry.packageName

    fun installed(entry: CatalogEntry): InstalledInfo? {
        val pkg = packageNameOf(entry) ?: return null
        val info = try {
            pm.getPackageInfo(pkg, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        // An install we started counts once Android reports the package changed.
        val pendingTag = prefs.getString("pendingtag_${entry.id}", null)
        if (pendingTag != null && info.lastUpdateTime > prefs.getLong("pendingbase_${entry.id}", 0)) {
            prefs.edit()
                .putString("tag_${entry.id}", pendingTag)
                .remove("pendingtag_${entry.id}")
                .remove("pendingbase_${entry.id}")
                .apply()
        }
        return InstalledInfo(pkg, info.versionName, prefs.getString("tag_${entry.id}", null))
    }

    /** Opens Android's installer for the downloaded APK. Returns a message if it could not. */
    fun install(entry: CatalogEntry): String? {
        val file = fileFor(entry.id)?.takeIf { it.isFile } ?: return "The installer is no longer on the device. Download it again."
        val archive = pm.getPackageArchiveInfo(file.path, 0)
            ?: return "The downloaded file is not a valid Android app. Delete it and download again."
        val base = try {
            pm.getPackageInfo(archive.packageName, 0).lastUpdateTime
        } catch (e: PackageManager.NameNotFoundException) {
            0L
        }
        prefs.edit()
            .putString("pkg_${entry.id}", archive.packageName)
            .putString("pendingtag_${entry.id}", prefs.getString("dltag_${entry.id}", entry.release?.tag ?: ""))
            .putLong("pendingbase_${entry.id}", base)
            .apply()
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            null
        } catch (e: Exception) {
            "Android's installer could not be opened."
        }
    }

    fun launchIntent(info: InstalledInfo): Intent? = pm.getLaunchIntentForPackage(info.packageName)

    private companion object {
        const val DIR = "downloads"
    }
}
