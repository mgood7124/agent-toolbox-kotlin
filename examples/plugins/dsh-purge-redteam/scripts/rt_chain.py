# -*- coding: utf-8 -*-
"""攻击链 / 攻击文件 / 路径推演（对齐上游 redteam_chain / attack_path / attack_file_* 等）。

上游这三件事共用一张 edge 表 + attack_step 表：
  - attack_path：从「已拿下」的资产出发，沿边推出可达的下一跳；
  - chain：把 attack_step 按 seq 排成一条时间线，标出每一跳靠什么凭证/入口；
  - attack_file：落地物（木马、脚本、报告附件）的登记，按 target 归组。

本移植按同一口径实现，只是把「已拿下」的判据换成：有 webshell / 有 access_session / 有凭据。
"""

import os

import rt_core as C
import rt_rt as R


def _footholds(c, eid):
    """已拿下的资产：有入口 / 有会话 / 有凭据，返回 {asset_id: [理由]}。"""
    m = {}
    for r in c.execute("SELECT DISTINCT asset_id FROM webshell WHERE engagement=? AND asset_id IS NOT NULL", (eid,)):
        m.setdefault(r[0], []).append("webshell")
    for r in c.execute("SELECT DISTINCT asset_id FROM access_session WHERE engagement=? AND asset_id IS NOT NULL", (eid,)):
        m.setdefault(r[0], []).append("access")
    for r in c.execute("SELECT DISTINCT asset_id FROM credential WHERE engagement=? AND asset_id IS NOT NULL", (eid,)):
        m.setdefault(r[0], []).append("credential")
    return m


def cmd_attack_path(a):
    """从已拿下的资产出发推可达性：按 edge 表广度优先，最多 maxNodes 个节点。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    cidr = (a.get("cidr") or "").strip()
    maxn = R.to_int(a.get("maxNodes"), 400)
    foot = _footholds(c, eid)
    if not foot:
        return {"ok": False, "error": "还没有任何落脚点（webshell / access_session / credential），无从推路径",
                "hint": "先用 redteam_webshell_add 或 redteam_access_add 记下一个入口"}
    ip_of = {}
    seg_of = {}
    for r in c.execute("SELECT id, ip, segment_cidr, state FROM asset WHERE engagement=?", (eid,)):
        ip_of[r["id"]] = r["ip"]
        seg_of[r["id"]] = r["segment_cidr"]
    # 出边索引
    out_edges = {}
    for e in c.execute(
        "SELECT src_kind, src_id, dst_kind, dst_id, relation FROM edge WHERE engagement=?", (eid,)):
        if e["src_kind"] == "asset":
            out_edges.setdefault(int(e["src_id"]), []).append(dict(e))
    seen = {}
    queue = []
    for aid in foot:
        if aid in ip_of:
            seen[aid] = {"asset_id": aid, "ip": ip_of[aid], "hop": 0,
                         "via": "foothold:" + "+".join(foot[aid])}
            queue.append(aid)
    hops = []
    while queue and len(seen) < maxn:
        cur = queue.pop(0)
        for e in out_edges.get(cur, []):
            if e["dst_kind"] != "asset":
                continue
            try:
                nxt = int(e["dst_id"])
            except Exception:
                continue
            if nxt in seen:
                continue
            if cidr and seg_of.get(nxt) != cidr:
                continue
            seen[nxt] = {"asset_id": nxt, "ip": ip_of.get(nxt), "hop": seen[cur]["hop"] + 1,
                         "via": e["relation"] or "reachable", "from": cur}
            hops.append(seen[nxt])
            queue.append(nxt)
    nodes = []
    for aid, v in seen.items():
        nodes.append(v)
    nodes.sort(key=lambda x: (x["hop"], x["asset_id"]))
    return {"ok": True, "engagement": eid, "foothold_count": len(foot),
            "reachable": len(nodes) - len(foot), "node_count": len(nodes),
            "truncated": len(nodes) >= maxn, "nodes": nodes}


def cmd_chain(a):
    """攻击链时间线：attack_step 按 seq 排，标出每步关联的资产/漏洞/入口。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    steps = [dict(r) for r in c.execute(
        "SELECT * FROM attack_step WHERE engagement=? ORDER BY seq, id", (eid,))]
    for s in steps:
        if s.get("asset_id"):
            r = c.execute("SELECT ip FROM asset WHERE id=?", (s["asset_id"],)).fetchone()
            s["asset_ip"] = r["ip"] if r else None
        s["stage"] = s.get("stage") or "未分组"
    stages = []
    by = {}
    for s in steps:
        k = s["stage"]
        if k not in by:
            by[k] = []
            stages.append(k)
        by[k].append(s)
    grouped = [{"stage": k, "count": len(by[k]), "steps": by[k]} for k in stages]
    return {"ok": True, "engagement": eid, "total_steps": len(steps),
            "stage_count": len(stages), "stages": grouped}


def cmd_chain_add(a):
    """追加一步攻击动作（自动排 seq）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    title = R.require(a.get("title"), "title")
    nxt = (c.execute("SELECT COALESCE(MAX(seq),0) FROM attack_step WHERE engagement=?",
                     (eid,)).fetchone()[0] or 0) + 1
    c.execute(
        "INSERT INTO attack_step(engagement,seq,stage,title,detail,asset_id,vuln_id,"
        "access_id,point_code,evidence_ref,tool,agent,result,recorded_by,recorded_at) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (eid, nxt, (a.get("stage") or "").strip(), title, (a.get("detail") or ""),
         R.to_int(a.get("asset_id"), 0) or None, R.to_int(a.get("vuln_id"), 0) or None,
         R.to_int(a.get("access_id"), 0) or None, (a.get("point_code") or ""),
         (a.get("evidence_ref") or ""), (a.get("tool") or ""), (a.get("agent") or ""),
         (a.get("result") or ""), (a.get("agent") or "operator"), C.now()))
    c.commit()
    return {"ok": True, "engagement": eid, "seq": nxt, "title": title}


def cmd_attack_chain(a):
    """攻击链的图形式：把 chain 与 attack_path 合起来，给出「入口 → 下一跳」的完整链。"""
    path = cmd_attack_path({"engagement": a.get("engagement"), "cidr": a.get("cidr"),
                           "maxNodes": a.get("maxNodes")})
    tl = cmd_chain({"engagement": a.get("engagement")})
    if not path.get("ok"):
        return path
    return {"ok": True, "engagement": path["engagement"],
            "reachable": path["reachable"], "foothold_count": path["foothold_count"],
            "nodes": path["nodes"],
            "timeline": tl.get("stages", []),
            "total_steps": tl.get("total_steps", 0)}


def cmd_attack_file_add(a):
    """登记一个落地物（木马 / 脚本 / 附件），按 target 归组。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    target = R.require(a.get("target"), "target")
    name = R.require(a.get("name"), "name")
    path = R.require(a.get("path"), "path")
    c.execute(
        "INSERT INTO attack_file(engagement,target,target_kind,name,kind,path,description,"
        "evidence,asset_id,vuln_id,created_by,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?) "
        "ON CONFLICT(engagement,target,name) DO UPDATE SET kind=excluded.kind, path=excluded.path, "
        "description=excluded.description, evidence=excluded.evidence",
        (eid, target, (a.get("target_kind") or "host"), name, (a.get("kind") or "tool"),
         path, (a.get("description") or ""), (a.get("evidence") or ""),
         R.to_int(a.get("asset_id"), 0) or None, R.to_int(a.get("vuln_id"), 0) or None,
         (a.get("agent") or "operator"), C.now()))
    c.commit()
    r = c.execute("SELECT * FROM attack_file WHERE engagement=? AND target=? AND name=?",
                  (eid, target, name)).fetchone()
    return {"ok": True, "attack_file": dict(r)}


def cmd_attack_file_list(a):
    """列落地物：按 target / kind 过滤。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM attack_file WHERE engagement=?"
    vals = [eid]
    target = (a.get("target") or "").strip()
    if target:
        sql += " AND target=?"
        vals.append(target)
    kind = (a.get("kind") or "").strip()
    if kind:
        sql += " AND kind=?"
        vals.append(kind)
    sql += " ORDER BY created_at DESC"
    rows = [dict(r) for r in c.execute(sql, vals)]
    groups = {}
    for r in rows:
        groups.setdefault(r["target"], []).append(r)
    grouped = [{"target": k, "count": len(v), "files": v} for k, v in groups.items()]
    return {"ok": True, "engagement": eid, "count": len(rows),
            "target_count": len(grouped), "groups": grouped}


def cmd_report_targets(a):
    """报告的目标清单：每个资产一行，带「打没打下来」的结论。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    foot = _footholds(c, eid)
    rows = []
    for r in c.execute("SELECT * FROM asset WHERE engagement=? ORDER BY ip", (eid,)):
        aid = r["id"]
        n_vuln = c.execute("SELECT COUNT(*) FROM vuln WHERE engagement=? AND asset_id=?", (eid, aid)).fetchone()[0]
        owned = aid in foot
        rows.append({"asset_id": aid, "ip": r["ip"],
                     "name": r["primary_name"], "test_status": r["test_status"],
                     "priority": r["priority"], "vuln_count": n_vuln,
                     "owned": owned,
                     "via": "+".join(foot[aid]) if owned else ""})
    owned_n = sum(1 for x in rows if x["owned"])
    return {"ok": True, "engagement": eid, "total": len(rows), "owned": owned_n,
            "targets": rows}