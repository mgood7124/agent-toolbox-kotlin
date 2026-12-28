package com.mcp.memory

import android.content.Context
import com.mcp.LogStore
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 每日回忆的**批处理调度**：一次只处理一个会话，处理完再挑下一个。
 *
 * 为什么不是一个会话塞完就"万事大吉"：把当天 40 个会话拼成一份摘录，模型会把注意力
 * 平均分给所有会话，长会话被短会话淹没；而且一旦中途失败，无法回答「哪个会话已经处理过」。
 * 逐个处理则天然可断点续跑，每一个会话的产物也都能单独归因。
 *
 * 三条硬规则（用户视角的「方便好用」靠它们兜住）：
 *  1. **忙碌的不碰**：正在生成回答的会话内容还在变，读了也是半截；本轮记进 [State.skipped]，
 *     下次触发时优先补上。
 *  2. **最近优先**：当天 `updatedAt` 倒序，用户刚聊完的最先被总结。
 *  3. **一次一个**：串行推进；每个源会话用**独立载体**，跑完即删 —— 载体不会带着
 *     前几轮的素材进入下一轮，上下文恒定在一个会话的大小。
 *
 * 状态落在 `files/memory/recall-run-yyyy-MM-dd.json`：进程被杀、用户切走再回来，
 * 都能从上次的位置继续，而不是把已经总结过的会话再喂一遍。
 */
object RecallRun {

    /** 单个会话的处理上限。超时不是错误，是「模型一直没停」，记一笔跳过、留给下次。 */
    private const val SEND_TIMEOUT_MS = 8 * 60 * 1000L

    /** 发之前等载体会话空闲的上限（它可能还在跑上一条）。 */
    private const val IDLE_WAIT_MS = 2 * 60 * 1000L

    /** 轮询间隔与「连续几次空闲才算真的结束」。 */
    private const val POLL_MS = 1200L
    private const val STABLE_TICKS = 3

    /** 发送后先给 claimSend 一点时间把 isBusy 置起来，避免把「还没开始」读成「已经结束」。 */
    private const val SEND_WARMUP_MS = 1500L

    data class Record(val sessionId: String, val title: String, val ok: Boolean, val note: String = "")

    data class State(
        val date: String,
        var carrierId: String = "",
        val done: MutableSet<String> = linkedSetOf(),
        val skipped: MutableSet<String> = linkedSetOf(),
        val records: MutableList<Record> = mutableListOf(),
        /** 发起时库里已有的当天回忆条目；等新条目落库后才删，失败不丢数据。 */
        val oldIds: MutableSet<String> = linkedSetOf(),
        var replaced: Boolean = false,
        var finished: Boolean = false,
    )

    // ─────────────────────── 状态持久化 ───────────────────────

    private fun file(ctx: Context, date: String): File =
        File(File(ctx.applicationContext.filesDir, "memory"), "recall-run-" + date + ".json")

    fun load(ctx: Context, date: String): State {
        val f = file(ctx, date)
        if (!f.exists()) return State(date)
        return runCatching {
            val o = JSONObject(f.readText())
            State(
                date = date,
                carrierId = o.optString("carrierId"),
                done = o.optJSONArray("done").toStringSet(),
                skipped = o.optJSONArray("skipped").toStringSet(),
                records = o.optJSONArray("records").toRecords(),
                oldIds = o.optJSONArray("oldIds").toStringSet(),
                replaced = o.optBoolean("replaced", false),
                finished = o.optBoolean("finished", false),
            )
        }.getOrElse {
            LogStore.w("RECALL", "批处理状态读取失败（按新的一轮处理）: " + it.message)
            State(date)
        }
    }

    fun save(ctx: Context, st: State) {
        runCatching {
            val o = JSONObject()
            o.put("carrierId", st.carrierId)
            o.put("done", JSONArray(st.done.toList()))
            o.put("skipped", JSONArray(st.skipped.toList()))
            o.put("oldIds", JSONArray(st.oldIds.toList()))
            o.put("replaced", st.replaced)
            o.put("finished", st.finished)
            val arr = JSONArray()
            st.records.forEach {
                arr.put(
                    JSONObject()
                        .put("sessionId", it.sessionId)
                        .put("title", it.title)
                        .put("ok", it.ok)
                        .put("note", it.note)
                )
            }
            o.put("records", arr)
            file(ctx, st.date).writeText(o.toString())
        }.onFailure { LogStore.w("RECALL", "批处理状态写入失败: " + it.message) }
    }

    private fun JSONArray?.toStringSet(): MutableSet<String> {
        val out = linkedSetOf<String>()
        if (this == null) return out
        for (i in 0 until length()) optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out
    }

    private fun JSONArray?.toRecords(): MutableList<Record> {
        val out = ArrayList<Record>()
        if (this == null) return out
        for (i in 0 until length()) {
            val o = optJSONObject(i) ?: continue
            out.add(
                Record(
                    sessionId = o.optString("sessionId"),
                    title = o.optString("title"),
                    ok = o.optBoolean("ok"),
                    note = o.optString("note"),
                )
            )
        }
        return out
    }

    // ─────────────────────── 调度 ───────────────────────

    /**
     * 跑一轮批处理：逐个会话「压缩 → 总结 → 落库」。
     *
     * 全部依赖从外部注入（建载体 / 删载体 / 发送 / 忙碌判定），[RecallRun] 因此不绑死
     * ChatBridge 或 Fragment —— 它只负责顺序、超时与状态。
     *
     * **每个源会话一个独立载体**：跑完即删，下一轮重新建。这样一个载体的上下文永远
     * 只装一个会话的素材，不会随当天会话数线性膨胀到触发压缩。
     *
     * @param openCarrier 为第 index/total 个源会话新建载体，返回会话 id。
     * @param closeCarrier 静默删除载体（会话 + 消息 + 状态）。
     * @param retainLastCarrier 是否保留**最后一个成功**的载体。手动模式传 true：
     *        用户正看着过程，当场删会把眼前窗口关掉；由下次回到前台统一清理。
     * @param send 往指定会话发一条用户消息，返回是否真的发出去了。
     * @param busy 该会话此刻是否在生成。
     * @param onProgress 一行人类可读的进度，用于状态行。
     */
    suspend fun run(
        ctx: Context,
        date: String,
        force: Boolean,
        openCarrier: (date: String, index: Int, total: Int, sourceTitle: String) -> String?,
        closeCarrier: (String) -> Unit,
        send: (String, String) -> Boolean,
        busy: (String) -> Boolean,
        onProgress: (String) -> Unit,
        retainLastCarrier: Boolean = false,
        shouldStop: () -> Boolean = { false },
    ): State {
        val st = load(ctx, date)
        if (force) {
            // 强制重跑 = 重新过一遍当天的全部会话。进度清零，oldIds 也要**重新采**：
            // 上一轮的 oldIds 在 settleReplace 之后已经被删掉了，留着它们会让
            // 「新结论替换旧结论」这一步找不到可删的条目 —— 每重跑一次就多堆一批。
            st.done.clear()
            st.skipped.clear()
            st.records.clear()
            st.finished = false
            st.oldIds.clear()
            st.replaced = false
        }
        if (st.oldIds.isEmpty()) {
            st.oldIds += MemoryHub.all(ctx)
                .filter { MemoryRecall.isRecallItemOf(it, date) }
                .map { it.id }
        }

        val targets = MemoryRecall.collectDay(ctx, date).filter { !st.done.contains(it.id) }
        if (targets.isEmpty()) {
            // 没有待处理的会话（全都处理过，或当天本来就没有会话）。
            // 待补表要按**当前仍然存在的会话**收敛：被用户删掉的、已经做完的留在里面，
            // 状态行就会永远显示「待补 N 个」，而下次触发再也找不到它们。
            val alive = MemoryRecall.daySessionIds(ctx, date).toSet()
            st.skipped.retainAll { it in alive && !st.done.contains(it) }
            st.finished = true
            // 这一天曾经处理过、且库里有旧结论时，仍要走一次替换：
            // 否则「上一轮跑完但进程在收尾前被杀」会留下新旧两份日记，且再也不会被收敛。
            if (st.done.isNotEmpty()) settleReplace(ctx, st)
            save(ctx, st)
            onProgress(if (st.done.isEmpty()) "今天没有可回忆的会话" else summary(st))
            return st
        }

        val total = targets.size
        var index = 0
        var stopped = false
        var aborted = false

        /** 当前载体；null 表示这一刻没有未清理的载体。 */
        var carrier: String? = null

        /** 当前载体对应的源会话是否已成功跑完（决定它能不能删）。 */
        var carrierDone = false

        /**
         * 删掉「已经成功跑完」的载体。
         *
         * 只在**新载体已经建好之后**调用：手动模式下新载体已经 openWindow 接管界面，
         * 此时删旧的不会把用户眼前的窗口关掉、也不会闪一下会话列表。
         */
        fun dropDoneCarrier() {
            val c = carrier ?: return
            if (!carrierDone) return
            closeCarrier(c)
            carrier = null
            carrierDone = false
            st.carrierId = ""
        }

        try {
            for (s in targets) {
                if (shouldStop()) { stopped = true; break }
                index++
                // 忙碌的会话内容还在变：读了也是半截，而且发消息过去会与用户这一轮抢发送权。
                if (busy(s.id)) {
                    st.skipped += s.id
                    // 同一个会话只留最新一条记录：反复触发自动回忆时，"过程"里不该堆十条
                    // 一模一样的「正在生成，本轮跳过」。
                    st.records.removeAll { it.sessionId == s.id }
                    st.records += Record(s.id, s.title, false, "正在生成，本轮跳过")
                    save(ctx, st)
                    onProgress("跳过「" + s.title + "」（正在生成，下次补）")
                    continue
                }
                onProgress("正在处理 " + index + "/" + total + "：" + s.title)

                val next = openCarrier(date, index, total, s.title)
                if (next.isNullOrBlank()) {
                    st.records.removeAll { it.sessionId == s.id }
                    st.records += Record(s.id, s.title, false, "打不开回忆会话")
                    save(ctx, st)
                    aborted = true
                    break
                }
                // 新载体已接管界面，上一个成功的载体现在可以删了。
                dropDoneCarrier()
                carrier = next
                carrierDone = false
                st.carrierId = next
                save(ctx, st)

                // 新载体刚建出来，正常情况下是空闲的：先探一次，忙才进入等待。
                // 无条件调 awaitIdle 会为每个会话白等 3 次轮询（约 3.6 秒），
                // 40 个会话就是两分多钟的纯等待。
                if (busy(next) && !awaitIdle(next, busy, IDLE_WAIT_MS, 0, shouldStop)) {
                    st.records += Record(s.id, s.title, false, "回忆会话一直没空闲")
                    save(ctx, st)
                    aborted = true
                    break
                }
                if (!send(next, buildPrompt(date, s, index, total))) {
                    st.records += Record(s.id, s.title, false, "发送失败")
                    save(ctx, st)
                    aborted = true
                    break
                }
                if (!awaitIdle(next, busy, SEND_TIMEOUT_MS, SEND_WARMUP_MS, shouldStop)) {
                    st.records += Record(s.id, s.title, false, "超过 " + (SEND_TIMEOUT_MS / 60000) + " 分钟未结束")
                    save(ctx, st)
                    aborted = true
                    break
                }

                st.done += s.id
                st.skipped -= s.id
                st.records.removeAll { it.sessionId == s.id }
                st.records += Record(s.id, s.title, true)
                carrierDone = true
                save(ctx, st)
                onProgress("已完成 " + st.done.size + " 个会话")
            }
        } finally {
            // 收尾必须无条件执行：异常、用户停止、发送失败都要把「当前载体」安置好，
            // 否则会话列表里会留下一条没有归属的「每日回忆（3/8）」。
            val c = carrier
            if (c != null) {
                if (carrierDone && !retainLastCarrier) {
                    closeCarrier(c)
                    st.carrierId = ""
                } else {
                    // 没跑完的载体**留**着：模型可能还在写，当场删会中断落库；
                    // 手动模式下用户也可能正想看看卡在哪。下次启动由清道夫统一收。
                    st.carrierId = c
                }
            }
            save(ctx, st)
        }

        // 「完成」= 没有中断、也**没有待补**。跳过（当时在生成）不算完成：
        // 那些会话的内容还没被总结，下次打开 App 必须继续补，否则它们永远进不了记忆库。
        st.finished = !stopped && !aborted && st.skipped.isEmpty()
        // 替换放到**全部跑完**之后：每跑完一个会话就删旧结论的话，
        // 处理到第 1/5 个就把另外 4 个会话的旧结论删了 —— 新结论还没生成，信息直接丢。
        // 中途停下时新旧并存（可能重复），下次重跑再收敛，比丢数据好。
        if (st.finished) settleReplace(ctx, st)
        save(ctx, st)
        onProgress(if (stopped) "已停止：" + summary(st) else summary(st))
        return st
    }

    /** 本轮结果的一句话总结（状态行直接用）。 */
    fun summary(st: State): String {
        // 日期要说对：自动模式处理的是**昨天**，写成「今天已回忆」会让状态行与事实不符
        //（用户会以为今天的内容已经被总结过）。
        val day = when (st.date) {
            MemoryRecall.todayLabel() -> "今天"
            MemoryRecall.yesterdayLabel() -> "昨天"
            else -> st.date
        }
        val sb = StringBuilder(day).append("已回忆 ")
        sb.append(st.done.size).append(" 个会话")
        if (st.skipped.isNotEmpty()) sb.append("，").append(st.skipped.size).append(" 个待补（当时在生成）")
        if (st.replaced) sb.append("，已替换旧结论")
        return sb.toString()
    }

    /**
     * 等某个会话**真的空闲下来**。
     *
     * 判据是「连续 [STABLE_TICKS] 次读到非忙碌」而不是读一次：一轮生成收尾时
     * isBusy 会在极短窗口里闪一下 false（准备阶段结束、流还没接上），读一次就过
     * 会把上一个会话的半截回答当成完成，下一轮直接发在它还忙的时候。
     */
    private suspend fun awaitIdle(
        sid: String,
        busy: (String) -> Boolean,
        timeoutMs: Long,
        warmupMs: Long,
        shouldStop: () -> Boolean,
    ): Boolean {
        if (warmupMs > 0) delay(warmupMs)
        val deadline = System.currentTimeMillis() + timeoutMs
        var stable = 0
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) return false
            if (!busy(sid)) {
                stable++
                if (stable >= STABLE_TICKS) return true
            } else {
                stable = 0
            }
            delay(POLL_MS)
        }
        return false
    }

    /**
     * 两阶段替换：**整轮跑完、新条目确认落库之后，才删当天的旧结论。**
     *
     * 旧实现是「发起前先删旧的，再让模型重写」，于是重跑失败/用户中途停止时，
     * 当天的结论既没有新的、旧的也被删了。现在把删除推迟到 [run] 的最后一步，
     * 最坏情况是暂时多留几条重复，而不是整天空白。
     */
    private fun settleReplace(ctx: Context, st: State) {
        if (st.replaced || st.oldIds.isEmpty()) return
        val all = runCatching { MemoryHub.all(ctx) }.getOrDefault(emptyList())
            .filter { MemoryRecall.isRecallItemOf(it, st.date) }
        val fresh = all.filter { !st.oldIds.contains(it.id) }
        if (fresh.isEmpty()) return
        all.filter { st.oldIds.contains(it.id) }.forEach { MemoryHub.delete(ctx, it.id) }
        st.replaced = true
        LogStore.i("RECALL", "新结论已落库，删除 " + st.oldIds.size + " 条旧回忆（" + st.date + "）")
    }

    /**
     * 单个会话的任务文本。
     *
     * 明确写「只处理这一个会话」：回忆是逐会话独立跑的，模型手上没有别的素材，
     * 但仍可能顺着常识去编「用户当天还聊了别的」。这句话把产出摁在这一个会话上。
     */
    private fun buildPrompt(date: String, s: MemoryRecall.DaySession, index: Int, total: Int): String {
        val sb = StringBuilder()
        sb.append("【每日回忆 ").append(date).append("】第 ").append(index).append("/").append(total).append(" 个会话\n")
        sb.append("会话：").append(s.title).append('\n')
        MemoryRecall.truncationOf(s).takeIf { it.isNotBlank() }?.let {
            sb.append("（长会话").append(it).append("）\n")
        }
        sb.append('\n')
        sb.append("本次任务只包含下面这一个会话，请**只**处理它，不要猜测或补充其他会话的内容：\n")
        sb.append("1) 压缩：把这段对话压成要点（事实 / 决定 / 偏好 / 踩坑 / 待办），控制在 600 字内；\n")
        sb.append("2) 总结：从中提炼 1~3 条跨天仍然成立的内容；\n")
        sb.append("3) 落库：调 mind_save 写入。标题不超过 24 字；正文首行必须是「日期：").append(date).append("」；")
        sb.append("tags 必须包含「回忆」与「").append(date).append("」；\n")
        sb.append("4) 这段对话没有值得长期记住的内容时不要硬写，回一句「无值得记录的内容」即可；\n")
        sb.append("5) 最后回一行「本轮完成」，不要重复整份正文。\n\n")
        sb.append("对话内容：\n").append(MemoryRecall.transcript(s))
        return sb.toString()
    }
}
