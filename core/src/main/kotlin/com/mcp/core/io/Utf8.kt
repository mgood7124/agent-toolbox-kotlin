package com.mcp.core.io

/**
 * 字符串的 UTF-8 字节长度，**不分配字节数组**。
 *
 * 写文件/保存快照前判断「是否超过大小上限」时，旧代码会先 `toByteArray(Charsets.UTF_8)`
 * 复制一份等长字节数组（几十 MB 的文本直接多一份峰值）。这里按 code point 直接累加。
 */
object Utf8 {
    fun byteLength(text: String): Int {
        var bytes = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val cp = text.codePointAt(i)
            bytes += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return bytes
    }
}
