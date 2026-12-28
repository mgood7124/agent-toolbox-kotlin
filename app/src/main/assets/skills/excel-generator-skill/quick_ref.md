# 快速参考

## 一句话

表格源码是一份 `.md`；改一个格子 = 改那一行 + 重跑渲染。别每次重新生成整张表。

## 源文件格式

```markdown
# 工作表名

| 列A | 列B |
|-----|-----|
| 1   | 2   |
```

（`# 标题` → 工作表名；`## 说明` 之后不回写 Excel；源文件里带示例时把真表格放进 ``` 围栏）

## 三个动作

| 场景 | 做法 |
|------|------|
| 新建表 | `write_file` 写 `.md` → `render` |
| 改单元格/改字 | `read_file` 拿 sha256 → `edit_file` 换那一行 → `render` |
| 加一行/删一行 | `edit_file` 在末尾/目标行插入或删除一行 → `render` |

## 渲染参数

- `source_path`：`.md` 路径（或直接传 Markdown 文本）
- `output_path`：留空 = 与源文件同名 `.xlsx`
- `no_chart`：`--no-chart` 关闭图表

## 样式怎么选

| 想要 | 传参 |
|------|------|
| 商务/正式 | `table_style="商务蓝"` 或 `TableStyleMedium2` |
| 打印省墨 | `table_style="light9"` / `浅灰` |
| 深色看板 | `table_style="dark3"` / `深色` |
| 不想被表格对象约束 | 留空（默认自绘主题） |
| 只要数据 | `no_style="--raw"` |

宽表加 `freeze="B2"`（首行+首列常驻）。
