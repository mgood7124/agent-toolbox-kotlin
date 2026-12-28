# -*- coding: utf-8 -*-
"""资产 / 漏洞 / 凭据 / 访问 / 入口 等工具的落库实现。"""

import re
import socket
import sys
import time

import rt_core as C
import rt_rt as R


def cmd_preflight(a):
    c = C.connect(); C.init_db(c)
    cur = R.read_state().get("current")
    eng = None
    if cur:
        r = c.execute("SELECT * FROM engagement WHERE id=?", (cur,)).fetchone()
        eng = dict(r) if r else None
    key = cur or "-"
    pts = c.execute("SELECT COUNT(*) FROM score_point").fetchone()[0]
    assets = c.execute("SELECT COUNT(*) FROM asset WHERE engagement=?", (key,)).fetchone()[0]
    hits = c.execute("SELECT COUNT(*) FROM score_hit WHERE engagement=?", (key,)).fetchone()[0]
    return {
        "ok": True, "python": sys.version.split()[0], "db": C.DB_PATH,
        "plugin_root": C.ROOT, "score_points": pts,
        "current_engagement": eng, "asset_count": assets, "score_hit_count": hits,
        "next": ("调用 redteam_engagement_open 建靶标" if not eng
                 else "用 redteam_asset_add 落资产；技能文档在技能列表里（redteam-*）"),
    }


def cmd_engagement_open(a):
    """打开/创建靶标；**同名复用**。

    上游 openEngagement(name) 按单位名查找已有靶标，找到就复用它的资产库。
本移植早先每次调用都新建一个 id，于是同一个单位被点开三次就有三个空靶标，
而「当前靶标」指针只指向最后一个 —— 前面写进去的资产、漏洞、证据全看不见。
这不是显示问题，是数据分流。现在按名字去重：

      - 传了 engagement（id）→ 按 id upsert，明确指定就不猜；
      - 没传 id → 先按 name 找；找到就更新 scope/note 并复用，找不到才新建。
    """
    c = C.connect(); C.init_db(c)
    name = R.require(a.get("name"), "name")
    explicit = (a.get("engagement") or "").strip()
    scope = (a.get("scope") or "").strip()
    note = (a.get("note") or "").strip()
    reused = False

    if explicit:
        eid = explicit
    else:
        row = c.execute("SELECT id FROM engagement WHERE name=? ORDER BY created_at LIMIT 1",
                        (name,)).fetchone()
        eid = row["id"] if row else ("eng-" + str(int(time.time() * 1000)))
        reused = bool(row)

    # scope / note 只在这次真的给了值时才覆盖：重复 open 不该把已有的授权范围抹成空串。
    c.execute(
        "INSERT INTO engagement(id,name,scope,note,created_at,updated_at) VALUES(?,?,?,?,?,?) "
        "ON CONFLICT(id) DO UPDATE SET name=excluded.name, updated_at=excluded.updated_at",
        (eid, name, scope, note, C.now(), C.now()))
    if scope:
        c.execute("UPDATE engagement SET scope=? WHERE id=?", (scope, eid))
    if note:
        c.execute("UPDATE engagement SET note=? WHERE id=?", (note, eid))
    c.commit()
    R.write_state(dict(R.read_state(), current=eid))
    res = {"ok": True, "engagement": eid, "name": name, "current": eid}
    if reused:
        res["reused"] = True
        res["note"] = "同名靶标已存在，复用它的资产库（没有新建）"
    return res


def cmd_engagement_list(a):
    c = C.connect(); C.init_db(c)
    limit = R.to_int(a.get("limit"), 20)
    rows = []
    for r in c.execute("SELECT * FROM engagement ORDER BY created_at DESC LIMIT ?", (limit,)):
        e = dict(r)
        e["assets"] = c.execute("SELECT COUNT(*) FROM asset WHERE engagement=?", (e["id"],)).fetchone()[0]
        e["hits"] = c.execute("SELECT COUNT(*) FROM score_hit WHERE engagement=?", (e["id"],)).fetchone()[0]
        rows.append(e)
    return {"ok": True, "current": R.read_state().get("current"), "count": len(rows), "engagements": rows}


def cmd_asset_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    ip = R.require(a.get("ip"), "ip")
    prov = R.require(a.get("provenance"), "provenance")
    if prov not in ("passive", "active"):
        raise R.ToolError("provenance 只能是 passive 或 active")
    ts = C.now()
    c.execute("INSERT INTO asset(engagement,ip,state,primary_name,provenance,tool,first_seen,last_seen,created_at) "
              "VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(engagement,ip) DO UPDATE SET "
              "last_seen=excluded.last_seen, "
              "state=CASE WHEN excluded.state != 'unknown' THEN excluded.state ELSE asset.state END, "
              "primary_name=COALESCE(NULLIF(excluded.primary_name,''), asset.primary_name)",
              (eid, ip, a.get("state") or "unknown", a.get("primary_name") or "", prov,
               a.get("tool") or "", a.get("first_seen") or ts, ts, ts))
    asset_id = c.execute("SELECT id FROM asset WHERE engagement=? AND ip=?", (eid, ip)).fetchone()[0]
    for nm in (R.jload(a.get("names"), []) or []):
        if not isinstance(nm, dict) or not nm.get("name"):
            continue
        c.execute("INSERT OR IGNORE INTO asset_name(asset_id,name,kind,provenance,tool) VALUES(?,?,?,?,?)",
                  (asset_id, nm.get("name"), nm.get("kind") or "domain", prov, a.get("tool") or ""))
    added = 0
    for pt in (R.jload(a.get("ports"), []) or []):
        if not isinstance(pt, dict):
            continue
        pnum = R.to_int(pt.get("port"))
        if pnum <= 0:
            continue
        added += 1
        c.execute("INSERT INTO port(asset_id,proto,port,service,product,version,banner,url,title,provenance,tool) "
                  "VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(asset_id,proto,port) DO UPDATE SET "
                  "service=COALESCE(NULLIF(excluded.service,''), port.service), "
                  "product=COALESCE(NULLIF(excluded.product,''), port.product), "
                  "version=COALESCE(NULLIF(excluded.version,''), port.version), "
                  "banner=COALESCE(NULLIF(excluded.banner,''), port.banner), "
                  "url=COALESCE(NULLIF(excluded.url,''), port.url), "
                  "title=COALESCE(NULLIF(excluded.title,''), port.title)",
                  (asset_id, pt.get("proto") or "tcp", pnum, pt.get("service") or "",
                   pt.get("product") or "", pt.get("version") or "", pt.get("banner") or "",
                   pt.get("url") or "", pt.get("title") or "", prov, pt.get("tool") or a.get("tool") or ""))
        pid = c.execute("SELECT id FROM port WHERE asset_id=? AND proto=? AND port=?",
                        (asset_id, pt.get("proto") or "tcp", pnum)).fetchone()[0]
        for fp in (pt.get("fingerprints") or []):
            if not isinstance(fp, dict):
                continue
            c.execute("INSERT INTO fingerprint(asset_id,port_id,category,vendor,product,version,evidence,confidence) "
                      "VALUES(?,?,?,?,?,?,?,?)",
                      (asset_id, pid, fp.get("category") or "", fp.get("vendor") or "",
                       fp.get("product") or "", fp.get("version") or "",
                       fp.get("evidence") or "", R.to_float(fp.get("confidence"), 0)))
    c.commit()
    n_names = c.execute("SELECT COUNT(*) FROM asset_name WHERE asset_id=?", (asset_id,)).fetchone()[0]
    n_ports = c.execute("SELECT COUNT(*) FROM port WHERE asset_id=?", (asset_id,)).fetchone()[0]
    return {"ok": True, "engagement": eid, "asset_id": asset_id, "ip": ip,
            "names": n_names, "ports": n_ports, "reported_ports": added}


def cmd_asset_query(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    limit = R.to_int(a.get("limit"), 50)
    kw = (a.get("keyword") or "").strip()
    sql = "SELECT * FROM asset WHERE engagement=?"
    args = [eid]
    if kw:
        sql += (" AND (ip LIKE ? OR primary_name LIKE ? OR id IN ("
                "SELECT asset_id FROM port WHERE title LIKE ? OR url LIKE ? OR service LIKE ?))")
        like = "%" + kw + "%"
        args += [like, like, like, like, like]
    if a.get("test_status"):
        sql += " AND test_status=?"
        args.append(a["test_status"])
    sql += " ORDER BY id DESC LIMIT ?"
    args.append(limit)
    out = []
    for r in c.execute(sql, args):
        d = dict(r)
        ports = [dict(x) for x in c.execute(
            "SELECT port,proto,service,product,version,url,title FROM port WHERE asset_id=? ORDER BY port",
            (r["id"],))]
        if a.get("port"):
            want = R.to_int(a.get("port"))
            ports = [p for p in ports if p["port"] == want]
            if not ports:
                continue
        d["ports"] = ports
        out.append(d)
    return {"ok": True, "engagement": eid, "count": len(out), "assets": out}


def cmd_asset_test(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    ip = R.require(a.get("ip"), "ip")
    row = c.execute("SELECT * FROM asset WHERE engagement=? AND ip=?", (eid, ip)).fetchone()
    if row is None:
        raise R.ToolError("资产不存在：" + ip + "（先用 redteam_asset_add 落库）")
    status = (a.get("status") or "").strip()
    notes = (a.get("notes") or "").strip()
    surface = (a.get("surface") or "").strip()
    old_notes = row["test_notes"] or ""
    new_notes = (old_notes + "\n" + C.now() + " " + notes).strip() if notes else old_notes
    old_surface = row["test_surface"] or ""
    new_surface = (old_surface + "\n" + surface).strip() if surface else old_surface
    blocked = row["blocked_count"] or 0
    if R.truthy(a.get("blocked")):
        blocked += 1
    c.execute("UPDATE asset SET test_status=?, test_notes=?, test_surface=?, blocked_count=?, "
              "test_updated_at=? WHERE id=?",
              (status or row["test_status"], new_notes, new_surface, blocked, C.now(), row["id"]))
    c.commit()
    return {"ok": True, "ip": ip, "test_status": status or row["test_status"], "blocked_count": blocked}


def cmd_asset_stats(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))

    def n(sql):
        return c.execute(sql, (eid,)).fetchone()[0]

    by_status = {r[0]: r[1] for r in c.execute(
        "SELECT test_status, COUNT(*) FROM asset WHERE engagement=? GROUP BY test_status", (eid,))}
    top_ports = [{"port": r[0], "count": r[1]} for r in c.execute(
        "SELECT p.port, COUNT(*) FROM port p JOIN asset x ON x.id=p.asset_id WHERE x.engagement=? "
        "GROUP BY p.port ORDER BY 2 DESC LIMIT 15", (eid,))]
    return {"ok": True, "engagement": eid,
            "assets": n("SELECT COUNT(*) FROM asset WHERE engagement=?"),
            "ports": n("SELECT COUNT(*) FROM port p JOIN asset x ON x.id=p.asset_id WHERE x.engagement=?"),
            "vulns": n("SELECT COUNT(*) FROM vuln WHERE engagement=?"),
            "credentials": n("SELECT COUNT(*) FROM credential WHERE engagement=?"),
            "access": n("SELECT COUNT(*) FROM access_session WHERE engagement=?"),
            "webshells": n("SELECT COUNT(*) FROM webshell WHERE engagement=?"),
            "tunnels": n("SELECT COUNT(*) FROM tunnel WHERE engagement=?"),
            "steps": n("SELECT COUNT(*) FROM attack_step WHERE engagement=?"),
            "by_test_status": by_status, "top_ports": top_ports}


def cmd_vuln_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    target = R.require(a.get("target"), "target")
    title = R.require(a.get("title"), "title")
    asset_id = None
    m = re.match(r"^\s*(?:[a-z]+://)?([^/\s:]+)", target)
    if m:
        r = c.execute("SELECT id FROM asset WHERE engagement=? AND (ip=? OR primary_name=?)",
                      (eid, m.group(1), m.group(1))).fetchone()
        asset_id = r[0] if r else None
    c.execute("INSERT INTO vuln(engagement,asset_id,target,title,cve,severity,status,evidence,source,gained,found_at) "
              "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
              (eid, asset_id, target, title, a.get("cve") or "", (a.get("severity") or "info").lower(),
               "open", a.get("evidence") or "", a.get("source") or "", a.get("gained") or "", C.now()))
    c.commit()
    return {"ok": True, "id": c.execute("SELECT last_insert_rowid()").fetchone()[0], "asset_id": asset_id}


def cmd_vuln_query(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    limit = R.to_int(a.get("limit"), 50)
    sql = "SELECT * FROM vuln WHERE engagement=?"
    args = [eid]
    if a.get("severity"):
        sql += " AND severity=?"
        args.append(a["severity"].lower())
    if (a.get("keyword") or "").strip():
        like = "%" + a["keyword"].strip() + "%"
        sql += " AND (title LIKE ? OR cve LIKE ? OR target LIKE ?)"
        args += [like, like, like]
    sql += " ORDER BY id DESC LIMIT ?"
    args.append(limit)
    rows = [dict(r) for r in c.execute(sql, args)]
    return {"ok": True, "engagement": eid, "count": len(rows), "vulns": rows}


def cmd_credential_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    host = R.require(a.get("host"), "host")
    user = R.require(a.get("username"), "username")
    st = (a.get("secret_type") or "password").strip()
    c.execute("INSERT INTO credential(engagement,host,username,secret_type,secret_value,privilege,source,tool,note,found_at) "
              "VALUES(?,?,?,?,?,?,?,?,?,?) "
              "ON CONFLICT(engagement,host,username,secret_type) DO UPDATE SET "
              "secret_value=COALESCE(NULLIF(excluded.secret_value,''), credential.secret_value), "
              "privilege=excluded.privilege, source=excluded.source, note=excluded.note, "
              "found_at=excluded.found_at",
              (eid, host, user, st, a.get("secret_value") or "", (a.get("privilege") or "unknown"),
               a.get("source") or "", a.get("tool") or "", a.get("note") or "", C.now()))
    c.commit()
    return {"ok": True, "engagement": eid, "host": host, "username": user, "secret_type": st}


def cmd_credential_list(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM credential WHERE engagement=?"
    args = [eid]
    if a.get("host"):
        sql += " AND host LIKE ?"
        args.append("%" + a["host"] + "%")
    sql += " ORDER BY id DESC LIMIT ?"
    args.append(R.to_int(a.get("limit"), 100))
    rows = [dict(r) for r in c.execute(sql, args)]
    return {"ok": True, "engagement": eid, "count": len(rows), "credentials": rows}


def cmd_access_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    host = R.require(a.get("host"), "host")
    c.execute("INSERT INTO access_session(engagement,host,username,method,privilege,session_ref,note,obtained_at) "
              "VALUES(?,?,?,?,?,?,?,?)",
              (eid, host, a.get("username") or "", a.get("method") or "", a.get("privilege") or "",
               a.get("session_ref") or "", a.get("note") or "", C.now()))
    c.commit()
    return {"ok": True, "id": c.execute("SELECT last_insert_rowid()").fetchone()[0]}


def cmd_access_list(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM access_session WHERE engagement=?"
    args = [eid]
    if a.get("host"):
        sql += " AND host LIKE ?"
        args.append("%" + a["host"] + "%")
    sql += " ORDER BY id DESC LIMIT ?"
    args.append(R.to_int(a.get("limit"), 100))
    rows = [dict(r) for r in c.execute(sql, args)]
    return {"ok": True, "engagement": eid, "count": len(rows), "sessions": rows}


def cmd_webshell_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    url = R.require(a.get("url"), "url")
    pk = a.get("pass_key") or ""
    c.execute("INSERT INTO webshell(engagement,url,shell_type,pass_key,privilege,status,note,created_at) "
              "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(engagement,url,pass_key) DO UPDATE SET "
              "privilege=excluded.privilege, note=excluded.note",
              (eid, url, a.get("shell_type") or "", pk, a.get("privilege") or "", "unknown",
               a.get("note") or "", C.now()))
    c.commit()
    return {"ok": True, "engagement": eid, "url": url}


def cmd_tunnel_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    kind = R.require(a.get("kind"), "kind")
    ek = (a.get("entry_kind") or "").strip()
    warn = ""
    if ek == "self-only":
        warn = "entry_kind=self-only：只在自己服务器上开的代理不算跨越靶标边界，不能据此记边界突破分"
    elif not ek:
        warn = "未填 entry_kind：计分时要能说清目标侧那一端，否则按「待确认」处理"
    c.execute("INSERT INTO tunnel(engagement,kind,listen,entry,reach,entry_kind,command,note,status,created_at) "
              "VALUES(?,?,?,?,?,?,?,?,?,?)",
              (eid, kind, a.get("listen") or "", a.get("entry") or "", a.get("reach") or "", ek,
               a.get("command") or "", a.get("note") or "", "unknown", C.now()))
    c.commit()
    return {"ok": True, "id": c.execute("SELECT last_insert_rowid()").fetchone()[0], "warning": warn}


def cmd_entry_list(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    shells = [dict(r) for r in c.execute("SELECT * FROM webshell WHERE engagement=?", (eid,))]
    tunnels = [dict(r) for r in c.execute("SELECT * FROM tunnel WHERE engagement=?", (eid,))]
    return {"ok": True, "engagement": eid, "webshells": shells, "tunnels": tunnels}


def cmd_entry_check(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    target = R.require(a.get("target"), "target")
    kind = (a.get("kind") or "tunnel").strip()
    t = re.sub(r"^[a-z][a-z0-9+.\-]*://", "", target)
    hostport = t.split("/")[0]
    if ":" in hostport:
        host, _, ps = hostport.rpartition(":")
        port = R.to_int(ps, 80)
    else:
        host, port = hostport, 80
    alive, detail = False, ""
    started = time.time()
    try:
        s = socket.create_connection((host, port), timeout=5)
        s.settimeout(3)
        try:
            if kind == "tunnel":
                s.sendall(b"\x05\x01\x00")
                data = s.recv(2)
                alive = len(data) >= 1 and data[0] == 5
                detail = "socks5 应答 " + data.hex()
            else:
                alive = True
                detail = "TCP 可连"
        except Exception as e:
            alive = True
            detail = "TCP 可连，探测未得应答: " + str(e)
        s.close()
    except Exception as e:
        detail = "连接失败: " + str(e)
    ms = int((time.time() - started) * 1000)
    if kind == "tunnel":
        c.execute("UPDATE tunnel SET status=?, check_note=? WHERE engagement=? AND listen=?",
                  ("alive" if alive else "dead", detail, eid, target))
    else:
        c.execute("UPDATE webshell SET status=?, check_note=? WHERE engagement=? AND url=?",
                  ("alive" if alive else "dead", detail, eid, target))
    c.commit()
    return {"ok": True, "target": target, "alive": alive, "latency_ms": ms, "detail": detail}


def cmd_http_evidence_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    url = R.require(a.get("url"), "url")
    c.execute("INSERT INTO http_evidence(engagement,vuln_id,asset_id,label,method,url,status,request,response,note,captured_at) "
              "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
              (eid, None, None, a.get("label") or "", a.get("method") or "GET", url,
               R.to_int(a.get("status"), 0), a.get("request") or "", a.get("response") or "",
               a.get("note") or "", C.now()))
    c.commit()
    return {"ok": True, "id": c.execute("SELECT last_insert_rowid()").fetchone()[0]}


def cmd_step_add(a):
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    stage = R.require(a.get("stage"), "stage")
    title = R.require(a.get("title"), "title")
    seq = c.execute("SELECT COALESCE(MAX(seq),0)+1 FROM attack_step WHERE engagement=?",
                    (eid,)).fetchone()[0]
    c.execute("INSERT INTO attack_step(engagement,seq,stage,title,detail,tool,result,evidence_ref,recorded_at) "
              "VALUES(?,?,?,?,?,?,?,?,?)",
              (eid, seq, stage, title, a.get("detail") or "", a.get("tool") or "",
               a.get("result") or "", a.get("evidence_ref") or "", C.now()))
    c.commit()
    return {"ok": True, "seq": seq}


def cmd_asset_link(a):
    """建一条实体关系（资产图谱）。同一对端点 + 同一关系幂等，重复写不产生重复边。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    src_kind = R.require(a.get("src_kind"), "src_kind")
    src_id = R.require(a.get("src_id"), "src_id")
    dst_kind = R.require(a.get("dst_kind"), "dst_kind")
    dst_id = R.require(a.get("dst_id"), "dst_id")
    relation = R.require(a.get("relation"), "relation")
    c.execute("INSERT INTO edge(engagement,src_kind,src_id,dst_kind,dst_id,relation,note,created_at) "
              "VALUES(?,?,?,?,?,?,?,?) "
              "ON CONFLICT(engagement,src_kind,src_id,dst_kind,dst_id,relation) DO UPDATE SET "
              "note=COALESCE(NULLIF(excluded.note,''), edge.note)",
              (eid, src_kind, src_id, dst_kind, dst_id, relation, a.get("note") or "", C.now()))
    c.commit()
    return {"ok": True, "engagement": eid,
            "edge": src_id + " -[" + relation + "]-> " + dst_id}
