package com.mcp.embed
    
    import org.json.JSONObject
    
    /**
     * BERT 家族的**纯 Kotlin** 分词器（读 HuggingFace 的 `tokenizer.json`）。
     *
     * 为什么自己实现而不是引第三方 tokenizer 库：
     *  - 官方 Android 端没有稳定的 `tokenizers` Kotlin 绑定（Rust 版要另编 native）；
     *  - 我们要用的模型都是 WordPiece + 小写 + 去重音符这一套，规则稳定且代码量很小；
     *  - 依赖越少，端侧包体与冷启动越可控。
     *
     * 只实现 bge / MiniLM / all-MiniLM 这几个常用小模型需要的子集：
     *  1. 归一化：lowercase（`do_lower_case`），NFD 去重音符（中英混排里少见，但英文里常见）；
     *  2. 预切分：在标点与 CJK 字符边界插入空格（与 HF 的 BertPreTokenizer 一致）；
     *  3. WordPiece 贪心最长匹配 + `##` 续接。
     *
     * **不做**的事情：ByteLevel / SentencePiece / Unigram（那是 Qwen、Llama 系），
     * 遇到这些模型会在加载时按 vocab 结构直接报错，而不是给出错误向量 —— 静默错的向量比报错危险得多。
     */
    class BertTokenizer(
        private val vocab: Map<String, Int>,
        /**
     * 是否小写化。**默认 false**：bge-small-zh 的 tokenizer.json 里写明 `lowercase: false`，
     * 小写化会把词表里的大写条目（如 "OK"）永远匹配不到，静默退化成一堆 [UNK]。
     */
    private val lowerCase: Boolean = false,
        private val maxLength: Int = 512,
        /** 特殊 token 的 id；缺省时按 BERT 习惯 [CLS]=101 [SEP]=102 [UNK]=100 [PAD]=0。 */
        private val clsId: Int = 101,
        private val sepId: Int = 102,
        private val unkId: Int = 100,
        private val padId: Int = 0,
    ) {
    
        /** 编码结果：ids + attention mask（ONNX 输入要用 mask 区分 padding）。 */
        data class Encoded(val ids: LongArray, val mask: LongArray) {
            val length: Int get() = ids.size
        }
    
        /**
         * 编码单条文本。
         *
         * @param maxLen 截断长度；超过就截（BGE 建议 512，长文本靠分块——本项目记忆条目本身有长度上限）
         */
        fun encode(text: String, maxLen: Int = maxLength): Encoded {
            val pieces = ArrayList<Int>(maxLen)
            for (tok in pretokenize(normalize(text))) {
                for (id in wordPiece(tok)) {
                    pieces.add(id)
                    // 预留 [CLS] 与 [SEP] 两个位置。
                    if (pieces.size >= maxLen - 2) break
                }
                if (pieces.size >= maxLen - 2) break
            }
            val n = pieces.size + 2
            val ids = LongArray(n)
            val mask = LongArray(n)
            ids[0] = clsId.toLong()
            mask[0] = 1
            for (i in pieces.indices) {
                ids[i + 1] = pieces[i].toLong()
                mask[i + 1] = 1
            }
            ids[n - 1] = sepId.toLong()
            mask[n - 1] = 1
            return Encoded(ids, mask)
        }
    
        /** 小写 + 去重音符。与 HF BertNormalizer 的 `lowercase` / `strip_accents` 同序。 */
        private fun normalize(text: String): String {
            if (!lowerCase) return text
            val decomposed = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            val sb = StringBuilder(decomposed.length)
            for (c in decomposed) {
                // 去掉组合附加符号（U+0300..U+036F），保留其余字符。
                if (c.code in 0x0300..0x036F) continue
                sb.append(c.lowercaseChar())
            }
            return sb.toString()
        }
    
        /** 在中文/标点/空白处切分：与 HF 的 BertPreTokenizer 等价（中文按**字**切）。 */
        private fun pretokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            fun flush() {
                if (sb.isNotEmpty()) {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
            }
            for (c in text) {
                when {
                    c.isWhitespace() -> flush()
                    isPunctuation(c) -> {
                        flush()
                        out.add(c.toString())
                    }
                    isCjk(c) -> {
                        flush()
                        out.add(c.toString())
                    }
                    else -> sb.append(c)
                }
            }
            flush()
            return out
        }
    
        /** WordPiece 贪心最长匹配：先整词，不行就逐步缩短并给后半段加 `##`。 */
        private fun wordPiece(token: String): List<Int> {
            if (token.isEmpty()) return emptyList()
            val out = ArrayList<Int>()
            var start = 0
            while (start < token.length) {
                var end = token.length
                var matched = -1
                while (end > start) {
                    val sub = if (start == 0) token.substring(start, end) else "##" + token.substring(start, end)
                    val id = vocab[sub]
                    if (id != null) {
                        matched = id
                        break
                    }
                    end--
                }
                if (matched < 0) {
                    // 整词都切不出来 → 未知词。一个词里出现未知就整词退 UNK（与 HF 一致）。
                    return listOf(unkId)
                }
                out.add(matched)
                start = end
            }
            return out
        }
    
        private fun isCjk(c: Char): Boolean {
            val b = c.code
            return (b in 0x4E00..0x9FFF) || (b in 0x3400..0x4DBF) || (b in 0x3000..0x303F) ||
                (b in 0x3040..0x30FF) || (b in 0xAC00..0xD7AF)
        }
    
        private fun isPunctuation(c: Char): Boolean {
            val b = c.code
            // 与 HF 的 is_punctuation 大致对齐：ASCII 标点 + 常见 CJK 标点区间。
            if (b in 33..47 || b in 58..64 || b in 91..96 || b in 123..126) return true
            return b in 0x3001..0x3003 || b in 0x3008..0x3011 || b in 0xFF01..0xFF0F || b in 0xFF1A..0xFF1F
        }
    
        companion object {
            /**
             * 从 HuggingFace 的 `tokenizer.json` 解析 WordPiece 词表。
             *
             * 只认 `model.type == "WordPiece"`；遇到 BPE / Unigram（Qwen / Llama 系）直接抛错，
             * 让用户看到「这个模型本 App 不支持」，而不是拿到一堆乱码向量。
             */
            fun fromTokenizerJson(json: String): BertTokenizer {
                val root = JSONObject(json)
                val model = root.optJSONObject("model")
                    ?: throw IllegalArgumentException("tokenizer.json 缺少 model 字段")
                val type = model.optString("type", "")
                require(type == "WordPiece") {
                    "不支持的 tokenizer 类型：$type（本 App 只支持 WordPiece，即 BERT / bge / MiniLM 系）"
                }
                val vocabObj = model.optJSONObject("vocab")
                    ?: throw IllegalArgumentException("tokenizer.json 缺少 model.vocab")
                val vocab = HashMap<String, Int>(vocabObj.length() * 2)
                for (key in vocabObj.keys()) {
                    vocab[key] = vocabObj.optInt(key, -1)
                }
                // 从 normalizer 读真实设置；缺失时**默认 false**（与 bge / 中文 BERT 系一致）。
            // 之前默认 true 是个 bug：真实词表按大小写分条，小写化会让大写词永远匹配不上。
            val lower = root.optJSONObject("normalizer")?.optBoolean("lowercase", false) ?: false
                return BertTokenizer(vocab = vocab, lowerCase = lower)
            }
        }
    }
    