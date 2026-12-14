package com.imagevault.sync

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Log
import com.imagevault.compress.CompressResult
import com.imagevault.compress.CompressionException
import com.imagevault.compress.ImageCompressor
import com.imagevault.compress.MediaGoneException
import com.imagevault.compress.CompressionLogic
import com.imagevault.data.ImageDao
import com.imagevault.data.ImageEntity
import com.imagevault.data.Prefs
import com.imagevault.data.Status
import com.imagevault.net.ApiClient
import com.imagevault.net.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** A local problem with one image (not a network problem); the image is retried a few times, then FAILED. */
class LocalMediaException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Processes pending images one at a time: hash -> dedupe -> compress -> presign -> upload -> complete.
 * Every step is persisted in Room, so a run that is interrupted resumes where it stopped.
 */
class SyncEngine(
    private val context: Context,
    private val dao: ImageDao,
    private val prefs: Prefs,
    private val api: ApiClient,
    private val onProgress: suspend (remaining: Int) -> Unit,
) {
    enum class Outcome { DONE, RETRY }

    private val compressor = ImageCompressor(context)
    private val workDir = File(context.cacheDir, "compressed")

    suspend fun run(): Outcome = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        val token: String = prefs.token ?: api.register().token.also { prefs.token = it }

        var afterId = 0L
        var softFailure = false
        var processed = 0
        while (true) {
            ensureActive()
            val batch = dao.nextBatch(afterId, BATCH)
            if (batch.isEmpty()) break
            for (item in batch) {
                ensureActive()
                afterId = item.id
                if (!hasFreeSpace()) return@withContext Outcome.RETRY
                try {
                    process(item, token)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    when {
                        e.code == 401 -> {
                            prefs.token = null // device record is gone server-side; re-register next run
                            return@withContext Outcome.RETRY
                        }
                        e.code == 429 || e.code >= 500 -> return@withContext Outcome.RETRY
                        else -> {
                            recordFailure(item.id, e.message)
                            softFailure = true
                        }
                    }
                } catch (e: MediaGoneException) {
                    markSkipped(item.id, "file unavailable")
                } catch (e: CompressionException) {
                    recordFailure(item.id, e.message)
                    softFailure = true
                } catch (e: LocalMediaException) {
                    recordFailure(item.id, e.message)
                    softFailure = true
                } catch (e: IOException) {
                    Log.w(TAG, "network error, will retry: ${e.message}")
                    return@withContext Outcome.RETRY
                } catch (e: Exception) {
                    Log.e(TAG, "unexpected error", e)
                    recordFailure(item.id, e.toString())
                    softFailure = true
                }
                processed++
                if (processed % PROGRESS_EVERY == 0) onProgress(dao.countPending())
            }
        }
        if (softFailure) Outcome.RETRY else Outcome.DONE
    }

    private suspend fun process(item: ImageEntity, token: String) {
        currentCoroutineContext().ensureActive()
        var entity = item
        val uri = Uri.parse(entity.uri)

        // 1. SHA-256 of the original (also the dedupe key)
        val sha = entity.sha256 ?: local {
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException("cannot open ${entity.uri}")
            stream.use { Hashing.sha256Hex(it) }
        }
        if (entity.sha256 == null) {
            entity = entity.copy(sha256 = sha)
            dao.update(entity)
        }

        // 2. Dedupe against what is already uploaded
        val existing = dao.findUploadedBySha(sha, entity.id)
        when (val decision = Dedupe.decide(existing?.remoteKey)) {
            is DedupeDecision.Duplicate -> {
                dao.update(
                    entity.copy(
                        status = Status.DUPLICATE,
                        remoteKey = decision.remoteKey,
                        lastError = null,
                        uploadedAt = System.currentTimeMillis(),
                    )
                )
                entity.ext?.let { File(workDir, "${entity.id}.$it").delete() }
                return
            }
            DedupeDecision.Upload -> Unit
        }

        // 3. Compress (skipped if a previous run already produced the file)
        var file = entity.ext?.let { File(workDir, "${entity.id}.$it") }
        if (entity.status != Status.COMPRESSED || file == null || !file.exists()) {
            val metric = prefs.metric
            val result = local {
                compressor.compress(
                    uri = uri,
                    originalSize = entity.size,
                    dateTakenMillis = entity.dateTaken,
                    outDir = workDir,
                    baseName = entity.id.toString(),
                    metric = metric,
                    threshold = prefs.threshold(metric),
                )
            }
            when (result) {
                is CompressResult.Skipped -> {
                    // Nothing is left out: when compression is not possible or not smaller, the original is uploaded.
                    val originalExt = CompressionLogic.originalExt(entity.mimeType)
                    val copy = File(workDir, "${entity.id}.$originalExt")
                    local {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw FileNotFoundException("cannot open ${entity.uri}")
                        input.use { source -> copy.outputStream().use { sink -> source.copyTo(sink, 64 * 1024) } }
                    }
                    entity = entity.copy(
                        status = Status.COMPRESSED,
                        ext = originalExt,
                        compressedSize = 0,
                        lastError = "original kept: ${result.reason}",
                    )
                    dao.update(entity)
                    file = copy
                }
                is CompressResult.Done -> {
                    entity = entity.copy(
                        status = Status.COMPRESSED,
                        ext = result.format.ext,
                        compressedSize = result.bytes,
                        lastError = null,
                    )
                    dao.update(entity)
                    file = File(workDir, "${entity.id}.${result.format.ext}")
                }
            }
        }

        // 4. Presign, upload, confirm
        val ext = entity.ext ?: return
        val upload = file ?: return
        val mime = CompressionLogic.mimeForExt(ext)
        currentCoroutineContext().ensureActive()
        val presign = api.presign(token, sha, ext, upload.length(), mime)
        if (!presign.exists) {
            api.upload(requireNotNull(presign.url), upload, mime)
        }
        api.complete(token, presign.key)

        dao.update(
            entity.copy(
                status = Status.UPLOADED,
                remoteKey = presign.key,
                uploadedAt = System.currentTimeMillis(),
                attempts = 0,
                lastError = null,
            )
        )
        upload.delete()
    }

    /** Converts local I/O problems into [LocalMediaException]; network errors are never raised in here. */
    private inline fun <T> local(block: () -> T): T = try {
        block()
    } catch (e: MediaGoneException) {
        throw e
    } catch (e: CompressionException) {
        throw e
    } catch (e: FileNotFoundException) {
        throw MediaGoneException(e.message ?: "file not found")
    } catch (e: SecurityException) {
        throw MediaGoneException(e.message ?: "no access")
    } catch (e: IOException) {
        throw LocalMediaException(e.message ?: "I/O error", e)
    }

    private suspend fun recordFailure(id: Long, message: String?) {
        val current = dao.byId(id) ?: return
        val attempts = current.attempts + 1
        dao.update(
            current.copy(
                attempts = attempts,
                lastError = message?.take(200),
                status = if (attempts >= MAX_ATTEMPTS) Status.FAILED else current.status,
            )
        )
    }

    private suspend fun markSkipped(id: Long, reason: String) {
        val current = dao.byId(id) ?: return
        dao.update(current.copy(status = Status.SKIPPED, lastError = reason))
    }

    private fun hasFreeSpace(): Boolean =
        try {
            StatFs(context.cacheDir.path).availableBytes >= MIN_FREE_BYTES
        } catch (e: Exception) {
            true
        }

    private companion object {
        const val TAG = "SyncEngine"
        const val BATCH = 25
        const val MAX_ATTEMPTS = 5
        const val PROGRESS_EVERY = 10
        const val MIN_FREE_BYTES = 100L * 1024 * 1024
    }
}
