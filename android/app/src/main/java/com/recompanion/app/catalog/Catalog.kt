package com.recompanion.app.catalog

import android.content.Context
import com.recompanion.app.Config
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class ApkAsset(val name: String, val url: String, val size: Long)

data class Release(
    val tag: String,
    val name: String,
    /** ISO date-time from GitHub, e.g. 2026-08-27T10:00:00Z. */
    val publishedAt: String?,
    val prerelease: Boolean,
    val url: String,
    val assets: List<ApkAsset>,
) {
    val date: String get() = publishedAt?.take(10) ?: "unknown date"
}

data class CatalogEntry(
    val id: String,
    val name: String,
    val platform: String,
    /** recomp, decomp or port */
    val kind: String,
    val repo: String,
    val homepage: String,
    val packageName: String?,
    val description: String?,
    /** What the user has to supply themselves. */
    val requires: String,
    val stars: Int?,
    val archived: Boolean,
    /** True when the port needs the romfs/exefs that the Convert tab produces. */
    val needsNsp: Boolean,
    val release: Release?,
    /** When the project's repository was created (ISO date-time), if known. */
    val createdAt: String? = null,
    /** How the folder scan recognises the game this port needs. */
    val match: MatchRule = MatchRule(),
)

data class Catalog(val generated: String?, val entries: List<CatalogEntry>)

enum class CatalogOrigin { BUNDLED, SAVED, FRESH }

private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key)

private fun JSONObject.strings(key: String): List<String> =
    optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it).lowercase() } } ?: emptyList()

object CatalogParser {
    fun parse(text: String): Catalog {
        val root = JSONObject(text)
        val array = root.getJSONArray("entries")
        val entries = ArrayList<CatalogEntry>(array.length())
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            // Skip anything malformed rather than failing the whole catalog.
            val id = o.str("id") ?: continue
            val name = o.str("name") ?: continue
            val repo = o.str("repo") ?: continue
            val release = o.optJSONObject("release")?.let { r ->
                val assets = r.optJSONArray("assets")
                Release(
                    tag = r.str("tag") ?: "",
                    name = r.str("name") ?: r.str("tag") ?: "",
                    publishedAt = r.str("publishedAt"),
                    prerelease = r.optBoolean("prerelease", false),
                    url = r.str("url") ?: "https://github.com/$repo/releases",
                    assets = (0 until (assets?.length() ?: 0)).mapNotNull { j ->
                        val a = assets!!.getJSONObject(j)
                        val url = a.str("url") ?: return@mapNotNull null
                        ApkAsset(a.str("name") ?: "app.apk", url, a.optLong("size", 0))
                    },
                )
            }
            entries += CatalogEntry(
                id = id,
                name = name,
                platform = o.str("platform") ?: "Other",
                kind = o.str("kind") ?: "port",
                repo = repo,
                homepage = o.str("homepage") ?: "https://github.com/$repo",
                packageName = o.str("packageName"),
                description = o.str("description"),
                requires = o.str("requires") ?: "Your own copy of the original game.",
                stars = if (o.isNull("stars")) null else o.optInt("stars"),
                archived = o.optBoolean("archived", false),
                needsNsp = o.optBoolean("needsNsp", false),
                release = release,
                createdAt = o.str("createdAt"),
                match = o.optJSONObject("match")?.let { m ->
                    MatchRule(
                        extensions = m.strings("extensions"),
                        keywords = m.optJSONArray("keywords")?.let { groups ->
                            (0 until groups.length()).mapNotNull { g ->
                                groups.optJSONArray(g)?.let { words ->
                                    (0 until words.length()).map { words.optString(it).lowercase() }
                                }
                            }
                        } ?: emptyList(),
                        files = m.strings("files"),
                        sha1 = m.strings("sha1"),
                    )
                } ?: MatchRule(),
            )
        }
        return Catalog(root.str("generated"), entries)
    }
}

class CatalogRepository(private val context: Context) {
    private val saved = File(context.filesDir, "catalog.json")

    /** The newest catalog already on the device: the last successful download, else the bundled one. */
    fun loadLocal(): Pair<Catalog, CatalogOrigin> {
        val bundled = CatalogParser.parse(
            context.assets.open("catalog.json").use { it.readBytes().toString(Charsets.UTF_8) }
        )
        val downloaded = if (saved.exists()) runCatching { CatalogParser.parse(saved.readText()) }.getOrNull() else null
        // After an app update the bundled catalog can be newer than the last download.
        return if (downloaded != null && !downloaded.isOlderThan(bundled)) downloaded to CatalogOrigin.SAVED
        else bundled to CatalogOrigin.BUNDLED
    }

    /** "generated" is an ISO date-time, so plain text comparison orders it correctly. */
    private fun Catalog.isOlderThan(other: Catalog): Boolean = (generated ?: "") < (other.generated ?: "")

    val canRefresh: Boolean get() = Config.CATALOG_URL.startsWith("https://")

    /** Downloads the latest catalog and keeps it for next time. Throws [IOException] with a readable message. */
    fun refresh(): Catalog {
        if (!canRefresh) throw IOException("No catalog address is set up yet.")
        val connection = URL(Config.CATALOG_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            if (connection.responseCode != 200) throw IOException("The catalog server answered ${connection.responseCode}.")
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_CATALOG) throw IOException("The catalog is larger than expected.")
                }
                out.toByteArray()
            }
            val text = bytes.toString(Charsets.UTF_8)
            val catalog = try {
                CatalogParser.parse(text)
            } catch (e: Exception) {
                throw IOException("The downloaded catalog could not be read.")
            }
            if (catalog.entries.isEmpty()) throw IOException("The downloaded catalog is empty.")
            // Never go backwards: keep what we have if the server's copy is older.
            val local = loadLocal().first
            if (catalog.isOlderThan(local)) return local
            saved.writeText(text)
            return catalog
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val MAX_CATALOG = 8 * 1024 * 1024
    }
}
