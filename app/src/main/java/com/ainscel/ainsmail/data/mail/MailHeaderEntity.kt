package com.ainscel.ainsmail.data.mail

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.RemoteFolder
import com.ainscel.ainsmail.model.TagPool
import com.ainscel.ainsmail.model.TagWord
import com.ainscel.ainsmail.model.normalizeTagKey
import com.ainscel.ainsmail.model.sanitizeTagName

const val CLASSIFICATION_NONE = 0
const val CLASSIFICATION_MODEL = 1
const val CLASSIFICATION_MANUAL = 2

private const val TAG_SEPARATOR = '\u001f'

/**
 * 邮件头与本机标记。正文不进库，只记路径、处理时间和列表预览。
 */
@Entity(
    tableName = "mail_headers",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["accountId", "remoteFolder", "uid"], unique = true),
        Index(value = ["timeMillis"]),
    ],
)
data class MailHeaderEntity(
    val id: String,
    val accountId: String,
    val remoteFolder: String,
    val uid: Long,
    val uidValidity: Long,
    val fromName: String,
    val fromAddress: String,
    val toCsv: String,
    val ccCsv: String,
    val subject: String,
    val timeMillis: Long,
    val unread: Boolean,
    val hasAttachment: Boolean,
    val archived: Boolean,
    /** 本机删除。remoteFolder 始终是服务器夹。 */
    val locallyDeleted: Boolean = false,
    val typeName: String? = null,
    val tagNamesCsv: String = "",
    /** 信封里的 Message-ID。UIDVALIDITY 变了以后用来把本机标记套回新 UID。 */
    val messageId: String = "",
    /** 本机已读还没写成服务器的 \\Seen。同步冲突时不能覆盖。 */
    val seenPending: Boolean = false,
    /** 相对 files 目录的正文目录。空字符串表示文件还没写好。 */
    @ColumnInfo(defaultValue = "''")
    val bodyRelativePath: String = "",
    /** 正文清洗完成的时间。空表示还没处理。 */
    val bodyProcessedAt: Long? = null,
    /** Markdown 纯文本开头。洗完前是空，不从信头回填。 */
    @ColumnInfo(defaultValue = "''")
    val preview: String = "",
    /** 分类状态：0 未分类，1 模型已分类，2 用户手动定类。非 0 时不再请求模型。 */
    @ColumnInfo(defaultValue = "0")
    val classificationState: Int = CLASSIFICATION_NONE,
)

@Entity(
    tableName = "folder_sync_cursors",
    primaryKeys = ["accountId", "remoteFolder"],
)
data class FolderSyncCursorEntity(
    val accountId: String,
    val remoteFolder: String,
    val folderPath: String,
    val uidValidity: Long,
    val highestUid: Long,
    /** 该账号该夹的 7 天首拉是否完成。 */
    val recentSyncDone: Boolean,
    /** 该账号该夹的历史补齐是否完成（或因全局 50 封上限提前停）。 */
    val historySyncDone: Boolean,
)

/**
 * 全局标签词表。主键是忽略大小写的规范键，由数据库直接保证「一词只属一类一池」。
 */
@Entity(
    tableName = "tag_words",
    primaryKeys = ["normalizedName"],
)
data class TagWordEntity(
    val normalizedName: String,
    val name: String,
    val typeName: String,
    val poolName: String,
    val lastUsedAt: Long,
    val pendingCount: Int,
    val avgIntervalMs: Long?,
)

/** 轻量库级元数据（如首次安装起点标签是否已初始化）。 */
@Entity(
    tableName = "app_meta",
    primaryKeys = ["key"],
)
data class AppMetaEntity(
    val key: String,
    val value: String,
)

fun decodeTagNames(csv: String): List<String> {
    if (csv.isBlank()) return emptyList()
    return csv.split(TAG_SEPARATOR).filter { it.isNotBlank() }
}

fun encodeTagNames(tags: List<String>): String {
    if (tags.isEmpty()) return ""
    val seen = HashSet<String>(tags.size)
    val cleaned = ArrayList<String>(tags.size)
    for (raw in tags) {
        val trimmed = sanitizeTagName(raw)
        val key = normalizeTagKey(trimmed)
        if (key.isEmpty() || !seen.add(key)) continue
        cleaned.add(trimmed)
    }
    return cleaned.joinToString(TAG_SEPARATOR.toString())
}

fun TagWord.toEntity(): TagWordEntity = TagWordEntity(
    normalizedName = normalizeTagKey(name),
    name = sanitizeTagName(name),
    typeName = type.name,
    poolName = pool.name,
    lastUsedAt = lastUsedAt,
    pendingCount = pendingCount,
    avgIntervalMs = avgIntervalMs,
)

fun TagWordEntity.toTagWord(): TagWord? {
    val type = runCatching { MailType.valueOf(typeName) }.getOrNull() ?: return null
    val pool = runCatching { TagPool.valueOf(poolName) }.getOrNull() ?: return null
    if (name.isBlank()) return null
    return TagWord(
        name = name,
        type = type,
        pool = pool,
        lastUsedAt = lastUsedAt,
        pendingCount = pendingCount,
        avgIntervalMs = avgIntervalMs,
    )
}

/** 夹名对不上枚举时返回空，避免一行坏数据停掉整表订阅。 */
fun MailHeaderEntity.toMail(): Mail? {
    val folder = runCatching { RemoteFolder.valueOf(remoteFolder) }.getOrNull() ?: return null
    return Mail(
        id = id,
        accountId = accountId,
        remoteFolder = folder,
        archived = archived,
        locallyDeleted = locallyDeleted,
        fromName = fromName.ifBlank { fromAddress.substringBefore('@').ifBlank { fromAddress } },
        subject = subject,
        preview = preview,
        body = "",
        timeMillis = timeMillis,
        unread = unread,
        type = typeName?.let { runCatching { MailType.valueOf(it) }.getOrNull() },
        bodyReady = bodyProcessedAt != null,
        tagNames = decodeTagNames(tagNamesCsv),
    )
}
