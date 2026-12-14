package com.imagevault.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.imagevault.compress.CompressionLogic
import com.imagevault.data.ImageDao
import com.imagevault.data.ImageEntity
import com.imagevault.data.Status
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object MediaScanner {
    private const val BATCH = 500

    /**
     * Walks MediaStore once and inserts unseen images into Room (existing rows are untouched).
     * Streams the cursor and inserts in batches so 10,000+ images never sit in memory at once.
     * Returns the number of rows read.
     */
    suspend fun scan(context: Context, dao: ImageDao): Int {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val pathColumn =
            if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH
            else @Suppress("DEPRECATION") MediaStore.Images.Media.DATA
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            pathColumn,
        )

        var read = 0
        val batch = ArrayList<ImageEntity>(BATCH)
        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.Images.Media._ID} ASC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val pathCol = cursor.getColumnIndexOrThrow(pathColumn)

            while (cursor.moveToNext()) {
                val mediaId = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "image_$mediaId"
                val size = cursor.getLong(sizeCol)
                val mime = cursor.getString(mimeCol) ?: ""
                val taken = cursor.getLong(takenCol).takeIf { it > 0 } ?: (cursor.getLong(addedCol) * 1000L)
                val path = cursor.getString(pathCol)

                val skip = CompressionLogic.skipReason(name, path, mime, size)
                batch.add(
                    ImageEntity(
                        mediaId = mediaId,
                        uri = ContentUris.withAppendedId(collection, mediaId).toString(),
                        displayName = name,
                        mimeType = mime,
                        size = size,
                        dateTaken = taken,
                        status = if (skip != null) Status.SKIPPED else Status.PENDING,
                        lastError = skip,
                    )
                )
                read++
                if (batch.size >= BATCH) {
                    currentCoroutineContext().ensureActive()
                    dao.insertAll(batch)
                    batch.clear()
                }
            }
        }
        if (batch.isNotEmpty()) dao.insertAll(batch)
        return read
    }
}
