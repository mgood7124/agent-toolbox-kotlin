# -*- coding: utf-8 -*-
"""把上游 dsh-purge 的 24 份红队技能文档移植成本 App 的技能包。"""

import io
import json
import os
import re

SRC = "/data/user/0/com.mcp/files/Chat/oa/27ed7d6c-aad9-41ba-bc8e-0e1500c90e71/Workspace/dsh-purge/skills/redteam"
DST = "/data/user/0/com.mcp/files/plugins/dsh-purge-redteam/skills"

# 上游工具名 -> 本机工具名。上游 64 个 redteam_* 工具在本机收敛成 27 个，
# 不映射的话技能里的指令会全部落空（模型去调不存在的工具）。
TOOL_MAP = {
    "redteam_asset_upsert": "redteam_asset_add",
    "redteam_session_check": "redteam_entry_check",
    "redteam_chain_add": "redteam_step_add",
    "redteam_tunnel_update": "redteam_tunnel_add",
    "redteam_webshell_update": "redteam_webshell_add",
    "redteam_asset_graph": "redteam_asset_link",
    "redteam_web_list": "redteam_asset_query",
    "redteam_domain_index": "redteam_asset_query",
    "redteam_attack_chain": "redteam_report",
    "redteam_attack_path": "redteam_report",
    "redteam_report_targets": "redteam_report",
    "redteam_chain": "redteam_report",
    "redteam_score_point_save": "redteam_score_list",
    "redteam_asset_assess": "redteam_asset_test",
    "redteam_asset_get": "redteam_asset_query",
    "redteam_evidence_record": "redteam_http_evidence_add",
    "redteam_evidence_verify": "redteam_http_evidence_add",
    "redteam_evidence_upgrade": "redteam_http_evidence_add",
    "redteam_evidence_list": "redteam_http_evidence_add",
    "redteam_vuln_update": "redteam_vuln_add",
    "redteam_attack_file_add": "redteam_http_evidence_add",
    "redteam_session_bind": "redteam_engagement_open",
    "redteam_session_info": "redteam_preflight",
}

# 本机完全没有的能力：换成一句说明，不要静默删掉 —— 否则模型以为那张牌还在手上。
GONE = {
    "redteam_shot_add": "（本机没有截图证据库，用 redteam_http_evidence_add 存原始请求/响应）",
    "redteam_shot_list": "（本机没有截图证据库）",
    "redteam_shot_delete": "（本机没有截图证据库）",
    "redteam_unknown_record": "（本机没有待确认清单，写进 redteam_step_add 的 detail）",
    "redteam_unknown_resolve": "（本机没有待确认清单）",
    "redteam_unknown_list": "（本机没有待确认清单）",
    "redteam_agent_slot": "（本机用 subagent 派子 Agent，不占红队角色位）",
    "redteam_role_prompt": "（本机角色说明直接用技能正文）",
    "redteam_role_prompt_reset": "（本机角色说明直接用技能正文）",
    "redteam_roles": "（本机角色说明直接用技能正文）",
}

HEAD = '> **本机适配说明（移植自 dsh-purge）**\n' \
    '>\n' \
    '> 这份技能原文来自 dsh-purge 的 {name}，作业步骤与命令可原样使用。差异只有三处：\n' \
    '>\n' \
    '> 1. **资产库工具换了名字**：上游 64 个红队工具在本机收敛成 27 个，' \
    '其中「加攻击链步骤 / 检查入口存活 / 资产 upsert」这三类已分别映射为 ' \
    'redteam_step_add / redteam_entry_check / redteam_asset_add；\n' \
    '> 2. **没有的能力**：截图证据库、待确认清单、红队角色位本机都没有，对应位置已标注替代做法；\n' \
    '> 3. **命令里的 VPS 地址是占位符**，动手前换成自己的机器；没有 VPS 先跑「红队开工准备」。\n' \
    '\n'


def parse(path):
    raw = io.open(path, encoding='utf-8').read()
    meta = {}
    body = raw
    m = re.match(r'^---\n(.*?)\n---\n', raw, re.S)
    if m:
        for line in m.group(1).split('\n'):
            if ':' in line:
                k, v = line.split(':', 1)
                meta[k.strip()] = v.strip()
        body = raw[m.end():]
    return meta, body.strip()


def rewrite(text):
    for gone, repl in GONE.items():
        text = re.sub('`?' + gone + '`?', repl, text)
    for old, new in TOOL_MAP.items():
        text = re.sub(r'\b' + old + r'\b', new, text)
    return text


def main():
    if not os.path.isdir(DST):
        os.makedirs(DST)
    count = 0
    for fn in sorted(os.listdir(SRC)):
        if not fn.endswith('.md'):
            continue
        meta, body = parse(os.path.join(SRC, fn))
    
        name = meta.get('name') or fn[:-3]
        sk = os.path.join(DST, 'redteam-' + name)
        if not os.path.isdir(sk):
            os.makedirs(sk)
        sj = {
            'name': 'redteam-' + name,
            'version': '1.0.0',
            'description': (meta.get('description') or '').replace('\t', ' '),
            'author': 'dsh-purge · MIT',
            'minApp': '',
            'requires': [],
            'pipDependencies': [],
            'aptDependencies': [],
            'scripts': [],
        }
        io.open(os.path.join(sk, 'skill.json'), 'w', encoding='utf-8').write(
            json.dumps(sj, ensure_ascii=False, indent=2))
        content = HEAD.replace('{name}', name) + '\n\n' + rewrite(body) + '\n'
        io.open(os.path.join(sk, name + '.md'), 'w', encoding='utf-8').write(content)
        count += 1
    print('ported', count)


if __name__ == '__main__':
    main()
