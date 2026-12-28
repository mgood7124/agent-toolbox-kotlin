# Excel Generator Skill 索引

## 📂 文件列表
| 文件 | 说明 |
|------|------|
| `README.md` | 完整使用指南 |
| `WORKFLOW.md` | 工作流说明（**改一处就改源文件那一行**） |
| `quick_ref.md` | 快速参考卡片 |
| `skill.json` | 元数据与工具定义（`render` 为主，`generate` 为兼容） |
| `scripts/render.py` | **主路径**：Markdown 表格源 → Excel（注册为 `skill_excel_generator_skill_render`） |
| `scripts/excel_generator.py` | 兼容路径：JSON 数组 → Excel（`skill_excel_generator_skill_generate`） |
| `examples/sample_table.md` | 表格源写法示例（可直接复制改） |
| `requirements.txt` | Python 依赖声明（`openpyxl`），PRoot 就绪后自动安装 |

## 🚀 快速开始

### 推荐：先写源文件，再渲染（可反复修改）

1. `write_file` 写一个表格源 `.md`（格式见 `examples/sample_table.md`）
2. 渲染：`skill_excel_generator_skill_render(source_path="表格.md", output_path="表格.xlsx")`
3. 用户要改某个格子 → `edit_file` 改源文件里**那一行** → 再渲染一次（输出路径不变，覆盖）

### 兼容：一次性 JSON 直出（不可回头改）

`skill_excel_generator_skill_generate(data_json="[...]", output_path="...")`

## 🔗 相关路径
- Skill 目录（PRoot 内）: `/host/app/skills/excel-generator-skill`（宿主 `filesDir/skills/excel-generator-skill` 的映射；`/sdcard/Work` 不是默认加载位置）
- 脚本: `scripts/render.py`、`scripts/excel_generator.py`

## 🎨 样式（63 种原生 + 内置主题）

详见 `STYLES.md`。速记：

- `table_style="TableStyleMedium9"`（Light/Medium/Dark × 1~21，共 63 种）→ 挂 Excel 原生表格对象，用户打开可自行换样式
- 简写：`medium9` / `9` / `light9` / `dark3`；中文别名：`商务蓝` `浅灰` `绿` `橙` `紫` `深色` `无`
- 留空 = 内置自绘主题（深蓝表头 + 隔行条纹 + 数值色阶）
- `--raw` = 纯数据不涂色；`--freeze=B2` 冻结首行首列；`--no-filter` / `--no-chart` 关流选项
- 想看全部样式名：`skill_excel_generator_skill_render(source_path="--list-styles")` 或 `python3 scripts/render.py --list-styles`
