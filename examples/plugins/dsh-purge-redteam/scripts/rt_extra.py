# -*- coding: utf-8 -*-
"""资产 / 漏洞 / 凭据补充工具（对齐上游 asset_get / asset_graph / vuln_update 等）。

这批工具的共同点：都是**读已库**或**改单条记录**，不引入新表。
所以它们全部复用 rt_ops / rt_rt 的既有查询口径，只在返回形状上对齐上游。
"""

import json

import rt_core as C
import rt_rt as R


def cmd_asset_get(a):
    """取一台资产的完整画像：端口、服务、指纹、域名、关联漏洞/凭据/入口。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    key = R.require(a.get("ip") or a.get("id"), "ip 或 id")
    row = None
    if key.isdigit():
        row = c.execute("SELECT * FROM asset WHERE id=? AND engagement=?", (int(key), eid)).fetchone()
    if row is None:
        row = c.execute("SELECT * FROM asset WHERE ip=? AND engagement=?", (key, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到资产：" + key}
    aid = row["id"]
    asset = dict(row)
    asset["names"] = [dict(r) for r in c.execute(
        "SELECT name, kind, provenance, tool FROM asset_name WHERE asset_id=?", (aid,))]
    ports = []
    for p in c.execute("SELECT * FROM port WHERE asset_id=? ORDER BY port", (aid,)):
        d = dict(p)
        d["services"] = [dict(s) for s in c.execute(
            "SELECT name, product, version, cpe FROM service WHERE port_id=?", (p["id"],))]
        ports.append(d)
    asset["ports"] = ports
    asset["fingerprints"] = [dict(r) for r in c.execute(
        "SELECT category, vendor, product, version, confidence FROM fingerprint WHERE asset_id=?", (aid,))]
    asset["vulns"] = [dict(r) for r in c.execute(
        "SELECT id, title, cve, severity, status FROM vuln WHERE asset_id=? AND engagement=?", (aid, eid))]
    asset["credentials"] = [dict(r) for r in c.execute(
        "SELECT host, username, secret_type, privilege FROM credential WHERE asset_id=? AND engagement=?", (aid, eid))]
    asset["webshells"] = [dict(r) for r in c.execute(
        "SELECT id, url, shell_type, status FROM webshell WHERE asset_id=? AND engagement=?", (aid, eid))]
    asset["tunnels"] = [dict(r) for r in c.execute(
        "SELECT id, kind, listen, reach, status FROM tunnel WHERE asset_id=? AND engagement=?", (aid, eid))]
    asset["edges"] = [dict(r) for r in c.execute(
        "SELECT src_kind, src_id, dst_kind, dst_id, relation FROM edge "
        "WHERE engagement=? AND ((src_kind='asset' AND src_id=?) OR (dst_kind='asset' AND dst_id=?))",
        (eid, str(aid), str(aid)))]
    return {"ok": True, "engagement": eid, "asset": asset}


def cmd_asset_graph(a):
    """资产关系图：节点 + 边。默认全靶标，可按 cidr 过滤。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    cidr = (a.get("cidr") or "").strip()
    limit = R.to_int(a.get("maxNodes"), 400)
    if cidr:
        rows = c.execute("SELECT * FROM asset WHERE engagement=? AND segment_cidr=? ORDER BY ip LIMIT ?",
                         (eid, cidr, limit)).fetchall()
    else:
        rows = c.execute("SELECT * FROM asset WHERE engagement=? ORDER BY ip LIMIT ?",
                         (eid, limit)).fetchall()
    nodes = []
    for r in rows:
        nodes.append({"kind": "asset", "id": r["id"], "label": r["ip"],
                      "state": r["state"], "test_status": r["test_status"],
                      "name": r["primary_name"]})
    edges = [dict(e) for e in c.execute(
        "SELECT src_kind, src_id, dst_kind, dst_id, relation, confidence FROM edge WHERE engagement=? LIMIT ?",
        (eid, limit))]
    return {"ok": True, "engagement": eid, "node_count": len(nodes), "edge_count": len(edges),
            "nodes": nodes, "edges": edges, "truncated": len(nodes) >= limit}


def cmd_asset_assess(a):
    """给资产打优先级：按端口数、漏洞数、是否已有凭据/入口给出潜力判断。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    key = R.require(a.get("ip") or a.get("id"), "ip 或 id")
    row = None
    if key.isdigit():
        row = c.execute("SELECT * FROM asset WHERE id=? AND engagement=?", (int(key), eid)).fetchone()
    if row is None:
        row = c.execute("SELECT * FROM asset WHERE ip=? AND engagement=?", (key, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到资产：" + key}
    aid = row["id"]
    n_port = c.execute("SELECT COUNT(*) FROM port WHERE asset_id=?", (aid,)).fetchone()[0]
    n_vuln = c.execute("SELECT COUNT(*) FROM vuln WHERE asset_id=? AND engagement=?", (aid, eid)).fetchone()[0]
    n_cred = c.execute("SELECT COUNT(*) FROM credential WHERE asset_id=? AND engagement=?", (aid, eid)).fetchone()[0]
    n_shell = c.execute("SELECT COUNT(*) FROM webshell WHERE asset_id=? AND engagement=?", (aid, eid)).fetchone()[0]
    score = n_port * 1 + n_vuln * 3 + n_cred * 5 + n_shell * 8
    if n_shell > 0:
        priority, potential = "P0", "已拿下执行入口，可作为跳板"
    elif n_cred > 0:
        priority, potential = "P1", "已有凭据，优先横向"
    elif n_vuln > 0:
        priority, potential = "P1", "有可利用漏洞"
    elif n_port >= 5:
        priority, potential = "P2", "攻击面较大，值得深挖"
    else:
        priority, potential = "P3", "攻击面小"
    reason = ("端口 %d / 漏洞 %d / 凭据 %d / 入口 %d" % (n_port, n_vuln, n_cred, n_shell))
    c.execute("UPDATE asset SET priority=?, potential=?, assess_reason=?, test_updated_at=? WHERE id=?",
              (priority, potential, reason, C.now(), aid))
    c.commit()
    return {"ok": True, "asset_id": aid, "ip": row["ip"], "priority": priority,
            "potential": potential, "reason": reason, "score": score}


def cmd_asset_timeline(a):
    """资产时间线：首次/末次发现、观测记录、攻击步骤，按时间排。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    key = R.require(a.get("ip") or a.get("id"), "ip 或 id")
    row = None
    if key.isdigit():
        row = c.execute("SELECT * FROM asset WHERE id=? AND engagement=?", (int(key), eid)).fetchone()
    if row is None:
        row = c.execute("SELECT * FROM asset WHERE ip=? AND engagement=?", (key, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到资产：" + key}
    aid = row["id"]
    events = []
    events.append({"at": row["first_seen"] or row["discovered_at"], "kind": "first_seen",
                   "text": "首次发现"})
    if row["last_seen"]:
        events.append({"at": row["last_seen"], "kind": "last_seen", "text": "最近一次发现"})
    for o in c.execute(
        "SELECT attr, value, tool, collected_at FROM observation "
        "WHERE entity_kind='asset' AND entity_id=? ORDER BY collected_at", (aid,)):
        events.append({"at": o["collected_at"], "kind": "observation",
                       "text": "%s = %s（%s）" % (o["attr"], o["value"], o["tool"] or "-")})
    for s in c.execute(
        "SELECT seq, stage, title, recorded_at FROM attack_step WHERE engagement=? AND asset_id=? ORDER BY seq",
        (eid, aid)):
        events.append({"at": s["recorded_at"], "kind": "attack_step",
                       "text": "[%s] %s（步骤 #%s）" % (s["stage"] or "-", s["title"] or "", s["seq"])})
    events = [e for e in events if e.get("at")]
    events.sort(key=lambda e: e["at"])
    return {"ok": True, "asset_id": aid, "ip": row["ip"], "count": len(events), "events": events}


def cmd_vuln_update(a):
    """改一条漏洞记录（状态推进 / 补证据 / 改等级）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    vid = R.to_int(a.get("id") or a.get("vuln_id"), 0)
    if vid <= 0:
        raise R.ToolError("缺少必填参数 id（漏洞记录 id）")
    row = c.execute("SELECT * FROM vuln WHERE id=? AND engagement=?", (vid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到漏洞记录：" + str(vid)}
    sets, vals = [], []
    for col, key in (("status", "status"), ("severity", "severity"),
                     ("evidence", "evidence"), ("gained", "gained"), ("title", "title")):
        v = a.get(key)
        if v is not None and str(v).strip() != "":
            sets.append(col + "=?")
            vals.append(str(v).strip())
    if not sets:
        return {"ok": False, "error": "没有要改的字段（status / severity / evidence / gained / title）"}
    sets.append("updated_at=?")
    vals.append(C.now())
    vals.append(vid)
    c.execute("UPDATE vuln SET " + ", ".join(sets) + " WHERE id=?", vals)
    c.commit()
    new = c.execute("SELECT * FROM vuln WHERE id=?", (vid,)).fetchone()
    return {"ok": True, "vuln": dict(new)}


def cmd_credential_shots(a):
    """（占位上的）凭据补充：按 host 查全部凭据与可用于登录的会话。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    host = (a.get("host") or "").strip()
    if host:
        creds = [dict(r) for r in c.execute(
            "SELECT * FROM credential WHERE engagement=? AND (host=? OR host LIKE ?)",
            (eid, host, "%" + host + "%"))]
        accs = [dict(r) for r in c.execute(
            "SELECT * FROM access_session WHERE engagement=? AND (host=? OR host LIKE ?)",
            (eid, host, "%" + host + "%"))]
    else:
        creds = [dict(r) for r in c.execute("SELECT * FROM credential WHERE engagement=?", (eid,))]
        accs = [dict(r) for r in c.execute("SELECT * FROM access_session WHERE engagement=?", (eid,))]
    return {"ok": True, "engagement": eid, "host": host or None,
            "credential_count": len(creds), "credentials": creds,
            "access_count": len(accs), "access_sessions": accs}