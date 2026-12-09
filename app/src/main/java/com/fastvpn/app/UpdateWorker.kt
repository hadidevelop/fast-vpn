package com.fastvpn.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fastvpn.app.ui.Format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

// The update download, apart from the screen: a WorkManager worker that
// runs as a foreground service (type dataSync) with a progress
// notification, so it goes on when the app leaves the screen, the screen
// turns off, or the process is frozen or ended (it starts again and
// resumes from the bytes on disk with HTTP Range). It waits for a network,
// and a network failure is retried with growing pauses. When it is done,
// the update installs (a tap asked for it) or is offered by notification
// (auto-update).
class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(applicationContext, inputData.getString(KEY_VERSION).orEmpty(), 0, -1)

    override suspend fun doWork(): Result {
        val app = applicationContext
        Updater.init(app)
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val version = inputData.getString(KEY_VERSION).orEmpty()
        // A foreground service keeps the process and its network through
        // Doze and battery savers (Samsung included). Android 12+ may refuse
        // to start one while the app is in the background (an automatic
        // download; an expedited job on 12+ is not a foreground service
        // either): the work then runs as a plain job within its time, a stop
        // resumes later where it was, and the progress is shown in a plain
        // notification of the same id instead, so it is never missing.
        // Android 13+ shows neither without POST_NOTIFICATIONS (asked for by
        // the app on the first connect and on the update button).
        val foreground = try {
            setForeground(foregroundInfo(app, version, 0, -1))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not allowed now; carry on without it.
            false
        }
        if (!foreground) postProgress(app, version, 0, -1)
        return coroutineScope {
            val progress = launch {
                var lastAt = 0L
                var lastPct = -1
                var asForeground = foreground
                Updater.state.collect { st ->
                    if (st !is UpdateState.Downloading) return@collect
                    val pct = if (st.total > 0) (st.done * 100 / st.total).toInt() else -1
                    val now = SystemClock.elapsedRealtime()
                    if (pct == lastPct || now - lastAt < PROGRESS_EVERY_MS) return@collect
                    lastPct = pct
                    lastAt = now
                    if (asForeground) {
                        // Refused later (rare): the plain notification from here on.
                        asForeground = runCatching { setForeground(foregroundInfo(app, st.release.version, st.done, st.total)) }.isSuccess
                    }
                    if (!asForeground) postProgress(app, st.release.version, st.done, st.total)
                }
            }
            val outcome = try {
                Updater.runDownloadWork(app, manual, runAttemptCount)
            } finally {
                progress.cancel()
                // The foreground one goes with the service; a plain one is
                // taken away here (the result is told by Updater).
                if (!foreground) cancelProgress(app)
            }
            when (outcome) {
                Updater.WorkOutcome.DONE -> Result.success()
                Updater.WorkOutcome.RETRY -> Result.retry()
                Updater.WorkOutcome.FAILED -> Result.failure()
            }
        }
    }

    companion object {
        private const val WORK_NAME = "update-download"
        private const val KEY_MANUAL = "manual"
        private const val KEY_VERSION = "version"
        private const val PROGRESS_CHANNEL = "fastvpn_update_progress"
        private const val PROGRESS_ID = 7304
        private const val PROGRESS_EVERY_MS = 1_000L

        // Starts the download, or lets the one there go on.
        fun enqueue(context: Context, version: String, manual: Boolean) {
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<UpdateWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putBoolean(KEY_MANUAL, manual).putString(KEY_VERSION, version).build())
                .addTag(WORK_NAME)
                .build()
            // One download at a time, on one file: a download that is there
            // goes on (a tap asked for it to install, see Updater.install).
            WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        private fun canNotify(context: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        // The progress as a plain notification, when Android would not let
        // the work run as a foreground service.
        private fun postProgress(context: Context, version: String, done: Long, total: Long) {
            if (!canNotify(context)) return
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.notify(PROGRESS_ID, progressNotification(Lang.wrap(context), version, done, total))
            }
        }

        private fun cancelProgress(context: Context) {
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(PROGRESS_ID) }
        }

        private fun foregroundInfo(context: Context, version: String, done: Long, total: Long): ForegroundInfo {
            val n = progressNotification(Lang.wrap(context), version, done, total)
            return if (Build.VERSION.SDK_INT >= 29) {
                ForegroundInfo(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                ForegroundInfo(PROGRESS_ID, n)
            }
        }

        private fun progressNotification(context: Context, version: String, done: Long, total: Long): Notification {
            val b = if (Build.VERSION.SDK_INT >= 26) {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(PROGRESS_CHANNEL) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            PROGRESS_CHANNEL, context.getString(R.string.update_progress_channel), NotificationManager.IMPORTANCE_LOW,
                        ).apply { setShowBadge(false) },
                    )
                }
                Notification.Builder(context, PROGRESS_CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val open = PendingIntent.getActivity(
                context, PROGRESS_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val known = total > 0
            val text = if (known) context.getString(R.string.update_notif_progress, Format.bytes(done), Format.bytes(total)) else ""
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(context.getString(R.string.update_notif_downloading, version))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(open)
                .setProgress(if (known) 1000 else 0, if (known) (done * 1000 / total).toInt() else 0, !known)
            if (text.isNotEmpty()) b.setContentText(text)
            // Android 12+ holds a foreground service's notification back for
            // up to ten seconds; a download is worth showing at once.
            if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            return b.build()
        }
    }
}
