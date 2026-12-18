package tv.own.owntv.core.files

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Query
import androidx.room.Upsert
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.entity.ProfileEntity

@Entity(
    tableName = "local_file_progress",
    primaryKeys = ["profileId", "path"],
    foreignKeys = [ForeignKey(entity = ProfileEntity::class, parentColumns = ["id"], childColumns = ["profileId"], onDelete = ForeignKey.CASCADE)],
)
data class LocalFileProgress(
    val profileId: Long,
    val path: String,
    val sizeBytes: Long,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
)

@Dao
interface LocalFileProgressDao {
    @Query("SELECT * FROM local_file_progress WHERE profileId = :profileId AND updatedAt > :cutoff")
    fun observe(profileId: Long, cutoff: Long): Flow<List<LocalFileProgress>>

    @Upsert
    suspend fun upsert(progress: LocalFileProgress)

    @Query("DELETE FROM local_file_progress WHERE profileId = :profileId AND path = :path")
    suspend fun delete(profileId: Long, path: String)

    @Query("DELETE FROM local_file_progress WHERE updatedAt <= :cutoff")
    suspend fun prune(cutoff: Long)
}

class LocalFileProgressStore(private val dao: LocalFileProgressDao) {
    private val lock = Mutex()
    private val writes = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastPruned = 0L
    private val retention = TimeUnit.DAYS.toMillis(90)

    fun observe(profileId: Long): Flow<Map<String, LocalFileProgress>> =
        dao.observe(profileId, System.currentTimeMillis() - retention).map { values -> values.associateBy { it.path } }

    fun resumePosition(progress: Map<String, LocalFileProgress>, file: LocalFile): Long? =
        progress[file.location]?.takeIf {
            it.sizeBytes == file.sizeBytes && it.updatedAt > System.currentTimeMillis() - retention
        }?.positionMs

    fun enqueue(progress: LocalFileProgress) {
        writes.launch {
            try {
                save(progress)
            } catch (e: androidx.sqlite.SQLiteException) {
                android.util.Log.w("LocalFileProgress", "Local progress write failed", e)
            }
        }
    }

    suspend fun save(progress: LocalFileProgress) = lock.withLock {
        if (progress.updatedAt - lastPruned >= TimeUnit.DAYS.toMillis(1)) {
            dao.prune(progress.updatedAt - retention)
            lastPruned = progress.updatedAt
        }
        if (progress.positionMs < 5_000 || progress.durationMs - progress.positionMs < 2_000) {
            dao.delete(progress.profileId, progress.path)
        } else {
            dao.upsert(progress)
        }
    }

    suspend fun deleted(profileId: Long, file: LocalFile) = lock.withLock {
        dao.delete(profileId, file.location)
    }

    suspend fun prune() = lock.withLock { dao.prune(System.currentTimeMillis() - retention) }
}
