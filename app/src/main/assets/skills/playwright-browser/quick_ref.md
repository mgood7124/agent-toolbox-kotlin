# playwright-browser 快速参考

## 工具一览

```
skill_playwright_browser_open        url [wait_until] [timeout_ms] [text] [max_chars]
skill_playwright_browser_screenshot  url [output] [selector] [full_page] [width] [height]
skill_playwright_browser_extract     url [selector] [format] [max_chars]
skill_playwright_browser_eval        url js [timeout_ms]
skill_playwright_browser_pdf         url [output] [format] [landscape]
skill_playwright_browser_interact    url steps [screenshot] [timeout_ms]
```

## 最常用

```
# 打开并看标题
skill_playwright_browser_open url=https://example.com

# 截图到相册下载目录
skill_playwright_browser_screenshot url=https://example.com

# 提取正文 Markdown
skill_playwright_browser_extract url=https://example.com

# 取页面数据
skill_playwright_browser_eval url=https://example.com js="document.title"
```

## 环境要点

- 运行在 Debian PRoot ARM64，Chromium 153
- 脚本内置单进程参数（PRoot 必需）
- 每次调用独立启浏览器，约 2–4 秒
- 输出均为单行 JSON
- 文件默认存 `/sdcard/Download`
