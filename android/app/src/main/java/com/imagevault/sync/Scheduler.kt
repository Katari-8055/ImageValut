package com.imagevault.sync

import android.content.Context
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.imagevault.data.Prefs
import java.util.concurrent.TimeUnit

object Scheduler {
    const val TAG = "imagevault"
    private const val UNIQUE_SYNC = "imagevault-sync"
    private const val UNIQUE_OBSERVER = "imagevault-observer"
    private const val UNIQUE_PERIODIC = "imagevault-periodic"

    private fun networkConstraints(prefs: Prefs): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(if (prefs.unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

    private fun isActive(prefs: Prefs) = prefs.consented && !prefs.paused

    /** Enqueues an immediate sync, the periodic safety net and the MediaStore observer. Idempotent. */
    fun start(context: Context) {
        val prefs = Prefs(context)
        if (!isActive(prefs)) return
        enqueueSync(context, ExistingWorkPolicy.KEEP)
        val periodic = PeriodicWorkRequestBuilder<SyncWorker>(12, TimeUnit.HOURS)
            .setConstraints(networkConstraints(prefs))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        enqueueObserver(context, ExistingWorkPolicy.KEEP)
    }

    fun enqueueSync(context: Context, policy: ExistingWorkPolicy) {
        val prefs = Prefs(context)
        if (!isActive(prefs)) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(networkConstraints(prefs))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_SYNC, policy, request)
    }

    /**
     * Fires once when MediaStore reports new/changed images, then the worker re-arms it.
     * Called from inside the running observer with APPEND_OR_REPLACE so the next one queues up behind it.
     */
    fun enqueueObserver(context: Context, policy: ExistingWorkPolicy) {
        val prefs = Prefs(context)
        if (!isActive(prefs)) return
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(30, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
            .build()
        val request = OneTimeWorkRequestBuilder<ObserverWorker>()
            .setConstraints(constraints)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_OBSERVER, policy, request)
    }

    /** Cancels all work, keeping state (used by Pause and Revoke). */
    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
    }

    /** True while any of our workers is executing. Blocking; call from a background thread. */
    fun isRunning(context: Context): Boolean =
        WorkManager.getInstance(context).getWorkInfosByTag(TAG).get().any { it.state == WorkInfo.State.RUNNING }
}
