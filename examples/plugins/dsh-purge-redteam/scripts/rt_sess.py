# -*- coding: utf-8 -*-
"""会话绑定与并发槽位（对齐上游 redteam_session_* / redteam_agent_slot）。

上游靠 dsh 的 `session.header.parentSession` 做父子继承：子智能体顺着父会话读靶标。
本 App 没有那棵会话树，用**绑定表 + 父会话 id** 等价实现：

  - 绑定键 = 会话 id（由宿主经 REDTEAM_SESSION_ID 环境变量传入）。
  - 子智能体启动时宿主会传 REDTEAM_PARENT_SESSION，绑定解析时沿父链往上找。
  - 找不到父链就退到「本机当前靶标」（与上游的 bindCurrent 行为一致）。

槽位（agent_slot）是纯本机计数，不依赖宿主：用 data/slots.json 记「谁在什么时候占了哪个靶标」，
超过上限直接拒绝 —— 与上游「同一靶标最多 3 个执行智能体」同一语义。
"""

import json
import os
import time

import rt_core as C
import rt_rt as R


def _sess_id():
    """本次调用所属会话：宿主注入，缺失时退到本机默认桶。"""
    return (os.environ.get("REDTEAM_SESSION_ID") or "").strip()


def _parent_id():
    return (os.environ.get("REDTEAM_PARENT_SESSION") or "").strip()


def _bind_path():
    return os.path.join(C.DATA_DIR, "bindings.json")


def read_bindings():
    try:
        with open(_bind_path(), "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def write_bindings(d):
    os.makedirs(C.DATA_DIR, exist_ok=True)
    with open(_bind_path(), "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=2)


def binding_of(sid=None):
    """当前会话绑定的靶标 id：沿父链找，最后退到本机当前靶标。"""
    d = read_bindings()
    cur = sid if sid is not None else _sess_id()
    seen = set()
    while cur and cur not in seen:
        seen.add(cur)
        if d.get(cur):
            return d[cur], ("child" if cur != _sess_id() else "self")
        cur = (d.get("__parent__" + cur) or "").strip()
    # 父链断在宿主没传父会话的情况：退到本机当前靶标
    return (R.read_state().get("current") or ""), "fallback"


def bind(sid, eid):
    d = read_bindings()
    d[sid] = eid
    p = _parent_id()
    if p:
        d["__parent__" + sid] = p
    write_bindings(d)


def cmd_session_bind(a):
    c = C.connect(); C.init_db(c)
    want = (a.get("engagement") or "").strip()
    rows = c.execute("SELECT * FROM engagement ORDER BY created_at DESC").fetchall()
    if not want:
        return {"ok": False,
                "candidates": [dict(r) for r in rows],
                "note": "传 engagement（靶标 id 或单位名称）完成绑定。"}
    hit = None
    for r in rows:
        if want in (r["id"], r["name"]):
            hit = r
            break
    if hit is None:
        return {"ok": False, "error": "找不到靶标：" + want,
                "candidates": [{"id": r["id"], "name": r["name"]} for r in rows]}
    sid = _sess_id() or "__local__"
    bind(sid, hit["id"])
    return {"ok": True, "engagement": hit["id"], "name": hit["name"],
            "session": sid,
            "note": "已绑定到本会话；子会话会沿父链读到同一靶标。"}


def cmd_session_info(a):
    c = C.connect(); C.init_db(c)
    sid = _sess_id() or "__local__"
    eid, how = binding_of()
    eng = None
    if eid:
        r = c.execute("SELECT * FROM engagement WHERE id=?", (eid,)).fetchone()
        eng = dict(r) if r else None
    return {"ok": True, "session": sid, "parent_session": _parent_id() or None,
            "bound_engagement": eid or None, "resolved_by": how,
            "engagement": eng,
            "is_subagent": bool(_parent_id())}


def cmd_session_check(a):
    """检查绑定是否可用：靶标存在 + 与参数一致（防串写）。"""
    c = C.connect(); C.init_db(c)
    eid, how = binding_of()
    want = (a.get("engagement") or "").strip()
    if not eid:
        return {"ok": False, "error": "当前会话没有绑定靶标，先跑 redteam_session_bind"}
    r = c.execute("SELECT * FROM engagement WHERE id=?", (eid,)).fetchone()
    if not r:
        return {"ok": False, "error": "绑定的靶标已不存在：" + eid}
    if want and want != eid and want != r["name"]:
        return {"ok": False,
                "error": "串写拦截：当前会话绑定的是 " + eid + "，与传入的 " + want + " 不一致",
                "bound": eid, "passed": want}
    return {"ok": True, "engagement": eid, "name": r["name"], "resolved_by": how}


def cmd_sessions(a):
    """列出所有会话绑定（排查串写用）。"""
    d = read_bindings()
    rows = []
    for k, v in d.items():
        if k.startswith("__parent__"):
            continue
        rows.append({"session": k, "engagement": v,
                     "parent": d.get("__parent__" + k) or None})
    return {"ok": True, "count": len(rows), "bindings": rows}


# ── 并发槽位 ───────────────────────────────────────────────────────────────

MAX_AGENTS = 3


def _slots_path():
    return os.path.join(C.DATA_DIR, "slots.json")


def _read_slots():
    try:
        with open(_slots_path(), "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _write_slots(d):
    os.makedirs(C.DATA_DIR, exist_ok=True)
    with open(_slots_path(), "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=2)


def cmd_agent_slot(a):
    action = R.require(a.get("action"), "action")
    eid, _ = binding_of()
    if not eid:
        return {"ok": False, "error": "当前会话没有绑定靶标，无法管理槽位"}
    slots = _read_slots()
    mine = slots.get(eid) or []

    if action == "status":
        return {"ok": True, "engagement": eid, "limit": MAX_AGENTS,
                "used": len(mine), "slots": mine}

    if action == "acquire":
        if len(mine) >= MAX_AGENTS:
            return {"ok": False,
                    "error": "同一靶标最多 " + str(MAX_AGENTS) + " 个执行智能体在跑，已满。先 release 或等一条做完。",
                    "used": len(mine), "slots": mine}
        key = (a.get("key") or "").strip() or ("slot-" + str(int(time.time() * 1000)))
        mine.append({"key": key, "label": (a.get("label") or "").strip(),
                     "at": C.now()})
        slots[eid] = mine
        _write_slots(slots)
        return {"ok": True, "engagement": eid, "key": key, "used": len(mine),
                "limit": MAX_AGENTS}

    if action == "release":
        key = (a.get("key") or "").strip()
        if key:
            before = len(mine)
            mine = [s for s in mine if s.get("key") != key]
            if len(mine) == before:
                return {"ok": False, "error": "没有这个槽位：" + key, "slots": mine}
        else:
            if not mine:
                return {"ok": True, "engagement": eid, "note": "本来就没有占用的槽位"}
            mine = mine[1:]   # 释放最早的一个
        slots[eid] = mine
        _write_slots(slots)
        return {"ok": True, "engagement": eid, "used": len(mine), "slots": mine}

    return {"ok": False, "error": "action 只接受 status / acquire / release，收到：" + action}
