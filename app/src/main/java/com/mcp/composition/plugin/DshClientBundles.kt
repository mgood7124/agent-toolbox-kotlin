package com.mcp.composition.plugin

import com.mcp.LogStore
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * 找 dsh 插件的前端 bundle（浏览器那一半）。
 *
 * dsh 的约定是 package.json 里 `exports["./client"]` 指向浏览器入口；
 * 但实际发布出去以后**经常对不上**：dsh-purge 声明了 `./client` → `./client.js`，
 * 而包里根本没有 client.js —— 真正的浏览器 bundle 是 `lib/redteam/client.js`。
 *
 * 所以这里按「声明 → 常见位置 → 全量扫 lib/」三级回退，找到第一个像样的就当入口。
 * 找不到就返回 null，**不猜也不假装**：页面上会明说「这个插件没有前端」。
 */
object DshClientBundles {

    private const val TAG = "DSH-UI"

    /** 前端 bundle 的最小体积：太小的多半是占位或空壳。 */
    private const val MIN_SIZE = 256L

    /** 一个插件的浏览器 bundle。 */
    data class Bundle(val pluginId: String, val file: File, val code: String)

    // 同名用户目录优先于内置目录，且内置 1.7.25 的旧解包副本不会随 APK 同版本更新。
    // 只在读取到原封不动的旧前端时选用 APK 修正版，用户文件与其他版本原样保留。
    private const val OLD_CLIENT_SHA256 = "a4b682e37a2ad1f359a7db67b3dfad08fab350ea2f571449f88b0addb1dadde5"

    fun readClientCode(pluginId: String, file: File, asset: (String) -> String): String {
        if (pluginId != "dsh-purge-community" || file.length() != 279948L) return file.readText()
        val bytes = file.readBytes()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        if (java.math.BigInteger(1, digest).toString(16) == OLD_CLIENT_SHA256) {
            try {
                return asset("plugins/dsh-purge/lib/redteam/client.js")
            } catch (e: java.io.IOException) {
                LogStore.w(TAG, "读取内置前端失败，保留原副本：" + e.javaClass.simpleName)
            }
        }
        return bytes.toString(Charsets.UTF_8)
    }

    /**
     * 找某个插件的前端 bundle。
     *
     * @param root 插件目录（含 package.json）
     * @return 找到就返回；没有前端就返回 null（不是错误）
     */
    fun find(root: File): File? {
        // ① 声明的入口。
        val declared = runCatching {
            val pkg = File(root, "package.json")
            if (!pkg.isFile) return@runCatching null
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(pkg.readText())
                .let { it as? kotlinx.serialization.json.JsonObject } ?: return@runCatching null
            val exports = obj["exports"] as? kotlinx.serialization.json.JsonObject ?: return@runCatching null
            val client = exports["./client"] ?: return@runCatching null
            val path = when (client) {
                is kotlinx.serialization.json.JsonPrimitive -> client.contentOrNull
                is kotlinx.serialization.json.JsonObject ->
                    (client["default"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                else -> null
            }
            path?.let { File(root, it.removePrefix("./")) }
        }.getOrNull()
        if (declared != null && declared.isFile && declared.length() > MIN_SIZE) return declared

        // ② 常见位置。
        for (rel in listOf("client.js", "lib/client.js", "dist/client.js", "lib/redteam/client.js")) {
            val f = File(root, rel)
            if (f.isFile && f.length() > MIN_SIZE) return f
        }

        // ③ 扫 lib/ 找带 __ModuleLoader__ 的 js（真凭据：它才是浏览器模块）。
        val lib = File(root, "lib")
        if (lib.isDirectory) {
            val hit = lib.walkTopDown()
                .filter { it.isFile && it.extension == "js" && it.length() > MIN_SIZE }
                .firstOrNull { f ->
                    runCatching { f.useLines { lines -> lines.take(40).any { it.contains("__ModuleLoader__") } } }
                        .getOrDefault(false)
                }
            if (hit != null) return hit
        }
        LogStore.d(TAG, "插件没有前端 bundle: " + root.name)
        return null
    }

    /** 读成可注入页面的 bundle；读失败返回 null。 */
    fun load(pluginId: String, root: File): Bundle? {
        val f = find(root) ?: return null
        val code = runCatching { f.readText() }.getOrNull() ?: return null
        return Bundle(pluginId, f, code)
    }
}
