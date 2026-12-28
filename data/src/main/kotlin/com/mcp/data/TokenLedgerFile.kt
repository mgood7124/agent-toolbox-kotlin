package com.mcp.data
    
    import android.content.Context
    import java.io.File
    
    /**
     * 会话的 **Token 记账账本**（`seq` + `cumulative`）的持久化。
     *
     * ## 为什么不复用流水文件
     *
     * 早先这两个值只活在内存里，播种时从流水分片的行里取 `max(seq)` / `max(cumulative)`。
     * 这带来一个直接后果：**清空流水 = 丢掉累计的唯一持久化来源**。于是同一个动作在重启
     * 前后给出两个数（清空后继续涨 vs 重启后归零），而用户要的恰恰是「累计」这个参考值 ——
     * 清掉明细小票，不该把总账也抹了。
     *
     * 所以账本独立成一个小文件，与流水分片同目录但不共享命名规则：
     *  - [TokenFlowStore.shardSeqOf] 只认 `<tag>_flow_<sid>_<6位序号>.jsonl`，不会把它当分片；
     *  - [TokenFlowStore.deleteAll] 只删分片，**清空流水不会碰它**；
     *  - [LocalStore.deleteSession] 删整个会话目录时会一并删除（那是「删会话」，语义不同）。
     *
     * ## 兼容老数据
     *
     * 老会话没有这个文件。读取返回 null，调用方回落到流水 watermark 播种（见
     * `SessionStateStore.TokenLedger.seed`），随后立刻写出一份账本 —— 下次就不必再扫流水。
     *
     * 文件内容就两个数字，几十字节：`{"seq":123,"cumulative":456789}`。
     */
    class TokenLedgerFile(
        private val ctx: Context,
        private val tag: String,
        private val sid: String,
    ) {

        companion object {
            /**
             * 账本文件名：`<tag>_ledger_<sid>.json`。
             *
             * 刻意**不**用 `_flow_` 段：`TokenFlowStore.shardSeqOf` 只认
             * `<tag>_flow_<sid>_<6位序号>.jsonl`，「清空流水」按那条规则删文件，
             * 因此账本不会被顺手删掉（这正是累计能在清空后保留的结构性保证）。
             */
            fun fileName(tag: String, sid: String): String = "${tag}_ledger_${sid}.json"
    
                /** 当前账本格式版本。 */
                const val VERSION_CURRENT = 2
    
                /**
                 * v1（无 `version` 字段）的累计是**污染值**，必须丢弃。
                 *
                 * v1 时 `TokenLedger.cumulative` 是一个进程级全局字段（所有会话共用一个数），
                 * 而 `persistLocked(sid)` 把这个全局值写进了**每个会话**的账本文件。
                 * 真机审计（2026-11-30）实测：会话 `3feae47a` 一条流水都没有，账本里却是
                 * 118,093,858；`6516af98` 流水求和 309 万、账本 1.24 亿。
                 *
                 * 这些文件已经在用户盘上了，光改代码不会让它们变对 —— 所以播种时按
                 * `version` 判断：< 2 的累计一律视为不存在，回落到流水 watermark 自愈，
                 * 下一笔账写回时自然升到 v2。**不删用户的文件**，只是不再采信那个字段。
                 */
                fun isLegacyCumulativePoisoned(version: Int): Boolean = version < VERSION_CURRENT
        }
    
        /** 账本文件路径：与流水分片同目录，文件名不与分片规则冲突。 */
        fun file(): File = File(LocalStore.sessionDirOf(ctx, tag, sid), fileName(tag, sid))
    
        /**
         * 读账本。文件不存在 / 内容损坏 / 字段缺失都返回 null（调用方回落到流水播种）。
         *
         * 刻意不抛异常：账本只是加速与参考值来源，读不到不该打断记账。
         */
        fun read(): TokenFlowStore.Watermark? = readSnapshot()?.let {
            TokenFlowStore.Watermark(seq = it.seq, cumulative = it.cumulative)
        }

        /**
         * 连版本号一起读出来。
         *
         * [read] 只给「值」，但播种时必须知道**这个累计可不可信**：v1 文件里的 cumulative
         * 是旧 bug 写进来的全进程累计，采信它等于给一个没花过钱的会话背上上亿 token。
         * 版本信息因此不能丢在读取层里。
         */
        fun readSnapshot(): Snapshot? {
            val f = file()
            if (!f.isFile) return null
            return runCatching {
                val o = org.json.JSONObject(f.readText())
                // 缺 version 字段 = v1 写的文件（那时还没这个字段）。
                val version = o.optInt("version", 1)
                Snapshot(
                    seq = o.optLong("seq", 0L),
                    // v1 的累计不可信：置 0，让调用方回落到流水 watermark 自愈。
                    // 不删用户的文件，下次写入自然升到 v2。
                    cumulative = if (isLegacyCumulativePoisoned(version)) 0L
                    else o.optLong("cumulative", 0L),
                    version = version,
                    // 会话累计缓存统计（分母 / 分子）。老文件没有这两个字段 → 0，
                    // 由调用方回落到「流水最新一行的 cacheStat*」自愈。
                    cachePrompt = o.optLong("cachePrompt", 0L),
                    cacheHit = o.optLong("cacheHit", 0L),
                )
            }.getOrNull()
        }

        /** 账本读取结果：值 + 写入时的格式版本（版本决定累计可不可信）+ 会话累计缓存统计。 */
        data class Snapshot(
            val seq: Long,
            val cumulative: Long,
            val version: Int,
            val cachePrompt: Long = 0L,
            val cacheHit: Long = 0L,
        )
    
        /**
         * 写账本（原子替换）。
         *
         * 必须原子：写到一半被杀会留下半截 JSON，下次 `read()` 解不出来 → 累计凭空回到 0，
         * 而这正是要消灭的那种「数字会跳」。走 [writeTextAtomically] 就不会有半截文件。
         */
        fun write(
            seq: Long,
            cumulative: Long,
            version: Int = VERSION_CURRENT,
            cachePrompt: Long = 0L,
            cacheHit: Long = 0L,
        ): Boolean = runCatching {
            val text = org.json.JSONObject()
                .put("seq", seq)
                .put("cumulative", cumulative)
                // 版本号必须落盘：读取靠它区分「v1 的污染累计」与「v2 的按会话累计」。
                .put("version", version)
                // 会话累计缓存统计也要落盘：它和 cumulative 一样是「总账」，
                // 只活在内存里的话冷启动就归零 → 看板「平均缓存」显示「—」。
                .put("cachePrompt", cachePrompt)
                .put("cacheHit", cacheHit)
                .toString()
            writeTextAtomically(file(), text)
        }.getOrDefault(false)
    }
    