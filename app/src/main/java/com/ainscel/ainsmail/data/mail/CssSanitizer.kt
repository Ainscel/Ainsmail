package com.ainscel.ainsmail.data.mail

private const val MAX_CSS_CHARS = 200_000
private const val MAX_CSS_DEPTH = 4
private val ALLOWED_AT_BLOCKS = setOf("media", "supports")
private val PROPERTY_NAME = Regex("""^[a-z0-9-]+$""")
private val IMPORTANT_SUFFIX = Regex("""!\s*important\s*$""")

/**
 * 对邮件里的 <style> 样式表做线性扫描清洗。
 * 保留布局与 @media / @supports 响应式规则；去掉 @import、@font-face、
 * 外部 url() / image-set()、旧式脚本表达式、position:fixed，以及可逃逸 </style> 的字符。
 */
internal fun sanitizeStylesheet(raw: String): String {
    if (raw.isBlank()) return ""
    val bounded = if (raw.length > MAX_CSS_CHARS) raw.substring(0, MAX_CSS_CHARS) else raw
    val stripped = stripCssComments(bounded)
    val out = StringBuilder(stripped.length.coerceAtMost(4096))
    sanitizeRuleList(stripped, 0, stripped.length, depth = 0, out = out)
    return out.toString().trim()
}

/** 行内样式与样式表共用同一套值安全检查（含反斜杠转义解码）。 */
internal fun isSafeCssValue(value: String): Boolean {
    if (value.isBlank() || '<' in value) return false
    val decoded = decodeCssEscapes(value).lowercase()
    return "url(" !in decoded &&
        "image-set(" !in decoded &&
        "expression(" !in decoded &&
        "javascript:" !in decoded &&
        "vbscript:" !in decoded &&
        "@import" !in decoded &&
        "behavior:" !in decoded &&
        "-moz-binding" !in decoded
}

private fun sanitizeRuleList(
    css: String,
    start: Int,
    end: Int,
    depth: Int,
    out: StringBuilder,
) {
    if (depth > MAX_CSS_DEPTH) return
    var i = start
    while (i < end) {
        i = skipWhitespaceAndSemicolons(css, i, end)
        if (i >= end) break
        if (css[i] == '@') {
            i = handleAtRule(css, i, end, depth, out)
            continue
        }
        val openBrace = findTopLevelChar(css, i, end, '{', ';', '}')
        if (openBrace < 0) break
        if (css[openBrace] != '{') {
            i = openBrace + 1
            continue
        }
        val closeBrace = findMatchingBrace(css, openBrace, end)
        val blockEnd = if (closeBrace < 0) end else closeBrace
        val selector = css.substring(i, openBrace).trim()
        if (selector.isNotEmpty() && isSafeSelector(selector)) {
            val cleanedDecls = sanitizeDeclarations(css, openBrace + 1, blockEnd)
            if (cleanedDecls.isNotEmpty()) {
                out.append(selector).append('{').append(cleanedDecls).append('}')
            }
        }
        i = if (closeBrace < 0) end else closeBrace + 1
    }
}

private fun handleAtRule(
    css: String,
    start: Int,
    end: Int,
    depth: Int,
    out: StringBuilder,
): Int {
    val nameStart = start + 1
    var nameEnd = nameStart
    while (nameEnd < end && (css[nameEnd].isLetterOrDigit() || css[nameEnd] == '-')) {
        nameEnd++
    }
    val name = css.substring(nameStart, nameEnd).lowercase()
    val delim = findTopLevelChar(css, nameEnd, end, '{', ';', '}')
    if (delim < 0) return end
    if (css[delim] == ';') return delim + 1
    if (css[delim] == '}') return delim + 1

    val closeBrace = findMatchingBrace(css, delim, end)
    val blockEnd = if (closeBrace < 0) end else closeBrace
    val next = if (closeBrace < 0) end else closeBrace + 1
    if (name !in ALLOWED_AT_BLOCKS) return next

    val prelude = css.substring(nameEnd, delim).trim()
    if (prelude.isEmpty() || !isSafeCssValue(prelude)) return next

    val inner = StringBuilder()
    sanitizeRuleList(css, delim + 1, blockEnd, depth + 1, inner)
    if (inner.isNotEmpty()) {
        out.append('@').append(name).append(' ').append(prelude)
            .append('{').append(inner).append('}')
    }
    return next
}

private fun sanitizeDeclarations(css: String, start: Int, end: Int): String {
    val out = StringBuilder()
    var i = start
    while (i < end) {
        val nextSemi = findTopLevelChar(css, i, end, ';')
        val declEnd = if (nextSemi < 0) end else nextSemi
        val decl = css.substring(i, declEnd)
        val colon = decl.indexOf(':')
        if (colon > 0) {
            val prop = decl.substring(0, colon).trim().lowercase()
            val value = decl.substring(colon + 1).trim()
            if (isSafeDeclaration(prop, value)) {
                if (out.isNotEmpty()) out.append(';')
                out.append(prop).append(':').append(value)
            }
        }
        i = if (nextSemi < 0) end else nextSemi + 1
    }
    return out.toString()
}

private fun isSafeDeclaration(prop: String, value: String): Boolean {
    if (prop.isEmpty() || prop.length > 64 || !PROPERTY_NAME.matches(prop)) return false
    val unprefixed = prop
        .removePrefix("-webkit-")
        .removePrefix("-moz-")
        .removePrefix("-ms-")
        .removePrefix("-o-")
    if (unprefixed == "behavior" || unprefixed == "binding") return false
    if (unprefixed == "position") {
        val core = decodeCssEscapes(value)
            .lowercase()
            .replace(IMPORTANT_SUFFIX, "")
            .trim()
        if (core == "fixed") return false
    }
    return isSafeCssValue(value)
}

private fun isSafeSelector(selector: String): Boolean {
    if ('<' in selector) return false
    val lower = decodeCssEscapes(selector).lowercase()
    return "javascript:" !in lower && "expression(" !in lower
}

/** 去掉 CSS 注释和 HTML 注释分隔符，保留引号内字符串。 */
private fun stripCssComments(css: String): String {
    val out = StringBuilder(css.length)
    var i = 0
    val len = css.length
    var quote = '\u0000'
    while (i < len) {
        val ch = css[i]
        if (quote != '\u0000') {
            out.append(ch)
            if (ch == '\\' && i + 1 < len) {
                out.append(css[++i])
            } else if (ch == quote) {
                quote = '\u0000'
            }
            i++
            continue
        }
        if (ch == '\'' || ch == '"') {
            quote = ch
            out.append(ch)
            i++
            continue
        }
        if (ch == '/' && i + 1 < len && css[i + 1] == '*') {
            val close = css.indexOf("*/", i + 2)
            i = if (close < 0) len else close + 2
            out.append(' ')
            continue
        }
        if (ch == '<' && css.startsWith("<!--", i)) {
            i += 4
            out.append(' ')
            continue
        }
        if (ch == '-' && css.startsWith("-->", i)) {
            i += 3
            out.append(' ')
            continue
        }
        out.append(ch)
        i++
    }
    return out.toString()
}

/** 解码 CSS 反斜杠转义（如 u\72l(），仅用于安全检测，避免绕过。 */
internal fun decodeCssEscapes(input: String): String {
    if ('\\' !in input) return input
    val out = StringBuilder(input.length)
    var i = 0
    val len = input.length
    while (i < len) {
        val ch = input[i]
        if (ch != '\\' || i + 1 >= len) {
            out.append(ch)
            i++
            continue
        }
        i++
        var hexEnd = i
        while (hexEnd < len && hexEnd - i < 6 && isHex(input[hexEnd])) {
            hexEnd++
        }
        if (hexEnd > i) {
            val codePoint = input.substring(i, hexEnd).toIntOrNull(16)
            if (codePoint != null && codePoint in 1..0x10FFFF && codePoint !in 0xD800..0xDFFF) {
                out.appendCodePoint(codePoint)
            }
            i = hexEnd
            if (i < len && input[i].isWhitespace()) i++
        } else {
            out.append(input[i])
            i++
        }
    }
    return out.toString()
}

private fun isHex(ch: Char): Boolean =
    ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

private fun skipWhitespaceAndSemicolons(css: String, start: Int, end: Int): Int {
    var i = start
    while (i < end && (css[i].isWhitespace() || css[i] == ';')) i++
    return i
}

private fun findTopLevelChar(css: String, start: Int, end: Int, vararg targets: Char): Int {
    var i = start
    var quote = '\u0000'
    var parenDepth = 0
    while (i < end) {
        val ch = css[i]
        if (quote != '\u0000') {
            if (ch == '\\' && i + 1 < end) i++ else if (ch == quote) quote = '\u0000'
            i++
            continue
        }
        when (ch) {
            '\'', '"' -> quote = ch
            '(' -> parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
            else -> if (parenDepth == 0 && ch in targets) return i
        }
        i++
    }
    return -1
}

private fun findMatchingBrace(css: String, openBrace: Int, end: Int): Int {
    var depth = 0
    var i = openBrace
    var quote = '\u0000'
    while (i < end) {
        val ch = css[i]
        if (quote != '\u0000') {
            if (ch == '\\' && i + 1 < end) i++ else if (ch == quote) quote = '\u0000'
            i++
            continue
        }
        when (ch) {
            '\'', '"' -> quote = ch
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return i
            }
        }
        i++
    }
    return -1
}
