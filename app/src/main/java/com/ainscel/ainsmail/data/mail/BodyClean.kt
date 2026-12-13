package com.ainscel.ainsmail.data.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** 列表预览只用 Markdown 压成一行后的开头。 */
internal const val MAIL_PREVIEW_CHARS = 80

private const val IMAGE_PLACEHOLDER = "图片"
internal const val BLOCKED_IMAGE_CLASS = "ainsmail-img-placeholder"
internal const val BLOCKED_IMAGE_ATTR = "data-remote-img"

/** 整棵丢掉。这里面是可执行内容、外部文档或媒体插件，不能当成正文留下。 */
private val DROP_TAGS = setOf(
    "script", "style", "iframe", "frame", "frameset", "object", "embed", "applet",
    "template", "svg", "math", "link", "meta", "base", "title",
    "input", "button", "textarea", "select", "option",
    "video", "audio", "source", "track",
)

/** 标签本身没有排版作用。展开后留下里面的句子或图片。 */
private val UNWRAP_TAGS = setOf("form", "label", "noscript", "picture", "canvas")

/** 只影响排版、不发请求的属性。地址类属性另外判断。 */
private val SAFE_ATTRS = setOf(
    "style", "title", "dir", "lang", "align", "valign",
    "width", "height", "bgcolor", "color", "face", "size",
    "border", "cellpadding", "cellspacing", "colspan", "rowspan", "span",
    "alt", "start", "type", "nowrap", "target", "class", "id",
)

/** 行内样式里允许的排版属性。带横线的长写法一并算上，例如 border-top。 */
private val STYLE_PROPERTIES = setOf(
    "color", "background", "font", "line-height",
    "text-align", "text-decoration", "text-indent", "text-transform",
    "letter-spacing", "word-spacing", "white-space", "word-break", "overflow-wrap",
    "margin", "padding", "border", "border-collapse", "border-spacing", "border-radius",
    "width", "min-width", "max-width", "height", "min-height", "max-height",
    "box-sizing", "box-shadow", "overflow", "opacity",
    "vertical-align", "display", "flex", "justify-content", "align-items", "gap",
    "list-style", "float", "clear",
    "table-layout", "empty-cells", "caption-side",
)

private val LINK_SYNTAX = Regex("""\[([^\[\]]*)]\([^)]*\)""")
private val ZERO_NUMBER = Regex("""^0+(?:\.0+)?$""")
private val ZERO_FONT = Regex("""^0+(?:\.0+)?(?:px|pt|pc|em|rem|ex|ch|vh|vw|%)?$""")
private val RGB_COLOR = Regex("""rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([\d.]+)\s*)?\)""")

private val NAMED_COLORS = mapOf(
    "white" to "#ffffff",
    "black" to "#000000",
    "red" to "#ff0000",
    "green" to "#008000",
    "lime" to "#00ff00",
    "blue" to "#0000ff",
    "yellow" to "#ffff00",
    "gray" to "#808080",
    "grey" to "#808080",
    "silver" to "#c0c0c0",
    "maroon" to "#800000",
    "purple" to "#800080",
    "fuchsia" to "#ff00ff",
    "magenta" to "#ff00ff",
    "aqua" to "#00ffff",
    "cyan" to "#00ffff",
    "navy" to "#000080",
    "teal" to "#008080",
    "olive" to "#808000",
    "orange" to "#ffa500",
)

data class PreparedBody(
    val html: String,
    val markdown: String,
    val preview: String,
)

/**
 * 有 HTML 就洗 HTML，否则把纯文本收成简单 HTML 再走同一套。
 * [loadRemoteImages] 默认关闭。打开时只保留 https 图片地址，按钮在阅读那一节。
 */
fun prepareMailBody(html: String?, plain: String?, loadRemoteImages: Boolean = false): PreparedBody {
    val source = when {
        !html.isNullOrBlank() -> html
        !plain.isNullOrBlank() -> plainTextToHtml(plain)
        else -> return PreparedBody("", "", "")
    }
    val sanitized = sanitizeDocument(source, loadRemoteImages)
    val markdown = renderMarkdown(sanitized.body)
    return PreparedBody(serialize(sanitized), markdown, previewFromMarkdown(markdown))
}

/** 按空行分段，段内换行变成 br。先转义，避免纯文本被当成标签。 */
fun plainTextToHtml(text: String): String {
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val builder = StringBuilder()
    for (paragraph in normalized.split(Regex("\n{2,}"))) {
        if (paragraph.isBlank()) continue
        builder.append("<p>")
        paragraph.split('\n').forEachIndexed { index, line ->
            if (index > 0) builder.append("<br>")
            builder.append(escapeHtml(line))
        }
        builder.append("</p>")
    }
    return builder.toString()
}

/**
 * 留下原来的结构和排版（含安全清洗后的 <style>）。只去掉能执行、能发请求，或用样式把词藏起来的部分。
 */
fun sanitizeMailHtml(html: String, loadRemoteImages: Boolean = false): String =
    serialize(sanitizeDocument(html, loadRemoteImages))

/** 只留段落、链接的可见文字和地址、列表文字、图片替代文字或「图片」。 */
fun mailHtmlToMarkdown(html: String): String =
    renderMarkdown(Jsoup.parse(html).body())

private class SanitizedDocument(
    val stylesCss: String,
    val body: Element,
)

private fun sanitizeDocument(html: String, loadRemoteImages: Boolean): SanitizedDocument {
    val doc = Jsoup.parse(html)
    val styles = extractSafeStyles(doc)
    val body = doc.body()
    removeHidden(body)
    stripTags(body, loadRemoteImages)
    rewriteImages(body, loadRemoteImages)
    return SanitizedDocument(styles, body)
}

/** 从 <head> 与 <body> 统一提取并清洗 <style>，避免完整 HTML 文档里的样式表被丢弃。 */
private fun extractSafeStyles(root: Element): String {
    val cleaned = ArrayList<String>()
    for (style in root.select("style").toList()) {
        val safe = sanitizeStylesheet(style.data())
        if (safe.isNotEmpty()) cleaned.add(safe)
        style.remove()
    }
    return cleaned.joinToString("\n")
}

private fun serialize(sanitized: SanitizedDocument): String {
    sanitized.body.ownerDocument()?.outputSettings()?.prettyPrint(false)
    val bodyHtml = sanitized.body.html()
    if (sanitized.stylesCss.isEmpty()) return bodyHtml
    return "<style>${sanitized.stylesCss}</style>$bodyHtml"
}

private fun renderMarkdown(body: Element): String {
    val builder = StringBuilder()
    renderChildren(body, builder)
    return builder.toString().trim()
}

fun previewFromMarkdown(markdown: String): String {
    val visible = LINK_SYNTAX.replace(markdown) { match -> match.groupValues[1] }
        .replace(Regex("(?m)^-\\s+"), "")
    val flat = visible.replace(Regex("\\s+"), " ").trim()
    return flat.take(MAIL_PREVIEW_CHARS)
}

private fun removeHidden(root: Element) {
    val rootBg = elementBackground(root, declarations(root.attr("style")))
    removeHiddenChildren(root, rootBg)
}

/** 自顶向下单遍 DFS 透传有效背景色，O(N) 剔除藏字节点，避免逐节点回溯祖先重复解析 style。 */
private fun removeHiddenChildren(parent: Element, inheritedBg: String?) {
    var child = parent.firstChild()
    while (child != null) {
        val next = child.nextSibling()
        if (child is Element) {
            val declared = declarations(child.attr("style"))
            val effectiveBg = elementBackground(child, declared) ?: inheritedBg
            if (isHidden(child, declared, effectiveBg)) {
                child.remove()
            } else {
                removeHiddenChildren(child, effectiveBg)
            }
        }
        child = next
    }
}

private fun isHidden(
    element: Element,
    declared: Map<String, String>,
    effectiveBg: String?,
): Boolean {
    if (element.normalName() == "font" && element.attr("size").trim() == "0") return true
    if (declared["display"] == "none") return true
    val visibility = declared["visibility"]
    if (visibility == "hidden" || visibility == "collapse") return true
    val opacity = declared["opacity"]
    if (opacity != null && ZERO_NUMBER.matches(opacity.replace(" ", ""))) return true
    val fontSize = declared["font-size"]
    if (fontSize != null && ZERO_FONT.matches(fontSize.replace(" ", ""))) return true
    val color = declared["color"]?.let(::parseColorToken) ?: parseColor(element.attr("color"))
    if (color == "transparent") return true
    return color != null && effectiveBg != null && color == effectiveBg
}

private fun elementBackground(element: Element, declared: Map<String, String>): String? {
    declared["background-color"]?.let(::parseColorToken)?.let { return it }
    declared["background"]?.let(::colorInBackground)?.let { return it }
    return parseColor(element.attr("bgcolor"))
}

private fun declarations(style: String): Map<String, String> {
    val declared = LinkedHashMap<String, String>()
    for (part in style.split(';')) {
        val splitAt = part.indexOf(':')
        if (splitAt <= 0) continue
        val key = part.substring(0, splitAt).trim().lowercase()
        val value = part.substring(splitAt + 1).trim().lowercase().removeSuffix("!important").trim()
        if (key.isNotEmpty() && value.isNotEmpty()) declared[key] = value
    }
    return declared
}

private fun parseColorToken(value: String): String? {
    val token = value.trim().split(Regex("\\s+")).firstOrNull() ?: return null
    return parseColor(token)
}

private fun colorInBackground(value: String): String? {
    val withoutUrl = value.replace(Regex("""url\([^)]*\)"""), " ")
    for (token in withoutUrl.split(Regex("\\s+"))) {
        parseColor(token)?.let { return it }
    }
    return null
}

private fun parseColor(token: String): String? {
    val value = token.trim().lowercase()
    if (value.isEmpty()) return null
    if (value == "transparent") return "transparent"
    NAMED_COLORS[value]?.let { return it }
    if (value.startsWith("#")) return expandHex(value)
    if (value.startsWith("rgb")) return parseRgb(value)
    return null
}

private fun expandHex(value: String): String? {
    val hex = value.removePrefix("#")
    if (hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    val rgb = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("")
        4 -> {
            if (hex[3] == '0') return "transparent"
            hex.take(3).map { "$it$it" }.joinToString("")
        }
        6 -> hex
        8 -> {
            if (hex.substring(6).all { it == '0' }) return "transparent"
            hex.take(6)
        }
        else -> return null
    }
    return "#$rgb"
}

private fun parseRgb(value: String): String? {
    val match = RGB_COLOR.find(value) ?: return null
    val alpha = match.groupValues[4]
    if (alpha.isNotEmpty() && alpha.toFloatOrNull() == 0f) return "transparent"
    val red = match.groupValues[1].toIntOrNull() ?: return null
    val green = match.groupValues[2].toIntOrNull() ?: return null
    val blue = match.groupValues[3].toIntOrNull() ?: return null
    if (red !in 0..255 || green !in 0..255 || blue !in 0..255) return null
    return "#%02x%02x%02x".format(red, green, blue)
}

private fun rewriteImages(root: Element, loadRemoteImages: Boolean) {
    for (image in root.select("img").toList()) {
        val alt = image.attr("alt").trim().ifEmpty { IMAGE_PLACEHOLDER }
        val src = image.attr("src").trim()
        when {
            loadRemoteImages && src.startsWith("https://", ignoreCase = true) -> {
                if (image.attr("alt").isBlank()) image.attr("alt", alt)
            }
            !loadRemoteImages && src.startsWith("https://", ignoreCase = true) -> {
                val placeholder = Element("span")
                    .addClass(BLOCKED_IMAGE_CLASS)
                    .attr(BLOCKED_IMAGE_ATTR, "1")
                    .text(alt)
                image.replaceWith(placeholder)
            }
            else -> image.replaceWith(TextNode(alt))
        }
    }
}

private fun stripTags(parent: Element, loadRemoteImages: Boolean) {
    var child = parent.firstChild()
    while (child != null) {
        val next = child.nextSibling()
        when (val node = child) {
            is Comment -> node.remove()
            is Element -> when (node.normalName()) {
                in DROP_TAGS -> node.remove()
                in UNWRAP_TAGS -> {
                    stripTags(node, loadRemoteImages)
                    node.unwrap()
                }
                else -> {
                    cleanAttributes(node, loadRemoteImages)
                    stripTags(node, loadRemoteImages)
                }
            }
        }
        child = next
    }
}

private fun cleanAttributes(element: Element, loadRemoteImages: Boolean) {
    val name = element.normalName()
    for (attr in element.attributes().asList().toList()) {
        val key = attr.key.lowercase()
        when {
            key.startsWith("on") -> element.removeAttr(attr.key)
            key == "style" -> {
                val cleaned = sanitizeStyle(attr.value)
                if (cleaned.isEmpty()) element.removeAttr(attr.key) else element.attr("style", cleaned)
            }
            key == "href" && (name == "a" || name == "area") -> {
                if (!isSafeHref(attr.value.trim())) element.removeAttr(attr.key)
            }
            key == "src" && name == "img" -> {
                val src = attr.value.trim()
                if (!src.startsWith("https://", ignoreCase = true)) element.removeAttr(attr.key)
            }
            key == "href" || key == "src" -> element.removeAttr(attr.key)
            key == "background" -> {
                val value = attr.value.trim()
                if (!(loadRemoteImages && value.startsWith("https://", ignoreCase = true))) element.removeAttr(attr.key)
            }
            key !in SAFE_ATTRS -> element.removeAttr(attr.key)
        }
    }
}

/** 只留排版声明。带 url、expression、javascript 的值整条丢掉，避免发出请求或走旧式脚本。 */
private fun sanitizeStyle(style: String): String = declarations(style)
    .entries
    .filter { (key, value) -> safeStyleProperty(key) && safeStyleValue(value) }
    .joinToString(";") { (key, value) -> "$key:$value" }

private fun safeStyleProperty(key: String): Boolean {
    val name = key
        .removePrefix("-webkit-")
        .removePrefix("-moz-")
        .removePrefix("-ms-")
        .removePrefix("-o-")
    if (name == "binding" || name == "behavior") return false
    return STYLE_PROPERTIES.any { name == it || name.startsWith("$it-") }
}

private fun safeStyleValue(value: String): Boolean = isSafeCssValue(value)

private fun isSafeHref(href: String): Boolean {
    if (href.isEmpty() || href.any { it.isWhitespace() }) return false
    val scheme = href.substringBefore(':', missingDelimiterValue = "").lowercase()
    return scheme == "http" || scheme == "https" || scheme == "mailto"
}

private fun renderChildren(parent: Element, builder: StringBuilder) {
    for (child in parent.childNodes()) renderNode(child, builder)
}

private fun renderNode(node: Node, builder: StringBuilder) {
    when (node) {
        is TextNode -> appendText(builder, node.text())
        is Element -> when (node.normalName()) {
            "style", "script", "head", "title", "noscript" -> Unit
            "br" -> builder.append('\n')
            "a" -> renderLink(node, builder)
            "img" -> appendText(builder, node.attr("alt").trim().ifEmpty { IMAGE_PLACEHOLDER })
            "li" -> {
                endLine(builder)
                builder.append("- ")
                renderChildren(node, builder)
                builder.append('\n')
            }
            "ul", "ol" -> {
                renderChildren(node, builder)
                endBlock(builder)
            }
            "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "pre", "tr" -> {
                val start = builder.length
                renderChildren(node, builder)
                if (builder.length > start) endBlock(builder)
            }
            else -> renderChildren(node, builder)
        }
    }
}

private fun renderLink(element: Element, builder: StringBuilder) {
    val href = element.attr("href").trim()
    val text = visibleText(element).ifEmpty { href }
    if (text.isEmpty()) return
    if (isSafeHref(href)) {
        builder.append('[').append(text).append("](").append(href).append(')')
    } else {
        appendText(builder, text)
    }
}

private fun visibleText(element: Element): String {
    val builder = StringBuilder()
    fun walk(node: Node) {
        when (node) {
            is TextNode -> builder.append(node.text())
            is Element -> if (node.normalName() == "img") {
                builder.append(node.attr("alt").trim().ifEmpty { IMAGE_PLACEHOLDER })
            } else {
                node.childNodes().forEach(::walk)
            }
        }
    }
    element.childNodes().forEach(::walk)
    return builder.toString().replace(Regex("\\s+"), " ").trim()
}

private fun appendText(builder: StringBuilder, text: String) {
    val cleaned = text.replace(Regex("[\\t\\x0B\\f\\r ]+"), " ")
    if (cleaned.isBlank()) return
    builder.append(cleaned)
}

private fun endLine(builder: StringBuilder) {
    if (builder.isNotEmpty() && !builder.endsWith('\n')) builder.append('\n')
}

private fun endBlock(builder: StringBuilder) {
    if (builder.isEmpty() || builder.endsWith("\n\n")) return
    if (builder.endsWith('\n')) builder.append('\n') else builder.append("\n\n")
}

private fun escapeHtml(text: String): String = buildString(text.length) {
    for (character in text) {
        when (character) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(character)
        }
    }
}
