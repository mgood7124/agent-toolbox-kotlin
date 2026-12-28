# -*- coding: utf-8 -*-
"""计分、POC 知识库、战报与面板渲染。"""

import rt_core as C
import rt_rt as R


def cmd_score_list(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    total, board = R.evaluate(c, eid)
    only_hit = R.truthy(a.get("only_hit"))
    rows = [b for b in board if (b["hits"] > 0 if only_hit else True)]
    return {"ok": True, "engagement": eid, "total": total, "points": rows,
            "hint": "记分用 redteam_score_hit，point_code 用下面返回的 code；档位不同时传 points 覆盖默认分"}


def cmd_score_hit(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    code = R.require(a.get("point_code"), "point_code")
    p = c.execute("SELECT * FROM score_point WHERE code=?", (code,)).fetchone()
    if p is None:
        codes = [r[0] for r in c.execute("SELECT code FROM score_point ORDER BY rule, src")]
        raise R.ToolError("未知得分点 code：" + code + "；可用：" + ", ".join(codes))
    pts = R.to_int(a.get("points"), R.to_int(p["points"]))
    mult = R.to_float(a.get("multiplier"), 1.0) or 1.0
    target = a.get("target") or ""
    c.execute("INSERT INTO score_hit(engagement,point_code,target,port,evidence,note,points,multiplier,self_created,recorded_at) "
              "VALUES(?,?,?,?,?,?,?,?,?,?)",
              (eid, code, target, R.port_of(target), a.get("evidence") or "", a.get("note") or "",
               pts, mult, 1 if R.truthy(a.get("self_created")) else 0, C.now()))
    c.commit()
    total, board = R.evaluate(c, eid)
    row = [b for b in board if b["code"] == code][0]
    warn = ""
    if R.truthy(a.get("self_created")):
        warn = "self_created=1：自己注册的账号不算拿到权限，本条不计分"
    elif row["capped"]:
        warn = "该得分点已达上限 " + str(row["cap"]) + "，超出部分不计分"
    elif row["counted"] < row["hits"]:
        warn = ("按 " + row["dedup_scope"] + " 口径去重，本条只计了 "
                + str(row["counted"]) + "/" + str(row["hits"]) + " 条")
    return {"ok": True, "engagement": eid, "point": code, "value": int(round(pts * mult)),
            "self_created": R.truthy(a.get("self_created")),
            "total": total, "point_got": row["got"], "point_cap": row["cap"], "warning": warn}


def cmd_score_report(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    total, board = R.evaluate(c, eid)
    by_cat = {}
    for b in board:
        if b["got"] <= 0:
            continue
        g = by_cat.setdefault(b["category"] or "OTHER",
                              {"category": b["category"], "score": 0, "items": 0})
        g["score"] += b["got"]
        g["items"] += 1
    capped = [b["code"] + "(" + b["name"] + ")" for b in board if b["capped"]]
    return {"ok": True, "engagement": eid, "total": total, "by_category": list(by_cat.values()),
            "capped_items": capped,
            "dedup_note": "同一系统/端口只取最高一条；目标级条目整个靶标只算一次；上限针对单个靶标"}


def cmd_poc_search(a):
    c = C.connect(); C.init_db(c)
    q = R.require(a.get("query"), "query")
    like = "%" + q + "%"
    rows = [dict(r) for r in c.execute(
        "SELECT id,title,cve,component,versions,tags,substr(content,1,400) AS excerpt FROM poc "
        "WHERE title LIKE ? OR cve LIKE ? OR component LIKE ? OR tags LIKE ? OR content LIKE ? "
        "ORDER BY id DESC LIMIT ?",
        (like, like, like, like, like, R.to_int(a.get("limit"), 10)))]
    return {"ok": True, "count": len(rows), "results": rows,
            "hint": "命中后用 redteam_poc_get 取全文" if rows else "本机库没有：再去 nuclei 模板或上网找"}


def cmd_poc_add(a):
    c = C.connect(); C.init_db(c)
    title = R.require(a.get("title"), "title")
    content = R.require(a.get("content"), "content")
    c.execute("INSERT INTO poc(title,cve,component,versions,tags,content,created_at) VALUES(?,?,?,?,?,?,?)",
              (title, a.get("cve") or "", a.get("component") or "", a.get("versions") or "",
               a.get("tags") or "", content, C.now()))
    c.commit()
    return {"ok": True, "id": c.execute("SELECT last_insert_rowid()").fetchone()[0]}


def cmd_poc_get(a):
    c = C.connect(); C.init_db(c)
    pid = R.to_int(a.get("id"))
    r = c.execute("SELECT * FROM poc WHERE id=?", (pid,)).fetchone()
    if r is None:
        raise R.ToolError("POC 不存在：" + str(pid))
    return {"ok": True, "poc": dict(r)}


def cmd_report(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    eng = c.execute("SELECT * FROM engagement WHERE id=?", (eid,)).fetchone()
    total, board = R.evaluate(c, eid)

    def cnt(sql):
        return c.execute(sql, (eid,)).fetchone()[0]

    lines = []
    lines.append("# 靶标战报：" + (eng["name"] if eng else eid))
    if eng and eng["scope"]:
        lines.append("授权范围：" + eng["scope"])
    lines.append("")
    lines.append("## 总分：" + str(total))
    lines.append("")
    lines.append("## 得分明细")
    for b in board:
        if b["got"] <= 0:
            continue
        cap_txt = ("/" + str(b["cap"]) + " 上限") if b["cap"] > 0 else "（不设上限）"
        lines.append("- [" + str(b["rule"]) + "] " + b["name"] + "（" + b["code"] + "）："
                     + str(b["got"]) + " 分" + cap_txt + "，计 " + str(b["counted"]) + " 条")
    lines.append("")
    lines.append("## 资产概况")
    lines.append("- 资产 " + str(cnt("SELECT COUNT(*) FROM asset WHERE engagement=?"))
                 + " 个；端口 "
                 + str(cnt("SELECT COUNT(*) FROM port p JOIN asset x ON x.id=p.asset_id "
                           "WHERE x.engagement=?"))
                 + " 个；漏洞 " + str(cnt("SELECT COUNT(*) FROM vuln WHERE engagement=?")) + " 个")
    lines.append("- 凭据 " + str(cnt("SELECT COUNT(*) FROM credential WHERE engagement=?"))
                 + " 条；访问会话 " + str(cnt("SELECT COUNT(*) FROM access_session WHERE engagement=?"))
                 + "；WebShell " + str(cnt("SELECT COUNT(*) FROM webshell WHERE engagement=?"))
                 + "；隧道 " + str(cnt("SELECT COUNT(*) FROM tunnel WHERE engagement=?")))
    lines.append("")
    lines.append("## 攻击链")
    steps = list(c.execute("SELECT * FROM attack_step WHERE engagement=? ORDER BY seq", (eid,)))
    if not steps:
        lines.append("（未记录步骤；每个关键动作都该 redteam_step_add 记一笔）")
    for s in steps:
        lines.append(str(s["seq"]) + ". [" + (s["stage"] or "") + "] " + (s["title"] or ""))
        if s["result"]:
            lines.append("   - 结果：" + s["result"][:300])
    return {"ok": True, "engagement": eid, "total": total, "report": "\n".join(lines)}


def render_panel(request_text):
    """面板已拆到 panel_render.py（多页签 + 表格）；这里保留转调，避免改动所有调用点。"""
    import panel_render
    return panel_render.render_panel(request_text)
