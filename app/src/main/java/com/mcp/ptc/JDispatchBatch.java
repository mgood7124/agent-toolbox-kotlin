package com.mcp.ptc;

import com.mcp.toolbox.ToolCallException;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonArray;
import kotlinx.serialization.json.JsonElement;
import kotlinx.serialization.json.JsonObject;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Scriptable;

import java.util.ArrayList;
import java.util.List;

/**
 * Rhino 宿主函数：向 JS 暴露 _dispatchBatch(callsJson)，把一批子调用按并发契约跑完。
 *
 * 为什么单开一个入口而不让 JS 自己循环：Rhino 是单线程同步引擎，程序里写 for 循环
 * 调 tools.x() 就是纯串行。真正的并发只能发生在宿主侧 —— 由本类把互不依赖的调用
 * 分发到独立线程，等全部结算后一次性交回结果数组。
 *
 * 入参：[ {name, argsJson}, ... ]
 * 出参：[ {ok:true, value:...}, {ok:false, error:...} ]，顺序与入参一致。
 *
 * 错误不抛：批量的语义是「每条各自成败」。抛异常会让整批丢失，而模型要的恰恰是
 * 「哪些成功、哪些失败」这个逐条事实 —— 这与单个 tools.x() 失败抛 ToolCallError
 * 的契约有意不同，也正是批量存在的意义。
 */
public final class JDispatchBatch extends BaseFunction {

    /** 宿主侧批量派发：入参 (工具名, 参数 JSON)，出参字符串（成功原文 / 失败原因）。 */
    public interface BatchDelegate { String dispatchOne(String name, String argsJson); }

    private final BatchDelegate delegate;

    public JDispatchBatch(BatchDelegate delegate) { this.delegate = delegate; }

    @Override
    public Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args) {
        String json = args.length > 0 ? Context.toString(args[0]) : "[]";
        List<String> names = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        try {
            // 本文件是 Java：解析只能用 instanceof + 显式强转，不能写 Kotlin 的 as? / ?:
            JsonElement root = PtcJson.INSTANCE.parse(json);
            if (!(root instanceof JsonArray)) {
                throw new IllegalArgumentException("_dispatchBatch 需要 JSON 数组");
            }
            JsonArray arr = (JsonArray) root;
            for (JsonElement el : arr) {
                if (!(el instanceof JsonObject)) {
                    throw new IllegalArgumentException("_dispatchBatch 每项必须是对象");
                }
                JsonObject o = (JsonObject) el;
                // 「是不是字符串原子」这层收在 PtcJson.text：JsonPrimitive.content 在 Java 侧
                // 落不到实例方法上（是扩展属性），在这里 instanceof + content() 会编译不过。
                String nm = PtcJson.INSTANCE.text(o.get("name"));
                if (nm == null) {
                    throw new IllegalArgumentException("缺少 name");
                }
                names.add(nm);
                String text = PtcJson.INSTANCE.text(o.get("argsJson"));
                payloads.add(text != null && text.length() > 0 ? text : "{}");
            }
        } catch (Exception e) {
            // 解析失败属于宿主契约错误，模型改参数就能重试，故仍走哨兵串抛成 ToolCallError。
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return JDispatch.ERR_PREFIX + errJson("_dispatchBatch", m);
        }
        // 切段：并发安全的合成一段并行，独占的各自独占一段当屏障。
        int[] seg = PtcConcurrencyPolicy.INSTANCE.segment(names);
        final int n = names.size();
        final String[] out = new String[n];
        int i = 0;
        while (i < n) {
            int j = i;
            while (j < n && seg[j] == seg[i]) j++;
            final int from = i;
            final int to = j;
            if (to - from == 1) {
                out[from] = runOne(names.get(from), payloads.get(from));
            } else {
                // 一段并发安全调用：分波并行跑，每波不超过上限，等全部结算再按原序填回 ——
                // 结果顺序必须与提交顺序一致，否则模型对不上号。
                //
                // **为什么分波而不是一次全开**：一段可能有 200 条（子调用上限），
                // 一次开 200 个线程在手机上就是 ANR。官方同样有 maxParallelSubCalls
                // 默认 10 —— 这里对齐那个默认值。
                final int cap = PtcConcurrencyPolicy.MAX_PARALLEL_SUB_CALLS;
                for (int w = from; w < to; w += cap) {
                    final int waveEnd = Math.min(w + cap, to);
                    Thread[] ts = new Thread[waveEnd - w];
                    for (int k = 0; k < ts.length; k++) {
                        final int idx = w + k;
                        ts[k] = new Thread(new Runnable() {
                            @Override public void run() {
                                out[idx] = runOne(names.get(idx), payloads.get(idx));
                            }
                        }, "ptc-par-" + idx);
                    }
                    for (Thread t : ts) t.start();
                    for (Thread t : ts) {
                        try {
                            t.join();
                        } catch (InterruptedException ie) {
                            // 恢复中断标志后继续 join 其余：漏 join 会让 out[] 留空洞，
                            // 那批结果被填成「未结算」，模型看到的是假的失败。
                            // 中断本身由上层 PtcCancellation 处理，这里不吞掉状态。
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            i = to;
        }
        StringBuilder sb = new StringBuilder();
        sb.append((char) 91);
        for (int k = 0; k < n; k++) {
            if (k > 0) sb.append((char) 44);
            sb.append(out[k] == null ? failObj("未结算") : out[k]);
        }
        return sb.append((char) 93).toString();
    }

    /** 单条派发并包成结果对象；绝不抛 —— 批量语义要求逐条成败可读。 */
    private String runOne(String name, String argsJson) {
        try {
            String v = delegate.dispatchOne(name, argsJson);
            if (v != null && v.startsWith(JDispatch.ERR_PREFIX)) {
                // 单条路径把失败编码成哨兵串；批量里要还原成 ok:false，否则模型会以为
                // 成功了却拿到一串 __PTC_ERR__ 开头的垃圾。
                return failObj(extractMessage(v.substring(JDispatch.ERR_PREFIX.length())));
            }
            StringBuilder sb = new StringBuilder();
            sb.append((char) 123);
            sb.append(str("ok", "true"));
            sb.append((char) 44);
            sb.append(str("value", v));
            sb.append((char) 125);
            return sb.toString();
        } catch (Throwable e) {
            String m = (e instanceof ToolCallException)
                ? String.valueOf(e.getMessage())
                : (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return failObj(m);
        }
    }

    /** 失败结果对象：ok=false + error。 */
    private static String failObj(String msg) {
        StringBuilder sb = new StringBuilder();
        sb.append((char) 123);
        sb.append(str("ok", "false"));
        sb.append((char) 44);
        sb.append(str("error", msg));
        sb.append((char) 125);
        return sb.toString();
    }

    /**
     * 一个 JSON 字段（key: "value"），值经 [PtcJson] 安全转义。
     *
     * key 恒为源码里的字面量（无转义风险），仍走同一函数以免两份逻辑。
     */
    private static String str(String key, String val) {
        return PtcJson.INSTANCE.str(key) + (char) 58 + PtcJson.INSTANCE.str(val);
    }

    /** 哨兵串里的 toolName + message 对象。 */
    private static String errJson(String toolName, String message) {
        StringBuilder sb = new StringBuilder();
        sb.append((char) 123);
        sb.append(str("toolName", toolName));
        sb.append((char) 44);
        sb.append(str("message", message));
        sb.append((char) 125);
        return sb.toString();
    }

    private static String extractMessage(String errJsonText) {
        try {
            JsonElement root = PtcJson.INSTANCE.parse(errJsonText);
            if (!(root instanceof JsonObject)) return errJsonText;
            String m = PtcJson.INSTANCE.text(((JsonObject) root).get("message"));
            return m != null ? m : errJsonText;
        } catch (Exception e) {
            return errJsonText;
        }
    }

}