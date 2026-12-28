#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""dsh-purge 红队资产库 —— 本机插件实现（自 csh-purge lib/redteam 移植）。

移植原则（与仓库 docs/dsh-plugin-porting-design.md 一致）：
  · 只要「能力」，不要「插件形态」。原实现是 dsh 的 TS/Cordis 模块，
    依赖 ctx.tools / ctx.effect / 前端 DOM 面板；本 App 没有那些接缝。
  · 因此这里重写成「一个 Python 脚本 + SQLite 库」：工具契约（名字、参数、语义）
    与上游逐条对齐，技能文档因此可以原样复用；界面换成宿主的面板协议（7 种组件）。
  · 计分规则（25 条得分点 + G1–G8 通用规则）从上游 score-rules.js 导出成
    data/rules.json，不在代码里写死 —— 规则改了只需换 JSON。

数据落盘：<插件根>/data/redteam.db（单库多靶标，用 engagement 列隔离）。
契约：stdout 打印 JSON 就是工具返回值；异常一律转成 {"ok": false, "error": ...}，
不让一次失败把会话打挂（与宿主其它工具同一约定）。
"""

import glob
import json
import os
import re
import socket
import sqlite3
import sys
import time
from datetime import datetime, timezone


# ─────────────────────────────────────────────────────────────── 路径与库

def plugin_root():
    """定位插件根目录。

    宿主用 `python3 -c "<脚本正文>" 参数...` 执行入口，此时 __file__ 不存在，
    所以按「环境变量 → 固定路径 → glob 兜底」三级定位。**不要**写成相对路径：
    runBash 的工作目录不保证是插件目录。
    """
    env = os.environ.get("REDTEAM_PLUGIN_ROOT", "")
    if env and os.path.isdir(env):
        return env
    fixed = "/data/user/0/com.mcp/files/plugins/dsh-purge-redteam"
    if os.path.isdir(fixed):
        return fixed
    hits = glob.glob("/data/user/0/*/files/plugins/dsh-purge-redteam")
    if hits:
        return hits[0]
    return fixed


ROOT = plugin_root()
DATA_DIR = os.path.join(ROOT, "data")
DB_PATH = os.path.join(DATA_DIR, "redteam.db")


def now():
    return datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%dT%H:%M:%S%z")


def connect():
    os.makedirs(DATA_DIR, exist_ok=True)
    c = sqlite3.connect(DB_PATH, timeout=10)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA journal_mode=WAL")
    c.execute("PRAGMA busy_timeout=8000")
    return c


DDL = """
    -- ═══════════════════════════════════════════════════════════════════════════
    -- 表结构：与上游 dsh-purge lib/redteam/schema.js 的 23 张表逐字段对齐。
    --
    -- 唯一刻意的差异：上游是「一个靶标一个库」（路径里带 engagement），本移植是
    -- 「一个库多个靶标」，因此每张业务表都多一个 engagement 列做隔离。
    -- 这样做的原因：本 App 的插件数据目录是单一的，按靶标分库会让「切换靶标」
    -- 变成「切换数据库连接」，而工具调用是无状态的一次性进程 —— 每次都要先查
    -- 当前靶标再拼路径，出错就写进别的靶标的库。用一列隔离不会犯这个错。
    -- ═══════════════════════════════════════════════════════════════════════════
    
    CREATE TABLE IF NOT EXISTS engagement (
      id TEXT PRIMARY KEY, name TEXT, scope TEXT, note TEXT, created_at TEXT,
      updated_at TEXT, meta TEXT
    );
    
    -- 网段（上游 segment）：一个靶标的 C 段/子网清单
    CREATE TABLE IF NOT EXISTS segment (
      engagement TEXT NOT NULL, cidr TEXT NOT NULL, ip_start TEXT, ip_end TEXT,
      org TEXT, asn TEXT, country TEXT, city TEXT,
      source TEXT, first_seen TEXT, last_seen TEXT,
      PRIMARY KEY(engagement, cidr)
    );
    
    -- 资产
    CREATE TABLE IF NOT EXISTS asset (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL,
      segment_cidr TEXT, ip TEXT NOT NULL, ip_int INTEGER,
      state TEXT DEFAULT 'unknown', primary_name TEXT, confidence REAL,
      provenance TEXT, tool TEXT, created_at TEXT,
      first_seen TEXT, last_seen TEXT, discovered_at TEXT,
      test_status TEXT DEFAULT 'untested', test_notes TEXT, test_surface TEXT,
      test_updated_at TEXT, test_updated_by TEXT, blocked_count INTEGER DEFAULT 0,
      priority TEXT, potential TEXT, assess_reason TEXT,
      UNIQUE(engagement, ip)
    );
    CREATE INDEX IF NOT EXISTS ix_asset_eng ON asset(engagement);
    CREATE INDEX IF NOT EXISTS ix_asset_ipint ON asset(engagement, ip_int);
    
    -- 资产的域名（含证书 CN）
    CREATE TABLE IF NOT EXISTS asset_name (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      asset_id INTEGER NOT NULL, name TEXT NOT NULL, kind TEXT DEFAULT 'domain',
      provenance TEXT, tool TEXT, first_seen TEXT, last_seen TEXT,
      UNIQUE(asset_id, name, kind)
    );
    
    -- 端口（服务信息拆到 service 表，与上游一致）
    CREATE TABLE IF NOT EXISTS port (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      asset_id INTEGER NOT NULL, proto TEXT DEFAULT 'tcp', port INTEGER NOT NULL,
      state TEXT DEFAULT 'open', provenance TEXT, tool TEXT, banner TEXT,
      url TEXT, title TEXT, first_seen TEXT, last_seen TEXT,
      service TEXT, product TEXT, version TEXT,
      UNIQUE(asset_id, proto, port)
    );
    CREATE INDEX IF NOT EXISTS ix_port_asset ON port(asset_id);
    
    CREATE TABLE IF NOT EXISTS service (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      port_id INTEGER NOT NULL, name TEXT, product TEXT, version TEXT, cpe TEXT,
      provenance TEXT, tool TEXT, first_seen TEXT, last_seen TEXT
    );
    
    CREATE TABLE IF NOT EXISTS fingerprint (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      asset_id INTEGER, port_id INTEGER, category TEXT, vendor TEXT, product TEXT,
      version TEXT, evidence TEXT, confidence REAL, provenance TEXT, tool TEXT,
      first_seen TEXT, last_seen TEXT
    );
    
    -- 原始观测（可追溯到具体扫描批次）
    CREATE TABLE IF NOT EXISTS observation (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      entity_kind TEXT NOT NULL, entity_id INTEGER NOT NULL,
      attr TEXT, value TEXT, provenance TEXT, tool TEXT,
      scan_run_id INTEGER, collected_at TEXT, raw_ref TEXT
    );
    
    -- 通用关系边（攻击路径 / 资产图谱都查它）
    CREATE TABLE IF NOT EXISTS edge (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, src_kind TEXT NOT NULL, src_id TEXT NOT NULL,
      dst_kind TEXT NOT NULL, dst_id TEXT NOT NULL, relation TEXT NOT NULL,
      confidence REAL, scan_run_id INTEGER, first_seen TEXT, last_seen TEXT,
      note TEXT, created_at TEXT,
      UNIQUE(engagement, src_kind, src_id, dst_kind, dst_id, relation)
    );
    CREATE INDEX IF NOT EXISTS ix_edge_src ON edge(engagement, src_kind, src_id);
    CREATE INDEX IF NOT EXISTS ix_edge_dst ON edge(engagement, dst_kind, dst_id);
    
    CREATE TABLE IF NOT EXISTS tag (
      entity_kind TEXT NOT NULL, entity_id INTEGER NOT NULL, tag TEXT NOT NULL,
      note TEXT, created_by TEXT, created_at TEXT,
      PRIMARY KEY (entity_kind, entity_id, tag)
    );
    
    CREATE TABLE IF NOT EXISTS vuln (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, asset_id INTEGER, port_id INTEGER, cve TEXT,
      title TEXT, severity TEXT, source TEXT, confidence REAL, status TEXT,
      evidence TEXT, target TEXT, found_by_agent TEXT, found_at TEXT,
      gained TEXT, agent TEXT, updated_at TEXT
    );
    CREATE INDEX IF NOT EXISTS ix_vuln_eng ON vuln(engagement);
    
    -- 得分点（规则表，由 rules.json 播种）
    CREATE TABLE IF NOT EXISTS score_point (
      code TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT,
      points INTEGER DEFAULT 0, max_hits INTEGER DEFAULT 1, description TEXT,
      enabled INTEGER DEFAULT 1, sort_order INTEGER DEFAULT 0,
      created_at TEXT, updated_at TEXT,
      src INTEGER, rule INTEGER, tier TEXT, cap INTEGER DEFAULT 0,
      dedup_scope TEXT DEFAULT 'service', legacy INTEGER DEFAULT 0,
      builtin INTEGER DEFAULT 0
    );
    
    CREATE TABLE IF NOT EXISTS score_hit (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, point_code TEXT NOT NULL, asset_id INTEGER,
      target TEXT, port INTEGER, evidence TEXT, note TEXT,
      points INTEGER, multiplier REAL DEFAULT 1, self_created INTEGER DEFAULT 0,
      recorded_by TEXT, recorded_at TEXT
    );
    CREATE INDEX IF NOT EXISTS ix_hit_eng ON score_hit(engagement, point_code);
    
    -- 攻击阶段（红队手册的分段）
    CREATE TABLE IF NOT EXISTS stage (
      code TEXT PRIMARY KEY, name TEXT NOT NULL, subtitle TEXT,
      color TEXT, goal TEXT, sections TEXT, tools TEXT, transition TEXT,
      sort_order INTEGER DEFAULT 0, updated_at TEXT
    );
    
    CREATE TABLE IF NOT EXISTS credential (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, asset_id INTEGER, host TEXT, username TEXT,
      secret_type TEXT, secret_value TEXT, secret_ref TEXT,
      privilege TEXT, source TEXT, tool TEXT, note TEXT,
      found_by_agent TEXT, found_at TEXT, agent TEXT,
      UNIQUE(engagement, host, username, secret_type)
    );
    
    CREATE TABLE IF NOT EXISTS access_session (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, asset_id INTEGER, host TEXT, username TEXT,
      method TEXT, privilege TEXT, session_ref TEXT, note TEXT,
      found_by_agent TEXT, obtained_at TEXT
    );
    
    CREATE TABLE IF NOT EXISTS webshell (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, asset_id INTEGER, url TEXT NOT NULL,
      shell_type TEXT, pass_key TEXT, secret_ref TEXT, privilege TEXT,
      status TEXT DEFAULT 'unknown', last_check TEXT, check_note TEXT,
      latency_ms INTEGER, note TEXT, found_by_agent TEXT,
      created_at TEXT, updated_at TEXT, agent TEXT,
      UNIQUE(engagement, url, pass_key)
    );
    
    CREATE TABLE IF NOT EXISTS tunnel (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, asset_id INTEGER, webshell_id INTEGER, kind TEXT,
      listen TEXT, entry TEXT, reach TEXT, entry_kind TEXT,
      status TEXT DEFAULT 'unknown', last_check TEXT, check_note TEXT,
      latency_ms INTEGER, pid TEXT, command TEXT, note TEXT,
      found_by_agent TEXT, created_at TEXT, updated_at TEXT, agent TEXT
    );
    
    CREATE TABLE IF NOT EXISTS http_evidence (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, vuln_id INTEGER, asset_id INTEGER, label TEXT,
      method TEXT, url TEXT, status INTEGER, request TEXT, response TEXT, note TEXT,
      captured_by TEXT, captured_at TEXT
    );
    
    CREATE TABLE IF NOT EXISTS attack_file (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, target TEXT NOT NULL, target_kind TEXT,
      name TEXT NOT NULL, kind TEXT, path TEXT NOT NULL, description TEXT,
      evidence TEXT, asset_id INTEGER, vuln_id INTEGER,
      created_by TEXT, created_at TEXT,
      UNIQUE(engagement, target, name)
    );
    
    CREATE TABLE IF NOT EXISTS attack_step (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, seq INTEGER, stage TEXT, title TEXT, detail TEXT,
      asset_id INTEGER, vuln_id INTEGER, access_id INTEGER, point_id INTEGER,
      point_code TEXT, evidence_ref TEXT, tool TEXT, agent TEXT, result TEXT,
      recorded_by TEXT, recorded_at TEXT
    );
    CREATE INDEX IF NOT EXISTS ix_step_eng ON attack_step(engagement, seq);
    
    -- 截图 / 证据摘录卡（上游 shot）
    CREATE TABLE IF NOT EXISTS shot (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL,
      point_code TEXT, hit_id INTEGER, asset_id INTEGER, vuln_id INTEGER,
      target TEXT, label TEXT, note TEXT,
      file TEXT NOT NULL, kind TEXT DEFAULT 'screenshot',
      mime TEXT, bytes INTEGER, width INTEGER, height INTEGER, sha256 TEXT,
      source_ref TEXT, captured_at TEXT, found_by_agent TEXT, agent TEXT,
      created_at TEXT,
      UNIQUE(engagement, file)
    );
    
    -- 知识库：POC / EXP / 模板
    CREATE TABLE IF NOT EXISTS poc (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      code TEXT NOT NULL, title TEXT NOT NULL, kind TEXT, category TEXT,
      cve TEXT, component TEXT, versions TEXT, severity TEXT,
      language TEXT, source TEXT, source_url TEXT,
      description TEXT, usage TEXT, content TEXT, path TEXT,
      verified INTEGER DEFAULT 0, verified_note TEXT,
      hit_count INTEGER DEFAULT 0, used_on TEXT,
      engagement_id TEXT, engagement_name TEXT, asset_target TEXT,
      found_by_agent TEXT, tags TEXT, created_by TEXT,
      created_at TEXT, updated_at TEXT,
      UNIQUE(code)
    );
    
    -- 未解之谜（上游 unknown）：已知不知道的事，供后续验证
    CREATE TABLE IF NOT EXISTS unknown (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL, question TEXT, context TEXT,
      severity TEXT DEFAULT 'medium', domain TEXT, recommended_probe TEXT,
      supporting_ev_ids TEXT,
      status TEXT DEFAULT 'open', answer TEXT,
      created_at TEXT, resolved_at TEXT
    );
    
    -- 扫描批次（把观测追溯到具体一次 nmap/fscan）
    CREATE TABLE IF NOT EXISTS scan_run (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      engagement TEXT NOT NULL,
      agent_session_id TEXT, tool TEXT, argv TEXT,
      started_at TEXT, finished_at TEXT, status TEXT DEFAULT 'running'
    );
    
    -- 证据链：可验证的断言记录（上游 evidence-ledger.mjs）
    CREATE TABLE IF NOT EXISTS evidence (
      id TEXT PRIMARY KEY,
      engagement TEXT NOT NULL,
      operation TEXT NOT NULL, parameters_hash TEXT, result_hash TEXT,
      parameters TEXT, result TEXT,
      confidence TEXT DEFAULT 'inferred',
      authority TEXT DEFAULT 'tool-output',
      limitations TEXT,
      status TEXT DEFAULT 'recorded',
      superseded_by TEXT, verified_at TEXT, verified_by TEXT,
      recorded_by TEXT, recorded_at TEXT
    );
    CREATE INDEX IF NOT EXISTS ix_evidence_eng ON evidence(engagement, status);
    """


# 当前表结构版本。**改 DDL 就加一**：版本对不上会把旧库改名留档再建新库。
#
# 为什么整库重建而不是 ALTER 补列：v2 把 port 表里的 service/product/version
# 拆成了独立的 service 表（与上游一致），这已经不是「加一列」能补的差异。
# 逐表写迁移脚本的复杂度远超收益 —— 这是插件的运行时数据，不是主数据库。
# 旧库不会被删：留成 redteam.v<N>.db 并加进 .gitignore，需要时可直接用 sqlite3 查。
SCHEMA_VERSION = 4


def _schema_version(c):
    """读库里的结构版本；全新库 / 老库（没有那张表）都返回 0。"""
    try:
        return int(c.execute("PRAGMA user_version").fetchone()[0])
    except Exception:
        return 0


def init_db(c):
    cur = _schema_version(c)
    if cur != SCHEMA_VERSION and cur != 0:
        # 老结构：先把库关掉、改名留档，再建全新的。
        try:
            c.close()
            legacy = os.path.join(DATA_DIR, "redteam.v%d.db" % cur)
            if os.path.exists(DB_PATH):
                os.replace(DB_PATH, legacy)
            for suf in ("-wal", "-shm"):
                side = DB_PATH + suf
                if os.path.exists(side):
                    os.replace(side, legacy + suf)
            return init_db(connect())
        except Exception:
            pass
    c.executescript(DDL)
    seed_points(c)
    c.execute("PRAGMA user_version=%d" % SCHEMA_VERSION)
    c.commit()


def rules_path():
    """得分规则表的位置。

    优先插件根（随包分发，重装不丢），其次 data/（历史位置）。
    规则表放插件根而不是 data：data/ 是运行时数据目录，用户重装插件时通常不会带上它，
    带着规则一起丢的话，库里 25 条得分点会静默变成 0 条 —— 计分板直接空白。
    """
    for p in (os.path.join(ROOT, "rules.json"), os.path.join(DATA_DIR, "rules.json")):
        if os.path.isfile(p):
            return p
    return ""


def seed_points(c):
    """把 rules.json 里的得分点灌进库（已存在则只更新元数据，不动 enabled）。"""
    path = rules_path()
    if not path:
        return
    try:
        with open(path, "r", encoding="utf-8") as f:
            rules = json.load(f)
    except Exception:
        return
    for p in rules.get("points", []):
        c.execute(
            "INSERT INTO score_point(code,name,category,points,cap,dedup_scope,rule,src,description,tier,builtin) "
            "VALUES(?,?,?,?,?,?,?,?,?,?,1) ON CONFLICT(code) DO UPDATE SET "
            "name=excluded.name, category=excluded.category, points=excluded.points, "
            "cap=excluded.cap, dedup_scope=excluded.dedup_scope, rule=excluded.rule, "
            "src=excluded.src, description=excluded.description, tier=excluded.tier",
            (p.get("code"), p.get("name"), p.get("category"),
             int(p.get("points") or 0), int(p.get("cap") or 0),
             p.get("dedup_scope") or "service", int(p.get("rule") or 0),
             int(p.get("src") or 0), p.get("description") or "", p.get("tier") or ""))
