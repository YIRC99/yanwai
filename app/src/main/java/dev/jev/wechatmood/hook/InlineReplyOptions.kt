package dev.jev.wechatmood.hook

internal data class InlineReplyOption(val candidate: Int, val text: String)

/** Each row starts a different possible reply. Later bubbles belong to its continuation. */
internal fun inlineReplyOptions(groups: List<List<String>>) = groups.mapIndexedNotNull { index, group ->
    group.firstOrNull()?.takeIf { it.isNotBlank() }?.let { InlineReplyOption(index, it) }
}.distinctBy { it.text }.take(2)
