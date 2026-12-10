package com.recompanion.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.recompanion.app.core.ExtractionCancelled
import com.recompanion.app.core.FileSink
import com.recompanion.app.core.NspException
import com.recompanion.app.data.SafSink
import kotlin.concurrent.thread

/** Runs one extraction in the foreground so it keeps going when the app is closed or the screen is off. */
class ExtractionService : Service() {

    companion object {
        const val ACTION_CANCEL = "com.recompanion.app.CANCEL"
        private const val CHANNEL = "extraction"
        private const val NOTIF_PROGRESS = 1
        private const val NOTIF_RESULT = 2
    }

    @Volatile
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ExtractionManager.cancelRequested = true
            if (worker == null) stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        val job = ExtractionManager.pending
        ExtractionManager.pending = null
        // Must happen promptly after startForegroundService, even if there is nothing to do.
        ServiceCompat.startForeground(
            this,
            NOTIF_PROGRESS,
            progressNotification(job?.name ?: "", 0, 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        when {
            job == null -> if (worker == null) stopSelf()
            worker != null -> job.source.close()   // one at a time; the screen prevents this
            else -> worker = thread(name = "nsp-extract") { runJob(job) }
        }
        return START_NOT_STICKY
    }

    private fun runJob(job: PreparedJob) {
        val wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "recompanion:extract")
        wakeLock.acquire(6 * 60 * 60 * 1000L)
        ExtractionManager.cancelRequested = false
        val total = job.plan.totalBytes
        ExtractionManager.state.value = JobState.Running(job.name, 0, total)
        val dest = job.destination
        var result: JobState
        try {
            val sink = when (dest) {
                is Destination.AppStorage -> {
                    dest.dir.deleteRecursively()   // replace an earlier extraction of the same game
                    dest.dir.mkdirs()
                    FileSink(dest.dir)
                }
                is Destination.Folder -> SafSink(contentResolver, dest.treeUri, job.name)
            }
            var lastState = 0L
            var lastNotif = 0L
            job.extractor.extract(
                job.plan,
                sink,
                onProgress = { done, _ ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastState >= 100) {
                        lastState = now
                        ExtractionManager.state.value = JobState.Running(job.name, done, total)
                    }
                    if (now - lastNotif >= 1000) {
                        lastNotif = now
                        notify(NOTIF_PROGRESS, progressNotification(job.name, done, total))
                    }
                },
                isCancelled = { ExtractionManager.cancelRequested },
            )
            val location = when (dest) {
                is Destination.AppStorage -> dest.dir.absolutePath
                is Destination.Folder -> "${dest.label}/${job.name}"
            }
            result = JobState.Finished(job.name, total, job.plan.fileCount, location, job.plan.notes)
        } catch (e: ExtractionCancelled) {
            result = JobState.Cancelled(job.name, leftovers = !cleanUp(dest))
        } catch (e: Exception) {
            cleanUp(dest)
            val message = when {
                e is NspException -> e.message ?: "Extraction failed."
                e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true ->
                    "The device ran out of storage space. Free some space and try again."
                else -> "Extraction failed: ${e.message ?: e.javaClass.simpleName}"
            }
            result = JobState.Failed(job.name, message)
        } finally {
            job.source.close()
            if (wakeLock.isHeld) wakeLock.release()
        }

        ExtractionManager.state.value = result
        worker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        resultNotification(result)?.let { notify(NOTIF_RESULT, it) }
        stopSelf()
    }

    /** Removes a partial extraction from app storage. Returns false when files had to be left behind. */
    private fun cleanUp(dest: Destination): Boolean = when (dest) {
        is Destination.AppStorage -> dest.dir.deleteRecursively()
        is Destination.Folder -> false
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Extraction progress", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun progressNotification(name: String, done: Long, total: Long): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ExtractionService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE
        )
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        val text = if (total > 0) {
            "$percent%  -  ${Formatter.formatFileSize(this, done)} of ${Formatter.formatFileSize(this, total)}"
        } else {
            "Starting..."
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (name.isEmpty()) "Extracting" else "Extracting $name")
            .setContentText(text)
            .setProgress(100, percent, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun resultNotification(result: JobState): Notification? {
        val (title, text) = when (result) {
            is JobState.Finished ->
                "Extracted ${result.name}" to "${result.files} files, ${Formatter.formatFileSize(this, result.bytes)}"
            is JobState.Failed -> "Could not extract ${result.name}" to result.message
            else -> return null
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun notify(id: Int, notification: Notification) {
        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) manager.notify(id, notification)
    }
}
