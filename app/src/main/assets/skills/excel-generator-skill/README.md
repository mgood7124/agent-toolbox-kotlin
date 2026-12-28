# Excel Generator Skill

用**表格源文件**生成 Excel：源码是一份人可读、可 diff、可手改的 Markdown `.md`，
`render` 把它变成带样式的 `.xlsx`。

## 为什么这样设计

旧版每次都是「JSON 直接出 xlsx」——数据只活在那一瞬的参数里。用户想改一个单元格、改一个标题，
模型只能把整张表重新生成一遍：既容易顺带改坏别的格子，也永远收敛不下来。

现在：

```
table.md  ──render──▶  table.xlsx
   ▲                       │
   └── 改一个格子 = 改这一行 ┘
```

## 快速开始

1. 写源文件（`write_file`，格式见 `examples/sample_table.md`）
2. 渲染：`skill_excel_generator_skill_render(source_path="...md")`
3. 改哪一格就 `edit_file` 改哪一行，再渲染一次 → 输出路径不变，覆盖旧文件

## 能力

- 表头样式（深蓝底 + 白色加粗、居中、外框）
- 隔行底色、细边框、行高 18、冻结首行
- 列类型自动推断（数值 / 金额 / 百分比 / 日期 / 文本），并套对应数字格式与对齐
- 列宽按内容自适应（8~48）
- 数值列自动加三色色阶 + 柱状图
- 工作表名取自源文件 `# 标题`

## 兼容模式

`skill_excel_generator_skill_generate` 仍在（JSON 数组 → xlsx），
只用于「数据只出现一次、不会回头改」的场景。

## 依赖

`openpyxl`（已在 `requirements.txt` 声明，宿主自动安装）；`python3` 在 `apt-requirements.txt`。
**不要**在提示词里临时 `pip install`——装了也是白装，声明文件里已经有了。
