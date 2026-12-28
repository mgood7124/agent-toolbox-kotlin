package com.mcp.apifwd

/**
 * 工具调用输出格式指南（随 tools 声明一起下发）。
 *
 * 本机后端没有原生 function calling —— 模型只能在正文里手写调用。
 * 指南规定**唯一**合法形态：一个裸 JSON 对象 `{"name":..., "arguments":{...}}`。
 *
 * ## 为什么文案要写得这么啰嗦
 * 真实现场（/v1 网关，DeepSeek 逆向，长会话）统计到的坏法至少有六种，全部来自
 * 「模型在两种心智模型之间摇摆」：它训练时见过 OpenAI 的 tool_calls JSON，也见过
 * 各种 XML 协议，于是每轮都可能换一种写法 ——
 *   1. DSML 标签漏 `</`；
 *   2. 文末三层闭合逐级丢字；
 *   3. 参数整体包进 `arguments` 再套一层；
 *   4. `arguments` 值尾部粘上下一个键；
 *   5. `arguments` 值多一个 `}`；
 *   6. 整条回复写成 `<{...}>`（外面套尖括号）。
 * 解析器每加一条兜底，模型就换一种写法。兜底接不完，真正的解法是把歧义消掉：
 * 明确「只输出一个 JSON 对象、不要任何外壳」，并把六种坏法作为反例写进去
 * （模型对反例的敏感度显著高于正面描述）。
 *
 * 放在 apifwd 包而不是 OpenAICompatEndpoint：绑定模式的注入点
 * （renderOpenAiIncremental）也在这里，指南必须与「谁注入它」同包，
 * 否则两端各存一份文案，改一处漏一处（§1.2 单一事实源）。
 */
internal val TOOL_CALL_OUTPUT_GUIDE: String = """
## 如何调用工具

需要调用工具时，**只输出一个 JSON 对象**——不要任何外壳、标签、围栏或说明文字：

{"name": "工具名", "arguments": {"参数名": 值}}

示例（调用 run_code）：

{"name": "run_code", "arguments": {"code": "return 1 + 1;", "description": "计算一加一"}}

规则：
- `name` 必须是工具清单里的名字，不能编造；
- `arguments` 是**平铺的参数对象**：每个参数是它的一个键，键名与 parameters 一致；
- 字符串值按 JSON 规则转义（换行写成 \\n）；
- 一次要调多个工具就输出对象数组：`[{"name":...},{"name":...}]`；
- 不需要调用工具时，正常用自然语言回答，不要输出任何 JSON 对象。

## 反例（以下写法一律错误，网关会丢弃整条回复）

❌ 外面套尖括号：
   `<{"name": "run_code", "arguments": {...}}>`
❌ 外面套代码围栏：
   ```json
   {"name": "run_code", "arguments": {...}}
   ```
❌ 把参数再包一层 arguments（arguments 里又出现 arguments）：
   `{"name": "run_code", "arguments": {"arguments": {"code": ...}}}`
❌ JSON 后面多写一个闭括号：
   `{"name": "run_code", "arguments": {"code": ...}}}`
❌ 参数值里粘上下一个键（`code` 的值里出现 `", "description":`）：
   每个参数各自闭合，不要把一个键写进另一个参数的值里。
❌ 使用 XML / DSML 标签（`invoke`、`parameter`、双竖线定界符、`<<<` / `>>>` 定界块）。

## 硬性约束（违反将导致调用失败）

- **禁止**输出任何 XML / DSML 标签；
- **禁止**把调用包在代码围栏（三反引号）里；
- **禁止**在 JSON 对象之外附加解释、标题或前缀；
- **禁止**用尖括号包裹整个 JSON 对象。

只输出 JSON 对象本身，别的一律不要。
""".trimIndent()
