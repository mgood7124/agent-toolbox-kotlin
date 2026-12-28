# -*- coding: utf-8 -*-
# 自动生成，勿手改（改 rt_main.py 后跑 python3 scripts/gen_capability.py）。
# 本文件即工具「redteam_credential_by_host」的入口：宿主把正文交给 python3 -c，参数按声明顺序作为位置参数。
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

rt_boot.main("redteam_credential_by_host", sys.argv[1:])
