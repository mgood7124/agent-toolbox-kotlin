> **本机适配说明（移植自 dsh-purge）**
>
> 这份技能原文来自 dsh-purge 的 passive-recon，作业步骤与命令可原样使用。差异只有三处：
>
> 1. **资产库工具换了名字**：上游 64 个红队工具在本机收敛成 27 个，其中「加攻击链步骤 / 检查入口存活 / 资产 upsert」这三类已分别映射为 redteam_step_add / redteam_entry_check / redteam_asset_add；
> 2. **没有的能力**：截图证据库、待确认清单、红队角色位本机都没有，对应位置已标注替代做法；
> 3. **命令里的 VPS 地址是占位符**，动手前换成自己的机器；没有 VPS 先跑「红队开工准备」。



## 数据源
- 证书透明日志（crt.sh）：`curl -s "https://crt.sh/?q=%25.<domain>&output=json" | jq -r '.[].name_value' | sort -u`
- DNS 记录：`dig +short <domain> A/AAAA/MX/TXT/NS`
- whois：注册人、网段、ASN
- 搜索引擎与代码托管平台：泄露的子域、密钥、内部地址
- 公开端口测绘数据（Shodan/Censys/FOFA 等，需授权 API）

## 落库要求
每条发现调用 redteam_asset_add，provenance 固定为 `passive`，tool 记录具体数据源。
