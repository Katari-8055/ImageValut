package com.imagevault.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.imagevault.BuildConfig
import com.imagevault.compress.QualityMetric
import com.imagevault.data.AppDatabase
import com.imagevault.data.Prefs
import com.imagevault.data.Stats
import com.imagevault.media.Permissions
import com.imagevault.net.ApiClient
import com.imagevault.sync.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class UiState(
    val consented: Boolean,
    val paused: Boolean,
    val hasAccess: Boolean,
    val partialAccess: Boolean,
    val unmeteredOnly: Boolean,
    val metric: QualityMetric,
    val threshold: Float,
    val busy: Boolean = false,
    val message: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)
    private val db = AppDatabase.get(app)
    private val dao = db.imageDao()
    private val workManager = WorkManager.getInstance(app)

    val stats: StateFlow<Stats> = dao.stats()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Stats.EMPTY)

    val working: StateFlow<Boolean> = workManager.getWorkInfosByTagFlow(Scheduler.TAG)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _ui = MutableStateFlow(read(null))
    val ui: StateFlow<UiState> = _ui

    private fun read(previous: UiState?): UiState {
        val context = getApplication<Application>()
        val metric = prefs.metric
        return UiState(
            consented = prefs.consented,
            paused = prefs.paused,
            hasAccess = Permissions.hasMediaAccess(context),
            partialAccess = Permissions.hasPartialAccess(context),
            unmeteredOnly = prefs.unmeteredOnly,
            metric = metric,
            threshold = prefs.threshold(metric).toFloat(),
            busy = previous?.busy ?: false,
            message = previous?.message,
        )
    }

    /** Re-reads prefs and permissions (call from onResume); re-arms the work when access came back. */
    fun refresh() {
        val context = getApplication<Application>()
        if (prefs.consented && !prefs.paused && Permissions.hasMediaAccess(context)) {
            Scheduler.start(context)
        }
        _ui.update { read(it) }
    }

    fun agreeAndStart() {
        prefs.consented = true
        prefs.paused = false
        Scheduler.start(getApplication())
        _ui.update { read(it) }
    }

    fun pause() {
        prefs.paused = true
        Scheduler.cancelAll(getApplication())
        _ui.update { read(it) }
    }

    fun resume() {
        prefs.paused = false
        viewModelScope.launch(Dispatchers.IO) {
            dao.resetFailed()
            Scheduler.start(getApplication())
            _ui.update { read(it) }
        }
    }

    fun setUnmeteredOnly(value: Boolean) {
        prefs.unmeteredOnly = value
        // Constraints are baked into queued work, so re-create it with the new network requirement.
        if (prefs.consented && !prefs.paused) {
            val context = getApplication<Application>()
            Scheduler.cancelAll(context)
            Scheduler.start(context)
        }
        _ui.update { read(it) }
    }

    fun setMetric(metric: QualityMetric) {
        prefs.metric = metric
        _ui.update { read(it) }
    }

    fun setThreshold(value: Float) {
        prefs.setThreshold(prefs.metric, value.toDouble())
        _ui.update { read(it) }
    }

    fun dismissMessage() {
        _ui.update { it.copy(message = null) }
    }

    /**
     * Stops all work, optionally deletes the remote copies, then wipes the token and local database.
     * If remote deletion is requested but fails, nothing local is wiped so the user can try again.
     */
    fun revoke(deleteRemote: Boolean) {
        val context = getApplication<Application>()
        _ui.update { it.copy(busy = true, message = null) }
        viewModelScope.launch(Dispatchers.IO) {
            prefs.paused = true
            Scheduler.cancelAll(context)
            waitUntilIdle(context)

            if (deleteRemote) {
                val token = prefs.token
                if (token != null) {
                    try {
                        ApiClient(BuildConfig.WORKER_URL).deleteAllRemote(token)
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            _ui.update {
                                read(it).copy(
                                    busy = false,
                                    message = "Could not delete cloud copies (${e.message}). " +
                                        "Nothing was removed locally; check your connection and try again.",
                                )
                            }
                        }
                        return@launch
                    }
                }
            }

            db.clearAllTables()
            File(context.cacheDir, "compressed").deleteRecursively()
            prefs.wipe()
            withContext(Dispatchers.Main) {
                _ui.update { read(null) }
            }
        }
    }

    private suspend fun waitUntilIdle(context: Application) {
        repeat(40) {
            if (!Scheduler.isRunning(context)) return
            delay(250)
        }
    }
}
