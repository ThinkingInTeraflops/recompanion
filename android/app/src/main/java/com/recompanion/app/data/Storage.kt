package com.recompanion.app.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import com.recompanion.app.core.NspException
import com.recompanion.app.core.OutputSink
import com.recompanion.app.core.RandomSource
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/** Reads an NSP the user picked with the system file picker, without copying it. */
class UriSource(context: Context, uri: Uri) : RandomSource, Closeable {
    private val pfd = try {
        context.contentResolver.openFileDescriptor(uri, "r")
    } catch (e: Exception) {
        null
    } ?: throw NspException("Could not open the NSP. Pick it again.")

    private val channel = FileInputStream(pfd.fileDescriptor).channel

    override fun read(pos: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var at = pos
        while (buf.hasRemaining()) {
            val n = try {
                channel.read(buf, at)
            } catch (e: IOException) {
                // Cloud-backed files are streams and cannot be read out of order.
                throw NspException("Could not read the NSP. If it is in cloud storage, download it to the device first.")
            }
            if (n < 0) throw NspException("The NSP ends too early. The dump may be incomplete.")
            at += n
        }
        return buf.array()
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { pfd.close() }
    }
}

/**
 * Writes into a folder the user picked. Works anywhere the picker can reach,
 * but every file costs a round trip to the storage provider, so it is slow
 * for games with thousands of files.
 */
class SafSink(private val resolver: ContentResolver, treeUri: Uri, folderName: String) : OutputSink {
    private val dirs = HashMap<String, Uri>()

    init {
        val treeRoot = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        dirs[""] = create(treeRoot, DocumentsContract.Document.MIME_TYPE_DIR, folderName)
    }

    private fun create(parent: Uri, mime: String, name: String): Uri = try {
        DocumentsContract.createDocument(resolver, parent, mime, name)
    } catch (e: Exception) {
        null
    } ?: throw NspException("Could not create \"$name\" in the chosen folder. Pick the folder again or use app storage.")

    private fun dir(path: String): Uri = dirs[path] ?: run {
        val parent = dir(path.substringBeforeLast('/', ""))
        create(parent, DocumentsContract.Document.MIME_TYPE_DIR, path.substringAfterLast('/')).also { dirs[path] = it }
    }

    override fun makeDir(path: String) {
        dir(path)
    }

    override fun createFile(path: String): OutputStream {
        val parent = dir(path.substringBeforeLast('/', ""))
        val uri = create(parent, "application/octet-stream", path.substringAfterLast('/'))
        return resolver.openOutputStream(uri) ?: throw NspException("Could not write to the chosen folder.")
    }
}

object StorageInfo {
    /** Where "app storage" extractions live. No permission needed; removed if the app is uninstalled. */
    fun extractedRoot(context: Context): File {
        val root = context.getExternalFilesDir("extracted") ?: File(context.filesDir, "extracted")
        root.mkdirs()
        return root
    }

    fun dirSize(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Free space behind a picked folder, or null when Android won't tell us (SD cards, USB drives). */
    fun freeSpaceForTree(treeUri: Uri): Long? {
        if (treeUri.authority != "com.android.externalstorage.documents") return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        if (!id.startsWith("primary:")) return null
        return Environment.getExternalStorageDirectory().usableSpace
    }

    /** A readable name for a picked folder, e.g. "Internal storage/Games". */
    fun treeLabel(treeUri: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return "Chosen folder"
        val volume = id.substringBefore(':')
        val path = id.substringAfter(':', "")
        val base = if (volume == "primary") "Internal storage" else "SD card or USB"
        return if (path.isEmpty()) base else "$base/$path"
    }
}
