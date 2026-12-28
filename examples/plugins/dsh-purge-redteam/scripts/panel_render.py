# -*- coding: utf-8 -*-
"""面板：把红队资产库渲染成宿主组件树（协议 v2：多页签用 row 按钮切换，列表用 table）。

为什么拆成多个页签而不是一屏铺满：上游是左栏整页面板，**滚动 + 分页**是它的核心交互。
宿主的 composer_dock 面板是窄条，一屏塞不下十张表 —— 与其挤成一片看不清，
不如按「概览 / 资产 / 漏洞 / 入口 / 证据 / 计分」分页，一次只看一件事。
页签切换走 press 回传（tab:xxx），面板脚本据此换一页渲染。
"""

import json
import re

import rt_core as C
import rt_rt as R


TABS = [
    ("overview", "概览"),
    ("assets", "资产"),
    ("vulns", "漏洞"),
    ("entries", "入口"),
    ("evidence", "证据"),
    ("score", "计分"),
]

MAX_ROWS = 12


def _cnt(c, sql, eid):
    return c.execute(sql, (eid,)).fetchone()[0]


def _tab_from(press):
    """当前页签：press 传 tab:xxx 就切过去，否则回到概览。"""
    m = re.match(r"^tab:([a-z]+)$", (press or "").strip())
    return m.group(1) if m else "overview"


def _tabs_row(cur):
    """页签行：当前页用 primary 按钮，其余 plain。宿主一行最多 3 个按钮，分两行摆。"""
    items = []
    for tid, label in TABS:
        items.append({"type": "button", "id": "tab:" + tid, "text": label,
                      "role": "primary" if tid == cur else "plain"})
    return [{"type": "row", "items": items[:3]}, {"type": "row", "items": items[3:]}]


def _table(cols, rows):
    return {"type": "table", "columns": cols,
            "rows": [[("" if v is None else str(v)) for v in r] for r in rows]}


def _overview(c, eid, eng):
    total, board = R.evaluate(c, eid)
    nodes = [
        {"type": "text", "text": (eng["name"] if eng else eid), "style": "label"},
        {"type": "value", "text": str(total) + " 分",
         "tone": ("ok" if total > 0 else "default")},
        {"type": "chips", "items": [
            {"text": "资产 " + str(_cnt(c, "SELECT COUNT(*) FROM asset WHERE engagement=?", eid))},
            {"text": "漏洞 " + str(_cnt(c, "SELECT COUNT(*) FROM vuln WHERE engagement=?", eid))},
            {"text": "入口 " + str(_cnt(c, "SELECT COUNT(*) FROM webshell WHERE engagement=?", eid))},
            {"text": "凭据 " + str(_cnt(c, "SELECT COUNT(*) FROM credential WHERE engagement=?", eid))},
        ]},
    ]
    hit = [b for b in board if b["got"] > 0]
    if hit:
        nodes.append({"type": "divider"})
        nodes.append({"type": "text", "text": "得分条目", "style": "label"})
        nodes.append(_table(["得分点", "本次", "上限"],
                            [[b["name"], b["got"], (b["cap"] or "-")] for b in hit[:8]]))
    todo = _cnt(c, "SELECT COUNT(*) FROM unknown WHERE engagement=? AND status='open'", eid)
    if todo:
        nodes.append({"type": "text", "text": "未解之谜 " + str(todo) + " 条待验证", "style": "hint"})
    steps = list(c.execute(
        "SELECT title,stage FROM attack_step WHERE engagement=? ORDER BY seq DESC LIMIT 3",
        (eid,)))
    if steps:
        nodes.append({"type": "divider"})
        nodes.append({"type": "text", "text": "最近动作", "style": "label"})
        nodes.append(_table(["阶段", "动作"],
                            [[s["stage"] or "-", s["title"] or "-"] for s in steps]))
    return nodes


def _assets(c, eid):
    rows = list(c.execute(
        "SELECT ip, state, primary_name, test_status FROM asset WHERE engagement=? "
        "ORDER BY id DESC LIMIT ?", (eid, MAX_ROWS)))
    if not rows:
        return [{"type": "text", "text": "还没有资产。用 redteam_asset_add 落第一条。", "style": "hint"}]
    return [_table(["IP", "状态", "域名", "测试"],
                   [[r["ip"], r["state"], r["primary_name"] or "-", r["test_status"]] for r in rows])]


def _vulns(c, eid):
    rows = list(c.execute(
        "SELECT target, title, severity, status FROM vuln WHERE engagement=? "
        "ORDER BY id DESC LIMIT ?", (eid, MAX_ROWS)))
    if not rows:
        return [{"type": "text", "text": "还没有漏洞记录。", "style": "hint"}]
    return [_table(["目标", "标题", "级别", "状态"],
                   [[r["target"], r["title"], r["severity"] or "-", r["status"] or "-"] for r in rows])]


def _entries(c, eid):
    rows = list(c.execute(
        "SELECT url, shell_type, status, privilege FROM webshell WHERE engagement=? "
        "ORDER BY id DESC LIMIT ?", (eid, MAX_ROWS)))
    tun = _cnt(c, "SELECT COUNT(*) FROM tunnel WHERE engagement=?", eid)
    if not rows:
        return [{"type": "text", "text": "还没有入口（WebShell / 隧道）。", "style": "hint"}]
    nodes = [_table(["URL", "类型", "状态", "权限"],
                    [[r["url"], r["shell_type"] or "-", r["status"], r["privilege"] or "-"]
                     for r in rows])]
    if tun:
        nodes.append({"type": "text", "text": "另有 " + str(tun) + " 条隧道", "style": "hint"})
    return nodes


def _evidence(c, eid):
    rows = list(c.execute(
        "SELECT operation, confidence, verified_at FROM evidence WHERE engagement=? "
        "ORDER BY id DESC LIMIT ?", (eid, MAX_ROWS)))
    if not rows:
        return [{"type": "text", "text": "还没有证据。用 redteam_evidence_record 记一条。",
                 "style": "hint"}]
    return [_table(["操作", "置信度", "复核"],
                   [[r["operation"], r["confidence"],
                     ("已复核" if r["verified_at"] else "待复核")] for r in rows])]


def _score(c, eid):
    total, board = R.evaluate(c, eid)
    hit = [b for b in board if b["got"] > 0]
    if not hit:
        return [{"type": "text", "text": "还没有得分。用 redteam_score_hit 记一条。", "style": "hint"}]
    return [
        {"type": "value", "text": str(total) + " 分",
         "tone": ("ok" if total > 0 else "default")},
        _table(["得分点", "本次", "上限"],
               [[b["name"], b["got"], (b["cap"] or "-")] for b in hit[:MAX_ROWS]]),
    ]


def render_panel(request_text):
    """面板入口：请求里带 press（按钮 id），据此选页签。"""
    press = ""
    try:
        req = json.loads(request_text) if (request_text or "").strip() else {}
        press = (req.get("press") or req.get("buttonId") or "")
    except Exception:
        press = ""
    cur = _tab_from(press)
    nodes = []
    try:
        c = C.connect(); C.init_db(c)
        eid = R.read_state().get("current")
        if not eid:
            return {"title": "红队资产库", "nodes": [
                {"type": "text", "text": "还没有打开靶标", "style": "label"},
                {"type": "text",
                 "text": "让模型调用 redteam_engagement_open 建一个，或直接说「开一个靶标：单位名」。",
                 "style": "hint"},
            ]}
        eng = c.execute("SELECT * FROM engagement WHERE id=?", (eid,)).fetchone()
        nodes.extend(_tabs_row(cur))
        nodes.append({"type": "divider"})
        pick = {
            "overview": lambda: _overview(c, eid, eng),
            "assets": lambda: _assets(c, eid),
            "vulns": lambda: _vulns(c, eid),
            "entries": lambda: _entries(c, eid),
            "evidence": lambda: _evidence(c, eid),
            "score": lambda: _score(c, eid),
        }.get(cur, lambda: _overview(c, eid, eng))
        nodes.extend(pick())
    except Exception as e:
        nodes = [{"type": "text", "text": "面板取数失败：" + str(e), "style": "hint"}]
    return {"title": "红队资产库", "nodes": nodes}
