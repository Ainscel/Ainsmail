package com.ainscel.ainsmail.data.mail

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MailHeaderEntity::class,
        FolderSyncCursorEntity::class,
        TagWordEntity::class,
        AppMetaEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class MailDatabase : RoomDatabase() {
    abstract fun mailDao(): MailDao

    companion object {
        @Volatile
        private var instance: MailDatabase? = null

        fun get(context: Context): MailDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MailDatabase::class.java,
                    "ainsmail-mail.db",
                ).addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                ).build().also { instance = it }
            }
        }
    }
}

/**
 * 加上本机删除标记。旧行若把服务器夹改成了废件箱，改回主键里的夹名。
 * 账号 id 是 UUID，主键是 `账号:夹名:UID`。
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE mail_headers ADD COLUMN locallyDeleted INTEGER NOT NULL DEFAULT 0",
        )
        val repairs = ArrayList<Pair<String, String>>()
        db.query("SELECT id, remoteFolder FROM mail_headers").use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow("id")
            val folderIndex = cursor.getColumnIndexOrThrow("remoteFolder")
            while (cursor.moveToNext()) {
                val id = cursor.getString(idIndex)
                val stored = cursor.getString(folderIndex)
                val serverFolder = serverFolderInMailId(id) ?: continue
                if (serverFolder != stored) repairs += id to serverFolder
            }
        }
        for ((id, serverFolder) in repairs) {
            db.execSQL(
                "UPDATE mail_headers SET remoteFolder = ?, locallyDeleted = 1 WHERE id = ?",
                arrayOf(serverFolder, id),
            )
        }
    }
}

/** 信封补上 Message-ID，并记下尚未回写的已读。旧行这两列都是空。 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN messageId TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN seenPending INTEGER NOT NULL DEFAULT 0")
    }
}

/** 正文只记路径、处理时间和列表预览。旧行都还没洗过。 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN bodyRelativePath TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN bodyProcessedAt INTEGER")
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN preview TEXT NOT NULL DEFAULT ''")
    }
}

/** 补分类状态列，新建全局标签池表与初始化元数据表。 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE mail_headers ADD COLUMN classificationState INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tag_words (
                normalizedName TEXT NOT NULL PRIMARY KEY,
                name TEXT NOT NULL,
                typeName TEXT NOT NULL,
                poolName TEXT NOT NULL,
                lastUsedAt INTEGER NOT NULL,
                pendingCount INTEGER NOT NULL,
                avgIntervalMs INTEGER
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_meta (
                key TEXT NOT NULL PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }
}
