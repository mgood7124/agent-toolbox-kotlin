"""工具实现与分发（dsh-purge 红队资产库插件）。

一张表定义所有工具（名字 / 参数 / 说明），能力声明 JSON 由它生成 ——
保证「模型看到的 schema」与「脚本按位置收到的参数」永远同源，不会漂移。
"""

import json
import os
import re
import socket
import sys

import rt_core as C


# ─────────────────────────────────────────────────────────── 参数类型速记
# s=字符串  i=整数  n=数字  b=布尔  a=数组(JSON)  o=对象(JSON)

TOOLS = {}


def tool(name, desc, params):
    """注册一个工具。params 是 [(名字, 类型, 是否必填, 说明), ...]，顺序即脚本收到参数的顺序。"""
    TOOLS[name] = {"desc": desc, "params": params}


def _p(name, typ="s", req=False, desc=""):
    return (name, typ, req, desc)


# ─────────────────────────────────────────────────────────── 工具定义表

tool("redteam_preflight", "红队前置自检：确认运行环境、数据库位置、当前靶标。开工第一步先跑它。", [
    _p("engagement", "s", False, "靶标 id；省略则用最近一次打开的那个"),
])
tool("redteam_engagement_open", "打开/创建一次演练靶标（engagement）。之后所有写入都挂在它下面。", [
    _p("name", "s", True, "靶标名称，如 某某单位攻防演练"),
    _p("scope", "s", False, "授权范围：域名、C 段、单位名，写清楚便于后续判定越界"),
    _p("note", "s", False, "备注"),
    _p("engagement", "s", False, "自定义靶标 id；省略自动生成"),
])
tool("redteam_engagement_list", "列出本机所有靶标及其资产/得分概况。", [
    _p("limit", "i", False, "最多返回几条，默认 20"),
])
tool("redteam_asset_add", "把一个资产及其端口/服务/指纹写入资产库（幂等 upsert，重复采集不覆盖发现时间）。每条发现必须标 provenance：被动填 passive，主动探测填 active，并填 tool。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("ip", "s", True, "资产 IP"),
    _p("provenance", "s", True, "passive 被动 / active 主动"),
    _p("tool", "s", False, "数据源或工具名，如 crt.sh / nmap / fscan"),
    _p("state", "s", False, "live / dead / unknown，默认 unknown"),
    _p("primary_name", "s", False, "主域名/主机名"),
    _p("names", "a", False, "关联域名数组，元素 {name, kind}，kind 取 domain|hostname|cert_cn"),
    _p("ports", "a", False, "端口数组，元素 {port, proto, service, product, version, banner, url, title, fingerprints[]}"),
    _p("first_seen", "s", False, "数据源报告的首次出现时间（ISO）"),
])
tool("redteam_asset_query", "按关键字/端口/测试状态查资产（含端口与服务）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("keyword", "s", False, "IP/域名/标题/服务的模糊匹配"),
    _p("port", "i", False, "只看某个端口"),
    _p("test_status", "s", False, "untested / testing / done / abandoned"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])
tool("redteam_asset_test", "回写资产的测试状态与进展（谁扫过、测到哪、有没有被封）。不写状态，后面的人一定重复扫。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("ip", "s", True, "资产 IP"),
    _p("status", "s", False, "untested / testing / done / abandoned"),
    _p("notes", "s", False, "卡点或结论（追加式，不覆盖历史）"),
    _p("surface", "s", False, "已发现的攻击面（后台地址、接口文档、上传点等）"),
    _p("blocked", "b", False, "本次是否被封禁"),
])
tool("redteam_asset_stats", "资产统计：段/资产/端口/漏洞/凭据/入口的数量分布。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_vuln_add", "登记一个漏洞（必须带证据；无证据的只当线索，不能用于计分）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("target", "s", True, "受影响目标，带端口或完整 URL"),
    _p("title", "s", True, "漏洞名称，如 Redis 未授权访问"),
    _p("severity", "s", False, "critical / high / medium / low / info"),
    _p("cve", "s", False, "CVE 编号"),
    _p("evidence", "s", False, "关键回显或复现步骤"),
    _p("gained", "s", False, "由此拿到了什么（权限/数据）"),
])
tool("redteam_vuln_query", "查漏洞库。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("keyword", "s", False, "名称/CVE/目标模糊匹配"),
    _p("severity", "s", False, "按危险级别过滤"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])
tool("redteam_credential_add", "登记一条凭据（账号口令、哈希、AK/SK、密钥）。同 host+账号+类型幂等更新。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("host", "s", True, "主机或 URL"),
    _p("username", "s", True, "账号"),
    _p("secret_type", "s", False, "password / hash / key / token / ak-sk，默认 password"),
    _p("secret_value", "s", False, "口令或密钥原文"),
    _p("privilege", "s", False, "admin / user / unknown，默认 unknown"),
    _p("source", "s", False, "来源：配置泄露 / 弱口令爆破 / 凭据转储 / 数据库导出 …"),
    _p("note", "s", False, "用途、限制条件（如仅内网可用）"),
])
tool("redteam_credential_list", "查凭据库（含口令原文，便于随时复用）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("host", "s", False, "按主机过滤"),
    _p("limit", "i", False, "最多返回几条，默认 100"),
])
tool("redteam_access_add", "登记一次成功的访问会话（横向移动的起点）。只有实测登录成功才算。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("host", "s", True, "主机或 URL"),
    _p("username", "s", False, "使用的账号"),
    _p("method", "s", False, "web-login / ssh / rdp / smb / wmi / pth / kerberos / db …"),
    _p("privilege", "s", False, "admin / user / root / system"),
    _p("session_ref", "s", False, "会话标识（cookie/会话文件/命令片段）"),
    _p("note", "s", False, "备注"),
])
tool("redteam_access_list", "查已拿到的访问会话。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("host", "s", False, "按主机过滤"),
    _p("limit", "i", False, "最多返回几条，默认 100"),
])
tool("redteam_webshell_add", "登记一个已上线的 WebShell（随时可复用，避免打到最后忘了还有一个）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("url", "s", True, "WebShell 完整 URL"),
    _p("shell_type", "s", False, "php / jsp / aspx / behinder / godzilla …"),
    _p("pass_key", "s", False, "连接密码或密钥"),
    _p("privilege", "s", False, "当前权限级别"),
    _p("note", "s", False, "免杀方式、可用功能等"),
])
tool("redteam_tunnel_add", "登记一条内网隧道（suo5 / socks5 / ssh -R / frp 等）。entry_kind 必须写清目标侧那一端，自己的 VPS 上开的代理不算隧道。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("kind", "s", True, "socks5 / http / ssh -R / frp / suo5 …"),
    _p("listen", "s", False, "本地监听地址，如 127.0.0.1:1080"),
    _p("entry", "s", False, "入口（WebShell 地址或目标侧客户端位置）"),
    _p("reach", "s", False, "可达网段，如 10.0.0.0/24"),
    _p("entry_kind", "s", False, "target-outbound / target-http / target-agent / self-only"),
    _p("command", "s", False, "建隧道的命令原文"),
    _p("note", "s", False, "备注"),
])
tool("redteam_entry_list", "列出所有 WebShell 与隧道（一次性看手上还有什么牌）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_entry_check", "实测一个入口是否还活着：对监听地址做 TCP 连通检测。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("target", "s", True, "要检测的地址，如 127.0.0.1:1080 或 http://x/y.jsp"),
    _p("kind", "s", False, "tunnel / webshell，默认 tunnel"),
])
tool("redteam_http_evidence_add", "存一份原始 HTTP 请求/响应证据（可直接粘进 Burp/Yakit 复现）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("url", "s", True, "请求 URL"),
    _p("method", "s", False, "GET / POST …"),
    _p("status", "i", False, "响应状态码"),
    _p("request", "s", False, "原始请求报文"),
    _p("response", "s", False, "原始响应报文或关键片段"),
    _p("label", "s", False, "证据标签，如 未授权访问-用户列表"),
    _p("note", "s", False, "备注"),
])
tool("redteam_step_add", "记录攻击链的一个步骤（报告里的「怎么做到的」全靠它）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("stage", "s", True, "阶段：recon / internet / boundary / internal / target"),
    _p("title", "s", True, "这一步做了什么"),
    _p("detail", "s", False, "细节说明"),
    _p("tool", "s", False, "用的工具或命令原文"),
    _p("result", "s", False, "回显摘要或结果"),
    _p("evidence_ref", "s", False, "证据文件/HTTP 证据引用"),
])
tool("redteam_asset_link", "建立两个实体之间的关系（域名↔IP、主机↔C段、凭据↔服务…），用于资产图谱与攻击链回溯。重复关系幂等。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("src_kind", "s", True, "起点类型：asset / name / domain / host"),
    _p("src_id", "s", True, "起点标识（IP、域名或资产 id）"),
    _p("dst_kind", "s", True, "终点类型，同上"),
    _p("dst_id", "s", True, "终点标识"),
    _p("relation", "s", True, "关系：resolves_to / cname / hosts / belongs_to / uses …"),
    _p("note", "s", False, "备注"),
])
tool("redteam_score_list", "读计分板：25 条得分点、每条已得/上限/还能拿多少。记分前必须先读它拿准确 code 与分值。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("only_hit", "b", False, "只看已有命中的条目"),
])
tool("redteam_score_hit", "记一条得分。point_code 用 redteam_score_list 返回的实际 code，别凭记忆写。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("point_code", "s", True, "得分点 code"),
    _p("target", "s", False, "对应资产，带端口或完整 URL（决定按服务去重）"),
    _p("evidence", "s", False, "证据：怎么拿到的、回显要点"),
    _p("points", "i", False, "本次实际分值；省略用得分点默认分（档位不同时按说明调整）"),
    _p("multiplier", "n", False, "倍率：G5 数据规模 ×2，G6 IPv6 ×3，默认 1"),
    _p("self_created", "b", False, "账号是否自己注册的（自己造的账号不算拿到权限）"),
    _p("note", "s", False, "备注"),
])
tool("redteam_score_report", "计分汇总：按类别分组的总分、封顶情况、去重说明。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_poc_search", "在本机 POC 知识库里搜（按 CVE / 组件 / 版本 / 正文关键字）。", [
    _p("query", "s", True, "关键字"),
    _p("limit", "i", False, "最多返回几条，默认 10"),
])
tool("redteam_poc_add", "把验证有效的 POC/EXP 回填知识库（脱敏后再存）。", [
    _p("title", "s", True, "标题"),
    _p("content", "s", True, "POC 正文或命令"),
    _p("cve", "s", False, "CVE 编号"),
    _p("component", "s", False, "受影响组件"),
    _p("versions", "s", False, "受影响版本"),
    _p("tags", "s", False, "标签，逗号分隔"),
])
tool("redteam_poc_get", "取一条 POC 全文。", [
    _p("id", "i", True, "POC id"),
])
tool("redteam_report", "生成靶标战报：总分、得分明细、资产统计、攻击链、凭据与入口清单。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])

# ───────────────────────────────── 会话绑定 / 槽位（对齐上游 session_* / agent_slot）
tool("redteam_session_bind", "把一个已存在的靶标绑定到当前会话（多会话并行时用：每个会话绑自己的靶标，互不串写）。可用靶标 id 或单位名称，省略则列出可绑定的靶标。", [
    _p("engagement", "s", False, "靶标 id 或单位名称；省略只列出候选"),
])
tool("redteam_session_info", "查看当前会话绑定的是哪个靶标（会话 id、父会话、绑定来源）。多会话同时开工时先跑它确认没串到别人的靶标。", [])
tool("redteam_session_check", "检查当前会话的绑定是否可用：靶标存在，且与传入的 engagement 一致（防串写）。", [
    _p("engagement", "s", False, "期望的靶标；给了就校验是否与绑定一致"),
])
tool("redteam_sessions", "列出本机所有会话的靶标绑定（排查串写用）。", [])
tool("redteam_agent_slot", "执行智能体的并发闸门：同一靶标最多同时 3 个在跑。status 查看 / acquire 占用 / release 释放。", [
    _p("action", "s", True, "status 查看 / acquire 占用 / release 释放"),
    _p("label", "s", False, "acquire 时的任务标签，例如「信息收集：主域与 C 段」"),
    _p("key", "s", False, "release 时指定要释放的键（省略则释放最早的一个）"),
])

# ───────────────────────────────── 资产 / 漏洞 / 凭据补充
tool("redteam_asset_get", "取一台资产的完整画像：端口、服务、指纹、域名、关联漏洞/凭据/入口。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("ip", "s", False, "资产 IP（与 id 二选一）"),
    _p("id", "i", False, "资产 id"),
])
tool("redteam_asset_graph", "资产关系图：列出资产之间、资产与漏洞/入口之间的边。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("limit", "i", False, "最多返回几条，默认 200"),
])
tool("redteam_asset_assess", "给资产打测试结论（已完成/放弃/待测），并记备注。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("ip", "s", True, "资产 IP 或 id"),
    _p("status", "s", True, "untested / testing / done / abandoned"),
    _p("note", "s", False, "结论说明"),
])
tool("redteam_asset_timeline", "资产时间线：首见/末见、端口变化、漏洞与证据的先后顺序。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("ip", "s", True, "资产 IP 或 id"),
])
tool("redteam_vuln_update", "更新一条漏洞记录（状态/严重度/补充证据）。", [
    _p("id", "i", True, "漏洞 id"),
    _p("status", "s", False, "open / exploited / verified / fixed / false_positive"),
    _p("severity", "s", False, "critical / high / medium / low / info"),
    _p("evidence", "s", False, "补充证据（会追加，不覆盖）"),
    _p("gained", "s", False, "这条漏洞带来了什么（如「拿到 www 的 shell」）"),
])
tool("redteam_credential_by_host", "按主机查全部凭据与可用于登录的访问会话（排查某台机器还有什么能用）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("host", "s", False, "主机名或 IP；省略列出全部"),
])

# ───────────────────────────────── 证据链
tool("redteam_evidence_record", "记录一条可验证断言：操作 + 参数 + 结果 + 置信度 + 权威来源。参数与结果各算稳定哈希，重复记同一条会被认出来。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("operation", "s", True, "操作名，如 nmap_scan / webshell_established / sql_injection_confirmed"),
    _p("parameters", "s", False, "调用参数（JSON 对象文本）"),
    _p("result", "s", True, "规范化结果（JSON 对象文本）"),
    _p("confidence", "s", False, "claimed / observed / derived / inferred，默认 inferred"),
    _p("authority", "s", False, "tool-output / database-record / screenshot / request-replay / subagent-report / operator-input"),
    _p("limitations", "s", False, "已知局限（数组 JSON 文本）"),
    _p("note", "s", False, "备注"),
])
tool("redteam_evidence_verify", "把一条证据标成已复核（或复核失败），记录复核人与结论。", [
    _p("ev_id", "s", True, "证据编号"),
    _p("ok", "b", False, "复核是否通过，默认 true"),
    _p("note", "s", False, "复核结论"),
])
tool("redteam_evidence_upgrade", "用一条新证据覆盖旧结论（升级置信度或纠正错误）。旧记录保留并标 superseded。", [
    _p("ev_id", "s", True, "被覆盖的证据编号"),
    _p("result", "s", True, "新的规范化结果（JSON 对象文本）"),
    _p("confidence", "s", False, "claimed / observed / derived / inferred"),
    _p("note", "s", False, "为什么覆盖"),
])
tool("redteam_evidence_list", "列证据（可按置信度、是否复核过滤）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("confidence", "s", False, "按置信度过滤"),
    _p("verified_only", "b", False, "只看已复核的"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])
tool("redteam_unverified_count", "统计还没复核的证据条数（报告里「证据充分性」的判据）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])

# ───────────────────────────────── 攻击链 / 攻击文件 / 路径
tool("redteam_attack_path", "从已拿下的资产出发，沿关系边推出可达的下一跳（攻击路径推演）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("cidr", "s", False, "只看某个网段"),
    _p("maxNodes", "i", False, "最多推几跳，默认 400"),
])
tool("redteam_chain", "把攻击步骤按顺序排成一条时间线，标出每一跳靠什么凭证/入口。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_chain_add", "往攻击时间线里追加一步（阶段、标题、详情、关联漏洞/资产）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("stage", "s", True, "阶段，如 recon / initial-access / lateral / exfil"),
    _p("title", "s", True, "这一步做了什么"),
    _p("detail", "s", False, "细节或回显要点"),
    _p("asset_id", "i", False, "关联资产 id"),
    _p("vuln_id", "i", False, "关联漏洞 id"),
    _p("tool", "s", False, "用的工具"),
    _p("result", "s", False, "结果"),
])
tool("redteam_attack_chain", "攻击链总览：从哪个入口进来、经过哪些机器、最终拿到什么。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_attack_file_add", "登记一个落地物（木马、脚本、报告附件），按目标归组。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("target", "s", True, "落地目标（主机名 / IP / URL）"),
    _p("name", "s", True, "文件名"),
    _p("path", "s", True, "本机路径"),
    _p("kind", "s", False, "类型，如 webshell / script / payload / report"),
    _p("description", "s", False, "说明"),
    _p("evidence", "s", False, "证据"),
])
tool("redteam_attack_file_list", "列落地物（可按目标过滤）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("target", "s", False, "只看某个目标"),
])
tool("redteam_report_targets", "列出报告要覆盖的目标清单（按目标分组统计资产、漏洞、入口数）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])

# ───────────────────────────────── POC 知识库补充
tool("redteam_poc_list", "列 POC 知识库条目（默认不返回正文，正文用 poc_get）。", [
    _p("kind", "s", False, "poc / exp / script / template / payload"),
    _p("category", "s", False, "rce / sqli / deserialization …"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])
tool("redteam_poc_update", "更新一条 POC（改正文、标验证状态、补来源）。", [
    _p("id", "i", True, "POC id"),
    _p("content", "s", False, "新正文"),
    _p("verified", "b", False, "是否已实测验证"),
    _p("verified_note", "s", False, "验证证据"),
    _p("severity", "s", False, "严重度"),
    _p("tags", "s", False, "标签，逗号分隔"),
])
tool("redteam_poc_use", "标记一条 POC 被用过（累计复用次数，记录用在哪）。", [
    _p("id", "i", False, "POC id（与 code 二选一）"),
    _p("code", "s", False, "POC 稳定标识"),
    _p("used_on", "s", False, "用在哪：靶标名 / 目标 IP / URL"),
])

# ───────────────────────────────── 未解之谜
tool("redteam_unknown_record", "记一条「还不知道答案」的问题：疑问、严重度、领域、建议的验证手段。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("question", "s", True, "疑问（要具体，便于后续验证）"),
    _p("severity", "s", False, "low / medium / high / critical，默认 medium"),
    _p("domain", "s", False, "如 internal-recon / boundary-break / lateral-movement"),
    _p("recommended_probe", "s", False, "建议的验证手段"),
    _p("supporting_ev_ids", "s", False, "相关证据编号（数组 JSON 文本）"),
])
tool("redteam_unknown_resolve", "解开一条疑问：填答案、关联证据、标状态。", [
    _p("id", "i", True, "疑问 id"),
    _p("answer", "s", True, "答案"),
    _p("status", "s", False, "resolved / dismissed，默认 resolved"),
    _p("evidence_ids", "s", False, "相关证据编号（数组 JSON 文本）"),
])
tool("redteam_unknown_list", "列出未解之谜（默认只看未解开的）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("status", "s", False, "open / resolved / dismissed；省略只看 open"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])

# ───────────────────────────────── 网段 / web / 域名 / 截图 / 计分补充
tool("redteam_web_list", "列 Web 资产：有 URL 或常见 Web 端口的资产，带标题。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("cidr", "s", False, "只看某个网段"),
    _p("limit", "i", False, "最多返回几条，默认 200"),
])
tool("redteam_domain_index", "域名索引：每个域名挂到哪些 IP、哪些端口上。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_segment_list", "列网段（没有显式记录时从资产反推一份）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
])
tool("redteam_webshell_list", "列 WebShell（可按状态过滤）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("status", "s", False, "unknown / alive / dead"),
])
tool("redteam_webshell_update", "更新 WebShell 状态（存活检查结果、权限、备注）。", [
    _p("id", "i", True, "WebShell id"),
    _p("status", "s", False, "unknown / alive / dead"),
    _p("privilege", "s", False, "拿到的权限，如 www-data / root"),
    _p("check_note", "s", False, "检查回显要点"),
    _p("latency_ms", "i", False, "响应延迟（毫秒）"),
])
tool("redteam_tunnel_list", "列隧道（可按状态过滤）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("status", "s", False, "unknown / alive / dead"),
])
tool("redteam_tunnel_update", "更新隧道状态（入口、可达范围、状态、命令）。", [
    _p("id", "i", True, "隧道 id"),
    _p("status", "s", False, "unknown / alive / dead"),
    _p("entry", "s", False, "入口地址"),
    _p("reach", "s", False, "可达范围"),
    _p("command", "s", False, "启动命令"),
    _p("check_note", "s", False, "检查回显要点"),
])
tool("redteam_shot_add", "登记一张证据截图（只记元数据与文件路径，图片本身放 shots/ 目录）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("path", "s", False, "图片在本机的路径；与 data_base64 二选一"),
    _p("data_base64", "s", False, "图片内容（base64，可带 data: 前缀）"),
    _p("label", "s", False, "图片说明"),
    _p("kind", "s", False, "screenshot（现场截图，默认）| card（证据摘录卡）"),
    _p("point_code", "s", False, "关联的得分点 code"),
    _p("hit_id", "i", False, "关联到具体某条得分命中"),
    _p("asset_id", "i", False, "关联资产 id"),
    _p("note", "s", False, "备注"),
])
tool("redteam_shot_list", "列证据截图（可按靶标、得分点过滤）。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("point_code", "s", False, "只看某个得分点的"),
    _p("limit", "i", False, "最多返回几条，默认 50"),
])
tool("redteam_shot_delete", "删除一张证据截图记录（文件保留，避免误删证据）。", [
    _p("id", "i", True, "截图记录 id"),
])
tool("redteam_score_point_save", "新增或修改一个自定义得分点（内置得分点只能启停，不能改分）。", [
    _p("code", "s", True, "稳定标识"),
    _p("name", "s", True, "名称"),
    _p("points", "i", False, "分值"),
    _p("category", "s", False, "类别"),
    _p("cap", "i", False, "该规则累计上限（0 = 不限）"),
    _p("description", "s", False, "说明"),
])
tool("redteam_asset_edge_add", "加一条关系边（资产 → 资产 / 资产 → 漏洞…）。攻击路径推演靠它。", [
    _p("engagement", "s", False, "靶标 id；省略用当前靶标"),
    _p("src_kind", "s", False, "源类型，默认 asset"),
    _p("src_id", "s", True, "源 id"),
    _p("dst_kind", "s", False, "目标类型，默认 asset"),
    _p("dst_id", "s", True, "目标 id"),
    _p("relation", "s", False, "关系，如 reachable / trusts / lateral_to"),
    _p("confidence", "n", False, "置信度 0~1，默认 1"),
])
