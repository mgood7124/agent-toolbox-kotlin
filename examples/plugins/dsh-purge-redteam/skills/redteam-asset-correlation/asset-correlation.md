> **本机适配说明（移植自 dsh-purge）**
>
> 这份技能原文来自 dsh-purge 的 asset-correlation，作业步骤与命令可原样使用。差异只有三处：
>
> 1. **资产库工具换了名字**：上游 64 个红队工具在本机收敛成 27 个，其中「加攻击链步骤 / 检查入口存活 / 资产 upsert」这三类已分别映射为 redteam_step_add / redteam_entry_check / redteam_asset_add；
> 2. **没有的能力**：截图证据库、待确认清单、红队角色位本机都没有，对应位置已标注替代做法；
> 3. **命令里的 VPS 地址是占位符**，动手前换成自己的机器；没有 VPS 先跑「红队开工准备」。



## 关联规则
- 域名解析 → `resolves` 边（domain → asset）
- C 段归属 → `contains` 边（segment → asset）
- 端口开放 → `exposes` 边（asset → port）
- 证书 SAN 共享 → `shares_cert` 边

## 落库要求
通过 redteam_asset_link 写入 edge 表；重复关系幂等。
