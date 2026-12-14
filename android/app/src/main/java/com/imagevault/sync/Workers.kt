package com.imagevault.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.imagevault.BuildConfig
import com.imagevault.data.AppDatabase
import com.imagevault.data.Prefs
import com.imagevault.media.MediaScanner
import com.imagevault.media.Permissions
import com.imagevault.net.ApiClient
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** Scan MediaStore, then compress + upload everything pending, as a (silent) foreground service. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        Notifications.foregroundInfo(applicationContext, "Preparing backup…")

    override suspend fun doWork(): Result {
        val context = applicationContext
        val prefs = Prefs(context)
        if (!prefs.consented || prefs.paused) return Result.success()
        // Permission revoked (or never granted): nothing to do until the user re-grants it in the UI.
        if (!Permissions.hasMediaAccess(context)) return Result.success()

        try {
            setForeground(Notifications.foregroundInfo(context, "Scanning photos…"))
        } catch (e: Exception) {
            // Android 12+ may refuse to start a foreground service from the background; keep working anyway.
            Log.w(TAG, "foreground not available: ${e.message}")
        }

        val dao = AppDatabase.get(context).imageDao()
        return try {
            if (!prefs.skippedReset) {
                dao.resetPolicySkipped()
                prefs.skippedReset = true
            }
            MediaScanner.scan(context, dao)
            val engine = SyncEngine(context, dao, prefs, ApiClient(BuildConfig.WORKER_URL)) { remaining ->
                try {
                    setForeground(Notifications.foregroundInfo(context, "Backing up photos – $remaining left"))
                } catch (e: Exception) {
                    // ignore: notification update is best effort
                }
            }
            when (engine.run()) {
                SyncEngine.Outcome.DONE -> Result.success()
                SyncEngine.Outcome.RETRY -> Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "network error: ${e.message}")
            Result.retry()
        } catch (e: Exception) {
            Log.e(TAG, "sync failed", e)
            Result.retry()
        }
    }

    private companion object {
        const val TAG = "SyncWorker"
    }
}

/** Runs when MediaStore changes: queues a sync and re-arms itself. */
class ObserverWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        Scheduler.enqueueSync(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        Scheduler.enqueueObserver(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}
