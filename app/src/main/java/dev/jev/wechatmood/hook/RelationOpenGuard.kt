package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContactKey

/**
 * 点档案或通知跳会话之前的账号校验。
 *
 * 档案按 `contact_key = SHA-256(账号摘要 + talker)` 存，同一个 wxid 在两个账号下是两个键。
 * 这里只做「能不能确认」：只有恰好一个已打开的库时才比，且确认属于别的账号才拦；
 * 切过账号后旧库可能还开着（两个以上候选），此时分不清当前是哪个，一律放行不误拦。
 */
internal object RelationOpenGuard {
    private val KEY = Regex("[0-9a-f]{64}")

    /** true=属于当前账号；false=属于别的账号；null=判断不了。 */
    fun verdict(talker: String?, contactKey: String?, openedScopes: Set<String>): Boolean? {
        if (talker.isNullOrBlank() || contactKey.isNullOrBlank()) return null
        if (!contactKey.matches(KEY)) return null
        // 两个以上候选＝切过账号或旧库没回收，无法判断当前账号，放行。
        if (openedScopes.size != 1) return null
        val expected = ReplyContactKey.of(openedScopes.first(), talker) ?: return null
        return expected.value == contactKey
    }
}
