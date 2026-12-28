package com.mcp
    
    import org.junit.After
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertFalse
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 会话级「团队」开关的**会话隔离**防回归测试。
     *
     * 真机症状（用户报的「窜会话 / 感染其它会话」）：同一条会话里的团队开关会自己开、自己关，
     * 而且「切到别的会话聊几句再回来」最容易复现。根因是两个内存副本：
     *
     * 1. 开关只活在 [ChatBridge.SessionState.teamMode] 里，而会话态是**有界淘汰**的
     *    （MAX_SESSION_STATES = 16）。去别的会话多聊几轮就能把这条会话挤掉，读出 false ——
     *    而磁盘上还是 true，于是「切个窗口就没了、重开 App 又回来了」。
     *    → 修法：[SessionStateStore.TeamModeRegistry] 提到进程级，与 TokenLedger 同一条理由。
     *
     * 2. 打开会话时 [ChatBridge.applySessionOptions] 拿的是 Tabs.sessions 里那份**快照**回填，
     *    它落后于用户在输入区的操作。直接用快照覆盖，就会出现「刚开的团队，切走再回来自己关了」。
     *    → 修法：那条路径用 seed（未登记才写），而不是 set。
     *
     * 这个测试盯的就是这两条语义，不碰 Android 环境：只验进程级表本身。
     */
    class TeamModeRegistryTest {
    
        private val reg get() = SessionStateStore.TeamModeRegistry
    
        @After
        fun tearDown() {
            reg.bindLoader(null)
            reg.forget("sid-under-test")
            reg.forget("sid-seed")
            reg.forget("sid-disk")
            reg.forget("sid-missing")
            reg.forget("root-1")
            reg.forget("root-2")
            reg.forget("child-a")
            reg.forget("child-b")
            reg.forget("child-orphan")
            reg.forget("other")
            reg.forget("root-3")
            reg.forget("child-c")
            // 追根口与读盘口都要复位：留在进程里会影响下一个用例（它们都是 object 单例）。
            reg.bindRootResolver(null)
        }
    
        @Test
        fun `开关不随会话态淘汰而丢失`() {
            // 会话态里没有这条（= 已被 evictIdleStatesIfNeeded 挤掉），开关仍必须读得出来。
            SessionStateStore.states.remove("sid-under-test")
            reg.set("sid-under-test", true)
            assertTrue("会话态不在内存里时开关也必须还在", reg.get("sid-under-test"))
            assertFalse("写成 false 要立刻生效", reg.set("sid-under-test", false))
            assertFalse(reg.get("sid-under-test"))
        }
    
        @Test
        fun `seed 不覆盖用户刚点的值`() {
            // 用户先在输入区点了「团队」→ set(true)；随后切走再回来，打开会话那条路径
            // 拿的是陈旧快照（false）→ seed(false)。此时必须保留 true。
            reg.set("sid-seed", true)
            assertTrue("陈旧快照不得盖掉用户刚开的团队", reg.seed("sid-seed", false))
            assertTrue(reg.get("sid-seed"))
    
            // 反过来：还没登记过时，seed 说了算（跨进程重启后靠这条回填）。
            reg.forget("sid-seed")
            assertFalse(reg.seed("sid-seed", false))
            assertFalse(reg.get("sid-seed"))
        }
    
        @Test
        fun `没登记过时按磁盘回落一次且只回一次`() {
            var loads = 0
            reg.bindLoader { sid ->
                loads++
                if (sid == "sid-disk") true else null
            }
            assertTrue("磁盘上是开的，第一次问要读得出来", reg.get("sid-disk"))
            assertEquals("读到之后要缓存，不能每次都读盘", 1, loads)
    
            // 磁盘上**没有**这条会话（子 Agent 会话就是这种）：也只问一次，
            // 否则每轮组包都去解析一遍整份会话列表。
            assertFalse(reg.get("sid-missing"))
            assertFalse(reg.get("sid-missing"))
            assertEquals("查不到的会话也只能问一次", 2, loads)
        }

        @Test
        fun `子会话问团队开关要落到根会话上`() {
            // 真机断点的最小复现：团队开关挂在**根会话**上，而子 Agent 有自己的子会话 id
            // （不在 sessions.json 里）。不追根的话，凡是用子会话 id 问「团队开没开」的地方
            // 全部拿到 false —— 任务板工具补不进子 Agent 的桶、写守卫对它永不生效、
            // 进度同步不上板。
            reg.bindLoader { sid -> if (sid == "root-1") true else null }
            reg.bindRootResolver { sid -> if (sid.startsWith("child-")) "root-1" else sid }

            assertTrue("子会话必须继承根会话的团队开关", reg.get("child-a"))
            assertTrue("孙会话也一样（解析口自己会一路追到根）", reg.get("child-b"))
            assertFalse("无关会话不受影响", reg.get("other"))

            // 根上关掉团队，子会话必须跟着变 —— 否则「关掉团队」只是关掉了主控那一侧。
            reg.set("root-1", false)
            assertFalse("根关了，子会话也关", reg.get("child-a"))
        }

        @Test
        fun `没有追根口时退化为看自己`() {
            // 单测 / 无 app 层的场景：不能因为缺这个口就崩，也不能凭空认为「所有会话都开团队」。
            reg.bindRootResolver(null)
            reg.bindLoader { sid -> if (sid == "root-2") true else null }
            assertFalse("追不到根时，子会话按自己算（没开团队）", reg.get("child-orphan"))
        }

        @Test
        fun `点开子会话不许把它的团队状态钉死`() {
            // 真机复现路径：`Tabs.openChildAgent` 现造一个 ChatSession（teamMode 默认 false），
            // 进 openWindow → applySessionOptions → TeamModeRegistry.seed(childSid, false)。
            // 早先 seed 会把它写进 modes，而 get() 第一行就直接返回缓存值 —— 追根被一次点开废掉。
            reg.bindLoader { sid -> if (sid == "root-3") true else null }
            reg.bindRootResolver { sid -> if (sid.startsWith("child-")) "root-3" else sid }

            assertTrue("前提：子会话本来能继承根的开关", reg.get("child-c"))
            // 模拟点开子会话：拿一个 teamMode=false 的陈旧对象来播种。
            reg.seed("child-c", false)
            assertTrue("点开子会话之后仍必须继承根会话的开关", reg.get("child-c"))
            // 直接 set 也不许把它钉死：界面或后端任何一处误写都不该毁掉追根。
            reg.set("child-c", false)
            assertTrue("误写一次也不该让子会话彻底失去团队", reg.get("child-c"))
        }
    }
    