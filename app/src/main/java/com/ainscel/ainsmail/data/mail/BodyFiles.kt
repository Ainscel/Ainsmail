package com.ainscel.ainsmail.data.mail

import java.io.File

const val BODY_HTML_NAME = "body.html"
const val BODY_MARKDOWN_NAME = "body.md"

/** 读出来的安全 HTML。[allowsImages] 表示已带外链图；[hasBlockedImages] 表示仍有被拦截的 https 外链图占位。 */
data class StoredHtml(
    val html: String,
    val allowsImages: Boolean,
    val hasBlockedImages: Boolean = false,
)

/** 邮件 id 含冒号。目录名换成下划线，真正路径以库里记下的为准。 */
fun bodyRelativeDir(accountId: String, folder: String, mailId: String): String {
    val safeId = mailId.replace(':', '_')
    return "mail/$accountId/$folder/$safeId"
}

/**
 * 正文文件。先写到旁边的临时目录，两份都成功再换上，失败时原来的文件还在。
 */
class BodyFiles(private val filesDir: File) {
    fun write(relativeDir: String, html: String, markdown: String) {
        val dest = directory(relativeDir)
        val staging = File(dest.parentFile, dest.name + ".staging")
        val backup = File(dest.parentFile, dest.name + ".backup")
        if (staging.exists()) staging.deleteRecursively()
        if (!staging.mkdirs()) error("mkdir ${staging.name}")
        try {
            File(staging, BODY_HTML_NAME).writeText(html)
            File(staging, BODY_MARKDOWN_NAME).writeText(markdown)
            if (backup.exists()) backup.deleteRecursively()
            if (dest.exists() && !dest.renameTo(backup)) {
                error("backup ${dest.name}")
            }
            if (!staging.renameTo(dest)) {
                if (backup.exists()) backup.renameTo(dest)
                error("replace ${dest.name}")
            }
            if (backup.exists()) backup.deleteRecursively()
        } catch (error: Exception) {
            if (staging.exists()) staging.deleteRecursively()
            throw error
        }
    }

    fun readMarkdown(relativeDir: String): String? {
        val file = File(directory(relativeDir), BODY_MARKDOWN_NAME)
        if (!file.isFile) return null
        return file.readText()
    }

    fun readHtml(relativeDir: String): StoredHtml? {
        val file = File(directory(relativeDir), BODY_HTML_NAME)
        if (!file.isFile) return null
        val html = file.readText()
        return StoredHtml(
            html = html,
            allowsImages = htmlAllowsImages(html),
            hasBlockedImages = htmlHasBlockedImages(html),
        )
    }

    /** 删掉全部正文目录。账号和信头不在这里。 */
    fun deleteAll() {
        File(filesDir, "mail").deleteRecursively()
    }

    fun deleteAccount(accountId: String) {
        if (!safeSegment(accountId)) return
        File(filesDir, "mail/$accountId").deleteRecursively()
    }

    fun deleteDir(relativeDir: String) {
        val dir = directory(relativeDir)
        if (dir.exists()) dir.deleteRecursively()
    }

    fun deleteFolder(accountId: String, folder: String) {
        if (!safeSegment(accountId) || !safeSegment(folder)) return
        File(filesDir, "mail/$accountId/$folder").deleteRecursively()
    }

    private fun directory(relativeDir: String): File {
        require(relativeDir.isNotBlank() && ".." !in relativeDir && !relativeDir.startsWith("/") && !relativeDir.startsWith("\\")) {
            "bad body path"
        }
        return File(filesDir, relativeDir)
    }
}

/** 只认真正的 img 标签。正文里的「<img」字样会被转义，不会命中。 */
internal fun htmlAllowsImages(html: String): Boolean {
    var index = 0
    while (index < html.length) {
        val found = html.indexOf("<img", index, ignoreCase = true)
        if (found < 0) return false
        val next = html.getOrNull(found + 4)
        if (next == null || next.isWhitespace() || next == '/' || next == '>') return true
        index = found + 4
    }
    return false
}

/** 只有清洗器替换 https 外链图时写入的占位标记，纯文本邮件不会命中。 */
internal fun htmlHasBlockedImages(html: String): Boolean =
    html.contains("""$BLOCKED_IMAGE_ATTR="1"""")

private fun safeSegment(value: String): Boolean {
    if (value.isBlank()) return false
    return ".." !in value && '/' !in value && '\\' !in value && ':' !in value
}
