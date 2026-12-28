package com.mcp
    
    import android.content.Context
    import com.mcp.agent.AgentAutoWake
    import com.mcp.agent.AgentOrchestrator
    import com.mcp.agent.AgentTaskRegistry
    import com.mcp.agent.AgentTaskStatus
    import com.mcp.preset.PresetRuntime
    import kotlinx.coroutines.CoroutineScope
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.Job
    import kotlinx.coroutines.SupervisorJob
    import kotlinx.coroutines.delay
    import kotlinx.coroutines.isActive
    import kotlinx.coroutines.launch
    import java.util.concurrent.ConcurrentHashMap
    
    /**
     * 调度台的心跳（Super Agent 的「主动性」）。
     *
     * ## 它到底做什么
     *
     * 每 [TICK_MS] 扫一遍会话：如果某个会话用的是 **Super Agent（调度台）** 预设、
     * 此刻空闲、**还有没做完的待办**，就主动叫醒它一轮，让它接着推进。
     * 没有人 @ 它、没有人发消息，它也会动 —— 这是 Super Agent 与普通「主 Agent + 子 Agent」
     * 最大的区别。
     *
     * ## 为什么要这么多闸门
     *
     * 主动开轮 = 花用户的 token。少一道闸门，用户就会发现「我什么都没干，额度掉了」。
     * 因此同时要求：
     *  1. **必须显式开启**（默认关，[setEnabled]）；
     *  2. 会话必须是调度台预设 —— 普通聊天绝不会被自己叫醒；
     *  3. 会话必须空闲（正在跑就不叫，叫了也是排队）；
     *  4. **必须有未完成的待办** —— 没活干就不叫，绝不空转；
     *  5. 同一会话两次唤醒至少间隔 [COOLDOWN_MS]；
     *  6. 同一会话每 [WINDOW_MS] 最多 [MAX_PER_WINDOW] 次 —— 防止待办写错了导致无限自转。
     *
     * ## 为什么不用 AlarmManager
     *
     * 它的精度是分钟级、还会受 Doze 影响，而这里要的是「空闲时尽快接着干」。
     * 进程内轮询配合 [KeepAliveService]（有活时把进程抬到前台优先级）足够了 ——
     * 进程真被系统杀掉时它自然停，这也就是「持久性」在手机上的真实边界：
     * **App 活着它就在，App 被杀它就停**，不是云端调度。
     */
    object RouterPulse {
    
        /** 轮询间隔：一分钟看一次。比这更密没有意义（一轮生成本来就要几十秒）。 */
        private const val TICK_MS = 60_000L
    
        /** 同一会话两次自发唤醒的最小间隔。 */
        private const val COOLDOWN_MS = 180_000L
    
        /** 限流窗口与窗口内上限。 */
        private const val WINDOW_MS = 3_600_000L
        private const val MAX_PER_WINDOW = 6

        /**
         * 单轮 tick 最多唤醒几条会话：1。
         *
         * 不设这道闸的代价是真金白银：用户在不同时期给几条会话开过团队，候选池里就有几条，
         * 每一条醒来都是一整轮真实生成。全叫醒的话，第二天他会发现好几条会话同时在烧 token。
         * 只叫最新的一条，剩下的下一轮自然轮到 —— 代价只是晚一分钟。
         */
        private const val MAX_WAKES_PER_TICK = 1
    
        /**
         * 旧「调度台预设」的 id —— **已下线，不要再引用**。
         *
         * 那一档预设会把工具面锁成「只会派活」，用户切进去就干不了活；团队能力
         * 现在由会话级开关提供（[com.mcp.ChatBridge.setTeamMode]），与预设正交。
         * 保留这个常量只为让历史数据里的 presetId 仍能被识别成「旧调度台会话」。
         */
        @Deprecated("团队改为会话开关，预设里已无调度台")
        const val ROUTER_PRESET_ID = "super-agent"
    
        /**
     * 自检正文的固定前缀。
     *
     * 为什么必须可识别：唤醒通路（AgentAutoWake → ChatBridge.onAgentAutoWake）默认把 body
     * 当作「后台回执摘要」处理，然后自己拼一段「回执已发给你」的提示词 ——
     * 预览/日志里看起来一切正常，模型收到的却是「去看回执」，而这一轮根本没有回执。
     * 有了这个前缀，ChatBridge 才能把自检正文原样交给模型。
     */
    const val PULSE_PREFIX = "[团队自动推进] "

    private const val PREFS = "router_pulse"
        private const val KEY_ENABLED = "enabled"

        /** 「主动找活」开关：没有待办 / 板子任务时，也允许叫醒它去找事做。 */
        private const val KEY_AUTO_SEEK = "auto_seek"

        /** 找活的冷却（比普通自检更稀疏）：1 小时最多一次。 */
        private const val SEEK_COOLDOWN_MS = 3_600_000L
    
        /** 应用上下文：`startIfEnabled` / `setEnabled` 时记下来，供无参查询用（保活服务就只需要问一句）。 */
    @Volatile
    private var appCtx: Context? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var job: Job? = null
    
        /** 「后端不支持派活」这条日志是否已经说过（每进程一次，见 candidates）。 */
        @Volatile
        private var reportedBackendUnsupported: Boolean = false

        private val lastPulseAt = ConcurrentHashMap<String, Long>()

        /** 上次「主动找活」的时刻（与普通自检分开计：找活更稀疏）。 */
        private val lastSeekAt = ConcurrentHashMap<String, Long>()
        private val windowStart = ConcurrentHashMap<String, Long>()
        private val windowCount = ConcurrentHashMap<String, Int>()
    
        /** 累计自发唤醒次数（设置页/日志可观测）。 */
        @Volatile
        var pulseCount: Int = 0
            private set

        /** 最近一次真正唤醒的时刻（0 = 还没唤过）。用来回答「它到底动过没有」。 */
        @Volatile
        var lastPulseAtMs: Long = 0L
            private set
    
        fun isEnabled(ctx: Context): Boolean =
            prefs(ctx).getBoolean(KEY_ENABLED, false)

        /**
         * 「主动找活」：没有待办、板子上也没活时，还允许叫醒它去找事做。
         *
         * 默认关 —— 这是比「有待办才叫」更激进的一档：它会在「什么都没让你干」的时候
         * 自己开一轮（花 token）。用户明确要「主动找活」时才开。
         *
         * 与 [isEnabled] 是**与**关系：总闸关着，这个开着也不生效。
         */
        fun isAutoSeek(ctx: Context): Boolean =
            prefs(ctx).getBoolean(KEY_AUTO_SEEK, false)

        fun setAutoSeek(ctx: Context, on: Boolean) {
            prefs(ctx).edit().putBoolean(KEY_AUTO_SEEK, on).apply()
            LogStore.i("ROUTER", "团队主动找活 " + (if (on) "已开启" else "已关闭"))
        }
    
        /**
         * 开关。打开时立刻启动轮询，关闭时停掉 —— 不留后台线程。
         *
         * 默认关：这是唯一一个会**自己花 token** 的功能，必须让用户明确点头。
         */
        fun setEnabled(ctx: Context, enabled: Boolean) {
            appCtx = ctx.applicationContext
            prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
            if (enabled) start(ctx.applicationContext) else stop()
            // 总闸也管文件变动监控：关闭时立刻停扫描/唤醒；打开时有目录且监控开关开着就启动。
            runCatching { com.mcp.CodeWatch.startIfConfigured(ctx.applicationContext) }
                .onFailure { LogStore.w("ROUTER", "总闸变更后同步文件监控失败: " + it.message) }
            LogStore.i("ROUTER", "团队自动推进 " + (if (enabled) "已开启" else "已关闭"))
        }
    
        /** 应用启动时调用：只有用户开着才真正起线程。 */
        fun startIfEnabled(ctx: Context) {
            appCtx = ctx.applicationContext
            if (isEnabled(ctx)) start(ctx.applicationContext)
        }
    
        private fun start(ctx: Context) {
            if (job?.isActive == true) return
            job = scope.launch {
                // 启动先等一下：冷启动时桥、会话态都还在建，这时扫不出任何东西。
                delay(15_000L)
                while (isActive) {
                    runCatching { tick(ctx) }
                        .onFailure { LogStore.w("ROUTER", "心跳异常: " + it.message) }
                    delay(TICK_MS)
                }
            }
        }
    
        fun stop() {
            job?.cancel()
            job = null
        }

        /**
         * 立刻跑一轮自检，不等下一个 tick。
         *
         * 存在的理由：开关刚打开、或用户点了「现在就跑一次」时，等满一分钟什么都不发生，
         * 用户只会判断「这个开关没用」。它只触发扫描，闸门（冷却/限流/待办/空闲）照样生效 ——
         * 不是绕过限制的后门。
         *
         * @return 这次真正唤醒的会话数（0 = 扫了但没该叫的）
         */
        fun kickNow(): Int {
            val r = diagnoseNow()
            return r.second
        }

        /**
         * 立刻自检一次，并给出**为什么是这个结果**。
         *
         * 返回 (诊断说明, 本次实际唤醒数)。
         *
         * 为什么要诊断：手动自检最常见的结局是「什么都没发生」，而原因可能有五六种
         * （开关没开 / 后端不支持 / 没有调度台会话 / 会话在忙 / 没有未完成待办 / 冷却中）。
         * 只回一句「暂无该叫的」，用户没法判断该改哪儿，只能把它当成功能坏了。
         */
        fun diagnoseNow(): Pair<String, Int> {
            val ctx = appCtx ?: return ("还没初始化（重开一次 App）") to 0
            if (!isEnabled(ctx)) return ("心跳开关是关的") to 0
            val backend = runCatching { com.mcp.deepseek.AuthPrefs(ctx).getBackend() }.getOrNull()
            if (backend == null || !com.mcp.core.llm.AgentCapability.supportsSubagent(backend)) {
                return ("当前后端 " + backend + " 是单线运行的，没有多 Agent。" +
                    "调度台需要 OpenAI 兼容后端：请先在「配置」里切过去") to 0
            }
            val all = candidates(ctx)
            if (all.isEmpty()) {
                return ("没有可唤醒的会话：要同时满足「最近 3 天动过」+「输入区菜单里开着团队」，" +
                    "并由这个总闸放行") to 0
            }
            // 会话标题：唤醒之后必须能点名说清「动的是哪一条」。
            // 只在这里读一次盘（用户手动点的按钮，几十毫秒无所谓）。不点名的话，
            // 用户只会看到「别的会话莫名冒出一条新回复」，然后认定这是窜会话。
            val titles = runCatching {
                val tag = com.mcp.data.LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(ctx).getBackend())
                com.mcp.data.LocalStore.loadSessions(ctx, tag)
                    .associate { it.id to it.title.ifBlank { it.id.take(8) } }
            }.getOrDefault(emptyMap())
            val now = System.currentTimeMillis()
            val firedNames = ArrayList<String>()
            var busy = 0
            var cooling = 0
            var noTodo = 0
            val before = pulseCount
            for (sid in all) {
                val st = SessionStateStore.states[sid]
                if (st != null && (st.isBusy || st.isStopping)) { busy++; continue }
                if (!allow(sid, now)) { cooling++; continue }
                val todos = pendingTodos(ctx, sid)
                val board = teamTasks(ctx, sid)
                if (todos.isEmpty() && board.isEmpty()) {
                    // 「主动找活」开着时也能叫（与 tick 同口径）。
                    if (isAutoSeek(ctx) && allowSeek(sid, now)) {
                        val objective = runCatching { GoalStore.get(ctx, sid)?.takeIf { !it.cleared }?.objective }.getOrNull()
                        AgentAutoWake.requestWake(sid, buildSeekBody(objective))
                        lastSeekAt[sid] = now
                        pulseCount++
                        lastPulseAtMs = now
                        firedNames.add(titles[sid] ?: sid.take(8))
                    } else {
                        noTodo++
                    }
                    continue
                }
                val objective = runCatching { GoalStore.get(ctx, sid)?.takeIf { !it.cleared }?.objective }.getOrNull()
                AgentAutoWake.requestWake(sid, buildPulseBody(todos, objective, board))
                lastPulseAt[sid] = now
                windowCount[sid] = (windowCount[sid] ?: 0) + 1
                pulseCount++
                lastPulseAtMs = now
                firedNames.add(titles[sid] ?: sid.take(8))
            }
            val fired = pulseCount - before
            if (fired > 0) {
                return ("已唤醒 " + fired + " 条：" + firedNames.joinToString("、") +
                    "（这是它们自己开的轮，不是你发的消息）") to fired
            }
            val why = buildString {
                if (busy > 0) append("正在生成 ").append(busy).append(" 个；")
                if (cooling > 0) append("冷却中 ").append(cooling).append(" 个（3 分钟内刚自检过）；")
                if (noTodo > 0) append("没有未完成待办 ").append(noTodo).append(" 个；")
            }
            return (if (why.isEmpty()) "没有可唤醒的会话" else "扫过但没有可唤醒的：" + why) to 0
        }
    
        /**
         * 是否有「值得叫醒」的待办（供保活服务判断要不要抬优先级）。
         *
         * 无参：保活服务的 activeReasonNow() 是静态查询、拿不到 Context，
         * 用 startIfEnabled 时存下的应用上下文即可；没存过就是 false，不猜。
         */
        fun hasPendingWorkNow(): Boolean {
            val ctx = appCtx ?: return false
            if (!isEnabled(ctx)) return false
            return runCatching { candidates(ctx).isNotEmpty() }.getOrDefault(false)
        }
    
        /**
         * 扫一轮，该叫的会话叫一次。
         *
         * 拆成独立函数而不是内联在循环里：这是唯一有副作用的逻辑，要能被单独读懂与测试。
         */
        private fun tick(ctx: Context) {
            if (!AgentAutoWake.hasListener()) return   // 桥没就绪，叫了也没人接
            val now = System.currentTimeMillis()
            // 一轮最多叫 [MAX_WAKES_PER_TICK] 条。
            //
            // 这道闸是「团队不感染其它会话」的最后一道：候选可能有多条（用户在不同时期
            // 给几条会话开过团队），而每一次唤醒都是一整轮真实生成。全叫醒的话，用户点一下
            // 设置页那个开关，第二天会发现**好几条会话同时**在烧 token —— 而他只想让
            // 当前这条接着干。只叫最新的一条，剩下的等下一轮（上一轮那条已经在忙，
            // 自然轮到下一条），代价只是「晚一分钟」，换来的是不会失控。
            var woke = 0
            for (sid in candidates(ctx)) {
                if (woke >= MAX_WAKES_PER_TICK) break
                if (!allow(sid, now)) continue
                val todos = pendingTodos(ctx, sid)
                // 团队板上的活同样算「有事要做」：只看待办的话，
                // 板子上躺着能开工的任务也不会有人去接。
                val board = teamTasks(ctx, sid)
                if (todos.isEmpty() && board.isEmpty()) {
                    // 没有待办、板子上也没活：默认不叫（绝不空转）。
                    // 用户显式开了「主动找活」才叫 —— 这是比「有待办才叫」更激进的一档。
                    if (!isAutoSeek(ctx)) continue
                    if (!allowSeek(sid, now)) continue
                    val objective = runCatching {
                        GoalStore.get(ctx, sid)?.takeIf { !it.cleared }?.objective
                    }.getOrNull()
                    AgentAutoWake.requestWake(sid, buildSeekBody(objective))
                    lastSeekAt[sid] = now
                    pulseCount++
                    lastPulseAtMs = now
                    woke++
                    LogStore.i("ROUTER", "主动找活唤醒 session=" + sid + " 累计=" + pulseCount)
                    continue
                }
                // 目标读不到（没设过 / 已清除）就是 null，正文少一行，不影响自检。
                val objective = runCatching {
                    GoalStore.get(ctx, sid)?.takeIf { !it.cleared }?.objective
                }.getOrNull()
                val body = buildPulseBody(todos, objective, board)
                AgentAutoWake.requestWake(sid, body)
                lastPulseAt[sid] = now
                windowCount[sid] = (windowCount[sid] ?: 0) + 1
                pulseCount++
                lastPulseAtMs = now
                woke++
                LogStore.i("ROUTER", "自发唤醒 session=" + sid + " 待办=" + todos.size + " 累计=" + pulseCount)
            }
        }
    
        /** 所有「调度台预设 + 空闲 + 不是子会话」的会话 id。 */
        private fun candidates(ctx: Context): List<String> {
            val out = ArrayList<String>()
            // 后端不支持委派时直接返回空：那种后端下委派工具根本没注册，
            // 调度台醒来也只能「说一句」，白白花一轮 token。
            // 判据与工具注册同一份（AgentCapability），不另写。
            val backend = runCatching { com.mcp.deepseek.AuthPrefs(ctx).getBackend() }.getOrNull()
                ?: return out
            if (!com.mcp.core.llm.AgentCapability.supportsSubagent(backend)) {
                // 每个进程只说一次：心跳每分钟跑一遍，逐次刷日志会把真正有用的行冲掉。
                if (!reportedBackendUnsupported) {
                    reportedBackendUnsupported = true
                    LogStore.i(
                        "ROUTER",
                        "心跳待命：当前后端 " + backend + " 是单线运行的，没有多 Agent —— " +
                            "调度台即使醒来也派不出活。请先在「配置」里把后端切到 OpenAI 兼容。",
                    )
                }
                return out
            }
            reportedBackendUnsupported = false
            // 先读**一次**磁盘会话列表，一次干活三件事（下面两段都靠它）：
            //  1. 把 team_mode 灌进进程级真相表 —— 不灌的话，下面每次 isTeamMode(sid)
            //     都会为一条没登记的会话去解析一遍整份会话列表（N 条会话 = N 次 JSON 解析，
            //     而心跳每分钟跑一遍）。只在表里还没有这条时灌，绝不覆盖用户刚点的值。
            //  2. 磁盘段直接用这份列表，不再读第二次。
            //  3. 拿到每条会话的 updatedAt，用来过滤「早就没人管」的老会话。
            val nowSec = System.currentTimeMillis() / 1000.0
            val diskSessions = runCatching {
                val tag = com.mcp.data.LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(ctx).getBackend())
                com.mcp.data.LocalStore.loadSessions(ctx, tag)
            }.onFailure { LogStore.w("ROUTER", "读取会话列表失败: " + it.message) }
                .getOrDefault(emptyList())
            for (s in diskSessions) {
                if (SessionStateStore.TeamModeRegistry.known(s.id)) continue
                SessionStateStore.TeamModeRegistry.set(s.id, s.teamMode)
            }

            // ① 内存里有会话态的（本进程打开过、或跑过）。
            //
            // ⚠️ 这一段**只能**用 isTeamMode 判，不能读 st.teamMode：会话态是有界淘汰的，
            // 而团队开关的真相表在进程级（TeamModeRegistry），两处各读一份必然漂移 ——
            // 真机现象就是「去别的会话聊几句回来，团队自己关了」。
            //
            // 按 lastAccessAt 降序：这条路要**确定性**（见 idleCandidate 的说明）。
            // ConcurrentHashMap 的遍历顺序不做保证，同一份代码两次跑可能挑中不同会话。
            val inMemory = SessionStateStore.states.entries.toList()
                .sortedByDescending { it.value.lastAccessAt }
            for ((sid, st) in inMemory) {
                if (sid.isBlank()) continue
                if (st.isBusy || st.isStopping) continue
                // 子 Agent 会话要排除：它们的 presetFor 会回落到「当前预设」，
                // 于是看起来也像调度台；可它们一旦有待办，心跳就会去叫子 Agent 自转，
                // 谁也没让它干这个。
                if (com.mcp.ChatBridge.isSubagentSession(sid)) continue
                // 判据是**团队开关**（会话级），不是某个预设：预设里已经没有「调度台」这一档了，
                // 团队能力改由输入区开关提供（见 ChatBridge.setTeamMode）。
                if (!com.mcp.ChatBridge.isTeamMode(sid)) continue
                if (!out.contains(sid)) out.add(sid)
            }
            // ② 只在磁盘上的会话（本进程还没打开过）。
            //
            // 少了这一段，「重开 App 后自动接着干」就不成立：会话态是内存的，进程重启后为空，
            // 心跳会认为「一条团队会话都没有」而静默不动 —— 而用户看到的是一条待办还挂在那里。
            //
            // ⚠️ 这一段必须带「最近还活着」这道闸（[ACTIVE_WINDOW_SEC]）。早先没有它，于是
            // 用户在某条会话里开过一次团队，那条会话就**永久**留在候选池里，半年后重开 App
            // 也可能被叫醒开一轮、花掉他的 token —— 而用户点的是设置页那个总闸，
            // 他以为「让当前这条会话自己接着干」，实际是「让历史上所有开过团队的会话
            // 一起自己接着干」。这就是「团队设置会感染其它会话」的真身。
            //
            // 磁盘值在这一段就是权威（整份列表已经在手上），不再回头调 isTeamMode ——
            // 那会对每条会话各读一次整份列表，几十条就是几十次解析。
            for (s in diskSessions) {
                if (!s.teamMode) continue
                if (out.contains(s.id)) continue
                if (nowSec - s.updatedAt > ACTIVE_WINDOW_SEC) continue
                out.add(s.id)
            }
            return out
        }

        /**
         * 磁盘会话「还算活着」的时限：3 天。
         *
         * 取 3 天而不是更短：周末放两天回来接着干是常态，卡 24 小时会「一觉醒来它不干活了」。
         * 也不取更长：一周没碰过的会话再自己开轮，用户只会觉得「它怎么突然动了」，
         * 而且那时候它的待办八成早就过期了。
         */
        private const val ACTIVE_WINDOW_SEC = 3 * 24 * 3600.0

        /**
         * 挑一条「现在叫得醒」的会话；没有就返回 null。
         *
         * 单独暴露出来，是给 [CodeWatch] 用的：文件变动那条路每次只叫一条会话，
         * 它**必须**和心跳用同一套判据、同一套排序。早先那边自己遍历
         * `SessionStateStore.states`（ConcurrentHashMap，顺序不做保证）取第一条，
         * 于是同一份代码改两次，醒来的是两条不同的会话 —— 用户视角就是「窜会话」。
         */
        internal fun idleCandidate(ctx: Context): String? = candidates(ctx).firstOrNull()

        /**
         * 给设置页的一句话：「现在到底会有哪几条会话自己接着干」。
         *
         * ## 为什么非要有它
         *
         * 设置页那个开关是个**总闸**，而用户的心智模型几乎必然是「当前这条会话的开关」——
         * 于是他打开它之后，半天后回来发现**另一条**会话冒出了新回复，第一反应就是
         * 「团队设置串到别的会话去了」。这不是疑心，是界面没把作用域说清楚。
         *
         * 所以这里直接把作用域摆出来：要么「谁都不会自己动」，要么逐条点名。
         * 和 [diagnoseNow] 的分工：那个是「点一下看这次为什么不动」，这个是「常态下会动谁」。
         */
        fun summaryNow(): String {
            val ctx = appCtx ?: return "（还没初始化，重开一次 App）"
            if (!isEnabled(ctx)) return "总闸是关的：不会有任何会话自己开轮"
            val backend = runCatching { com.mcp.deepseek.AuthPrefs(ctx).getBackend() }.getOrNull()
            if (backend == null || !com.mcp.core.llm.AgentCapability.supportsSubagent(backend)) {
                return "当前后端不支持派活，这条不会生效"
            }
            val ids = candidates(ctx)
            if (ids.isEmpty()) return "现在没有符合条件的会话（要开着团队 + 最近 3 天动过）"
            val titles = runCatching {
                val tag = com.mcp.data.LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(ctx).getBackend())
                com.mcp.data.LocalStore.loadSessions(ctx, tag)
                    .associate { it.id to it.title.ifBlank { it.id.take(8) } }
            }.getOrDefault(emptyMap())
            val shown = ids.take(5).joinToString("、") { titles[it] ?: it.take(8) }
            val rest = if (ids.size > 5) " 等 " + ids.size + " 条" else ""
            return "会有 " + ids.size + " 条会话自己接着干（每分钟最多叫一条）：" + shown + rest
        }
    
        /** 冷却 + 限流。 */
        private fun allow(sid: String, now: Long): Boolean {
            val last = lastPulseAt[sid] ?: 0L
            if (now - last < COOLDOWN_MS) return false
            val start = windowStart[sid] ?: 0L
            if (now - start > WINDOW_MS) {
                windowStart[sid] = now
                windowCount[sid] = 0
                return true
            }
            return (windowCount[sid] ?: 0) < MAX_PER_WINDOW
        }

        /** 「主动找活」的冷却：1 小时最多一次（比普通自检稀疏得多）。 */
        private fun allowSeek(sid: String, now: Long): Boolean {
            val last = lastSeekAt[sid] ?: 0L
            return now - last >= SEEK_COOLDOWN_MS
        }

        /**
         * 「主动找活」的唤醒正文。
         *
         * 与 [buildPulseBody] 的区别：那份是「你有活没干完，接着干」；
         * 这份是「你没活，看看有没有该做的」。所以必须写清三件事：
         *  1. 这不是用户发的消息（程序按心跳叫的）；
         *  2. **可以什么都不做** —— 没有该做的就一句话说明然后停；
         *  3. 找活的方向（看代码/日志/待办/板子），别让它空转。
         */
        private fun buildSeekBody(objective: String?): String {
            val goalLine = objective?.takeIf { it.isNotBlank() }
                ?.let { "会话目标：" + it + "\n\n" } ?: ""
            return PULSE_PREFIX +
                "这是团队的定时自检（不是用户发来的消息）。\n" + goalLine +
                "当前没有待办，任务板上也没有活。**请看看有什么可做的**：\n" +
                "1. 读一下工作区的代码 / 日志 / 文档，看有没有明显的问题（编译错误、TODO、过期配置）；\n" +
                "2. 看看有没有该修的 bug、该补的测试、该更新的文档；\n" +
                "3. 有值得做的 —— 直接派队友去做（先 team_task_create 登记，再 subagent 带 task_id）；\n" +
                "4. **没有值得做的就什么都不做**：一句话说明「看过，无需处理」然后停。\n" +
                "不要为了有产出而造活，也不要复述这份清单。"
        }
    
        /** 该会话还没做完的待办（只看属于它自己的）。 */
        private fun pendingTodos(ctx: Context, sid: String): List<TodoTask> = runCatching {
            TodoStore.load(ctx, sid).filter {
                (it.status == TodoStatus.PENDING || it.status == TodoStatus.IN_PROGRESS) &&
                    (it.sessionId == null || it.sessionId == sid)
            }
        }.getOrDefault(emptyList())

        /**
         * 这条会话**该看的团队板**上还有哪些活。
         *
         * ## 为什么待办不够
         *
         * 待办（[TodoTask]）是「我自己列的计划」，团队任务板是「整队共享的活」。
         * 只看待办的话，主控把三条任务写进板子、自己一条待办都没列，心跳就认为它没事 ——
         * 板子上明明躺着两条能立刻开工的活，谁也不会去接。
         *
         * ## 什么时候叫
         *
         * 1. **能开工的**：无主 + 前置都完成 —— 这是最该推一把的一档；
         * 2. **我名下没做完的**：认领了却一直挂着，可能干到一半被打断了。
         *
         * 已完成的、被别人认领的、前置没齐的，都不叫：叫了也只能干看着。
         *
         * ## 只叫团队根
         *
         * 板子按**根会话 id** 存，一个团队一块板。子会话也该看这块板，但它不能自己开轮
         * （ChatBridge 的入口守卫会把它转投根会话）。这里只认根：否则同一 team 下 N 条
         * 会话会为同一块板子各醒一轮，那是纯粹的重复烧钱。
         */
        private fun teamTasks(ctx: Context, sid: String): List<com.mcp.core.team.TeamTask> = runCatching {
            val root = com.mcp.team.TeamRoot.of(sid)
            // 只有根本身才叫；子会话会由根代劳。
            if (root != sid) return emptyList()
            // 顺手把「占着活但人已经不在了」的任务放回待认领 ——
            // 不回收的话，一条死任务会永久挡着它后面所有依赖它的活。
            runCatching {
                com.mcp.TeamTaskStore.reclaimStale(
                    ctx = ctx,
                    teamId = root,
                    // 判据与任务板工具同源：subagent 激活 + workflow 在册都算「人还在」。
                    isOwnerGone = { ownerId -> com.mcp.team.TeamPresence.isGone(ownerId) },
                )
            }
            val all = com.mcp.TeamTaskStore.load(ctx, root)
            all.filter { t ->
                if (t.status == com.mcp.core.team.TeamTaskStatus.DELETED) return@filter false
                // 我名下没做完的。
                val mine = t.ownerId == sid &&
                    t.status == com.mcp.core.team.TeamTaskStatus.IN_PROGRESS
                // 没人接、现在就能开工的。
                val ripe = t.status == com.mcp.core.team.TeamTaskStatus.PENDING &&
                    t.ownerId == null &&
                    com.mcp.core.team.TeamTaskBoard.isReady(all, t)
                // 进入独立评审的任务要叫醒根：它得去派 Critic（R2）或提醒人审（R3）。
                val awaitingReview = t.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW
                mine || ripe || awaitingReview
            }
        }.getOrDefault(emptyList())
    
        /**
         * 叫醒用的正文。
         *
         * 三件事必须说清楚，否则模型会误解这一轮的性质：
         *  1. **不是你发的消息**（是程序按心跳叫的），所以别问「你需要什么」；
         *  2. 待办清单原文给它（它自己写的，但会话可能被压缩过）；
         *  3. 允许它什么都不做 —— 判断已无进展就停下并说明，这比硬跑更有价值。
         */
        private fun buildPulseBody(
            todos: List<TodoTask>,
            objective: String? = null,
            board: List<com.mcp.core.team.TeamTask> = emptyList(),
        ): String {
            val list = todos.joinToString("\n") { "- [" + it.status.wire + "] " + it.title }
            // 团队板单独一段：它是**共享的活**，不是「我列的计划」，
            // 混进待办清单里模型会分不清哪条是自己写的、哪条是整队共享的。
            val boardSection = if (board.isEmpty()) "" else {
                val rows = board.take(20).joinToString("\n") { t ->
                    // ownerId 是跨模块的 public API 属性，智能转换不成立，先取到局部变量。
                    val owner = t.ownerId
                    val who = when {
                        t.status == com.mcp.core.team.TeamTaskStatus.IN_REVIEW ->
                            when {
                                com.mcp.core.team.TeamReviewMode.humanRequired(t.riskLevel, t.reviewMode) -> "待人审"
                                t.reviewMode == com.mcp.core.team.TeamReviewMode.MAIN -> "待主控审批"
                                else -> "待独立评审"
                            }
                        owner == null -> "无主，可以抢"
                        else -> "已由 " + (t.ownerName ?: owner.take(8)) + " 认领"
                    }
                    "- [" + t.id + "][" + t.status.wire + "] " + t.subject + "（" + who + "）"
                }
                "\n团队任务板上还有这些活（整队共享，用 team_task_* 认领或更新）：\n" + rows + "\n"
            }
            // 目标优先：用户定的目标才是「为什么要有这些待办」的答案。
            // 只给待办的话，自检容易退化成「把清单一条条划掉」，而不是「朝着目标推进」。
            val goalLine = objective?.takeIf { it.isNotBlank() }
                ?.let { "会话目标：" + it + "\n\n" } ?: ""
            return PULSE_PREFIX +
                "这是团队的定时自检（不是用户发来的消息）。\n" + goalLine +
                (if (todos.isEmpty()) "" else "当前待办还没完成：\n" + list + "\n") +
                boardSection + "\n" +
                "请判断下一步：\n" +
                "1. 有能立刻推进的 —— 直接派队友去做，别先问用户；\n" +
                "2. 卡住了（缺信息、需要用户决定）—— 用一句话说清缺什么，**然后停**，不要反复重试；\n" +
                "3. 已经做完或不该继续 —— 把对应待办更新掉，说明原因后停。\n" +
                "不要复述这份清单，也不要解释你在自检。"
        }
    
        private fun prefs(ctx: Context) =
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
