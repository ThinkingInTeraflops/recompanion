package com.recompanion.app.catalog

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.security.MessageDigest

/** A game file found by the scan. [folder] is its path inside the scanned folder. */
data class ScannedFile(val name: String, val folder: String, val size: Long, val matches: List<PortMatch>)

data class ScanResult(
    val matched: List<ScannedFile>,
    /** Game-type files that fit no port in the catalog. */
    val unmatched: Int,
    val filesSeen: Int,
    /** True when the scan stopped early at [FolderScanner.MAX_FILES] or [FolderScanner.MAX_DEPTH]. */
    val truncated: Boolean,
)

/**
 * Walks a folder the user picked and matches the game files in it against the catalog.
 * Only reads file names and sizes, plus a checksum for candidates when a port lists
 * exact checksums. Nothing is copied, changed or uploaded.
 */
class FolderScanner(private val resolver: ContentResolver) {

    fun scan(
        treeUri: Uri,
        rules: Map<String, MatchRule>,
        onProgress: (filesSeen: Int) -> Unit,
        isCancelled: () -> Boolean,
    ): ScanResult {
        val extensions = GameMatcher.interestingExtensions(rules.values)
        val fileNames = GameMatcher.interestingFileNames(rules.values)
        val matched = ArrayList<ScannedFile>()
        var unmatched = 0
        var seen = 0
        var truncated = false

        // (document id, path shown to the user, depth)
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.addLast(Triple(DocumentsContract.getTreeDocumentId(treeUri), "", 0))
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        while (stack.isNotEmpty() && !isCancelled()) {
            val (docId, path, depth) = stack.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val cursor = try {
                resolver.query(children, columns, null, null, null)
            } catch (e: Exception) {
                null   // a folder we can't read: skip it
            } ?: continue
            cursor.use { c ->
                while (c.moveToNext() && !isCancelled()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth >= MAX_DEPTH) truncated = true
                        else if (!name.startsWith(".")) stack.addLast(Triple(id, if (path.isEmpty()) name else "$path/$name", depth + 1))
                        continue
                    }
                    if (++seen % 50 == 0) onProgress(seen)
                    if (seen > MAX_FILES) {
                        truncated = true
                        return ScanResult(sort(matched), unmatched, seen, true)
                    }
                    if (GameMatcher.extension(name) !in extensions && name.lowercase() !in fileNames) continue

                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val needsHash = size in 1..MAX_HASH_SIZE && rules.values.any { GameMatcher.wantsChecksum(name, it) }
                    val sha1 = if (needsHash) sha1(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), isCancelled) else null
                    val matches = GameMatcher.match(name, sha1, rules)
                    if (matches.isEmpty()) unmatched++ else matched += ScannedFile(name, path, size, matches)
                }
            }
        }
        onProgress(seen)
        return ScanResult(sort(matched), unmatched, seen, truncated)
    }

    private fun sort(files: List<ScannedFile>): List<ScannedFile> = files.sortedBy { it.name.lowercase() }

    private fun sha1(uri: Uri, isCancelled: () -> Boolean): String? = try {
        val digest = MessageDigest.getInstance("SHA-1")
        resolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(256 * 1024)
            while (!isCancelled()) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        if (isCancelled()) null else digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val MAX_DEPTH = 8
        const val MAX_FILES = 50_000
        /** Cartridge-sized games only; disc images are too slow to checksum during a scan. */
        const val MAX_HASH_SIZE = 256L * 1024 * 1024
    }
}
