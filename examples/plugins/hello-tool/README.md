# hello-tool —— 最小插件示例
    
    三个文件就能让宿主多出两个工具：
    
    ```
    hello-tool/
      package.json          # 包名 / 版本 / license / dsh.bundle.patch
      cordis.patch.yml      # 模块清单（dsh 原生格式，宿主只读 id 与 name）
      plugins/hello-tool.json  # 能力声明：这个模块贡献哪些工具、怎么执行
      scripts/greet.sh      # 工具的真实实现（bash）
    ```
    
    ## 安装
    
    把整个目录拷进应用私有目录：
    
    ```
    /data/data/com.mcp/files/plugins/hello-tool/
    ```
    
    然后让模型调用 `reload_plugins`（或重启 App）。之后 `hello_greet` / `hello_about`
    就会出现在工具列表里，可以在「工具」页开关。
    
    ## 三种执行方式
    
    | impl.kind | 含义 | 走哪条通道 |
    |---|---|---|
    | `script` | 脚本（bash / sh / python3 / node） | PRoot 里的 bash，与技能脚本同一条通道 |
    | `mcp` | 转发到 MCP 服务器上的工具 | mcp-bridge 的 McpClient |
    | `static` | 直接回一段文本 | 无外部依赖，`{param}` 会被替换 |
    
    ## 参数约定
    
    - `parameters` 与 dsh 的 ParameterSchemaSpec 完全一致（type / required / description / enum）；
    - **未写 `required` 即为可选**（dsh 语义），宿主会自动转换成自己的必填模型；
    - 脚本模式下参数按声明顺序作为位置参数传入，字符串会被安全转义。
    