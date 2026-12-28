package com.mcp

import android.content.Context
import com.mcp.core.llm.BackendType
import com.mcp.deepseek.AuthPrefs
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import android.util.Base64
    import org.json.JSONArray
    import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 语音交互工具（第 5 节「多模态交互」的【语音】子项）。
 *
 *  - `transcribe_audio`：语音转写（输入），把本地音频上传到 OpenAI 兼容
 *    `/audio/transcriptions`（Whisper 风格）转为文字。
 *  - `text_to_speech`：文本转语音（输出），调用 DeepSeek 原生
 *    `https://api.deepseek.com/v1/tools/tts`（`text / voice_id / format / filter_markdown`）。
 *
 * 转写仅 OpenAI 兼容后端可用（DeepSeek 逆向协议不支持，会自动返回错误）；
 * 合成走独立的 DeepSeek 端点，与当前 LLM 后端无关。
 */

/** 转写音频文件字节上限（OpenAI 对 audio/transcriptions 的建议上限约 25MB）。 */
private const val MAX_AUDIO_BYTES = 25L * 1024 * 1024

/**
 * 语音转写工具：把本地音频文件转为文字。
 *
 * @param context Android 上下文（用于路径解析 / SAF 读取）。
 * @param auth 登录态/后端配置，用于取 baseUrl + apiKey 并校验后端类型。
 */
fun transcribeAudioTool(context: Context, auth: AuthPrefs): ToolDef = tool("transcribe_audio") {
    description = "把本地音频文件转为文字（调用 OpenAI 兼容 /audio/transcriptions，Whisper 风格）。仅当当前 LLM 后端为 OpenAI 兼容协议时可用。path 必填（绝对路径或相对 filesDir 的路径）；model（默认 whisper-1）、language、prompt、response_format（json/text/srt/verbose_json/vtt，默认 json）可选。"
    string("path") { description = "音频文件路径（绝对路径 或 相对于 filesDir 的路径）；支持 mp3/mp4/m4a/wav/webm/ogg/flac 等。" }
    string("model") {
        description = "转写模型，默认 whisper-1"
        required = false
    }
    string("language") {
        description = "音频语言（ISO-639-1，如 zh/en）；缺省自动检测"
        required = false
    }
    string("prompt") {
        description = "提示词：指定专有名词/口音/标点风格等，提升转写准确度"
        required = false
    }
    string("response_format") {
        description = "返回格式，默认 json；可选 json / text / srt / verbose_json / vtt"
        required = false
        enumValues = listOf("json", "text", "srt", "verbose_json", "vtt")
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                if (auth.getBackend() == BackendType.DEEPSEEK_REVERSE || auth.getBackend() == BackendType.WEB_AUTOMATION) {
                    return@runCatching errJson("transcribe_audio 需要 OpenAI 兼容后端：当前为 DeepSeek 逆向协议（不支持语音）。请到「设置」把 LLM 后端切换为 OpenAI 兼容协议并确保其实现 /audio/transcriptions 端点。")
                }
                if (!auth.isAudioTranscribeEnabled()) {
                    return@runCatching errJson("语音转写未启用：请到「设置 → 语音」开启「语音转写」，并确认端点可用。")
                }
                val path = args.requireStr("path", "transcribe_audio")
                val model = args["model"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: auth.getAudioTranscribeModel().takeIf { it.isNotBlank() }
                    ?: "whisper-1"
                val language = args["language"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: ""
                val prompt = args["prompt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: ""
                val responseFormat = args["response_format"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "json"

                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching errJson(err)
                val (bytes, fileName) = readAudioBytes(context, target)
                    ?: return@runCatching errJson("无法读取音频文件（文件不存在或内容为空）")

                val fields = mutableListOf<Pair<String, String>>()
                fields += "model" to model
                if (language.isNotBlank()) fields += "language" to language
                if (prompt.isNotBlank()) fields += "prompt" to prompt
                fields += "response_format" to responseFormat

                val boundary = "----mcp${System.currentTimeMillis()}"
                val body = buildMultipart(boundary, fields, "file", fileName, guessAudioMime(fileName), bytes)

                val resp = postTranscription(
                    apiKey = auth.getAudioTranscribeApiKey().ifBlank { auth.getOpenAIApiKey() },
                    endpoint = auth.getAudioTranscribeUrl().ifBlank { openAiEndpoint(auth.getOpenAIBaseUrl(), "transcriptions") },
                    boundary = boundary,
                    body = body
                )
                val text = resp.optString("text", "")
                if (text.isBlank()) {
                    return@runCatching errJson("转写结果为空（原始响应：${resp.toString().take(300)}）")
                }
                JSONObject().put("text", text).toString()
            }.getOrElse { e ->
                errJson(e.message ?: e.toString())
            }
        }
    }
}

/**
 * 文本转语音工具：合成音频落盘到 filesDir/generated，返回本地路径。
 *
 * 协议由设置页「语音合成端点」的 host 决定，见 [AuthPrefs.audioTtsProtocolOf]：
 *  - api.deepseek.com    → DeepSeek 原生 /v1/tools/tts（text / voice_id / format / filter_markdown）
 *  - api.xiaomimimo.com  → MiMo chat 方言（messages + 顶层 audio，音频是 base64）
 *  - 其它 host           → 标准 OpenAI /v1/audio/speech（裸音频字节）
 * 端点留空 = DeepSeek 原生，与改造前完全一致。
 *
 * @param context Android 上下文（取 filesDir 作为音频落盘目录）。
 * @param auth 取语音合成端点 / Key / 音色 / 模型 / 风格指令。
 */
fun textToSpeechTool(context: Context, auth: AuthPrefs): ToolDef = tool("text_to_speech") {
    description = "把文本合成为语音，音频落盘到 filesDir/generated 并返回本地文件路径。" +
        "协议由设置页「语音合成端点」的 host 决定：DeepSeek 原生 /v1/tools/tts、" +
        "MiMo chat 方言（api.xiaomimimo.com，TTS 走 /chat/completions）、其它任意 OpenAI 兼容 /v1/audio/speech。" +
        "text 必填；voice_id（不填取设置页音色，再退协议默认）、format（wav 默认 / pcm）、" +
        "filter_markdown（朗读前去除 Markdown，仅 DeepSeek 分支生效）可选。"
    string("text") { description = "要合成语音的文本" }
    string("voice_id") {
        description = "音色名，取值因协议而异：DeepSeek stella/tide；MiMo 冰糖/茉莉/苏打/白桦/Mia/Chloe/Milo/Dean；OpenAI alloy/nova 等。不填取设置页值"
        required = false
    }
    string("format") {
        description = "音频格式：wav（默认）/ pcm；mp3 仅 OpenAI 通用分支支持"
        required = false
        enumValues = listOf("wav", "pcm", "mp3")
    }
    boolean("filter_markdown") {
        description = "朗读前是否去除文本中的 Markdown 格式，默认取设置页配置（开）"
        required = false
    }
    string("model") {
        description = "模型名，覆盖设置页值；MiMo 分支必填（默认 mimo-v2.5-tts），OpenAI 分支默认 tts-1，DeepSeek 分支忽略"
        required = false
    }
    string("style") {
        description = "风格指令，覆盖设置页值；仅 MiMo 等 chat 方言用作 user 消息（如「温柔 语速偏慢」），其它分支忽略"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                if (!auth.isAudioTtsEnabled()) {
                    return@runCatching errJson("语音合成（TTS）未启用：请到「设置 → 语音」开启「文字转语音」。")
                }
                val text = args.requireStr("text", "text_to_speech")
                // 协议只看端点 URL 的 host：不认识的 host 自动走通用 OpenAI 分支，
                // 接新厂商不必再加开关（见 AuthPrefs.audioTtsProtocolOf）。
                val protocol = AuthPrefs.audioTtsProtocolOf(auth.getAudioTtsEndpoint())
                val reqUrl = AuthPrefs.audioTtsRequestUrl(auth.getAudioTtsEndpoint())
                // 音色按协议校验后再发：音色键是跨协议的（换端点不换音色），
                // 用户在 DeepSeek 下选的 tide 直接发给 MiMo 只会换来一个 400，
                // 而界面上根本看不出是哪个字段错了。audioTtsVoiceFor 负责回退到
                // 该协议的默认值（MiMo 白名单大小写不敏感）。
                val voiceRaw = args["voice_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: auth.getAudioTtsVoice()
                val voiceId = if (voiceRaw.isBlank()) {
                    AuthPrefs.defaultTtsVoiceFor(protocol)
                } else {
                    val allowed = AuthPrefs.ttsVoiceWhitelist(protocol)
                    when {
                        allowed.isEmpty() -> voiceRaw.trim()
                        else -> allowed.firstOrNull { it.equals(voiceRaw.trim(), ignoreCase = true) }
                            ?: AuthPrefs.defaultTtsVoiceFor(protocol)
                    }
                }
                if (!voiceId.equals(voiceRaw.trim(), ignoreCase = true)) {
                    LogStore.w(
                        "TTS",
                        "音色 " + voiceRaw + " 不适用于协议 " + protocol + "，已回退为 " + voiceId
                    )
                }
                val format = args["format"]?.jsonPrimitive?.content
                    ?.takeIf { it == "wav" || it == "pcm" || it == "mp3" } ?: "wav"
                val filterMd = args["filter_markdown"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                    ?: auth.isAudioTtsFilterMarkdown()

                // Key 口径统一在 AuthPrefs.resolveAudioTtsApiKey：
                //   手填合成 Key → 扫 baseUrl host 与端点一致的档案 → DeepSeek 端点再退到联网那把。
                val apiKey = auth.resolveAudioTtsApiKey()
                if (apiKey.isNullOrBlank()) {
                    return@runCatching errJson(auth.audioTtsKeyMissingHint())
                }

                val audio: ByteArray = when (protocol) {
                    AuthPrefs.TTS_PROTOCOL_DEEPSEEK -> {
                        val body = JSONObject().apply {
                            put("text", text)
                            put("voice_id", voiceId)
                            put("format", format)
                            put("filter_markdown", filterMd)
                        }
                        postSpeech(
                            apiKey = apiKey,
                            endpoint = reqUrl,
                            jsonBody = body.toString(),
                            context = "DeepSeek 原生 /v1/tools/tts voice=$voiceId format=$format",
                            protocol = protocol,
                        )
                    }
                    AuthPrefs.TTS_PROTOCOL_MIMO -> {
                        // MiMo 没有 /audio/speech：合成走 chat completions，
                        // assistant 消息承载待读文本、user 消息承载风格指令，
                        // 音频以 base64 藏在 choices[0].message.audio.data。
                        val style = args["style"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                            ?: auth.getAudioTtsStyle()
                        val model = args["model"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                            ?: auth.getAudioTtsModel().takeIf { it.isNotBlank() }
                            ?: AuthPrefs.MIMO_TTS_DEFAULT_MODEL
                        val msgs = JSONArray()
                        if (style.isNotBlank()) {
                            msgs.put(JSONObject().put("role", "user").put("content", style))
                        }
                        msgs.put(JSONObject().put("role", "assistant").put("content", text))
                        val body = JSONObject().apply {
                            put("model", model)
                            put("messages", msgs)
                            put("audio", JSONObject().put("format", format).put("voice", voiceId))
                        }
                        val b64 = postSpeech(
                            apiKey = apiKey,
                            endpoint = reqUrl,
                            jsonBody = body.toString(),
                            context = "MiMo chat model=$model voice=$voiceId format=$format",
                            protocol = protocol,
                        )
                        val text64 = String(b64, Charsets.UTF_8)
                        val b64Audio = extractMimoAudioB64(text64)
                        if (b64Audio.isNullOrBlank()) {
                            return@runCatching errJson("MiMo 未返回音频数据：" + text64.take(300))
                        }
                        Base64.decode(b64Audio, Base64.DEFAULT)
                    }
                    else -> {
                        // 通用 OpenAI：POST /v1/audio/speech，直接返回音频字节。
                        val body = JSONObject().apply {
                            put("model", auth.getAudioTtsModel().takeIf { it.isNotBlank() } ?: "tts-1")
                            put("input", text)
                            put("voice", voiceId)
                            put("response_format", format)
                        }
                        postSpeech(
                            apiKey = apiKey,
                            endpoint = reqUrl,
                            jsonBody = body.toString(),
                            context = "OpenAI /v1/audio/speech voice=$voiceId format=$format",
                            protocol = protocol,
                        )
                    }
                }
                if (audio.isEmpty()) return@runCatching errJson("语音合成返回空音频")

                val dir = File(context.filesDir, "generated").apply { mkdirs() }
                val out = File(dir, "speech_" + System.currentTimeMillis() + "." + format)
                // DeepSeek 的流式 WAV 用 0xFFFFFFFF 占位 RIFF/data 长度，MediaPlayer 无法解析
                // （会当成 4GB 数据而 prepare 失败 status=0x1）。落盘前回填真实长度。
                // 其它协议返回的是完整 WAV，头部是真实的，不该再动。
                out.writeBytes(
                    if (protocol == AuthPrefs.TTS_PROTOCOL_DEEPSEEK && format == "wav") fixWavHeader(audio)
                    else audio
                )

                JSONObject()
                    .put("audio_path", out.absolutePath)
                    .put("bytes", audio.size)
                    .put("format", format)
                    .put("voice_id", voiceId)
                    .put("provider", protocol)
                    .put("endpoint", reqUrl)
                    .toString()
            }.getOrElse { e ->
                errJson(e.message ?: e.toString())
            }
        }
    }
}

/** 读取音频字节与文件名；不存在/为空返回 null，超过上限抛 IOException。 */
private fun readAudioBytes(context: Context, target: FileTarget): Pair<ByteArray, String>? {
    val bytes: ByteArray
    val fileName: String
    when (target) {
        is FileTarget.FileRef -> {
            val f = target.file
            if (!f.exists() || !f.isFile) return null
            if (f.length() > MAX_AUDIO_BYTES) throw IOException("音频文件超过 25MB 上限，请先压缩或裁剪后再转写")
            bytes = f.readBytes()
            fileName = f.name
        }
        is FileTarget.SafRef -> {
            if (target.doc.length() > MAX_AUDIO_BYTES) throw IOException("音频文件超过 25MB 上限，请先压缩或裁剪后再转写")
            bytes = context.contentResolver.openInputStream(target.doc.uri)?.use { it.readBytes() } ?: return null
            fileName = target.doc.name ?: "audio"
        }
        is FileTarget.None -> return null
    }
    if (bytes.isEmpty()) return null
    return bytes to fileName
}

/** 按扩展名猜测音频 MIME（用于 multipart 的 file 段），猜不出退回 application/octet-stream。 */
private fun guessAudioMime(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "mp3" -> "audio/mpeg"
        "mp4" -> "audio/mp4"
        "m4a" -> "audio/m4a"
        "wav" -> "audio/wav"
        "webm" -> "audio/webm"
        "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        else -> "application/octet-stream"
    }
}

/** 拼装 multipart/form-data 请求体：文本字段在前，文件段在后。 */
private fun buildMultipart(
    boundary: String,
    fields: List<Pair<String, String>>,
    fileField: String,
    fileName: String,
    fileMime: String,
    fileBytes: ByteArray
): ByteArray {
    val out = ByteArrayOutputStream()
    fun write(s: String) { out.write(s.toByteArray(Charsets.UTF_8)) }
    val crlf = "\r\n"
    for ((k, v) in fields) {
        write("--$boundary$crlf")
        write("Content-Disposition: form-data; name=\"$k\"$crlf$crlf")
        write("$v$crlf")
    }
    write("--$boundary$crlf")
    write("Content-Disposition: form-data; name=\"$fileField\"; filename=\"$fileName\"$crlf")
    write("Content-Type: $fileMime$crlf$crlf")
    out.write(fileBytes)
    write("$crlf--$boundary--$crlf")
    return out.toByteArray()
}

/** 由 baseUrl 推导转写端点：去掉 /chat/completions 后缀后补 /audio/<path>（仅 transcribe_audio 用）。 */
private fun openAiEndpoint(baseUrl: String, path: String): String {
    var b = baseUrl.trim().trimEnd('/')
    if (b.endsWith("/chat/completions")) b = b.removeSuffix("/chat/completions")
    return "$b/audio/$path"
}

/** 调用 audio/transcriptions（multipart），返回解析后的 JSONObject；失败抛 IOException。 */
private fun postTranscription(apiKey: String, endpoint: String, boundary: String, body: ByteArray): JSONObject {
    val conn = URL(endpoint).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.connectTimeout = 20_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        val raw = if (code in 200..299) {
            conn.inputStream.bufferedReader().use { it.readText() }
        } else {
            conn.errorStream?.bufferedReader()?.use { it.readText() }
        }
        if (code !in 200..299) {
            throw IOException("语音转写接口 HTTP $code：${apiErrMsg(raw)}")
        }
        return JSONObject(raw ?: "{}")
    } finally {
        runCatching { conn.disconnect() }
    }
}

/**
 * 回填 WAV 的 RIFF/data 长度字段。
 *
 * DeepSeek `/v1/tools/tts` 流式返回的 WAV 头里 RIFF size 与 data size 都是
 * 0xFFFFFFFF（流式时无法预知总长）。这是合法「streaming WAV」，但 Android
 * MediaPlayer 不认——它会按 4GB 去读，prepare() 直接 status=0x1。
 * 音频已完整落地后就能算出真实长度，这里就地覆写 offset 4..7 与 40..43。
 * 非 WAV / 长度已正确时原样返回。
 */
private fun fixWavHeader(bytes: ByteArray): ByteArray {
    // 标准 PCM WAV 头至少 44 字节，且 magic 必须是 RIFF....WAVE
    if (bytes.size < 44) return bytes
    if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
        bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()) return bytes
    if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
        bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()) return bytes
    val dataSize = bytes.size - 44
    if (dataSize < 0) return bytes
    // 只处理「流式占位」头：data chunk 紧跟标准头，且两个长度字段都是 0xFFFFFFFF。
    // 不满足就原样返回——避免误改含扩展 chunk 或长度已正确的 WAV。
    if (bytes[36] != 'd'.code.toByte() || bytes[37] != 'a'.code.toByte() ||
        bytes[38] != 't'.code.toByte() || bytes[39] != 'a'.code.toByte()) return bytes
    fun read32(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
        ((bytes[off + 1].toInt() and 0xFF) shl 8) or
        ((bytes[off + 2].toInt() and 0xFF) shl 16) or
        ((bytes[off + 3].toInt() and 0xFF) shl 24)
    if (read32(4) != -1 || read32(40) != -1) return bytes
    fun put32(off: Int, v: Int) {
        bytes[off] = (v and 0xFF).toByte()
        bytes[off + 1] = ((v shr 8) and 0xFF).toByte()
        bytes[off + 2] = ((v shr 16) and 0xFF).toByte()
        bytes[off + 3] = ((v shr 24) and 0xFF).toByte()
    }
    put32(4, bytes.size - 8)   // RIFF chunk size
    put32(40, dataSize)        // data chunk size
    return bytes
}

/**
     * 从 MiMo（chat 方言）的响应 JSON 里取出 base64 音频。
     *
     * 形状：{"choices":[{"message":{"audio":{"data":"<base64>"}}}]}
     * 取不到返回 null（调用方据此给出可读错误，而不是抛解析异常）。
     */
    private fun extractMimoAudioB64(raw: String): String? = runCatching {
        val o = JSONObject(raw)
        val choices = o.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: return null
        val audio = msg.optJSONObject("audio") ?: return null
        audio.optString("data", "").takeIf { it.isNotBlank() }
    }.getOrNull()
    
    /** 调用语音合成端点（JSON），返回音频字节；失败抛 IOException。 */
/**
 * 调用语音合成端点（JSON），返回响应字节。
 *
 * @param context 出错的补充说明（协议 + 音色 + 模型），拼进异常消息里。
 *   400 是最难自查的一类错误：服务端只说「invalid request」，而请求体里
 *   有三个自由文本字段（model / voice / format）都可能是元凶。把实际发出的
 *   值写进错误里，用户才知道该改哪一个。
 */
private fun postSpeech(
    apiKey: String,
    endpoint: String,
    jsonBody: String,
    context: String = "",
    /**
     * 协议分支，决定鉴权头名：MiMo 用 api-key，其余用 Authorization: Bearer。
     *
     * 不在这里再判一次 host —— 调用点已经有 [AuthPrefs.audioTtsProtocolOf] 的结果，
     * 重新判会出现「分支选了 MiMo、头却按 OpenAI 发」这种只改一半的错。
     */
    protocol: String = AuthPrefs.TTS_PROTOCOL_OPENAI,
): ByteArray {
    val conn = URL(endpoint).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.connectTimeout = 20_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        if (apiKey.isNotBlank()) {
            // 头名与值都从 AuthPrefs 取：落盘路径与流式路径必须是同一份口径，
            // 否则会出现「非流式能播、流式 401」这种只在特定分支暴露的怪象。
            conn.setRequestProperty(
                AuthPrefs.ttsAuthHeaderName(protocol),
                AuthPrefs.ttsAuthHeaderValue(protocol, apiKey),
            )
        }
        conn.setRequestProperty("Accept", "*/*")
        conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(jsonBody) } }
        val code = conn.responseCode
        if (code !in 200..299) {
            val raw = conn.errorStream?.bufferedReader()?.use { it.readText() }
            val ctx = if (context.isBlank()) "" else "（$context）"
            // 400 附请求体摘要：字段值是唯一能定位「哪个参数不合规」的线索。
            val bodyHint = if (code == 400) "\n请求体：" + jsonBody.take(600) else ""
            throw IOException("语音合成接口 HTTP $code$ctx：${apiErrMsg(raw)}$bodyHint")
        }
        return conn.inputStream.use { it.readBytes() }
    } finally {
        runCatching { conn.disconnect() }
    }
}

/** 从 OpenAI 风格错误体里摘出可读信息，摘不出返回原文前 300 字。 */
private fun apiErrMsg(raw: String?): String {
    if (raw.isNullOrBlank()) return "(空响应)"
    return runCatching {
        val o = JSONObject(raw)
        when (val e = o.opt("error")) {
            is JSONObject -> e.optString("message", raw)
            null -> o.optString("message", raw)
            else -> o.optString("message", raw)
        }
    }.getOrElse { raw.take(300) }
}
