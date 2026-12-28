package com.mcp

import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.errorResult
import com.mcp.toolbox.tool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * 浏览器本地目录的文件工具族（File System Access API 通道）。
 *
 * ## 与 read_file / write_file 的分工
 *
 * 现有 [readFileTool] 等走 `Seams.Fs`，操作的是**手机本地**（应用私有 / SAF / 公共存储）。
 * 这三个工具走 [FsBridgeGate]，操作的是**电脑上**用户挂载的那个目录。
 *
 * 为什么不合并成一个工具加个 `target=local|browser` 参数：两者的失败模式、路径语义、
 * 权限模型全都不同（本地是 Android 权限，浏览器是用户手势 + 句柄），合在一起会让模型
 * 频繁选错，而选错的后果是它以为在改电脑上的文件、实际改的是手机上的同名路径。
 *
 * ## 路径语义
 *
 * 传**相对路径**（`src/main.rs` / `a/b/c.txt`）。根就是用户挂载的那个目录，
 * 由浏览器侧保证不越界（FileSystemDirectoryHandle.resolve 无法穿透）。
 *
 * ⚠️ **绝对路径会被拒绝**：`D:/x.ps1`、`/home/a/b` 这类带盘符/根路径的写法，
 * File System Access 的 `getDirectoryHandle` 会直接抛 `Name is not allowed`
 * （名字里不允许出现 `:` / `\` 等字符）。2026-12 真机踩过：模型写 `D:/扫码枪诊断.ps1`
 * 失败，改成 `扫码枪诊断.ps1` 才成功。所以这里**在发请求之前**就把绝对路径归一化成
 * 相对路径（剥掉盘符与根），并回一条 note 提示模型「已按相对路径处理」——
 * 比让它自己看一句英文报错再猜快得多。
 */

private fun argsPath(args: JsonObject): String? =
    (args["path"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

/** 浏览器上的绝对路径前缀，仅用于展示与提示，不参与寻址。 */
private fun mountPrefix(): String =
    FsBridgeGate.mountName()?.let { "「" + it + "」" } ?: "未挂载"

/**
 * 把「绝对路径」归一化成挂载根下的相对路径。
 *
 * 判据（按顺序）：
 *  1. `D:/a/b.ps1`、`D:\a\b.ps1` → 剥掉盘符 `D:`；
 *  2. `/a/b`、`\a\b` → 剥掉前导斜杠；
 *  3. 剩余部分里的 `\` 统一成 `/`；
 *  4. 去掉空段与 `.` 段；`..` 段**保留**（由浏览器侧拒绝，不在这里悄悄改语义）。
 *
 * 幂等：已经是相对路径的输入原样返回（只统一分隔符）。
 *
 * @return 归一化后的相对路径；空串表示「没有可用的路径」。
 */
internal fun normalizeWebFsPath(raw: String): String {
    var s = raw.trim()
    if (s.isEmpty()) return ""
    // 盘符：D: / D:/ / D:\
    val drive = Regex("^[A-Za-z]:[\\/]?")
    s = s.replace(drive, "")
    s = s.replace('\\', '/')
    s = s.trimStart('/')
    val parts = s.split('/').filter { it.isNotEmpty() && it != "." }
    return parts.joinToString("/")
}

/** 归一化 + 若确实改了路径就返回一条给模型看的提示（null = 没改）。 */
private fun normalizeWithNote(raw: String): Pair<String, String?> {
    val norm = normalizeWebFsPath(raw)
    if (norm.isEmpty()) return norm to null
    if (norm == raw) return norm to null
    return norm to "⚠️ 路径已归一化为相对挂载根的「$norm」（File System Access 只接受相对路径，带盘符/根路径会被拒绝）"
}

/** web_read_file：读挂载目录里的文本文件。 */
fun webReadFileTool(): ToolDef = tool("web_read_file") {
    description = "读取【电脑上挂载目录】里的文本文件（不是手机本地文件）。需要用户先在网页端点「挂载本地目录」。" +
        "返回内容**第一行是元信息头**（`# 路径（挂载名，N 字节）`），不是文件内容 —— 要拿纯文本请传 return_format=raw。"
    string("path") {
        description = "相对挂载根的路径，如 src/main.rs、README.md（绝对路径会被自动归一化）"
        required = true
    }
    string("return_format") {
        description = "返回格式：annotated（默认）带元信息头；raw 只返回文件原文（无头，可直接写回/比较）"
        required = false
        enumValues = listOf("annotated", "raw")
    }
    handler { args ->
        val rawPath = argsPath(args) ?: return@handler errorResult("缺少必填参数 path")
        val (path, note) = normalizeWithNote(rawPath)
        if (path.isEmpty()) return@handler errorResult("路径为空（归一化后没有可用路径）")
        val raw = (args["return_format"] as? JsonPrimitive)?.contentOrNull == "raw"
        val resp = FsBridgeGate.request("read", JSONObject().put("path", path))
        resp.optString("error").takeIf { it.isNotEmpty() }?.let { return@handler errorResult(it) }
        val b64 = resp.optString("content_base64", "")
        if (b64.isEmpty() && !resp.optBoolean("empty", false)) {
            return@handler errorResult("浏览器返回了空内容，且未标记为空文件")
        }
        val text = if (b64.isEmpty()) "" else runCatching {
            String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
        }.getOrElse { e ->
            return@handler errorResult("解码文件内容失败（可能不是 UTF-8 文本）：" + (e.message ?: ""))
        }
        val size = resp.optLong("size", text.toByteArray(Charsets.UTF_8).size.toLong())
        val hasBom = text.startsWith("\uFEFF")
        val truncated = resp.optBoolean("truncated", false)
        // raw：纯原文（无头）。写回/比较/朗读这类场景要的就是它。
        if (raw) {
            val sb = StringBuilder()
            if (note != null) sb.append(note).append("\n")
            if (truncated) sb.append("⚠️ 文件过大，只返回前 ").append(text.length).append(" 字符\n")
            sb.append(text)
            return@handler sb.toString()
        }
        val sb = StringBuilder()
        if (note != null) sb.append(note).append("\n")
        sb.append("# ").append(path).append("（").append(mountPrefix()).append("，")
        sb.append(size).append(" 字节")
        if (hasBom) sb.append("，UTF-8 BOM")
        sb.append("）\n")
        if (truncated) {
            sb.append("⚠️ 文件过大，只返回前 ").append(text.length).append(" 字符\n")
        }
        sb.append("\n").append(text)
        sb.toString()
    }
}

/**
 * web_write_file：写挂载目录里的文件。两种模式：
 *
 *  - **整文件覆盖**（默认）：传 `content` —— 整个文件被它替换（新建文件也走这条）。
 *  - **局部编辑**（`edit` 模式）：传 `old_string` + `new_string`（+ 可选 `occurrence`）——
 *    与手机本地的 `edit_file` 同语义（[applySingleEdit]）：old_string 必须与文件当前内容
 *    逐字一致，出现多次时要么唯一、要么显式指定 occurrence。**只改这一处**，其余字节不动。
 *    省掉「读全文 → 改 → 写全文」的往返（大文件时尤其省 token）。
 *
 * 编码：默认 UTF-8（无 BOM）；Windows PowerShell 5.1 读 UTF-8 中文会乱码，
 * 写 .ps1/.bat 请传 `encoding=utf8bom`。
 */
fun webWriteFileTool(): ToolDef = tool("web_write_file") {
    description = "写入【电脑上挂载目录】里的文件（不是手机本地文件）。父目录不存在会自动创建。需要用户先在网页端挂载目录。" +
        "**两种模式**：传 content = 整文件覆盖；传 old_string+new_string = 局部替换（只改这一处，与 edit_file 同语义）。" +
        "**编码**：默认写 UTF-8（无 BOM）；Windows PowerShell 5.1 读 UTF-8 中文会乱码，写 .ps1/.bat 请传 encoding=utf8bom。"
    string("path") {
        description = "相对挂载根的路径，如 src/main.rs（绝对路径会被自动归一化）"
        required = true
    }
    string("content") {
        description = "【整文件覆盖模式】要写入的完整文本内容（会覆盖原文件）。与 old_string/new_string 二选一。若内容开头已带 U+FEFF，会自动去重（不会叠加 BOM）"
        required = false
        multiLine = true
    }
    string("old_string") {
        description = "【局部编辑模式】要替换的精确原文（必须与文件当前内容逐字一致）。与 content 二选一"
        required = false
        multiLine = true
    }
    string("new_string") {
        description = "【局部编辑模式】替换后的新内容（old_string 被它完整替换）。与 content 二选一"
        required = false
        multiLine = true
    }
    integer("occurrence") {
        description = "【局部编辑模式】old_string 出现多次时指定替换第几次（1-based）。省略则要求 old_string 唯一，否则报错"
        required = false
    }
    string("encoding") {
        description = "编码：utf8（默认，无 BOM）| utf8bom（带 UTF-8 BOM，Windows PowerShell 5.1 读中文脚本必须用它）"
        required = false
        enumValues = listOf("utf8", "utf8bom")
    }
    handler { args ->
        val rawPath = argsPath(args) ?: return@handler errorResult("缺少必填参数 path")
        val (path, note) = normalizeWithNote(rawPath)
        if (path.isEmpty()) return@handler errorResult("路径为空（归一化后没有可用路径）")
        val contentArg = (args["content"] as? JsonPrimitive)?.contentOrNull
        val oldString = (args["old_string"] as? JsonPrimitive)?.contentOrNull
        val newString = (args["new_string"] as? JsonPrimitive)?.contentOrNull
        val occurrence = (args["occurrence"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val bom = (args["encoding"] as? JsonPrimitive)?.contentOrNull == "utf8bom"

        // 模式判定：old_string 给了就走局部编辑；否则要求 content。
        val editMode = oldString != null
        if (editMode && contentArg != null) {
            return@handler errorResult("content 与 old_string/new_string 不能同时传：整文件覆盖用 content，局部编辑用 old_string+new_string")
        }
        if (!editMode && contentArg == null) {
            return@handler errorResult("缺少必填参数：整文件覆盖传 content；局部编辑传 old_string + new_string")
        }

        var text: String
        var summary: String
        if (editMode) {
            if (oldString.isEmpty()) return@handler errorResult("old_string 不能为空（空串会导致定位死循环）")
            if (newString == null) return@handler errorResult("局部编辑必须同时传 new_string")
            // 先读回当前内容（局部编辑必须先有全文）。
            val rresp = FsBridgeGate.request("read", JSONObject().put("path", path))
            rresp.optString("error").takeIf { it.isNotEmpty() }?.let { return@handler errorResult(it) }
            val b64r = rresp.optString("content_base64", "")
            if (b64r.isEmpty() && !rresp.optBoolean("empty", false)) {
                return@handler errorResult("局部编辑读回文件失败：浏览器返回空内容")
            }
            if (rresp.optBoolean("truncated", false)) {
                return@handler errorResult("文件过大（超过 512KB 读取上限），局部编辑不可用；请改用 content 整文件覆盖")
            }
            val cur = if (b64r.isEmpty()) "" else String(Base64.getDecoder().decode(b64r), Charsets.UTF_8)
            when (val r = com.mcp.toolbox.applySingleEdit(cur, com.mcp.toolbox.EditSpec(oldString, newString, occurrence))) {
                is com.mcp.toolbox.SingleEditResult.Error -> return@handler errorResult(r.reason)
                is com.mcp.toolbox.SingleEditResult.Ok -> {
                    if (r.newText == cur) {
                        return@handler errorResult("本次编辑未产生任何变化：old_string 与 new_string 相同或替换结果不变")
                    }
                    text = r.newText
                    summary = "已编辑 " + path + "（第 " + r.outcome.editLine + " 行，" +
                        r.outcome.replacedLength + " → " + r.outcome.newLength + " 字符" +
                        (if (r.outcome.fuzzy) "，模糊匹配" else "") + "）"
                }
            }
        } else {
            text = contentArg!!
            summary = "已写入 " + path
        }

        // BOM 去重：内容里已经带了 U+FEFF（上一次读回来又写、或模型自己加的）就先去干净，
        // 再按 encoding 决定加不加 —— 否则会叠成 `﻿﻿#`，PowerShell 报「无法将"﻿#"项识别为 cmdlet」。
        text = text.trimStart('\uFEFF')
        val outText = if (bom) "\uFEFF" + text else text
        val b64 = Base64.getEncoder().encodeToString(outText.toByteArray(Charsets.UTF_8))
        val resp = FsBridgeGate.request("write", JSONObject()
            .put("path", path)
            .put("content_base64", b64))
        resp.optString("error").takeIf { it.isNotEmpty() }?.let { return@handler errorResult(it) }
        val sb = StringBuilder()
        if (note != null) sb.append(note).append("\n")
        sb.append(summary).append("（").append(mountPrefix()).append("，")
        sb.append(outText.toByteArray(Charsets.UTF_8).size).append(" 字节")
        sb.append(if (bom) "，UTF-8 BOM" else "，UTF-8").append("）")
        sb.toString()
    }
}

/** web_list_dir：列出挂载目录（或子目录）里的条目。 */
fun webListDirTool(): ToolDef = tool("web_list_dir") {
    description = "列出【电脑上挂载目录】里的文件与子目录。需要用户先在网页端挂载目录。"
    string("path") {
        description = "相对挂载根的子目录路径；留空表示根目录（绝对路径会被自动归一化）"
        required = false
    }
    handler { args ->
        val rawPath = argsPath(args) ?: ""
        val (path, note) = normalizeWithNote(rawPath)
        val resp = FsBridgeGate.request("list", JSONObject().put("path", path))
        resp.optString("error").takeIf { it.isNotEmpty() }?.let { return@handler errorResult(it) }
        val arr = resp.optJSONArray("entries") ?: JSONArray()
        val sb = StringBuilder()
        if (note != null) sb.append(note).append("\n")
        sb.append("# ").append(mountPrefix()).append(if (path.isEmpty()) "" else "/" + path)
        sb.append("（").append(arr.length()).append(" 项）\n")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "?")
            val isDir = o.optBoolean("dir", false)
            val size = o.optLong("size", 0L)
            sb.append(if (isDir) "d " else "- ").append(name)
            if (!isDir) sb.append("  (").append(size).append(" B)")
            sb.append("\n")
        }
        sb.toString()
    }
}
