package com.imagevault.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

object Status {
    const val PENDING = "PENDING"
    const val COMPRESSED = "COMPRESSED"
    const val UPLOADED = "UPLOADED"
    const val DUPLICATE = "DUPLICATE"
    const val SKIPPED = "SKIPPED"
    const val FAILED = "FAILED"
}

@Entity(
    tableName = "images",
    indices = [
        Index(value = ["mediaId"], unique = true),
        Index(value = ["sha256"]),
        Index(value = ["status"]),
    ],
)
data class ImageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val mediaId: Long,
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val size: Long,
    val dateTaken: Long,
    val sha256: String? = null,
    val status: String,
    val remoteKey: String? = null,
    val ext: String? = null,
    val compressedSize: Long = 0,
    val attempts: Int = 0,
    val lastError: String? = null,
    val uploadedAt: Long = 0,
)

data class Stats(
    val total: Int,
    val uploaded: Int,
    val compressed: Int,
    val pending: Int,
    val failed: Int,
    val skipped: Int,
    val originalBytes: Long,
    val compressedBytes: Long,
    val lastUpload: Long,
) {
    companion object {
        val EMPTY = Stats(0, 0, 0, 0, 0, 0, 0L, 0L, 0L)
    }
}

@Dao
interface ImageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(items: List<ImageEntity>)

    @Update
    suspend fun update(item: ImageEntity)

    @Query("SELECT * FROM images WHERE id = :id")
    suspend fun byId(id: Long): ImageEntity?

    @Query(
        "SELECT * FROM images WHERE status IN ('PENDING','COMPRESSED') AND id > :afterId " +
            "ORDER BY id ASC LIMIT :limit"
    )
    suspend fun nextBatch(afterId: Long, limit: Int): List<ImageEntity>

    @Query("SELECT * FROM images WHERE sha256 = :sha AND status = 'UPLOADED' AND id != :selfId LIMIT 1")
    suspend fun findUploadedBySha(sha: String, selfId: Long): ImageEntity?

    @Query("SELECT COUNT(*) FROM images WHERE status IN ('PENDING','COMPRESSED')")
    suspend fun countPending(): Int

    @Query("UPDATE images SET status = 'PENDING', attempts = 0, lastError = NULL WHERE status = 'FAILED'")
    suspend fun resetFailed()

    @Query("UPDATE images SET status = 'PENDING', attempts = 0, lastError = NULL WHERE status = 'SKIPPED' AND lastError != 'file unavailable'")
    suspend fun resetPolicySkipped()

    @Query(
        "SELECT COUNT(*) AS total, " +
            "COALESCE(SUM(CASE WHEN status IN ('UPLOADED','DUPLICATE') THEN 1 ELSE 0 END), 0) AS uploaded, " +
            "COALESCE(SUM(CASE WHEN compressedSize > 0 THEN 1 ELSE 0 END), 0) AS compressed, " +
            "COALESCE(SUM(CASE WHEN status IN ('PENDING','COMPRESSED') THEN 1 ELSE 0 END), 0) AS pending, " +
            "COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed, " +
            "COALESCE(SUM(CASE WHEN status = 'SKIPPED' THEN 1 ELSE 0 END), 0) AS skipped, " +
            "COALESCE(SUM(CASE WHEN compressedSize > 0 THEN size ELSE 0 END), 0) AS originalBytes, " +
            "COALESCE(SUM(compressedSize), 0) AS compressedBytes, " +
            "COALESCE(MAX(uploadedAt), 0) AS lastUpload " +
            "FROM images"
    )
    fun stats(): Flow<Stats>
}

@Database(entities = [ImageEntity::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun imageDao(): ImageDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "imagevault.db",
                ).build().also { instance = it }
            }
    }
}
