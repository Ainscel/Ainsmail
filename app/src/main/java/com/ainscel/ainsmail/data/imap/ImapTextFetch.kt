package com.ainscel.ainsmail.data.imap

import jakarta.mail.Folder
import jakarta.mail.FolderNotFoundException
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Store
import jakarta.mail.UIDFolder
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.MimeUtility
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.Reader
import java.nio.charset.Charset
import org.eclipse.angus.mail.iap.Response
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.eclipse.angus.mail.imap.protocol.BODY
import org.eclipse.angus.mail.imap.protocol.BODYSTRUCTURE
import org.eclipse.angus.mail.imap.protocol.FetchResponse
import org.eclipse.angus.mail.imap.protocol.UID

/** 一封信的文本部分。附件不在这里。 */
sealed interface TextBodyFetch {
    data class Found(val html: String?, val plain: String?) : TextBodyFetch
    data object Missing : TextBodyFetch
    data object NeedsReauth : TextBodyFetch
    data class Failed(val reason: String) : TextBodyFetch
}

/** 同夹批量拉取结果。罕见复杂嵌套或未命中批量响应的 UID 留在 [Ok.fallbackUids] 走单封兜底。 */
sealed interface BatchTextFetch {
    data class Ok(
        val results: Map<Long, TextBodyFetch>,
        val fallbackUids: List<Long>,
    ) : BatchTextFetch

    data object NeedsReauth : BatchTextFetch
    data class Failed(val reason: String) : BatchTextFetch
}

internal data class MimePartNode(
    val type: String,
    val subtype: String,
    val isMulti: Boolean,
    val isNested: Boolean,
    val isAttachment: Boolean,
    val encoding: String?,
    val charset: String?,
    val children: List<MimePartNode> = emptyList(),
)

internal data class SelectedTextPart(
    val section: String,
    val isHtml: Boolean,
    val encoding: String?,
    val charset: String?,
)

internal sealed interface PartPlan {
    data class Target(val part: SelectedTextPart) : PartPlan
    data object Empty : PartPlan
    data object Fallback : PartPlan
}

private const val MAX_TEXT_CHARS = 500_000
private const val MAX_BATCH_BODY_BYTES = 524_288
private const val READ_CHUNK_CHARS = 8_192
private const val MAX_PART_DEPTH = 8

/**
 * 单账号单协程复用的只读 IMAP 文件夹会话。
 * - 同夹多封邮件通过 [fetchBatch] 下发批量 `UID FETCH`：1 次往返拿齐所有 BODYSTRUCTURE，
 *   纯内存选出唯一目标段（有 HTML 就跳过 text/plain），再按段号分组用 1～2 条批量
 *   `UID FETCH uid1,uid2,... (UID BODY.PEEK[section]<0.524288>)` 一次性流式灌回正文。
 * - 单封优先请求与罕见复杂嵌套走 [fetch]，同样先纯内存选段，不再重复下载无用的 text/plain。
 */
class ImapTextFolderSession : Closeable {
    private var openStore: Store? = null
    private var openPath: String? = null
    private var openFolder: Folder? = null

    fun fetchBatch(store: Store, folderPath: String, uids: List<Long>): BatchTextFetch {
        val uniqueUids = uids.filter { it > 0L }.distinct()
        if (uniqueUids.isEmpty()) {
            return BatchTextFetch.Ok(emptyMap(), emptyList())
        }
        return try {
            val reused = openStore === store && openPath == folderPath && openFolder?.isOpen == true
            val folder = ensureOpen(store, folderPath)
            if (folder == null) {
                val missing = LinkedHashMap<Long, TextBodyFetch>(uniqueUids.size)
                for (uid in uniqueUids) missing[uid] = TextBodyFetch.Missing
                return BatchTextFetch.Ok(missing, emptyList())
            }
            val imapFolder = folder as? IMAPFolder
                ?: return BatchTextFetch.Ok(emptyMap(), uniqueUids)

            // RTT #1：一次性拉齐整批 UID 的 BODYSTRUCTURE。
            val structures = fetchBodyStructures(imapFolder, uniqueUids).toMutableMap()

            // 若文件夹是复用的只读会话，刚到的新 UID 可能不在旧 EXAMINE 视图里；重开一次补查缺失 UID。
            if (reused && structures.size < uniqueUids.size) {
                val missingUids = uniqueUids.filter { it !in structures }
                if (missingUids.isNotEmpty()) {
                    close()
                    val fresh = ensureOpen(store, folderPath) as? IMAPFolder
                    if (fresh != null) {
                        structures.putAll(fetchBodyStructures(fresh, missingUids))
                    }
                }
            }

            val activeFolder = openFolder as? IMAPFolder
                ?: return BatchTextFetch.Ok(emptyMap(), uniqueUids)

            val results = LinkedHashMap<Long, TextBodyFetch>(uniqueUids.size)
            val fallbackUids = ArrayList<Long>()
            val bySection = LinkedHashMap<String, MutableList<Pair<Long, SelectedTextPart>>>()

            for (uid in uniqueUids) {
                val bs = structures[uid]
                if (bs == null) {
                    results[uid] = TextBodyFetch.Missing
                    continue
                }
                when (val plan = planMimeTree(bs.toNode())) {
                    PartPlan.Empty -> results[uid] = TextBodyFetch.Found(html = null, plain = null)
                    PartPlan.Fallback -> fallbackUids.add(uid)
                    is PartPlan.Target -> {
                        bySection.getOrPut(plan.part.section) { ArrayList() }.add(uid to plan.part)
                    }
                }
            }

            // RTT #2..K：按段号分组（通常只有 "1"、"2"、"1.2" 一到两种）批量拉取正文段。
            for ((section, group) in bySection) {
                val groupUids = group.map { it.first }
                val rawByUid = fetchSectionBatch(activeFolder, groupUids, section)
                for ((uid, target) in group) {
                    val rawBytes = rawByUid[uid]
                    if (rawBytes == null) {
                        fallbackUids.add(uid)
                        continue
                    }
                    val decoded = decodeTransferText(
                        rawBytes = rawBytes,
                        encoding = target.encoding,
                        charsetName = target.charset,
                        limit = MAX_TEXT_CHARS,
                    )
                    results[uid] = if (target.isHtml) {
                        TextBodyFetch.Found(html = decoded, plain = null)
                    } else {
                        TextBodyFetch.Found(html = null, plain = decoded)
                    }
                }
            }

            BatchTextFetch.Ok(results = results, fallbackUids = fallbackUids)
        } catch (error: Exception) {
            close()
            val message = error.message.orEmpty()
            if (isAuthFailure(error)) {
                BatchTextFetch.NeedsReauth
            } else {
                BatchTextFetch.Failed(error.javaClass.simpleName + ": " + message.take(120))
            }
        }
    }

    /**
     * 单封拉取（用户点开优先请求 / 强制重洗图片 / 罕见复杂嵌套兜底）。
     * 先纯内存扫完结构树选出唯一目标段（有 HTML 则不下载 text/plain），再只读这一段。
     */
    fun fetch(store: Store, folderPath: String, uid: Long): TextBodyFetch {
        return try {
            val reused = openStore === store && openPath == folderPath && openFolder?.isOpen == true
            val folder = ensureOpen(store, folderPath) ?: return TextBodyFetch.Missing
            val uidFolder = folder as? UIDFolder ?: return TextBodyFetch.Missing
            var message = uidFolder.getMessageByUID(uid)
            if (message == null && reused) {
                close()
                val fresh = ensureOpen(store, folderPath) ?: return TextBodyFetch.Missing
                val freshUidFolder = fresh as? UIDFolder ?: return TextBodyFetch.Missing
                message = freshUidFolder.getMessageByUID(uid)
            }
            if (message == null) return TextBodyFetch.Missing
            (message as? IMAPMessage)?.setPeek(true)
            val chosen = ChosenParts()
            selectParts(message, chosen, depth = 0)
            val htmlPart = chosen.html
            if (htmlPart != null) {
                TextBodyFetch.Found(html = readLimited(htmlPart), plain = null)
            } else {
                val plainPart = chosen.plain
                TextBodyFetch.Found(html = null, plain = plainPart?.let { readLimited(it) })
            }
        } catch (error: Exception) {
            close()
            val message = error.message.orEmpty()
            if (isAuthFailure(error)) {
                TextBodyFetch.NeedsReauth
            } else {
                TextBodyFetch.Failed(error.javaClass.simpleName + ": " + message.take(120))
            }
        }
    }

    override fun close() {
        val folder = openFolder
        openFolder = null
        openPath = null
        openStore = null
        if (folder != null) {
            runCatching {
                if (folder.isOpen) folder.close(false)
            }
        }
    }

    private fun ensureOpen(store: Store, folderPath: String): Folder? {
        val current = openFolder
        if (openStore === store && openPath == folderPath && current != null && current.isOpen && store.isConnected) {
            return current
        }
        close()
        val folder = store.getFolder(folderPath)
        return try {
            folder.open(Folder.READ_ONLY)
            openStore = store
            openPath = folderPath
            openFolder = folder
            folder
        } catch (_: FolderNotFoundException) {
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fetchBodyStructures(
        folder: IMAPFolder,
        uids: List<Long>,
    ): Map<Long, BODYSTRUCTURE> {
        val uidSeq = uids.joinToString(",")
        return folder.doCommand { protocol ->
            val responses = protocol.command("UID FETCH $uidSeq (UID BODYSTRUCTURE)", null)
            protocol.notifyResponseHandlers(responses)
            checkCommandOk(protocol, responses)
            val map = LinkedHashMap<Long, BODYSTRUCTURE>(uids.size)
            for (resp in responses) {
                val fetch = resp as? FetchResponse ?: continue
                val uid = fetch.getItem(UID::class.java)?.uid ?: continue
                val bs = fetch.getItem(BODYSTRUCTURE::class.java) ?: continue
                if (uid > 0L) map[uid] = bs
            }
            map
        } as Map<Long, BODYSTRUCTURE>
    }

    @Suppress("UNCHECKED_CAST")
    private fun fetchSectionBatch(
        folder: IMAPFolder,
        uids: List<Long>,
        section: String,
    ): Map<Long, ByteArray> {
        val uidSeq = uids.joinToString(",")
        val item = "BODY.PEEK[$section]<0.$MAX_BATCH_BODY_BYTES>"
        return folder.doCommand { protocol ->
            val responses = protocol.command("UID FETCH $uidSeq (UID $item)", null)
            protocol.notifyResponseHandlers(responses)
            checkCommandOk(protocol, responses)
            val map = LinkedHashMap<Long, ByteArray>(uids.size)
            for (resp in responses) {
                val fetch = resp as? FetchResponse ?: continue
                val uid = fetch.getItem(UID::class.java)?.uid ?: continue
                val body = fetch.getItem(BODY::class.java) ?: continue
                val bytes = body.byteArray?.newBytes ?: continue
                if (uid > 0L) map[uid] = bytes
            }
            map
        } as Map<Long, ByteArray>
    }

    private fun checkCommandOk(
        protocol: org.eclipse.angus.mail.imap.protocol.IMAPProtocol,
        responses: Array<Response>,
    ) {
        if (responses.isEmpty()) return
        val last = responses[responses.size - 1]
        if (!last.isOK()) protocol.handleResult(last)
    }
}

private class ChosenParts {
    var html: Part? = null
    var plain: Part? = null
}

/** 纯结构遍历选段：找到第一个非附件 text/html 立刻停，绝不下载多余的 text/plain。 */
private fun selectParts(part: Part, chosen: ChosenParts, depth: Int) {
    if (depth > MAX_PART_DEPTH || chosen.html != null) return
    if (isAttachment(part)) return
    val type = runCatching { part.contentType }.getOrNull().orEmpty().lowercase()
    when {
        type.startsWith("text/html") -> chosen.html = part
        type.startsWith("text/plain") && chosen.plain == null -> chosen.plain = part
        type.startsWith("multipart/") -> {
            val multipart = part.content as? Multipart ?: return
            for (index in 0 until multipart.count) {
                selectParts(multipart.getBodyPart(index), chosen, depth + 1)
                if (chosen.html != null) return
            }
        }
        type.startsWith("message/rfc822") -> {
            val nested = part.content as? Part ?: return
            selectParts(nested, chosen, depth + 1)
        }
    }
}

internal fun BODYSTRUCTURE.toNode(depth: Int = 0): MimePartNode {
    val multi = isMulti()
    val nested = isNested()
    val disp = disposition.orEmpty().lowercase()
    val hasFileName = !dParams?.get("filename").isNullOrBlank() || !cParams?.get("name").isNullOrBlank()
    val attachment = !multi && (disp == Part.ATTACHMENT || hasFileName)
    val childNodes = if (depth < MAX_PART_DEPTH && (multi || nested)) {
        bodies?.map { it.toNode(depth + 1) }.orEmpty()
    } else {
        emptyList()
    }
    return MimePartNode(
        type = type.orEmpty().lowercase(),
        subtype = subtype.orEmpty().lowercase(),
        isMulti = multi,
        isNested = nested,
        isAttachment = attachment,
        encoding = encoding,
        charset = cParams?.get("charset"),
        children = childNodes,
    )
}

/**
 * 按 RFC 3501 段号规则纯内存规划唯一要拉取的正文段：
 * - 单段邮件：段号为 "1"。
 * - multipart 邮件：子段依次编号 "1", "2", ..., 嵌套则为 "1.1", "1.2"。
 * - 优先取第一个非附件 text/html；全树无 HTML 才退而取第一个非附件 text/plain。
 * - 遇到 message/rfc822 嵌套且外部没找到 HTML 时返回 [PartPlan.Fallback]，交由单封路径稳妥解析。
 */
internal fun planMimeTree(root: MimePartNode): PartPlan {
    var html: SelectedTextPart? = null
    var plain: SelectedTextPart? = null
    var sawNested = false

    fun walk(node: MimePartNode, section: String?, depth: Int) {
        if (depth > MAX_PART_DEPTH || html != null) return
        if (node.isAttachment) return
        if (node.isMulti) {
            node.children.forEachIndexed { index, child ->
                val childSection = if (section == null) "${index + 1}" else "$section.${index + 1}"
                walk(child, childSection, depth + 1)
                if (html != null) return
            }
            return
        }
        if (node.isNested) {
            sawNested = true
            return
        }
        val effectiveSection = section ?: "1"
        if (node.type == "text" && node.subtype == "html") {
            html = SelectedTextPart(
                section = effectiveSection,
                isHtml = true,
                encoding = node.encoding,
                charset = node.charset,
            )
        } else if (node.type == "text" && node.subtype == "plain" && plain == null) {
            plain = SelectedTextPart(
                section = effectiveSection,
                isHtml = false,
                encoding = node.encoding,
                charset = node.charset,
            )
        }
    }

    walk(root, section = null, depth = 0)
    html?.let { return PartPlan.Target(it) }
    if (sawNested) return PartPlan.Fallback
    plain?.let { return PartPlan.Target(it) }
    return PartPlan.Empty
}

/**
 * 解码单个 MIME 段的原始传输字节（支持 base64 / quoted-printable / 7bit / 8bit / binary）。
 * 若因 512KB 上限在编码尾端截断导致末尾解码异常，保留已解码出的全部文本，不丢整封信。
 */
internal fun decodeTransferText(
    rawBytes: ByteArray,
    encoding: String?,
    charsetName: String?,
    limit: Int = MAX_TEXT_CHARS,
): String {
    if (rawBytes.isEmpty() || limit <= 0) return ""
    val charset = resolveCharset(charsetName)
    val normalizedEncoding = encoding?.trim()?.lowercase().orEmpty()
    val effectiveBytes = if (normalizedEncoding == "base64") {
        trimIncompleteBase64(rawBytes)
    } else {
        rawBytes
    }
    if (effectiveBytes.isEmpty()) return ""
    val decodedStream = if (normalizedEncoding.isEmpty() ||
        normalizedEncoding == "7bit" ||
        normalizedEncoding == "8bit" ||
        normalizedEncoding == "binary"
    ) {
        ByteArrayInputStream(effectiveBytes)
    } else {
        runCatching {
            MimeUtility.decode(ByteArrayInputStream(effectiveBytes), normalizedEncoding)
        }.getOrElse { ByteArrayInputStream(effectiveBytes) }
    }
    return decodedStream.bufferedReader(charset).use { reader ->
        readLimitedCharsTolerant(reader, limit)
    }
}

/** 截断流若把 Base64 切在非 4 字符边界上，裁掉末尾 1～3 个悬空字符，避免解码器整块抛异常。 */
private fun trimIncompleteBase64(rawBytes: ByteArray): ByteArray {
    var validCount = 0
    for (b in rawBytes) {
        if (isBase64Byte(b)) validCount++
    }
    val extra = validCount % 4
    if (extra == 0) return rawBytes
    var drop = extra
    var end = rawBytes.size
    while (end > 0 && drop > 0) {
        end--
        if (isBase64Byte(rawBytes[end])) drop--
    }
    return rawBytes.copyOf(end)
}

private fun isBase64Byte(b: Byte): Boolean {
    val c = b.toInt() and 0xff
    return (c in 'A'.code..'Z'.code) ||
        (c in 'a'.code..'z'.code) ||
        (c in '0'.code..'9'.code) ||
        c == '+'.code ||
        c == '/'.code ||
        c == '='.code
}

/** 有文件名，或标明是附件的部分，整段跳过。 */
private fun isAttachment(part: Part): Boolean {
    val disposition = runCatching { part.disposition }.getOrNull()?.lowercase().orEmpty()
    if (disposition == Part.ATTACHMENT) return true
    val name = runCatching { part.fileName }.getOrNull()
    return !name.isNullOrBlank()
}

/** 只读开头一段。连接开了分块拉取时，停读就不会把后面的字节再要下来。 */
private fun readLimited(part: Part): String {
    return part.inputStream.bufferedReader(partCharset(part)).use { reader ->
        readLimitedChars(reader, MAX_TEXT_CHARS)
    }
}

/** 循环读取直到流结束或达到字符上限，避免网络分块流只返回第一块就截断。 */
internal fun readLimitedChars(reader: Reader, limit: Int = MAX_TEXT_CHARS): String {
    if (limit <= 0) return ""
    val chunk = CharArray(minOf(READ_CHUNK_CHARS, limit))
    val out = StringBuilder()
    var remaining = limit
    while (remaining > 0) {
        val count = reader.read(chunk, 0, minOf(chunk.size, remaining))
        if (count < 0) break
        if (count > 0) {
            out.append(chunk, 0, count)
            remaining -= count
        }
    }
    return out.toString()
}

/** 批量截断流专用：若尾部因 512KB 截断抛出解码 IOException，保留已成功读出的全部前缀。 */
private fun readLimitedCharsTolerant(reader: Reader, limit: Int): String {
    if (limit <= 0) return ""
    val chunk = CharArray(minOf(READ_CHUNK_CHARS, limit))
    val out = StringBuilder()
    var remaining = limit
    while (remaining > 0) {
        val count = try {
            reader.read(chunk, 0, minOf(chunk.size, remaining))
        } catch (_: IOException) {
            break
        }
        if (count < 0) break
        if (count > 0) {
            out.append(chunk, 0, count)
            remaining -= count
        }
    }
    return out.toString()
}

private fun partCharset(part: Part): Charset {
    val raw = runCatching { ContentType(part.contentType).getParameter("charset") }.getOrNull()
    return resolveCharset(raw)
}

internal fun resolveCharset(raw: String?): Charset {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return Charsets.UTF_8
    // 中文旧邮件常标 gb2312 但含 GBK/GB18030 扩展字符，用超集 GB18030 解码防乱码。
    if (trimmed.equals("gb2312", ignoreCase = true) || trimmed.equals("gbk", ignoreCase = true)) {
        return runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
    }
    return runCatching {
        Charset.forName(MimeUtility.javaCharset(trimmed))
    }.getOrDefault(Charsets.UTF_8)
}
