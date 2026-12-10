package com.recompanion.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import android.Manifest
import android.os.Build
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp))
}

/** The landing page: what changed in the last seven days. */
@Composable
internal fun HomeScreen(vm: CatalogViewModel, ui: CatalogUi, modifier: Modifier = Modifier) {
    val fresh = ui.newThisWeek()
    val earlier = ui.earlierReleases()
    val updates = ui.updates
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (updates.isNotEmpty()) {
            item { Heading("Updates for your ports") }
            items(updates, key = { "u-${it.id}" }) { entry ->
                EntryCard(ui, entry, onClick = { vm.select(entry.id) })
            }
        }

        item { Heading("New this week") }
        if (fresh.isEmpty() && !ui.loading) {
            item { Text("No ports were released or updated in the last seven days.") }
        }
        items(fresh, key = { "n-${it.id}" }) { entry ->
            EntryCard(ui, entry, onClick = { vm.select(entry.id) }, note = if (ui.isNewPort(entry)) "New port" else "New version")
        }

        if (earlier.isNotEmpty()) {
            item { Heading("Earlier releases") }
            items(earlier, key = { "e-${it.id}" }) { entry ->
                EntryCard(ui, entry, onClick = { vm.select(entry.id) })
            }
        }
        item {
            Text(
                "Catalog dated ${ui.generated?.take(10) ?: "unknown"}. Open Browse to see all ${ui.entries.size} ports.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Everything that is the user's: installed ports, favorites, and their own game files. */
@Composable
internal fun LibraryScreen(vm: CatalogViewModel, ui: CatalogUi, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setScanFolder(uri)
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Turn the check on either way; the section explains if Android is still blocking notifications.
        vm.setNotifyUpdates(true)
    }
    val installed = ui.installedEntries
    val favorites = ui.entries.filter { it.id in ui.favorites && ui.statusOf(it.id).installed == null }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section("Installed ports") {
            if (installed.isEmpty()) {
                Text("Nothing from the catalog is installed yet. Ports you install show up here, with a note when an update is out.")
            }
            installed.forEach { entry -> EntryCard(ui, entry, onClick = { vm.select(entry.id) }) }
            if (ui.installersSize > 0) {
                Text(
                    "Downloaded installers are using ${fmt(context, ui.installersSize)}. Delete them from each port's page once installed.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        if (favorites.isNotEmpty()) {
            Section("Favorites") {
                favorites.forEach { entry -> EntryCard(ui, entry, onClick = { vm.select(entry.id) }) }
            }
        }

        Section("Update notifications") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRing()
                    .toggleable(value = ui.notifyUpdates, role = Role.Switch, onValueChange = { on ->
                        if (on && Build.VERSION.SDK_INT >= 33 && !UpdateWorker.canNotify(context)) {
                            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            vm.setNotifyUpdates(on)
                        }
                    })
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Tell me when an installed port has an update", modifier = Modifier.weight(1f))
                Switch(checked = ui.notifyUpdates, onCheckedChange = null)
            }
            Text(
                "Checks the catalog about twice a day when the device is online. It only notifies you. Nothing is downloaded or installed until you choose to.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (ui.notifyUpdates) {
                if (!UpdateWorker.canNotify(context)) {
                    Text(
                        "Notifications for Recompanion are turned off in Android's settings, so nothing will show until you allow them there.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(onClick = vm::checkUpdatesNow) { Text("Check now") }
            }
        }

        Section("Your game files") {
            val scan = ui.scan
            if (ui.scanFolder == null) {
                Text("Point Recompanion at the folder where you keep your own game files, and it lists which ports each one could be used with.")
                Text(
                    "The scan only reads file names and sizes on this device. Nothing is copied, changed or uploaded.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = { pickFolder.launch(null) }) { Text("Scan a folder") }
            } else {
                Text("Folder: ${ui.scanFolderLabel}", style = MaterialTheme.typography.bodySmall)
                if (ui.scanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("Scanning... ${ui.scanSeen} files checked")
                    OutlinedButton(onClick = vm::cancelScan) { Text("Stop") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = vm::rescan) { Text("Scan again") }
                        OutlinedButton(onClick = { pickFolder.launch(ui.scanFolder) }) { Text("Change folder") }
                        TextButton(onClick = vm::forgetScan) { Text("Forget") }
                    }
                }

                if (scan != null && !ui.scanning) {
                    if (scan.matched.isEmpty()) {
                        Text("No game files in this folder match a port in the catalog (${scan.filesSeen} files checked).")
                    } else {
                        Text(
                            "${scan.matched.size} of your game files match ports in the catalog.",
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    scan.matched.forEachIndexed { index, file ->
                        if (index > 0) HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(file.name)
                            Text(
                                fmt(context, file.size) + if (file.folder.isNotEmpty()) "  -  in ${file.folder}" else "",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            file.matches.forEach { match ->
                                val entry = ui.entry(match.entryId) ?: return@forEach
                                TextButton(onClick = { vm.select(entry.id) }) {
                                    Text("${entry.name}  (${if (match.exact) "exact version" else "name match"})")
                                }
                            }
                        }
                    }
                    if (scan.unmatched > 0) {
                        Text(
                            if (scan.unmatched == 1) "1 other game file matched nothing in the catalog."
                            else "${scan.unmatched} other game files matched nothing in the catalog.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (scan.truncated) {
                        Text(
                            "The folder is very large or deep, so the scan stopped early. Pick a more specific folder to cover the rest.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (scan.matched.any { f -> f.matches.any { !it.exact } }) {
                        Text(
                            "A name match is a guess from the file name. Ports often need one specific version or region, so check the port's page before relying on it.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}
