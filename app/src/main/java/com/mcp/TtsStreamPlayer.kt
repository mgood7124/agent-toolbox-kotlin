package com.mcp

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.mcp.deepseek.AuthPrefs
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

/**
 * DeepSeek / OpenAI 语音合成的**流式播放**。
 *
 * ## 为什么之前必须等整段
 *
 * 上游本来就在流：`/v1/tools/tts` 与 `/v1/audio/speech` 都是「音频边合成边返回」。
 * 但旧实现是 `conn.inputStream.readBytes()` 一次性读干、落成 wav 文件、再交给
 * `MediaPlayer.prepare()` —— 三条都是阻塞到最后。用户听到声音的时刻 = 整段合成完成。
 *
 * 而且 `format=wav` 还有个额外负担：流式 WAV 的长度字段是 0xFFFFFFFF，MediaPlayer
 * 会按 4GB 去读、prepare 直接失败（这正是 [fixWavHeader] 存在的原因）。
 *
 * ## 现在怎么走
 *
 * 请求 `format=pcm`：裸 PCM 没有容器、没有长度字段，拿到就能写进 AudioTrack。
 * 官方口径是 **24 kHz / 16 bit / 单声道**（wav 与 pcm 两分支都是这一份 PCM，只是包不包装）。
 *
 * ```
 * 上游 ──chunk──chunk──chunk──▶ read() 循环 ──▶ AudioTrack(MODE_STREAM) ──▶ 扬声器
 * ```
 *
 * 首包到达就开始出声，延迟从「整段合成时间」降到「首包时间」。
 *
 * ## 失败怎么办
 *
 * [start] 返回 false 表示**一个字节都没播**（协议不支持 / 鉴权失败 / 连不上 / 没 Key）。
 * 调用方据此退回旧的「落盘 + MediaPlayer」路径 —— 那条路虽然慢，但能吃 wav 与 MiMo 的 base64。
 * 已经开始出声之后再出错就只报错，不重播：重播等于同一句话播两遍。
 */
object TtsStreamPlayer {

    /** 上游 PCM 的固定采样率（官方口径，无参数可调）。 */
    private const val SAMPLE_RATE = 24_000

    /** 单声道 / 16 bit 小端 —— 与上游 PCM 一致。 */
    private const val CHANNEL_MASK = AudioFormat.CHANNEL_OUT_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

    /** 还没开始出声前的读超时：连不上/鉴权失败要快速失败，好让调用方退回旧路径。 */
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val FIRST_CHUNK_TIMEOUT_MS = 20_000

    /** 播放中单次 read 的超时。合成可能中途停顿（长文本），给得宽松些。 */
    private const val READ_TIMEOUT_MS = 60_000

    /** 读缓冲：8KB ≈ 170ms 音频，够平滑又不至于让首包等待变长。 */
    private const val READ_BUFFER_BYTES = 8 * 1024

    /** AudioTrack 缓冲区约 4 秒；写完后等排空的兜底上限只需覆盖缓冲剩余量，不是整段音频时长。 */
    private const val DRAIN_BUDGET_MAX_MS = 6_000L

    /**
     * 尝试流式播放。
     *
     * @param auth 取端点 / Key / 音色 / 模型 / 风格指令。
     * @param text 要朗读的文本。
     * @param onFirstByte 首个音频包到达时回调（毫秒，从发起请求算起）。**播放已经开始**。
     * @param onDone 全部播完回调。
     * @param onError 出错回调；出错前已出声则仅报告，不再重试。
     * @return true = 已开始流式播放（调用方不要再走旧路径）；false = 未开始出声，可退回旧路径。
     */
    fun start(
        auth: AuthPrefs,
        text: String,
        onFirstByte: (Long) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        val plan = planFor(auth, text) ?: return false
        val startedAt = System.currentTimeMillis()
        val conn = try {
            openConnection(plan)
        } catch (e: Exception) {
            return false
        }

        // 连接已建立、响应码已校验。从这里开始才可能「已出声」，后续错误不再退回旧路径。
        val input: InputStream = try {
            conn.inputStream
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return false
        }

        val track = try {
            newTrack()
        } catch (e: Exception) {
            runCatching { input.close() }
            runCatching { conn.disconnect() }
            return false
        }

        // ── 首包嗅探（仅裸 PCM 分支）：确认服务端真给了 PCM，而不是忽略 format 照样回 wav ──
        //
        // 为什么必须探：`format=pcm` 是「请求」，不是「保证」。有的网关会静默忽略
        // 不认识的字段、照样回 wav。那时把 RIFF 头当采样数据喂给 AudioTrack，
        // 出来的是一声爆音加整段噪声 —— 而用户只会觉得「朗读坏了」。
        //
        // 判据只看首 4 字节：RIFF = 包装过的 wav → 放弃流式，退回落盘路径
        // （那条路本来就会 fixWavHeader 并交给 MediaPlayer）。裸 PCM 的头部是
        // 采样数据本身，可以是任意字节，所以「不是 RIFF」就足以判定。
        //
        // SSE 分支不走这里：响应体是 `data: {...}` 文本行，音频藏在 base64 里，
        // 根本没有「首 4 字节是不是 RIFF」这回事。它由 [SsePcmReader] 负责。
        var headChunk: ByteArray? = null
        if (!plan.sse) {
            val head = ByteArray(4)
            var headLen = 0
            try {
                while (headLen < 4) {
                    val n = input.read(head, headLen, 4 - headLen)
                    if (n <= 0) break
                    headLen += n
                }
            } catch (e: Exception) {
                headLen = 0
            }
            if (headLen < 4 || (head[0] == 0x52.toByte() && head[1] == 0x49.toByte() &&
                    head[2] == 0x46.toByte() && head[3] == 0x46.toByte())) {
                // 空响应或 RIFF 头：这一路没法流式播。收摊，让调用方走老路。
                runCatching { input.close() }
                runCatching { conn.disconnect() }
                runCatching { track.release() }
                LogStore.w("TTS", if (headLen < 4) "流式响应为空" else "服务端返回的是 WAV 而非裸 PCM（format 未被采纳）")
                return false
            }
            headChunk = head.copyOf(headLen)
        }

        // 同一时刻只允许一路流式播放（2026-12 用户报：两个气泡一起播）。
        // 旧实现直接 current = playback 覆盖引用 —— 上一个 Playback 的 AudioTrack 还在出声，
        // 只是没人再能 stop 它（current 指向新的了）。这里先停掉旧的再接管。
        stop()
        val playback = Playback(track, input, conn)
        current = playback
        val firstBytes: ByteArray? = headChunk

        // SSE 分支用一个逐行解析器把 base64 分片还原成 PCM 字节；裸流分支不用它。
        val sse = if (plan.sse) SsePcmReader(input) else null

        Thread({
            var wroteAny = false
            var totalFramesWritten = 0L
            try {
                track.play()
                val buf = ByteArray(READ_BUFFER_BYTES)
                // 嗅探读走的那 4 个字节是正文开头，必须先写回去。
                var carry = byteArrayOf()
                var pending: ByteArray? = firstBytes
                // 奇数字节残留：16bit 采样必须按 2 字节对齐写
                while (true) {
                    if (playback.cancelled) return@Thread
                    val n: Int
                    val base: ByteArray
                    val p = pending
                    if (p != null) {
                        pending = null
                        n = p.size
                        base = p
                    } else if (sse != null) {
                        // SSE：一次取一片解码后的 PCM（跨多行累积、base64 补齐后解码）。
                        val decoded = sse.nextPcm()
                        if (decoded == null) break
                        base = decoded
                        n = decoded.size
                    } else {
                        n = input.read(buf)
                        base = buf
                    }
                    if (n <= 0) break
                    var chunk = if (carry.isEmpty()) base.copyOf(n) else carry + base.copyOf(n)
                    if (chunk.size % 2 != 0) {
                        carry = chunk.copyOfRange(chunk.size - 1, chunk.size)
                        chunk = chunk.copyOfRange(0, chunk.size - 1)
                    } else {
                        carry = ByteArray(0)
                    }
                    if (chunk.isEmpty()) continue
                    if (!wroteAny) {
                        wroteAny = true
                        onFirstByte(System.currentTimeMillis() - startedAt)
                    }
                    var off = 0
                    while (off < chunk.size) {
                        val w = track.write(chunk, off, chunk.size - off)
                        if (w <= 0) throw java.io.IOException("AudioTrack.write 返回 $w")
                        totalFramesWritten += w / 2
                        off += w
                    }
                }
                // 写完之后让缓冲区里剩下的播完，再收尾回调。
                //
                // AudioTrack(MODE_STREAM).write() 返回只代表数据进了缓冲区，不代表已经
                // 从扬声器播完；这里原先立刻 stop()+release()，缓冲区里最多 4 秒的尾部
                // 会被截掉（用户听到的就是「最后一段没播」）。必须等播放头走完已写入帧数，
                // 再保留一点硬件输出余量，才能释放 AudioTrack。
                // 被取消时**不**回调 onDone：前端已经在 stopAudio 里复位了状态，
                // 再发一次 tts_done 会把「用户点了停止」误报成「播完了」。
                if (playback.cancelled) return@Thread
                if (wroteAny) waitUntilDrained(track, totalFramesWritten, playback)
                if (playback.cancelled) return@Thread
                if (wroteAny) runCatching { track.stop() }
                onDone()
            } catch (e: Exception) {
                onError(e.message ?: e.toString())
            } finally {
                if (current === playback) current = null
                runCatching { input.close() }
                runCatching { conn.disconnect() }
                runCatching { track.release() }
            }
        }, "tts-stream").start()

        return true
    }

    /**
     * 等 AudioTrack 把已写入的 PCM 真正播放完。
     *
     * 24kHz/16bit/单声道下，`w / 2` 就是本次写入的采样帧数；
     * `playbackHeadPosition` 是已经送给音频输出的帧数。到达后再多等一个很短
     * 的硬件输出余量，避免最后几毫秒还在音频管线里就被 release 丢掉。
     */
    private fun waitUntilDrained(track: AudioTrack, totalFrames: Long, playback: Playback) {
        if (totalFrames <= 0) return
        // write 是阻塞写：写循环结束时缓冲区里最多只剩约一个 AudioTrack 缓冲（4s）的数据，
        // 正常几秒内播放头就会追上 totalFrames。兜底上限按「最多剩余缓冲 + 余量」给，
        // 不能按整段音频时长 —— 长文本若播放头不前进会白占线程好几分钟才超时退出。
        val audioDurationMs = totalFrames * 1000L / SAMPLE_RATE
        val deadline = System.currentTimeMillis() + minOf(audioDurationMs, DRAIN_BUDGET_MAX_MS) + 2_000L
        while (!playback.cancelled && System.currentTimeMillis() < deadline) {
            val played = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (played >= totalFrames) {
                runCatching { Thread.sleep(100) }
                return
            }
            runCatching { Thread.sleep(10) }
        }
        if (!playback.cancelled) {
            LogStore.w("TTS", "等待音频缓冲区排空超时：writtenFrames=$totalFrames")
        }
    }

    /**
     * 本轮要发的请求（协议 / 地址 / 请求体）。
     *
     * 只有 DeepSeek 原生与标准 OpenAI 两条分支能流式：
     *  - MiMo 走 chat 方言，音频是 base64 塞在 JSON 里 —— 必须收完整个 JSON 才能解，天然不能流；
     *  - 其它未知 host 一律按标准 OpenAI 处理（同样支持 pcm 流）。
     */
    private fun planFor(auth: AuthPrefs, text: String): Plan? {
        val endpoint = auth.getAudioTtsEndpoint()
        val protocol = AuthPrefs.audioTtsProtocolOf(endpoint)

        val apiKey = auth.resolveAudioTtsApiKey()?.takeIf { it.isNotBlank() } ?: return null
        val voice = resolveVoice(auth, protocol)
        val body = JSONObject()
        if (protocol == AuthPrefs.TTS_PROTOCOL_MIMO) {
            // ── MiMo：chat 方言 + SSE，音频是 base64 分片塞在 delta 里 ──────────
            //
            // 官方口径（mimo.mi.com/docs 语音合成 v2.5）：
            //   POST /v1/chat/completions，body 带 stream=true + audio.format=pcm16
            //   流式响应是 SSE，每片 `choices[0].delta.audio.data` 是 base64 的 PCM16LE，
            //   规格 24kHz / 单声道（与 DeepSeek 一致，所以 AudioTrack 参数不用分支）。
            //
            // 注意 format 必须写 pcm16 而不是 pcm：文档说「stream=true 时默认 pcm」，
            // 但显式写 pcm16 更稳（第三方实测 pcm / pcm16 都返回无头小端 PCM16）。
            val style = auth.getAudioTtsStyle().trim()
            val model = auth.getAudioTtsModel().takeIf { it.isNotBlank() }
                ?: AuthPrefs.MIMO_TTS_DEFAULT_MODEL
            val msgs = org.json.JSONArray()
            if (style.isNotEmpty()) msgs.put(JSONObject().put("role", "user").put("content", style))
            // assistant 消息承载「要朗读的文本」—— 与 AudioTools 里非流式分支同一口径。
            msgs.put(JSONObject().put("role", "assistant").put("content", text))
            body.put("model", model)
            body.put("messages", msgs)
            body.put("stream", true)
            body.put("audio", JSONObject().put("format", "pcm16").put("voice", voice))
            return Plan(
                url = AuthPrefs.audioTtsRequestUrl(endpoint),
                apiKey = apiKey,
                body = body.toString(),
                protocol = protocol,
                sse = true,
            )
        }
        if (protocol == AuthPrefs.TTS_PROTOCOL_DEEPSEEK) {
            body.put("text", text)
            body.put("voice_id", voice)
            // pcm：裸流，无 44 字节头、无 0xFFFFFFFF 长度字段，拿到即可写 AudioTrack。
            body.put("format", "pcm")
            body.put("filter_markdown", auth.isAudioTtsFilterMarkdown())
        } else {
            body.put("model", auth.getAudioTtsModel().takeIf { it.isNotBlank() } ?: "tts-1")
            body.put("input", text)
            body.put("voice", voice)
            body.put("response_format", "pcm")
        }
        return Plan(
            url = AuthPrefs.audioTtsRequestUrl(endpoint),
            apiKey = apiKey,
            body = body.toString(),
            protocol = protocol,
            sse = false,
        )
    }

    /** 音色：按协议白名单校验后回退默认（与 [textToSpeechTool] 同一口径）。 */
    private fun resolveVoice(auth: AuthPrefs, protocol: String): String {
        val raw = auth.getAudioTtsVoice().trim()
        if (raw.isEmpty()) return AuthPrefs.defaultTtsVoiceFor(protocol)
        val allowed = AuthPrefs.ttsVoiceWhitelist(protocol)
        if (allowed.isEmpty()) return raw
        return allowed.firstOrNull { it.equals(raw, ignoreCase = true) }
            ?: AuthPrefs.defaultTtsVoiceFor(protocol)
    }

    /** 建连并校验状态码；非 2xx 直接抛（此时还没出声，调用方可以退回旧路径）。 */
    private fun openConnection(plan: Plan): HttpURLConnection {
        val conn = URL(plan.url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = FIRST_CHUNK_TIMEOUT_MS
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        // 鉴权头按协议分支：MiMo 用 api-key（其文档主推），其余用 Authorization: Bearer。
        // 头名与值都从 AuthPrefs 取 —— 与落盘路径（postSpeech）同一份口径，
        // 否则会出现「非流式能播、流式 401」这种只在特定分支暴露的怪象。
        conn.setRequestProperty(
            AuthPrefs.ttsAuthHeaderName(plan.protocol),
            AuthPrefs.ttsAuthHeaderValue(plan.protocol, plan.apiKey),
        )
        conn.setRequestProperty("Accept", "audio/*")
        conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(plan.body) } }
        val code = conn.responseCode
        if (code !in 200..299) {
            val raw = runCatching { conn.errorStream?.bufferedReader()?.use { r -> r.readText() } }.getOrNull()
            runCatching { conn.disconnect() }
            throw java.io.IOException("HTTP $code " + (raw ?: "").take(200))
        }
        // 首包之后合成可能中途停顿（长文本），放宽读超时。
        conn.readTimeout = READ_TIMEOUT_MS
        return conn
    }

    /** 建一条 PCM 流式播放轨；缓冲区给足 4 秒，避免网络抖动导致爆音。 */
    private fun newTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_MASK, ENCODING)
        val fourSeconds = SAMPLE_RATE * 2 * 4
        val bufSize = max(minBuf, fourSeconds)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_MASK)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack 初始化失败（state=${track.state}）" }
        return track
    }

    /**
     * 一次流式请求的描述。
     *
     * @param sse true 表示响应是 SSE（MiMo chat 方言）：音频不是裸字节流，
     *            而是每行 `data: {...}` 里 base64 的 delta 分片，得先解再写进 AudioTrack。
     */
    private class Plan(
        val url: String,
        val apiKey: String,
        val body: String,
        val protocol: String,
        val sse: Boolean = false,
    )

    // ── 取消支持：朗读是「点了就播、再点就停」的交互，必须能被外部打断 ──
    //
    // 为什么用共享引用而不是取消协程：写循环跑在独立 Thread 里（AudioTrack.write 是阻塞的，
    // 放到协程 IO 池里会长期占一个线程）。真正能让阻塞 write 立刻返回的动作是
    // track.stop()——它会中断正在进行的写入，所以取消就是「置标志 + stop + close」。

    @Volatile private var current: Playback? = null

    /** 立刻停止流式播放（幂等）。已在播的内容会被丢弃，未收完的响应直接断开。 */
    fun stop() {
        val p = current ?: return
        current = null
        p.cancelled = true
        runCatching { p.track.stop() }
        runCatching { p.input.close() }
        runCatching { p.conn.disconnect() }
    }

    /**
     * MiMo 的 SSE → PCM 分片读取器。
     *
     * ## 响应长什么样
     *
     * ```
     * data: {"choices":[{"delta":{"audio":{"data":"<base64 分片>"}}}]}
     * data: {"choices":[{"delta":{"audio":{"data":"..."}}}]}
     * data: [DONE]
     * ```
     *
     * 每片 base64 解码后是 PCM16LE（24kHz 单声道）的一段。分片边界**不对齐采样**，
     * 所以解码出来的字节可能是奇数个 —— 交给上层统一按 2 字节对齐（carry 逻辑在调用方）。
     *
     * ## 为什么不用现成的 SSE 解析器
     *
     * 项目里解析 SSE 的地方都是给 LLM 消息流用的（有 event/delta/usage 一整套语义）。
     * 这里只需要「按行取 data: 后面的 JSON、掏一个字段、解 base64」，写一个 60 行的
     * 专用读取器比复用那套轻得多，也不会被 LLM 流协议的演进牵连。
     *
     * @param input 响应体原始流（调用方负责关闭）。
     */
    private class SsePcmReader(private val input: InputStream) {
        private val reader = input.bufferedReader(Charsets.UTF_8)

        /**
         * 读下一片 PCM；返回 null 表示流结束（收到 [DONE]、EOF、或某行里没有音频）。
         *
         * ⚠️ 没有音频的 chunk（例如只带 usage 的首尾帧）**跳过继续读**，不能当成结束 ——
         * 否则第一帧没有音频就直接收摊，整句话一个字都不出。
         */
        fun nextPcm(): ByteArray? {
            while (true) {
                val line = reader.readLine() ?: return null
                val t = line.trim()
                if (t.isEmpty()) continue
                if (!t.startsWith("data:")) continue
                val payload = t.removePrefix("data:").trim()
                if (payload == "[DONE]") return null
                val b64 = runCatching {
                    JSONObject(payload)
                        .optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("delta")
                        ?.optJSONObject("audio")
                        ?.optString("data")
                }.getOrNull()
                if (b64.isNullOrEmpty()) continue
                val bytes = runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }
                    .getOrNull()
                if (bytes != null && bytes.isNotEmpty()) return bytes
            }
        }
    }

    private class Playback(
        val track: AudioTrack,
        val input: InputStream,
        val conn: HttpURLConnection,
    ) {
        @Volatile var cancelled = false
    }
}
