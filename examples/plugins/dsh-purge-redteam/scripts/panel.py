# -*- coding: utf-8 -*-
"""面板入口：stdin 收请求 JSON，stdout 回组件树（宿主渲染协议 v1）。"""

import glob
import os
import sys

base = os.environ.get("REDTEAM_PLUGIN_ROOT") or ""
if not base or not os.path.isdir(base):
    base = "/data/user/0/com.mcp/files/plugins/dsh-purge-redteam"
if not os.path.isdir(base):
    hits = glob.glob("/data/user/0/*/files/plugins/dsh-purge-redteam")
    base = hits[0] if hits else base
sys.path.insert(0, os.path.join(base, "scripts"))

import rt_boot

rt_boot.panel()
