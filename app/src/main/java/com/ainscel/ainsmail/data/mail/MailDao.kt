package com.ainscel.ainsmail.data.mail

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** 本机回写只带这三列。类型和标签走独立接口。 */
data class LocalMailWrite(
    val id: String,
    val unread: Boolean,
    val archived: Boolean,
    val locallyDeleted: Boolean,
    val seenPending: Boolean,
)

/** 未洗邮件的精简索引，供洗涤管道按账号分轨与同夹批量预取使用。 */
data class UnprocessedMailRef(
    val id: String,
    val accountId: String,
    val remoteFolder: String,
    val uid: Long,
)

/** 批量写回正文处理状态的轻量条目。 */
data class BodyProcessedUpdate(
    val id: String,
    val relativePath: String,
    val processedAt: Long,
    val preview: String,
)

/** 级联删标时仅读取的轻量投影，避免 SELECT * 加载整行信头。 */
data class MailTagRef(
    val id: String,
    val tagNamesCsv: String,
)

@Dao
interface MailDao {
    @Query("SELECT * FROM mail_headers ORDER BY timeMillis DESC")
    fun observeAll(): Flow<List<MailHeaderEntity>>

    @Query("SELECT COUNT(*) FROM mail_headers")
    suspend fun countAll(): Int

    @Query(
        """
        INSERT INTO mail_headers (
            id, accountId, remoteFolder, uid, uidValidity,
            fromName, fromAddress, toCsv, ccCsv, subject, timeMillis,
            unread, hasAttachment, archived, locallyDeleted, typeName, tagNamesCsv,
            messageId, seenPending, classificationState
        ) VALUES (
            :id, :accountId, :remoteFolder, :uid, :uidValidity,
            :fromName, :fromAddress, :toCsv, :ccCsv, :subject, :timeMillis,
            :unread, :hasAttachment, :archived, :locallyDeleted, :typeName, :tagNamesCsv,
            :messageId, :seenPending, :classificationState
        )
        ON CONFLICT(id) DO UPDATE SET
            accountId = excluded.accountId,
            remoteFolder = excluded.remoteFolder,
            uid = excluded.uid,
            uidValidity = excluded.uidValidity,
            fromName = excluded.fromName,
            fromAddress = excluded.fromAddress,
            toCsv = excluded.toCsv,
            ccCsv = excluded.ccCsv,
            subject = excluded.subject,
            timeMillis = excluded.timeMillis,
            hasAttachment = excluded.hasAttachment,
            messageId = excluded.messageId
        """,
    )
    /** 只更新信封。正文路径、处理时间、预览、分类与标签留在原行，同步不能把本地结果清掉。 */
    suspend fun upsertEnvelope(
        id: String,
        accountId: String,
        remoteFolder: String,
        uid: Long,
        uidValidity: Long,
        fromName: String,
        fromAddress: String,
        toCsv: String,
        ccCsv: String,
        subject: String,
        timeMillis: Long,
        unread: Boolean,
        hasAttachment: Boolean,
        archived: Boolean,
        locallyDeleted: Boolean,
        typeName: String?,
        tagNamesCsv: String,
        messageId: String,
        seenPending: Boolean,
        classificationState: Int,
    )

    @Transaction
    suspend fun upsertHeadersPreservingLocal(incoming: List<MailHeaderEntity>) {
        for (row in incoming) {
            upsertEnvelope(
                id = row.id,
                accountId = row.accountId,
                remoteFolder = row.remoteFolder,
                uid = row.uid,
                uidValidity = row.uidValidity,
                fromName = row.fromName,
                fromAddress = row.fromAddress,
                toCsv = row.toCsv,
                ccCsv = row.ccCsv,
                subject = row.subject,
                timeMillis = row.timeMillis,
                unread = row.unread,
                hasAttachment = row.hasAttachment,
                archived = row.archived,
                locallyDeleted = row.locallyDeleted,
                typeName = row.typeName,
                tagNamesCsv = row.tagNamesCsv,
                messageId = row.messageId,
                seenPending = row.seenPending,
                classificationState = row.classificationState,
            )
        }
    }

    @Query(
        """
        UPDATE mail_headers
        SET unread = :unread, archived = :archived, locallyDeleted = :locallyDeleted,
            seenPending = :seenPending
        WHERE id = :id
        """,
    )
    suspend fun updateOneLocalFlags(
        id: String,
        unread: Boolean,
        archived: Boolean,
        locallyDeleted: Boolean,
        seenPending: Boolean,
    )

    @Transaction
    suspend fun updateLocalFlags(rows: List<LocalMailWrite>) {
        for (row in rows) {
            updateOneLocalFlags(
                row.id,
                row.unread,
                row.archived,
                row.locallyDeleted,
                row.seenPending,
            )
        }
    }

    @Query(
        """
        SELECT * FROM folder_sync_cursors
        WHERE accountId = :accountId AND remoteFolder = :remoteFolder
        LIMIT 1
        """,
    )
    suspend fun cursor(accountId: String, remoteFolder: String): FolderSyncCursorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCursor(cursor: FolderSyncCursorEntity)

    /** 只标完成，不改最高 UID。没拉到的夹因此不会被当成还要补 30 天。 */
    @Query(
        """
        UPDATE folder_sync_cursors
        SET historySyncDone = 1
        WHERE accountId IN (:accountIds) AND historySyncDone = 0
        """,
    )
    suspend fun markHistoryDone(accountIds: List<String>)

    @Query("SELECT * FROM mail_headers WHERE id = :id LIMIT 1")
    suspend fun findHeader(id: String): MailHeaderEntity?

    @Query(
        """
        SELECT * FROM mail_headers
        WHERE accountId = :accountId AND remoteFolder = :remoteFolder
        """,
    )
    suspend fun headersInFolder(accountId: String, remoteFolder: String): List<MailHeaderEntity>

    @Query(
        """
        DELETE FROM mail_headers
        WHERE accountId = :accountId AND remoteFolder = :remoteFolder
        """,
    )
    suspend fun deleteFolderHeaders(accountId: String, remoteFolder: String)

    @Transaction
    suspend fun replaceFolderHeaders(
        accountId: String,
        remoteFolder: String,
        rows: List<MailHeaderEntity>,
    ) {
        deleteFolderHeaders(accountId, remoteFolder)
        upsertHeadersPreservingLocal(rows)
    }

    @Query(
        """
        SELECT * FROM mail_headers
        WHERE accountId = :accountId AND seenPending = 1
        """,
    )
    suspend fun pendingSeen(accountId: String): List<MailHeaderEntity>

    @Query("UPDATE mail_headers SET seenPending = 0 WHERE id IN (:ids)")
    suspend fun clearSeenPending(ids: List<String>)

    @Query("SELECT * FROM folder_sync_cursors WHERE accountId = :accountId")
    suspend fun cursorsFor(accountId: String): List<FolderSyncCursorEntity>

    @Query("DELETE FROM mail_headers WHERE accountId IN (:accountIds)")
    suspend fun deleteHeaders(accountIds: List<String>)

    @Query(
        """
        UPDATE mail_headers
        SET bodyRelativePath = :relativePath, bodyProcessedAt = :processedAt, preview = :preview
        WHERE id = :id
        """,
    )
    suspend fun markBodyProcessed(id: String, relativePath: String, processedAt: Long, preview: String)

    @Transaction
    suspend fun markBodiesProcessed(updates: List<BodyProcessedUpdate>) {
        for (item in updates) {
            markBodyProcessed(item.id, item.relativePath, item.processedAt, item.preview)
        }
    }

    @Query(
        """
        UPDATE mail_headers
        SET bodyRelativePath = '', bodyProcessedAt = NULL, preview = ''
        WHERE id = :id
        """,
    )
    suspend fun clearBody(id: String)

    @Query(
        """
        UPDATE mail_headers
        SET bodyRelativePath = '', bodyProcessedAt = NULL, preview = ''
        """,
    )
    suspend fun clearAllBodies()

    @Query(
        """
        SELECT id, accountId, remoteFolder, uid FROM mail_headers
        WHERE bodyProcessedAt IS NULL AND locallyDeleted = 0
        ORDER BY timeMillis DESC
        LIMIT :limit
        """,
    )
    suspend fun unprocessedRefs(limit: Int): List<UnprocessedMailRef>

    @Query("DELETE FROM folder_sync_cursors WHERE accountId IN (:accountIds)")
    suspend fun deleteCursors(accountIds: List<String>)

    @Transaction
    suspend fun deleteAccounts(accountIds: List<String>) {
        deleteHeaders(accountIds)
        deleteCursors(accountIds)
    }

    @Query("SELECT * FROM mail_headers WHERE id IN (:ids)")
    suspend fun findHeaders(ids: List<String>): List<MailHeaderEntity>

    @Query(
        """
        SELECT * FROM mail_headers
        WHERE remoteFolder = :inboxFolder
          AND locallyDeleted = 0
          AND classificationState = :unclassifiedState
          AND typeName IS NULL
          AND bodyProcessedAt IS NOT NULL
          AND bodyRelativePath != ''
        ORDER BY timeMillis DESC
        LIMIT :limit
        """,
    )
    suspend fun unclassifiedInboxHeaders(
        inboxFolder: String,
        unclassifiedState: Int,
        limit: Int,
    ): List<MailHeaderEntity>

    @Query(
        """
        SELECT * FROM (
            SELECT * FROM mail_headers
            WHERE remoteFolder = :inboxFolder AND locallyDeleted = 0
            ORDER BY timeMillis DESC
            LIMIT :windowLimit
        )
        WHERE classificationState = :unclassifiedState
          AND typeName IS NULL
          AND bodyProcessedAt IS NOT NULL
          AND bodyRelativePath != ''
        ORDER BY timeMillis DESC
        """,
    )
    suspend fun unclassifiedInboxHeadersInWindow(
        inboxFolder: String,
        unclassifiedState: Int,
        windowLimit: Int,
    ): List<MailHeaderEntity>

    @Query(
        """
        SELECT * FROM mail_headers
        WHERE remoteFolder = :inboxFolder AND locallyDeleted = 0
        ORDER BY timeMillis DESC
        LIMIT :limit
        """,
    )
    suspend fun recentInboxHeaders(
        inboxFolder: String,
        limit: Int,
    ): List<MailHeaderEntity>

    @Query(
        """
        SELECT * FROM (
            SELECT * FROM mail_headers
            WHERE remoteFolder = :inboxFolder AND locallyDeleted = 0
            ORDER BY timeMillis DESC
            LIMIT :windowLimit
        )
        WHERE typeName IS NOT NULL
          AND tagNamesCsv = ''
          AND bodyProcessedAt IS NOT NULL
          AND bodyRelativePath != ''
        ORDER BY timeMillis DESC
        """,
    )
    suspend fun untaggedClassifiedInboxHeaders(
        inboxFolder: String,
        windowLimit: Int,
    ): List<MailHeaderEntity>

    @Query(
        """
        UPDATE mail_headers
        SET tagNamesCsv = :tagNamesCsv
        WHERE id = :id AND tagNamesCsv = '' AND locallyDeleted = 0
        """,
    )
    suspend fun updateEmptyMailTags(id: String, tagNamesCsv: String): Int

    @Transaction
    suspend fun commitBackfillTags(
        id: String,
        tagNamesCsv: String,
        tagWords: List<TagWordEntity>,
    ): Boolean {
        val updated = updateEmptyMailTags(id, tagNamesCsv)
        if (updated <= 0) return false
        if (tagWords.isNotEmpty()) upsertTagWords(tagWords)
        return true
    }

    @Query(
        """
        SELECT * FROM (
            SELECT * FROM mail_headers
            WHERE remoteFolder = :inboxFolder AND locallyDeleted = 0
            ORDER BY timeMillis DESC
            LIMIT :windowLimit
        )
        WHERE typeName IS NOT NULL
          AND bodyProcessedAt IS NOT NULL
          AND bodyRelativePath != ''
        ORDER BY timeMillis DESC
        """,
    )
    suspend fun classifiedInboxHeadersInWindow(
        inboxFolder: String,
        windowLimit: Int,
    ): List<MailHeaderEntity>

    @Query(
        """
        UPDATE mail_headers
        SET tagNamesCsv = :tagNamesCsv
        WHERE id = :id AND locallyDeleted = 0
        """,
    )
    suspend fun updateActiveMailTags(id: String, tagNamesCsv: String): Int

    @Transaction
    suspend fun commitRetagMail(
        id: String,
        tagNamesCsv: String,
        tagWords: List<TagWordEntity>,
    ): Boolean {
        val updated = updateActiveMailTags(id, tagNamesCsv)
        if (updated <= 0) return false
        if (tagWords.isNotEmpty()) upsertTagWords(tagWords)
        return true
    }

    @Transaction
    suspend fun commitTagPoolMerge(
        upserts: List<TagWordEntity>,
        deletes: List<String>,
        mailTagUpdates: List<Pair<String, String>>,
    ) {
        if (deletes.isNotEmpty()) deleteTagWords(deletes)
        if (upserts.isNotEmpty()) upsertTagWords(upserts)
        for ((id, csv) in mailTagUpdates) {
            updateMailTags(id, csv)
        }
    }

    @Query(
        """
        UPDATE mail_headers
        SET typeName = :typeName, tagNamesCsv = :tagNamesCsv, classificationState = :classificationState
        WHERE id = :id
          AND classificationState = :expectedState
          AND typeName IS NULL
          AND locallyDeleted = 0
        """,
    )
    suspend fun updateModelClassification(
        id: String,
        typeName: String,
        tagNamesCsv: String,
        classificationState: Int,
        expectedState: Int,
    ): Int

    @Transaction
    suspend fun commitModelClassification(
        id: String,
        typeName: String,
        tagNamesCsv: String,
        classificationState: Int,
        expectedState: Int,
        tagWords: List<TagWordEntity>,
    ): Boolean {
        val updated = updateModelClassification(
            id = id,
            typeName = typeName,
            tagNamesCsv = tagNamesCsv,
            classificationState = classificationState,
            expectedState = expectedState,
        )
        if (updated <= 0) return false
        if (tagWords.isNotEmpty()) upsertTagWords(tagWords)
        return true
    }

    @Query(
        """
        UPDATE mail_headers
        SET typeName = :typeName, classificationState = :classificationState
        WHERE id IN (:ids)
        """,
    )
    suspend fun updateMailTypes(ids: List<String>, typeName: String, classificationState: Int)

    @Query("UPDATE mail_headers SET tagNamesCsv = :tagNamesCsv WHERE id = :id")
    suspend fun updateMailTags(id: String, tagNamesCsv: String)

    @Query("SELECT id, tagNamesCsv FROM mail_headers WHERE tagNamesCsv != ''")
    suspend fun taggedHeaders(): List<MailTagRef>

    @Query("SELECT * FROM tag_words ORDER BY lastUsedAt DESC, normalizedName ASC")
    fun observeTagWords(): Flow<List<TagWordEntity>>

    @Query("SELECT * FROM tag_words ORDER BY lastUsedAt DESC, normalizedName ASC")
    suspend fun allTagWords(): List<TagWordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTagWord(word: TagWordEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTagWords(words: List<TagWordEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTagWordsIgnore(words: List<TagWordEntity>)

    @Query("DELETE FROM tag_words WHERE normalizedName = :normalizedName")
    suspend fun deleteTagWord(normalizedName: String)

    @Query("DELETE FROM tag_words WHERE normalizedName IN (:normalizedNames)")
    suspend fun deleteTagWords(normalizedNames: List<String>)

    @Query("SELECT value FROM app_meta WHERE key = :key LIMIT 1")
    suspend fun metaValue(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMeta(meta: AppMetaEntity)

    @Transaction
    suspend fun seedStarterTagsIfNeeded(metaKey: String, starter: List<TagWordEntity>) {
        if (metaValue(metaKey) != null) return
        if (starter.isNotEmpty()) insertTagWordsIgnore(starter)
        putMeta(AppMetaEntity(metaKey, "1"))
    }

    @Transaction
    suspend fun applyTagCatalogDiff(
        upserts: List<TagWordEntity>,
        deletes: List<String>,
    ) {
        if (deletes.isNotEmpty()) deleteTagWords(deletes)
        if (upserts.isNotEmpty()) upsertTagWords(upserts)
    }

    @Transaction
    suspend fun commitManualTagUsage(
        tagWord: TagWordEntity?,
        mailTagUpdates: List<Pair<String, String>>,
    ) {
        if (tagWord != null) upsertTagWord(tagWord)
        for ((id, csv) in mailTagUpdates) {
            updateMailTags(id, csv)
        }
    }

    @Transaction
    suspend fun deleteTagAndStripFromMails(
        normalizedName: String,
        mailTagUpdates: List<Pair<String, String>>,
    ) {
        deleteTagWord(normalizedName)
        for ((id, csv) in mailTagUpdates) {
            updateMailTags(id, csv)
        }
    }
}
