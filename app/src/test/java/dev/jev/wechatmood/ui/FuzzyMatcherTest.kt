package dev.jev.wechatmood.ui

import org.junit.Assert.*
import org.junit.Test

class FuzzyMatcherTest {
    @Test fun emptyQueryPreservesOriginalOrder() {
        val items = listOf("张三", "李四", "王五")
        assertEquals(items, FuzzyMatcher.filter(items, "") { listOf(it) })
        assertEquals(items, FuzzyMatcher.filter(items, "   ") { listOf(it) })
    }

    @Test fun ranksPrefixAboveSubstringAndOrderedSubsequence() {
        val items = listOf("项目资料整理", "大胡的项目资料", "大胡")
        val matched = FuzzyMatcher.filter(items, "大胡") { listOf(it) }
        assertEquals(listOf("大胡", "大胡的项目资料"), matched)

        // Ordered subsequence match: "大料" matches "大胡的项目资料"
        val fuzzy = FuzzyMatcher.filter(items, "大料") { listOf(it) }
        assertEquals(listOf("大胡的项目资料"), fuzzy)
    }

    @Test fun supportsCaseInsensitiveEnglishSubsequenceAndMultiTokenSearch() {
        data class Entry(val name: String, val note: String)
        val entries = listOf(
            Entry("XiaoLin", "杭州 西湖"),
            Entry("大胡", "帮我找一下去年的资料"),
            Entry("阿青", "北京 出差"),
        )
        assertEquals(listOf("XiaoLin"), FuzzyMatcher.filter(entries, "xl") { listOf(it.name, it.note) }.map { it.name })
        assertEquals(listOf("大胡"), FuzzyMatcher.filter(entries, "大胡 资料") { listOf(it.name, it.note) }.map { it.name })
        assertTrue(FuzzyMatcher.filter(entries, "不存在的关键词") { listOf(it.name, it.note) }.isEmpty())
    }
}
