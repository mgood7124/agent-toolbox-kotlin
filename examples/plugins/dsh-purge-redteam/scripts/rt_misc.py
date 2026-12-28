# -*- coding: utf-8 -*-
"""其余补充工具：网段 / web 资产 / 域名索引 / 截图 / 计分补充 / 资产关系。

对齐上游：redteam_web_list / domain_index / shot_* / score_point_save / score_hit 补充，
外加本移植必要的「列表 / 更新」补齐（webshell_list / tunnel_list 等）。
"""

import base64
import hashlib
import os

import rt_core as C
import rt_rt as R


# ── Web 资产与域名 ─────────────────────────────────────────────────────────


def cmd_web_list(a):
    """列 Web 资产：有 url 或 80/443/8080 等端口的资产，带标题。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    cidr = (a.get("cidr") or "").strip()
    limit = R.to_int(a.get("limit"), 200)
    sql = ("SELECT a.id AS asset_id, a.ip, a.segment_cidr, p.port, p.url, p.title, p.proto "
           "FROM port p JOIN asset a ON a.id=p.asset_id "
           "WHERE a.engagement=? AND (p.url IS NOT NULL AND p.url<>'' "
           "OR p.port IN (80,443,8080,8443,8000,8888,9090))")
    vals = [eid]
    if cidr:
        sql += " AND a.segment_cidr=?"
        vals.append(cidr)
    sql += " ORDER BY a.ip, p.port LIMIT ?"
    vals.append(limit)
    rows = []
    for r in c.execute(sql, vals):
        d = dict(r)
        d["url"] = d.get("url") or ("http://" + (d.get("ip") or "") +
                                    (":" + str(d["port"]) if d.get("port") not in (80, 443) else ""))
        rows.append(d)
    return {"ok": True, "engagement": eid, "count": len(rows), "web": rows}


def cmd_domain_index(a):
    """域名索引：把 asset_name 按域名归组，并标出用的哪个资产。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    rows = c.execute(
        "SELECT n.name, n.kind, n.provenance, n.tool, a.ip, a.id AS asset_id "
        "FROM asset_name n JOIN asset a ON a.id=n.asset_id WHERE a.engagement=? "
        "ORDER BY n.name", (eid,)).fetchall()
    by = {}
    for r in rows:
        k = r["name"]
        if k not in by:
            by[k] = {"name": k, "kinds": [], "ips": [], "tools": []}
        if r["kind"] and r["kind"] not in by[k]["kinds"]:
            by[k]["kinds"].append(r["kind"])
        if r["ip"] not in by[k]["ips"]:
            by[k]["ips"].append(r["ip"])
        if r["tool"] and r["tool"] not in by[k]["tools"]:
            by[k]["tools"].append(r["tool"])
    items = sorted(by.values(), key=lambda x: x["name"])
    return {"ok": True, "engagement": eid, "domain_count": len(items), "domains": items}


def cmd_segment_list(a):
    """列网段（segment 表）。没有记录时从 asset 反推一份。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    rows = [dict(r) for r in c.execute(
        "SELECT * FROM segment WHERE engagement=? ORDER BY cidr", (eid,))]
    if not rows:
        for r in c.execute(
            "SELECT segment_cidr, COUNT(*) AS n, MIN(ip) AS lo, MAX(ip) AS hi "
            "FROM asset WHERE engagement=? AND segment_cidr IS NOT NULL AND segment_cidr<>'' "
            "GROUP BY segment_cidr ORDER BY segment_cidr", (eid,)):
            rows.append({"engagement": eid, "cidr": r["segment_cidr"],
                         "ip_start": r["lo"], "ip_end": r["hi"],
                         "asset_count": r["n"], "source": "derived"})
    return {"ok": True, "engagement": eid, "count": len(rows), "segments": rows}


# ── webshell / tunnel 的列表与更新 ─────────────────────────────────────────


def cmd_webshell_list(a):
    """列 webshell。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM webshell WHERE engagement=?"
    vals = [eid]
    st = (a.get("status") or "").strip()
    if st and st != "all":
        sql += " AND status=?"
        vals.append(st)
    sql += " ORDER BY created_at DESC"
    rows = [dict(r) for r in c.execute(sql, vals)]
    return {"ok": True, "engagement": eid, "count": len(rows), "webshells": rows}


def cmd_webshell_update(a):
    """改一条 webshell 的状态 / 特权 / 备注。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    wid = R.to_int(a.get("id") or a.get("webshell_id"), 0)
    if wid <= 0:
        raise R.ToolError("缺少必填参数 id（webshell 记录 id）")
    row = c.execute("SELECT * FROM webshell WHERE id=? AND engagement=?", (wid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到记录：" + str(wid)}
    sets, vals = [], []
    for col in ("status", "privilege", "check_note", "note", "shell_type", "pass_key"):
        v = a.get(col)
        if v is not None and str(v).strip() != "":
            sets.append(col + "=?")
            vals.append(str(v).strip())
    lat = R.to_int(a.get("latency_ms"), -1)
    if lat >= 0:
        sets.append("latency_ms=?")
        vals.append(lat)
    if not sets:
        return {"ok": False, "error": "没有要改的字段"}
    sets.append("updated_at=?")
    vals.append(C.now())
    vals.append(wid)
    c.execute("UPDATE webshell SET " + ", ".join(sets) + " WHERE id=?", vals)
    c.commit()
    r = c.execute("SELECT * FROM webshell WHERE id=?", (wid,)).fetchone()
    return {"ok": True, "webshell": dict(r)}


def cmd_tunnel_list(a):
    """列隧道。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM tunnel WHERE engagement=?"
    vals = [eid]
    st = (a.get("status") or "").strip()
    if st and st != "all":
        sql += " AND status=?"
        vals.append(st)
    sql += " ORDER BY created_at DESC"
    rows = [dict(r) for r in c.execute(sql, vals)]
    return {"ok": True, "engagement": eid, "count": len(rows), "tunnels": rows}


def cmd_tunnel_update(a):
    """改一条隧道。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    tid = R.to_int(a.get("id") or a.get("tunnel_id"), 0)
    if tid <= 0:
        raise R.ToolError("缺少必填参数 id（隧道记录 id）")
    row = c.execute("SELECT * FROM tunnel WHERE id=? AND engagement=?", (tid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到记录：" + str(tid)}
    sets, vals = [], []
    for col in ("status", "kind", "listen", "entry", "reach", "entry_kind",
                "command", "note", "pid", "check_note"):
        v = a.get(col)
        if v is not None and str(v).strip() != "":
            sets.append(col + "=?")
            vals.append(str(v).strip())
    if not sets:
        return {"ok": False, "error": "没有要改的字段"}
    sets.append("updated_at=?")
    vals.append(C.now())
    vals.append(tid)
    c.execute("UPDATE tunnel SET " + ", ".join(sets) + " WHERE id=?", vals)
    c.commit()
    r = c.execute("SELECT * FROM tunnel WHERE id=?", (tid,)).fetchone()
    return {"ok": True, "tunnel": dict(r)}


# ── 截图 ───────────────────────────────────────────────────────────────────


def shots_dir():
    d = os.path.join(C.ROOT, "data", "shots")
    os.makedirs(d, exist_ok=True)
    return d


def cmd_shot_add(a):
    """登记一张截图：从本机路径拷进插件目录，或从 base64 直接落盘。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    src = (a.get("path") or "").strip()
    b64 = (a.get("data_base64") or "").strip()
    if not src and not b64:
        raise R.ToolError("path 与 data_base64 至少给一个")
    label = (a.get("label") or "").strip()
    kind = (a.get("kind") or "screenshot").strip()
    if b64:
        if b64.startswith("data:"):
            b64 = b64.split(",", 1)[-1]
        try:
            raw = base64.b64decode(b64)
        except Exception as e:
            raise R.ToolError("data_base64 不是合法 base64：" + str(e))
    else:
        if not os.path.isfile(src):
            raise R.ToolError("找不到文件：" + src)
        with open(src, "rb") as f:
            raw = f.read()
    digest = hashlib.sha256(raw).hexdigest()
    ext = os.path.splitext(src)[1] if src else ".png"
    if ext.lower() not in (".png", ".jpg", ".jpeg", ".webp", ".gif"):
        ext = ".png"
    fname = digest[:16] + ext
    dest = os.path.join(shots_dir(), fname)
    if not os.path.exists(dest):
        with open(dest, "wb") as f:
            f.write(raw)
    mime = "image/png" if ext == ".png" else "image/jpeg"
    c.execute(
        "INSERT INTO shot(engagement,point_code,hit_id,asset_id,vuln_id,target,label,note,"
        "file,kind,mime,bytes,sha256,captured_at,found_by_agent,agent,created_at) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(engagement,file) DO UPDATE SET "
        "label=excluded.label, note=excluded.note, point_code=excluded.point_code",
        (eid, (a.get("point_code") or ""), R.to_int(a.get("hit_id"), 0) or None,
         R.to_int(a.get("asset_id"), 0) or None, R.to_int(a.get("vuln_id"), 0) or None,
         (a.get("target") or ""), label, (a.get("note") or ""), fname, kind, mime,
         len(raw), digest, (a.get("captured_at") or C.now()), (a.get("agent") or ""),
         (a.get("agent") or ""), C.now()))
    c.commit()
    r = c.execute("SELECT * FROM shot WHERE engagement=? AND file=?", (eid, fname)).fetchone()
    return {"ok": True, "shot": dict(r), "abs_path": dest}


def cmd_shot_list(a):
    """列截图。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM shot WHERE engagement=?"
    vals = [eid]
    for col, key in (("point_code", "point_code"), ("target", "target")):
        v = (a.get(key) or "").strip()
        if v:
            sql += " AND " + col + "=?"
            vals.append(v)
    hid = R.to_int(a.get("hit_id"), 0)
    if hid > 0:
        sql += " AND hit_id=?"
        vals.append(hid)
    sql += " ORDER BY created_at DESC LIMIT ?"
    vals.append(R.to_int(a.get("limit"), 100))
    rows = []
    for r in c.execute(sql, vals):
        d = dict(r)
        d["abs_path"] = os.path.join(shots_dir(), d["file"])
        d["exists"] = os.path.isfile(d["abs_path"])
        rows.append(d)
    return {"ok": True, "engagement": eid, "count": len(rows), "shots": rows}


def cmd_shot_delete(a):
    """删一张截图（连文件一起删；给 keep_file=true 只删记录）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sid = R.to_int(a.get("id") or a.get("shot_id"), 0)
    if sid <= 0:
        raise R.ToolError("缺少必填参数 id（截图记录 id）")
    row = c.execute("SELECT * FROM shot WHERE id=? AND engagement=?", (sid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到截图记录：" + str(sid)}
    removed = False
    if not R.truthy(a.get("keep_file")):
        p = os.path.join(shots_dir(), row["file"])
        if os.path.isfile(p):
            try:
                os.remove(p)
                removed = True
            except Exception:
                pass
    c.execute("DELETE FROM shot WHERE id=?", (sid,))
    c.commit()
    return {"ok": True, "shot_id": sid, "file_removed": removed}


# ── 计分补充 ───────────────────────────────────────────────────────────────


def cmd_score_point_save(a):
    """自建 / 修改一个得分点（builtin=0）。内置点不能改分值，只能启停。"""
    c = C.connect(); C.init_db(c)
    code = R.require(a.get("code"), "code")
    row = c.execute("SELECT * FROM score_point WHERE code=?", (code,)).fetchone()
    if row is not None and row["builtin"] == 1:
        en = R.truthy(a.get("enabled")) if a.get("enabled") is not None else (row["enabled"] == 1)
        c.execute("UPDATE score_point SET enabled=?, updated_at=? WHERE code=?",
                  (1 if en else 0, C.now(), code))
        c.commit()
        return {"ok": True, "code": code, "builtin": True,
                "note": "内置得分点的分值由规则锁定，只改了启用状态", "enabled": en}
    name = R.require(a.get("name"), "name")
    pts = R.to_int(a.get("points"), 0)
    cap = R.to_int(a.get("cap"), 0)
    scope = (a.get("dedup_scope") or "service").strip()
    c.execute(
        "INSERT INTO score_point(code,name,category,points,cap,dedup_scope,rule,src,"
        "description,tier,builtin,enabled,created_at,updated_at) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,0,1,?,?) ON CONFLICT(code) DO UPDATE SET "
        "name=excluded.name, category=excluded.category, points=excluded.points, "
        "cap=excluded.cap, dedup_scope=excluded.dedup_scope, description=excluded.description, "
        "tier=excluded.tier, updated_at=excluded.updated_at",
        (code, name, (a.get("category") or "自建"), pts, cap, scope,
         R.to_int(a.get("rule"), 0), R.to_int(a.get("src"), 0),
         (a.get("description") or ""), (a.get("tier") or ""), C.now(), C.now()))
    c.commit()
    r = c.execute("SELECT * FROM score_point WHERE code=?", (code,)).fetchone()
    return {"ok": True, "point": dict(r)}


# ── 资产关系边 ─────────────────────────────────────────────────────────────


def cmd_asset_edge_add(a):
    """加一条关系边（资产 → 资产 / 资产 → 漏洞 …）。攻击路径推演靠它。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    src_kind = (a.get("src_kind") or "asset").strip()
    src_id = R.require(a.get("src_id"), "src_id")
    dst_kind = (a.get("dst_kind") or "asset").strip()
    dst_id = R.require(a.get("dst_id"), "dst_id")
    rel = (a.get("relation") or "reachable").strip()
    c.execute(
        "INSERT INTO edge(engagement,src_kind,src_id,dst_kind,dst_id,relation,"
        "confidence,first_seen,last_seen,note) VALUES(?,?,?,?,?,?,?,?,?,?) "
        "ON CONFLICT(engagement,src_kind,src_id,dst_kind,dst_id,relation) DO UPDATE SET "
        "confidence=excluded.confidence, last_seen=excluded.last_seen, note=excluded.note",
        (eid, src_kind, str(src_id), dst_kind, str(dst_id), rel,
         R.to_float(a.get("confidence"), 1.0), C.now(), C.now(), (a.get("note") or "")))
    c.commit()
    return {"ok": True, "engagement": eid, "edge": "%s:%s --%s--> %s:%s" % (
            src_kind, src_id, rel, dst_kind, dst_id)}