package com.mcp.prompt
    
    import java.io.File
    
    /**
     * 会话工作区里的**指令文件**（AGENTS.md / CLAUDE.md）收集器。
     *
     * 为什么要有：模型进一个目录干活，那目录自己写的规矩（"这里是 Gradle 项目，
     * 别手改 build 产物"）应该被它看到。现在只有一份全局身份段，目录级的规矩完全没入口——
     * 用户只能在对话里口头交代，下一轮就忘了。
     *
     * 抄的是 deepseek-harness 的 `dsh-agent-instructions`，但**只抄了最小可用的一份**：
     *
     * - 它：首次请求加载基线 + 文件系统操作（read/write/edit）触发补注入 + 按内容 digest 去重
     *   + 每条链 64 KiB 预算 + 超预算告知 + 变更/移除通知
     * - 我们：**每次调用重新扫**（扫得很浅，成本可忽略）+ 内容没变就不注入（由易变段的
     *   相等判断兜住）+ 总字节预算 + 超预算告知
     *
     * 为什么可以「每次重扫」而不维护 touch 集合：我们只扫会话工作区（通常很浅），
     * 全量读一遍几十微秒。维护 touch 集合反而要挂到工具执行链上，多一处会漂的状态。
     * 等哪天真的要扫深了，再引入 touch。
     *
     * ⚠️ 意图边界：**只读不执行**。这里读出来的文本原样作为上下文，不做任何解释或求值。
     */
    object WorkspaceInstructions {
    
        /** 候选文件名，按优先级。两个都存在时只取 AGENTS.md（它是规范名）。 */
        private val CANDIDATES = listOf("AGENTS.md", "CLAUDE.md")
    
        /** 总字节预算。超了就截断并明说，不静默吞掉。 */
        private const val MAX_CHARS = 32 * 1024
    
        /** 往下扫几层。2 = 根 + 两层子目录。再深会把 node_modules 之类也翻出来。 */
        private const val MAX_DEPTH = 2
    
        /** 不往里扫的目录名（小写比较）。 */
        private val SKIP_DIRS = setOf(
            "node_modules", ".git", "build", "dist", "out", ".gradle",
            "target", "vendor", "__pycache__", ".idea", ".vscode",
        )
    
        /**
         * 收集 [root] 下所有指令文件，按「从外层到内层」拼接。
         *
         * 顺序有讲究：外层是通用规矩，内层是「这个子项目额外的约定」。模型从上往下读，
         * 后出现的更具体 —— 与 harness「从宽泛到具体」同一口径。
         *
         * @return 拼好的文本；没有任何指令文件时返回空串。
         */
        fun collect(root: File): String {
            if (!root.isDirectory) return ""
            val files = ArrayList<Pair<String, String>>()
            walk(root, root, 0, files)
            if (files.isEmpty()) return ""
            return render(files)
        }
    
        private fun walk(root: File, dir: File, depth: Int, out: MutableList<Pair<String, String>>) {
            if (depth > MAX_DEPTH) return
            for (name in CANDIDATES) {
                val f = File(dir, name)
                if (f.isFile) {
                    val text = runCatching { f.readText() }.getOrNull()
                    if (!text.isNullOrBlank()) out.add(relative(root, f) to text.trim())
                    break
                }
            }
            // 按名字排序再递归：保证同一份目录树每次渲染结果逐字节一致。
            // 文件系统返回顺序一变，易变段就"变了"，白付一次前缀失效。
            val children = runCatching {
                dir.listFiles()?.filter { it.isDirectory && it.name.lowercase() !in SKIP_DIRS }
            }.getOrNull() ?: return
            for (child in children.sortedBy { it.name }) {
                walk(root, child, depth + 1, out)
            }
        }
    
        private fun relative(root: File, f: File): String =
            runCatching { f.relativeTo(root).path }.getOrDefault(f.name)
    
        private fun render(files: List<Pair<String, String>>): String = buildString {
            append("## 工作区指令（目录里自带的规矩，优先于通用做法）\n\n")
            append("以下是工作区里的 AGENTS.md / CLAUDE.md，按**从外层到内层**排列。")
            append("内层的更具体，与它冲突时以内层为准。\n")
            var used = 0
            var truncated = false
            for ((path, text) in files) {
                if (used + text.length > MAX_CHARS) {
                    truncated = true
                    break
                }
                append("\n### ").append(path).append('\n')
                append(text).append('\n')
                used += text.length
            }
            if (truncated) {
                append("\n（超出 ").append(MAX_CHARS / 1024).append(" KB 预算，其余指令文件未注入。")
                append("需要时用 read_file 直接读对应目录的 AGENTS.md。）\n")
            }
        }
    }
    