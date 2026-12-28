# browser-use 快速参考
    
    ## 最短流程
    1. `skill_browser_use_open url=...`          → page_info
    2. `skill_browser_use_ax_tree role=button`   → 看有哪些可点
    3. `skill_browser_use_click target="发送"`    → 按可见文本点
    4. `skill_browser_use_screenshot`            → 存到 Work/ 看结果
    
    ## exec 常用片段
    ```python
    new_tab("https://example.com"); wait_for_load(); print(page_info())
    js("document.title")
    cdp("Accessibility.getFullAXTree")["nodes"][:3]
    capture_screenshot()
    list_tabs(); switch_tab("example.com"); close_tab("example.com")
    ```
    
    ## 排障
    - `/tmp/bu-cdp.log`：Chromium 启动与崩溃日志
    - CDP 探活：`python3 -c "import urllib.request;print(urllib.request.urlopen('http://127.0.0.1:9333/json/version').read()[:80])"`
    - 起不来就再跑 `skill_browser_use_ensure`
    