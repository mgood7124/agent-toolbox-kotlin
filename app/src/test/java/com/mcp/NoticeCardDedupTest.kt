package com.mcp

import com.mcp.agent.subagent.AgentNoticeInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 后台回执「只落一张卡」的契约。
 *
 * 现场：同一件事回报两遍，库里两张内容相同的 agent_notice 卡（第二张 id 带 -r2）。
 *
 * 根因不是重复发布，而是**进程里有两个 ChatBridge**：聊天页一个、WebApiServer 一个，
 * 两者都往 AppSubagentBridge / AgentResultInbox 的静态监听表里注册，于是一次 publish
 * 被两个实例各画一张卡。去重只能放在「落卡片」这一步。
 *
 * 这里锁三件事：去重键真的接上了、键里带正文（续聊后的新结算不会被误吞）、
 * 而且没退化成「按来源永久闩住」（那会让续聊后再也收不到回执）。
 */
class NoticeCardDedupTest {

    private fun source(): String = File(repoRoot(), "app/src/main/java/com/mcp/ChatBridge.kt").readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    @Test
    fun `两条回执通道都接了去重`() {
        val t = source()
        assertTrue("后台任务/后台命令回执未去重", t.contains("firstNoticeCard(\"bg|\""))
        assertTrue("子 Agent 结算未去重", t.contains("firstNoticeCard(\"sub|\""))
    }

    @Test
    fun `去重键包含正文摘要，续聊后的新结算不会被吞`() {
        val t = source()
        // 只按 (会话, 来源, 状态) 闩住的话，同一个子 Agent 第二次结算就再也画不出卡。
        assertTrue("后台回执键缺正文", t.contains("text.hashCode()"))
        assertTrue("子 Agent 键缺正文", t.contains("summary.hashCode()"))
    }

    @Test
    fun `去重表有上限，不会无限长`() {
        val t = source()
        assertTrue("去重表必须是带淘汰的 LinkedHashMap", t.contains("removeEldestEntry"))
        assertTrue("上限要写清楚", t.contains("size > 200"))
    }
}
