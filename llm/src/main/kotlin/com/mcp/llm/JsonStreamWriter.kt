package com.mcp.llm
    
    import org.json.JSONArray
    import org.json.JSONObject
    import java.io.Writer
    
    /**
     * 流式 JSON 序列化：把 JSONObject / JSONArray 逐段写进 [Writer]，**不构造整份大字符串**。
     *
     * ## 为什么要有它
     *
     * `JSONObject.toString()` 会先把整棵对象序列化进一个 StringBuilder（char[]，UTF-16 两字节/字符），
     * 再 `toString()` 复制一份 String —— 对 2.3 MB 的请求体（70 万 token 上下文）就是 4.6 MB 的
     * char[] + 2.3 MB 的 String 同时存在。堆只剩几 MB 时这一步直接 OOM（真机 15:08 现场：
     * `Failed to allocate a 4718600 byte allocation`，4.7 MB ≈ 2.3 MB × 2）。
     *
     * 这里边转义边写，峰值只有固定 8 KB 缓冲 + 单次 quote 的临时串。
     *
     * 转义规则与 org.json 的 `JSONObject.quote` 完全一致（[ToOrgJsonTest] 与
     * [WriteJsonValueTest] 逐字比对输出）。
     *
     * 原先是 [OpenAIClient.writeJsonValue] 的实例方法（只给 writeBody 用）；Token 流水落盘
     * 也要流式写，所以抽成 public 工具，OpenAIClient 保留同名委托（测试仍按老路径调）。
     */
    object JsonStreamWriter {
    
        /**
         * 把 [v] 写成 JSON 文本进 [w]。
         *
         * @param capture 顺手抄一份 JSON 文本（Token 看板用）；传空 StringBuilder 即可
         * @param captureLimit 抄写上限（字符）；[Int.MAX_VALUE] = 不限制
         */
        fun write(v: Any?, w: Writer, capture: StringBuilder = StringBuilder(), captureLimit: Int = 0, foldBase64: Boolean = false) {
            fun emit(s: String) {
                w.write(s)
                if (capture.length < captureLimit) {
                    val room = captureLimit - capture.length
                    // append(CharSequence,start,end) 不建子串：旧实现 substring(0, room) 对
                    // 1MB 级字符串每次都会复制一份（堆已紧张时是额外峰值）。
                    capture.append(s, 0, if (s.length <= room) s.length else room)
                }
            }
            // 字符串值分块转义写出：旧实现 JSONObject.quote(longString) 会先造一份转义后的
            // 整串（08:53 OOM 的 2.2MB 分配就是它），而请求体里 system prompt / 消息正文 /
            // 工具参数常有百 KB~MB 级字符串。这里直接边转义边写 Writer，峰值只有固定 8KB
            // 缓冲；转义规则与 org.json JSONObject.quote 完全一致。
            fun writeJsonString(s: String, w: Writer, capture: StringBuilder, captureLimit: Int, foldBase64: Boolean) {
                // 折叠（2026-12 治本）：请求体里 data URL 图片的 base64 载荷（一张 1.5MB 图 → 1.47MB
                // base64；21 张图 → 29MB）若整份序列化进内存再 clipForDisk 折叠，要「29MB
                // StringBuilder + 29MB toString + 折叠输出」三份同时在堆（堆满时必 OOM）。
                // 这里在**写值时**就地折叠：只写 `data:<mime>;base64,«base64:<n> 字符已折叠»`，
                // 不构造整份 29MB 字符串。落盘格式与 foldBase64Payloads 的产物一致。
                if (foldBase64) {
                    val folded = foldDataUrl(s)
                    if (folded != null) {
                        emit(quotePlain(folded))
                        return
                    }
                }
                val sb = StringBuilder(256)
                sb.append('"')
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    val code = c.code
                    when (code) {
                        0x22 -> sb.append('\\').append('"')
                        0x5C -> sb.append('\\').append('\\')
                        0x0A -> sb.append('\\').append('n')
                        0x0D -> sb.append('\\').append('r')
                        0x09 -> sb.append('\\').append('t')
                        0x08 -> sb.append('\\').append('b')
                        0x0C -> sb.append('\\').append('f')
                        in 0..0x1F -> sb.append("\\u00").append("0123456789abcdef"[(code shr 4) and 0xF]).append("0123456789abcdef"[code and 0xF])
                        else -> sb.append(c)
                    }
                    i++
                    if (sb.length >= 8192 || i == s.length) {
                        emit(sb.toString())
                        sb.setLength(0)
                    }
                }
                sb.append('"')
                emit(sb.toString())
            }
            when (v) {
                null -> emit("null")
                JSONObject.NULL -> emit("null")
                is JSONObject -> {
                    emit("{")
                    val keys = v.keys()
                    var first = true
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!first) emit(",")
                        first = false
                        emit(JSONObject.quote(k))
                        emit(":")
                        write(v.opt(k), w, capture, captureLimit, foldBase64)
                    }
                    emit("}")
                }
                is JSONArray -> {
                    emit("[")
                    for (i in 0 until v.length()) {
                        if (i > 0) emit(",")
                        write(v.opt(i), w, capture, captureLimit, foldBase64)
                    }
                    emit("]")
                }
                is String -> writeJsonString(v, w, capture, captureLimit, foldBase64)
                is Boolean -> emit(if (v) "true" else "false")
                is Number -> emit(v.toString())
                else -> emit(JSONObject.quote(v.toString()))
            }
        }

        /**
         * 若 [s] 是一个 data URL 字符串（`data:<mime>;base64,<payload>` 且 payload 全是合法 base64），
         * 返回折叠后的文本 `data:<mime>;base64,«base64:<n> 字符已折叠»`；否则 null。
         *
         * 只处理「整个字符串值就是 data URL」的形态（imageUrls 字段的取值就是这样）。
         * 正文里夹带的 base64（用户贴的代码、工具输出）不折 —— 那是 foldBase64Payloads 的活。
         * 折叠标记与 app 侧 foldBase64Payloads 的产物逐字一致（`«base64:<n> 字符已折叠»`）。
         */
        private fun foldDataUrl(s: String): String? {
            if (!s.startsWith("data:")) return null
            val mark = s.indexOf(";base64,")
            if (mark < 0) return null
            for (i in 5 until mark) {
                val c = s[i]
                if (c == '"' || c == '\\' || c == ' ' || c == '\n' || c == '\r' || c == ';') return null
            }
            val start = mark + ";base64,".length
            if (start >= s.length) return null
            for (i in start until s.length) {
                val c = s[i]
                if (!(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=')) return null
            }
            val n = s.length - start
            if (n < 256) return null
            // 名字：同图同名（查表命中就给名字，否则退回只报字符数）。
            // 用户要求：「大小一样你不就分不清了」—— 只报字符数时，两张同尺寸截图标记完全相同。
            val name = dataUrlName(s)
            val tag = if (name != null) "«base64:" + name + " " + n + " 字符已折叠»" else "«base64:" + n + " 字符已折叠»"
            return s.substring(0, start) + tag
        }

        /**
         * data URL → 文件名的登记表（**别名表**，不是原文副本）。
         *
         * 为什么需要：折叠标记要带文件名（同尺寸的截图光看字符数分不清是哪张），
         * 而折叠发生在 JSON 序列化时 —— 那里只有 data URL 字符串，拿不到文件名。
         * 所以编码图片时（ChatBridge.readImageDataUrl）顺手登记「指纹 → 文件名」。
         *
         * 指纹 = data URL 的「长度 + 前 64 个字符」，不是整串：
         *   - 不复制 base64（值只一个 String 名字）；
         *   - 同尺寸不同图的前 64 字符（base64 开头含 JPEG 头）也能区分 —— 真机实测同尺寸
         *     的截图 base64 第 30 个字符起就不同。
         * 上限 256 条，超了按访问顺序淘汰最老（防无限涨）。
         */
        private val dataUrlNames = object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 256
        }

        /** 登记「data URL → 文件名」（由编码图片的一方调用）。 */
        fun registerDataUrlName(url: String, name: String) {
            if (url.isEmpty() || name.isEmpty()) return
            // 文件名进折叠标记：洗掉会和标记本身混淆的字符（« » 换行），限长 80。
            val clean = name.replace("«", "").replace("»", "").replace("\n", " ").replace("\r", " ").take(80)
            if (clean.isEmpty()) return
            synchronized(dataUrlNames) { dataUrlNames[dataUrlKey(url)] = clean }
        }

        private fun dataUrlKey(url: String): String {
            val head = if (url.length <= 64) url else url.substring(0, 64)
            return url.length.toString() + "|" + head
        }

        private fun dataUrlName(url: String): String? =
            synchronized(dataUrlNames) { dataUrlNames[dataUrlKey(url)] }

        /** JSON 字符串值的引号包裹与转义（与 writeJsonString 的规则一致）。 */
        private fun quotePlain(s: String): String {
            val sb = StringBuilder(s.length + 2)
            sb.append('"')
            for (c in s) {
                when (c.code) {
                    0x22 -> sb.append('\\').append('"')
                    0x5C -> sb.append('\\').append('\\')
                    0x0A -> sb.append('\\').append('n')
                    0x0D -> sb.append('\\').append('r')
                    0x09 -> sb.append('\\').append('t')
                    0x08 -> sb.append('\\').append('b')
                    0x0C -> sb.append('\\').append('f')
                    in 0..0x1F -> sb.append("\\u00").append("0123456789abcdef"[(c.code shr 4) and 0xF]).append("0123456789abcdef"[c.code and 0xF])
                    else -> sb.append(c)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }