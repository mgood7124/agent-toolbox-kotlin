package com.mcp.embed
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertNotEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    /**
     * 分词器的契约。
     *
     * 端侧嵌入最容易出的不是「推理慢」，而是**分词悄悄错了** —— 向量照样算得出来，
     * 只是全都不对，而且没有任何报错。所以这里把三条硬约束钉死：
     * 特殊 token 位置、CJK 按字切、WordPiece 的 ## 续接与未知词退化。
     */
    class BertTokenizerTest {
    
    /**
     * 迷你词表。
     *
     * ⚠️ 特殊 token 的 id 必须与**真实 BERT 词表一致**（[PAD]=0 [UNK]=100 [CLS]=101 [SEP]=102），
     * 因为 BertTokenizer 的默认值就是这套。测试若不照抄，断言的其实是测试自己的假设，
     * 而不是线上模型会用到的 id（第一版写成 0/1/2/3，于是三个用例假红）。
     *
     * 中文按**单字**进词表（BERT 系中文就是按字切），所以词表里是「构」「建」而不是「构建」。
     */
    private fun tokenizer(lower: Boolean = true): BertTokenizer {
        val vocab = HashMap<String, Int>()
        vocab["[PAD]"] = 0
        vocab["[UNK]"] = 100
        vocab["[CLS]"] = 101
        vocab["[SEP]"] = 102
        listOf("hello", "world", "##s", "gradle", "构", "建", "命", "令").forEachIndexed { i, t ->
            vocab[t] = 10 + i
        }
        return BertTokenizer(vocab, lowerCase = lower)
    }
    
        @Test
        fun adds_cls_and_sep() {
            val e = tokenizer().encode("hello")
            assertEquals("首尾必须是 [CLS] / [SEP]", 3, e.length)
            assertEquals(101L, e.ids.first())
            assertEquals(102L, e.ids.last())
            assertTrue(e.mask.all { it == 1L })
        }
    
        @Test
        fun cjk_is_split_per_character() {
            val e = tokenizer().encode("构建命令")
            // [CLS] 构 建 命 令 [SEP]，逐字切（BERT 系对中文就是按字）
            assertTrue("中文必须按字切，不能整串当一个 token", e.length >= 6)
        }
    
        @Test
        fun wordpiece_uses_double_hash_continuation() {
            val e = tokenizer().encode("hellos")
            // hello + ##s 两段，加首尾特殊 token = 4
            assertEquals(4, e.length)
        }
    
        @Test
        fun unknown_word_falls_back_to_unk() {
            val e = tokenizer().encode("zzzznotinvocab")
            assertEquals("整词切不出来必须退化成 [UNK]，不能静默丢词", 3, e.length)
            assertEquals(100L, e.ids[1])
        }
    
        @Test
        fun lower_case_flag_is_respected() {
            val lower = tokenizer(lower = true).encode("HELLO").ids.toList()
            val noLower = tokenizer(lower = false).encode("HELLO").ids.toList()
            assertNotEquals("大小写开关必须真的生效", lower, noLower)
        }
    
        @Test
        fun truncates_to_max_length() {
            val long = (1..40).joinToString(" ") { "hello" }
            val e = tokenizer().encode(long, maxLen = 16)
            assertTrue("必须截到上限内，否则 ONNX 会吃满内存", e.length <= 16)
            assertEquals("截断后仍要有 [SEP]", 102L, e.ids.last())
        }
    }
    