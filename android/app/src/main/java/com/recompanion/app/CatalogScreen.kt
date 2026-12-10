package com.recompanion.app

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.recompanion.app.catalog.ApkAsset
import com.recompanion.app.catalog.CatalogEntry
import com.recompanion.app.catalog.CatalogOrigin
import com.recompanion.app.catalog.DownloadState

private const val DOWNLOAD_MARGIN = 100L * 1024 * 1024

/** Messages from the catalog side (failed update, install problems), shown over any tab. */
@Composable
internal fun CatalogMessages(vm: CatalogViewModel, ui: CatalogUi) {
    ui.message?.let { message ->
        AlertDialog(
            onDismissRequest = vm::clearMessage,
            title = { Text("Heads up") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = vm::clearMessage) { Text("OK") } },
        )
    }
}

private fun kindLabel(kind: String): String = when (kind) {
    "recomp" -> "Recompilation"
    "decomp" -> "Decompilation"
    else -> "Port"
}

/** One port in a list. [note] replaces the usual status badge, e.g. "New port". */
@Composable
internal fun EntryCard(ui: CatalogUi, entry: CatalogEntry, onClick: () -> Unit, note: String? = null) {
    val status = ui.statusOf(entry.id)
    Card(
        onClick = onClick,
        // Coming back from a port page with a controller lands on the card you opened.
        modifier = Modifier.fillMaxWidth().focusRing().focusWhenShown(ui.lastSelectedId == entry.id),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleMedium)
            Text(
                "${entry.platform}  -  ${kindLabel(entry.kind)}" +
                    (entry.release?.let { "  -  ${it.tag} (${it.date})" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
            )
            val badges = listOfNotNull(
                note,
                when {
                    status.download is DownloadState.Running -> "Downloading..."
                    ui.hasUpdate(entry) -> "Update available"
                    status.installed != null -> "Installed"
                    status.download is DownloadState.Ready -> "Downloaded, not installed"
                    entry.id in ui.favorites -> "Favorite"
                    else -> null
                },
                if (ui.filesFor(entry.id).isNotEmpty()) "You have this game" else null,
            )
            if (badges.isNotEmpty()) {
                Text(
                    badges.joinToString("  -  "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
internal fun BrowseScreen(vm: CatalogViewModel, ui: CatalogUi, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val visible = ui.visible
    Column(modifier = modifier.fillMaxSize()) {
        OutlinedTextField(
            value = ui.query,
            onValueChange = vm::setQuery,
            label = { Text("Search games") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp),
        )
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ViewFilter.entries.forEach { view ->
                FilterChip(selected = ui.view == view, onClick = { vm.setView(view) }, label = { Text(view.label) })
            }
            ui.platforms.forEach { platform ->
                FilterChip(
                    selected = ui.platform == platform,
                    onClick = { vm.setPlatform(if (ui.platform == platform) null else platform) },
                    label = { Text(platform) },
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val source = when (ui.origin) {
                CatalogOrigin.BUNDLED -> "built-in list"
                CatalogOrigin.SAVED -> "saved list"
                CatalogOrigin.FRESH -> "just updated"
            }
            Text(
                "${visible.size} of ${ui.entries.size} projects  -  ${ui.generated?.take(10) ?: "undated"} ($source)",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (ui.canRefresh) {
                TextButton(onClick = { vm.refresh() }, enabled = !ui.refreshing) {
                    Text(if (ui.refreshing) "Updating..." else "Update")
                }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (visible.isEmpty() && !ui.loading) {
                item {
                    Text(
                        when (ui.view) {
                            ViewFilter.INSTALLED -> "Nothing from the catalog is installed yet."
                            ViewFilter.FAVORITES -> "No favorites yet. Open a game and tap Add to favorites."
                            ViewFilter.ALL -> "No games match that search."
                        },
                        modifier = Modifier.padding(top = 24.dp),
                    )
                }
            }
            items(visible, key = { it.id }) { entry ->
                EntryCard(ui, entry, onClick = { vm.select(entry.id) })
            }
            if (ui.installersSize > 0) {
                item {
                    Text(
                        "Downloaded installers are using ${fmt(context, ui.installersSize)}. Delete them from each game's page once installed.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
internal fun EntryDetail(vm: CatalogViewModel, ui: CatalogUi, entry: CatalogEntry, onConvert: () -> Unit, modifier: Modifier) {
    BackHandler { vm.select(null) }
    val context = LocalContext.current
    val status = ui.statusOf(entry.id)
    val release = entry.release
    val assets = release?.assets.orEmpty()
    var chosen by remember(entry.id) { mutableStateOf(assets.firstOrNull()) }
    var confirmDownload by remember(entry.id) { mutableStateOf<ApkAsset?>(null) }
    var confirmInstall by remember(entry.id) { mutableStateOf(false) }

    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = { vm.select(null) }, modifier = Modifier.focusWhenShown()) { Text("< Back") }

        Section(entry.name) {
            Text("${entry.platform}  -  ${kindLabel(entry.kind)}", style = MaterialTheme.typography.bodySmall)
            entry.description?.let { Text(it) }
            Text("By ${entry.repo.substringBefore('/')}" + (entry.stars?.let { "  -  $it stars on GitHub" } ?: ""),
                style = MaterialTheme.typography.bodySmall)
            if (entry.archived) {
                Text("This project is archived: its author no longer updates it.", color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { open(entry.homepage) }) { Text("Project page") }
                TextButton(onClick = { vm.toggleFavorite(entry.id) }) {
                    Text(if (entry.id in ui.favorites) "Remove favorite" else "Add to favorites")
                }
            }
        }

        Section("What you need") {
            Text(entry.requires)
            Text(
                "Recompanion only downloads the port itself. It never includes or downloads game files.",
                style = MaterialTheme.typography.bodySmall,
            )
            val found = ui.filesFor(entry.id)
            if (found.isNotEmpty()) {
                Text("Found in your scanned folder:", fontWeight = FontWeight.Medium)
                found.forEach { file ->
                    val exact = file.matches.any { it.entryId == entry.id && it.exact }
                    Text(
                        "${file.name}  (${if (exact) "exact version match" else "matched by name"})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (found.none { f -> f.matches.any { it.entryId == entry.id && it.exact } }) {
                    Text(
                        "A name match is a good sign, but the port may need one specific version or region of the game.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else if (ui.scan == null && !entry.match.isEmpty) {
                Text(
                    "Scan a folder in My Library to check whether you already have this game.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (entry.needsNsp) {
                OutlinedButton(onClick = onConvert) { Text("Convert my NSP") }
            }
        }

        Section("Get it") {
            if (release == null) {
                Text("This project has not published a release yet.")
                OutlinedButton(onClick = { open(entry.homepage) }) { Text("Open project page") }
            } else {
                InfoRow("Latest version", release.tag + if (release.prerelease) " (pre-release)" else "")
                InfoRow("Released", release.date)
                status.installed?.let { info ->
                    InfoRow("Installed", info.knownTag?.takeIf { it.isNotEmpty() } ?: info.versionName ?: "yes")
                    if (ui.hasUpdate(entry)) {
                        Text("A newer version is available.", color = MaterialTheme.colorScheme.primary)
                    }
                }

                if (assets.isEmpty()) {
                    Text("This release has no Android installer attached. Check the release page for how to get it.")
                } else if (assets.size > 1 && status.download !is DownloadState.Running) {
                    Text("This release has more than one installer. The project page explains which suits your device.",
                        style = MaterialTheme.typography.bodySmall)
                    assets.forEach { asset ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = chosen == asset, onClick = { chosen = asset })
                            Column {
                                Text(asset.name)
                                Text(fmt(context, asset.size), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                } else if (assets.size == 1) {
                    InfoRow("Download size", fmt(context, assets[0].size))
                }

                when (val d = status.download) {
                    is DownloadState.Running -> {
                        if (d.total > 0) {
                            LinearProgressIndicator(
                                progress = { d.downloaded.toFloat() / d.total },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("${fmt(context, d.downloaded)} of ${fmt(context, d.total)}")
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text("Starting download...")
                        }
                        OutlinedButton(onClick = { vm.cancelDownload(entry) }) { Text("Cancel download") }
                    }
                    is DownloadState.Ready -> {
                        Text("Installer downloaded (${fmt(context, d.file.length())}).")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { confirmInstall = true }) {
                                Text(
                                    when {
                                        status.installed == null -> "Install"
                                        status.installed.knownTag == release.tag -> "Reinstall"
                                        else -> "Install update"
                                    }
                                )
                            }
                            OutlinedButton(onClick = { vm.deleteInstaller(entry) }) { Text("Delete installer") }
                        }
                        if (status.installed != null) {
                            Text(
                                "If the app is already up to date, delete the installer to get ${fmt(context, d.file.length())} back.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    is DownloadState.Failed -> {
                        Text(d.reason, color = MaterialTheme.colorScheme.error)
                        chosen?.let { asset -> Button(onClick = { confirmDownload = asset }) { Text("Try again") } }
                    }
                    DownloadState.None -> chosen?.let { asset ->
                        Button(onClick = { confirmDownload = asset }) {
                            Text(
                                when {
                                    ui.hasUpdate(entry) -> "Download update"
                                    status.installed != null -> "Download again"
                                    else -> "Download"
                                }
                            )
                        }
                    }
                }

                if (status.installed != null) {
                    OutlinedButton(onClick = { vm.launch(entry) }) { Text("Open") }
                }
                TextButton(onClick = { open(release.url) }) { Text("Release notes") }
            }
        }
    }

    // ---- prompts

    confirmDownload?.let { asset ->
        val enough = ui.freeSpace >= asset.size + DOWNLOAD_MARGIN
        AlertDialog(
            onDismissRequest = { confirmDownload = null },
            title = { Text(if (enough) "Download ${entry.name}?" else "Not enough storage") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoRow("Download size", fmt(context, asset.size))
                    InfoRow("Free now", fmt(context, ui.freeSpace))
                    if (enough) {
                        Text("From: github.com/${entry.repo}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "The installed app will take more space than the download, and the installer file stays on your device until you delete it. This port is made by its own developers, not by Recompanion, and it needs your own game files to run.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Text("Free up at least ${fmt(context, asset.size + DOWNLOAD_MARGIN - ui.freeSpace)} more, then try again.")
                    }
                }
            },
            confirmButton = {
                if (enough) {
                    Button(onClick = { vm.download(entry, asset); confirmDownload = null }) { Text("Download") }
                } else {
                    TextButton(onClick = { confirmDownload = null }) { Text("Close") }
                }
            },
            dismissButton = {
                if (enough) TextButton(onClick = { confirmDownload = null }) { Text("Cancel") }
            },
        )
    }

    if (confirmInstall) {
        AlertDialog(
            onDismissRequest = { confirmInstall = false },
            title = { Text("Install ${entry.name}?") },
            text = {
                Text(
                    "Android's own installer takes over from here. The first time, Android asks you to allow Recompanion to install apps; that permission is yours to grant or refuse. Only install ports from projects you trust."
                )
            },
            confirmButton = {
                Button(onClick = { confirmInstall = false; vm.install(entry) }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { confirmInstall = false }) { Text("Cancel") } },
        )
    }
}
