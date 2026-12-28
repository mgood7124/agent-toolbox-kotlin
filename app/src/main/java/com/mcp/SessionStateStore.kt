package com.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级会话态仓库（M6）。
 *
 * 手机桥（Tabs 创建）与桌面桥（WebApiServer 创建）**同进程共存**，各自 new 一个 ChatBridge
 * 就会让同一个 sid 存在两份 [ChatBridge.SessionState]：history 镜像、续聊锚点、
 * isBusy/streamJob、待回答的 ask_user 各一份，而磁盘日志只有一份。表现：
 *
 *  - **信息流不同步**：一端追加的消息只进自己那份内存镜像，另一端（含会话列表的 msgCount、
 *    历史分页、@UI 重建）看到的还是旧快照；模型下一轮的上下文也会缺对方轮次；
 *  - **运行状态不同步**：桌面点「停止」停不掉手机发起的流——stopStream 读的是本实例的
 *    state(sid).isBusy（false）而被守卫静默忽略；ask_user 提交同理（deferred 在对方实例里）；
 *  - 同一会话可能被两端各起一条流（各自的 isBusy 互不可见），日志交错。
 *
 * 修法：会话态提升为进程级唯一持有者，连同 history 锁与落盘互斥锁一起共享，与磁盘日志
 * （唯一的持久化真相）对齐。注意 [ChatBridge.currentSessionId] 仍是**每实例**字段——
 * 手机与桌面各自的 UI 焦点不同，不能共享。
 */
internal object SessionStateStore {

    /** sid → 会话态（进程内唯一）。淘汰策略仍在 ChatBridge.evictIdleStatesIfNeeded 里。 */
    val states = ConcurrentHashMap<String, ChatBridge.SessionState>()
    
    /**
     * 会话级「团队」开关的**进程级真相**（sid → 是否开团队）。
     *
     * ## 为什么不能只放在 [ChatBridge.SessionState.teamMode] 里
     *
     * 会话态是**有界淘汰**的（ChatBridge 的 MAX_SESSION_STATES = 16，见 evictIdleStatesIfNeeded），
     * 而团队开关此前只有会话态这一份内存副本，读口 ChatBridge.isTeamMode 也只查它。
     * 于是一条开着团队的会话，只要用户去别的会话多聊几轮、把会话态挤满 16 个，它就会被淘汰、
     * teamMode 变回 false：组包时团队说明段消失，工具面重建后派活工具消失，
     * 而磁盘上的 team_mode 还是 true ——「切个窗口团队就没了，重开 App 又回来了」。
     *
     * 更麻烦的是**别的会话能影响它**：淘汰由任意会话的访问触发，用户感受就是
     * 「团队开关会跟着另一个会话乱变」。这就是「窜会话」的第二个来源。
     *
     * ## 做法
     *
     * 提到进程级，与 [TokenLedger] 同一条理由：**磁盘只有一份，内存就不能只有两份**。
     * 会话态被淘汰不影响它；进程重启后第一次问某会话时，由 [bindLoader] 注入的读盘口
     * 回落一次并缓存 —— 读不到就**不缓存**，免得把一次 IO 失败钉成永久的 false。
     */
    object TeamModeRegistry {

        /** sid → 团队开关。进程内唯一，不受会话态淘汰影响。 */
        private val modes = ConcurrentHashMap<String, Boolean>()

        /**
         * 读盘回落口：给定 sid 返回磁盘上的 team_mode；读不到 / 会话不存在返回 null。
         *
         * 由 :app 的 ChatBridge 注入 —— 与 [TokenLedger.bindLedgerFile] 同款做法，
         * 本对象不碰 Context 与后端标签。
         */
        @Volatile
        private var loader: ((String) -> Boolean?)? = null

        /**
         * 已经问过磁盘的会话。
         *
         * 为什么必须有：读盘 = 整份 sessions.json 解析，而 [get] 跑在热路径上
         * （每轮组包取团队说明段、构建会话工具箱、写守卫判断）。子 Agent 会话的 id
         * **不在**会话列表里，若不定这个标记，它每一轮都会去 loadSessions 一次 ——
         * 一次组包几十毫秒全耗在解析一份用不上的 JSON 上。
         *
         * 记「问过」而不是「读到了」：读不到也是确定答案（这条会话没开团队），
         * 当次就算完。新建会话先登记会话态、后落盘的时间窗里若问过一次，
         * 后续 [set] 会显式覆盖，不存在卡在错误值上的情况。
         */
        private val queried = ConcurrentHashMap.newKeySet<String>()

        /**
         * 「这条会话属于哪个团队根」的解析口（由 :app 注入 `TeamRoot.of`）。
         *
         * ## 为什么必须追根
         *
         * 团队开关挂在**根会话**上（`sessions.json` 里那一行）。而子 Agent 有自己独立的
         * 子会话 id，它**不在** sessions.json 里（落在 `filesDir/subagent/`）。于是同样一句
         * `isTeamMode(childSid)`，在子 Agent 身上恒为 false —— 而它恰恰是最需要这个答案的角色：
         *
         *  - `SessionToolboxes.build(childSid)`：团队为假 → 任务板工具补不进它的桶 →
         *    提示词教它 `team_task_list`，它一调就是「未知工具」；
         *  - `TeamWriteGuard`：团队为假 → 直接返回空串 → 写范围冲突提醒对队友永不生效；
         *  - `TeamProgressSync`：同一个口 → 进度同步不到板子上。
         *
         * 三处断点其实是**同一个缺失**：没有人把「子会话」翻译成「它属于哪个团队」。
         * 修在这里而不是分别改三段判据 —— 只改一处，三处一起活，而且不会有人漏改。
         */
        @Volatile
        private var rootResolver: ((String) -> String)? = null

        /**
         * 子会话 id → 根会话 id 的缓存。
         *
         * 父子关系在一次进程生命周期内不变（子会话一旦落盘就固定挂在那个父上），算一次就够。
         * 不缓存的话每次都要 `TeamRoot.of` → `ChildSessionIndex.all()` → 扫一遍
         * `filesDir/subagent/`：而 [get] 跑在写文件、建工具箱这类热路径上，
         * 一次扫盘几十毫秒，写一个文件就要付一遍。
         */
        private val roots = ConcurrentHashMap<String, String>()

        /** 绑定读盘口。进程内绑一次就够了（每个 ChatBridge init 都会调，覆盖无害）。 */
        fun bindLoader(l: ((String) -> Boolean?)?) {
            loader = l
            // 换了口就是换了真相来源：已问过的记录一律作废，下次重新问。
            queried.clear()
        }

        /** 绑定「子会话 → 团队根」的解析口（与 [bindLoader] 一起在 ChatBridge init 里注入）。 */
        fun bindRootResolver(l: ((String) -> String)?) {
            rootResolver = l
            roots.clear()
        }

        /** 该会话此刻是否开着团队。 */
        fun get(sid: String?): Boolean {
            val id = sid?.takeIf { it.isNotBlank() } ?: return false
            // ⚠️ **先追根，再看缓存**。顺序反了就是一次静默失效，这里踩过：
            //
            // 早先第一行是 `modes[id]?.let { return it }`（先查缓存）。只要有任何一条路径
            // 拿子会话 id 写进过 modes（界面点开子 Agent 时 `applySessionOptions` 回填的
            // 那个 ChatSession 是现造的、teamMode 恒 false），缓存里就躺着一个假值，
            // 而这一行会**直接返回它、永不追根** —— 追根逻辑被一次「点开子会话」废掉，
            // 而且没有任何日志可查。
            //
            // 铁律：**根会话的 teamMode 是唯一真相**，子会话不持有自己的副本、也不查自己的缓存。
            // rootOf 自身有缓存（父子关系一个进程内不变），所以这个顺序不额外花钱。
            val root = rootOf(id)
            if (root != id) return get(root)
            modes[id]?.let { return it }
            if (loader == null) return SessionStateStore.states[id]?.teamMode ?: false
            // 已经问过盘就不再问：见 [queried] 的说明。
            if (queried.add(id)) {
                val fromDisk = runCatching { loader?.invoke(id) }.getOrNull()
                if (fromDisk != null) return set(id, fromDisk)
            }
            return SessionStateStore.states[id]?.teamMode ?: false
        }

        /** 追到团队根；没有解析口 / 追不到 / 追出环时返回原 id（= 它自己就是根）。 */
        private fun rootOf(sid: String): String {
            roots[sid]?.let { return it }
            val r = rootResolver ?: return sid
            val root = runCatching { r(sid) }.getOrNull() ?: return sid
            if (root.isBlank() || root == sid) return sid
            roots[sid] = root
            return root
        }

        /**
         * 写入开关（会话态存在就一起写）。返回 [on]，便于链式取值。
         *
         * ⚠️ **子会话一律写到根上**。
         *
         * 早先这里直接 `modes[sid] = on`，于是任何一处拿子会话 id 来写就会把它钉死：
         * [get] 第一行 `modes[id]?.let { return it }` 优先返回缓存，**永不追根** ——
         * 追根逻辑被一次误写静默废掉，而且没有任何日志。
         *
         * 现实中至少两条路会带子会话 id 进来：界面点开子 Agent 时 `applySessionOptions`
         * 回填（那个 ChatSession 是现造的，teamMode 恒 false），以及子会话页面上的团队按钮
         *（它按后端能力显示，不认「这条是不是子会话」）。两条都该改的是根 —— 团队开关本来就
         * 是**根会话的属性**，子会话只是继承。
         */
        fun set(sid: String, on: Boolean): Boolean {
            val id = sid.takeIf { it.isNotBlank() } ?: return on
            // 子会话**不持有自己的团队开关**：它继承根会话的那一个。
            //
            // 这里刻意什么都不写、直接返回继承值，而不是「写到根上」。
            // 「写到根上」看起来更顺手，但副作用跨会话：用户在子 Agent 页面上点一下团队，
            // 主会话也跟着开了 —— 那是一棵树的开关，不是这个子 Agent 的。
            // 真要改，用户应当回到主会话去改，那才是这个属性的归属地。
            //
            // 保留返回值语义：调用方（popup 的 res.enabled）拿到的是**实际生效值**，
            // 界面据此把按钮摆成继承来的状态，看上去不会「点了没反应」。
            val root = rootOf(id)
            if (root != id) return get(root)
            modes[root] = on
            SessionStateStore.states[root]?.teamMode = on
            return on
        }

        /**
         * 只在**尚未登记**时按给定值播种；已登记则原样保留，返回最终生效值。
         *
         * 给「打开会话时按落盘值回填」用。这条路径的输入是**会话列表里的快照**，而那份列表
         * 可能已经落后于用户刚做的操作：`Tabs.sessions` 是 loadSessions 那一刻的拷贝，
         * 用户在输入区点开团队之后它**不会**跟着改。若这里直接覆盖，就会出现真机症状 ——
         * 「在这条会话里开了团队，切走再回来，团队自己关了」（真相表被陈旧快照盖掉）。
         *
         * 所以取舍是：**用户在进程内的操作最权威**，快照只在第一次见面时说了算。
         * 跨进程的场景（重开 App）走的是 [queried]/读盘回落，不会漏。
         */
        fun seed(sid: String, on: Boolean): Boolean {
            val id = sid.takeIf { it.isNotBlank() } ?: return on
            modes[id]?.let { return it }
            // 子会话不播种：它的团队状态由根会话决定，播进来就是一个会盖掉追根的假值。
            //
            // 这条路径的输入是 `Tabs.openWindow` 拿到的 ChatSession —— 而点开子 Agent 时
            // 那个对象是**现造**的（`Tabs.openChildAgent`），teamMode 恒为默认 false。
            // 不拦的话：点一次子会话 → modes[childSid]=false → 从此这条子会话永远「没开团队」。
            if (rootOf(id) != id) return get(id)
            return set(id, on)
        }

        /** 会话被删除时调用：连缓存一起清掉，否则重建同 id 会话会继承旧开关。 */
        fun forget(sid: String) {
            modes.remove(sid)
            // 「问过盘」的标记也要清：同 id 会话重建后要能重新按磁盘定值，
            // 否则它会被当成「已问过」直接读会话态（新会话态里是 false），凭空关掉团队。
            queried.remove(sid)
        }

        /** 该会话是否已在本进程登记过（诊断用）。 */
        fun known(sid: String?): Boolean = sid != null && modes.containsKey(sid)
    }

    /**
     * Token 看板的**记账计数器**（进程级唯一）：`seq` 单调递增、`cumulative` 逐步累加。
     *
     * ## 为什么必须提进程级
     *
     * 这两个值原先还是 ChatBridge 的实例字段。同进程里确实有**两个** ChatBridge
     * （Tabs 的手机桥 + WebApiServer 的桌面桥，见本文件顶部说明），于是同一个会话的流水
     * 文件被两套计数器交替写：各自从 0 开始数，同一个 seq 出现两次、累计从 4003658
     * 掉回 204630（真机实测：e019b5da 有 84 条重复 seq / 6 处累计倒退）。
     *
     * 而前端是按 seq 做 upsert、按 seq 翻页的 —— 撞号就意味着「后写的那条把先写的覆盖掉」
     * 与「翻更早整片跳过」。这和本文件顶部把 history/isBusy 提成进程级的理由完全一致：
     * **磁盘只有一份，内存就不能有两份**。
     *
     * ## 为什么还要落盘（[seed] + [TokenLedgerFile]）
     *
     * 进程重启后计数器同样归零，而流水文件是持久的 —— 于是「旧行 seq=283、新行 seq=1」
     * 这种倒退照样发生。所以每会话首次记账前先播种：
     * `seq = max(盘上 seq)`、`cumulative = max(盘上 cumulative)`。
     * 播种**只读不改**：已有的重复 seq 原样保留，不做去重/重编号。
     *
     * ## 但累计不能只靠流水（用户 2026-11-30 指出）
     *
     * 若累计的唯一持久化来源是流水分片，那么「清空流水」就等于把总账一起抹了 ——
     * 用户的原话是「不应该归零吧，不然没有参考」。这是对的：明细是小票，累计是总账，
     * 撕小票不该把总账也烧了。
     *
     * 所以账本另存一个 `<tag>_ledger_<sid>.json`（见 [com.mcp.data.TokenLedgerFile]）：
     *  - 播种优先读它，读不到（老会话）才回落到扫流水，读完立刻补写一份；
     *  - 清空流水只删 `<tag>_flow_*` 分片，**不碰账本**，累计与 seq 都还在；
     *  - 删会话时整个目录一起删，语义正确（那是「连记录都不要了」）。
     */
    object TokenLedger {

        /** seq 分配锁：`++` 必须与「落盘」在同一临界区，否则两条流会拿到同一个号。 */
        private val lock = Any()

        /** 全局序号（跨会话单调递增；同 seq 在两个会话撞车会让前端 upsert 错位）。 */
        private var seq = 0L

        /**
             * **按会话**的累计（sid → tokens）：前端「会话累计Token」显示的是本会话的总和。
             *
             * 旧实现是一个全局 `cumulative` 字段，[cumulative] 直接返回它 —— 于是每个会话的
             * 账本文件都被写进了**全进程累计**。真机审计（2026-11-30）抓到的形态：会话
             * 3feae47a 一条流水都没有，账本里却是 118,093,858；6516af98 流水求和 309 万、
             * 账本 1.24 亿 —— 那是所有会话加起来，挂在任何单个会话名下都是假的。
             *
             * 序号仍必须是**全局**的（前端按 seq upsert / 按 seq 翻页，两个会话撞号会错位），
             * 只有累计是会话维度的。两者语义不同，故分开存。
             */
        private val cumulatives = HashMap<String, Long>()

        /**
         * 会话累计**缓存**统计（sid → 分母 prompt / 分子 hit）。
         *
         * 与 [cumulatives] 同一条理由：它是「会话累计」这个参考值，必须跨进程重启活着。
         * 早先它只挂在 [ChatBridge.SessionState] 上（纯内存）—— 冷启动 / 会话态被 LRU 淘汰后
         * 归零，看板的「平均缓存」就显示「—」（用户问的正是这个）。
         * 现在随账本一起落盘（[TokenLedgerFile]），[seed] 时读回来。
         */
        private val cachePrompts = HashMap<String, Long>()
        private val cacheHits = HashMap<String, Long>()
    
            /** sid 为空时的兜底桶：单元测试与「还没绑定会话」的记账落这里。 */
            private const val GLOBAL_BUCKET = ""
    
            /** 取某桶的累计；调用方必须已持有 [lock]。 */
            private fun cumulativeLocked(sid: String?): Long = cumulatives[sid ?: GLOBAL_BUCKET] ?: 0L

        /** 已按盘上数据播种过的会话（只影响播种开销，不影响正确性）。 */
        private val seeded = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

        /**
         * 账本文件提供者（由 :app 在 ChatBridge 初始化时注入）。
         *
         * 用注入而不是直接 new：账本文件要 Context 与 backendTag，这两样只有 ChatBridge 有。
         * 为 null 时退化成「只在内存里记账」（单元测试就是这种形态）。
         */
        @Volatile
        private var ledgerProvider: ((String) -> com.mcp.data.TokenLedgerFile?)? = null

        /** 绑定账本文件提供者。进程内只需要绑一次（每个 ChatBridge init 都会调，覆盖无害）。 */
        fun bindLedgerFile(provider: ((String) -> com.mcp.data.TokenLedgerFile?)?) {
            ledgerProvider = provider
        }

        /**
         * 把当前 (seq, cumulative) 落到该会话的账本文件。
         *
         * 调用方必须已持有 [lock]：账本里的数字要与内存值成对落盘，
         * 否则并发写会让文件的 seq 比 cumulative 新（或反之），重启后播种读出半套值。
         */
        private fun persistLocked(sid: String?) {
            if (sid.isNullOrBlank()) return
            val file = runCatching { ledgerProvider?.invoke(sid) }.getOrNull() ?: return
            // 只有几十字节，但仍是 IO：失败不影响记账（账本是参考值，不是正确性依赖）。
            // 写的是**该会话自己的**累计（cumulativeLocked），不是进程总和 —— 账本文件按会话分，
            // 写进总和才是 v1 那个「每个会话都记着 1.24 亿」的污染来源。
            // 版本号一并落盘：读取时靠它认出 v1 的污染值并丢弃（见 TokenLedgerFile.read）。
            runCatching {
                file.write(
                    seq, cumulativeLocked(sid),
                    com.mcp.data.TokenLedgerFile.VERSION_CURRENT,
                    cachePrompts[sid] ?: 0L, cacheHits[sid] ?: 0L,
                )
            }
        }

        /**
         * 按盘上数据播种一次计数器。重复调用无副作用。
         *
         * 取值顺序：**账本文件与流水 watermark 各取所长**。
         *  - seq 是全局量：两边取大者都对（新号只要大于盘上已出现的最大号即可）；
         *  - cumulative 是会话量：只认 **v2** 账本 + 流水。v1 账本里的累计是旧 bug
         *    写进来的「全进程累计」，必须丢弃，否则本会话凭空背上上亿 token。
         * 播种是**就高不就低**：已经比盘上大就保留内存值（同一进程内先记了账、
         * 后补播种时不能把计数器往回拨）。
         */
        fun seed(sid: String, watermark: () -> com.mcp.data.TokenFlowStore.Watermark) {
            if (sid.isBlank()) return
            // 占坑与读写在同一个临界区：并发调用者要么看到「已播种」，要么排队等第一次扫完。
            // 扫描本身很轻（多数会话只有几个几百 KB 的分片），不值得为它拆两把锁。
            synchronized(lock) {
                if (!seeded.add(sid)) return
                val snap = runCatching { ledgerProvider?.invoke(sid)?.readSnapshot() }.getOrNull()
                val flow = runCatching { watermark() }.getOrNull()
                if (snap == null && flow == null) return
                // 序号是全局量：账本与流水各是「已出现过 / 已写过」的下界，取大者都对。
                val maxSeq = maxOf(snap?.seq ?: 0L, flow?.seq ?: 0L)
                if (maxSeq > seq) seq = maxSeq
                // 累计是**会话**量，且只有 v2 账本可信 —— v1 里那个数是旧 bug 写进来的
                // 「全进程累计」（真机实测：一条流水都没有的会话账本 1.18 亿）。
                // 采信它 = 本会话凭空背上所有会话的总开销，所以 v1 一律丢弃、以流水自愈。
                val trustedFileCum =
                    if ((snap?.version ?: 0) >= com.mcp.data.TokenLedgerFile.VERSION_CURRENT)
                        (snap?.cumulative ?: 0L) else 0L
                val flowCum = flow?.cumulative ?: 0L
                // 流水被清空过（flowCum = 0）时账本是唯一来源 —— 那正是它存在的理由。
                val cum = if (flowCum <= 0L) trustedFileCum else maxOf(trustedFileCum, flowCum)
                if (cum > cumulativeLocked(sid)) cumulatives[sid] = cum
                // 输入与命中必须来自同一快照。分片轮转后流水可能只覆盖一部分会话，
                // 按有效输入量选更完整的一对。相同输入量优先保留内存，其次账本。
                fun restoreCachePair(prompt: Long, hit: Long) {
                    if (prompt > (cachePrompts[sid] ?: 0L) && hit in 0L..prompt) {
                        cachePrompts[sid] = prompt
                        cacheHits[sid] = hit
                    }
                }
                if (snap != null && snap.version >= com.mcp.data.TokenLedgerFile.VERSION_CURRENT) {
                    restoreCachePair(snap.cachePrompt, snap.cacheHit)
                }
                if (flow != null) restoreCachePair(flow.cachePrompt, flow.cacheHit)
                // 老会话（或首次启动）顺手补一份账本：下次播种不必再扫流水，
                // 更重要的是「清空流水」时它已经在盘上兜住累计了。
                persistLocked(sid)
            }
        }

        /**
         * 把播种整个挪到 IO 线程（[seed] 的异步版）。
         *
         * 调用点都在主线程（起流路径 / 子 Agent 结算），而一个会话的分片累计可达 90 MB，
         * 顺序扫一遍要几百毫秒。幂等：同一 sid 只会真的扫一次。
         */
        fun seedAsync(sid: String, watermark: () -> com.mcp.data.TokenFlowStore.Watermark) {
            if (sid.isBlank()) return
            com.mcp.AppScope.launch(kotlinx.coroutines.Dispatchers.IO) { seed(sid, watermark) }
        }

        /**
         * **预占**一个唯一序号（只推进 seq，不动 cumulative）。
         *
         * 用于「进行中」预览：这一轮能不能记账还不知道（可能报错、可能被停止），
         * 先把号占住，让前端有一行可以就地 upsert；真落了账再 [commit]。
         *
         * 为什么必须预占而不能像旧实现那样写 `seq + 1`：两条流并发时它们的
         * `seq + 1` 是**同一个数** —— 一条流结算后另一条的预览行被覆盖，
         * 而覆盖它的那条随后又用 `++` 拿到新号，于是看板上凭空多一行、少一行。
         */
        fun reserve(sid: String? = null): Pair<Long, Long> = synchronized(lock) {
            seq += 1
            persistLocked(sid)
            seq to cumulativeLocked(sid)
        }

        /**
         * 给已预占的序号入账（累加 usage），返回入账后的累计。
         *
         * 与 [reserve] 配对使用；序号本身不再变化，因此前端按 seq upsert 就能
         * 把「进行中」那一行原地变成终态。
         */
        fun commit(tokens: Long, sid: String? = null): Long = synchronized(lock) {
            if (tokens > 0L) cumulatives[sid ?: GLOBAL_BUCKET] = cumulativeLocked(sid) + tokens
            persistLocked(sid)
            cumulativeLocked(sid)
        }

        /** 一步完成「预占 + 入账」，返回 (seq, cumulative)。 */
        fun next(tokens: Long, sid: String? = null): Pair<Long, Long> = synchronized(lock) {
            seq += 1
            if (tokens > 0L) cumulatives[sid ?: GLOBAL_BUCKET] = cumulativeLocked(sid) + tokens
            persistLocked(sid)
            seq to cumulativeLocked(sid)
        }

        /** 子 Agent 预览用的负序号（只在内存里当临时行用，**不落盘**）。 */
        fun nextTemporarySeq(): Int = temporarySeq.incrementAndGet().let { -it }

        private val temporarySeq = java.util.concurrent.atomic.AtomicInteger(0)

        /**
         * 当前累计（只读快照）。
         *
         * 必须带 sid：累计是**按会话**的（前端「会话累计Token」显示的是本会话的总和）。
         * 传 null 走兜底桶 —— 只有单元测试和「还没绑定会话」的记账会走到那里。
         */
        fun cumulative(sid: String? = null): Long = synchronized(lock) { cumulativeLocked(sid) }

        /** 全进程累计（所有会话之和）：只给「总计」类展示，**绝不**写进单个会话的账本。 */
        fun totalCumulative(): Long = synchronized(lock) { cumulatives.values.sum() }

        /** 当前序号（只读快照；测试与诊断用）。 */
        fun currentSeq(): Long = synchronized(lock) { seq }

        /**
         * 会话累计缓存统计（分母 prompt, 分子 hit）。
         *
         * 冷启动时 [seed] 已从账本读回，所以这里在「还没有任何一轮」时也能给出历史累计 ——
         * 看板的「平均缓存」不再显示「—」。
         */
        fun cacheStat(sid: String?): Pair<Long, Long> = synchronized(lock) {
            (cachePrompts[sid ?: GLOBAL_BUCKET] ?: 0L) to (cacheHits[sid ?: GLOBAL_BUCKET] ?: 0L)
        }

        /**
         * 累加一轮的缓存统计并落盘（[ChatBridge] 在 flushTokenFlow 里调用）。
         *
         * 只统计上游真报了缓存字段的轮次（调用方已按 tc.cache >= 0 过滤）。
         */
        fun addCacheStat(sid: String?, prompt: Long, hit: Long) {
            if (prompt <= 0L || hit !in 0L..prompt) return
            synchronized(lock) {
                val k = sid ?: GLOBAL_BUCKET
                cachePrompts[k] = (cachePrompts[k] ?: 0L) + prompt
                cacheHits[k] = (cacheHits[k] ?: 0L) + hit
                persistLocked(sid)
            }
        }

        /**
         * 把某个会话的账本从内存与磁盘一起清掉（**只有「删会话」该用它**）。
         *
         * 与「清空流水」语义区分得很清楚：
         *  - 清空流水 = 撕掉明细小票，总账（[cumulative]）与序号都保留；
         *  - 删会话   = 连账本一起不要了，所以这里连磁盘文件一并删。
         *
         * 删完把 [seeded] 里的记录也摘掉：这个 sid 之后要是被重新用起来，播种能正常重跑。
         */
        fun forget(sid: String) {
            if (sid.isBlank()) return
            synchronized(lock) {
                seeded.remove(sid)
                cumulatives.remove(sid)
                cachePrompts.remove(sid)
                cacheHits.remove(sid)
                runCatching { ledgerProvider?.invoke(sid)?.file()?.delete() }
            }
        }

        /** 仅供测试/重置使用。 */
        fun clear() = synchronized(lock) {
            seq = 0
            cumulatives.clear()
            cachePrompts.clear()
            cacheHits.clear()
            seeded.clear()
            temporarySeq.set(0)
            ledgerProvider = null
        }
    }

    /**
     * history 列表的进程级同步锁。
     * 原先每个 ChatBridge 各持一把；共享 history 后必须同一把锁，否则两端的
     * 「读上一条 id + 追加」（ChatBridge.addToHistory）会交错，父子链接错。
     */
    val historyLock = Any()

    /**
     * 落盘互斥锁（appendMessage / rebuildMessages 串行化）。
     * 原先每实例一把，但两端写的是**同一份**会话日志，必须跨实例串行，
     * 否则 rebuildMessages（整文件重写）与 appendMessage 并发会丢消息。
     */
    val saveMutex = Mutex()

    /**
     * **进程级工具执行作用域**：工具执行的「等待协程」挂在这里，而非实例级 toolScope。
     *
     * 为什么必须进程级：工具本体（run_code 的 Rhino/PRoot 进程、长任务）在独立线程/进程里跑，
     * 并不随 ChatBridge 实例销毁而停。若等待协程挂在实例级 toolScope，Activity finishing
     * （按返回键退出聊天页）时 `destroy() → toolScope.cancel()` 会取消等待协程，
     * 工具明明跑完了（实测 sleep 10 正常返回），结果却因 deferred 永不 complete 而回不来，
     * 表现为「工具跑完了，但结果回不来、会话卡住」。
     *
     * 语义分界：
     *  - 实例销毁（切页/退出）→ 不影响本作用域，工具照常跑完并回传；
     *  - 用户主动停止 → 由 ChatBridge.clearPendingTools 显式取消 activeToolJobs（唯一入口）。
     */
    val toolExecScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 取某会话的 DeepSeek fork 锚点（服务端会话 id + **本轮 user 消息 id**）。
     *
     * 子 Agent 用它做「同会话 + 同消息 id」fork：服务端消息树天然支持兄弟分支，
     * 于是子 Agent 继承主会话上下文、又不污染主链。
     *
     * ## 锚点必须是**本轮 user 消息**，不是 parentMessageId
     * 主 Agent 流式响应期间，MessageId 事件一到就把 parentMessageId 推进到了**本轮 assistant 消息**。
     * 拿它当父，子 Agent 会挂成主 Agent 回复的**孩子**（表现为「延续」，如 1-2-3-4-5-6）；
     * 取本轮 user 消息才能让二者成为**兄弟**（真正的分叉，如 1-2-3-{3,4}-…）。
     *
     * 依据：DeepSeek 逆向每轮创建两条连续 id 的消息 —— user(P+1)、assistant(P+2)，
     * 故本轮 user = 当前 assistant 锚点 - 1（ChatBridge 推算「停止消息 id」依赖同一规律）。
     */
    fun forkAnchor(sid: String): Pair<String, String?>? {
        val st = states[sid] ?: return null
        // serverSessionId 为空 = 尚未轮转，此时**本地 sid 就是服务端会话 id**
        // （与 ChatBridge 全链路的 `st.serverSessionId ?: sid` 一致）。
        val ssid = st.serverSessionId?.takeIf { it.isNotBlank() } ?: sid
        // 优先用**服务端下发的真实 user 消息 id**（SSE request_message_id）。
        // 旧的「parentMessageId - 1」只在 id 连续的轮次成立：走分叉后 id 会跳号
        // （台账实测 …18 → 21/22、25/26），推算出来的值指向**另一条消息** ——
        // 而这里正是 edit_message 定位兄弟分支的锚点，指错就在错的位置建分支。
        val real = st.lastUserMessageId?.takeIf { it.isNotBlank() }
        val cur = st.parentMessageId?.toLongOrNull()
        val forkParent = real ?: cur?.let { (it - 1).takeIf { v -> v >= 1 }?.toString() }
        return ssid to forkParent
    }

    /**
     * fork 上下文的字符预算（近似 token 上限，按最坏情况 1 字符 ≈ 1 token 取值：
     * 宁可少传也不冒超窗风险）。
     *
     * 为什么必须有预算：快照是**每个**子 Agent 首轮请求的全部输入前缀，而主会话历史
     * 随对话线性膨胀（实测一个 274 条的会话序列化后 65 万字符）。不封顶时子 Agent
     * 光首轮输入就吃掉整个上下文窗口，且此时压缩尚未生效 —— AgentOrchestrator 的
     * compactAgentContext 门控在 `rounds > 1`，而首轮恰是 token 峰值所在。
     */
    const val SNAPSHOT_CHAR_BUDGET = 24_000

    /** 单条正文在快照里保留的最大字符数（run_bash 之类的输出能单独到几万字符）。 */
    private const val SNAPSHOT_ENTRY_MAX = 800

    /**
     * 把某会话的**已完成历史**转成 OpenAI 消息序列（不含 system，不含悬空 tool_call）。
     *
     * OpenAI 后端无状态，fork 只能靠「把主会话历史当消息前缀」。
     * 必须用 [ChatBridge.SessionState.history] 而非 openAIMessages —— 后者在子 Agent
     * 被调起的时刻尾部往往挂着未闭合的 assistant(tool_calls)（主 Agent 正等 delegate 结果），
     * 直接当前缀会被 OpenAI 400。
     *
     * @param allowedToolNames 子 Agent 本轮**实际声明**的工具名（PTC 折叠后通常只剩
     *   run_code + agent_complete / agent_progress）。非空时，不在此集合里的历史 toolCall
     *   **降级为一行纯文本**而非回放成 function calling 序列。
     *   原因：OpenAI 兼容网关会校验「历史中出现的每个 tool_call 都必须在 tools 数组里
     *   有定义」，而主会话历史里绝大多数调用（run_bash / read_file / delegate_to_agent …）
     *   对折叠后的子 Agent 是未定义的 —— 原样回放会让**每一个**子 Agent 的首轮请求直接
     *   400 invalid_request_error。表现为「任务内容毫无差别地全挂」，因为校验发生在请求
     *   解析阶段，模型还没开始生成。降级保留了「主会话做过什么」这条线索。
     * @param charBudget 字符预算，超出时丢**最旧**的条目（近期的更相关）。
     */
    fun openAIContextSnapshot(
        sid: String,
        allowedToolNames: Set<String>? = null,
        charBudget: Int = SNAPSHOT_CHAR_BUDGET,
    ): List<com.mcp.llm.ChatMessage> {
        val st = states[sid] ?: return emptyList()
        val out = ArrayList<com.mcp.llm.ChatMessage>()
        // 快照内重新分配 tool_call id（见下方 KDoc）——历史里的 id 会有大量重复。
        var snapSeq = 0
        // 同理：id 也不能沿用**主会话正在进行的**那批——它们不重复，但快照消息会被放在
        // 「当前 user 提问」之前，与主会话后续消息拼成同一次请求，于是同一次请求里出现
        // 两批配对交错的 tool_calls/tool。收敛规则见 [nextSnapshotToolId]。
        val liveIds = liveToolCallIdsProvider?.invoke(sid).orEmpty()
        synchronized(historyLock) {
            for (h in st.history) {
                val tc = h.toolCall
                if (tc != null) {
                    if (allowedToolNames != null && tc.name !in allowedToolNames) {
                        // 降级成一条 assistant 纯文本：既不带 toolCalls 也不跟 tool 消息 ——
                        // 孤立的 tool 消息本身就是 400，必须与 assistant(tool_calls) 成对处理。
                        out.add(
                            com.mcp.llm.ChatMessage(
                                role = "assistant",
                                content = "[主会话此前调用 ${tc.name}] " +
                                    truncateForSnapshot(com.mcp.toolbox.ToolMessages.extractContent(tc.result)),
                            )
                        )
                        continue
                    }
                    // 工具结果还原为 function calling 序列：先 assistant(tool_calls)，再 tool 消息。
                    //
                    // ⚠️ **必须重分配 id**（真机 400 invalid_request_error 的真凶）：
                    // 历史里的 tool_call id 并不唯一——PTC 生成的形如 `runCode:.js.1`，序号在
                    // **每次程序运行内重置**，于是同一个会话里几百条工具调用只有几十个不同 id。
                    // 实测某个真实会话：961 条 toolCall 里只有 253 个唯一 id；24KB 快照窗口内
                    // 26 条 tool 消息只有 10 个唯一 id，其中 `runCode:.js.1` 出现 **15 次**。
                    // 回放进一次请求后，上游看到同一个 tool_call_id 匹配多条 tool 消息（且与
                    // assistant(tool_calls) 无法一一对应），必然拒绝——而它只回一句
                    // `invalid request`，不指出位置，于是表现为「无论委派什么任务、所有子 Agent
                    // 全部失败」，与任务内容毫无关系。
                    //
                    // 配对关系不变：同一条 ToolCallData 同时生成 assistant 与 tool，两处用同一个新 id。
                    val newId = nextSnapshotToolId(tc.id, liveIds) { (snapSeq++).toLong() }
                    out.add(
                        com.mcp.llm.ChatMessage(
                            role = "assistant",
                            reasoning = h.thinking.takeIf { it.isNotBlank() },
                            toolCalls = listOf(
                                com.mcp.llm.ToolCall(
                                    id = newId,
                                    function = com.mcp.llm.ToolCallFunction(tc.name, tc.arguments)
                                )
                            ),
                        )
                    )
                    out.add(
                        com.mcp.llm.ChatMessage(
                            role = "tool",
                            content = truncateForSnapshot(com.mcp.toolbox.ToolMessages.extractContent(tc.result)),
                            toolCallId = newId,
                        )
                    )
                } else {
                    out.add(
                        com.mcp.llm.ChatMessage(
                            role = if (h.isUser) "user" else "assistant",
                            content = truncateForSnapshot(h.content),
                            reasoning = if (h.isUser) null else h.thinking.takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }
        return trimToBudget(out, charBudget)
    }

    /**
     * 挑一个既不与快照内已用冲突、也不与主会话在途调用冲突的 tool_call id。
     *
     * 两类冲突都要躲：
     *  1. 快照内部重复 —— 历史里的 id 本身就是重复的（PTC 的 `runCode:.js.N` 每次程序运行重置序号）；
     *  2. 与主会话**在途**调用重名 —— 快照会被拼在当前 user 提问之前，与主会话后续消息组成
     *     同一次请求；两批同名 id 的配对交错的序列，部分网关会直接拒。
     */
    private fun nextSnapshotToolId(origin: String, live: Set<String>, next: () -> Long): String {
        var candidate = "snap_${next()}"
        var bumped = 0L
        while ((candidate in live || candidate == origin) && bumped <= 8) {
            bumped++
            candidate = "snap_${next()}_${bumped}"
        }
        return candidate
    }

    /**
     * 取「该会话正在飞行中的 tool_call id」——由 :app 层在启动时注入。
     *
     * 为什么用 provider 而不是直接引用 ChatBridge（AGENTS.md §1.3 依赖方向靠注入反转）：
     * SessionStateStore 在 :app 内但属于存储层，不该反向依赖会话调度层。
     * 为空时退化为「只避开历史自身的 id」，功能不受影响。
     */
    @Volatile
    var liveToolCallIdsProvider: ((String) -> Set<String>)? = null

    /** 快照内单条正文截断（保留头部：工具输出的结论通常在开头，末尾多是冗余日志）。 */
    private fun truncateForSnapshot(s: String): String =
        if (s.length <= SNAPSHOT_ENTRY_MAX) s
        else s.take(SNAPSHOT_ENTRY_MAX) + "…[省略 " + (s.length - SNAPSHOT_ENTRY_MAX) + " 字符]"

    /**
     * 按字符预算从**尾部**（最新）往前保留条目。
     *
     * 三条硬约束（前两条是既有，第三条是踩出来的）：
     *  1. 至少保留一条 —— 全丢等于没继承，白付一次调用；
     *  2. 结果**不能以 tool 消息开头** —— 它的 assistant(tool_calls) 前缀被裁掉后就是
     *     孤立 tool 消息，上游直接 400。故裁完再从头部跳过连续的 tool 消息。
     *  3. 结果**必须以 user 消息开头**（真机 400 `invalid_request_error`，见下）。
     *
     * **为什么第3 条也是硬约束**：OpenAI 兼容端点要求对话以 `user` 起头，而主会话历史
     * 的第一条**经常是工具调用**——PTC 会话里模型的第一个动作就是 `run_code`，
     * 于是历史是 `assistant(tool_calls) + tool` 开头。此前只跳过了开头的 `tool`，
     * 于是快照变成 `system → assistant(tool_calls) → tool → …`，被网关拒掉。
     * 症状极有欺骗性：**与任务内容无关、每个子 Agent 都失败**（校验发生在请求解析阶段），
     * 而非 fork 的子 Agent（新建会话、无历史）一切正常。
     *
     * 修法：裁完从头部跳过所有非 user 消息，直到遇到第一条 user。
     * 被跳过的 assistant(tool_calls)+tool 配对本就不可分（约束 2），一起丢掉不损失信息。
     */
    private fun trimToBudget(
        messages: List<com.mcp.llm.ChatMessage>,
        budget: Int,
    ): List<com.mcp.llm.ChatMessage> {
        if (messages.isEmpty()) return messages
        var total = 0
        var start = messages.size
        for (i in messages.indices.reversed()) {
            val cost = (messages[i].content?.length ?: 0) + 64
            if (total + cost > budget && start < messages.size) break
            total += cost
            start = i
        }
        // 必须以 user 起头：跳过头部的 tool / assistant（含成对的 tool_calls+tool），
        // 直到第一条 user。找不到user 就返回空列表——宁可让子 Agent 从零开始，
        // 也不发一个必然被上游 400 的请求。
        while (start < messages.size && messages[start].role != "user") start++
        // ── 尾部收口：快照不带任何未闭合的 tool_call ──────────────────────
        //
        // 「以 user 起头」只管住了头，尾部仍可能停在 assistant(tool_calls) 上：
        // 预算恰好在一对 tool_call/tool 之间切一刀，剪出来的就是「有调用、没结果」，
        // 拼上任务那条 user 之后上游照样回 400。整轮成对丢弃最多损失一轮，
        // 而不收口会让**每个** fork 的子 Agent 都失败 —— 后者代价大得多。
        var end = messages.size
        while (end > start) {
            val open = HashSet<String>()
            for (i in start until end) {
                val m = messages[i]
                val calls = m.toolCalls
                if (m.role == "tool") {
                    m.toolCallId?.let { open.remove(it) }
                } else if (!calls.isNullOrEmpty()) {
                    for (tc in calls) open += tc.id
                }
            }
            if (open.isEmpty()) break
            end--
        }
        // 尾部收口可能把区间削到空（整段都是未闭合调用）—— 宁可子 Agent 从零开始。
        if (end <= start) return emptyList()
        return messages.subList(start, end).toList()
    }
    /** 仅供测试/重置使用。 */
    /**
     * 内存压力下淘汰闲置会话态：只保留 [keepSid] 与**有活跃流**的会话。
     *
     * ## 为什么需要它
     *
     * 真机现场：系统只剩 755MB、本进程 PSS 891MB，`wm_destroy_activity reason=low-mem`
     * 每次切后台都在 0.2~6 秒内发生。会话态最多 16 个常驻（[MAX_SESSION_STATES]），
     * 每个都持有完整 `history: ArrayList<ChatMessage>` —— 长会话里那是几十 MB 的活对象。
     * 系统发 onTrimMemory 就是给「主动让位」的机会，这里接住它。
     *
     * ## 为什么敢淘汰
     *
     * 历史唯一的持久化真相是**磁盘日志**，会话态只是缓存。淘汰后回到该会话时
     * `stateFor` 会重建并从磁盘回灌 —— 代价是一次读盘，收益是几百 MB 堆。
     * 正在生成流的会话**绝不淘汰**：它持有 streamJob 与未落盘的缓冲。
     *
     * @return 淘汰掉的会话数
     */
    fun evictIdleUnderPressure(): Int {
        var n = 0
        for ((sid, st) in states) {
            // 正在生成 / 有流任务的绝不淘汰：它持有 streamJob 与未落盘的缓冲。
            // 当前会话也不淘汰 —— 那是用户此刻正看着的那一页。
            if (st.isBusy || st.streamJob != null) continue
            if (sid == com.mcp.ChatBridge.currentSessionIdOrNullForTrim()) continue
            states.remove(sid)
            n++
        }
        return n
    }

    /**
     * 内存压力下「放掉缓冲」：清空**非当前会话**的 openAIMessages（history 保留）。
     *
     * ## 与 [evictIdleUnderPressure] 的分工
     *  - 那个是「整条会话态都扔掉」（history + 缓冲 + 锚点全丢），下次进入要重读盘重建；
     *  - 这个是「只扔最贵的那一份」：openAIMessages 是发给模型的完整缓冲，与 history
     *    是两份独立对象（content 字符串共享，但 toolCalls / reasoning / tool 结果各有一份）。
     *    长会话里它是几十 MB 级的活对象。
     *
     * ## 为什么敢扔
     * 缓冲的唯一真相是磁盘历史 + [ChatBridge.ensureOpenAIContextSeeded] 的惰性播种：
     * 把 `sessionHistoryLoaded` 置空，下次发送时它会重新 `loadMessages` → `installHistory`
     * → `seedOpenAIMessages`，缓冲原样重建。代价是一次读盘，收益是几十 MB。
     *
     * ## 不碰什么
     *  - 正在生成 / 有流任务的会话：它持有 streamJob 与未落盘的缓冲。
     *  - 当前会话：用户此刻正看着的那一页，下一轮马上就要用。
     *  - history：那是「本地消息树」，重建要重读盘 + 重算分支，且有很多调用点直接读它。
     *
     * @return 被放掉缓冲的会话数
     */
    fun evictBuffersUnderPressure(): Int {
        var n = 0
        for ((sid, st) in states) {
            if (st.isBusy || st.streamJob != null) continue
            if (sid == com.mcp.ChatBridge.currentSessionIdOrNullForTrim()) continue
            if (st.openAIMessages.isEmpty()) continue
            st.openAIMessages.clear()
            // 置空标记：下次发送时 ensureOpenAIContextSeeded 会重新读盘播种。
            st.sessionHistoryLoaded = null
            n++
        }
        return n
    }

    // ── 按字节的会话态缓存预算（常驻路径，不依赖系统 onTrimMemory） ─────────────

    /**
     * 闲置会话态的总字节预算（默认 32MB）。
     *
     * 只约束**可淘汰**的闲置会话；当前会话、有在途流 / 等待用户输入 / 未发附件的会话受保护。
     * 32MB 的取值：Android 常见堆上限 256~512MB，要给当前会话、WebView、流式请求留足余量；
     * 被淘汰的会话下次打开时从 append-only 日志重读，功能不丢。
     */
    private const val DEFAULT_STATE_CACHE_BYTES = 32L * 1024 * 1024

    /** 预算扫描的最小间隔：stateFor 是高频路径，不能每次调用都遍历全部消息算尺寸。 */
    private const val BUDGET_SWEEP_INTERVAL_MS = 1_000L

    private val lastBudgetSweep = AtomicLong(0L)

    /**
     * 会话态缓存超过字节预算时，淘汰最久未访问的**闲置**会话。
     *
     * 与 [evictIdleUnderPressure] 的区别：那个只在系统发 onTrimMemory 时触发（往往已经太晚），
     * 而且此前唯一的常驻上限是 [ChatBridge] 的 MAX_SESSION_STATES=16「条数」——
     * 16 个长会话各几十 MB 就会把堆吃满。这里改成按**估算字节**的常驻上限。
     *
     * @return 本次淘汰的会话数
     */
    fun evictOverBudgetIfNeeded(
        now: Long = System.currentTimeMillis(),
        budgetBytes: Long = DEFAULT_STATE_CACHE_BYTES,
        minIntervalMs: Long = BUDGET_SWEEP_INTERVAL_MS,
    ): Int {
        if (budgetBytes <= 0L) return 0
        val last = lastBudgetSweep.get()
        if (now - last < minIntervalMs) return 0
        if (!lastBudgetSweep.compareAndSet(last, now)) return 0
        val current = ChatBridge.currentSessionIdOrNullForTrim()
        val protected = HashSet<String>()
        val entries = ArrayList<com.mcp.core.session.SessionMemoryBudget.Entry>(states.size)
        for ((sid, st) in states) {
            // 这些会话手里有「只活在内存里的东西」：在途流、等用户回答（Deferred）、
            // 已选但未发送的附件。淘汰它们会丢状态，不是丢缓存。
            val pinned = st.isBusy || st.streamJob != null ||
                st.pendingUserInput.isNotEmpty() || st.awaitingRootConfirm.get() > 0 ||
                st.pendingAttachments.isNotEmpty()
            if (pinned || sid == current) protected.add(sid)
            entries.add(
                com.mcp.core.session.SessionMemoryBudget.Entry(
                    sid = sid,
                    bytes = estimateStateBytes(st),
                    lastAccessAt = st.lastAccessAt,
                )
            )
        }
        val victims = com.mcp.core.session.SessionMemoryBudget.selectVictims(entries, protected, budgetBytes)
        if (victims.isEmpty()) return 0
        var n = 0
        for (sid in victims) {
            val st = states[sid] ?: continue
            // 选择与删除之间状态可能变成活跃：删除前再查一次。
            if (st.isBusy || st.streamJob != null || st.pendingAttachments.isNotEmpty()) continue
            if (states.remove(sid, st)) n++
        }
        if (n > 0) {
            LogStore.i(
                "TRIM",
                "会话态字节预算淘汰 $n 个闲置会话（预算=${budgetBytes / 1024 / 1024}MB）"
            )
        }
        return n
    }

    /**
     * 估算一个会话态的常驻字节数。
     *
     * history 与 openAIMessages 共享大部分 content 字符串引用，因此取两者较大值而不是相加；
     * 回滚快照、未发附件、易变段快照、停止前缀这些独立字符串另外加上。
     */
    private fun estimateStateBytes(st: ChatBridge.SessionState): Long {
        val historyBytes = synchronized(historyLock) {
            com.mcp.core.chat.MessageMemory.estimateAll(st.history)
        }
        val bufferBytes = estimateOpenAIMessages(st.openAIMessages)
        var extra = 0L
        st.truncateRollback?.let { snap ->
            extra += synchronized(historyLock) {
                com.mcp.core.chat.MessageMemory.estimateAll(snap)
            }
        }
        for (a in st.pendingAttachments) {
            extra += com.mcp.core.chat.MessageMemory.stringBytes(a.path)
            extra += com.mcp.core.chat.MessageMemory.stringBytes(a.name)
            extra += com.mcp.core.chat.MessageMemory.stringBytes(a.mime)
            extra += com.mcp.core.chat.MessageMemory.stringBytes(a.kind)
            extra += com.mcp.core.chat.MessageMemory.stringBytes(a.content)
        }
        for (v in st.sentVolatileParts.values) {
            extra += com.mcp.core.chat.MessageMemory.stringBytes(v)
        }
        extra += com.mcp.core.chat.MessageMemory.stringBytes(st.volatileContent)
        extra += com.mcp.core.chat.MessageMemory.stringBytes(st.lastStableSystem)
        extra += com.mcp.core.chat.MessageMemory.stringBytes(st.stoppedPrefixContent)
        extra += com.mcp.core.chat.MessageMemory.stringBytes(st.stoppedPrefixThinking)
        extra += com.mcp.core.chat.MessageMemory.stringBytes(st.pendingToolReasoning)
        return maxOf(historyBytes, bufferBytes) + extra
    }

    /** llm.ChatMessage 的保守尺寸估算（:core 的 ChatMessage 估算器无法引用 :llm 的类型）。 */
    private fun estimateOpenAIMessages(list: List<com.mcp.llm.ChatMessage>): Long {
        var n = 0L
        for (m in list) {
            n += 160L
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.role)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.content)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.reasoning)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.name)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.toolCallId)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.localId)
            n += com.mcp.core.chat.MessageMemory.stringBytes(m.cacheControl)
            m.toolCalls?.forEach { tc ->
                n += 96L
                n += com.mcp.core.chat.MessageMemory.stringBytes(tc.id)
                n += com.mcp.core.chat.MessageMemory.stringBytes(tc.type)
                n += com.mcp.core.chat.MessageMemory.stringBytes(tc.function.name)
                n += com.mcp.core.chat.MessageMemory.stringBytes(tc.function.arguments)
            }
            m.imageUrls?.forEach {
                n += com.mcp.core.chat.MessageMemory.stringBytes(it)
            }
            m.documentPaths?.forEach {
                n += com.mcp.core.chat.MessageMemory.stringBytes(it)
            }
            m.documentFileIds?.forEach {
                n += com.mcp.core.chat.MessageMemory.stringBytes(it)
            }
        }
        return n
    }

    fun clear() {
        states.clear()
    }
}
