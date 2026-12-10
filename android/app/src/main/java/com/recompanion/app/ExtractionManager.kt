package com.recompanion.app

import android.net.Uri
import com.recompanion.app.core.ExtractionPlan
import com.recompanion.app.core.NspExtractor
import com.recompanion.app.data.UriSource
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

sealed interface Destination {
    val label: String

    /** The app's own folder: fast, needs no permission. */
    data class AppStorage(val dir: File) : Destination {
        override val label: String get() = "App storage"
    }

    /** A folder the user picked with the system picker. */
    data class Folder(val treeUri: Uri, override val label: String) : Destination
}

sealed interface JobState {
    data object Idle : JobState
    data class Running(val name: String, val done: Long, val total: Long) : JobState
    data class Finished(
        val name: String,
        val bytes: Long,
        val files: Int,
        val location: String,
        val notes: List<String>,
    ) : JobState
    data class Failed(val name: String, val message: String) : JobState
    data class Cancelled(val name: String, val leftovers: Boolean) : JobState
}

/** An extraction that has been analysed and confirmed, ready for the service to run. */
class PreparedJob(
    val name: String,
    val source: UriSource,
    val extractor: NspExtractor,
    val plan: ExtractionPlan,
    val destination: Destination,
)

/** Shared between the screen and the background service. One extraction at a time. */
object ExtractionManager {
    val state = MutableStateFlow<JobState>(JobState.Idle)

    @Volatile
    var pending: PreparedJob? = null

    @Volatile
    var cancelRequested: Boolean = false
}
