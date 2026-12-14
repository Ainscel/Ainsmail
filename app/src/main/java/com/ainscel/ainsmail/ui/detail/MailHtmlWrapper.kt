package com.ainscel.ainsmail.ui.detail

import com.ainscel.ainsmail.data.mail.BLOCKED_IMAGE_CLASS
import java.util.Locale

private val STYLE_BLOCK_REGEX = Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE)
private val CONTAINER_OPEN_TAG_REGEX = Regex(
    """<(?:table|td|th|tr|tbody|thead|tfoot|div|center|section|article|main|header|footer)\b([^>]*)>""",
    RegexOption.IGNORE_CASE,
)
private val ATTR_WIDTH_REGEX = Regex(
    """(?<![a-zA-Z0-9-])width\s*=\s*(?:"(\d{3,4})(?:px)?"|'(\d{3,4})(?:px)?'|(\d{3,4})(?:px)?(?=[\s/>]|$))""",
    RegexOption.IGNORE_CASE,
)
private val STYLE_WIDTH_REGEX = Regex(
    """(?<![a-zA-Z0-9-])(?:min-)?width\s*:\s*(\d{3,4})px\b""",
    RegexOption.IGNORE_CASE,
)

private const val MAX_DETECTED_WIDTH_PX = 1200
private const val MIN_CONTENT_ZOOM = 0.45f
private const val BODY_HORIZONTAL_PADDING_DP = 16
private const val FOOTER_SPACER_DP = 96

/**
 * 将清洗后的安全 HTML 片段包装成完整文档供 WebView 加载。
 *
 * 采用单滚动引擎架构（Gmail 思路）：
 * - 文档固定 `width=device-width, initial-scale=1.0`（保留 `user-scalable=yes` 支持双指缩放），
 *   确保顶部 [headerSpacerDp] 与底部留白始终精确 1:1 对应原生标题高度，不被缩成小数；
 * - 若邮件包含固定宽表格（如 600px），仅对内部正文容器 `.ainsmail-mail-content` 应用 CSS `zoom`
 *   自适应栏宽，顶部占位不受影响，WebView 自身作为全页唯一滚动引擎实现 120Hz 零顿挫联动；
 * - 在邮件内容后附尾置 `<style id="ainsmail-guard">`，防止邮件内 `<style>` 覆写 `body` 滚动或顶部占位。
 */
internal fun wrapMailHtml(
    sanitizedHtml: String,
    headerSpacerDp: Int = 0,
    viewportWidthDp: Int = 0,
): String {
    val safeHeaderDp = headerSpacerDp.coerceAtLeast(0)
    val contentZoom = computeContentZoom(sanitizedHtml, viewportWidthDp)
    val horizontalPadding = if (contentZoom < 0.99f) 8 else BODY_HORIZONTAL_PADDING_DP
    return buildString(sanitizedHtml.length + 1400) {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes\">")
        append("<style id=\"ainsmail-base\">")
        append("*,*::before,*::after{box-sizing:border-box;}")
        append("html{margin:0;padding:0;background:#ffffff;color:#1b1b1b;-webkit-text-size-adjust:100%;}")
        append("body{margin:0;padding:0;")
        append("font-family:-apple-system,Roboto,\"Noto Sans CJK SC\",sans-serif;")
        append("font-size:15px;line-height:1.6;word-wrap:break-word;overflow-wrap:break-word;")
        append("background:#ffffff;color:#1b1b1b;}")
        append(".ainsmail-header-spacer{width:100%;height:")
        append(safeHeaderDp)
        append("px;flex:none;}")
        append(".ainsmail-mail-scroll{width:100%;overflow-x:auto;-webkit-overflow-scrolling:touch;padding:0 ")
        append(horizontalPadding)
        append("px;}")
        append(".ainsmail-mail-content{width:100%;")
        if (contentZoom < 0.99f) {
            append("zoom:")
            append(String.format(Locale.US, "%.4f", contentZoom))
            append(';')
        }
        append('}')
        append(".ainsmail-footer-spacer{width:100%;height:")
        append(FOOTER_SPACER_DP)
        append("px;flex:none;}")
        append("img{max-width:100%;height:auto;}")
        append("pre,code{white-space:pre-wrap;word-break:break-word;}")
        append("a{color:#1a73e8;}")
        append("blockquote{margin:8px 0;padding-left:12px;border-left:3px solid #dadce0;color:#5f6368;}")
        append('.').append(BLOCKED_IMAGE_CLASS)
        append("{display:inline-block;padding:2px 6px;border:1px dashed #bdbdbd;border-radius:4px;")
        append("color:#5f6368;font-size:13px;line-height:1.3;}")
        append("</style></head><body>")
        if (safeHeaderDp > 0) {
            append("<div id=\"ainsmail-header-spacer\" class=\"ainsmail-header-spacer\"></div>")
        }
        append("<div id=\"ainsmail-mail-scroll\" class=\"ainsmail-mail-scroll\">")
        append("<div id=\"ainsmail-mail-content\" class=\"ainsmail-mail-content\">")
        append(sanitizedHtml)
        append("</div></div>")
        append("<div id=\"ainsmail-footer-spacer\" class=\"ainsmail-footer-spacer\"></div>")
        append("<style id=\"ainsmail-guard\">")
        append("html,body{margin:0!important;padding:0!important;height:auto!important;max-height:none!important;overflow-x:hidden!important;overflow-y:visible!important;position:static!important;}")
        append("#ainsmail-header-spacer{display:block!important;visibility:visible!important;width:100%!important;height:")
        append(safeHeaderDp)
        append("px!important;margin:0!important;padding:0!important;border:0!important;position:static!important;flex:none!important;}")
        append("#ainsmail-mail-scroll{display:block!important;width:100%!important;margin:0!important;padding:0 ")
        append(horizontalPadding)
        append("px!important;overflow-x:auto!important;position:static!important;}")
        append("#ainsmail-footer-spacer{display:block!important;width:100%!important;height:")
        append(FOOTER_SPACER_DP)
        append("px!important;margin:0!important;padding:0!important;border:0!important;position:static!important;flex:none!important;}")
        append("</style>")
        append("</body></html>")
    }
}

/** 扫描清洗后 HTML 中布局容器声明的固定像素宽度，仅对宽于内容栏的固定宽表格邮件计算缩放入栏比例。 */
internal fun computeContentZoom(sanitizedHtml: String, viewportWidthDp: Int): Float {
    if (viewportWidthDp <= 0) return 1f
    val fixedWidth = detectFixedContentWidthPx(sanitizedHtml)
    val available = (viewportWidthDp - 16).coerceAtLeast(240)
    if (fixedWidth <= available) return 1f
    return (available.toFloat() / fixedWidth.toFloat()).coerceIn(MIN_CONTENT_ZOOM, 1f)
}

internal fun detectFixedContentWidthPx(html: String): Int {
    val withoutStyles = STYLE_BLOCK_REGEX.replace(html, "")
    var widest = 0
    for (tag in CONTAINER_OPEN_TAG_REGEX.findAll(withoutStyles)) {
        val attrs = tag.groupValues[1]
        if (attrs.isBlank()) continue
        for (match in ATTR_WIDTH_REGEX.findAll(attrs)) {
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } }
            val value = raw.toIntOrNull() ?: continue
            if (value in 320..MAX_DETECTED_WIDTH_PX && value > widest) widest = value
        }
        for (match in STYLE_WIDTH_REGEX.findAll(attrs)) {
            val value = match.groupValues[1].toIntOrNull() ?: continue
            if (value in 320..MAX_DETECTED_WIDTH_PX && value > widest) widest = value
        }
    }
    return widest
}
