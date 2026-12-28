package com.mcp.embed
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Assume.assumeTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 用**真实词表**（如果能拿到）验证分词器，而不是只靠人造迷你词表。
     *
     * 为什么需要这一步：人造词表只能证明「规则写对了」，证明不了「对真实 bge 词表也说人话」。
     * 中文按字切、`[CLS]/[SEP]` 的 id、英文整词命中 —— 这些一旦错，向量算得出来但全是乱的。
     *
     * 词表路径通过环境变量 `REAL_TOKENIZER` 传入；
     * 拿不到文件就 skip（assumeTrue），不让 CI 因缺文件变红。
     */
    class RealVocabSmokeTest {
    
        private fun tokenizerOrNull(): BertTokenizer? {
            // 环境变量优先：Gradle 的 `-D` 默认不会转发到 test JVM（要额外配 systemProperty），
        // 用环境变量最省事：`REAL_TOKENIZER=/path/tokenizer.json ./gradlew :embed:testDebugUnitTest`。
        val p = System.getenv("REAL_TOKENIZER") ?: System.getProperty("real.tokenizer") ?: return null
            val f = File(p)
            if (!f.exists()) return null
            return BertTokenizer.fromTokenizerJson(f.readText())
        }
    
        @Test
        fun realVocab_produces_expected_special_ids() {
            val tk = tokenizerOrNull()
            assumeTrue("没有真实词表，跳过", tk != null)
            val e = tk!!.encode("你好，世界 hello")
            assertEquals("首 token 必须是 [CLS]=101", 101L, e.ids.first())
            assertEquals("末 token 必须是 [SEP]=102", 102L, e.ids.last())
            assertTrue("[UNK] 不应出现在一句普通文本里", e.ids.none { it == 100L })
        }
    
        @Test
        fun realVocab_chinese_is_char_level() {
            val tk = tokenizerOrNull()
            assumeTrue("没有真实词表，跳过", tk != null)
            val e = tk!!.encode("记忆库")
            // 「记」「忆」「库」三字 + [CLS] + [SEP] = 5
            assertEquals("中文必须按字切", 5, e.length)
        }
    
        @Test
        fun realVocab_english_word_is_single_piece_or_known_split() {
            val tk = tokenizerOrNull()
            assumeTrue("没有真实词表，跳过", tk != null)
            val e = tk!!.encode("hello")
            assertEquals("hello 在词表里应是一个 token", 3, e.length)
        }
    }
    