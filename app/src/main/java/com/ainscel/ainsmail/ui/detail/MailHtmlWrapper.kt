package com.ainscel.ainsmail.ui.detail

import com.ainscel.ainsmail.data.mail.BLOCKED_IMAGE_CLASS

/**
 * 将清洗后的安全 HTML 片段包装成完整文档供 WebView 加载。
 *
 * viewport 只写 `width=device-width`，不写 `initial-scale=1.0`：
 * - 普通/响应式邮件按内容栏宽度 1:1 排布，字号正常；
 * - 固定宽度的表格邮件（如 600px）配合 WebView 的 `useWideViewPort` + `loadWithOverviewMode`，
 *   自动缩放到内容栏宽度内并支持双指缩放，避免文字被强行压成竖条或横向截断。
 */
internal fun wrapMailHtml(sanitizedHtml: String): String = buildString(sanitizedHtml.length + 768) {
    append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
    append("<meta name=\"viewport\" content=\"width=device-width, maximum-scale=5.0, user-scalable=yes\">")
    append("<style id=\"ainsmail-base\">")
    append("*,*::before,*::after{box-sizing:border-box;}")
    append("html{margin:0;padding:0;background:#ffffff;color:#1b1b1b;-webkit-text-size-adjust:100%;}")
    append("body{margin:0;padding:12px 16px 96px 16px;")
    append("font-family:-apple-system,Roboto,\"Noto Sans CJK SC\",sans-serif;")
    append("font-size:15px;line-height:1.6;word-wrap:break-word;overflow-wrap:break-word;")
    append("background:#ffffff;color:#1b1b1b;}")
    append("img{max-width:100%;height:auto;}")
    append("pre,code{white-space:pre-wrap;word-break:break-word;}")
    append("a{color:#1a73e8;}")
    append("blockquote{margin:8px 0;padding-left:12px;border-left:3px solid #dadce0;color:#5f6368;}")
    append('.').append(BLOCKED_IMAGE_CLASS)
    append("{display:inline-block;padding:2px 6px;border:1px dashed #bdbdbd;border-radius:4px;")
    append("color:#5f6368;font-size:13px;line-height:1.3;}")
    append("</style></head><body>")
    append(sanitizedHtml)
    append("</body></html>")
}
