package com.mcp.deepseek

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlin.OptIn
import kotlin.ExperimentalUnsignedTypes

/**
 * DeepSeekHashV1 求解器（零依赖，纯 Kotlin/JVM 位运算）。
 *
 * 算法细节：
 *   DeepSeekHashV1 = SHA3-256 变体，Keccak-f[1600] 仅执行第 1..23 轮（跳过第 0 轮）。
 *   PoW 校验：hash( salt + "_" + expire_at + "_" + nonce ) == challenge（32 字节相等）。
 *
 * 以真实参数对照验证，逐字节一致性保证。
 */
@OptIn(ExperimentalUnsignedTypes::class)
object DeepSeekPow {

    // 注意：Keccak 轮常数 RC 高位可能置 1，而 Kotlin 不允许 Long 字面量带符号位。
    // 因此以 ULong 字面量存储（仅保留位模式），在 keccakF23 中调用 toLong() 还原为相同位模式的 Long。
    private val RC = ulongArrayOf(
        0x0000000000000001uL, 0x0000000000008082uL, 0x800000000000808AuL, 0x8000000080008000uL,
        0x000000000000808BuL, 0x0000000080000001uL, 0x8000000080008081uL, 0x8000000000008009uL,
        0x000000000000008AuL, 0x0000000000000088uL, 0x0000000080008009uL, 0x000000008000000AuL,
        0x000000008000808BuL, 0x800000000000008BuL, 0x8000000000008089uL, 0x8000000000008003uL,
        0x8000000000008002uL, 0x8000000000000080uL, 0x000000000000800AuL, 0x800000008000000AuL,
        0x8000000080008081uL, 0x8000000000008080uL, 0x0000000080000001uL, 0x8000000080008008uL
    )
    private val PI = intArrayOf(0, 6, 12, 18, 24, 3, 9, 10, 16, 22, 1, 7, 13, 19, 20, 4, 5, 11, 17, 23, 2, 8, 14, 15, 21)
    private val RHO = intArrayOf(0, 44, 43, 21, 14, 28, 20, 3, 45, 61, 1, 6, 25, 8, 18, 27, 36, 10, 15, 56, 62, 55, 39, 41, 2)

    // 每个线程独享工作数组：消除 keccakF23 每次调用的堆分配（原始实现每次循环分配 6.6 KB）
    private val tlA   = ThreadLocal.withInitial { LongArray(25) }   // Keccak a[]
    private val tlB   = ThreadLocal.withInitial { LongArray(25) }   // Keccak b[]
    private val tlS   = ThreadLocal.withInitial { LongArray(25) }   // hash() 状态向量
    private val tlPad = ThreadLocal.withInitial { ByteArray(136) }  // hash() padding 缓冲

    private fun rotl(v: Long, k: Int): Long {
        if (k == 0) return v
        return (v shl k) or (v ushr (64 - k))
    }

    /**
     * Keccak-f[1600]（轮 1..23）。
     * 使用 ThreadLocal 工作数组，内联 Theta 的 c[]/d[] 为栈变量，
     * 全过程零堆分配（原实现每轮分配 3 个数组 = 280 字节）。
     */
    private fun keccakF23(s: LongArray) {
        val a = tlA.get()!!
        val b = tlB.get()!!
        System.arraycopy(s, 0, a, 0, 25)
        for (r in 1..23) {
            // Theta：内联 c[0..4] 和 d[0..4]
            val c0 = a[0]  xor a[5]  xor a[10] xor a[15] xor a[20]
            val c1 = a[1]  xor a[6]  xor a[11] xor a[16] xor a[21]
            val c2 = a[2]  xor a[7]  xor a[12] xor a[17] xor a[22]
            val c3 = a[3]  xor a[8]  xor a[13] xor a[18] xor a[23]
            val c4 = a[4]  xor a[9]  xor a[14] xor a[19] xor a[24]
            val d0 = c4 xor rotl(c1, 1); val d1 = c0 xor rotl(c2, 1)
            val d2 = c1 xor rotl(c3, 1); val d3 = c2 xor rotl(c4, 1); val d4 = c3 xor rotl(c0, 1)
            var i = 0; while (i < 25) {
                a[i] = a[i] xor d0; a[i+1] = a[i+1] xor d1; a[i+2] = a[i+2] xor d2
                a[i+3] = a[i+3] xor d3; a[i+4] = a[i+4] xor d4; i += 5
            }
            // Rho + Pi
            for (j in 0..24) b[j] = rotl(a[PI[j]], RHO[j])
            // Chi
            for (j in 0..4) for (k in 0..4)
                a[j*5+k] = b[j*5+k] xor ((b[j*5+(k+1)%5].inv()) and b[j*5+(k+2)%5])
            // Iota
            a[0] = a[0] xor RC[r].toLong()
        }
        System.arraycopy(a, 0, s, 0, 25)
    }

    private fun readLE(src: ByteArray, off: Int): Long {
        var v = 0L
        for (b in 0..7) v = v or ((src[off + b].toLong() and 0xFFL) shl (8 * b))
        return v
    }

    /**
     * 将整数 n 的十进制表示写入 buf[off..]，返回写入字节数。
     * 替代 n.toString().toByteArray()，避免每次两次分配（String + ByteArray）。
     */
    private fun writeDecimal(n: Int, buf: ByteArray, off: Int): Int {
        if (n == 0) { buf[off] = '0'.code.toByte(); return 1 }
        var v = n; var len = 0
        val tmp = ByteArray(10)
        while (v > 0) { tmp[len++] = ('0'.code + v % 10).toByte(); v /= 10 }
        for (i in 0 until len) buf[off + i] = tmp[len - 1 - i]
        return len
    }

    /**
     * 计算 DeepSeekHashV1(data[0..len-1])，结果写入 out[0..31]。
     * pad 是调用方提供的 136 字节复用缓冲。全程零额外分配。
     */
    private fun hashInto(data: ByteArray, len: Int, out: ByteArray, pad: ByteArray) {
        val rate = 136
        val s = tlS.get()!!; s.fill(0)
        var off = 0
        while (off + rate <= len) {
            for (i in 0 until rate / 8) s[i] = s[i] xor readLE(data, off + i * 8)
            keccakF23(s); off += rate
        }
        val rem = len - off
        pad.fill(0, 0, rate)
        System.arraycopy(data, off, pad, 0, rem)
        pad[rem] = 0x06
        pad[rate - 1] = (pad[rate - 1].toInt() or 0x80).toByte()
        for (i in 0 until rate / 8) s[i] = s[i] xor readLE(pad, i * 8)
        keccakF23(s)
        for (i in 0..3) { var lane = s[i]; for (b in 0..7) { out[i*8+b] = (lane and 0xFFL).toByte(); lane = lane ushr 8 } }
    }

    /** 计算 DeepSeekHashV1：输入任意字节，返回 32 字节。（向后兼容） */
    fun hash(data: ByteArray): ByteArray {
        val out = ByteArray(32)
        hashInto(data, data.size, out, tlPad.get()!!)
        return out
    }

    /**
     * 暴力搜索 nonce ∈ [0, difficulty)。
     * 使用 hashInto + writeDecimal + 预分配缓冲，零额外堆分配。找不到返回 -1。
     */
    fun solve(challengeHex: String, salt: String, expireAt: Long, difficulty: Int): Int {
        if (difficulty <= 0) return -1
        val target = challengeHex.hexToBytes()
        val prefix = (salt + "_" + expireAt + "_").toByteArray(StandardCharsets.UTF_8)
        val buf = ByteArray(prefix.size + 12); val pad = ByteArray(136); val out = ByteArray(32)
        System.arraycopy(prefix, 0, buf, 0, prefix.size)
        for (nonce in 0 until difficulty) {
            val nb = writeDecimal(nonce, buf, prefix.size)
            hashInto(buf, prefix.size + nb, out, pad)
            if (out.contentEquals(target)) return nonce
        }
        return -1
    }

    /**
     * 多核并行求解（suspend）+ 进度回调。
     *
     * 使用 coroutineScope 保留调用方上下文（通常是 Dispatchers.IO / Flow 收集器上下文），
     * worker 用 async(Dispatchers.Default) 显式跑在 CPU 线程池上。
     * 进度回调 onProgress 在调用方上下文执行，不违反 Flow 不变量
     *（withContext 会切换整个协程上下文导致 emit 在错误线程上触发）。
     */
    suspend fun solveWithProgress(
        challengeHex: String,
        salt: String,
        expireAt: Long,
        difficulty: Int,
        onProgress: suspend (tried: Int) -> Unit
    ): Int = coroutineScope {
        if (difficulty <= 0) { onProgress(0); return@coroutineScope -1 }
        val target = challengeHex.hexToBytes()
        val prefix = (salt + "_" + expireAt + "_").toByteArray(StandardCharsets.UTF_8)
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val chunkSize = (difficulty + cores - 1) / cores
        val found = AtomicInteger(-1)
        val triedTotal = AtomicInteger(0)

        // 进度上报协程：在调用方上下文（IO）运行，emit() 安全
        val progressJob = launch {
            val step = (difficulty / 100).coerceAtLeast(100)
            var last = 0
            while (found.get() < 0) {
                val t = triedTotal.get()
                if (t >= last + step) { onProgress(t); last = t }
                delay(50)
            }
        }

        // worker 显式跑在 Dispatchers.Default（CPU 线程池），与进度协程上下文无关
        val workers = (0 until cores).map { coreId ->
            async(Dispatchers.Default) {
                val start = coreId * chunkSize
                val end = minOf(start + chunkSize, difficulty)
                val buf = ByteArray(prefix.size + 12)
                val pad = ByteArray(136)
                val out = ByteArray(32)
                System.arraycopy(prefix, 0, buf, 0, prefix.size)
                var localTried = 0
                for (nonce in start until end) {
                    if (found.get() >= 0) break
                    // 取消检查点：PoW 是纯 CPU 紧循环，全程没有任何挂起点，
                    // 不加这行则「PoW 求解期间点停止」完全无效——用户点了没反应，
                    // 只能等 difficulty 跑完（难度高时可达数十秒）。
                    // 每 512 次查一次（与下面的进度计数同频），避免逐次检查拖慢哈希吞吐。
                    if (localTried % 512 == 0) currentCoroutineContext().ensureActive()
                    val nb = writeDecimal(nonce, buf, prefix.size)
                    hashInto(buf, prefix.size + nb, out, pad)
                    if (out.contentEquals(target)) {
                        found.compareAndSet(-1, nonce)
                        break
                    }
                    if (++localTried % 512 == 0) triedTotal.addAndGet(512)
                }
                triedTotal.addAndGet(localTried % 512)
            }
        }
        workers.forEach { it.await() }
        progressJob.cancel()
        onProgress(difficulty)
        found.get()
    }

    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0) { "hex 长度必须为偶数" }
        return ByteArray(length / 2) { this.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
