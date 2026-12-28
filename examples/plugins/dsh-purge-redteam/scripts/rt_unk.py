# -*- coding: utf-8 -*-
"""未解之谜（对齐上游 redteam_unknown_*）。

上游把「已知自己不知道的事」当成一等公民：一条 unknown 记问题、严重度、该领域、建议的验证手段，
解决后写答案。这样报告里能明确列出「哪些还没查清」，而不是假装什么都知道了。
"""

import rt_core as C
import rt_rt as R


SEVERITY = ("low", "medium", "high", "critical")


def cmd_unknown_record(a):
    """记一条未解之谜。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    q = R.require(a.get("question"), "question")
    sev = (a.get("severity") or "medium").strip()
    if sev not in SEVERITY:
        raise R.ToolError("severity 只接受 " + "/".join(SEVERITY) + "，收到 " + sev)
    ctx = a.get("context")
    if ctx is not None and not isinstance(ctx, str):
        ctx = R.jload(ctx, ctx)
        ctx = str(ctx)
    ev_ids = R.jload(a.get("supporting_ev_ids"), []) or []
    cur = c.execute(
        "INSERT INTO unknown(engagement,question,context,severity,domain,recommended_probe,"
        "supporting_ev_ids,status,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
        (eid, q, ctx or "", sev, (a.get("domain") or "").strip(),
         (a.get("recommended_probe") or "").strip(),
         ",".join(str(x) for x in ev_ids), "open", C.now()))
    c.commit()
    uid = cur.lastrowid
    return {"ok": True, "engagement": eid, "unknown_id": uid, "question": q, "severity": sev}


def cmd_unknown_resolve(a):
    """解一条：写答案并把状态推到 resolved。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    uid = R.to_int(a.get("id") or a.get("unknown_id"), 0)
    if uid <= 0:
        raise R.ToolError("缺少必填参数 id（未解之谜 id）")
    row = c.execute("SELECT * FROM unknown WHERE id=? AND engagement=?", (uid, eid)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到记录：" + str(uid)}
    ans = R.require(a.get("answer"), "answer")
    c.execute("UPDATE unknown SET status='resolved', answer=?, resolved_at=? WHERE id=?",
              (ans, C.now(), uid))
    c.commit()
    return {"ok": True, "unknown_id": uid, "status": "resolved", "answer": ans}


def cmd_unknown_list(a):
    """列未解之谜：默认只看未解决的。"""
    c = C.connect(); C.init_db(c)
    eid = R.resolve_engagement(c, a.get("engagement"))
    sql = "SELECT * FROM unknown WHERE engagement=?"
    vals = [eid]
    st = (a.get("status") or "open").strip()
    if st and st != "all":
        sql += " AND status=?"
        vals.append(st)
    sev = (a.get("severity") or "").strip()
    if sev:
        sql += " AND severity=?"
        vals.append(sev)
    sql += " ORDER BY CASE severity WHEN 'critical' THEN 0 WHEN 'high' THEN 1 WHEN 'medium' THEN 2 ELSE 3 END, created_at"
    rows = [dict(r) for r in c.execute(sql, vals)]
    n_open = c.execute("SELECT COUNT(*) FROM unknown WHERE engagement=? AND status='open'", (eid,)).fetchone()[0]
    return {"ok": True, "engagement": eid, "count": len(rows), "open_count": n_open, "unknowns": rows}