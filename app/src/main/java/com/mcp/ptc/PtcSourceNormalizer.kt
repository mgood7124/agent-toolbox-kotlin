package com.mcp.ptc

/**
 * PTC 用户代码源码归一化：把 `const` 声明改写为 `let`（等长替换，列号不变）。
 *
 * **为什么必须做**（真机实测的静默数据错误）：
 * Rhino 1.7.x 只实现了部分 ES6 块级作用域——函数体内声明的 `const` 被提升成**函数级**绑定，
 * 且再次进入该函数作用域时**不刷新值**。于是循环体里的 `const` 只会拿到第一次迭代的值：
 *
 * ```js
 * for (var i = 0; i < 3; i++) { const x = "v" + i; out.push(x); }  // → v0, v0, v0
 * ```
 *
 * 宿主拿到的是三份相同数据却毫无报错——比抛异常危险得多（真实后果：批量委派时三次都发成了同一个任务）。
 * `for (const x of arr)` 更糟：Rhino 直接语法报错，用户只能改写代码绕开。
 *
 * **为什么改成 `let` 是安全的**（实测 Rhino 的 const 本来就不提供什么保障）：
 * - `const a = 1; a = 2;` 在 Rhino 里**不抛 TypeError**，赋值被静默忽略；
 * - 嵌套函数里的 const 每次调用都是新绑定（作用域是那个函数自己的），本来就是对的；
 * - 块内（非循环）const 单次执行，取值正确。
 * 也就是说，唯一被 `let` 放开的「不可变」在 Rhino 上从来就没生效过，改写不损失任何实际语义，
 * 却换来正确的逐迭代取值 + `for...of` 可用。
 *
 * 改写是**等长**的（`const` 5 字符 → `let  ` 5 字符），行号与列号完全不变，
 * 语法错误提示仍然指向用户源码的正确位置。
 *
 * 只处理**声明位置**：标识符 `const` 且其后紧跟标识符起始 / `{` / `[`，并且前面不是 `.`
 * （排除 `obj.const`）。字符串、模板串、行/块注释、正则字面量里的 const 一律不动。
 *
 * 作用范围只限 [JsEngine] 包裹的用户代码（它总是被包进 `(function(){ ... })()`），
 * 因此**不需要**区分嵌套深度：用户代码里任何 `const` 声明都处在函数作用域内。
 */
internal object PtcSourceNormalizer {

    /** 需要把 `const` 改写成 `let` 的场景，返回等长的新源码。 */
    fun normalize(src: String): String {
        val out = StringBuilder(src)
        var i = 0
        var prevSignificant = ' '
        var prevWord = ""
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> i = skipLineComment(src, i)
                c == '/' && i + 1 < n && src[i + 1] == '*' -> i = skipBlockComment(src, i)
                c == '\'' || c == '"' -> i = skipQuoted(src, i, c)
                c == '`' -> i = skipTemplate(src, i)
                c == '/' && regexAllowed(prevSignificant, prevWord) -> i = skipRegex(src, i)
                isIdentStart(c) -> {
                    val start = i
                    while (i < n && isIdentPart(src[i])) i++
                    val word = src.substring(start, i)
                    if (word == "const" && prevSignificant != '.' && isDeclaration(src, i)) {
                        // 等长替换：let + 两个空格，保持后续所有偏移不变
                        out.replace(start, start + 5, "let  ")
                    }
                    prevSignificant = src[i - 1]
                    prevWord = word
                }
                else -> {
                    if (!c.isWhitespace()) prevSignificant = c
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun isIdentStart(c: Char) = c.isLetter() || c == '_' || c == '$'

    private fun isIdentPart(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'

    /** 下一个非空白字符是标识符起始或 `{` / `[`，才算声明（排除 `{ const: 1 }` 这类同名键）。 */
    private fun isDeclaration(src: String, from: Int): Boolean {
        var k = from
        while (k < src.length && src[k].isWhitespace()) k++
        if (k >= src.length) return false
        val c = src[k]
        return isIdentStart(c) || c == '{' || c == '['
    }

    private fun skipLineComment(src: String, i: Int): Int {
        var k = i + 2
        while (k < src.length && src[k] != '\n') k++
        return k
    }

    private fun skipBlockComment(src: String, i: Int): Int {
        val end = src.indexOf("*/", i + 2)
        return if (end < 0) src.length else end + 2
    }

    /** 跳过普通引号字符串（含反斜杠转义）。 */
    private fun skipQuoted(src: String, i: Int, quote: Char): Int {
        var k = i + 1
        while (k < src.length) {
            val c = src[k]
            if (c == '\\') { k += 2; continue }
            if (c == quote) return k + 1
            k++
        }
        return k
    }

    /**
     * 跳过模板串。文本部分整体跳过，只有 `${...}` 里可能藏着真代码，
     * 那段用正常规则继续扫（支持嵌套模板与字符串）。
     */
    private fun skipTemplate(src: String, i: Int): Int {
        var k = i + 1
        while (k < src.length) {
            val c = src[k]
            if (c == '\\') { k += 2; continue }
            if (c == '`') return k + 1
            if (c == '$' && k + 1 < src.length && src[k + 1] == '{') {
                k = skipInterpolation(src, k + 1)
                continue
            }
            k++
        }
        return k
    }

    /** 从 `${` 的 `{` 处开始扫到配对的 `}`，返回其后一位下标。 */
    private fun skipInterpolation(src: String, from: Int): Int {
        var k = from
        var depth = 0
        while (k < src.length) {
            val c = src[k]
            when {
                c == '/' && k + 1 < src.length && src[k + 1] == '/' -> k = skipLineComment(src, k)
                c == '/' && k + 1 < src.length && src[k + 1] == '*' -> k = skipBlockComment(src, k)
                c == '\'' || c == '"' -> k = skipQuoted(src, k, c)
                c == '`' -> k = skipTemplate(src, k)
                c == '{' -> { depth++; k++ }
                c == '}' -> { depth--; k++; if (depth == 0) return k }
                else -> k++
            }
        }
        return k
    }

    /** 跳过正则字面量（含字符类 `[...]`）。 */
    private fun skipRegex(src: String, i: Int): Int {
        var k = i + 1
        var inClass = false
        while (k < src.length) {
            val c = src[k]
            when {
                c == '\\' -> k += 2
                c == '[' -> { inClass = true; k++ }
                c == ']' -> { inClass = false; k++ }
                c == '/' && !inClass -> return k + 1
                c == '\n' -> return k
                else -> k++
            }
        }
        return k
    }

    /**
     * 判断此处的 `/` 是正则起始还是除号。
     * 判据：前一个有效字符是运算符/左括号一类，或前一个词是 `return` 这类可接操作数的关键字。
     * 这与主流 JS 词法器的启发式一致；本仓的用法里除号前面不会是这些形态。
     */
    private fun regexAllowed(prevSignificant: Char, prevWord: String): Boolean {
        if (prevWord in REGEX_PRECEDING_KEYWORDS) return true
        return prevSignificant in "(,=:[!&|?{};+-*%<>~^" || prevSignificant == ' '
    }

    private val REGEX_PRECEDING_KEYWORDS = setOf(
        "return", "typeof", "instanceof", "in", "of", "new", "delete", "void",
        "case", "do", "else", "yield", "await",
    )
}
