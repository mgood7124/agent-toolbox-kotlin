# -*- coding: utf-8 -*-
"""POC 知识库补充（对齐上游 redteam_poc_list / poc_update / poc_use）。

上游的 poc 表是一张「知识」表：一条记录描述一个可复用的攻击原语（POC / EXP / 模板 / 载荷），
带稳定 code、来源溯源、验证状态与复用计数。

本模块补上「列表 / 更新 / 复用」三个动作。搜索与新增在 rt_score.py 里（那里先写的）。
"""

import os

import rt_core as C
import rt_rt as R


POCOLS = ("code", "title", "kind", "category", "cve", "component", "versions",
          "severity", "language", "source", "source_url", "description", "usage",
          "content", "path", "verified", "verified_note", "hit_count", "used_on",
          "engagement_id", "engagement_name", "asset_target", "found_by_agent",
          "tags", "created_by", "created_at", "updated_at")


def cmd_poc_list(a):
    """列 POC：可按 kind / category / 关键词过滤，默认不返回正文（正文很大）。"""
    c = C.connect(); C.init_db(c)
    sql = "SELECT code,title,kind,category,cve,component,severity,language,verified,hit_count,used_on,tags FROM poc WHERE 1=1"
    vals = []
    for col, key in (("kind", "kind"), ("category", "category"), ("language", "language")):
        v = (a.get(key) or "").strip()
        if v and v != "all":
            sql += " AND " + col + "=?"
            vals.append(v)
    kw = (a.get("keyword") or "").strip()
    if kw:
        sql += " AND (title LIKE ? OR description LIKE ? OR cve LIKE ? OR component LIKE ? OR tags LIKE ?)"
        vals.extend(["%" + kw + "%"] * 5)
    if R.truthy(a.get("verified_only")):
        sql += " AND verified=1"
    sql += " ORDER BY hit_count DESC, created_at DESC LIMIT ?"
    vals.append(R.to_int(a.get("limit"), 50))
    rows = [dict(r) for r in c.execute(sql, vals)]
    total = c.execute("SELECT COUNT(*) FROM poc").fetchone()[0]
    return {"ok": True, "count": len(rows), "total": total, "pocs": rows}


def cmd_poc_update(a):
    """改一条 POC：可改元数据，也可标记已验证（带验证证据）。"""
    c = C.connect(); C.init_db(c)
    code = R.require(a.get("code") or a.get("id"), "code")
    row = c.execute("SELECT * FROM poc WHERE code=?", (code,)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到 POC：" + code}
    editable = ("title", "kind", "category", "cve", "component", "versions",
                "severity", "language", "source", "source_url", "description",
                "usage", "content", "tags")
    sets, vals = [], []
    for col in editable:
        v = a.get(col)
        if v is not None and str(v).strip() != "":
            sets.append(col + "=?")
            vals.append(str(v).strip())
    if R.truthy(a.get("verified")):
        sets.append("verified=?")
        vals.append(1)
        note = (a.get("verified_note") or "").strip()
        if note:
            sets.append("verified_note=?")
            vals.append(note)
    if not sets:
        return {"ok": False, "error": "没有要改的字段"}
    sets.append("updated_at=?")
    vals.append(C.now())
    vals.append(code)
    c.execute("UPDATE poc SET " + ", ".join(sets) + " WHERE code=?", vals)
    c.commit()
    new = c.execute("SELECT code,title,verified,hit_count,updated_at FROM poc WHERE code=?", (code,)).fetchone()
    return {"ok": True, "poc": dict(new)}


def cmd_poc_use(a):
    """记一次复用：hit_count+1 并记下用在哪。用于「这条知识到底有没有用」的判据。"""
    c = C.connect(); C.init_db(c)
    code = R.require(a.get("code") or a.get("id"), "code")
    row = c.execute("SELECT * FROM poc WHERE code=?", (code,)).fetchone()
    if row is None:
        return {"ok": False, "error": "找不到 POC：" + code}
    used_on = (a.get("used_on") or "").strip()
    c.execute("UPDATE poc SET hit_count=hit_count+1, used_on=?, updated_at=? WHERE code=?",
              (used_on or row["used_on"] or "", C.now(), code))
    c.commit()
    r = c.execute("SELECT code,title,hit_count,used_on,verified,path FROM poc WHERE code=?", (code,)).fetchone()
    d = dict(r)
    return {"ok": True, "poc": d,
            "content_path": d.get("path") or None,
            "hint": ("正文在 " + d["path"] + "，可直接 cat") if d.get("path") else "正文存在库里，用 redteam_poc_get 取"}