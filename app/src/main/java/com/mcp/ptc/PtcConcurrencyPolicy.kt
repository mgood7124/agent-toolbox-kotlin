package com.mcp.ptc

/**
 * PTC 程序内子调用的**并发契约**（对齐 dsh 的 executionMode / isConcurrencySafe）。
 *
 * ## 为什么需要它
 *
 * 官方 harness 的 SDK 段写着：互不依赖的只读调用可以在一个 run_code 里用 Promise.all 并发；
 * 而我们的 SDK 段是**纯同步契约**（Rhino in-JVM，不支持 await），也从未教过「批量」。
 * 于是模型面对「读 5 个文件」这类任务时只有两个选择：多发几次 run_code，
 * 或在一个程序里串行调 —— 前者让「程序内调用」这件事失去意义，后者白白多花几轮往返。
 * 我们观察到的「PTC 内调用工具比官方少一次」正是这个缺口。
 *
 * ## 语义（与官方一致）
 *
 * - **并发安全（parallel）**：只读、无副作用、彼此不干扰 → 可重叠执行。
 * - **独占（exclusive）**：有副作用或顺序敏感 → 各自单独跑，成为**屏障**：
 *   它前后的并发批次不会与它重叠。
 * - **默认 exclusive**。认不出来的工具一律当独占 —— 猜错的代价是数据竞争，
 *   而漏判成并发的代价只是慢一点。
 *
 * ## 为什么不用 Promise.all
 *
 * Rhino 不支持 await/Promise（见 PtcPresentation 的同步契约），强行引入会与
 * 「不要写 await/Promise」那条硬约束正面撞车。因此这里给的是一个**显式的批量原语**
 * tools.parallel([...])：语义清楚、无需 Promise 语义参与。
 */
object PtcConcurrencyPolicy {

    /**
     * 一个 run_code 程序内最多同时跑几个子调用（对齐官方 maxParallelSubCalls 的默认值）。
     *
     * 为什么要有上限：官方也是默认 10 并可配。不设限的话，一次 200 条的批量
     * 会开出 200 个线程 —— 在手机上那是 ANR，不是提速。
     *
     * 官方文档说这个值 `1` 可退化成严格串行；我们同样接受（见 [clampParallel]）。
     */
    const val MAX_PARALLEL_SUB_CALLS: Int = 10

    /**
     * 把请求的并发度夹到 [1, MAX_PARALLEL_SUB_CALLS]。
     *
     * 非正数一律当 1（串行）：传 0 或负数的意图不可能是「零并发」，
     * 猜成「不并发」会让那批调用一个都不跑，静默返回空结果。
     */
    fun clampParallel(requested: Int): Int =
        if (requested <= 0) 1 else if (requested > MAX_PARALLEL_SUB_CALLS) MAX_PARALLEL_SUB_CALLS else requested

    /**
     * 已知只读工具（可并发）。
     *
     * 判据三条，缺一不可：
     * 1. 不写盘、不删文件、不改任何宿主状态；
     * 2. 不依赖「上一次调用留下的东西」；
     * 3. 单独调用与并发调用结果一致。
     *
     * 新增条目前请逐条对照上面三条。**这里只列我们真正审过的** ——
     * 宁可让某个只读工具走独占（慢一点），也不要错标成并发安全。
     */
    private val PARALLEL_SAFE: Set<String> = setOf(
        // 文件与搜索（纯读）
        "read_file", "list_files", "grep", "search_files", "glob",
        // 元信息
        "tool_catalog", "list_todos", "saf_list_roots",
        // 联网只读（无副作用；每次都是一次独立请求）
        "web_search", "http_request",
    )

    /**
     * 永远独占的工具，即便名字看起来像只读。
     *
     * 这些要么改状态，要么本身就是「进程 / 终端 / 后台任务」这类独占资源：
     * 并发跑它们等于自己和自己抢。其中 run_bash 尤其关键 ——
     * 持久 shell 是**每会话一个**的游标，并发两条命令必然互相串味。
     */
    private val ALWAYS_EXCLUSIVE: Set<String> = setOf(
        // 有副作用的写入
        "write_file", "delete_file", "multi_edit", "edit_file", "search_replace",
        "undo_edit", "delete_range", "move_file", "copy_file",
        // shell / 进程：持久 shell 是每会话一个的游标，并发必然串味
        "run_bash", "run_bash_persistent", "run_bash_bg", "run_root",
        "bash_task_kill",
        // 会话状态机
        "ask_user", "todo_write", "add_todo", "update_todo", "delete_todo",
    )

    /**
     * 某个工具能否与其它调用重叠执行。
     *
     * @param toolName 工具名
     * @return true = 并发安全；false = 独占（默认）
     */
    fun isParallelSafe(toolName: String): Boolean {
        if (toolName in ALWAYS_EXCLUSIVE) return false
        return toolName in PARALLEL_SAFE
    }

    /**
     * 一批子调用该并发到什么程度。
     *
     * **按提交顺序切段**：连续的并发安全调用合成一段并行跑；遇到独占调用就断开，
     * 它自己独占一段。于是「读 A、读 B、写 C、读 D」= [A 与 B 并行] → [C] → [D]，
     * 与官方「mutating calls form barriers」一致。
     *
     * @param names 按提交顺序排列的工具名
     * @return 每个下标所属段的 id；同 id 可并行，id 递增即遇到屏障
     */
    fun segment(names: List<String>): IntArray {
        val seg = IntArray(names.size)
        var cur = 0
        for (i in names.indices) {
            // 独占调用自己一段：先结算当前段，再独占开新段。
            if (!isParallelSafe(names[i])) {
                cur++
                seg[i] = cur
                cur++
            } else {
                seg[i] = cur
            }
        }
        return seg
    }
}