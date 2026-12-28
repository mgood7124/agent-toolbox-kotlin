package com.mcp.llm
    
    import java.net.HttpURLConnection
    
    /**
     * 会话作用域的在途 HTTP 连接登记表 —— 停止时**直接断 socket**的那一刀。
     *
     * ## 为什么需要它（真机 2026-12-01）
     *
     * `OpenAIClient.streamOnce` 原本靠协程取消来断连：
     *
     * ```kotlin
     * val callJob = currentCoroutineContext()[Job]
     * openConnection(...) { created -> callJob?.invokeOnCompletion { created.disconnect() } }
     * ```
     *
     * 但 ChatBridge 把整段起流包在 `withContext(NonCancellable)` 里（为了让停止不受
     * 「卡在不响应取消的同步段」影响）。NonCancellable 的 Job **永不完成**，于是：
     *
     *  - `invokeOnCompletion` 不触发 → socket 不断；
     *  - 同一段里的 `ensureActive()` 是空操作 → 读循环也不自查。
     *
     * 实测后果：点了停止，`streamJob.cancel()` 只打一个标；SSE 一行没断，模型继续吐
     * tool_calls，兜底复位又把 `isStopping` 清掉，于是「停止后继续执行工具、继续续聊、
     * 继续发请求」，前端早已 busy=false，后台一路跑到天荒地老。
     *
     * 断连不能依赖协程 Job，必须有一条与会话绑定、由停止路径**同步**触发的通道。
     *
     * ## 语义
     *
     *  - 按 **sessionId** 登记（同一会话可能因重定向多次建连，也可能有并发的标题请求）；
     *  - `disconnectAll(sid)` 立刻断开该会话全部在途连接，读循环随即抛 SocketException；
     *  - 只影响该会话，不误伤别的会话正在跑的流；
     *  - 登记/注销都不抛异常：这里出问题绝不能让一次请求失败。
     *
     * ## 为什么不用 Call 对象
     *
     * 本仓走 `HttpURLConnection`（见 `openConnection`），没有 OkHttp 的 Call。等哪天换
     * 到底层可取消的客户端，这一层的对外语义（按会话断连）仍然成立，换的是内部实现。
     */
    object ActiveStreamConnections {
    
        /** sessionId → 在途连接集合。并发读多写少，用并发 map + 同步集合。 */
        private val map = java.util.concurrent.ConcurrentHashMap<String, MutableSet<HttpURLConnection>>()
    
        /** 登记一条在途连接。sid 为空时用空串桶（避免 NPE，也不参与定向断连）。 */
        fun register(sessionId: String?, conn: HttpURLConnection) {
            if (conn == null) return
            val key = sessionId?.takeIf { it.isNotBlank() } ?: ""
            if (key.isEmpty()) {
                // 没有会话 id = 这条连接**停止时断不掉**（stopStream 按 sid 查）。
                // 不报错是因为它仍可能合法（标题 / 摘要这类与会话无关的短请求），
                // 但必须留痕：真机 12:25 与 12:35 两次停止都没有断连日志，
                // 根因正是主请求构造点漏填 sessionId，而当时这一层是完全静默的。
                com.mcp.LogStore.w("STREAM", "在建连接没有 sessionId，停止时无法定向断开（检查请求的 LLMConfig）")
            }
            runCatching {
                map.getOrPut(key) { java.util.Collections.synchronizedSet(HashSet()) }.add(conn)
            }
        }
    
        /** 注销（连接正常结束 / 出错 / 重定向换连接时都要调）。 */
        fun unregister(sessionId: String?, conn: HttpURLConnection) {
            if (conn == null) return
            val key = sessionId?.takeIf { it.isNotBlank() } ?: ""
            runCatching {
                val set = map[key] ?: return
                set.remove(conn)
                if (set.isEmpty()) map.remove(key, set)
            }
        }
    
        /**
         * 断开会话的全部在途连接，返回断开条数。
         *
         * **同步执行**：停止按钮要求即时生效，不能排到别的调度器上等。
         * `disconnect()` 本身是本地 socket 操作，几乎不阻塞。
         */
        fun disconnectAll(sessionId: String?): Int {
            val key = sessionId?.takeIf { it.isNotBlank() } ?: return 0
            val set = map.remove(key) ?: return 0
            var n = 0
            // 复制一份再遍历：disconnect 会触发读线程的 finally → unregister，直接改集合会 CME。
            val snapshot = runCatching { set.toList() }.getOrDefault(emptyList())
            for (c in snapshot) {
                if (runCatching { c.disconnect() }.isSuccess) n++
            }
            return n
        }
    
        /** 当前登记的连接总数（观测/单测用）。 */
        fun size(): Int = map.values.sumOf { it.size }
    }
    