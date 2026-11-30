package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 清理只去掉排版标记，不能改写要发出去的正文。 */
class TextCleanTest {
    @Test fun `structural markers are stripped`() {
        assertEquals("标题", TextClean.plain("# 标题"))
        assertEquals("引用", TextClean.plain("> 引用"))
        assertEquals("一条", TextClean.plain("- 一条"))
        assertEquals("好的", TextClean.plain("**好的**"))
        assertEquals("好的", TextClean.plain("`好的`"))
        assertEquals("两段\n\n两段", TextClean.plain("两段\n\n\n\n两段"))
    }

    @Test fun `wrapped and unclosed emphasis markers do not leak into the message`() {
        assertEquals("重点", TextClean.plain("*重点*"))
        assertEquals("重点", TextClean.plain("***重点***"))
        assertEquals("没闭合", TextClean.plain("**没闭合"))
        assertEquals("一条", TextClean.plain("• 一条"))
    }

    @Test fun `literal symbols inside a message are kept`() {
        // 这些是要发出去的话：5*8 不能被吃成 58，C# 不能被吃成 C。
        assertEquals("5*8=40", TextClean.plain("5*8=40"))
        assertEquals("我在学 C#", TextClean.plain("我在学 C#"))
        assertEquals("a_b 是变量名", TextClean.plain("a_b 是变量名"))
        assertEquals("价格 * 数量", TextClean.plain("价格 * 数量"))
    }
}
