#!/usr/bin/env python3
"""从 Token 请求流水（oa_flow_*.jsonl）重建会话消息日志（oa_msg_*.json）。

背景
----
2026-12-16，会话 oa-94aa2c12 的 oa_msg 被写成「只剩 session header 行、0 条事件」——
合法 JSON、非 torn tail，读路径一路放行，80 多条历史瞬间归零，盘上没有任何副本。

唯一的第二恢复源是 Token 看板流水：每行 oa_flow_*.jsonl 都内嵌了该轮的 reqText
（请求体 JSON，含 input 数组 = system/user/assistant 消息 + function_call/output）。
于是：**取所有 flow 行 input 的并集**，按「最全的那一行」的顺序重建 oa_msg 事件行。

用法
----
    python3 scripts/restore_oa_msg_from_flow.py <session_dir> [--write]

    <session_dir>  会话目录，如 .../files/Chat/oa/94aa2c12-...
    --write        直接写回 oa_msg（先备份为 .broken.bak）；不带则只打印统计

重建规则（对齐 SessionEventLog 的落盘格式）
------------------------------------------
- input 里的 message（role=user/assistant）→ type=message 事件，isUser = role=='user'
- function_call + 配对 function_call_output → 一条带 toolCall 的助手消息事件
- system 消息不落盘（它不是对话事件）
- 没有 output 的 function_call（当时正在进行的调用）丢弃，不留半条
- seq 严格 0..n-1 连续；id = str(seq+1)；parentId 留空
"""
import json
import glob
import os
import sys
import shutil


def text_of(content):
    if isinstance(content, list):
        return "".join(x.get("text", "") for x in content if isinstance(x, dict))
    return str(content or "")


def collect(session_dir):
    """并集所有 flow 行的 input：消息去重、调用参数/结果按 call_id 汇总。"""
    rows = []  # (seq, input_items)
    for f in sorted(glob.glob(os.path.join(session_dir, "oa_flow_*.jsonl"))):
        for line in open(f, "rb"):
            if not line.strip():
                continue
            o = json.loads(line.decode("utf-8", "replace"))
            try:
                # reqText 可能带截断尾巴：只取第一行 JSON
                req = json.loads(o["reqText"].split("\n")[0])
            except Exception:
                continue
            rows.append((o.get("seq", 0), req.get("input") or []))
    return rows


def build_events(rows):
    args, outs = {}, {}
    for _seq, inp in rows:
        for it in inp:
            t = it.get("type")
            if t == "function_call":
                args.setdefault(it["call_id"], (it.get("name", ""), it.get("arguments", "")))
            elif t == "function_call_output":
                outs.setdefault(it["call_id"], it.get("output", ""))

    # 用最全的一行做顺序骨架
    _best_seq, best_inp = max(rows, key=lambda r: len(r[1]))
    events, seq = [], 0
    for it in best_inp:
        t = it.get("type")
        if t == "message":
            if it.get("role") == "system":
                continue
            events.append({
                "type": "message", "seq": seq, "isUser": it.get("role") == "user",
                "content": text_of(it.get("content")), "thinking": "",
                "id": str(seq + 1), "parentId": "", "depth": 0,
                "ptcCalls": [], "source": "",
            })
            seq += 1
        elif t == "function_call":
            cid = it["call_id"]
            if cid not in outs:
                continue  # 当时还在进行的调用，不留半条
            name, arguments = args.get(cid, (it.get("name", ""), it.get("arguments", "")))
            events.append({
                "type": "message", "seq": seq, "isUser": False, "content": "",
                "thinking": "",
                "toolCall": {"id": cid, "name": name, "arguments": arguments,
                             "result": outs[cid]},
                "id": str(seq + 1), "parentId": "", "depth": 0,
                "ptcCalls": [], "source": "",
            })
            seq += 1
    return events


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    session_dir = sys.argv[1].rstrip("/")
    write = "--write" in sys.argv
    sid = os.path.basename(session_dir)
    msg_path = os.path.join(session_dir, "oa_msg_oa-%s.json" % sid)
    if not os.path.exists(msg_path):
        cand = glob.glob(os.path.join(session_dir, "oa_msg_*.json"))
        if not cand:
            print("no oa_msg_*.json in", session_dir)
            sys.exit(1)
        msg_path = cand[0]

    rows = collect(session_dir)
    if not rows:
        print("no flow rows found in", session_dir)
        sys.exit(1)
    events = build_events(rows)
    print("flow rows:", len(rows), "rebuilt events:", len(events),
          "calls:", sum(1 for e in events if e.get("toolCall")))

    if not write:
        print("(dry-run; add --write to replace oa_msg)")
        return
    if os.path.exists(msg_path):
        shutil.copy2(msg_path, msg_path + ".broken.bak")
    with open(msg_path, "w", encoding="utf-8") as fh:
        fh.write(json.dumps({"type": "session", "version": 2, "id": "oa-" + sid,
                             "createdAt": 0, "tag": "oa"}, ensure_ascii=False) + "\n")
        for e in events:
            fh.write(json.dumps(e, ensure_ascii=False) + "\n")
    print("wrote", msg_path)


if __name__ == "__main__":
    main()
