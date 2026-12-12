package com.highlightrecorder.upload.db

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
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/**
 * 上传任务(Room 持久化,数据库是队列的唯一事实来源;
 * 进程被杀/设备重启后据此重建,对接协议 §6)。
 */
@Entity(tableName = "upload_tasks")
data class UploadTaskEntity(
    /** 幂等键:任务创建时生成 UUID,重试永不变化(对接协议 §2.4)。 */
    @PrimaryKey val clientUploadId: String,
    /** 已保存文件的 MediaStore/file Uri。 */
    val contentUri: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** 本地流式计算,上传前补齐;服务端复核(联调确认其复核行为)。 */
    val sha256: String? = null,
    val recordedAt: Long,
    val durationMs: Long? = null,
    /** QUEUED / UPLOADING / RETRY_WAIT / DONE / FAILED。 */
    val state: String = STATE_QUEUED,
    val cloudreveSessionId: String? = null,
    val uploadedBytes: Long = 0,
    val uploadedParts: Int = 0,
    val totalParts: Int? = null,
    /** 上传最终成功后由响应解析写入(可能为 null,联调冻结 file_id 协议后补齐)。 */
    val serverFileId: String? = null,
    val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    val lastError: String? = null,
    /**
     * PATCH-APK-03：入队时刻的服务端可信目标快照（base + ingest_target_id）。
     * legacy 任务列为 null = 未知目标（不得用当前 settings 补成可信）。
     */
    val targetBase: String? = null,
    val targetId: String? = null,
    val targetLabel: String? = null,
    /** true=用户在片库显式创建的手动任务;自动上传关闭时仍可执行。 */
    val manual: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
) {
    companion object {
        const val STATE_QUEUED = "QUEUED"
        const val STATE_UPLOADING = "UPLOADING"
        const val STATE_RETRY_WAIT = "RETRY_WAIT"
        const val STATE_DONE = "DONE"
        const val STATE_FAILED = "FAILED"

        /** 确认不充分(2026-10-22 交接 §C.3-5):列表可能截断,无法断言文件存在与否;
         *  不自动重传,保留任务与原件,等待人工在 UI 决定重试。 */
        const val STATE_UNRESOLVED = "UNRESOLVED"
    }
}

@Dao
interface UploadTaskDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: UploadTaskEntity)

    @Update
    suspend fun update(task: UploadTaskEntity)

    @Query("SELECT * FROM upload_tasks WHERE clientUploadId = :id")
    suspend fun byId(id: String): UploadTaskEntity?

    /** 同一内容(sha256)已存在的任务;用于片库手动上传的跨天去重。 */
    @Query("SELECT * FROM upload_tasks WHERE sha256 = :sha256 ORDER BY createdAt DESC LIMIT 1")
    suspend fun bySha(sha256: String): UploadTaskEntity?

    @Query("SELECT * FROM upload_tasks WHERE state IN ('QUEUED','RETRY_WAIT') ORDER BY createdAt ASC")
    suspend fun pending(): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks ORDER BY createdAt DESC LIMIT 200")
    fun observeAll(): Flow<List<UploadTaskEntity>>

    @Query("UPDATE upload_tasks SET state = 'QUEUED', uploadedBytes = 0, uploadedParts = 0, lastError = NULL, nextRetryAt = NULL WHERE clientUploadId = :id")
    suspend fun resetForRetry(id: String)

    @Query("UPDATE upload_tasks SET state = 'QUEUED' WHERE state = 'UPLOADING'")
    suspend fun resetStuck()

    /**
     * PATCH-APK-03：单项改投（CAS）——仅当任务不在 UPLOADING/DONE 时更新目标
     * 快照并把状态置回 QUEUED；返回 1=成功，0=状态冲突（拒绝与 worker 竞争）。
     */
    @Query(
        "UPDATE upload_tasks SET targetBase = :base, targetId = :targetId, targetLabel = :label, " +
            "state = 'QUEUED', retryCount = 0, nextRetryAt = NULL, lastError = NULL, " +
            "uploadedBytes = 0, uploadedParts = 0, updatedAt = :now " +
            "WHERE clientUploadId = :id AND state NOT IN ('UPLOADING','DONE')",
    )
    suspend fun retarget(id: String, base: String, targetId: String, label: String?, now: Long): Int

    @Query("DELETE FROM upload_tasks WHERE clientUploadId = :id")
    suspend fun delete(id: String)

    /** 同名异物换名重传:更新 upload_id(主键)与文件名,事务内删旧插新(契约 §7 有界递增)。 */
    @Transaction
    suspend fun renameIdentity(oldId: String, updated: UploadTaskEntity) {
        delete(oldId)
        insert(updated)
    }
}

@Database(entities = [UploadTaskEntity::class], version = 3, exportSchema = false)
abstract class UploadDatabase : RoomDatabase() {

    abstract fun dao(): UploadTaskDao

    companion object {
        /**
         * PATCH-APK-03：v1→v2 无损迁移（仅加可空列，不 destructive、不改旧行）。
         * 旧任务 target 保持 null = 未知目标，由 Worker 守卫阻断自动续传。
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN targetBase TEXT")
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN targetId TEXT")
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN targetLabel TEXT")
            }
        }

        /**
         * D-88：v2→v3 无损迁移。只加 manual 列（旧行默认 0=自动任务），
         * 历史队列语义不变；手动任务在自动上传关闭时也可执行。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN manual INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var instance: UploadDatabase? = null

        fun get(context: Context): UploadDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                UploadDatabase::class.java,
                "upload_tasks.db",
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
                .also { instance = it }
        }
    }
}
