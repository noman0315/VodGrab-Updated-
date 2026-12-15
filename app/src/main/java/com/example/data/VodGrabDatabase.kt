package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {
    @Query("SELECT * FROM download_records ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadRecord>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: DownloadRecord): Long

    @Update
    suspend fun update(record: DownloadRecord)

    @Query("DELETE FROM download_records WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM download_records WHERE statusName IN ('COMPLETED', 'FAILED', 'CANCELLED')")
    suspend fun clearFinished()

    @Query("SELECT COALESCE(SUM(tempReclaimedBytes), 0) FROM download_records")
    fun observeTotalReclaimedBytes(): Flow<Long>

    @Query("SELECT COALESCE(SUM(partsCompleted), 0) FROM download_records")
    fun observeTotalPartsSaved(): Flow<Int>
}

@Dao
interface ConvertedVideoDao {
    @Query("SELECT * FROM converted_videos ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ConvertedVideo>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(video: ConvertedVideo): Long

    @Query("DELETE FROM converted_videos WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM converted_videos")
    suspend fun clearAll()
}

@Database(
    entities = [DownloadRecord::class, ConvertedVideo::class],
    version = 2,
    exportSchema = false
)
abstract class VodGrabDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun convertedVideoDao(): ConvertedVideoDao

    companion object {
        @Volatile
        private var INSTANCE: VodGrabDatabase? = null

        fun getInstance(context: Context): VodGrabDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    VodGrabDatabase::class.java,
                    "vodgrab.db"
                ).fallbackToDestructiveMigration(dropAllTables = true).build().also { INSTANCE = it }
            }
        }
    }
}
