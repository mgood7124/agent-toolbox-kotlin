package com.mcp.agent

import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 工作流自己的时间预算（毫秒）。
 *
 * 宿主对单次工具调用的等待上限约 280s（见 ptc/JsEngine.kt 的 JS_DISPATCH_TIMEOUT_MS）。
 * 工作流必须**早于**那个上限收尾：到点就把已完成的步骤结果先聚合返回（partial），
 * 而不是等宿主把协程掐断 —— 掐断时聚合结果会一起丢，连跑完的步骤都拿不回来。
 * 留 40s 缓冲给「收尾构造 JSON + 回传」这段开销。
 */
private const val WORKFLOW_BUDGET_MS = 240_000L

/**
 * 多 Agent 工作流（DAG）编排工具。
 *
 * 把「声明式任务图」固化为一个工具：一次声明多个子 Agent 步骤（含依赖/条件），
 * 由编排器拓扑排序后按层并发执行，替代主控 LLM 多轮一对一委派。
 *
 * 步骤结构（JSON 数组）：
 * ```json
 * [
 *   {"id":"explore","task":"..."},
 *   {"id":"edit","task":"根据 {{explore}} 修改...","depends_on":["explore"]},
 *   {"id":"review","task":"...","depends_on":["edit"],"when":{"dep":"edit","op":"success"}}
 * ]
 * ```
 * - `depends_on`：依赖的步骤 id（拓扑排序 + 环检测）
 * - `{{step_id}}`：task 里引用上游步骤结果的占位符，执行前自动替换
 * - `when`：条件执行，op ∈ success / failure / contains / not_contains，不满足则跳过该步
 */
fun agentWorkflowTool(): ToolDef = tool("agent_workflow") {
    description = "声明式多 Agent 工作流编排：一次声明多个子 Agent 步骤（id/task/depends_on/when），系统自动拓扑排序并按层并行执行，支持步骤间结果传递（task 里用 {{步骤id}} 引用上游输出）与条件执行（when: success/failure/contains/not_contains）。适合把多步、有依赖的委派合并为一次确定性调用，替代多轮 subagent。每个步骤起一个子 Agent，靠 id 区分——它们之间没有角色差异，能力与你相同。输出 status 取 done/partial/failed 三态，并给出 ok_steps、failed_steps、skipped_steps——判断成败请只看 status，不要因为steps 列表里有内容就当成功。⚠️ 本工具有自己的时间预算（约 240s，早于宿主 280s 的掐断线）：到点就**先收尾**——已完成的步骤结果照常聚合返回（status=partial，timed_out=true），没跑完的步骤标 running（它们在后台继续跑，不是失败）。所以长活/多步的编排仍建议用 subagent（逐个交卷、结果走完成通知）；本工具适合「能在预算内跑完」的编排。"
    string("steps") {
        description = "步骤 JSON 数组：每项 {id, task, depends_on?, when?}。id 是这一步的名字（也是它起的子 Agent 的 label）；depends_on 为字符串数组；when 为 {dep, op, value?} 对象，op ∈ success/failure/contains/not_contains。"
    }
    string("starting_directory") {
        description = "所有子 Agent 共用的工作起点目录（**必填**，绝对路径）。与 delegate_to_agent 同一契约：目录必须真实存在且已授权，缺省会让每个子 Agent 各自盲目定位。"
        required = true
    }
    handler { args ->
        // 团队模式改用无时间上限的 subagent + 任务板：本工具是同步 DAG，带 240s 预算，
        // 团队的长活会被提前掐断。但**不能**再按团队开关把它从工具桶里摘掉 ——
        // tools 数组在请求最前面，增删工具会让后面整段 system / 历史失去前缀缓存
        // （见 SessionToolboxes.build 的说明）。因此工具定义对所有会话固定下发，
        // 改成执行期拒绝并明确告知替代路径：模型看到错误后改用 subagent 即可。
        val execSid = com.mcp.ptc.currentSessionId()
        if (!execSid.isNullOrBlank() && com.mcp.ChatBridge.isTeamMode(execSid)) {
            return@handler """{"error": "团队模式下不使用 agent_workflow（同步 DAG 自带约 240 秒预算，长任务会被掐断）。请先用 team_task_create 把活登记到任务板，再调用 subagent 派活（用 wait_agent 或完成通知收结果）。"}"""
        }
        val stepsJson = args["steps"]?.jsonPrimitive?.content
            ?: return@handler """{"error": "缺少 steps 参数"}"""
        // 必填，不做兜底（与 delegate_to_agent 保持同一契约）。
        val startingDirectory = args["starting_directory"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: return@handler """{"error": "缺少 starting_directory：所有子 Agent 共用同一个工作起点目录，请传一个真实存在且已授权的绝对路径。"}"""

        try {
            val steps = parseSteps(stepsJson)
            if (steps.isEmpty()) return@handler """{"error": "steps 不能为空"}"""
            val sorted = topoSort(steps)
            val level = assignLevels(sorted)
            val maxLevel = level.values.maxOrNull() ?: 0

            val results = ConcurrentHashMap<String, String>()
            val statuses = ConcurrentHashMap<String, String>()

            // 工作流自己的时间预算：到点就收尾（partial），不等宿主把协程掐断。
            // 掐断时聚合结果会一起丢 —— 连已经跑完的步骤都拿不回来。
            var timedOut = false
            val finished = withTimeoutOrNull(WORKFLOW_BUDGET_MS) {
                for (lvl in 0..maxLevel) {
                    val batch = sorted.filter { level[it.id] == lvl }
                    coroutineScope {
                        batch.map { step ->
                            async(Dispatchers.IO) {
                                val shouldRun = step.whenCond?.let { evalWhen(it, results, statuses) } ?: true
                                val stepResult = if (!shouldRun) {
                                    statuses[step.id] = "skipped"
                                    """{"info":"步骤 ${step.id} 被 when 条件跳过"}"""
                                } else {
                                    statuses[step.id] = "running"
                                    val resolvedTask = resolveRefs(step.task, results)
                                    try {
                                        // 新接缝：工作流是 caller 消费方 —— 自己聚合各步结果统一返回，
                                        // 因此**抑制**逐个完成通知（与上游的 delivery='caller' 一致）。
                                        val r = runStep(step, resolvedTask, startingDirectory)
                                        // 失败不抛异常：是以文本形式返回的。此处无条件写 "done" 的话，
                                        // 子 Agent 全线失败时工作流仍报 done —— 主控据此汇报假的成功。
                                        statuses[step.id] = if (isErrorEnvelope(r)) "failed" else "done"
                                        r
                                    } catch (e: CancellationException) {
                                        // 超时/外部取消不是「步骤失败」：它是「还在跑」。
                                        // 放行给上层（withTimeoutOrNull / 宿主），statuses 保持 running。
                                        throw e
                                    } catch (e: Exception) {
                                        statuses[step.id] = "failed"
                                        """{"error":"${e.message?.take(300)?.replace("\"", "'")}"}"""
                                    }
                                }
                                // 完成即写（不等 awaitAll）：超时收尾时已完成的结果必须已经在表里。
                                results[step.id] = stepResult
                                step.id to stepResult
                            }
                        }.awaitAll()
                    }
                }
                true
            } ?: false
            if (!finished) timedOut = true

            val summary = summarize(sorted.map { it.id }, statuses)
            val out = JSONArray()
            for (s in sorted) {
                out.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("label", s.id)
                        .put("status", statuses[s.id] ?: "unknown")
                        .put("result", (results[s.id] ?: "").take(800))
                )
            }
            // 顶层 status 取代原来的 workflow="done"：done / partial / failed 三态。
            // 要点只有一个：全失败必须如实报 failed —— 旧实现无论子 Agent 挂没挂都写 done。
            // timed_out=true 表示「预算到点、先收尾」：已完成的步骤结果都在 steps 里，
            // 没跑完的步骤 status=running（它们还在后台跑，结果不会丢，只是这次没等到）。
            JSONObject()
                .put("status", summary.status)
                .put("timed_out", timedOut)
                .put("total_steps", sorted.size)
                .put("ok_steps", summary.ok)
                .put("failed_steps", JSONArray(summary.failed))
                .put("skipped_steps", JSONArray(summary.skipped))
                .put("running_steps", JSONArray(summary.running))
                .put("steps", out)
                .toString()
        } catch (e: Exception) {
            """{"error":"工作流执行失败: ${e.message?.take(300)?.replace("\"", "'")}"}"""
        }
    }
}

/** 跑一个步骤：委派出去并等结果。 */
private suspend fun runStep(step: WfStep, task: String, startingDirectory: String): String = try {
    val started = com.mcp.core.subagent.tool.SubagentToolBinding.require().startActivation(
        com.mcp.core.subagent.SubagentActivationSpec(
            provider = "spawn",
            label = step.id,
            request = com.mcp.core.subagent.SubagentStartRequest(
                cwd = startingDirectory,
                prompt = task,
                parentSessionId = com.mcp.ptc.currentSessionId().orEmpty(),
                parentDepth = com.mcp.agent.AgentDepth.current(),
            ),
            delivery = com.mcp.core.subagent.SubagentDelivery.CALLER,
        ),
        maxDepth = null,
    )
    val result = started.result()
    if (result.stopReason === com.mcp.core.subagent.SubagentStopReason.COMPLETED) {
        result.output
    } else {
        // 非 completed 一律如实报失败：把「撞了上限」或「被拒绝」当成成功交上去，
        // 主控就会据此汇报一件没做完的事。
        "{\"error\": \"步骤 " + step.id + " 未完成（" + result.stopReason.wire + "）\"" +
            (result.diagnostic?.let { "：" + it } ?: "") + "}"
    }
} catch (e: CancellationException) {
    // 超时/外部取消：不是步骤失败，是「还在跑」。放行给上层（withTimeoutOrNull），
    // 由上层把 statuses 里的 running 原样报出去（partial）。
    throw e
} catch (e: Throwable) {
    "{\"error\": \"步骤 " + step.id + " 执行失败：" + (e.message?.take(200) ?: "原因未给出") + "\"}"
}

// ── 数据模型 ──

private data class WfStep(
    val id: String,
    val task: String,
    val dependsOn: List<String> = emptyList(),
    val whenCond: WfWhen? = null
)

private data class WfWhen(val dep: String, val op: String, val value: String? = null)

// ── 解析 / 排序 ──

private fun parseSteps(json: String): List<WfStep> {
    val arr = JSONArray(json)
    val steps = ArrayList<WfStep>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.getJSONObject(i)
        val id = obj.getString("id").trim()
        if (id.isEmpty()) throw IllegalArgumentException("步骤 ${i} 缺少 id")
        // 不再有 agent_type：子 Agent 没有角色，步骤之间靠 id 区分。
        val task = obj.optString("task")
        if (task.isBlank()) throw IllegalArgumentException("步骤 $id 缺少 task")
        val dependsOn = obj.optJSONArray("depends_on")?.let { a ->
            (0 until a.length()).map { a.getString(it) }
        } ?: emptyList()
        val whenObj = obj.optJSONObject("when")
        val whenCond = whenObj?.let { w ->
            WfWhen(
                dep = w.optString("dep"),
                op = w.optString("op").ifBlank { "success" },
                value = w.optString("value").takeIf { it.isNotBlank() }
            )
        }
        steps.add(WfStep(id, task, dependsOn, whenCond))
    }
    return steps
}

/** Kahn 拓扑排序 + 环检测 + 依赖引用校验。 */
private fun topoSort(steps: List<WfStep>): List<WfStep> {
    val byId = HashMap<String, WfStep>()
    for (s in steps) {
        if (byId.containsKey(s.id)) throw IllegalArgumentException("步骤 id 重复: ${s.id}")
        byId[s.id] = s
    }

    val indegree = LinkedHashMap<String, Int>()
    val dependents = HashMap<String, MutableList<String>>()
    for (s in steps) {
        indegree[s.id] = s.dependsOn.size
        for (d in s.dependsOn) {
            if (!byId.containsKey(d)) throw IllegalArgumentException("步骤 ${s.id} 依赖不存在的步骤: $d")
            dependents.getOrPut(d) { mutableListOf() }.add(s.id)
        }
        s.whenCond?.let {
            if (!byId.containsKey(it.dep)) throw IllegalArgumentException("步骤 ${s.id} 的 when 引用不存在的步骤: ${it.dep}")
        }
    }

    val queue = ArrayDeque<String>()
    indegree.forEach { (id, deg) -> if (deg == 0) queue.add(id) }
    val order = ArrayList<WfStep>(steps.size)
    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        order.add(byId[id]!!)
        dependents[id]?.forEach { dep ->
            val nd = indegree[dep]!! - 1
            indegree[dep] = nd
            if (nd == 0) queue.add(dep)
        }
    }
    if (order.size != steps.size) throw IllegalArgumentException("步骤依赖存在环，无法编排")
    return order
}

/** 层数 = 依赖的最大层数 + 1（用于分层并行）。 */
private fun assignLevels(sorted: List<WfStep>): Map<String, Int> {
    val level = HashMap<String, Int>()
    for (s in sorted) {
        level[s.id] = if (s.dependsOn.isEmpty()) 0 else s.dependsOn.maxOf { level[it]!! } + 1
    }
    return level
}

// ── 条件 / 引用 ──

private fun evalWhen(cond: WfWhen, results: Map<String, String>, statuses: Map<String, String>): Boolean {
    val res = results[cond.dep] ?: return false
    // 失败判定优先级：① statuses 里的显式 failed（步骤抛了异常，最权威）
    //                  ② 返回体**开头**就是错误信封（子 Agent 自己报了错但没抛）
    // 旧实现是 res.contains("\"error\"") 全串扫描 —— 子 Agent 只要在报告正文里
    // 提到 "error"（比如描述它刚修好了一个报错）就被误判为失败，下游 when 条件全跑偏。
    val hasError = statuses[cond.dep] == "failed" || isErrorEnvelope(res)
    return when (cond.op) {
        "success" -> !hasError
        "failure" -> hasError
        "contains" -> res.contains(cond.value ?: "")
        "not_contains" -> !res.contains(cond.value ?: "")
        else -> throw IllegalArgumentException("不支持的 when.op: ${cond.op}")
    }
}

/** 把 task 里的 {{step_id}} 占位符替换为对应步骤结果。 */
private fun resolveRefs(task: String, results: Map<String, String>): String {
    val pattern = Regex("\\{\\{([A-Za-z0-9_]+)\\}\\}")
    return pattern.replace(task) { m ->
        results[m.groupValues[1]] ?: m.value
    }
}

// ── 结果判定与终态聚合（纯函数，便于单测） ──

/**
 * 判断一个子 Agent 返回体是不是错误信封。
 *
 * **单一事实源**（AGENTS.md §1.2）：失败判定只认两种证据 —— statuses 里的显式 failed
 * （步骤抛了异常，最权威），或返回体**开头**就是 {"error"。
 * evalWhen 与工作流终态聚合都需要这个判断，所以只写一份。
 * 旧实现是 contains("error") 全串扫描 —— 子 Agent 只要在报告正文里提到 error
 * （比如描述它刚修好了一个报错）就被误判为失败，下游 when 条件全跑偏。
 */
internal fun isErrorEnvelope(result: String): Boolean =
    result.trimStart().startsWith("{\"error\"")

/** 工作流顶层状态三态。 */
internal object WorkflowStatus {
    /** 全部步骤成功，且没有被 when 跳过的。 */
    const val DONE = "done"
    /** 有成功也有失败或跳过：主控必须知道有一部分没成。 */
    const val PARTIAL = "partial"
    /** 一个成功步骤都没有。 */
    const val FAILED = "failed"
}

/** 工作流终态汇总。 */
internal data class WorkflowSummary(
    val status: String,
    val ok: Int,
    val failed: List<String>,
    val skipped: List<String>,
    /** 还在跑的步骤（超时收尾时没跑完的）：不算失败，但整体因此降为 partial。 */
    val running: List<String> = emptyList(),
)

/**
 * 按各步骤终态汇总出工作流整体状态。
 *
 * 状态缺失/未知一律计入 failed：宁可报「有问题」，也不要把没查明的步骤当成功汇报出去。
 * 被 when 跳过的步骤计入 skipped 并让整体降为 partial —— 条件跳过是有意设计，
 * 但「有步骤没跑」这件事必须让主控知道，否则它会以为分支全覆盖了。
 *
 * 「还在跑」（running）单独一档：超时收尾时没跑完的步骤**不是失败**，
 * 它只是还没出结果 —— 计进 failed 会让主控以为它挂了、去重试同一件事；
 * 但也不能装作没这回事（否则主控以为全跑完了）。所以它让整体降为 partial，
 * 并在顶层 running_steps 里如实给出。
 */
internal fun summarize(stepIds: List<String>, statuses: Map<String, String>): WorkflowSummary {
    val unknown = stepIds.filter { statuses[it] == null || statuses[it] == "unknown" }
    val failed = stepIds.filter { statuses[it] == "failed" } + unknown
    val skipped = stepIds.filter { statuses[it] == "skipped" }
    val running = stepIds.filter { statuses[it] == "running" }
    val ok = stepIds.count { statuses[it] == "done" }
    val status = when {
        failed.isEmpty() && skipped.isEmpty() && running.isEmpty() -> WorkflowStatus.DONE
        ok == 0 && running.isEmpty() -> WorkflowStatus.FAILED
        else -> WorkflowStatus.PARTIAL
    }
    return WorkflowSummary(status, ok, failed, skipped, running)
}
