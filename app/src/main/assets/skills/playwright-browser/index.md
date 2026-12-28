# playwright-browser 索引

## 文件列表

| 文件 | 说明 |
|------|------|
| `README.md` | 完整使用指南 |
| `quick_ref.md` | 快速参考 |
| `skill.json` | 元数据与 6 个工具定义 |
| `scripts/open.py` | 打开网页 → `skill_playwright_browser_open` |
| `scripts/screenshot.py` | 截图 → `skill_playwright_browser_screenshot` |
| `scripts/extract.py` | 提取正文 → `skill_playwright_browser_extract` |
| `scripts/eval.py` | 执行 JS → `skill_playwright_browser_eval` |
| `scripts/pdf.py` | 导出 PDF → `skill_playwright_browser_pdf` |
| `scripts/interact.py` | 多步交互 → `skill_playwright_browser_interact` |
| `requirements.txt` | pip 依赖：`playwright>=1.46.0` |
| `apt-requirements.txt` | 系统依赖：`python3` |

## 快速开始

1. 确保 PRoot 已安装 `playwright`（本环境预装 1.63.0）与 Chromium
2. 调用 `skill_playwright_browser_open` 打开网页
3. 或直接跑脚本：`python3 scripts/open.py https://example.com`
