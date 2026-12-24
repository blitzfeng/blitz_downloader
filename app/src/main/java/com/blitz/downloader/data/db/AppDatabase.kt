package com.blitz.downloader.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        DownloadedVideoEntity::class,
        BatchAnalysisSessionEntity::class,
        BatchAnalysisItemEntity::class,
        VideoTagEntity::class,
        TagEntity::class,
        AuthorTagFrequencyEntity::class,
        VideoAiAnalysisEntity::class, DiagnosticCorrection::class,
        VideoVisualFeatureEntity::class,
        VideoTagFeedbackEntity::class,
        AiReferenceExclusionEntity::class,
        TagPreferenceEntity::class,
        PreferenceProfileEntity::class,
        DownloadBatchEntity::class,
        AiTagSuggestionPendingEntity::class,
        LikedListIndexSessionEntity::class,
        LikedListIndexItemEntity::class,
        LikedRecoveryHint::class,
        AiPreferenceCaseEntity::class,
        AiPreferenceRunEntity::class,
        AiPreferenceNodeEntity::class,
        AiPreferenceRuleProfileEntity::class,
        RecoverySession::class,
        RecoveryFile::class,
        RecoveryWork::class,
        RecoveryCandidate::class,
        RecoveryBatch::class,
        RecoveryBatchItem::class,
        RecoveryRecord::class,
        RecoveryAuthor::class,
        RecoveryAuthorAlias::class,
        TagThresholdExamples::class,
        TagThresholdReview::class,
        TagThresholdLearningExample::class,
        ThresholdVideoCheck::class,
        AttributionRow::class, AttributionMember::class, AttributionAction::class,
        AttributionDraft::class, CompositeAnnotation::class, LeadAnnotation::class, RetiredTag::class,
    ],
    version = 46,
    autoMigrations = [androidx.room.AutoMigration(from = 31, to = 32), androidx.room.AutoMigration(from = 33, to = 34),
        androidx.room.AutoMigration(from = 34, to = 35), androidx.room.AutoMigration(from = 35, to = 36),
        androidx.room.AutoMigration(from = 36, to = 37), androidx.room.AutoMigration(from = 37, to = 38),
        androidx.room.AutoMigration(from = 38, to = 39), androidx.room.AutoMigration(from = 39, to = 40),
        androidx.room.AutoMigration(from = 40, to = 41), androidx.room.AutoMigration(from = 41, to = 42),
        androidx.room.AutoMigration(from = 42, to = 43), androidx.room.AutoMigration(from = 43, to = 44),
        androidx.room.AutoMigration(from = 44, to = 45, spec = AttributionMigration::class),
        androidx.room.AutoMigration(from = 45, to = 46)],
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun likedRecoveryDao(): LikedRecoveryDao

    abstract fun mediaRecoveryDao(): MediaRecoveryDao

    abstract fun batchAnalysisDao(): BatchAnalysisDao

    abstract fun downloadedVideoDao(): DownloadedVideoDao

    abstract fun videoTagDao(): VideoTagDao

    abstract fun tagDao(): TagDao

    abstract fun authorTagFrequencyDao(): AuthorTagFrequencyDao

    abstract fun videoAiAnalysisDao(): VideoAiAnalysisDao

    abstract fun videoVisualFeatureDao(): VideoVisualFeatureDao

    abstract fun aiReferenceDao(): AiReferenceDao

    abstract fun videoTagFeedbackDao(): VideoTagFeedbackDao

    abstract fun tagPreferenceDao(): TagPreferenceDao

    abstract fun preferenceProfileDao(): PreferenceProfileDao

    abstract fun downloadBatchDao(): DownloadBatchDao

    abstract fun aiTagSuggestionPendingDao(): AiTagSuggestionPendingDao

    abstract fun likedListIndexDao(): LikedListIndexDao

    abstract fun attributionDao(): AttributionDao
    abstract fun thresholdVideoDao(): ThresholdVideoDao
    abstract fun aiPreferenceDao(): AiPreferenceDao

    abstract fun tagThresholdDao(): TagThresholdDao

    companion object {
        /** 数据库文件名；[DatabaseBackupManager] 也会用这个名字（务必保持一致）。 */
        const val DB_NAME: String = "blitz_downloader.db"

        /**
         * v1 → v2：新增 `mediaType`（默认 'video'）和 `filePath`（默认空字符串）两列。
         * 现有记录均为视频类型，filePath 留空（旧记录无路径信息）。
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN mediaType TEXT NOT NULL DEFAULT 'video'")
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN filePath TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v2 → v3：新增 `coverPath`（本地封面路径，默认空字符串）。
         * 旧记录无封面，显示时回退到占位图。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN coverPath TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v3 → v4：新增 `desc`（视频描述）、`likeType`（冗余列，已由 v4→v5 移除）、
         * `collectionType`（收藏夹名称）三列，旧记录默认为空字符串。
         *
         * 注：`likeType` 列语义与 `downloadType` 重叠，在 v4→v5 中通过重建表将其删除。
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN desc TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN likeType TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN collectionType TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v4 → v5：
         * - 删除冗余列 `likeType`（SQLite 不支持直接 DROP COLUMN，通过重建表实现）。
         * - 新增 `videoAuthorSecUserId`（视频创作者稳定 ID，用于管理页按作者过滤）。
         * - 新增 `sourceOwnerSecUserId`（下载来源账户 ID：post 类型填目标用户 ID；
         *   like/collect/collects 类型填 App 所有者 [com.blitz.downloader.config.AppConfig.MY_SEC_USER_ID]）。
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS downloaded_videos_new (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        awemeId TEXT NOT NULL,
                        downloadType TEXT NOT NULL,
                        userName TEXT NOT NULL,
                        createdAtMillis INTEGER NOT NULL,
                        mediaType TEXT NOT NULL DEFAULT 'video',
                        filePath TEXT NOT NULL DEFAULT '',
                        coverPath TEXT NOT NULL DEFAULT '',
                        desc TEXT NOT NULL DEFAULT '',
                        collectionType TEXT NOT NULL DEFAULT '',
                        videoAuthorSecUserId TEXT NOT NULL DEFAULT '',
                        sourceOwnerSecUserId TEXT NOT NULL DEFAULT ''
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO downloaded_videos_new
                        (id, awemeId, downloadType, userName, createdAtMillis,
                         mediaType, filePath, coverPath, desc, collectionType)
                    SELECT id, awemeId, downloadType, userName, createdAtMillis,
                           mediaType, filePath, coverPath, desc, collectionType
                    FROM downloaded_videos
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE downloaded_videos")
                db.execSQL("ALTER TABLE downloaded_videos_new RENAME TO downloaded_videos")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_downloaded_videos_awemeId " +
                        "ON downloaded_videos (awemeId)",
                )
            }
        }

        /**
         * v5 → v6：
         * - 新建 `video_tags` 表，支持用户自定义标签（多对多，方案 C）。
         * - 新增 `collectId`（收藏夹稳定 ID，与 `collectionType` 对应）。
         * - 新增 `userRelation`（视频与账户所有者的关系标签，格式 `like|<夹名>` 等）。
         */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS video_tags (
                        awemeId TEXT NOT NULL,
                        tagName TEXT NOT NULL,
                        PRIMARY KEY (awemeId, tagName),
                        FOREIGN KEY (awemeId) REFERENCES downloaded_videos(awemeId)
                            ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_video_tags_tagName ON video_tags (tagName)",
                )
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN collectId TEXT NOT NULL DEFAULT ''",
                )
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN userRelation TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        /**
         * v6 → v7：新建独立 `tags` 表，管理标签名称生命周期（支持先建标签再打给视频）。
         * 同时预插入 [com.blitz.downloader.config.DefaultTags.list] 中的 8 个默认标签。
         * `video_tags` 与 `downloaded_videos` 主表无任何变更。
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS tags (tagName TEXT NOT NULL, PRIMARY KEY (tagName))",
                )
                // 预插入默认标签（与 DefaultTags.list 保持一致）
                val defaultTags = listOf("美腿", "可爱", "纯欲", "波霸", "小沟", "穿搭", "舞蹈", "黑丝")
                defaultTags.forEach { name ->
                    db.execSQL("INSERT OR IGNORE INTO tags (tagName) VALUES ('$name')")
                }
            }
        }

        /**
         * v7 → v8：`tags` 表新增 `sortOrder` 列（展示顺序）。
         * 预设 8 个默认标签按 DefaultTags.list 的下标回填 0‥7；
         * 其余非预设标签（用户自建）按 rowid 顺序追加到 100 之后，避免与预设冲突。
         */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN sortOrder INTEGER NOT NULL DEFAULT 0")
                val presets = listOf("美腿", "可爱", "纯欲", "波霸", "小沟", "穿搭", "舞蹈", "黑丝")
                presets.forEachIndexed { idx, name ->
                    db.execSQL("UPDATE tags SET sortOrder = $idx WHERE tagName = '${name.replace("'", "''")}'")
                }
                val inClause = presets.joinToString(",") { "'${it.replace("'", "''")}'" }
                // 非预设标签：用 rowid 保持相对顺序，起始偏移 100 避免与预设冲突
                db.execSQL(
                    "UPDATE tags SET sortOrder = 100 + rowid WHERE tagName NOT IN ($inClause)"
                )
            }
        }

        /**
         * v8 → v9：新增 `createTime`（视频原始发布时间，Unix 秒级时间戳，来自接口 `create_time`）。
         * 旧记录默认为 0（表示未知）。
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN createTime INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v9 → v10：新增 `diggCount`（点赞数）和 `collectCount`（收藏数，预留），
         * 均来自接口 `statistics.digg_count` / `collect_count`。
         * 旧记录默认为 0（不做历史回填）。
         */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN diggCount INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN collectCount INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v10 → v11：新增 `exportCount`（已成功导出到电脑的次数）。
         * 由局域网导出的传输完成信号累加，旧记录默认为 0（不做历史回填）。
         */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN exportCount INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v11 → v12：新增 `tagEditCount`（用户修改标签的次数）。
         * 由管理页的标签编辑操作累加（一次编辑算一次，集合无变化不累加），
         * 旧记录默认为 0（不做历史回填）。
         */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN tagEditCount INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v12 → v13：新增 `watched`（是否已看过）。
         * Room 的 Boolean 落库为 INTEGER（0/1），旧记录默认 0（未看过），不做历史回填。
         */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN watched INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v13 → v14：新增 `mediaWidth` / `mediaHeight`（媒体呈现宽高，用于局域网导出分横屏/竖屏包）。
         * 旧记录默认 0（未知），不做历史回填——导出时按需懒探测。
         */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN mediaWidth INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN mediaHeight INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE downloaded_videos ADD COLUMN hasLivePhoto INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v15 → v16：新建 `author_tag_frequency` 缓存表（作者-标签出现次数），服务于管理页
         * 批量打标签弹窗的自动预勾选（见 [VideoTagRepository.getHighFrequencyTagsForAuthor]）。
         * 纯衍生缓存、不含不可再生数据，迁移只建空表，靠设置页「重新分析标签数据」手动填充。
         */
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS author_tag_frequency (
                        secUserId TEXT NOT NULL,
                        tagName TEXT NOT NULL,
                        count INTEGER NOT NULL,
                        PRIMARY KEY(secUserId, tagName)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v16 → v17：`tags` 表新增 `parentTagName`（上级标签名，空字符串 = 无上级）。
         * 只是勾选界面默认值与 AI 建议上下文的来源，不是写入约束，见 [TagEntity.parentTagName] KDoc。
         */
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE tags ADD COLUMN parentTagName TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        /**
         * v17 → v18：`tags` 表新增 `id`（稳定数值标识，默认 0 = 未分配）与 `description`
         * （人工标签判断标准，默认空字符串）两列，服务于 `ai-tag-suggestions`。历史标签的 `id`
         * 迁移后仍是 0，需要设置页「补齐标签 ID」一次性回填（[com.blitz.downloader.data.VideoTagRepository.backfillTagIds]）
         * 或等到下次重命名/新建时自然获得；不影响任何既有查询——`tagName` 依旧是主键与既有
         * 外键语义的基础，这两列纯增量，见 [TagEntity] KDoc。
         */
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN id INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tags ADD COLUMN description TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v18 → v19：一次性建齐 `ai-tag-suggestions` 需要的 5 张新表（结构化视觉证据、
         * 逐标签反馈、按标签准确率统计、个人偏好摘要）。全部是 `CREATE TABLE IF NOT EXISTS`，
         * 与任何既有表无外键强约束（应用层保证引用一致性，例如标签被删除后历史分析记录仍应
         * 保留用于回溯）。**不写 `DEFAULT` 子句**——对应 Entity 都没有 `@ColumnInfo(defaultValue=...)`，
         * 写了反而会在 Room 运行时 schema 校验时和"预期 schema 无默认值"对不上（`tags` 表两处
         * 历史 `ALTER TABLE ... DEFAULT` 是对已有行的列不得不给默认值，新建表没有这个限制）。
         */
        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS video_ai_analysis (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        awemeId TEXT NOT NULL,
                        provider TEXT NOT NULL,
                        model TEXT NOT NULL,
                        profileVersion INTEGER NOT NULL,
                        suggestedTagIds TEXT NOT NULL,
                        succeeded INTEGER NOT NULL,
                        createdAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS video_visual_feature (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        analysisId INTEGER NOT NULL,
                        awemeId TEXT NOT NULL,
                        profileJson TEXT NOT NULL,
                        createdAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS video_tag_feedback (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        awemeId TEXT NOT NULL,
                        analysisId INTEGER NOT NULL,
                        tagId INTEGER NOT NULL,
                        kind TEXT NOT NULL,
                        confidence REAL,
                        createdAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_video_tag_feedback_tagId ON video_tag_feedback(tagId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_video_tag_feedback_awemeId ON video_tag_feedback(awemeId)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tag_preference (
                        tagId INTEGER PRIMARY KEY NOT NULL,
                        suggestedCount INTEGER NOT NULL,
                        acceptedCount INTEGER NOT NULL,
                        rejectedCount INTEGER NOT NULL,
                        missedCount INTEGER NOT NULL,
                        acceptanceRate REAL NOT NULL,
                        recommendedThreshold REAL NOT NULL,
                        updatedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS preference_profile (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        version INTEGER NOT NULL,
                        profileText TEXT NOT NULL,
                        sampleCount INTEGER NOT NULL,
                        updatedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v19 → v20：新建 `download_batch`（批量下载批次记录）与 `ai_tag_suggestion_pending`
         * （待处理 AI 建议暂存表）两张表，服务于 `batch-ai-tag-review`。
         * 纯增量迁移，不包含 DEFAULT 子句（对齐 Entity 定义）。
         */
        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS download_batch (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        createdAtMillis INTEGER NOT NULL,
                        awemeIds TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS ai_tag_suggestion_pending (
                        awemeId TEXT PRIMARY KEY NOT NULL,
                        analysisId INTEGER NOT NULL,
                        suggestedTags TEXT NOT NULL,
                        generatedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v20 → v21：新增 `tags.collectFolderNames`（映射的抖音收藏夹名称，分号分隔，默认空字符串）。
         */
        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN collectFolderNames TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v21 → v22：
         * - `tags` 表新增 `enableAi`（是否参与 AI 分析，默认 1）与 `isExclusive`（子标签是否互斥单选，默认 0）。
         * - `video_tag_feedback` 表新增 `evidenceImagePath`（推断依据帧相对路径）。
         * - 保持预置标签「小沟」的一致性。
         */
        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tags ADD COLUMN enableAi INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE tags ADD COLUMN isExclusive INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE video_tag_feedback ADD COLUMN evidenceImagePath TEXT DEFAULT NULL")
                db.execSQL("UPDATE tags SET tagName = '小沟' WHERE tagName = '乳沟'")
                db.execSQL("UPDATE tags SET description = REPLACE(description, '乳沟', '小沟') WHERE description LIKE '%乳沟%'")
            }
        }

        /** v22 → v23：点赞列表可恢复索引。条目不保存任何会过期的媒体 URL。 */
        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS liked_list_index_session (
                        sourceKey TEXT NOT NULL,
                        sourceType TEXT NOT NULL,
                        ownerSecUserId TEXT NOT NULL,
                        collectionId TEXT,
                        state TEXT NOT NULL,
                        maxItems INTEGER NOT NULL,
                        indexedCount INTEGER NOT NULL,
                        nextCursor INTEGER NOT NULL,
                        nextSourcePosition INTEGER NOT NULL,
                        lastSuccessfulPageAtMillis INTEGER NOT NULL,
                        recoveryError TEXT,
                        PRIMARY KEY(sourceKey)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS liked_list_index_item (
                        sourceKey TEXT NOT NULL,
                        awemeId TEXT NOT NULL,
                        sourcePosition INTEGER NOT NULL,
                        title TEXT NOT NULL,
                        authorNickname TEXT NOT NULL,
                        authorSecUserId TEXT NOT NULL,
                        description TEXT NOT NULL,
                        createTime INTEGER NOT NULL,
                        isPhoto INTEGER NOT NULL,
                        collectStat INTEGER NOT NULL,
                        userDigged INTEGER NOT NULL,
                        diggCount INTEGER NOT NULL,
                        collectCount INTEGER NOT NULL,
                        PRIMARY KEY(sourceKey, awemeId)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_liked_list_index_item_source_order ON liked_list_index_item(sourceKey, sourcePosition)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_liked_list_index_item_source_create_time ON liked_list_index_item(sourceKey, createTime)")
            }
        }

        private val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE liked_list_index_session ADD COLUMN lastViewedOffset INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE liked_list_index_item ADD COLUMN coverUrl TEXT")
                db.execSQL("ALTER TABLE liked_list_index_item ADD COLUMN mediaUrl TEXT")
            }
        }

        /** v25 之前的「达到预索引上限」在可恢复浏览模型中仍可继续向下拉取。 */
        private val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE liked_list_index_session SET state = 'running' WHERE state = 'complete_limit'",
                )
            }
        }

        private val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE liked_list_index_item ADD COLUMN photoMediaJson TEXT")
            }
        }

        private val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE liked_list_index_session ADD COLUMN anchorAwemeId TEXT")
                db.execSQL("ALTER TABLE liked_list_index_session ADD COLUMN anchorSourcePosition INTEGER")
                db.execSQL("ALTER TABLE liked_list_index_session ADD COLUMN anchorOffsetPx INTEGER")
            }
        }

        /** v28 → v29：保留批量分析成员、失败原因与审核恢复状态。 */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS batch_analysis_session (
                    id TEXT NOT NULL PRIMARY KEY, createdAtMillis INTEGER NOT NULL,
                    sourceBatchIds TEXT NOT NULL, finished INTEGER NOT NULL,
                    reviewJson TEXT NOT NULL, isLegacy INTEGER NOT NULL)""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS batch_analysis_item (
                    sessionId TEXT NOT NULL, awemeId TEXT NOT NULL, position INTEGER NOT NULL,
                    videoJson TEXT NOT NULL, status TEXT NOT NULL, error TEXT NOT NULL,
                    analysisId INTEGER, suggestedTags TEXT NOT NULL, reviewTags TEXT,
                    PRIMARY KEY(sessionId, awemeId))""")
            }
        }

        /** v29 → v30：保存用户手动移除的历史参考视频，不删除审核反馈。 */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS ai_reference_exclusion (
                    awemeId TEXT NOT NULL PRIMARY KEY, excludedAtMillis INTEGER NOT NULL)""")
            }
        }

        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS ai_preference_case (
                    awemeId TEXT NOT NULL PRIMARY KEY, revision INTEGER NOT NULL, analysisId INTEGER,
                    judgmentsJson TEXT NOT NULL, suggestedJson TEXT NOT NULL, visualJson TEXT NOT NULL,
                    evidenceJson TEXT NOT NULL, `desc` TEXT NOT NULL, contentHash TEXT NOT NULL,
                    updatedAtMillis INTEGER NOT NULL)""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS ai_preference_learning_run (
                    runId TEXT NOT NULL PRIMARY KEY, status TEXT NOT NULL, manifestJson TEXT NOT NULL,
                    strategyVersion INTEGER NOT NULL, providerPlanJson TEXT NOT NULL,
                    plannedNodeCount INTEGER NOT NULL, completedNodeCount INTEGER NOT NULL,
                    processedCaseCount INTEGER NOT NULL, lastError TEXT, createdAtMillis INTEGER NOT NULL,
                    updatedAtMillis INTEGER NOT NULL)""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS ai_preference_learning_node (
                    nodeId TEXT NOT NULL PRIMARY KEY, runId TEXT NOT NULL, stage TEXT NOT NULL,
                    inputHash TEXT NOT NULL, inputJson TEXT NOT NULL, childNodeIdsJson TEXT NOT NULL,
                    status TEXT NOT NULL, outputJson TEXT, diagnosticsJson TEXT)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ai_preference_learning_node_runId ON ai_preference_learning_node(runId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_ai_preference_learning_node_runId_inputHash ON ai_preference_learning_node(runId, inputHash)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS ai_preference_rule_profile (
                    version INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, runId TEXT, status TEXT NOT NULL,
                    rulesJson TEXT NOT NULL, manifestJson TEXT NOT NULL, overridesJson TEXT NOT NULL,
                    coverageJson TEXT NOT NULL, createdAtMillis INTEGER NOT NULL, activatedAtMillis INTEGER)""")
                // 旧摘要保留在原表。只有生成摘要后的反馈与排除状态可以保守核对时，才建立兼容副本。
                db.execSQL("""INSERT INTO ai_preference_rule_profile
                    (runId, status, rulesJson, manifestJson, overridesJson, coverageJson, createdAtMillis, activatedAtMillis)
                    SELECT NULL, 'LEGACY', p.profileText, CAST(p.sampleCount AS TEXT), '{}', '{}', p.updatedAtMillis, NULL
                    FROM preference_profile p
                    WHERE p.id = (SELECT id FROM preference_profile ORDER BY updatedAtMillis DESC, id DESC LIMIT 1)
                      AND p.sampleCount > 0 AND p.sampleCount = (SELECT COUNT(*) FROM video_tag_feedback)
                      AND NOT EXISTS (SELECT 1 FROM video_tag_feedback WHERE createdAtMillis > p.updatedAtMillis)
                      AND NOT EXISTS (SELECT 1 FROM ai_reference_exclusion)""")
                val legacyChanges = listOf(
                    "INSERT ON video_tag_feedback", "UPDATE ON video_tag_feedback", "DELETE ON video_tag_feedback",
                    "INSERT ON ai_reference_exclusion", "DELETE ON tags",
                    "UPDATE OF description, parentTagName, isExclusive, enableAi ON tags",
                    "DELETE ON downloaded_videos", "UPDATE OF desc, coverPath ON downloaded_videos",
                    "INSERT ON ai_preference_case", "UPDATE ON ai_preference_case",
                )
                legacyChanges.forEachIndexed { i, change ->
                    db.execSQL("""CREATE TRIGGER IF NOT EXISTS invalidate_legacy_preference_$i AFTER $change
                        BEGIN UPDATE ai_preference_rule_profile SET status = 'LEGACY_INVALID' WHERE status = 'LEGACY'; END""")
                }
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: open(context, DB_NAME).also { instance = it }
            }
        }

        internal fun open(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                        MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                        MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
                        MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
                        MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20,
                        MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25,
                        MIGRATION_25_26, MIGRATION_26_27, MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30,
                        MIGRATION_30_31, RecoveryMetadataMigration,
                    )
                .build()

        /**
         * 关闭当前 Room 单例并释放底层文件句柄。
         *
         * 仅在「恢复备份」这种需要从磁盘替换 `.db` 文件的场景下调用：
         * Room 的 SupportSQLiteOpenHelper 持有底层 fd，文件被替换后旧句柄仍可读
         * 旧 inode，必须先 close。下次 [getInstance] 会重新打开新文件。
         *
         * 注：调用方持有的 Dao/Repository 引用在调用本方法后即失效，恢复流程结束后
         * 通常会跟随进程重启，无需考虑复用问题。
         */
        @Synchronized
        fun closeAndReset() {
            instance?.close()
            instance = null
        }
    }
}
