#!/usr/bin/env python3
# skill:excel-generator / script:render — 从 Markdown 表格源渲染 Excel
#
# 设计要点：**表格的源码是一份 Markdown 文件，不是一次性的 JSON 参数**。
# 用户要改一个单元格/改一个标题，只需要 edit_file 改那一行，再跑一次本脚本；
# 不需要把整份数据重新贴给模型重写一遍（那样每次都是「临时输出」，改动无法收敛）。
#
# 输入形态：
#   1) .md 源文件（推荐）：python3 render.py table.md out.xlsx
#   2) 不传输出路径      ：按源文件同名 .xlsx 落地（table.md → table.xlsx）
#   3) 内联 Markdown 文本：首参不是已存在的文件就当文本解析（兼容临时口头给一张表）
import sys, json, os, re, glob

from openpyxl import Workbook
from openpyxl.chart import BarChart, LineChart, Reference, Series
from openpyxl.chart.label import DataLabelList
from openpyxl.formatting.rule import ColorScaleRule, IconSetRule
from openpyxl.styles import Alignment, Border, Font, PatternFill, Side
from openpyxl.utils import get_column_letter

# ── 与既有 generate 脚本保持一致的类型判定口径 ────────────────────────────
_TYPE_PRIORITY = ["number", "currency", "percent", "datetime", "date", "text"]


def detect_type(value):
    """智能检测数据类型"""
    if value is None or value == "":
        return "empty"
    if isinstance(value, (int, float)):
        return "number"
    if isinstance(value, str):
        s = value.strip()
        date_patterns = [
            r"^\d{4}-\d{2}-\d{2}(T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})?)?$",
            r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$",
        ]
        for pattern in date_patterns:
            if re.match(pattern, s):
                return "datetime"
        if re.match(r"^-?\d+(\.\d+)?%$", s):
            return "percent"
        if re.match(r"^[¥$€]?\d{1,3}(,\d{3})*(\.\d{1,2})?$", s):
            return "currency"
        if re.match(r"^-?\d+(\.\d+)?$", s):
            return "number"
        return "text"
    return "text"


def to_cell_value(raw, data_type):
    """把 Markdown 里的原文转成 Excel 该有的值（数值别存成字符串）。"""
    s = "" if raw is None else str(raw).strip()
    if s == "":
        return None
    if data_type == "number":
        try:
            f = float(s.replace(",", ""))
            return int(f) if f == int(f) else f
        except ValueError:
            return s
    if data_type == "percent":
        try:
            return float(s.rstrip("%")) / 100.0
        except ValueError:
            return s
    if data_type == "currency":
        try:
            return float(re.sub(r"[¥$€,]", "", s))
        except ValueError:
            return s
    return s


def parse_markdown(text):
    """解析 Markdown 表格源。

    返回 {"title": str, "headers": [str], "rows": [[str]], "notes": str}。
    容错优先：分隔行、对齐冒号、首尾竖线缺失、代码围栏都能吃。
    """
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    title = ""
    headers = []
    rows = []
    notes = []
    # 代码围栏里的表格才是「正式源」：一旦出现过围栏，就只认围栏里的内容，
    # 否则文档里的写法示例会被当成真数据渲染出去。
    fenced_lines = []
    plain_lines = []
    in_fence = False
    for raw in lines:
        if raw.strip().startswith("```"):
            in_fence = not in_fence
            fenced_lines.append("")  # 围栏边界当作空行，保持段落切分
            continue
        (fenced_lines if in_fence else plain_lines).append(raw)
    has_table = any(l.strip().startswith("|") for l in fenced_lines)
    lines = fenced_lines if has_table else plain_lines
    in_fence = False

    def split_row(line):
        s = line.strip()
        if s.startswith("|"):
            s = s[1:]
        if s.endswith("|"):
            s = s[:-1]
        return [c.strip() for c in s.split("|")]

    def is_separator(line):
        s = line.strip().strip("|")
        return bool(s) and all(re.fullmatch(r":?-{1,}:?", c.strip()) for c in s.split("|") if c.strip() != "")

    for raw_line in lines:
        line = raw_line.rstrip()
        stripped = line.strip()
        if stripped.startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        if not title and stripped.startswith("# "):
            title = stripped[2:].strip()[:31]
            continue
        if stripped.startswith("|"):
            if is_separator(stripped):
                continue
            cells = split_row(stripped)
            if not headers:
                headers = cells
            else:
                # 补齐/截断到表头列数，避免少一列错位
                cells = (cells + [""] * len(headers))[: len(headers)]
                rows.append(cells)
            continue
        if stripped.startswith("## ") or stripped.startswith("### "):
            notes.append(stripped.lstrip("#").strip())
            continue
        if notes and stripped:
            notes.append(stripped)

    # 表格后紧跟的普通段落也算说明，但不进 Excel；这里只用于回显
    return {
        "title": title,
        "headers": [h for h in headers],
        "rows": rows,
        "notes": "\n".join(notes).strip(),
    }


# ── 样式 ────────────────────────────────────────────────────────────────
_HEADER_FONT = Font(name="微软雅黑", size=11, bold=True, color="FFFFFF")
_HEADER_FILL = PatternFill(start_color="1A3C5E", end_color="1A3C5E", fill_type="solid")
_HEADER_ALIGN = Alignment(horizontal="center", vertical="center", wrap_text=True)
_HEADER_BORDER = Border(
    bottom=Side(style="medium", color="0D233A"),
    top=Side(style="medium", color="0D233A"),
    left=Side(style="thin", color="8BA3C7"),
    right=Side(style="thin", color="8BA3C7"),
)
_EVEN_FILL = PatternFill(start_color="F5F7FA", end_color="F5F7FA", fill_type="solid")
_BODY_FONT = Font(name="微软雅黑", size=10)


# ── 主题（Excel 内置表格样式 / 配色 / 条件格式组合）────────────────────
#
# 用户要的「表格样式」有两个不同层面的东西，这里都覆盖：
#
#   1. **Excel 原生表格样式**（TableStyleLight/Medium/Dark 1~21，共 63 种）：
#      由 Excel 自己渲染，别人打开文件后在「表格设计」里能直接换——这是最「正规」的一层。
#      用 python 只写样式名，单元格样式交给 Excel，文件体积也小。
#   2. **我们自绘的样式**（表头底色/条纹/边框/条件格式）：不依赖 Excel 的表格对象，
#      兼容性最好，也是给「不想被表格对象约束」的人用的。
#
# 名字解析走别名：用户说「商务蓝」不该逼他记住 TableStyleMedium2。

_TABLE_STYLE_PREFIX = ("TableStyleLight", "TableStyleMedium", "TableStyleDark")


def _all_table_style_names():
    names = []
    for pref in _TABLE_STYLE_PREFIX:
        for i in range(1, 22):
            names.append(f"{pref}{i}")
    return names


TABLE_STYLE_NAMES = _all_table_style_names()

# 别名 → 内置样式名。键全部小写，匹配时也小写。
TABLE_STYLE_ALIASES = {
    # 中文口语
    "商务蓝": "TableStyleMedium2",
    "商务": "TableStyleMedium2",
    "蓝": "TableStyleMedium2",
    "蓝白": "TableStyleLight9",
    "浅蓝": "TableStyleLight9",
    "深蓝": "TableStyleMedium2",
    "灰": "TableStyleMedium9",
    "浅灰": "TableStyleLight1",
    "灰白": "TableStyleLight1",
    "绿": "TableStyleMedium7",
    "浅绿": "TableStyleLight11",
    "橙": "TableStyleMedium3",
    "橙黄": "TableStyleMedium3",
    "红": "TableStyleMedium3",
    "紫": "TableStyleMedium6",
    "青": "TableStyleMedium5",
    "深色": "TableStyleDark2",
    "暗色": "TableStyleDark2",
    "黑白": "TableStyleLight1",
    "无": "",
    "none": "",
    "plain": "",
    # 英文口语
    "blue": "TableStyleMedium2",
    "lightblue": "TableStyleLight9",
    "gray": "TableStyleMedium9",
    "grey": "TableStyleMedium9",
    "green": "TableStyleMedium7",
    "orange": "TableStyleMedium3",
    "purple": "TableStyleMedium6",
    "dark": "TableStyleDark2",
}


def resolve_table_style(raw):
    """把用户/AI 给的样式名收敛成 Excel 认的 63 个之一；认不出来返回 ""（= 不用表格对象）。

    解析顺序：原样（大小写不敏感）→ 别名表 → 只给数字（视为 Medium N）→ 只给 light/medium/dark → 放弃。
    """
    if not raw:
        return ""
    s = str(raw).strip()
    if not s:
        return ""
    low = s.lower().replace(" ", "").replace("-", "").replace("_", "")
    # 1) 完整名（大小写不敏感）
    for name in TABLE_STYLE_NAMES:
        if name.lower() == low:
            return name
    # 2) 别名
    if s in TABLE_STYLE_ALIASES:
        return TABLE_STYLE_ALIASES[s]
    if low in TABLE_STYLE_ALIASES:
        return TABLE_STYLE_ALIASES[low]
    # 3) 纯数字 → Medium N（最常用的家族）
    if re.fullmatch(r"\d{1,2}", s):
        n = int(s)
        if 1 <= n <= 21:
            return f"TableStyleMedium{n}"
    # 4) light9 / medium2 / dark3
    m = re.fullmatch(r"(light|medium|dark)(\d{1,2})", low)
    if m:
        n = int(m.group(2))
        if 1 <= n <= 21:
            return f"TableStyle{m.group(1).capitalize()}{n}"
    return ""


def build_workbook(table, table_style="", no_style=False, freeze="A2", autofilter=True):
    """把 parse_markdown 的结果渲染成 Workbook（纯内存，不落盘）。

    两条路线二选一：
      - table_style 非空 → 挂 Excel **原生表格对象**（ListObject），样式由 Excel 渲染，
        63 种内置样式随便挑，且别人打开后能在「表格设计」里直接换。
      - table_style 为空   → 我们自绘（表头底色 + 条纹 + 边框），兼容性最好。
    no_style=True 时两条都不做，只留纯数据（用户明确要「原始表」时用）。
    """
    headers = table["headers"]
    rows = table["rows"]
    title = table.get("title") or ""

    wb = Workbook()
    ws = wb.active
    if title:
        ws.title = title[:31]

    if not headers:
        return wb, []

    # 每列的类型（按整列众数判定，空值不投票）
    col_types = {}
    for col_idx, header in enumerate(headers):
        votes = {}
        for row in rows:
            t = detect_type(row[col_idx] if col_idx < len(row) else "")
            if t != "empty":
                votes[t] = votes.get(t, 0) + 1
        if votes:
            best = max(votes.items(), key=lambda kv: (kv[1], -_TYPE_PRIORITY.index(kv[0]) if kv[0] in _TYPE_PRIORITY else -99))
            col_types[header] = best[0]
        else:
            col_types[header] = "text"

    # 表头。原生表格模式下**不涂色**：单元格自绘样式会盖掉 Excel 的表格样式渲染，
    # 用户就换不动样式了；此时只保留对齐与列宽这类不改颜色的设置。
    native = bool(table_style) and not no_style
    for col_idx, header in enumerate(headers, 1):
        cell = ws.cell(row=1, column=col_idx, value=header)
        cell.alignment = _HEADER_ALIGN
        if not native and not no_style:
            cell.font = _HEADER_FONT
            cell.fill = _HEADER_FILL
            cell.border = _HEADER_BORDER
    ws.row_dimensions[1].height = 26

    # 数据
    for r_idx, row in enumerate(rows, 2):
        for c_idx, header in enumerate(headers, 1):
            data_type = col_types.get(header, "text")
            raw = row[c_idx - 1] if c_idx - 1 < len(row) else ""
            cell = ws.cell(row=r_idx, column=c_idx, value=to_cell_value(raw, data_type))
            if not native and not no_style:
                cell.font = _BODY_FONT
                cell.border = Border(
                    bottom=Side(style="hair", color="D9DEE7"),
                    left=Side(style="thin", color="E4E8EF"),
                    right=Side(style="thin", color="E4E8EF"),
                )
                if r_idx % 2 == 0:
                    cell.fill = _EVEN_FILL
            if data_type in ("number", "currency", "percent"):
                cell.alignment = Alignment(horizontal="right", vertical="center")
                if data_type == "currency":
                    cell.number_format = "#,##0.00"
                elif data_type == "percent":
                    cell.number_format = "0.0%"
            elif data_type == "datetime":
                cell.alignment = Alignment(horizontal="center", vertical="center")
            else:
                cell.alignment = Alignment(horizontal="left", vertical="center", wrap_text=True)

    # 智能列宽（从数据行取内容宽度，别把表头撑成主列）
    for col_idx, header in enumerate(headers, 1):
        max_len = 0
        for r_idx in range(2, len(rows) + 2):
            val = ws.cell(row=r_idx, column=col_idx).value
            if val is not None:
                max_len = max(max_len, len(str(val)))
        # 列宽上限压到 48，避免长备注把整列撑爆
        ws.column_dimensions[get_column_letter(col_idx)].width = min(max(8, max_len + 3), 48)

    # 冻结：freeze="" / "none" / "0" 表示不冻结；其余按 A1 记法。默认冻结表头。
    fz = (freeze or "").strip()
    if fz.lower() in ("", "none", "0", "false", "off"):
        ws.freeze_panes = None
    else:
        ws.freeze_panes = fz

    for r_idx in range(1, len(rows) + 2):
        ws.row_dimensions[r_idx].height = 18

    # 筛选按钮：挂在首行，excel/wps/numbers 都认
    if autofilter and headers and not no_style:
        ws.auto_filter.ref = f"A1:{get_column_letter(len(headers))}{len(rows) + 1}"

    # 原生表格对象：Excel 自己渲染样式（63 种内置 + 条纹/首列/末列开关）
    if native:
        try:
            from openpyxl.worksheet.table import Table, TableStyleInfo
            ref = f"A1:{get_column_letter(len(headers))}{len(rows) + 1}"
            name = "T_" + re.sub(r"[^0-9A-Za-z_]", "_", (title or "table"))[:24]
            tb = Table(displayName=name or "T_Table", ref=ref)
            tb.tableStyleInfo = TableStyleInfo(
                name=table_style,
                showFirstColumn=False,
                showLastColumn=False,
                showRowStripes=True,
                showColumnStripes=False,
            )
            ws.add_table(tb)
        except Exception as e:
            # 表格对象失败（重名/范围非法）不该让整表渲染不出来，退化成自绘表头
            for col_idx in range(1, len(headers) + 1):
                cell = ws.cell(row=1, column=col_idx)
                cell.font = _HEADER_FONT
                cell.fill = _HEADER_FILL
                cell.border = _HEADER_BORDER
            print(json.dumps({"warning": f"原生表格样式挂载失败，已退化为自绘表头：{e}"}, ensure_ascii=False))

    # 数值列加色阶，视觉上一眼能看出高低（no_style 时不加）
    for col_idx, header in enumerate(headers, 1):
        if no_style:
            break
        if col_types.get(header) not in ("number", "currency"):
            continue
        if len(rows) < 2:
            continue
        col = get_column_letter(col_idx)
        cf_ref = f"{col}2:{col}{len(rows) + 1}"
        ws.conditional_formatting.add(
            cf_ref,
            ColorScaleRule(
                start_type="min", start_color="F8696B",
                mid_type="percentile", mid_value=50, mid_color="FFEB84",
                end_type="max", end_color="63BE7B",
            ),
        )

    return wb, (headers, [col_types.get(h, "text") for h in headers])


def add_charts(wb, headers_types):
    """数值列自动配柱状图/折线图（与 generate 脚本行为对齐）。"""
    headers, types = headers_types if headers_types else ([], [])
    if not headers:
        return
    ws = wb.active
    num_cols = [(i, h) for i, h in enumerate(headers, 1) if types[i - 1] in ("number", "currency")]
    if not num_cols:
        return
    total_rows = ws.max_row
    if total_rows < 2:
        return
    cat_ref = Reference(ws, min_col=1, min_row=2, max_row=total_rows)
    chart_row = total_rows + 3

    for chart_idx, (num_idx, num_header) in enumerate(num_cols):
        chart = BarChart()
        chart.type = "col"
        chart.title = f"{num_header} 对比"
        chart.y_axis.title = num_header
        chart.add_data(Reference(ws, min_col=num_idx, min_row=2, max_row=total_rows), titles_from_data=False)
        chart.set_categories(cat_ref)
        chart.dataLabels = DataLabelList()
        chart.dataLabels.showVal = True
        chart.style = 10
        chart.width = 14
        chart.height = 8
        ws.add_chart(chart, f"{get_column_letter(1 + chart_idx * 13)}{chart_row}")


def render(src, out_path=None, chart=True, title_override=None,
           table_style="", no_style=False, freeze="A2", autofilter=True):
    """渲染主流程。

    table_style: Excel 内置表格样式（TableStyleLight/Medium/Dark 1~21，或中文别名如「商务蓝」）。
                 传了就挂原生表格对象，样式交给 Excel；传空则用自绘样式。
    no_style:    只要数据、不要任何装饰（纯原始表）。
    freeze:      冻结位置（A2 = 冻结首行；none = 不冻结）。
    autofilter:  是否加筛选按钮。
    title_override 用于兼容工具层把「无值参数」也当位置参数传进来的情况。
    """
    """渲染主流程。返回结果 dict（由 __main__ 打印成 JSON）。"""
    if os.path.exists(src):
        with open(src, "r", encoding="utf-8") as f:
            text = f.read()
        if not out_path:
            out_path = os.path.splitext(src)[0] + ".xlsx"
    else:
        text = src
        if not out_path:
            out_path = "table.xlsx"

    table = parse_markdown(text)
    if title_override:
        table["title"] = str(title_override).strip()[:31]
    if not table["headers"]:
        return {"ok": False, "error": "没有解析到表格：源文件里需要有 Markdown 表格（| 表头 | ... | + |---|---|）"}

    style = resolve_table_style(table_style)
    if table_style and not style:
        print(json.dumps({
            "warning": f"未识别的表格样式「{table_style}」，已用自绘样式；可用：" +
                       "TableStyleLight/Medium/Dark + 1~21，或 商务蓝/浅灰/绿/橙/紫/深色 等别名",
        }, ensure_ascii=False))
    wb, types = build_workbook(
        table,
        table_style=style,
        no_style=no_style,
        freeze=freeze,
        autofilter=autofilter,
    )
    if chart:
        try:
            add_charts(wb, types)
        except Exception as e:  # 图表失败不该让整张表渲染不出来
            print(json.dumps({"warning": f"图表生成失败（已跳过）：{e}"}, ensure_ascii=False))

    parent = os.path.dirname(os.path.abspath(out_path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    wb.save(out_path)

    return {
        "ok": True,
        "output": os.path.abspath(out_path),
        "title": table["title"],
        "rows": len(table["rows"]),
        "cols": len(table["headers"]),
        "headers": table["headers"],
        "types": [t for t in types[1]] if types else [],
        "size_kb": round(os.path.getsize(out_path) / 1024.0, 1),
    }




def style_catalog():
    """把可选样式整理成「按色系分组」的清单，供工具回显与文档使用。

    给模型看的原因：样式名（TableStyleMedium9）光靠猜命中率极低。
    与其让它试错 63 次，不如让它先看一眼清单——一次调用几十个 token 就够。
    """
    light = [n for n in TABLE_STYLE_NAMES if n.startswith("TableStyleLight")]
    medium = [n for n in TABLE_STYLE_NAMES if n.startswith("TableStyleMedium")]
    dark = [n for n in TABLE_STYLE_NAMES if n.startswith("TableStyleDark")]
    return {
        "native_table_styles": {
            "说明": "Excel 原生表格样式：挂上后 Excel 自己渲染，用户打开还能在「表格设计」里换",
            "Light": light,
            "Medium": medium,
            "Dark": dark,
        },
        "aliases": {k: v for k, v in sorted(TABLE_STYLE_ALIASES.items()) if v},
        "builtin_themes": {
            "自绘（默认）": "深蓝表头 + 隔行浅灰条纹 + 细边框 + 数值色阶（不依赖 Excel 表格对象）",
            "raw / no_style": "只要数据，不涂任何颜色",
        },
        "other_options": {
            "freeze": "A2 冻结首行（默认） / B2 冻结首行首列 / none 不冻结",
            "autofilter": "默认开；--no-filter 关闭",
            "chart": "默认开（柱状图）；--no-chart 关闭",
        },
    }


def _wants_style_list(argv):
    """--list-styles 既可以当命令行开关，也可能被工具层塞进 source_path 位置参数。"""
    return any("list-styles" in a or "list_styles" in a for a in argv)


if __name__ == "__main__" and _wants_style_list(sys.argv[1:]):
    print(json.dumps(style_catalog(), ensure_ascii=False, indent=1))
    sys.exit(0)


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    flags = [a for a in sys.argv[1:] if a.startswith("--")]
    # 样式也可以写成 --style=TableStyleMedium2（用具名开关，比记位置更不容易错）
    style_arg = ""
    for f in flags:
        if f.startswith("--style="):
            style_arg = f.split("=", 1)[1]
    freeze_arg = "A2"
    for f in flags:
        if f.startswith("--freeze="):
            freeze_arg = f.split("=", 1)[1]
    if not args:
        print(json.dumps({
            "error": "缺少参数：需要表格源路径或 Markdown 文本",
            "usage": ["python3 render.py <table.md> [out.xlsx]", "python3 render.py '| 列A | 列B |\\n|---|---|\\n| 1 | 2 |' out.xlsx"],
        }, ensure_ascii=False))
        sys.exit(1)
    try:
        # 位置参数按顺序消费：空串一律当「没传」，避免工具层把「无值参数」也塞进来占位。
        pos = [a for a in args if a != ""]
        result = render(
            pos[0],
            pos[1] if len(pos) > 1 else None,
            chart="--no-chart" not in flags,
            title_override=pos[2] if len(pos) > 2 else None,
            table_style=style_arg or (pos[3] if len(pos) > 3 else ""),
            no_style="--no-style" in flags or "--raw" in flags,
            freeze=freeze_arg,
            autofilter="--no-filter" not in flags,
        )
    except Exception as e:
        print(json.dumps({"ok": False, "error": f"{type(e).__name__}: {e}"}, ensure_ascii=False))
        sys.exit(1)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    sys.exit(0 if result.get("ok") else 1)
