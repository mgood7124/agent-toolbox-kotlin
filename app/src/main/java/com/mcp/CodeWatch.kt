package com.mcp
    
    import android.content.Context
    import com.mcp.agent.AgentAutoWake
    import com.mcp.preset.PresetRuntime
    import kotlinx.coroutines.CoroutineScope
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.Job
    import kotlinx.coroutines.SupervisorJob
    import kotlinx.coroutines.delay
    import kotlinx.coroutines.isActive
    import kotlinx.coroutines.launch
    import java.io.File
    
    /**
     * 监视一个目录的改动，发现变化就叫醒调度台（Super Agent 的「事件驱动」）。
     *
     * ## 它补的是哪一块
     *
     * RouterPulse 解决的是「有活没干完 → 接着干」，触发条件是**待办**。
     * 而 Super Agent 的另一个说法是「即使没人 @ 它，它也能从代码库的变动里看出问题」——
     * 那需要的是**外部事件**，不是待办。这个类就是那个事件源：文件变了 → 通知 Router。
     *
     * ## 为什么不用 android.os.FileObserver
     *
     * 它只监控**单个目录**、不递归，且 inotify 的 watch 数量在大目录树上很容易耗尽
     * （Android 上默认上限很低）。而「代码库里改了东西」天然是递归的。
     * 轮询（路径, 大小, 修改时间）指纹虽然笨，但：递归、跨挂载点、无数量上限、
     * 不需要任何权限，失败也只是「这一轮没发现」。
     *
     * ## 闸门（缺一个就会变成骚扰）
     *
     *  1. **默认关**，且必须显式给一个目录（空目录 = 关）；
     *  2. 只在**调度台会话存在且空闲**时才叫（没有 Router，叫了也没人接）；
     *  3. **静默期**：发现有变化后要等 QUIET_MS 没有新变化才叫 —— 否则保存一个文件
     *     会触发十几次（编辑器先写临时文件、再 rename、再写一次）。
     *  4. **限流**：两次唤醒之间至少 COOLDOWN_MS；
     *  5. 单次扫描有上限 MAX_ENTRIES，超过就只报「很多文件变了」，不再列清单。
     *
     * ## 和 RouterPulse 的关系
     *
     * RouterPulse 的「允许团队会话自己接着干（总闸）」是真正的总闸：文件监控除了自己的
     * ``enabled`` 开关和有效目录，还必须总闸打开才会扫描/唤醒。两者默认都关。
     * 同时开着也不会互相打架：谁先叫醒，另一边的闸门就会把它挡掉（会话会变成忙）。
     */
    object CodeWatch {
    
        /** 扫描间隔。比心跳短：代码改完希望尽快有反应；扫描本身只读文件元数据，很便宜。 */
        private const val TICK_MS = 15_000L
    
        /** 变化后的静默期：这段时间没有新变化才认为「这一轮编辑结束了」。 */
        private const val QUIET_MS = 30_000L
    
        /**
         * 两次唤醒之间的最小间隔（防连续保存刷屏）。
         *
         * 与「扫描每 TICK_MS 跑一次」是两件事：扫描一直在跑，只是不重复叫醒。
         * 用户在设置页把间隔调成 20 分钟时改的是这个值，不是扫描节奏。
         * 读盘失败就用这里的默认值，不猜。
         */
        private const val DEFAULT_COOLDOWN_MIN = 20

        /** 间隔可调范围（分钟）：下限防刷屏，上限防「调成一天后其实等于关了」。 */
        private const val MIN_COOLDOWN_MIN = 1
        private const val MAX_COOLDOWN_MIN = 720

    
        /** 单次扫描最多看多少个文件（防大仓库把别人手机拖死）。 */
        private const val MAX_ENTRIES = 2000
    
        /** 递归深度上限。 */
        private const val MAX_DEPTH = 6
    
        /** 这些目录名不进去：依赖与构建产物，改了也不算「代码变动」。 */
        private val SKIP_DIRS = setOf(
            "node_modules", "build", ".git", ".gradle", ".idea", "venv", "__pycache__", "target", "dist",
        )
    
        private const val PREFS = "code_watch"
        private const val KEY_PATH = "watch_path"
        private const val KEY_ENABLED = "enabled"

        /** 自定义唤醒间隔（分钟）。没设置过就用 [DEFAULT_COOLDOWN_MIN]。 */
        private const val KEY_COOLDOWN_MIN = "cooldown_min"
    
        /** 唤醒正文的固定前缀（理由同 RouterPulse.PULSE_PREFIX：唤醒通路默认把 body 当回执改写）。 */
        const val PREFIX = "[文件变动] "
    
        private data class Stamp(val size: Long, val mtime: Long)
    
        @Volatile
        private var appCtx: Context? = null
    
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var job: Job? = null
    
        /** 上一次扫描的快照（相对路径 → 指纹）。 */
        @Volatile
        private var snapshot: Map<String, Stamp> = emptyMap()
    
        /** 本轮变化的第一次发现时刻（0 = 当前没有待处理的变化）。 */
        @Volatile
        private var pendingSince: Long = 0L
    
        /** 上一轮已经处理到的时间（防同一批变化叫两次）。 */
        @Volatile
        private var lastHandledAt: Long = 0L
    
        /** 最近一次扫描的变动摘要（只给 buildBody 用，不参与判断）。 */
        @Volatile
        private var lastChanges: List<String> = emptyList()

        /**
         * 本批变动涉及的**文件名**（去掉「新增 / 修改 / 删除」前缀），供归属解析用。
         *
         * 与 lastChanges 分开存：那个是给人看的摘要（带前缀、会被截到 20 条），
         * 这个要能逐条拿去查 FileChangeAttribution，两者口径不同，混用会漏匹配。
         */
        @Volatile
        private var lastChangedNames: List<String> = emptyList()
    
        /** 累计唤醒次数（日志可观测）。 */
        @Volatile
        var triggerCount: Int = 0
            private set
    
        fun watchPath(ctx: Context): String = prefs(ctx).getString(KEY_PATH, "").orEmpty()

        /**
         * 监控自己的开关。旧版本没有 `enabled` 键时，以「填了目录」为开（兼容旧配置）；
         * 新写入都显式落 `enabled`，避免「填目录时意外自动打开」。
         */
        fun isEnabled(ctx: Context): Boolean {
            val p = prefs(ctx)
            if (p.contains(KEY_ENABLED)) return p.getBoolean(KEY_ENABLED, false)
            return watchPath(ctx).isNotBlank()
        }

        /**
         * 当前是否真的在监控：自己的开关开 + 总闸开 + 目录有效。
         * 设置页/保活/状态文案只看这一处，避免「开关是开的但其实没跑」。
         */
        fun isActive(ctx: Context): Boolean {
            if (!isEnabled(ctx)) return false
            if (!RouterPulse.isEnabled(ctx)) return false
            val path = watchPath(ctx)
            return path.isNotBlank() && File(path).isDirectory
        }

        /** 打开/关闭文件变动监控；保留已保存的目录与间隔，开关状态独立持久化。 */
        fun setEnabled(ctx: Context, enabled: Boolean) {
            appCtx = ctx.applicationContext
            prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
            snapshot = emptyMap()
            pendingSince = 0L
            lastHandledAt = 0L
            if (enabled && isActive(ctx)) start(ctx.applicationContext) else stop()
            LogStore.i("ROUTER", "文件变动监控 " + (if (enabled) "已开启" else "已关闭"))
        }

        /**
         * 两次唤醒的最小间隔（分钟）。默认 [DEFAULT_COOLDOWN_MIN]，用户可在设置页改。
         *
         * 读不到 / 越界一律夹回合法区间，**不抛也不猜**：
         * 这个值只影响「多久叫一次」，读失败把它当 0 会让监视变成刷屏器。
         */
        fun cooldownMinutes(ctx: Context): Int =
            prefs(ctx).getInt(KEY_COOLDOWN_MIN, DEFAULT_COOLDOWN_MIN).coerceIn(MIN_COOLDOWN_MIN, MAX_COOLDOWN_MIN)

        /** 设置唤醒间隔（分钟）；越界会被夹进 [MIN_COOLDOWN_MIN]..[MAX_COOLDOWN_MIN]。 */
        fun setCooldownMinutes(ctx: Context, minutes: Int) {
            val v = minutes.coerceIn(MIN_COOLDOWN_MIN, MAX_COOLDOWN_MIN)
            prefs(ctx).edit().putInt(KEY_COOLDOWN_MIN, v).apply()
            LogStore.i("ROUTER", "文件变动唤醒间隔已设为 " + v + " 分钟")
        }

        /** 供界面显示：默认值是多少（写提示文案用，避免两处各写一个数）。 */
        fun defaultCooldownMinutes(): Int = DEFAULT_COOLDOWN_MIN

    /**
     * 无参版本：供保活服务（静态查询，拿不到 Context）判断要不要抬前台优先级。
     * 没存过应用上下文就是 false —— 不猜。
     */
    fun isConfiguredNow(): Boolean {
        val ctx = appCtx ?: return false
        return runCatching { isActive(ctx) }.getOrDefault(false)
    }
    
        /**
         * 设置监视目录。空串 = 关闭。
         *
         * 立刻清空基线：不清的话，新目录与旧快照全不一致，会立刻报「几百个文件变了」。
         */
        fun setWatchPath(ctx: Context, path: String) {
            appCtx = ctx.applicationContext
            val wasEnabled = isEnabled(ctx)
            val trimmed = path.trim()
            // 目录清空 = 关闭；非空则保留原开关状态（旧配置首次写入时把隐含状态显式化）。
            prefs(ctx).edit()
                .putString(KEY_PATH, trimmed)
                .putBoolean(KEY_ENABLED, wasEnabled && trimmed.isNotEmpty())
                .apply()
            snapshot = emptyMap()
            pendingSince = 0L
            lastHandledAt = 0L
            if (trimmed.isBlank()) {
                stop()
                LogStore.i("ROUTER", "文件变动监视已关闭")
                return
            }
            val dir = File(trimmed)
            if (!dir.isDirectory) {
                // 明确说：给了个不存在的目录。静默接受会让用户以为「在看着」。
                LogStore.w("ROUTER", "文件变动监视未启动：不是目录 " + trimmed)
                stop()
                return
            }
            if (!RouterPulse.isEnabled(ctx)) {
                LogStore.i("ROUTER", "文件变动监视已配置，但团队自动推进总闸关着，暂不启动")
                stop()
                return
            }
            if (isActive(ctx)) {
                LogStore.i("ROUTER", "文件变动监视已启动 " + trimmed)
                start(ctx.applicationContext)
            } else stop()
        }
    
        /** 应用启动时调用：有配置才真正起线程。 */
        fun startIfConfigured(ctx: Context) {
            appCtx = ctx.applicationContext
            if (isActive(ctx)) start(ctx.applicationContext) else stop()
        }
    
        private fun start(ctx: Context) {
            if (job?.isActive == true) return
            job = scope.launch {
                // 先建基线：启动那一刻的「全部文件」不算变动。
                snapshot = runCatching { scan(File(watchPath(ctx))) }.getOrDefault(emptyMap())
                while (isActive) {
                    delay(TICK_MS)
                    runCatching { tick(ctx) }
                        .onFailure { LogStore.w("ROUTER", "文件变动扫描异常: " + it.message) }
                }
            }
        }
    
        fun stop() {
            job?.cancel()
            job = null
        }
    
        private fun tick(ctx: Context) {
            if (!isActive(ctx)) return
            val path = watchPath(ctx)
            if (path.isBlank()) return
            val now = System.currentTimeMillis()
            val current = runCatching { scan(File(path)) }.getOrDefault(emptyMap())
            val prev = snapshot
    
            // 第一轮（快照空）：只建基线，不报告。否则每次开 App 都会「发现大量变动」。
            if (prev.isEmpty()) {
                snapshot = current
                return
            }
            val changes = diff(prev, current)
            if (changes.isEmpty()) {
                // 没有新变化：之前攒着一批且已过静默期，就可以叫了。
                if (pendingSince > 0 && now - pendingSince >= QUIET_MS) flush(ctx, now)
                return
            }
            // 有新变化：更新快照与计时。pendingSince 只在**本批第一次**变化时置位。
            snapshot = current
            if (pendingSince == 0L) pendingSince = now
        }
    
        /**
         * 静默期到了：把这一批变化报给**它自己的事主**。
         *
         * 早先这里是「在团队会话池里挑一条空闲的叫醒」，于是开了好几个团队时，
         * 改动和醒来的是两条不相干的会话；更糟的是改动其实是子 Agent 刚写的，
         * 而子会话永远不在候选池里 —— 要么叫醒一个毫不相干的主会话，要么谁都不叫。
         *
         * 现在先按归属查：这批文件是哪个会话写的就投给谁，子会话自动上溯到它的父。
         * 只有整批都查不到归属（也就是你在外部编辑器里改的）才退回「挑一条团队会话」，
         * 并且正文里明说来源未知 —— 让模型知道这不是它队友的交付。
         */
        private fun flush(ctx: Context, now: Long) {
            pendingSince = 0L
            // 总闸关 / 监控关闭 / 目录失效：不唤醒任何会话。
            if (!isActive(ctx)) return
            // 按用户配置的间隔判冷却（分钟级），不再是写死的 5 分钟。
            if (now - lastHandledAt < cooldownMinutes(ctx) * 60_000L) {
                LogStore.d("ROUTER", "文件变动：冷却中，跳过本次")
                return
            }
            if (!AgentAutoWake.hasListener()) return
            val root = watchPath(ctx)
            // 归属查不到 = 这批改动不是本进程里任何会话写的（你在外部编辑器改的、
            // 或者表里早被淘汰了）。这种情况**不叫醒任何人**。
            //
            // 早先这里是「查不到就退回团队池挑一条，并在正文里说明来源未知」。
            // 那是错的：叫醒了它也只能看着一堆自己没碰过的文件发呆，白烧一轮 token，
            // 还打扰用户。文件变动监视的职责是「把队友的产出接回来」，
            // 不是「凡有风吹草动就叫一次」。
            val owners = lastChangedNames
                .mapNotNull { rel ->
                    com.mcp.team.FileChangeAttribution.lookup(File(root, rel).absolutePath)?.sessionId
                }
                // 子 Agent 写的改动要通知**它的父会话**（父若也是子 Agent 就继续往上），
                // 不能拿去开子会话的轮，也不能丢进团队池随机挑一条。
                .map { owner ->
                    val target = com.mcp.team.TeamRoot.wakeTargetOf(owner)
                    if (target != owner) {
                        LogStore.i("ROUTER", "子会话改动上溯父会话 " + owner.take(8) + " -> " + target.take(8))
                    }
                    target
                }
                .toSet()
            if (owners.isEmpty()) {
                LogStore.d("ROUTER", "文件变动：这批改动查不到归属，不叫醒任何人")
                return
            }
            // 每条事主各发一条，只带它自己改过的文件。
            //
            // 以前这里只取 owners.singleOrNull()，两条以上就退化成「随机挑一条」，
            // 于是 A 团队的文件变动会被发给 B 团队。现在按事主拆开：谁改的谁收，
            // 收到的正文里也只有自己那几个文件。
            var woke = 0
            for (owner in owners) {
                val mine = lastChangedNames.filter { rel ->
                    val who = com.mcp.team.FileChangeAttribution.lookup(File(root, rel).absolutePath)?.sessionId
                    who != null && com.mcp.team.TeamRoot.wakeTargetOf(who) == owner
                }
                if (mine.isEmpty()) continue
                // requestWake 立刻返回（真正的开轮是异步的）；这里只统计发出去的条数。
                AgentAutoWake.requestWake(owner, buildBody(mine, root))
                woke++
                LogStore.i("ROUTER", "文件变动按归属投递 session=" + owner.take(8) + " 文件=" + mine.size)
            }
            lastHandledAt = now
            triggerCount += woke
            LogStore.i("ROUTER", "文件变动触发唤醒 " + woke + " 条会话 累计=" + triggerCount)
        }
    
        /**
         * 这批变动里最晚的一次写入时刻（毫秒）；查不到返回 null。
         *
         * 唤醒正文要说清「多久之前写的」：超时的归属不是噪音，而是「写了还没人管」的
         * 证据 —— 用户明确要求过这一点，别再用「过期就当没发生」去糊它。
         */
        private fun latestWriteAt(names: List<String>, root: String): Long? =
            names.mapNotNull { rel -> com.mcp.team.FileChangeAttribution.lastWriteAt(File(root, rel).absolutePath) }
                .maxOrNull()
    
        /**
         * 唤醒正文。
         *
         * 刻意不把文件名清单当成「任务」塞给它 —— 一个文件改了不等于有问题。
         * 这里只给事实（哪些文件变了）+ 判断标准，让它自己决定要不要动手。
         * 「看到变动就必须干活」是把主动变成打扰的最快方式。
         */
        private fun buildBody(mine: List<String>, root: String): String {
            val path = appCtx?.let { watchPath(it) }.orEmpty()
            val list = if (mine.isEmpty()) "（本次变动较多，未逐条列出）" else mine.take(20).joinToString("\n") { "- " + it }
            // 写清「多久之前写的」。这里刻意不设「太老就不提」的阈值：
            // 早写过、一直没人管，恰恰是最该看见的那种改动。
            val at = latestWriteAt(mine, root)
            val whenLine = if (at == null) "" else {
                val mins = (System.currentTimeMillis() - at) / 60_000L
                if (mins <= 0) "这批改动是刚刚写的。\n"
                else "最晚一次写入在 " + mins + " 分钟前。\n"
            }
            return PREFIX +
                "监视目录 " + path + " 里，本会话（或本团队的队友）写过的文件发生了改动（这是程序检测到的，不是用户发来的消息）：\n" +
                list + "\n" + whenLine + "\n" +
                "请判断：\n" +
                "1. 这些改动是否值得处理（编译错误、明显 bug、与待办相关）—— 值得就派 Worker 去查/去修；\n" +
                "2. **不值得就什么都不做**：一句话说明「看过，无需处理」即可。不要为了有产出而造活；\n" +
                "3. 不要复述文件清单，也不要解释你在监视。"
        }
    
        private fun diff(prev: Map<String, Stamp>, cur: Map<String, Stamp>): List<String> {
            val out = ArrayList<String>()
            for ((k, v) in cur) {
                val old = prev[k]
                if (old == null) out.add("新增 " + k)
                else if (old.mtime != v.mtime || old.size != v.size) out.add("修改 " + k)
                if (out.size >= 40) break
            }
            if (out.size < 40) {
                for (k in prev.keys) {
                    if (!cur.containsKey(k)) {
                        out.add("删除 " + k)
                        if (out.size >= 40) break
                    }
                }
            }
            if (out.isNotEmpty()) {
                lastChanges = out
                // 去掉「新增 / 修改 / 删除」前缀，只留相对路径：归属表按路径查。
                lastChangedNames = out.map { it.substringAfter(" ", it) }
            }
            return out
        }
    
        /** 递归收集（相对路径 → 指纹）。目录级过滤见 SKIP_DIRS。 */
        private fun scan(root: File): Map<String, Stamp> {
            val out = HashMap<String, Stamp>()
            if (!root.isDirectory) return out
            val stack = ArrayDeque<Pair<File, Int>>()
            stack.addLast(root to 0)
            while (stack.isNotEmpty() && out.size < MAX_ENTRIES) {
                val (dir, depth) = stack.removeLast()
                val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
                for (f in children) {
                    if (out.size >= MAX_ENTRIES) break
                    val name = f.name
                    if (name.startsWith(".")) continue
                    if (f.isDirectory) {
                        if (name in SKIP_DIRS) continue
                        if (depth < MAX_DEPTH) stack.addLast(f to depth + 1)
                    } else {
                        out[f.absolutePath.removePrefix(root.absolutePath).trimStart('/')] =
                            Stamp(f.length(), f.lastModified())
                    }
                }
            }
            return out
        }
    
        private fun prefs(ctx: Context) =
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
