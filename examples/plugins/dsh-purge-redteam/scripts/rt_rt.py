# -*- coding: utf-8 -*-
"""通用工具函数 + 计分引擎（口径移植自 dsh-purge lib/redteam/score-rules.js）。"""

import json
import os
import re

import rt_core as C


class ToolError(Exception):
    """可读的业务错误：转成 {"ok": false, "error": ...} 回给模型，不抛栈。"""


def jload(s, default=None):
    """JSON 文本参数 → Python 对象。宿主把数组/对象参数以 JSON 文本传入。"""
    if s is None or s == "":
        return default
    if isinstance(s, (list, dict)):
        return s
    try:
        return json.loads(s)
    except Exception:
        return default


def to_int(v, default=0):
    try:
        return int(float(v))
    except Exception:
        return default


def to_float(v, default=1.0):
    try:
        return float(v)
    except Exception:
        return default


def truthy(v):
    return str(v).strip().lower() in ("1", "true", "yes", "y", "on")


def require(v, name):
    if v is None or str(v).strip() == "":
        raise ToolError("缺少必填参数 " + name)
    return str(v).strip()


def state_path():
    return os.path.join(C.DATA_DIR, "state.json")


def read_state():
    try:
        with open(state_path(), "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def write_state(d):
    os.makedirs(C.DATA_DIR, exist_ok=True)
    with open(state_path(), "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=2)


def resolve_engagement(c, given):
    """靶标解析：显式指定 > 当前靶标 > 报错。故意不自动新建 ——
    自动新建会让「忘了开靶标」变成一堆散落的孤儿数据，报告时分不清归属。"""
    if given and str(given).strip():
        eid = str(given).strip()
        write_state(dict(read_state(), current=eid))
        return eid
    cur = read_state().get("current")
    if cur:
        return cur
    raise ToolError("还没有打开靶标：先调用 redteam_engagement_open 建一个（或传 engagement 参数）")


def normalize_port(v):
    n = to_int(v, 0)
    return n if 0 < n <= 65535 else None


def parse_target_port(target):
    """从 target 里取**显式写的**端口；没有就返回 None。

    刻意不在这里补 80/443：补端口是「服务键」的事（见 target_authority）。
    上游在这里踩过坑 —— 对无名资产补 80/443 会把不同服务并成一个，白白封顶掉成果。
    """
    t = (target or "").strip()
    if not t:
        return None
    m = re.match(r"^([a-z][a-z0-9+.\-]*)://([^/?#\s]+)", t, re.I)
    if m:
        authority = m.group(2)
    else:
        m2 = re.match(r"^([^\s/?#]+)", t)
        if not m2:
            return None
        authority = m2.group(1)
    pm = re.search(r":(\d{1,5})$", authority)
    if not pm:
        return None
    return normalize_port(pm.group(1))


def target_authority(target):
    """target → 「服务标识」host[:port]。

    端口优先取显式写的那个；没写就按协议推默认端口（http→80、https→443、其它不推断），
    这样 http://h/x 与 http://h:80/y 会归到同一个服务。路径/参数/查询串一律丢掉。
    解析不出 host 返回 None。
    """
    t = (target or "").strip()
    if not t:
        return None
    m = re.match(r"^([a-z][a-z0-9+.\-]*)://([^/?#\s]+)", t, re.I)
    if m:
        scheme = m.group(1).lower()
        authority = m.group(2)
    else:
        scheme = None
        m2 = re.match(r"^([^\s/?#]+)", t)
        if not m2:
            return None
        authority = m2.group(1)
    host = re.sub(r":\d{1,5}$", "", authority).lower()
    if not host:
        return None
    port = parse_target_port(t)
    if port is None:
        if scheme == "http":
            port = 80
        elif scheme == "https":
            port = 443
    return host if port is None else (host + ":" + str(port))


def service_key(hit):
    """「服务」键：同一资产的同一端口。拿不到服务信息返回 None（该条不参与去重）。"""
    authority = target_authority(hit.get("target"))
    if authority is not None:
        return "t" + authority
    aid = hit.get("asset_id")
    if aid in (None, ""):
        return None
    port = normalize_port(hit.get("port"))
    return "a" + str(aid) + ":" + str(0 if port is None else port)


def system_key(hit, name_by_asset):
    """「系统」键：资产名 + 服务键。规则原文是「同一个系统只计算一次最高权限分」，
    覆盖面是「同一系统 + 同一端口」—— 同一套系统跑在多台主机/多个端口上是不同实例。

    三条都拿不到时退回本条命中自己的 id（互不相同、各算各的）：
    宁可少封顶也不能错封 —— 把两条无从区分的命中判成同一个系统会白吃成果。
    """
    svc = service_key(hit)
    svc_text = "" if svc is None else str(svc)
    aid = hit.get("asset_id")
    name = None
    if aid not in (None, ""):
        raw = name_by_asset.get(str(aid)) or name_by_asset.get(to_int(aid))
        text = (raw or "").strip()
        name = text or None
    if name is not None:
        return name + "|" + svc_text
    if svc_text:
        return svc_text
    return "#hit" + str(hit.get("id") or "0")


def load_asset_names(c, eid):
    """asset_id → 系统名（primary_name 优先，退回第一个域名）。"""
    out = {}
    for r in c.execute("SELECT id, primary_name FROM asset WHERE engagement=?", (eid,)):
        name = (r["primary_name"] or "").strip()
        if name:
            out[str(r["id"])] = name
    for r in c.execute("SELECT asset_id, name FROM asset_name ORDER BY id"):
        k = str(r["asset_id"])
        if k not in out and r["name"]:
            out[k] = r["name"]
    return out


def hit_value(hit, point):
    """一次命中实际算多少分：命中自带 points 优先（档位差异落在每条上），再乘倍率。"""
    val = to_int(hit.get("points")) or to_int(point.get("points"))
    mult = to_float(hit.get("multiplier"), 1.0)
    return int(round(val * mult))


def evaluate(c, eid):
    """算分：返回 (总分, 每条得分点明细)。

    与上游 score-rules.js 同一口径：
      · service —— 同一（资产, 端口）只算分值最高的一条；
      · system  —— 同一（资产, 端口, 系统名）只算最高一条；
      · target  —— 整个靶标只算一次；
      · none    —— 不去重，按台/卡/节点数累加；
      · self_created=1 不计分（自己注册的账号不算拿到权限）；
      · 上限 cap 针对单个靶标，0 = 不限。
    """
    pts = [dict(r) for r in c.execute("SELECT * FROM score_point ORDER BY rule, src, code")]
    hits = [dict(r) for r in c.execute("SELECT * FROM score_hit WHERE engagement=?", (eid,))]
    name_by_asset = load_asset_names(c, eid)
    by_code = {}
    for h in hits:
        by_code.setdefault(h["point_code"], []).append(h)
    total = 0
    board = []
    for p in pts:
        hs = by_code.get(p["code"], [])
        scope = (p.get("dedup_scope") or "service").lower()
        buckets = {}
        for h in hs:
            if to_int(h.get("self_created")):
                continue
            item = {"hit": h, "value": hit_value(h, p)}
            if scope in ("service", "system", "target"):
                if scope == "service":
                    k = service_key(h)
                    # 拿不到服务信息 → 不参与去重（各算各的），而不是互相顶掉
                    key = "svc:" + k if k else "#hit" + str(h.get("id"))
                elif scope == "system":
                    key = "sys:" + system_key(h, name_by_asset)
                else:
                    key = "target"
                buckets.setdefault(key, []).append(item)
            else:
                buckets.setdefault("#hit" + str(h.get("id")), []).append(item)
        kept = []
        for lst in buckets.values():
            kept.append(pick_best_hit(lst))
        raw = sum(x["value"] for x in kept)
        cap = to_int(p.get("cap"))
        got = min(raw, cap) if cap > 0 else raw
        total += got
        board.append({
            "code": p["code"], "name": p["name"], "category": p["category"],
            "tier": p["tier"], "rule": p["rule"], "unit_points": p["points"],
            "cap": cap, "dedup_scope": scope,
            "hits": len(hs), "counted": len(kept), "raw": raw, "got": got,
            "capped": cap > 0 and raw > cap,
            "remaining": (cap - got) if cap > 0 else None,
        })
    return total, board


def pick_best_hit(lst):
    """同一口径的多条命中里挑「计分的那一条」：分值最高，同分取更早记的。"""
    best = lst[0]
    for it in lst[1:]:
        if it["value"] > best["value"]:
            best = it
        elif it["value"] == best["value"]:
            if to_int(it["hit"].get("id")) < to_int(best["hit"].get("id")):
                best = it
    return best


# 兼容命名：命中记录里存的 port 就是 target 里显式写的那个端口。
port_of = parse_target_port
