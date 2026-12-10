package com.recompanion.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.recompanion.app.catalog.CatalogRepository
import com.recompanion.app.catalog.Installer
import com.recompanion.app.catalog.UpdateCheck
import java.util.concurrent.TimeUnit

/**
 * Background check: fetches the catalog and posts a notification for each installed port
 * that has a newer release. It never downloads or installs anything by itself.
 */
class UpdateWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        val catalog = try {
            CatalogRepository(context).refresh()
        } catch (e: Exception) {
            return if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
        val installer = Installer(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val installed = catalog.entries.mapNotNull { e -> installer.installed(e)?.knownTag?.let { e.id to it } }.toMap()
        val notified = catalog.entries.mapNotNull { e -> prefs.getString(PREF_NOTIFIED + e.id, null)?.let { e.id to it } }.toMap()
        val updates = UpdateCheck.findUpdates(catalog.entries, installed, notified)
        if (updates.isEmpty() || !canNotify(context)) return Result.success()

        createChannel(context)
        val manager = NotificationManagerCompat.from(context)
        val edit = prefs.edit()
        for (update in updates) {
            val open = PendingIntent.getActivity(
                context, update.entryId.hashCode(),
                Intent(context, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_ENTRY, update.entryId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Update for ${update.name}")
                .setContentText("${update.latestTag} is out. You have ${update.installedTag}.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try {
                manager.notify(NOTIFICATION_BASE + (update.entryId.hashCode() and 0xffff), notification)
                edit.putString(PREF_NOTIFIED + update.entryId, update.latestTag)
            } catch (e: SecurityException) {
                // Permission was taken away between the check and now: try again next time.
            }
        }
        edit.apply()
        return Result.success()
    }

    companion object {
        private const val PREFS = "catalog"
        private const val PREF_ENABLED = "notify_updates"
        private const val PREF_NOTIFIED = "notified_"
        private const val CHANNEL = "updates"
        private const val PERIODIC = "update-check"
        private const val ONCE = "update-check-now"
        private const val NOTIFICATION_BASE = 0x10000
        private const val HOURS_BETWEEN_CHECKS = 12L

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, false)

        fun canNotify(context: Context): Boolean =
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (android.os.Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

        /** Turns the twice-daily check on or off and remembers the choice. */
        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
            val work = WorkManager.getInstance(context)
            if (enabled) {
                createChannel(context)
                val request = PeriodicWorkRequestBuilder<UpdateWorker>(HOURS_BETWEEN_CHECKS, TimeUnit.HOURS)
                    .setConstraints(online())
                    .build()
                work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
            } else {
                work.cancelUniqueWork(PERIODIC)
                work.cancelUniqueWork(ONCE)
            }
        }

        /** Runs one check right away (as soon as the device is online). */
        fun checkNow(context: Context) {
            createChannel(context)
            val request = OneTimeWorkRequestBuilder<UpdateWorker>().setConstraints(online()).build()
            WorkManager.getInstance(context).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, request)
        }

        private fun online() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        private fun createChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Port updates", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }
    }
}
