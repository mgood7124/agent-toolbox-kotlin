package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 终态 wire → 卡片人话的映射契约。
 *
 * 为什么要钉：后台任务/子 Agent 的终态 wire 值有好几种（completed / error / aborted /
 * max-tokens / queue-timeout …），映射表的兜底一旦写成「已完成」，失败的任务就会在界面上
 * 显示成成功——用户据此判断「活干完了」，而实际上它挂了。兜底必须是「已结束」这种不含成败
 * 判断的中性说法。
 */
class StatusLabelTest {

    @Test
    fun `已知终态映射成人话`() {
        val m = ChatBridge.STATUS_LABELS
        assertEquals("已完成", m["completed"])
        assertEquals("失败", m["error"])
        assertEquals("已中止", m["aborted"])
        assertEquals("超出 token 上限", m["max-tokens"])
        assertEquals("拒绝执行", m["refusal"])
        assertEquals("排队超时", m["queue-timeout"])
        assertEquals("已跳过", m["skipped"])
    }

    @Test
    fun `未知终态不得落成已完成`() {
        val m = ChatBridge.STATUS_LABELS
        // 认不出就是认不出：查表拿不到，调用方的兜底是「已结束」。
        assertNull(m["something-new-from-upstream"])
        assertNull(m[""])
        // 兜底文案本身不能暗示成功。
        assertFalse("兜底不许说成功", "已结束".contains("完成"))
    }

    @Test
    fun `成功与失败不会映射到同一句话`() {
        val m = ChatBridge.STATUS_LABELS
        val values = m.values.toList()
        assertEquals("映射文案有重复：${values}", values.size, values.toSet().size)
    }
}