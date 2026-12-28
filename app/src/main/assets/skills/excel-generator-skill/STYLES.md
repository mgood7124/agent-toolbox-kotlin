# 样式总览（63 种原生样式 + 内置主题）

> 不用记名字：`--list-styles` 会打印全部可选样式；也可以直接说中文别名。

## 一、Excel 原生表格样式（TableStyle*）—— 推荐

挂上后 Excel **自己渲染**，别人打开还能在「表格设计」里一键换样式。
共 63 种：`TableStyleLight1~21`、`TableStyleMedium1~21`、`TableStyleDark1~21`。

| 家族 | 观感 | 适合 |
|------|------|------|
| Light 1~21 | 极浅底色，只描边/表头带色 | 打印、正式报告 |
| Medium 1~21 | 表头实色 + 隔行条纹（默认档） | 屏幕阅读、汇报 |
| Dark 1~21 | 深色表头、整体偏暗 | 深色主题、看板 |

同一编号在三个家族里是**同色系**（如 Medium2 = 蓝色，Light9 = 浅蓝，Dark3 = 深蓝）。

### 简写与别名

| 写成 | 解析成 |
|------|--------|
| `TableStyleMedium9` / `tablestylemedium9` / `Medium_9` | 同名（大小写、下划线、连字符不敏感） |
| `medium9` / `light9` / `dark3` | 对应家族 |
| `9` | `TableStyleMedium9`（纯数字默认走 Medium） |
| `商务蓝` `商务` `蓝` `blue` | `TableStyleMedium2` |
| `蓝白` `浅蓝` `lightblue` | `TableStyleLight9` |
| `灰` `gray` `grey` | `TableStyleMedium9` |
| `浅灰` `灰白` `黑白` | `TableStyleLight1` |
| `绿` `green` | `TableStyleMedium7` |
| `浅绿` | `TableStyleLight11` |
| `橙` `橙黄` `红` `orange` | `TableStyleMedium3` |
| `紫` `purple` | `TableStyleMedium6` |
| `青` | `TableStyleMedium5` |
| `深色` `暗色` `dark` | `TableStyleDark2` |
| `无` `none` `plain` | 不挂表格对象（退回自绘主题） |

认不出来时**不会报错**，会退化为自绘主题并在输出里带一条 `warning`，
所以「猜错名字」最坏结果只是样式没变，不会出不来表。

## 二、内置自绘主题（不传 table_style 时的默认）

不依赖 Excel 表格对象，兼容性最好（WPS、Numbers、在线预览都稳）：

- 表头：深蓝 `1A3C5E` 底 + 白色加粗 + 居中 + 外框
- 数据行：隔行浅灰 `F5F7FA` + 细边框
- 数值列：三色色阶（红→黄→绿）
- 冻结首行 + 筛选按钮 + 行高 18

## 三、纯数据（`--raw` / `--no-style`）

只写值和数字格式，不涂色、不加表头样式。适合后续要自己做样式、或要再导入别的系统。
类型推断与数字格式**仍然生效**（金额 `#,##0.00`、百分比 `0.0%`）——那是数据，不是装饰。

## 四、其它可调项

| 开关 | 作用 |
|------|------|
| `--freeze=A2` | 冻结首行（默认） |
| `--freeze=B2` | 冻结首行 + 首列（宽表左列常驻） |
| `--freeze=none` | 不冻结 |
| `--no-filter` | 不加筛选按钮 |
| `--no-chart` | 不生成数值列图表 |
| `--list-styles` | 只打印样式清单 |

## 五、自动推断的类型与格式

| 原文 | 判定 | 落盘值 | 显示格式 |
|------|------|--------|----------|
| `1,280,000` | currency | `1280000.0` | `#,##0.00` |
| `12.5%` | percent | `0.125` | `0.0%` |
| `42` | number | `42` | 右对齐 |
| `2024-05-01` | datetime | 文本 | 居中 |
| `张三` | text | 文本 | 左对齐 + 自动换行 |

判定按**整列众数**，一列里个别脏值不会把整列判歪。
