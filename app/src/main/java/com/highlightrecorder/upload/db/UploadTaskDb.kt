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
    /** 原片的采集/保存时刻(毫秒)。来源见 [recordedAtSource];不是点击上传或重试的时刻。 */
    val recordedAt: Long,
    val durationMs: Long? = null,
    /** QUEUED / UPLOADING / RETRY_WAIT / AUTH_SUSPECT / UNRESOLVED / DONE / FAILED。 */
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
    /** 加入队列的时刻（毫秒）。 */
    val createdAt: Long,
    val updatedAt: Long,
    /**
     * [recordedAt] 的来源:CLIP_METADATA=原片元数据（MediaStore 加入时间）;
     * SAVE_EVENT=保存回调时刻;ENQUEUE_FALLBACK=取不到原片元数据,只能用入队时刻。
     * 历史行为 null（当时的 recordedAt 写的是入队时刻,语义不明）。
     */
    val recordedAtSource: String? = null,
    /**
     * 不能继续执行的原因:AUTH_SUSPECT / AUTO_UPLOAD_OFF / TARGET_UNCLEAR / RESULT_UNKNOWN;
     * 可以继续执行（排队、上传中、网络退避、已完成）时为 null。历史行为 null。
     */
    val hold: String? = null,
    /**
     * D-96：入队时确定的原件去向（任务级，不随之后的全局开关变化）。
     * true=用户为这条任务明确确认了「上传成功后删除本机原件」；
     * false=确认时保留；null=历史任务或来源不明——一律保留，绝不据此删除。
     * 执行时还要求全局开关此刻仍为开启，见 [willDeleteOriginal]。
     */
    val deleteOriginalOnSuccess: Boolean? = null,
    /**
     * D-120 #6：上传成功（DONE）之后的原件清理结果，独立于 DONE 状态本身。
     * null=尚未得出结论/历史行（随后由 UI 实查本机文件）；取值见 ORIGINAL_CLEANUP_*。
     * 清理完成后由 UploadTaskRunner 写回，Room Flow 推送让上传记录页自动刷新。
     */
    val originalCleanupState: String? = null,
) {
    /**
     * 这条任务直接上传成功后是否删除本机原件。两个条件缺一不可：
     * 任务自己带「已确认删除」且全局「上传成功后删除本地原件」此刻仍开着
     * （确认后用户关闭删除要尊重关闭；历史任务 null 永远保留）。
     * 弱确认、失败、目标不明等路径由调用方保证不走到删除。
     */
    fun willDeleteOriginal(deleteAfterUploadNow: Boolean): Boolean =
        deleteOriginalOnSuccess == true && deleteAfterUploadNow

    companion object {
        const val STATE_QUEUED = "QUEUED"
        const val STATE_UPLOADING = "UPLOADING"
        const val STATE_RETRY_WAIT = "RETRY_WAIT"
        const val STATE_DONE = "DONE"
        const val STATE_FAILED = "FAILED"

        /** 确认不充分(2026-10-22 交接 §C.3-5):列表可能截断,无法断言文件存在与否;
         *  不自动重传,保留任务与原件,等待人工在 UI 决定重试。 */
        const val STATE_UNRESOLVED = "UNRESOLVED"

        /**
         * 认证拒绝（HTTP 401 / 40020:撤销、冻结、权限回收,服务端不区分）。
         * 任务暂停、凭据与原件保留;不是网络退避——重启、换网都不会把它当普通离线
         * 任务重新上传。恢复只走:受限鉴权探测通过、用户重新配对、用户逐项操作。
         */
        const val STATE_AUTH_SUSPECT = "AUTH_SUSPECT"

        const val RECORDED_FROM_CLIP_METADATA = "CLIP_METADATA"
        const val RECORDED_FROM_SAVE_EVENT = "SAVE_EVENT"
        const val RECORDED_FROM_ENQUEUE_FALLBACK = "ENQUEUE_FALLBACK"

        const val HOLD_AUTH_SUSPECT = "AUTH_SUSPECT"
        const val HOLD_AUTO_UPLOAD_OFF = "AUTO_UPLOAD_OFF"
        const val HOLD_TARGET_UNCLEAR = "TARGET_UNCLEAR"
        const val HOLD_RESULT_UNKNOWN = "RESULT_UNKNOWN"

        /** D-120 #6：原件清理结果（[UploadTaskEntity.originalCleanupState]）。 */
        /** 已删除：删除调用影响了至少一行（原件已从本机移除）。 */
        const val ORIGINAL_CLEANUP_DELETED = "DELETED"

        /** 保留：任务未确认删除、设置未开启、读取设置失败或清理前被取消，原件未动。 */
        const val ORIGINAL_CLEANUP_KEPT = "KEPT"

        /** 删除失败：删除调用抛出异常，原件未被本应用删除。 */
        const val ORIGINAL_CLEANUP_FAILED = "FAILED"

        /** 无法确认：删除影响行数为 0，无法断言原件是否仍在本机。 */
        const val ORIGINAL_CLEANUP_UNKNOWN = "UNKNOWN"
    }
}

@Dao
interface UploadTaskDao {

    /**
     * 只在主键不存在时插入,已存在返回 -1 且**不改动既有行**。
     * 不得用 REPLACE:同 id 再插入会覆盖已完成/上传中任务的目标、进度与手动标志。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(task: UploadTaskEntity): Long

    @Update
    suspend fun update(task: UploadTaskEntity)

    @Query("SELECT * FROM upload_tasks WHERE clientUploadId = :id")
    suspend fun byId(id: String): UploadTaskEntity?

    /** 同一内容(sha256)的全部任务,新的在前;片库手动上传按「同目标同源」去重。 */
    @Query("SELECT * FROM upload_tasks WHERE sha256 = :sha256 ORDER BY createdAt DESC")
    suspend fun listBySha(sha256: String): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE state IN ('QUEUED','RETRY_WAIT') ORDER BY createdAt ASC")
    suspend fun pending(): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE state IN (:states) ORDER BY createdAt ASC")
    suspend fun byStates(states: List<String>): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks ORDER BY createdAt DESC LIMIT 200")
    fun observeAll(): Flow<List<UploadTaskEntity>>

    /** D-120 #6：同一本机原件可能关联多条任务（同一 contentUri）。 */
    @Query("SELECT * FROM upload_tasks WHERE contentUri = :uri")
    suspend fun listByContentUri(uri: String): List<UploadTaskEntity>

    @Query("UPDATE upload_tasks SET state = 'QUEUED', uploadedBytes = 0, uploadedParts = 0, lastError = NULL, nextRetryAt = NULL, hold = NULL WHERE clientUploadId = :id")
    suspend fun resetForRetry(id: String)

    @Query("UPDATE upload_tasks SET state = 'QUEUED' WHERE state = 'UPLOADING'")
    suspend fun resetStuck()

    /**
     * PATCH-APK-03：单项改投（CAS）——仅当任务不在 UPLOADING/DONE 时更新目标
     * 快照并把状态置回 QUEUED；返回 1=成功，0=状态冲突（拒绝与 worker 竞争）。
     * 改投后任务可以继续执行,hold 一并清空;manual 等其他字段不动。
     */
    @Query(
        "UPDATE upload_tasks SET targetBase = :base, targetId = :targetId, targetLabel = :label, " +
            "state = 'QUEUED', retryCount = 0, nextRetryAt = NULL, lastError = NULL, hold = NULL, " +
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

@Database(entities = [UploadTaskEntity::class], version = 6, exportSchema = false)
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

        /**
         * D-89：v3→v4 无损迁移。只加两列可空字段,旧行保持 NULL:
         * recordedAtSource（原片时间来源）与 hold（不能继续执行的原因）。
         * 不回填、不改状态、不删行。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN recordedAtSource TEXT")
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN hold TEXT")
            }
        }

        /**
         * D-96：v4→v5 无损迁移。只加一列可空的 deleteOriginalOnSuccess；
         * 旧行保持 NULL = 未确认过删除 → 历史任务一律保留原件，不回填、不改状态、不删行。
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN deleteOriginalOnSuccess INTEGER")
            }
        }

        /**
         * D-120 #6：v5→v6 无损迁移。只加一列可空的 originalCleanupState；
         * 旧行保持 NULL（UI 仍按真实文件存在性核对），不回填、不改状态、不删行。
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_tasks ADD COLUMN originalCleanupState TEXT")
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
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()
                .also { instance = it }
        }
    }
}
