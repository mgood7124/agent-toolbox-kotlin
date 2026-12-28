# playwright-browser — 无头浏览器自动化

基于 **Playwright (Python, Chromium)** 的无头浏览器技能，运行在 Debian PRoot (ARM64)。
每个脚本独立启动浏览器、执行任务、关闭，stdout 返回 JSON 结果。

---

## 环境适配说明（重要）

本环境的 PRoot 有几点限制，脚本已内部处理，**你无需关心**：

1. **必须单进程模式**：标准多进程 Chromium 在 PRoot 里 `new_page()` 会卡死，
   所有脚本都以 `--single-process --no-zygote --no-sandbox --disable-dev-shm-usage` 启动。
2. **每次调用独立起浏览器**：启动开销约 2–4 秒。需要反复操作同一页面时，
   用 `interact` 把多步合并到一次调用里，比反复调用更高效。
3. **`inner_text` 可能超时**：单进程无头下元素可见性判定受限，
   取文本优先用 `extract`（走 `innerText` 的 evaluate 通道）或 `eval`。

---

## 提供的工具

| 工具 | 说明 |
|------|------|
| `skill_playwright_browser_open` | 打开 URL，返回标题/最终URL/状态码，可选返回正文 |
| `skill_playwright_browser_screenshot` | 页面或元素截图，存 PNG |
| `skill_playwright_browser_extract` | 提取正文为 Markdown / 纯文本 / HTML |
| `skill_playwright_browser_eval` | 打开页面并执行 JS 表达式 |
| `skill_playwright_browser_pdf` | 导出页面为 PDF |
| `skill_playwright_browser_interact` | 按步骤执行点击/输入/等待/跳转/截图 |

---

## 用法示例

### 1. 打开网页
```
skill_playwright_browser_open url=https://example.com
skill_playwright_browser_open url=https://example.com text=true max_chars=500
```

### 2. 截图
```
skill_playwright_browser_screenshot url=https://example.com
skill_playwright_browser_screenshot url=https://example.com selector=.main full_page=false
skill_playwright_browser_screenshot url=https://example.com output=/sdcard/Download/x.png
```

### 3. 提取正文
```
skill_playwright_browser_extract url=https://example.com
skill_playwright_browser_extract url=https://example.com format=text selector=article max_chars=5000
```

### 4. 执行 JS
```
skill_playwright_browser_eval url=https://example.com js="document.title"
skill_playwright_browser_eval url=https://example.com js="document.querySelectorAll('a').length"
```

### 5. 导出 PDF
```
skill_playwright_browser_pdf url=https://example.com
skill_playwright_browser_pdf url=https://example.com format=A4 landscape=true
```

### 6. 多步交互
`steps` 是 JSON 数组字符串：
```
skill_playwright_browser_interact url=https://example.com steps='[
  {"action":"fill","selector":"#search","value":"hello"},
  {"action":"click","selector":"button.submit"},
  {"action":"wait_for","selector":".results"},
  {"action":"screenshot","output":"/sdcard/Download/r.png"}
]'
```

支持的 step action：

| action | 字段 | 说明 |
|--------|------|------|
| `click` | selector | 点击元素 |
| `fill` | selector, value | 填入文本 |
| `select` | selector, value | 下拉框选择 |
| `hover` | selector | 悬停 |
| `press` | selector, value | 按键（默认 Enter） |
| `wait` | ms | 固定等待毫秒 |
| `wait_for` | selector | 等待元素出现 |
| `goto` | url, wait_until | 跳转 |
| `screenshot` | output, full_page | 截图 |

---

## 输出格式

所有脚本输出**单行 JSON**：

成功：
```json
{"ok": true, "title": "...", "url": "...", "status": 200}
```

失败：
```json
{"error": "..."}
```

---

## 参数传递规则

skill 参数**按 skill.json 里 params 声明顺序**作为位置参数传给脚本。
布尔用 `true`/`false` 或 `1`/`0`；留空表示用默认值。

---

## 常见问题

**Q: 报 `Executable doesn't exist`？**
浏览器二进制未安装。本环境已预装（`~/.cache/ms-playwright/chromium-1243`）。

**Q: 报 `TimeoutError ... waiting for locator`？**
元素不可见或不存在。单进程无头下可见性判定保守，改用 `eval` + CSS 选择器取数据。

**Q: 截图/PDF 存哪？**
不传 `output` 时自动存到 `/sdcard/Download`（可写时），文件名带时间戳。

**Q: 想抓动态页面？**
用 `interact` 加 `{"action":"wait","ms":3000}` 或 `{"action":"wait_for","selector":".loaded"}`。
