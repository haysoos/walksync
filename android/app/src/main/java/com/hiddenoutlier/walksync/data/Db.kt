package com.hiddenoutlier.walksync.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import com.hiddenoutlier.walksync.core.Counters
import com.hiddenoutlier.walksync.core.Walk
import kotlinx.coroutines.flow.Flow

/** Where a walk stands with Health Connect. */
enum class SaveStatus { RECORDING, PENDING, SAVED, FAILED, NO_STEPS }

@Entity(tableName = "walks")
data class WalkEntity(
    @PrimaryKey val id: String,
    val startMs: Long,
    val lastMoveMs: Long,
    val startOffsetS: Int,
    val endOffsetS: Int,
    val baseSteps: Int,
    val baseDistanceM: Int,
    val baseElapsedS: Int,
    val lastSteps: Int,
    val lastDistanceM: Int,
    val lastElapsedS: Int,
    val status: SaveStatus,
    val error: String? = null,
    val updatedMs: Long = System.currentTimeMillis(),
) {
    val steps get() = lastSteps - baseSteps
    val distanceM get() = lastDistanceM - baseDistanceM
    val treadmillSeconds get() = lastElapsedS - baseElapsedS
    val endMs get() = maxOf(lastMoveMs, startMs + 1000)

    fun toWalk() = Walk(id, startMs, lastMoveMs, Counters(baseSteps, baseDistanceM, baseElapsedS),
        Counters(lastSteps, lastDistanceM, lastElapsedS))

    companion object {
        fun from(w: Walk, status: SaveStatus, startOffsetS: Int, endOffsetS: Int) = WalkEntity(
            w.id, w.startMs, w.lastMoveMs, startOffsetS, endOffsetS,
            w.base.steps, w.base.distanceM, w.base.elapsedS, w.last.steps, w.last.distanceM, w.last.elapsedS, status,
        )
    }
}

@Dao
interface WalkDao {
    @Upsert suspend fun upsert(w: WalkEntity)
    @Query("SELECT * FROM walks ORDER BY startMs DESC") fun observeAll(): Flow<List<WalkEntity>>
    @Query("SELECT * FROM walks ORDER BY startMs DESC") suspend fun all(): List<WalkEntity>
    @Query("SELECT * FROM walks WHERE id = :id") suspend fun get(id: String): WalkEntity?
    @Query("SELECT * FROM walks WHERE status = 'RECORDING' ORDER BY startMs DESC LIMIT 1") suspend fun recording(): WalkEntity?
    @Query("SELECT * FROM walks WHERE status IN ('PENDING', 'FAILED')") suspend fun unsaved(): List<WalkEntity>
    @Query("UPDATE walks SET status = :status, error = :error, updatedMs = :now WHERE id = :id")
    suspend fun setStatus(id: String, status: SaveStatus, error: String?, now: Long = System.currentTimeMillis())
    @Query("DELETE FROM walks") suspend fun deleteAll()
}

@Database(entities = [WalkEntity::class], version = 1, exportSchema = true)
abstract class AppDb : RoomDatabase() {
    abstract fun walks(): WalkDao

    companion object {
        @Volatile private var instance: AppDb? = null
        fun get(ctx: Context): AppDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "walks.db").build().also { instance = it }
        }
    }
}
