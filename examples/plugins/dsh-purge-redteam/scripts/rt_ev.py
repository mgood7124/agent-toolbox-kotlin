# -*- coding: utf-8 -*-
"""证据链（对齐上游 redteam_evidence_* / unverified_count）。

上游的 evidence-ledger 是一个**可验证断言账本**：每条证据记「操作 + 参数 + 结果 + 置信度 + 权威来源」，
并对参数与结果各算一个哈希，用来判定「这是不是同一个事实被重复记了两遍」。

本移植保留了核心语义：
  - 哈希口径一致（参数与结果各算一个稳定摘要）；
  - 五档 confidence（claimed / observed / derived / inferred）+ 六档 authority；
  - verify 把一条证据标成「已复核」，supersede 用新证据覆盖旧结论；
  - unverified_count 统计还没复核的条数 —— 这是上游报告里「证据充分性」的判据。

刻意不做的：上游把证据与面板、报告渲染耦合在一起。这里只保留数据与判定。
"""

import hashlib
import json
import time

import rt_core as C
import rt_rt as R


CONFIDENCE = ("claimed", "observed", "derived", "inferred")
AUTHORITY = ("tool-output", "database-record", "screenshot", "request-replay",
             "subagent-report", "operator-input")


def _stable(v):
    """稳定序列化：键排序 + 不转义，保证同一次输入永远得到同一个哈希。"""
    if v is None:
        return "null"
    if isinstance(v, str):
        try:
            v = json.loads(v)
        except Exception:
            pass
    return json.dumps(v, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _sha(v):
    return hashlib.sha256(_stable(v).encode("utf-8")).hexdigest()[:32]


def _ev_id(operation, phash, rhash):
    return "ev-" + hashlib.sha256((operation + phash + rhash).encode("utf-8")).hexdigest()[:24]


def cmd_evidence_record(a):
    """记一条证据。同一操作 + 同一参数 + 同一结果重复记录时返回原 id（幂等）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    op = R.require(a.get("operation"), "operation")
    result = a.get("result")
    if result is None or str(result).strip() in ("", "null"):
        raise R.ToolError("缺少必填参数 result（规范化结果 JSON）")
    params = a.get("parameters") or {}
    phash = _sha(params)
    rhash = _sha(result)
    evid = _ev_id(op, phash, rhash)
    conf = (a.get("confidence") or "inferred").strip()
    auth = (a.get("authority") or "tool-output").strip()
    if conf not in CONFIDENCE:
        raise R.ToolError("confidence 只接受 " + "/".join(CONFIDENCE) + "，收到 " + conf)
    if auth not in AUTHORITY:
        raise R.ToolError("authority 只接受 " + "/".join(AUTHORITY) + "，收到 " + auth)
    limits = R.jload(a.get("limitations"), []) or []
    old = c.execute("SELECT id FROM evidence WHERE id=?", (evid,)).fetchone()
    if old:
        return {"ok": True, "evidence_id": evid, "duplicate": True,
                "note": "同一操作/参数/结果的证据已存在，未重复写入"}
    c.execute(
        "INSERT INTO evidence(id,engagement,operation,parameters_hash,result_hash,"
        "parameters,result,confidence,authority,limitations,status,recorded_by,recorded_at) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (evid, eid, op, phash, rhash, _stable(params), _stable(result),
         conf, auth, _stable(limits), "recorded", (a.get("agent") or ""), C.now()))
    c.commit()
    return {"ok": True, "evidence_id": evid, "engagement": eid, "operation": op,
            "confidence": conf, "authority": auth, "status": "recorded"}


def cmd_evidence_verify(a):
    """复核证据：把状态推到 verified，并记下复核人与时间。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    evid = R.require(a.get("evidence_id") or a.get("id"), "evidence_id")
    row = c.execute("SELECT * FROM evidence WHERE id=? AND engagement=?", (evid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到证据：" + evid}
    note = (a.get("note") or "").strip()
    conf = (a.get("confidence") or row["confidence"]).strip()
    if conf not in CONFIDENCE:
        raise R.ToolError("confidence 只接受 " + "/".join(CONFIDENCE))
    c.execute("UPDATE evidence SET status='verified', verified_at=?, verified_by=?, "
              "confidence=?, limitations=? WHERE id=?",
              (C.now(), (a.get("agent") or note or "operator"), conf,
               _stable(R.jload(a.get("limitations"), []) or []), evid))
    c.commit()
    return {"ok": True, "evidence_id": evid, "status": "verified", "confidence": conf}


def cmd_evidence_upgrade(a):
    """用一条新证据覆盖旧结论（旧记录标 superseded，不删）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    old = R.require(a.get("evidence_id") or a.get("id"), "evidence_id（被覆盖的那条）")
    new = R.require(a.get("by") or a.get("new_evidence_id"), "by（新证据 id）")
    o = c.execute("SELECT * FROM evidence WHERE id=? AND engagement=?", (old, eid)).fetchone()
    n = c.execute("SELECT * FROM evidence WHERE id=? AND engagement=?", (new, eid)).fetchone()
    if o is None:
        return {"ok": False, "error": "找不到被覆盖的证据：" + old}
    if n is None:
        return {"ok": False, "error": "找不到新证据：" + new}
    c.execute("UPDATE evidence SET status='superseded', superseded_by=? WHERE id=?", (new, old))
    c.execute("UPDATE evidence SET status='verified', verified_at=?, verified_by=? WHERE id=?",
              (C.now(), (a.get("agent") or "operator"), new))
    c.commit()
    return {"ok": True, "superseded": old, "by": new,
            "note": "旧证据保留在库里（可追溯），状态已标 superseded"}


def cmd_evidence_list(a):
    """列证据：可按状态、操作名、置信度过滤。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT id,operation,confidence,authority,status,recorded_at,verified_at FROM evidence WHERE engagement=?"
    vals = [eid]
    for col, key in (("status", "status"), ("operation", "operation"),
                     ("confidence", "confidence")):
        v = (a.get(key) or "").strip()
        if v and v != "all":
            sql += " AND " + col + "=?"
            vals.append(v)
    sql += " ORDER BY recorded_at DESC LIMIT ?"
    vals.append(R.to_int(a.get("limit"), 100))
    rows = [dict(r) for r in c.execute(sql, vals)]
    for r in rows:
        r.pop("parameters", None)
        r.pop("result", None)
    return {"ok": True, "engagement": eid, "count": len(rows), "evidence": rows}


def cmd_unverified_count(a):
    """统计未复核的证据条数（报告的「证据充分性」判据）。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    n = c.execute("SELECT COUNT(*) FROM evidence WHERE engagement=? AND status='recorded'",
                  (eid,)).fetchone()[0]
    by_conf = {r[0]: r[1] for r in c.execute(
        "SELECT confidence, COUNT(*) FROM evidence WHERE engagement=? AND status='recorded' "
        "GROUP BY confidence", (eid,))}
    total = c.execute("SELECT COUNT(*) FROM evidence WHERE engagement=?", (eid,)).fetchone()[0]
    return {"ok": True, "engagement": eid, "unverified": n, "total": total,
            "by_confidence": by_conf,
            "hint": ("证据都已复核" if n == 0 else "还有 %d 条记录没复核，报告前建议逐条 verify" % n)}