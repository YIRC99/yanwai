package dev.jev.wechatmood.core

/**
 * 模型输出里常见的 Markdown 标记，展示和复制前统一去掉。
 *
 * 只剥「行首的结构标记」「整行被强调符包住的外壳」和「成对反引号」。
 * 以前用 `[*_`#>]+` 全局替换，会把正文里的 `5*8`、`C#`、`a_b` 一起吃掉——
 * 这些是要发出去的话，不能被改写。
 */
object TextClean {
    /** 行首的标题、引用、列表标记；只在行首生效。 */
    private val LEAD = Regex("^[ \\t]*(?:#{1,6}[ \\t]+|>[ \\t]*|[-*+•·][ \\t]+)", RegexOption.MULTILINE)

    /** 整行被 1–3 个同类强调符包住：`**重点**`、`*重点*`、`___重点___`。 */
    private val WRAP = Regex("^([*_]{1,3})(\\S(?:.*?\\S)?)\\1[ \\t]*$", RegexOption.MULTILINE)

    /** 行内成对反引号。 */
    private val CODE = Regex("`+([^`\\n]+)`+")

    /** 兜底：行首落单的强调符（模型经常只写半个 `**`）。 */
    private val EDGE = Regex("^[ \\t]*[*_`]+", RegexOption.MULTILINE)

    private val BLANK_LINES = Regex("\\n{3,}")

    fun plain(text: String): String = text
        .replace(LEAD, "")
        .replace(WRAP, "$2")
        .replace(CODE, "$1")
        .replace(EDGE, "")
        .replace(BLANK_LINES, "\n\n")
        .trim()
}
