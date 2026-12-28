# -*- coding: utf-8 -*-
"""工具分发：把「工具名 + 按声明顺序的位置参数」变成一次实现调用。

分工：新增模块各管一摊，本文件只做「工具名 → 函数」的路由表。
路由表**手写而非按名字反射查找**：反射会把拼错的名字静默变成「工具还没实现」，
而手写表里少一行会在下面的一致性检查里立刻炸出来。
"""

import rt_main as MAIN
import rt_rt as R
import rt_ops as O
import rt_score as SC
import rt_sess as SES
import rt_extra as EX
import rt_ev as EV
import rt_chain as CH
import rt_kb as KB
import rt_unk as UK
import rt_misc as MI

TOOLS = MAIN.TOOLS

HANDLERS = {
    # ── 基础（rt_ops）
    "redteam_preflight": O.cmd_preflight,
    "redteam_engagement_open": O.cmd_engagement_open,
    "redteam_engagement_list": O.cmd_engagement_list,
    "redteam_asset_add": O.cmd_asset_add,
    "redteam_asset_query": O.cmd_asset_query,
    "redteam_asset_test": O.cmd_asset_test,
    "redteam_asset_stats": O.cmd_asset_stats,
    "redteam_asset_link": O.cmd_asset_link,
    "redteam_vuln_add": O.cmd_vuln_add,
    "redteam_vuln_query": O.cmd_vuln_query,
    "redteam_credential_add": O.cmd_credential_add,
    "redteam_credential_list": O.cmd_credential_list,
    "redteam_access_add": O.cmd_access_add,
    "redteam_access_list": O.cmd_access_list,
    "redteam_webshell_add": O.cmd_webshell_add,
    "redteam_tunnel_add": O.cmd_tunnel_add,
    "redteam_entry_list": O.cmd_entry_list,
    "redteam_entry_check": O.cmd_entry_check,
    "redteam_http_evidence_add": O.cmd_http_evidence_add,
    "redteam_step_add": O.cmd_step_add,
    # ── 计分 / 报告（rt_score）
    "redteam_score_list": SC.cmd_score_list,
    "redteam_score_hit": SC.cmd_score_hit,
    "redteam_score_report": SC.cmd_score_report,
    "redteam_poc_search": SC.cmd_poc_search,
    "redteam_poc_add": SC.cmd_poc_add,
    "redteam_poc_get": SC.cmd_poc_get,
    "redteam_report": SC.cmd_report,
    # ── 会话绑定 / 槽位（rt_sess）
    "redteam_session_bind": SES.cmd_session_bind,
    "redteam_session_info": SES.cmd_session_info,
    "redteam_session_check": SES.cmd_session_check,
    "redteam_sessions": SES.cmd_sessions,
    "redteam_agent_slot": SES.cmd_agent_slot,
    # ── 资产 / 漏洞补充（rt_extra）
    "redteam_asset_get": EX.cmd_asset_get,
    "redteam_asset_graph": EX.cmd_asset_graph,
    "redteam_asset_assess": EX.cmd_asset_assess,
    "redteam_asset_timeline": EX.cmd_asset_timeline,
    "redteam_vuln_update": EX.cmd_vuln_update,
    "redteam_credential_by_host": EX.cmd_credential_shots,
    # ── 证据链（rt_ev）
    "redteam_evidence_record": EV.cmd_evidence_record,
    "redteam_evidence_verify": EV.cmd_evidence_verify,
    "redteam_evidence_upgrade": EV.cmd_evidence_upgrade,
    "redteam_evidence_list": EV.cmd_evidence_list,
    "redteam_unverified_count": EV.cmd_unverified_count,
    # ── 攻击链 / 文件 / 路径（rt_chain）
    "redteam_attack_path": CH.cmd_attack_path,
    "redteam_chain": CH.cmd_chain,
    "redteam_chain_add": CH.cmd_chain_add,
    "redteam_attack_chain": CH.cmd_attack_chain,
    "redteam_attack_file_add": CH.cmd_attack_file_add,
    "redteam_attack_file_list": CH.cmd_attack_file_list,
    "redteam_report_targets": CH.cmd_report_targets,
    # ── POC 知识库（rt_kb）
    "redteam_poc_list": KB.cmd_poc_list,
    "redteam_poc_update": KB.cmd_poc_update,
    "redteam_poc_use": KB.cmd_poc_use,
    # ── 未解之谜（rt_unk）
    "redteam_unknown_record": UK.cmd_unknown_record,
    "redteam_unknown_resolve": UK.cmd_unknown_resolve,
    "redteam_unknown_list": UK.cmd_unknown_list,
    # ── 网段 / web / 域名 / 截图 / 计分补充（rt_misc）
    "redteam_web_list": MI.cmd_web_list,
    "redteam_domain_index": MI.cmd_domain_index,
    "redteam_segment_list": MI.cmd_segment_list,
    "redteam_webshell_list": MI.cmd_webshell_list,
    "redteam_webshell_update": MI.cmd_webshell_update,
    "redteam_tunnel_list": MI.cmd_tunnel_list,
    "redteam_tunnel_update": MI.cmd_tunnel_update,
    "redteam_shot_add": MI.cmd_shot_add,
    "redteam_shot_list": MI.cmd_shot_list,
    "redteam_shot_delete": MI.cmd_shot_delete,
    "redteam_score_point_save": MI.cmd_score_point_save,
    "redteam_asset_edge_add": MI.cmd_asset_edge_add,
}


def _check_coverage():
    """启动自检：声明的工具必须有实现，有实现的工具必须有声明。"""
    declared = set(TOOLS.keys())
    impl = set(HANDLERS.keys())
    missing = sorted(declared - impl)
    orphan = sorted(impl - declared)
    if missing or orphan:
        raise RuntimeError(
            "工具路由表与声明不一致："
            + (" 声明了但没实现 " + ", ".join(missing) if missing else "")
            + (" 实现了但没声明 " + ", ".join(orphan) if orphan else ""))


_check_coverage()


def run_with_names(tool_name, names, argv):
    spec = TOOLS.get(tool_name)
    if spec is None:
        return {"ok": False, "error": "未知工具：" + tool_name}
    args = {}
    for i, n in enumerate(names):
        args[n] = argv[i] if i < len(argv) else ""
    fn = HANDLERS.get(tool_name)
    if fn is None:
        return {"ok": False, "error": "工具已声明但还没实现：" + tool_name}
    try:
        return fn(args)
    except R.ToolError as e:
        return {"ok": False, "error": str(e)}


def render_panel(request_text):
    return SC.render_panel(request_text)
