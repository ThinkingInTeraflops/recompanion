package com.recompanion.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.view.KeyEvent
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.RectangleShape
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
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
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val catalogVm: CatalogViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) openFromNotification(intent)
        setContent {
            AppTheme { AppRoot(vm, catalogVm) }
        }
    }

    override fun onResume() {
        super.onResume()
        // Free space and installed apps may have changed while we were away
        // (for example, coming back from Android's installer).
        vm.refreshExtracted()
        catalogVm.refreshStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFromNotification(intent)
    }

    /** An update notification carries the port it is about: open that port's page. */
    private fun openFromNotification(intent: Intent?) {
        intent?.getStringExtra(EXTRA_ENTRY)?.let { catalogVm.select(it) }
    }

    /**
     * Controller buttons. The D-pad and left stick already move focus; this adds
     * A = select, B = back, and L1 / R1 = previous / next tab.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> return super.dispatchKeyEvent(event.withKey(KeyEvent.KEYCODE_DPAD_CENTER))
            KeyEvent.KEYCODE_BUTTON_B -> return super.dispatchKeyEvent(event.withKey(KeyEvent.KEYCODE_BACK))
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1 -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    catalogVm.stepTab(if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1) -1 else 1)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun KeyEvent.withKey(code: Int) =
        KeyEvent(downTime, eventTime, action, code, repeatCount, metaState, deviceId, scanCode, flags, source)

    companion object {
        const val EXTRA_ENTRY = "entry"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(vm: MainViewModel, catalogVm: CatalogViewModel) {
    val tab = catalogVm.tab.intValue
    val screens = rememberSaveableStateHolder()
    val gamepad = remember { gamepadConnected() }
    val catalog by catalogVm.ui.collectAsState()
    val selected = catalog.selectedId?.let { catalog.entry(it) }
    val tabs = listOf("New", "Browse", "My Library", "Convert")
    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = { Text("Recompanion") })
                TabRow(selectedTabIndex = tab) {
                    tabs.forEachIndexed { index, title ->
                        Tab(
                            selected = tab == index,
                            // Tapping a tab also leaves any open port page.
                            onClick = { catalogVm.showTab(index) },
                            modifier = Modifier.focusRing(RectangleShape),
                            text = { Text(title, maxLines = 1) },
                        )
                    }
                }
                if (gamepad) {
                    Text(
                        "L1 / R1: switch tabs   A: select   B: back",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when {
            // A port's page opens over whichever tab it was tapped from.
            selected != null -> EntryDetail(catalogVm, catalog, selected, onConvert = { catalogVm.showTab(3) }, modifier = modifier)
            // Each tab keeps its scroll position while a port page or another tab is showing.
            else -> screens.SaveableStateProvider("tab$tab") {
                when (tab) {
                    0 -> HomeScreen(catalogVm, catalog, modifier)
                    1 -> BrowseScreen(catalogVm, catalog, modifier)
                    2 -> LibraryScreen(catalogVm, catalog, modifier)
                    else -> ConvertScreen(vm, modifier)
                }
            }
        }
    }
    CatalogMessages(catalogVm, catalog)
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

internal fun fmt(context: Context, bytes: Long): String = Formatter.formatFileSize(context, bytes)

@Composable
private fun ConvertScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val ui by vm.ui.collectAsState()
    val job by ExtractionManager.state.collectAsState()
    val context = LocalContext.current
    val running = job is JobState.Running
    var toDelete by remember { mutableStateOf<ExtractedItem?>(null) }
    var confirmRemoveKeys by remember { mutableStateOf(false) }

    val pickNsp = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setNsp(uri)
    }
    val pickKeys = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importKeys(uri)
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setFolder(uri)
    }
    // Extraction starts whether or not notifications are allowed; they only add the progress notification.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.startConfirmed()
    }

    run {
        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- progress / result
            when (val state = job) {
                is JobState.Running -> Section("Extracting ${state.name}") {
                    val fraction = if (state.total > 0) state.done.toFloat() / state.total else 0f
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text("${(fraction * 100).toInt()}%  -  ${fmt(context,state.done)} of ${fmt(context,state.total)}")
                    Text(
                        "You can leave the app; extraction continues in the background.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = vm::cancel) { Text("Cancel") }
                }
                is JobState.Finished -> Section("Finished: ${state.name}") {
                    Text("${state.files} files, ${fmt(context,state.bytes)}")
                    Text("Saved to: ${state.location}", style = MaterialTheme.typography.bodySmall)
                    state.notes.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                    Text(
                        "The original NSP was not changed. Delete it yourself if you want the space back.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = vm::dismissResult) { Text("OK") }
                }
                is JobState.Failed -> Section("Could not extract ${state.name}") {
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                    Text("Partial files in app storage were removed.", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = vm::dismissResult) { Text("OK") }
                }
                is JobState.Cancelled -> Section("Cancelled: ${state.name}") {
                    Text(
                        if (state.leftovers) "Files already written are still in the folder you chose. Delete that folder to get the space back."
                        else "The partial files were removed, so no space is being used."
                    )
                    TextButton(onClick = vm::dismissResult) { Text("OK") }
                }
                JobState.Idle -> {}
            }

            // ---- keys
            Section("1. Your keys") {
                val count = ui.keyCount
                Text(if (count != null) "prod.keys imported ($count keys)." else "No keys imported yet.")
                Text(
                    "Recompanion needs the prod.keys file dumped from your own Switch. It is copied into this app's private storage and never leaves your device.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pickKeys.launch(arrayOf("*/*")) }, enabled = !running) {
                        Text(if (count != null) "Replace keys" else "Import prod.keys")
                    }
                    if (count != null) {
                        TextButton(onClick = { confirmRemoveKeys = true }, enabled = !running) { Text("Remove") }
                    }
                }
            }

            // ---- nsp
            Section("2. Game") {
                val name = ui.nspName
                if (name != null) {
                    Text(name, fontWeight = FontWeight.Medium)
                    ui.nspSize?.let { Text("NSP size: ${fmt(context,it)}", style = MaterialTheme.typography.bodySmall) }
                } else {
                    Text("Choose an NSP dump of a game you own.")
                }
                Button(onClick = { pickNsp.launch(arrayOf("*/*")) }, enabled = !running) {
                    Text(if (name != null) "Choose a different NSP" else "Choose NSP")
                }
                CheckRow("ExeFS (the game's program)", ui.exefs, !running, vm::setExefs)
                CheckRow("RomFS (the game's data)", ui.romfs, !running, vm::setRomfs)
            }

            // ---- destination
            Section("3. Save to") {
                RadioRow("App storage (fastest)", !ui.useFolder, !running) { vm.setUseFolder(false) }
                Text(
                    "Free space: ${fmt(context,ui.freeSpace)}. Files here are deleted if you uninstall the app.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 36.dp),
                )
                RadioRow("A folder I choose", ui.useFolder, !running) {
                    if (ui.folderUri == null) pickFolder.launch(null) else vm.setUseFolder(true)
                }
                if (ui.useFolder) {
                    Row(
                        modifier = Modifier.padding(start = 36.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            ui.folderLabel ?: "No folder chosen",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { pickFolder.launch(ui.folderUri) }, enabled = !running) { Text("Change") }
                    }
                }
            }

            Button(
                onClick = vm::analyze,
                enabled = !running && !ui.analyzing && ui.nspUri != null && ui.keyCount != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (ui.analyzing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Checking the NSP and your storage...")
                } else {
                    Text("Extract")
                }
            }

            // ---- library of extracted games
            if (ui.extracted.isNotEmpty()) {
                Section("Extracted games") {
                    Text(
                        "Using ${fmt(context,ui.extracted.sumOf { it.size })} of app storage.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ui.extracted.forEachIndexed { index, item ->
                        if (index > 0) HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.name)
                                Text(fmt(context,item.size), style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { toDelete = item }, enabled = !running) { Text("Delete") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    // ---- prompts

    ui.confirm?.let { info ->
        if (info.enough) {
            AlertDialog(
                onDismissRequest = vm::dismissConfirm,
                title = { Text("Extract ${info.name}?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        InfoRow("Files", "%,d".format(info.fileCount))
                        InfoRow("Space needed", fmt(context,info.needed))
                        InfoRow("Free now", info.free?.let { fmt(context,it) } ?: "Unknown")
                        info.freeAfter?.let { InfoRow("Free afterwards", fmt(context,it)) }
                        InfoRow("Save to", info.destination)
                        if (info.replacing > 0) {
                            Text("An earlier extraction of this game (${fmt(context,info.replacing)}) will be replaced.")
                        }
                        if (info.free == null) {
                            Text("Android can't report free space for this folder. Make sure it has at least ${fmt(context,info.needed)} free.")
                        }
                        if (info.tight) {
                            Text(
                                "Your device will be almost full afterwards. Android and other apps can misbehave when storage is this low.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (info.slowFolder) {
                            Text("This game has many small files. Saving to a chosen folder will be much slower than app storage.")
                        }
                        info.notes.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                        Text(
                            "The NSP itself is kept, so you will have both copies until you delete one. This can take several minutes and uses battery; you can leave the app while it runs.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        val needsAsk = Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        if (needsAsk) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) else vm.startConfirmed()
                    }) { Text("Extract") }
                },
                dismissButton = { TextButton(onClick = vm::dismissConfirm) { Text("Cancel") } },
            )
        } else {
            AlertDialog(
                onDismissRequest = vm::dismissConfirm,
                title = { Text("Not enough storage") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        InfoRow("Space needed", fmt(context,info.needed))
                        InfoRow("Free now", fmt(context,info.free ?: 0))
                        Text("Free up at least ${fmt(context,info.shortBy)} more, then try again. Deleting extracted games you no longer need is the quickest way.")
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        vm.dismissConfirm()
                        runCatching { context.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                    }) { Text("Open storage settings") }
                },
                dismissButton = { TextButton(onClick = vm::dismissConfirm) { Text("Close") } },
            )
        }
    }

    toDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete ${item.name}?") },
            text = { Text("This frees ${fmt(context,item.size)}. The extracted files are removed for good; you can extract the NSP again later.") },
            confirmButton = {
                Button(onClick = { vm.delete(item); toDelete = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Keep") } },
        )
    }

    if (confirmRemoveKeys) {
        AlertDialog(
            onDismissRequest = { confirmRemoveKeys = false },
            title = { Text("Remove your keys?") },
            text = { Text("The copy of prod.keys inside this app is deleted. You will need to import it again before extracting.") },
            confirmButton = {
                Button(onClick = { vm.removeKeys(); confirmRemoveKeys = false }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveKeys = false }) { Text("Keep") } },
        )
    }

    ui.error?.let { message ->
        AlertDialog(
            onDismissRequest = vm::clearError,
            title = { Text("That didn't work") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = vm::clearError) { Text("OK") } },
        )
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row is the tap target, not just the small box.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusRing()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Text(label)
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusRing()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Text(label)
    }
}

@Composable
internal fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(value, fontWeight = FontWeight.Medium)
    }
}
