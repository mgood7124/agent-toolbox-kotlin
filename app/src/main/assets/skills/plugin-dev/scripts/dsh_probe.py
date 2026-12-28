#!/usr/bin/env python3
"""
dsh_probe —— 静态分析一个 dsh 插件目录，输出「能不能移植成本 App 插件」的评估 JSON。

设计约束（很重要，别改坏）：
  · 只读：不 import、不 require、不 exec 插件里的任何代码，只用标准库读文本文件；
  · 宽松：畸形 JSON / 缺文件 / 编码问题一律吞掉并记到 warnings，不抛异常中断；
  · 判断保守：拿不准的东西宁可标 partial / 记进 dropped，也不要给出「肯定能移植」。

用法：python3 dsh_probe.py <dsh插件目录绝对路径>
输出：一个 JSON 对象到 stdout（失败时也有 {"error": "..."} 兜底）。
注册为工具后的名字：skill_plugin_dev_dsh_probe(plugin_dir=...)。
"""

import json
import os
import re
import sys

# 这些痕迹说明插件依赖 dsh 运行时 / UI，是移植的硬伤
UI_MARKERS = (
    "dsh.client", "client-ui", "CLIENT_UI", "clientUi",
    "ctx.ui", "registerComponent", "renderToString",
)
HOST_MOD_MARKERS = (
    "tools/pre-execute", "ctx.effect", "HOST_MODIFICATION",
    "ctx.fs", "ctx.llm", "ctx.shell", "ctx.subagents",
    "ctx.on('agent", 'ctx.on("agent',
    "ctx.on('session", 'ctx.on("session',
)
RISK_MARKERS = (
    "child_process", "exec(", "execSync", "curl ", "| sh",
    "eval(", "Function(", "process.env",
)


def read_text(path, warnings):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return fh.read()
    except FileNotFoundError:
        return ""
    except (OSError, UnicodeDecodeError) as exc:
        warnings.append(f"读取失败 {os.path.basename(path)}: {exc}")
        return ""


def load_json_file(path, warnings):
    text = read_text(path, warnings)
    if not text.strip():
        return None
    try:
        return json.loads(text)
    except json.JSONDecodeError as exc:
        warnings.append(f"{os.path.basename(path)} 不是合法 JSON: {exc}")
        return None


def detect_license(root, warnings):
    """先看 package.json 的 license 字段，再退回 LICENSE 文件首行。"""
    pkg = load_json_file(os.path.join(root, "package.json"), warnings)
    lic = ""
    if isinstance(pkg, dict):
        lic = str(pkg.get("license", "") or "")
    if not lic:
        for name in ("LICENSE", "LICENSE.md", "LICENCE", "COPYING"):
            text = read_text(os.path.join(root, name), warnings)
            if text.strip():
                first = next((l for l in text.splitlines() if l.strip()), "")
                lic = first.strip()[:120]
                break
    return lic or None


def parse_patch(root, warnings):
    """cordis.patch.yml 的轻量解析：只要 id / name / 条目类型，不引入 pyyaml。"""
    text = read_text(os.path.join(root, "cordis.patch.yml"), warnings)
    if not text.strip():
        # 也兼容 package.json 里 dsh.bundle.patch 指向的其它文件名
        pkg = load_json_file(os.path.join(root, "package.json"), warnings) or {}
        try:
            alt = (pkg.get("dsh", {}).get("bundle", {}) or {}).get("patch", "")
        except AttributeError:
            alt = ""
        if alt:
            text = read_text(os.path.join(root, os.path.basename(str(alt))), warnings)

    modules = []
    kinds = set()
    cur_kind = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        # 顶层条目类型：insert / remove / replace（patch 可能是 list，也可能是 dict）
        m_kind = re.match(r"^-?\s*(insert|remove|replace)\s*:\s*$", line)
        if m_kind:
            cur_kind = m_kind.group(1)
            kinds.add(cur_kind)
            continue
        m_id = re.match(r"-\s*id\s*:\s*['\"]?([^'\"\s,]+)", line)
        if m_id:
            modules.append({"id": m_id.group(1), "kind": cur_kind or "insert", "name": ""})
            continue
        m_name = re.match(r"-\s*name\s*:\s*['\"]([^'\"]+)['\"]", line)
        if m_name and modules:
            modules[-1]["name"] = m_name.group(1)
    return modules, sorted(kinds)


def parse_capabilities(root, warnings):
    """解析 plugins/*.json 的能力声明，抽成精简的工具契约。"""
    plugins_dir = os.path.join(root, "plugins")
    caps = []
    if not os.path.isdir(plugins_dir):
        return caps
    for fn in sorted(os.listdir(plugins_dir)):
        if not fn.endswith(".json"):
            continue
        obj = load_json_file(os.path.join(plugins_dir, fn), warnings)
        if not isinstance(obj, dict):
            continue
        tools = obj.get("tools", [])
        if not isinstance(tools, list):
            continue
        for tool in tools:
            if not isinstance(tool, dict):
                continue
            params = tool.get("parameters", {})
            param_list = []
            if isinstance(params, dict):
                for pname, pspec in params.items():
                    pspec = pspec if isinstance(pspec, dict) else {}
                    param_list.append({
                        "name": pname,
                        "type": pspec.get("type", "string"),
                        "required": bool(pspec.get("required", False)),
                    })
            impl = tool.get("impl", {})
            impl = impl if isinstance(impl, dict) else {}
            caps.append({
                "name": str(tool.get("name", "")),
                "description": str(tool.get("description", ""))[:200],
                "params": param_list,
                "impl_kind": str(impl.get("kind", "")),
                "interpreter": str(impl.get("interpreter", "")) or None,
            })
    return caps


def parse_mcp(root, warnings):
    obj = load_json_file(os.path.join(root, "mcp.json"), warnings)
    servers = []
    if isinstance(obj, dict):
        raw = obj.get("servers", [])
    elif isinstance(obj, list):
        raw = obj
    else:
        raw = []
    if isinstance(raw, list):
        for s in raw:
            if isinstance(s, dict):
                servers.append({"id": str(s.get("id", "")), "has_url": bool(s.get("url"))})
    return servers


def scan_source_markers(root, warnings):
    """扫描源码文本里的硬伤/风险痕迹（纯文本匹配，不执行）。"""
    found = {"ui": set(), "host_mod": set(), "risk": set()}
    for dirpath, _dirnames, filenames in os.walk(root):
        for fn in filenames:
            if not fn.endswith((".ts", ".tsx", ".js", ".mjs", ".json", ".yml", ".yaml")):
                continue
            text = read_text(os.path.join(dirpath, fn), warnings)
            for marker in UI_MARKERS:
                if marker in text:
                    found["ui"].add(marker)
            for marker in HOST_MOD_MARKERS:
                if marker in text:
                    found["host_mod"].add(marker)
            for marker in RISK_MARKERS:
                if marker in text:
                    found["risk"].add(marker)
    return {k: sorted(v) for k, v in found.items()}


def analyze(root):
    warnings = []
    pkg = load_json_file(os.path.join(root, "package.json"), warnings)
    name = ""
    description = ""
    dsh_bundle = False
    if isinstance(pkg, dict):
        name = str(pkg.get("name", "") or "")
        description = str(pkg.get("description", "") or "")[:200]
        dsh_bundle = isinstance(pkg.get("dsh", {}), dict) if isinstance(pkg.get("dsh", {}), (dict, type(None))) else False

    license_name = detect_license(root, warnings)
    modules, patch_kinds = parse_patch(root, warnings)
    caps = parse_capabilities(root, warnings)
    mcp_servers = parse_mcp(root, warnings)
    markers = scan_source_markers(root, warnings)

    dropped = []
    if markers["ui"]:
        dropped.append({"what": "UI / client 半", "why": "本 App 无 DOM 渲染入口，CLIENT_UI 被跳过"})
    if markers["host_mod"]:
        dropped.append({"what": "宿主行为钩子 / effect", "why": "无 tools/pre-execute、无 ctx.effect 对应物"})
    has_script_impl = any(c["impl_kind"] == "script" for c in caps) if caps else False

    # ── 路线 A：能不能**原样加载**（不重写，直接跑它的 lib/index.js）──
    #
    # 这个判定是 v2 新增的：v1 只会回答「能不能改写成能力声明」，
    # 于是把 dsh-purge 这种其实已经跑通的包判成 not-portable（因为它没有 plugins/*.json）。
    # 实际上 dsh 插件把能力写在代码里，能力声明不是必需的 —— 对这类包，
    # 「能不能加载 lib/index.js」才是真正该问的问题。
    entry_files = []
    lib_dir = os.path.join(root, "lib")
    if os.path.isdir(lib_dir):
        for dirpath, _dirnames, filenames in os.walk(lib_dir):
            for fn in filenames:
                if fn.endswith(".js") or fn.endswith(".mjs"):
                    entry_files.append(os.path.relpath(os.path.join(dirpath, fn), root))
    entry_files.sort()
    has_entries_file = os.path.isfile(os.path.join(root, "dsh-entries.json"))
    has_vendor = os.path.isdir(os.path.join(root, "node_modules"))
    # 可加载 = 有 ESM 入口 + 有 package.json（垫片据此 import）
    loadable = bool(entry_files) and isinstance(pkg, dict)
    load_blockers = []
    if loadable and not has_vendor:
        load_blockers.append("缺 node_modules：dsh 插件用 createRequire 找 @deepseek-ai/dsh-tools，不打包就会 cannot resolve")
    if loadable and not has_entries_file:
        load_blockers.append("没有 dsh-entries.json：默认只加载 lib/index.js；若功能拆在多个模块里（如 store + tools），需要入口链")
    has_mcp_impl = any(c["impl_kind"] == "mcp" for c in caps) if caps else False
    has_static = any(c["impl_kind"] == "static" for c in caps) if caps else False

    # 可移植性判断
    if not caps and not mcp_servers and not loadable:
        verdict = "not-portable"
        reason = "没有能力声明（plugins/*.json）、没有 mcp.json，也没有可加载的 lib/*.js"
    elif loadable and not caps:
        # 没有能力声明，但有可加载的 ESM 入口 —— 走「原样加载」这条路，不必重写。
        #
        # 这个分支必须排在 UI / host_mod 之前：dsh 插件普遍带客户端半与宿主钩子，
        # 但那不影响「它的工具能被加载」—— dsh-purge 就是既有 UI 又有宿主补丁，
        # 红队那 64 个工具照样跑起来了。旧顺序会把它误判成 not-portable。
        verdict = "loadable-asis"
        if load_blockers:
            verdict = "partial"
            reason = "有可加载入口，但缺前置：" + "；".join(load_blockers)
        else:
            reason = "没有 plugins/*.json，但有可加载的 dsh 入口：用 dsh-entries.json 原样加载（见 dsh-runtime.md）"
    elif markers["ui"] and not caps and not has_mcp_impl:
        verdict = "not-portable"
        reason = "只有 UI 半，没有可移植的工具能力"
    elif markers["host_mod"] and not caps:
        verdict = "not-portable"
        reason = "插件能力全在宿主钩子/effect 里，本 App 无可替换点"
    elif markers["ui"] or markers["host_mod"] or (caps and not (has_script_impl or has_mcp_impl or has_static)):
        verdict = "partial"
        reason = "有可移植能力，但也有 UI/宿主钩子痕迹或 impl 缺失，需人工甄别丢弃项"
    else:
        verdict = "portable"
        reason = "纯能力契约（script/mcp/static），无 UI 与宿主改写痕迹"

    notes = []
    if not license_name:
        notes.append("未发现 License：法律上默认保留所有权利，不能直接搬运，需联系上游授权")
    if has_script_impl:
        notes.append("含 script 工具：脚本照抄前必须人工通读，确认无恶意 exec/curl 后门")
    if markers["risk"]:
        notes.append("发现高风险痕迹（child_process/exec/eval/env 等），逐条人工核对")
    if not dsh_bundle and not modules:
        notes.append("既无 dsh.bundle 也无 module 清单，确认这是否真的是一个 dsh 包")
    if loadable:
        notes.append("有可加载入口：优先走「原样加载」（dsh-entries.json），不要重写成能力声明")
    for b in load_blockers:
        notes.append("原样加载的前提缺一项：" + b)

    return {
        "verdict": verdict,
        "reason": reason,
        "name": name or None,
        "description": description or None,
        "license": license_name,
        "dsh_bundle": dsh_bundle,
        "modules": modules,
        "patch_kinds": patch_kinds,
        "capabilities": caps,
        "mcp_servers": mcp_servers,
        "impl_kinds": sorted({c["impl_kind"] for c in caps if c["impl_kind"]}),
        # 路线 A 的证据：有入口就能原样加载，不必重写
        "loadable_asis": {
            "loadable": loadable,
            "entries": entry_files[:20],
            "entries_total": len(entry_files),
            "has_dsh_entries_json": has_entries_file,
            "has_node_modules": has_vendor,
            "blockers": load_blockers,
        },
        "markers": markers,
        "dropped": dropped,
        "warnings": warnings,
        "notes": notes,
        "disclaimer": "静态分析，不执行插件代码；verdict 仅供人工参考，License 与脚本安全需人自行判断",
    }


def main():
    if len(sys.argv) < 2:
        print(json.dumps({"error": "用法: dsh_probe.py <dsh插件目录绝对路径>"}, ensure_ascii=False))
        return 2
    root = os.path.abspath(sys.argv[1])
    if not os.path.isdir(root):
        print(json.dumps({"error": f"目录不存在: {root}"}, ensure_ascii=False))
        return 2
    try:
        print(json.dumps(analyze(root), ensure_ascii=False, indent=2))
    except Exception as exc:  # 兜底：任何意外都给可读错误，不把栈打给用户
        print(json.dumps({"error": f"分析失败: {exc}"}, ensure_ascii=False))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
