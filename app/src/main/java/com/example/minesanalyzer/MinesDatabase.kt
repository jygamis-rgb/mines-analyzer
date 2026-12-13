package com.example.minesanalyzer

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

@Entity(tableName = "round_records")
data class RoundRecord(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val gridStatesCsv: String,
    val mineCount: Int,
    val safeRevealedCount: Int,
    val endedWithMine: Boolean,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toStateArray(): IntArray {
        val parts = gridStatesCsv.split(",")
        return IntArray(25) { index ->
            parts.getOrNull(index)?.toIntOrNull() ?: 0
        }
    }

    companion object {
        fun fromStateArray(
            states: IntArray,
            mineCount: Int,
            safeRevealedCount: Int,
            endedWithMine: Boolean
        ): RoundRecord {
            require(states.size == 25) { "Grid must contain exactly 25 cells." }
            return RoundRecord(
                gridStatesCsv = states.joinToString(","),
                mineCount = mineCount,
                safeRevealedCount = safeRevealedCount,
                endedWithMine = endedWithMine
            )
        }
    }
}

@Dao
interface RoundDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRound(record: RoundRecord): Long

    @Query("SELECT * FROM round_records ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentRounds(limit: Int = 500): Flow<List<RoundRecord>>

    @Query("SELECT * FROM round_records ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentRounds(limit: Int = 500): List<RoundRecord>

    @Query("DELETE FROM round_records")
    suspend fun deleteAllRounds()
}

@Database(entities = [RoundRecord::class], version = 1, exportSchema = false)
abstract class MinesDatabase : RoomDatabase() {
    abstract fun roundDao(): RoundDao

    companion object {
        @Volatile
        private var INSTANCE: MinesDatabase? = null

        fun getInstance(context: Context): MinesDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MinesDatabase::class.java,
                    "mines_tracker.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
