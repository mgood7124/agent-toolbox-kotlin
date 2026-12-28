# browser-use（Android / PRoot 实测可用版）
    
    把 [browser-use](https://github.com/browser-use/browser-use) **1.0.8rc1** 跑在这台 Android 设备上：
    ARM64 + Debian PRoot + Playwright Chromium + 原生 CDP。
    
    ## PRoot 上的四个坑（已固化进 scripts/_common.py）
    
    | 坑 | 现象 | 处理 |
    |---|---|---|
    | 外部存储不支持 symlink | `uv venv` 报 `Function not implemented (os error 38)` | venv 建在应用私有目录 |
    | Chromium 自带 sandbox 崩 | `sandbox_linux.cc:617 Check failed: Permission denied` | 手动 `--no-sandbox` 启动，不让 harness 自启 |
    | harness 自启的 Chromium 连不上 | `CDP WS handshake failed: Connect call failed` | `BU_CDP_URL=http://127.0.0.1:9333` 接已起步的浏览器 |
    | `--retries` 不是 uv 参数 | `unexpected argument` | 只给 `uv pip install --no-cache -i https://pypi.org/simple` |
    
    ## 前置条件（本机已就绪）
    
    - venv：`/data/user/0/com.mcp/files/browser-use-venv`（Python 3.13.5）
    - CLI：`.../browser-use-venv/bin/browser-use` → `browser-use 1.0.8rc1 (browser-harness 0.1.13)`
    - Chromium：`/root/.cache/ms-playwright/chromium-1255/chrome-linux-arm64/chrome`
    - 仓库：`/storage/emulated/0/Work/browser-use`
    
    重建：
    
    ```bash
    pip3 install --break-system-packages -i https://pypi.org/simple uv
    python3 -m venv /data/user/0/com.mcp/files/browser-use-venv
    . /data/user/0/com.mcp/files/browser-use-venv/bin/activate
    cd /storage/emulated/0/Work/browser-use && uv pip install --no-cache -i https://pypi.org/simple -e .
    browser-use install     # 拉 Playwright 的 arm64 Chromium（约 300MB）
    ```
    
    ## 工具一览
    
    | 工具 | 用途 |
    |---|---|
    | `skill_browser_use_ensure` | 幂等确保浏览器就绪 |
    | `skill_browser_use_open` | 打开网址并等加载 |
    | `skill_browser_use_page_info` | URL/标题/视口/滚动位置/标签列表 |
    | `skill_browser_use_ax_tree` | 无障碍树定位（首选） |
    | `skill_browser_use_click` | CSS 或可见文本 → 点击 |
    | `skill_browser_use_type` | 写输入框 + 回车 + 回读验证 |
    | `skill_browser_use_search` | 真实浏览器网页搜索 |
    | `skill_browser_use_screenshot` | 截图到 `/storage/emulated/0/Work/` |
    | `skill_browser_use_tabs` | 标签 list/new/switch/close |
    | `skill_browser_use_exec` | 直接跑 browser-use CLI Python |
    
    ## 使用约定（对齐上游 SKILL.md）
    
    - 每任务先 `open` 一次，之后**复用同一标签**，不要每步 `new_tab`。
    - 找元素优先 `ax_tree`，命中后用 `click` 按文本点；坐标点击在 CDP 层穿透 iframe/shadow。
    - 拿数据用 `exec` 里的 `js(...)`；看界面用 `screenshot`。
    - 登录墙 / 验证码：停下来问用户，别反复重试。
    
    ## 关于「看画面」
    
    本技能跑的是 headless Chromium（PRoot 无显示环境）。要在 App 内嵌浏览器里看到现场，两条路：
    
    1. `skill_browser_use_screenshot` 存图直接看；
    2. 用截图页面的 URL 在 App 内嵌浏览器里打开同一地址（两条通道独立，登录态不共享）。
    