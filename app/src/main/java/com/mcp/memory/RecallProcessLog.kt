package com.mcp.memory

import android.content.Context
import com.mcp.LogStore
import java.io.File

/**
 * 每日回忆的**过程日志**：落盘保存，记忆页重建后仍能回看上次做了什么。
 *
 * 刻意只做日志读写。回忆的落库由模型调 `mind_save` 完成（见 [MemoryRecall] 顶部
 * 关于「为什么删掉 commit 旁路」的说明），所以这里不再有任何写入记忆库的能力 ——
 * 一个名叫 committer 却会双写记忆的对象，比没有它更危险。
 */
object RecallProcessLog {

    /** 与旧实现一致：只留最近 4 万字，避免长期运行把文件撑大。 */
    private const val MAX_CHARS = 40_000

    fun append(context: Context, text: String) {
        runCatching {
            val dir = File(context.applicationContext.filesDir, "memory")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "recall-process.log")
            // 追加而不是「读全文 + 拼 + 写回」：后者在 40 个会话的批处理里会被调用
            // 上百次，每次搬 4 万字，主线程上就是几百毫秒的无谓 I/O。
            file.appendText(text)
            // 只在明显超限时才做一次截断（读一次、留尾部）。阈值给 2 倍留余量，
            // 避免每追加一行都要 stat + 读全文。
            if (file.length() > MAX_CHARS * 2L) {
                file.writeText(file.readText().takeLast(MAX_CHARS))
            }
        }.onFailure { LogStore.w("RECALL", "过程日志写入失败: " + it.message) }
    }

    fun read(context: Context): String = runCatching {
        val file = File(File(context.applicationContext.filesDir, "memory"), "recall-process.log")
        if (file.exists()) file.readText() else ""
    }.getOrDefault("")
}
