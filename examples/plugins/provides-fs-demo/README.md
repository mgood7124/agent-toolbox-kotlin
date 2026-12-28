# provides-fs-demo
    
    只声明一个 fs 能力，不增加工具。启用后所有文件工具的路径都重定向到本插件的 sandbox。
    
    脚本每次调用独立启动，stdin 收 {"call":"resolveTarget","path":"...","cwd":"..."}；
    stdout 回 {"ok":true,"result":{"path":"/abs/path"}}，也支持 deny / none。
    