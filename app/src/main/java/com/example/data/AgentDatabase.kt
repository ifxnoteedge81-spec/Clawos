package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "memory_entries")
data class MemoryEntryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val category: String,
    val keyLabel: String,
    val valueText: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "transcript_turns")
data class TranscriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val role: String,
    val content: String,
    val providerUsed: String,
    val tokensEstimated: Int,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "activity_logs")
data class ActivityLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val organ: String,
    val action: String,
    val detail: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "routines")
data class RoutineEntity(
    @PrimaryKey val id: String,
    val name: String,
    val targetPackage: String,
    val stepsJson: String,
    val successCount: Int = 0,
    val lastUsedAt: Long = System.currentTimeMillis()
)

@Dao
interface MemoryEntryDao {
    @Query("SELECT * FROM memory_entries ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<MemoryEntryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: MemoryEntryEntity)

    @Query("DELETE FROM memory_entries WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface TranscriptDao {
    @Query("SELECT * FROM transcript_turns ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecent(limit: Int = 60): Flow<List<TranscriptEntity>>

    @Query("SELECT COUNT(*) FROM transcript_turns")
    suspend fun count(): Int

    @Insert
    suspend fun insert(turn: TranscriptEntity)

    @Query("DELETE FROM transcript_turns WHERE id IN (SELECT id FROM transcript_turns ORDER BY timestamp ASC LIMIT :deleteCount)")
    suspend fun pruneOldest(deleteCount: Int)

    @Query("DELETE FROM transcript_turns")
    suspend fun clearAll()
}

@Dao
interface ActivityLogDao {
    @Query("SELECT * FROM activity_logs ORDER BY timestamp DESC LIMIT 100")
    fun observeRecent(): Flow<List<ActivityLogEntity>>

    @Insert
    suspend fun insert(log: ActivityLogEntity)

    @Query("DELETE FROM activity_logs")
    suspend fun clearAll()
}

@Dao
interface RoutineDao {
    @Query("SELECT * FROM routines ORDER BY lastUsedAt DESC")
    fun observeAll(): Flow<List<RoutineEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(routine: RoutineEntity)

    @Query("DELETE FROM routines WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(
    entities = [
        MemoryEntryEntity::class,
        TranscriptEntity::class,
        ActivityLogEntity::class,
        RoutineEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun memoryEntryDao(): MemoryEntryDao
    abstract fun transcriptDao(): TranscriptDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun routineDao(): RoutineDao

    companion object {
        @Volatile
        private var INSTANCE: AgentDatabase? = null

        fun getInstance(context: Context): AgentDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AgentDatabase::class.java,
                    "clawos_agent.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
