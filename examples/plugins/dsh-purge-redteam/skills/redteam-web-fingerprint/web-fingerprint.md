> **本机适配说明（移植自 dsh-purge）**
>
> 这份技能原文来自 dsh-purge 的 web-fingerprint，作业步骤与命令可原样使用。差异只有三处：
>
> 1. **资产库工具换了名字**：上游 64 个红队工具在本机收敛成 27 个，其中「加攻击链步骤 / 检查入口存活 / 资产 upsert」这三类已分别映射为 redteam_step_add / redteam_entry_check / redteam_asset_add；
> 2. **没有的能力**：截图证据库、待确认清单、红队角色位本机都没有，对应位置已标注替代做法；
> 3. **命令里的 VPS 地址是占位符**，动手前换成自己的机器；没有 VPS 先跑「红队开工准备」。



## 方法
1. 响应头：`Server`、`X-Powered-By`、`Set-Cookie` 特征。
2. 页面特征：favicon 哈希、静态资源路径、报错页、robots.txt。
3. 主动探测：nuclei 技术识别模板 `nuclei -u <url> -tags tech`；HTTP 存活与技术栈汇总用 `~/.local/bin/pd-httpx -l urls.txt -tech-detect -title -status-code -web-server`（**ProjectDiscovery 版必须用 pd-httpx，`/usr/bin/httpx` 是 Python 库的 CLI**）。
4. 大网段批量指纹用技能 `gogo-intranet`（`gogo -i <cidr> -p top2 -v --af`，主动指纹要加 `-v`）。
5. 版本比对：从指纹推断产品与版本，为漏洞检测做准备。

## 落库要求
写入 fingerprint 表：category（框架/中间件/CMS/组件）、vendor、product、version、evidence。
