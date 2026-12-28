package com.mcp.data

import android.content.Context
import java.io.File

/**
 * 某个会话的请求流水存储：按**体积**切成多个 JSONL 分片，并做容量上限淘汰。
 *
 * 为什么按体积切（而不是按小时）：
 * 单条流水内嵌完整请求报文（含全部工具 schema 与消息历史）+ 完整 SSE 响应帧，
 * 实测单行 1.9~2.5 MB。按小时切时，一小时内跑十几轮就能把单片顶到 80 MB 以上
 * （真机实测：83,306,109 B / 31 行），于是：
 *  - 全量扫描一次就是几十 MB IO；
 *  - 文件损坏要整份重写/丢失，没法只丢一段。
 * 按体积切之后单片有确定上界（默认 10 MB），扫描成本可预期。
 *
 * 容量上限（默认 100 MB）：写入后若超水位，从**最老**的分片开始删，直到回到水位以下，
 * 永不删当前正在写的分片。这就是「旧去新来」。
 *
 * 身份语义（重要）：淘汰会让「全局行号」整体前移，因此**行号不能当身份**。
 * 对外一律用会话内单调递增的 seq（落盘在每行 JSON 的 `seq` 字段里，由调用方写入）：
 *  - [tail] / [pageBefore] / [findBySeq] 全部以 seq 为锚；
 *  - 行号只在内部用于分片内定位，不跨调用暴露。
 *
 * **不兼容旧格式**：早先的 `<tag>_token_flow_<sid>.jsonl`（无后缀）与按小时的
 * `<tag>_flow_<sid>_yyyyMMdd_HH.jsonl` 都不再读取，也不做迁移 —— 用户明确要求不兼容。
 * 它们留在磁盘上占空间，由 [deleteLegacyTokenFlowFiles] 清理。
 */
class TokenFlowStore(
    private val ctx: Context,
    private val tag: String,
    private val sid: String,
) {

    private fun dir(): File = LocalStore.sessionDirOf(ctx, tag, sid)

    private fun prefix(): String = "${tag}_flow_${sid}_"

    /** 分片文件名：`<tag>_flow_<sid>_<seq:06d>.jsonl`。序号定长补零，字典序即写入序。 */
    private fun shardFile(shardSeq: Int): File =
        File(dir(), String.format("%s%06d.jsonl", prefix(), shardSeq))

    /** 从文件名解析分片序号；不是本会话的分片返回 null。 */
    private fun shardSeqOf(f: File): Int? {
        val p = prefix()
        val n = f.name
        if (!f.isFile || !n.startsWith(p) || !n.endsWith(".jsonl")) return null
        val mid = n.substring(p.length, n.length - ".jsonl".length)
        if (mid.length != SHARD_SEQ_DIGITS) return null
        return mid.toIntOrNull()
    }

    // ── 分片元信息（行数 / 字节数 / 首末 seq）──

    private data class ShardMeta(
        val file: File,
        val seq: Int,
        val lines: Int,
        val bytes: Long,
        val firstSeq: Long,
        val lastSeq: Long,
    )

    /** 扫描结果：按分片序号升序（= 写入顺序 = 时间顺序）。 */
    private data class Snapshot(val shards: List<ShardMeta>, val liveSeq: Int) {
        val totalBytes: Long get() = shards.sumOf { it.bytes }
        val totalLines: Int get() = shards.sumOf { it.lines }
        // 首末 seq 解析不到时是 -1，不能当成有效值往下传（会把「最老」判成 -1）。
        val minSeq: Long? get() = shards.firstOrNull { it.lines > 0 && it.firstSeq > 0 }?.firstSeq
        val maxSeq: Long? get() = shards.lastOrNull { it.lines > 0 && it.lastSeq > 0 }?.lastSeq
    }

    /**
     * 读一遍目录，得到分片的行数/字节数/首末 seq。
     *
     * 只做**顺序字节扫描**，不构造整行 String（单行可达数 MB，构造出来就是白占内存）：
     * 逐块找换行定位行边界，只在行首尾各取一小段解析 seq。
     */
    private fun snapshot(): Snapshot {
        val metas = ArrayList<ShardMeta>()
        dir().listFiles()?.forEach { f ->
            val s = shardSeqOf(f) ?: return@forEach
            metas.add(scanShard(f, s))
        }
        metas.sortBy { it.seq }
        val live = metas.lastOrNull()?.seq ?: 0
        return Snapshot(metas, live)
    }

    private fun scanShard(f: File, shardSeq: Int): ShardMeta {
        var lines = 0
        var firstSeq = -1L
        var lastSeq = -1L
        // 空行（并发追加留下的多余换行）不算一条流水，否则列表里会出现一行空白。
        var lineBytes = 0
        val bytes = runCatching { f.length() }.getOrDefault(0L)
        runCatching {
            f.inputStream().buffered(16 * 1024).use { input ->
                val buf = ByteArray(16 * 1024)
                val lineHead = java.io.ByteArrayOutputStream(HEAD_PROBE_BYTES)
                var headCount = 0
                var inLine = false
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    for (i in 0 until read) {
                        val b = buf[i]
                        if (!inLine) {
                            inLine = true
                            headCount = 0
                            lineHead.reset()
                        }
                        if (b == '\n'.code.toByte()) {
                            inLine = false
                            if (lineBytes > 0) {
                                lines++
                                val s = parseSeq(lineHead.toByteArray())
                                if (s > 0) {
                                    if (firstSeq < 0) firstSeq = s
                                    lastSeq = s
                                }
                            }
                            lineBytes = 0
                        } else {
                            lineBytes++
                            if (headCount < HEAD_PROBE_BYTES) {
                                lineHead.write(b.toInt())
                                headCount++
                            }
                        }
                    }
                }
                // 末尾无换行：最后一行也要计（空行不计）。
                if (inLine && lineBytes > 0) {
                    lines++
                    val s = parseSeq(lineHead.toByteArray())
                    if (s > 0) {
                        if (firstSeq < 0) firstSeq = s
                        lastSeq = s
                    }
                }
            }
        }
        return ShardMeta(f, shardSeq, lines, bytes, firstSeq, lastSeq)
    }

    /**
     * 从行首一小段里抠出 `"seq":<n>`。
     *
     * 只扫前 [HEAD_PROBE_BYTES] 字节：seq 是写入方放在最前面的字段，不值得为了它
     * 解析整行 JSON（一行 2.5 MB，解析一次就是一次大对象分配）。
     * 探不到（字段顺序变了/被截断）返回 -1，调用方退化为按行号处理。
     */
    /** 从已解码的行文本解析 seq（分页 / 定位路径用）。 */
    private fun parseSeq(line: String): Long =
        parseSeq(line.toByteArray(Charsets.ISO_8859_1))

    /** 从行首字节解析 seq（扫描路径用，避免整行解码）。 */
    private fun parseSeq(head: ByteArray): Long {
        if (head.isEmpty()) return -1L
        val s = String(head, Charsets.ISO_8859_1)
        val key = "\"seq\":"
        val at = s.indexOf(key)
        if (at < 0) return -1L
        var i = at + key.length
        while (i < s.length && s[i] == ' ') i++
        val start = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i == start) return -1L
        return s.substring(start, i).toLongOrNull() ?: -1L
    }

    // ── 写入 ──

    /**
     * 追加一条流水。[startedAtMs] 仅用于日志/兼容，不再决定分片（分片只由体积决定）。
     *
     * 语义：
     *  - 当前分片已达 [MAX_SHARD_BYTES] 就开新分片（"超过就下次新文件"）；
     *  - 单行超过阈值时允许该行独占一片（保证每片至少一行，不会无限开新片）；
     *  - 换片后若条数超过 [KEEP_LINES]，从最老分片开始删（"旧去新来"），永不删活动片。
     *
     * ⚠️ 保留策略是**条数**不是体积（2026-12 用户要求「不限制大小，只保留最后 10 条」）：
     * 单条再大也照存，不会因为「这一轮带了图」就被挤掉刚存下的历史。
     *
     * 全程在 lock 内：判定尺寸 → 可能换片 → 写入 → 淘汰 必须在同一临界区，
     * 否则并发写（前台流 + 后台流 + 子代理）会串片或丢行。
     */
    fun append(line: String, startedAtMs: Long): Long = appendStream(startedAtMs) { w -> w.write(line) }
    
        /**
         * 流式追加一条流水：不构造整行 String，边序列化边写盘。
         *
         * 为什么需要它：一条流水带 reqText（整份请求体，70 万 token 上下文实测 2.3 MB），
         * `append(line)` 要求调用方先 `entry.toString()` —— 那一步会分配 4.6 MB 的 char[]
         * + 2.3 MB 的 String（真机 15:08 OOM：`Failed to allocate a 4718600 byte allocation`）。
         * 这里让调用方直接把 JSON 写进 [write]（用 [com.mcp.llm.JsonStreamWriter]），
         * 峰值只有 8 KB 缓冲。
         *
         * 语义与 [append] 完全一致（分片判定 / 换片 / 缓存 / 按条数淘汰）。
         *
         * @param write 往给定 Writer 写**一行** JSON（不含换行；换行由本函数补）
         * @return 写入后的总量（字节）；失败 -1
         */
        fun appendStream(startedAtMs: Long, write: (java.io.Writer) -> Unit): Long = synchronized(lock) {
            runCatching {
                    dir().mkdirs()
                // 复用活动分片时**不扫描**（原注释承诺的行为，实现却无条件 snapshot 了一次）：
                // 一条流水写入就逐字节扫遍全会话分片，实测 9 个分片 / 90 MB → 每写一行扫 90 MB，
                // 看板一页 10 条就是 900 MB IO。缓存活动分片后，正常追加只剩一次长度检查。
                // 缓存是**类级**的（跨会话共享），命中前必须确认它属于本会话目录：
                // 否则 A 会话的缓存会把 B 会话的流水写进 A 的分片。
                var snap: Snapshot? = null
                var live = cachedLive?.takeIf { it.file.isFile && it.file.parentFile == dir() }
                if (live == null) {
                    snap = snapshot()
                    live = snap.shards.lastOrNull()
                }
                // 新分片序号 = 现有最大分片序号 + 1。**必须在 live 被清空之前算**：
                // 复用分支里 snap 为 null（没扫描），万一随后因超阈值换片，就只能靠 live.seq ——
                // 丢掉它会让 nextShardSeq 回落到 1，新流水直接写进 1 号老分片（覆盖已有数据）。
                val lastShardSeq = snap?.liveSeq ?: live?.seq ?: 0
                // 超过阈值就换片；空分片（0 行）直接复用，避免留下 0 字节垃圾。
                if (live != null && live.lines > 0 && live.bytes >= maxShardBytes) {
                    live = null
                }
                val nextShardSeq = lastShardSeq + 1
                val target = live?.file ?: shardFile(nextShardSeq.coerceAtLeast(1))
                target.parentFile?.mkdirs()
                val before = if (target.exists()) target.length() else 0L
                // 流式写：调用方给的 write 直接把 JSON 写进 Writer（不经整行 String）。
                    // 峰值只有 8KB 缓冲 —— 2.3MB reqText 不再需要先 entry.toString() 再写盘。
                    java.io.FileOutputStream(target, true).use { fos ->
                        val w = java.io.OutputStreamWriter(fos, Charsets.UTF_8)
                        if (before > 0) w.write("\n")
                        write(w)
                        w.flush()
                    }
                    // 把刚写的分片记成活动片（体积按「写入前后长度」推，不必重读一次）。
                val after = target.length()
                cachedLive = ShardMeta(
                    file = target,
                    seq = if (live != null) live.seq else nextShardSeq,
                    lines = (if (live != null) live.lines else 0) + 1,
                    bytes = after,
                    firstSeq = live?.firstSeq ?: -1L,
                    lastSeq = -1L,
                )
                // 总量缓存（类级、锁内）：这次写入让当前目录多了 (after - before) 字节。
                // 缓存未命中（首次写 / 换了会话目录）才做一次 snapshot；正常追加只做一次加减法。
                // 这是「X MB / 100MB」水位能随每条流水实时刷新的前提 ——
                // 原来只有拉页（restore / getTokenFlowPage）时才算，看板跑完一轮数字不动。
                val dirPath = dir().absolutePath
                var total = if (cachedTotalDir == dirPath && cachedTotal >= 0L) cachedTotal
                    else (snap?.totalBytes ?: snapshot().totalBytes)
                total = (total + (after - before)).coerceAtLeast(0L)
                cachedTotal = total
                cachedTotalDir = dirPath
                // 按条数淘汰：**每次 append 后都检查**（旧实现只在换片时跑 → 单片 16 行时永远不淘汰，
                // 实测磁盘上 16/18/280 行都还在）。evictIfNeeded 自己会刷新 cachedTotal / cachedLive。
                evictIfNeeded(snapshot())
                cachedTotal
        }.getOrDefault(-1L)
    }

    /**
     * 按**条数**淘汰：只保留最后 [KEEP_LINES] 条流水（**按行**，不是按分片）。
     *
     * ## 为什么不再按体积（2026-12 用户要求）
     *
     * 用户明确「不去限制大小，只保留最后 10 条」。体积水位（原 512 MB）与「保留 10 条」
     * 是两套语义，同时存在会互相打架：一轮 4 MB 时 10 条只占 40 MB，体积闸门永远不触发；
     * 而某轮带图撑到 200 MB 时体积闸门又会把**刚存下的历史**删掉，
     * 与「保留最后 10 条」直接矛盾。所以这里只认条数，体积只作统计展示。
     *
     * ## 为什么改成按行淘汰（2026-12 修）
     *
     * 旧实现按**分片**删（[planEviction]：删掉这一片后剩余仍 ≥ KEEP_LINES 才删），
     * 而换片阈值是 32 MB（一行 ~670 KB → 一片能装 ~48 行）→ 单片 16 行时删片后剩 0 < 10
     * → 一片都不删 → 实测磁盘上 16 行 / 18 行 / 280 行都还在，「保留 10 条」形同虚设。
     *
     * 现在：总行数超过 KEEP_LINES 时，把**最后 KEEP_LINES 行**读出来重写到一个新分片，
     * 删掉其余所有分片。行内容原样保留（seq 不变），只是把更老的整段丢掉。
     */
    private fun evictIfNeeded(snap: Snapshot) {
        val dirPath = dir().absolutePath
        if (snap.totalLines <= KEEP_LINES) {
            cachedTotal = snap.totalBytes
            cachedTotalDir = dirPath
            return
        }
        // 流式重写（2026-12 治本）：旧实现先把最后 10 行读成 List<String>（每行 1.6MB →
        // 16MB），再 joinToString（又 16MB），再 writeText（又 16MB）→ 每次 append 峰值 48MB。
        // 而 evictIfNeeded 是**每次 append 都跑**（见 appendStream）→ 每轮 48MB 峰值 →
        // 堆 512MB 被填满（真机 19:19 / 19:41 两次 OOM，hprof 里 35 份 entry 的 JSON = 56MB）。
        // 现在改成：从文件尾倒着数出最后 KEEP_LINES 行的起始偏移，然后**流式复制**这一段
        // 到新分片 —— 峰值只有 8KB 缓冲，与行大小无关。
        val keepFrom = tailStartOffset(snap, KEEP_LINES)
        if (keepFrom < 0) {
            cachedTotal = snap.totalBytes
            cachedTotalDir = dirPath
            return
        }
        // 新分片序号 = 现有最大 + 1（不覆盖任何现有分片，写完再删旧的）。
        val nextSeq = (snap.shards.lastOrNull()?.seq ?: 0) + 1
        val target = shardFile(nextSeq)
        val written = runCatching {
            target.parentFile?.mkdirs()
            copyTailTo(snap, keepFrom, target)
            true
        }.getOrDefault(false)
        if (!written) {
            // 重写失败：保持原样（宁可多留，不可丢数据）。
            cachedTotal = snap.totalBytes
            cachedTotalDir = dirPath
            return
        }
        // 删掉除 target 以外的所有分片（旧数据已被 keep 覆盖）。
        for (m in snap.shards) {
            if (m.file.absolutePath != target.absolutePath) {
                runCatching { m.file.delete() }
            }
        }
        // 刷新缓存：活动片 = 新写的 target，总量 = 它的字节数。
        val bytes = runCatching { target.length() }.getOrDefault(0L)
        cachedLive = ShardMeta(
            file = target,
            seq = nextSeq,
            lines = KEEP_LINES,
            bytes = bytes,
            firstSeq = -1L,
            lastSeq = -1L,
        )
        cachedTotal = bytes
        cachedTotalDir = dirPath
    }

    // ── 读取（一律以 seq 为锚）──

    /**
     * 一次扫描取齐的元信息。
     *
     * 为什么要打包：count / bytes / oldestSeq 各自都要 [snapshot] 一次，而 snapshot 是
     * **全目录逐字节扫描**。分页接口若分开调，就是 4 遍全量扫描（100 MB 数据 = 400 MB IO）。
     */
    data class Stats(
        /** 当前**可读**条数（已被淘汰的历史不在其中）。 */
        val count: Int,
        /** 当前磁盘占用字节数（仅统计展示；**不参与淘汰**，保留策略按条数）。 */
        val bytes: Long,
        /** 保留条数上限（= [KEEP_LINES]），供 UI 显示「N / 10 条」。 */
        val keepLines: Int,
        /** 现存最老一条的 seq；无数据为 0。 */
        val oldestSeq: Long,
        /** 现存最新一条的 seq；无数据为 0。 */
        val newestSeq: Long,
    )

    /** 一次扫描取齐所有元信息（见 [Stats] 的说明）。 */
    fun stats(): Stats {
        val snap = snapshot()
        return Stats(
            count = snap.totalLines,
            bytes = snap.totalBytes,
            keepLines = keepLines,
            oldestSeq = snap.minSeq ?: 0L,
            newestSeq = snap.maxSeq ?: 0L,
        )
    }

    /** 当前**可读**流水条数（已被淘汰的历史不在其中，其最老 seq 见 [oldestSeq]）。 */
    fun count(): Int = snapshot().totalLines

    /** 当前磁盘占用字节数（用于「X MB / 100MB」水位显示）。 */
    fun bytes(): Long = snapshot().totalBytes

    /** 保留条数上限，供 UI 显示「N / 10 条」。 */
    fun keepLines(): Int = keepLines

    /** 现存最老一条的 seq；无数据返回 null。 */
    fun oldestSeq(): Long? = snapshot().minSeq

    /** 现存最新一条的 seq；无数据返回 null。 */
    fun newestSeq(): Long? = snapshot().maxSeq

    /**
     * 一次顺序扫描取齐「已落盘的最大 seq / 最大 cumulative」，作为看板记账的**播种基线**。
     *
     * 为什么需要它：`tokenBoardSeq` / `tokenBoardCumulative` 原先只是内存字段，进程重启
     * （或换一个 ChatBridge 实例）就从 0 重新数。而流水文件是持久的，于是同一份文件里
     * 出现「旧行 seq=283，新行 seq=1」，累计也从 4003658 掉回 204630 —— 前端按 seq
     * upsert / 翻页按 seq 比较，撞上这种倒退就会张冠李戴（旧行被当新行覆盖、翻页整片跳过）。
     *
     * 只扫「seq / cumulative」两个字段：两者都是写入方放在行首的键，逐字节扫过去即可，
     * 不构造整行 String（单行可达数 MB）。
     *
     * 与磁盘上已有的重复 seq 无关：本函数只取 max，**不改任何既有数据**。
     */
    fun watermark(): Watermark {
        var maxSeq = 0L
        var maxCum = 0L
        var cachePrompt = 0L
        var cacheHit = 0L
        val snap = snapshot()
        for (m in snap.shards) {
            if (m.lines <= 0) continue
            runCatching {
                m.file.bufferedReader().use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) continue
                        extractSeqFromLine(line)?.let { if (it > maxSeq) maxSeq = it }
                        extractCumulativeFromLine(line)?.let { if (it > maxCum) maxCum = it }
                        // 顺手把「上游真报了缓存字段」那些轮的 prompt / hit 加起来：
                        // 同一次扫描，不多读一个字节。会话累计缓存统计的兜底来源。
                        extractPromptAndCacheHit(line)?.let { (p, h) ->
                            cachePrompt += p
                            cacheHit += h
                        }
                    }
                }
            }
        }
        return Watermark(maxSeq, maxCum, cachePrompt, cacheHit)
    }

    /**
     * 从整行文本里抠出 `"prompt":<n>` 与 `"cacheHit":<n>`（顶层字段，写在 reqText 之前）。
     *
     * 只认 `cacheHit >= 0` 且 `prompt > 0` 的轮次 —— `cacheHit = -1` 是「上游没报缓存字段」，
     * 把它当 0 命中会把累计命中率凭空拉低（与 ChatBridge 的统计口径一致）。
     */
    private fun extractPromptAndCacheHit(line: String): Pair<Long, Long>? {
        val at = line.indexOf("\"prompt\":")
        if (at < 0) return null
        val prompt = readLongAt(line, at + 9) ?: return null
        val ch = line.indexOf("\"cacheHit\":")
        if (ch < 0) return null
        val hit = readLongAt(line, ch + 11) ?: return null
        if (prompt <= 0L || hit !in 0L..prompt) return null
        return prompt to hit
    }

    /**
     * [watermark] 的返回值。seq / cumulative 只有下界语义（0 = 盘上没有任何可解析的值）。
     *
     * [cachePrompt] / [cacheHit] 是**现存流水**里「上游真报了缓存字段」那些轮的 prompt / hit 之和 ——
     * 会话累计缓存统计的兜底来源（账本文件里没有这两个字段的老会话靠它自愈）。
     */
    data class Watermark(
        val seq: Long,
        val cumulative: Long,
        val cachePrompt: Long = 0L,
        val cacheHit: Long = 0L,
    )

    /**
     * 从整行文本里抠出 `"seq":<n>`；没有返回 null。
     *
     * 只在行首 [HEAD_PROBE_BYTES] 字节内找 —— seq 是写入方放在最前面的字段，
     * 全行 indexOf 在 2.5 MB 的行上会白扫一遍。
     */
    private fun extractSeqFromLine(line: String): Long? {
        val at = line.indexOf("\"seq\":")
        if (at < 0 || at > HEAD_PROBE_BYTES) return null
        return readLongAt(line, at + 6)
    }

    /** 从整行文本里抠出 `"cumulative":<n>`；没有返回 null。 */
    private fun extractCumulativeFromLine(line: String): Long? {
        val at = line.indexOf("\"cumulative\":")
        if (at < 0) return null
        return readLongAt(line, at + 13)
    }

    /** 从 [start] 起读一个十进制整数（允许前导空格与负号）。 */
    private fun readLongAt(s: String, start: Int): Long? {
        var i = start
        while (i < s.length && s[i] == ' ') i++
        var sign = 1
        if (i < s.length && s[i] == '-') { sign = -1; i++ }
        val from = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i == from) return null
        return s.substring(from, i).toLongOrNull()?.let { it * sign }
    }

    /** 取最新 [count] 条原始行，**最新的在前**（与列表展示顺序一致）。 */
    fun tail(count: Int): List<String> = tailWithSnap(snapshot(), count)

    /** [tail] 的内部实现：复用已算好的 [snap]，避免重复扫目录（evictIfNeeded 每次 append 都要用）。 */
    private fun tailWithSnap(snap: Snapshot, count: Int): List<String> {
        if (count <= 0) return emptyList()
        val out = ArrayList<String>(minOf(count, snap.totalLines))
        for (m in snap.shards.reversed()) {
            if (out.size >= count) break
            if (m.lines <= 0) continue
            val need = minOf(m.lines, count - out.size)
            val lines = readTailOfShard(m.file, need)
            for (i in lines.indices) out.add(lines[lines.size - 1 - i])
        }
        return out
    }

    /**
     * 按 seq 分页：返回 **seq < [beforeSeq]** 的最新 [limit] 条，最新的在前。
     *
     * [beforeSeq] 为 null 表示从最新开始（首屏）。
     * 淘汰会让行号漂移，但 seq 不会，所以翻页只认 seq。
     */
    fun pageBefore(beforeSeq: Long?, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val snap = snapshot()
        val out = ArrayList<String>(limit)
        outer@ for (m in snap.shards.reversed()) {
            if (m.lines <= 0) continue
            // 整片都比游标新（最小 seq 都不小于 beforeSeq）→ 整片跳过，不读盘。
            if (beforeSeq != null && m.firstSeq > 0 && m.firstSeq >= beforeSeq) continue
            val lines = readAllLines(m.file)
            for (i in lines.indices.reversed()) {
                val s = parseSeq(lines[i])
                if (beforeSeq != null && s > 0 && s >= beforeSeq) continue
                out.add(lines[i])
                if (out.size >= limit) break@outer
            }
        }
        return out
    }

    /** 按 seq 取单条原始行；已淘汰或不存在返回 null。 */
    fun findBySeq(seq: Long): String? {
        if (seq <= 0) return null
        val snap = snapshot()
        for (m in snap.shards.reversed()) {
            if (m.lines <= 0) continue
            // 分片首末 seq 已能排除大部分分片，省掉整片读。
            if (m.firstSeq > 0 && m.lastSeq > 0 && (seq < m.firstSeq || seq > m.lastSeq)) continue
            val lines = readAllLines(m.file)
            for (i in lines.indices.reversed()) {
                if (parseSeq(lines[i]) == seq) return lines[i]
            }
        }
        return null
    }

    /**
     * 兼容旧调用方（按全局行号取）：行号只在**当前快照**内有效，
     * 淘汰后同一行号会指向别的条目，新代码请改用 [findBySeq]。
     */
    @Deprecated("行号会随淘汰漂移，用 findBySeq(seq)")
    fun readLine(globalIndex: Int): String? {
        val snap = snapshot()
        if (globalIndex < 0 || globalIndex >= snap.totalLines) return null
        var rest = globalIndex
        for (m in snap.shards) {
            if (m.lines <= 0) continue
            if (rest < m.lines) return readAllLines(m.file).getOrNull(rest)
            rest -= m.lines
        }
        return null
    }

    private fun readAllLines(f: File): List<String> = runCatching { f.readLines() }.getOrDefault(emptyList())

    /**
     * 从最后的分片**倒着**数出最后 [keepLines] 行的起始偏移（文件内绝对偏移）。
     *
     * 为什么需要它：旧实现把最后 10 行读成 List<String>（每行 1.6MB）再 joinToString 再 writeText
     * → 每次 append 峰值 48MB。这里只**数换行符**（不读整行内容），再让 [copyTailTo] 流式复制。
     *
     * 只在「最后一个分片的行数 >= keepLines」时可用（常见情况）；否则返回 -1（调用方退回旧逻辑）。
     */
    private fun tailStartOffset(snap: Snapshot, keepLines: Int): Long {
        val last = snap.shards.lastOrNull { it.lines > 0 } ?: return -1L
        if (last.lines < keepLines) return -1L
        return runCatching {
            java.io.RandomAccessFile(last.file, "r").use { raf ->
                val len = raf.length()
                if (len <= 0L) return@use -1L
                // 从文件尾倒着读，数出 keepLines 个换行符 → 第 keepLines 个换行的下一个字节就是起始。
                var pos = len - 1
                var newlines = 0
                val buf = ByteArray(64 * 1024)
                while (pos >= 0) {
                    val chunk = minOf(buf.size.toLong(), pos + 1).toInt()
                    val start = pos - chunk + 1
                    raf.seek(start)
                    raf.readFully(buf, 0, chunk)
                    for (i in chunk - 1 downTo 0) {
                        if (buf[i] == '\n'.code.toByte()) {
                            newlines++
                            if (newlines == keepLines) return@use start + i + 1
                        }
                    }
                    pos = start - 1
                }
                // 行数不够（或没有换行）→ 退回旧逻辑
                -1L
            }
        }.getOrDefault(-1L)
    }

    /**
     * 把「最后一个分片从 [fromOffset] 到文件尾」这段**流式复制**到 [target]。
     *
     * 峰值只有 8KB 缓冲（旧实现 joinToString 16MB + writeText 16MB）。
     */
    private fun copyTailTo(snap: Snapshot, fromOffset: Long, target: File) {
        val last = snap.shards.lastOrNull { it.lines > 0 } ?: return
        java.io.FileInputStream(last.file).use { input ->
            input.channel.position(fromOffset)
            java.io.FileOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    /** 读某分片最后 [need] 行（正序返回）。 */
    private fun readTailOfShard(f: File, need: Int): List<String> {
        val out = ArrayDeque<String>(need)
        runCatching {
            f.bufferedReader().use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    out.addLast(line)
                    if (out.size > need) out.removeFirst()
                }
            }
        }
        return out.toList()
    }

    /** 删除本会话全部分片。 */
    fun deleteAll() {
        synchronized(lock) {
            runCatching {
                dir().listFiles()?.forEach { f ->
                    if (shardSeqOf(f) != null) f.delete()
                }
            }
            // 清空后总量归零（缓存不刷新的话，水位会一直停在旧值直到下次拉页）。
            if (cachedTotalDir == dir().absolutePath) {
                cachedTotal = 0L
            }
        }
    }

    companion object {
        /**
         * 单片目标体积：32 MB。超过就开新文件。
         *
         * 2026-12 从 10 MB 抬高：用户要求「原文存盘」后取消了 256K 单行截断，
         * 单行回到 1.9~2.5 MB 量级 —— 10 MB 分片只装得下 4 条，
         * 看板「最新 10 条」就要横跨 3 个分片，每次拉页都要扫更多文件。
         * 32 MB 让单分片装得下 10~15 条，与看板页大小对齐。
         *
         * ⚠️ 这**只是分片切分点，不是保留上限**：单行再大也照存（允许该行独占一片）。
         * 保留多少条由 [KEEP_LINES] 决定。
         */
        const val MAX_SHARD_BYTES: Long = 32L * 1024 * 1024

        /**
         * 单会话流水**保留条数**：10。超出后从最老分片删起。
         *
         * 2026-12 用户要求：「请求流水存盘也保留最后 10 条，就是不去限制它的大小」。
         * 于是保留策略从「体积水位」换成「条数」：单条多大都照存，只数条数。
         * 与看板页大小（TOKEN_FLOW_PAGE_SIZE = 10）对齐，用户看到的正好是磁盘上留着的那些。
         *
         * 淘汰粒度是**分片**：删一片意味着删掉比 [KEEP_LINES] 更老的一整段，
         * 判据见 [evictIfNeeded]（删后仍 ≥ KEEP_LINES 才删）。
         *
         * 与原来 100 MB / 512 MB 体积闸门的关系：那条闸门已**删除**。
         * 两套语义同时存在会互相打架（一轮 4 MB 时体积闸门永不触发；
         * 一轮带图 200 MB 时体积闸门又会删掉刚存下的历史，与「保留 10 条」矛盾）。
         * 体积现在只作统计展示（[Stats.bytes]），不再参与淘汰。
         */
        const val KEEP_LINES: Int = 10

        /** 分片序号定长位数（决定了单会话最多 100 万个分片，够用）。 */
        const val SHARD_SEQ_DIGITS: Int = 6

        /** 行首探测 seq 的字节窗口。 */
        private const val HEAD_PROBE_BYTES: Int = 256

        /**
         * 活动分片缓存（**类级**，与 [lock] 同生命周期、同在锁内读写）。
         *
         * 只缓存「最近一次追加的那个分片」的元信息，用来跳过 [snapshot] 的全目录扫描；
         * 命中条件三条（见 `append`）：文件还存在、父目录就是本会话目录、未超单片阈值。
         * 任一条不满足就回落到扫描 —— 缓存只是加速，正确性不依赖它。
         *
         * 放在类级而非实例级：同一会话可能被多个 TokenFlowStore 实例同时写
         * （每个 ChatBridge 自己 new 一个），实例级缓存会各记各的、互相看不见。
         * 反过来，类级缓存是**跨会话共享**的，所以命中前必须校验会话目录（见上面的注释）。
         */
        @Volatile
        private var cachedLive: ShardMeta? = null

        /**
         * 上一次算好的「本会话流水总量（字节）」缓存 + 它属于哪个会话目录。
         *
         * 为什么要有它：水位要随每条流水实时刷新（前端 renderFlowUsage），而 [stats] 里的
         * bytes 是 [snapshot] 全目录逐字节扫出来的 —— 每写一条流水扫一遍 90 MB 不可接受。
         * 所以 append 直接维护总量：写入加 (after-before)，换分片淘汰后按删掉的字节扣。
         * 只作**显示用近似值**：与真实磁盘占用最多差一个正在写的分片（尚未 flush 的部分）。
         * 命中前必须校验目录（与 [cachedLive] 同理：类级缓存跨会话共享）。
         */
        @Volatile
        private var cachedTotal: Long = -1L

        @Volatile
        private var cachedTotalDir: String? = null

        /**
         * 写入/淘汰的互斥。
         *
         * 用**类级**共享锁而不是每会话一把：一个会话的扫描只有几毫秒，而「并发写串片」
         * 一旦发生就是数据损坏。宁可让不同会话的流水写入串行，也不赌它们恰好不撞。
         */
        private val lock = Any()

        private val maxShardBytes: Long get() = MAX_SHARD_BYTES
        private val keepLines: Int get() = KEEP_LINES

        /**
         * 按条数决定要删哪些分片（纯函数，无 IO，可直接 JVM 单测）。
         *
         * ⚠️ 2026-12 起 [evictIfNeeded] 已改成**按行**淘汰（重写保留最后 KEEP_LINES 行），
         * 不再调用本函数；保留它是因为 [FlowShardNamingTest] 仍在测这套分片级判据。
         *
         * 输入是**按写入顺序排列**的各分片行数。返回要删的分片下标（从最老开始）。
         *
         * 两条硬约束：
         *  1. **绝不删活动分片**（[liveIndex]，正在写入的那片）；
         *  2. **绝不把最近 [keepLines] 条删掉** —— 删一片的前提是「删掉后剩余条数仍 ≥ keepLines」。
         *
         * 粒度是分片而不是行：删片意味着「删掉比 keepLines 更老的一整段」。
         * 若最近 keepLines 条恰好横跨多个分片，这些分片都会保留（宁可多留，不可少留）。
         */
        internal fun planEviction(
            shardLines: List<Int>,
            liveIndex: Int,
            keepLines: Int,
        ): List<Int> {
            var remaining = shardLines.sum()
            if (remaining <= keepLines) return emptyList()
            val doomed = ArrayList<Int>()
            for (i in shardLines.indices) {
                if (remaining - shardLines[i] < keepLines) break
                if (i == liveIndex) continue
                doomed.add(i)
                remaining -= shardLines[i]
            }
            return doomed
        }

        /**
             * 从一行流水 JSON 里**字节级剥掉** reqText / respText 两个大字段（不 JSON.parse 整行）。
             *
             * 为什么需要它：一行带 reqText（整份请求体，70 万 token 实测 2.3 MB）。
             * `JSONObject(line)` 会把 2.3 MB 解析成 String + 对象（restoreTokenFlow 一次读 10 行
             * = 23 MB 字符串 + 10 个 JSONObject）—— 堆紧张时这是压垮骆驼的一根稻草。
             *
             * 做法：两个字段都在行尾（entry 构造顺序：reqText → respText 最后 put），
             * 找到第一个出现的位置截断 + 补 `}`。实测 670 KB 行 → 631 字节合法 JSON，
             * 字段与 `JSONObject(line)` 去掉两字段后**完全一致**（27 个字段）。
             *
             * 找不到（子 Agent 行 / 字段顺序变了）→ 原样返回，调用方照常解析。
             */
            fun stripBigFields(line: String): String {
                val a = line.indexOf("\"reqText\"")
                val b = line.indexOf("\"respText\"")
                val cut = listOf(a, b).filter { it > 0 }.minOrNull() ?: return line
                // 截到字段前，去掉尾逗号，补 } 闭合
                var end = cut
                while (end > 0 && (line[end - 1] == ',' || line[end - 1] == ' ')) end--
                return line.substring(0, end) + "}"
            }
    
            /**
             * 删除旧格式流水文件，返回释放的字节数。
         *
         * 覆盖两代旧格式：
         *  - `<tag>_token_flow_<sid>.jsonl`（单体文件，可达数百 MB）；
         *  - `<tag>_flow_<sid>_yyyyMMdd_HH.jsonl`（按小时分片，单片实测可达 83 MB）。
         * 新代码只读 `<tag>_flow_<sid>_<seq:06d>.jsonl`，这些旧文件不做迁移。
         */
        fun deleteLegacyTokenFlowFiles(ctx: Context, tag: String, sid: String): Long {
            val dir = LocalStore.sessionDirOf(ctx, tag, sid)
            val single = File(dir, "${tag}_token_flow_${sid}.jsonl")
            var freed = 0L
            runCatching {
                if (single.isFile) {
                    freed += single.length()
                    single.delete()
                }
            }
            // 按小时的旧分片：<tag>_flow_<sid>_yyyyMMdd_HH.jsonl（8 位日期 + 下划线 + 2 位小时）。
            val hourly = Regex("^" + Regex.escape("${tag}_flow_${sid}_") + "\\d{8}_\\d{2}\\.jsonl\$")
            runCatching {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && hourly.matches(f.name)) {
                        freed += f.length()
                        f.delete()
                    }
                }
            }
            return freed
        }
    }
}
