# M92 财务报表 Excel 导出（统一导出内核）

> 目标：财务报表从「只能在页面看」变成「能带走」。首批覆盖六张财务/分析报表，统一一套导出内核，后续单据列表按同一套扩展。
> 对标：SAP（`FBV3`/`F.01` 的 ALV 导出）、用友/金蝶（各报表页均带「导出 Excel」）、Odoo（`Export` 直接出 xlsx）——**中小企业的财务报表第一用途就是导成 Excel 发给老板/会计/税局**，这是日常动作，不是锦上添花。

## 0. 结论

现状：全仓**没有任何 Excel 导出能力**——`grep` 全仓无 `EasyExcel` / `XSSFWorkbook` / `SXSSFWorkbook` / `application/vnd.openxmlformats`，前端 6 个报表页也没有导出按钮。财务报表只能看不能用。

方案：在 `yichen-erp-finance` 建一套**统一导出内核**（`ExcelExporter` + `ExportSheet` + `ExportColumn`），六个端点复用既有查询方法（同参数、同口径、同权限码），前端一个 `downloadFile` 工具 + 六个「导出」按钮。**无迁移、无 DDL、不动任何查询口径**。

## 1. 现状核查（真机 / 代码，2026-12-26）

| 项 | 事实 |
|---|---|
| Excel 依赖 | 全仓无 POI / EasyExcel；本地仓库 `poi` / `poi-ooxml` / `poi-ooxml-lite` 的 `5.4.1` 均已在 `~/.m2`（离线可构） |
| 页面导出按钮 | `views/finance/*.vue` 与 `views/report/*.vue` 均无「导出」 |
| 六个查询端点 | `GET /finance/reports/balance-sheet` · `/profit` · `/cash-flow` · `/ledger` · `/general-ledger`（权限均 `fin:report`）、`GET /reports/aging`（`report:analysis`） |
| 全局响应包装 | **无** `ResponseBodyAdvice`（`framework/config` 只有 `GlobalExceptionHandler`），所以 `ResponseEntity<byte[]>` 不会被包成 `Result` |
| 模块依赖 | `yichen-erp-report` 已依赖 `yichen-erp-finance`，故内核放 finance、两端点都能用（不必打破「业务模块不互相依赖」——方向本来就是 report → finance） |
| 真机报表状态 | 资负表 `diff=0 balanced=true`、现金流 `diff=0 balanced=true / indirect.reconciled=true`、利润表 `balanced=true`、试算平衡全表与每月借贷均 0 差异 |

真机数字（导出可用于比对的金标准，2026-12-26）：

```
资产负债表  totalAssets 91998.4157 = totalLiabEquity 91998.4157, diff 0.00
利润表      metrics.revenue / cost / grossProfit 三组（本期 + 本年累计）
现金流量表  netIncrease -17046.9, openingCash 20000.0, closingCash 2953.1
            indirect.operatingNet 953.1 = directOperatingNet 953.1
```

## 2. 方案取舍

| # | 方案 | 结论 | 理由 |
|---|---|---|---|
| A | **后端生成 xlsx（POI），前端 download blob** | **选** | 口径在后端唯一来源；金额是数值单元格；多 sheet（现金流直接法 + 间接法）天然支持 |
| B | 前端把已渲染的 DOM 表格导成 CSV | 否 | 拿不到「当前未滚动到的行」与「被折叠的列」；金额变成字符串，财务不能继续算；多 sheet 无解 |
| C | 前端用 SheetJS 按接口 JSON 拼 xlsx | 否 | 报表口径（列顺序、合计、校验行）会在前端再实现一遍，等于第二份真值；与坑 62「同一报表两个数字」同源 |
| D | 导出接口返回 base64 塞进 `Result<String>` | 否 | 5 万行 xlsx ≈ 数 MB，base64 再膨胀 33%，还要在浏览器里解码，白烧内存 |
| E | 只做「后端返回 CSV」 | 否 | CSV 不含格式/多 sheet/数字格式，Excel 打开中文需 BOM 兜底；财务要的是能直接贴进报表模板的 xlsx |

## 3. 决策

| # | 决策 | 说明 |
|---|---|---|
| D1 | **Apache POI `5.4.1`**，版本进父 POM `dependencyManagement` | 不用 EasyExcel：原作者已停止维护，且强绑阿里系依赖。不用 POI `6.x`：跨大版本移除了部分旧 API，5.4.x 是当季最成熟主线。`poi-ooxml` 传递依赖（`xmlbeans` / `commons-compress` / `SparseBitSet` / `curvesapi` / `poi-ooxml-lite`）在本地仓库已有 5.4.1，离线可构 |
| D2 | **导出 = 页面所见**：同参数、同口径、调用**同一个 Service 方法**，只多一层「排版」 | 不给导出留第二份口径。报表若因筛选/参数变化，导出必须同步变化（账龄「合计随筛选」见坑 64，导出照抄） |
| D3 | **金额写成数值单元格 + `#,##0.00` 格式**，不写字符串 | 财务要在 Excel 里继续求和/透视。`BigDecimal → double` 是 POI 唯一路径：18,4 精度、金额 < 1e14 时 double 绝对误差 < 1e-2 分，安全；测试里锁「导出值与原值差 < 0.00005」 |
| D4 | **合计行写「算好的值」，不写 Excel 公式** | 公式只在 Excel/WPS 打开时求值，pandas/开放平台读会拿到公式串；且报表合计是后端口径（如账龄随筛选），公式重算会与后端不一致 |
| D5 | **流式 `SXSSFWorkbook(200)` + `setCompressTempFiles(true)`**，行数上限 **50,000**，超了抛 `10001`「本次导出行数 N 超过上限 50000，请缩小时间范围」 | 别让一次「导出全部历史」把 JVM 打满；上限也可当「参数填错」的提示。`dispose()` 必须 `finally` 调，否则临时文件残留 |
| D6 | **六个端点路径 = 查询端点 + `/export`**，返回 `ResponseEntity<byte[]>` | 与查询端点并列，一眼能看出对应关系；`Content-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` |
| D7 | **文件名 `中文名_参数.xlsx`**，用 Spring 的 `ContentDisposition.attachment().filename(name, UTF_8).build()` 生成 header | 它自动同时给 ASCII 兜底与 `filename*=UTF-8''<pct-encoded>`；手拼容易漏掉 `+` → `%20` 的替换（`URLEncoder` 把空格编成 `+`，而 URL 语义里 `+` 是空格，部分客户端会还原错） |
| D8 | **权限码沿用查询端点**，不新增 | 新增权限要改 `sys_permission` + 路由 + 手写侧栏菜单三处（坑 49），而导出本来就是「能看就能导」。测试用反射断言「export 方法与对应查询方法的 `@PreAuthorize` 值一致」防漏注解 |
| D9 | **前端用独立 axios 实例**，不复用 `api/request.ts` | `request.ts` 的响应拦截器无条件读 `body.code`，`responseType:'blob'` 时 `body` 是 Blob → `code` 为 `undefined` → 报「请求失败」并 reject（坑 9 的变体：拦截器假设了 JSON）。独立实例自己按 `content-type` 分辨「xlsx」与「错误 JSON」 |
| D10 | **空数据也出文件**：表头 + 一行「本期无数据」 | 导出失败/空文件会让财务以为系统坏了；提示「无数据」最清楚，也便于留档 |
| D11 | **导出不写审计、不打日志正文** | 只读操作；且项目无审计表。仅在 `INFO` 记一行「导出 X 报表 rows=N 耗时 M ms」（便于排查大报表慢） |
| D12 | **本期只做六张报表**，不做单据列表 / 不做异步导出 / 不做导出模板配置 | 一次一个组件。单据列表导出与报表导出的差别是「列可配置」，等这层稳住再谈 |

## 4. 统一导出内核

包：`com.yichen.finance.export`（`yichen-erp-finance`）

```java
public record ExportColumn(String header, int widthChars, Kind kind) {
    public enum Kind { TEXT, MONEY, INTEGER, DATE }
}

/** 一行数据。groupTitle=true 时只取 cells[0] 作为分组标题、跨全部列合并、整行加粗。 */
public record ExportRow(List<Object> cells, boolean bold, boolean groupTitle) {
    public static ExportRow of(Object... cells);            // bold=false, groupTitle=false
    public static ExportRow bold(Object... cells);          // bold=true
    public static ExportRow group(String title);            // groupTitle=true
}

public final class ExportSheet {
    String name;                 // sheet 名（Excel 限 31 字符、禁 : \ / ? * [ ]）
    String title;                // 第 1 行大标题，跨全部列合并
    List<String> notes;          // 第 2 行起说明：期间、口径、校验结论（balanced / diff）
    List<ExportColumn> columns;
    List<ExportRow> rows;        // groupTitle 行不必等长；其余行长度必须 == columns.size()
    List<ExportRow> footers;     // 合计行，整行加粗 + 上边框
}

public final class ExcelExporter {
    public static byte[] write(ExportSheet... sheets);      // 行数上限在这里统一校验
}
```

**为什么行要包一层 `ExportRow`**：资负表/利润表/现金流的「一、流动资产」「减：营业成本」「其中：」这类分组与小计行必须能加粗、能跨列；把样式塞进 `List<Object>` 会让内核去猜类型，把样式留在调用方又会让每个端点各写一遍 POI。一条 `record` 同时解决这两件事。

**`cells` 必须允许 null**：数据里「该行没有这个值」和「值是 0」是两件事（如 `WO202612240004` 的人工/费用列是 `NULL`，报表按 `NULL` 显示空白而不是 0.00）。所以 `ExportRow.of(...)` 内部要用 `Arrays.asList(...)`，**不能用 `List.of(...)`**——后者遇到 null 直接抛 NPE，且这个异常会以「系统内部错误」冒到用户面前（坑 173 的同类：辅信息缺失不该让主流程崩）。

排版约定（写死，不给调用方自由）：

| 行 | 内容 | 样式 |
|---|---|---|
| 1 | 大标题（跨列合并） | 14pt 粗体，居中 |
| 2…n | 说明行（每条一行，跨列合并） | 9pt 灰字 |
| 表头行 | 列名 | 粗体 + `GREY_25_PERCENT` 底 + 四边框 + 冻结 |
| 数据行 | 按 `Kind` 写类型 | `MONEY` 用 `#,##0.00`；`INTEGER` 用 `#,##0`；`DATE` 用 `yyyy-mm-dd`；`TEXT` 左对齐其余右对齐 |
| 合计行 | footers | 粗体 + 上边框 |
| 末行 | 校验行（`合计借方 = 合计贷方`、`资产 = 负债 + 权益` 等结论） | 9pt，`diff == 0` 时写「校验通过」，否则写「校验不平 diff=X」并红字 |

列宽用 `sheet.setColumnWidth(i, widthChars * 256)`（1 字符 ≈ 256 单位）。

## 5. 六个端点与列定义

通用：参数名与查询端点完全一致；返回 `ResponseEntity<byte[]>`；行数上限 50,000（D5）。

### 5.1 `GET /api/v1/finance/reports/balance-sheet/export?date=`

sheet「资产负债表」。列：`项目 | 期末余额 | 年初余额`（`section` 变化时插一行「一、资产 / 二、负债 / 三、所有者权益」，整行加粗；二级行缩进 4 空格；`total/summary` 行加粗）。表头前说明写 `截止日 {date}，年初 {beginDate}`，`unmapped` 非空时多一行「有 N 个科目未映射…」；末行校验 `资产合计 X = 负债与所有者权益合计 Y（差额 Z）`，不平则整行红字并写「不平衡，请先核对」。

> 实施偏差（M92）：**没有「行次」列**。我们没有准则行次号，硬编 1/2/3 会让财务误以为能对上准则报表；分组标题按 `section` 三段（不是按 `subSection`），因为 `rows` 里已经带了「流动资产合计」这类小计行，再插小节标题会重复。

### 5.2 `GET /api/v1/finance/reports/profit/export?from=&to=`

sheet「利润表」。列：`项目 | 本期金额 | 本年累计`。`subtotal=true` 的行（营业利润/利润总额/净利润）加粗。说明行写 `{from} ~ {to} / 本年累计自 {yearStart}`；末行写 `metrics` 三项（营业收入/营业成本/毛利）。

### 5.3 `GET /api/v1/finance/reports/cash-flow/export?from=&to=`

两个 sheet：

- sheet「现金流量表」：三节（经营/投资/筹资）逐项 + 各节小计 + 净增加额 + 期初/期末现金（`closingCash` 独立一行加粗）；末行校验 `期初 + 净增加 = 期末（diff）`。
- sheet「补充资料」：间接法 8 行 + `OPERATING_NET` 小计；末行校验 `间接法经营净额 = 直接法经营净额（diff）`，并把 `otherDetail` 逐项列在下面。

### 5.4 `GET /api/v1/finance/reports/ledger/export?subjectCode=&from=&to=&includeChildren=`

sheet「明细账」。列：`日期 | 凭证号 | 业务类型 | 业务单号 | 摘要 | 科目 | 借方 | 贷方 | 方向 | 余额`（与 `Ledger.vue` 表头同词同序）。首行数据前插「期初余额」行（日期/凭证号留空，`openingBalance` + `openingDirection`），末尾插「本期合计」「本年累计」「期末余额」三行；`futureCount > 0` 时在说明行提示「截止日之后还有 N 张凭证未计入本表」。

> 实施偏差（M92）：首版把「业务类型 / 业务单号」拼进摘要括号里（省两列），真机导出后对账时没法按单号排序/筛选，改成单列；另加一列「科目」——`includeChildren=true` 时每行科目可能不同，合并单元格反而不好筛选。

### 5.5 `GET /api/v1/finance/reports/general-ledger/export?subjectCode=&from=&to=&includeChildren=`

sheet「总账」。列：`月份 | 月初余额 | 本期借方 | 本期贷方 | 月末余额 | 方向 | 凭证张数`（与 `Ledger.vue` 表头同词）。**区间内每个自然月都出行**（无发生额也出），`partial=true` 的月份写成 `2026-12（未结）`。末行合计借方/贷方 + 期末余额。

> 实施偏差（M92）：首版按设计写成「摘要 | 借方 | 贷方 | 方向 | 余额」，与页面「月初余额 / 月末余额 / 凭证张数」不一致，已按页面改齐（坑 178）。

### 5.6 `GET /api/v1/reports/aging/export?type=&asOf=&basis=&keyword=&minOutstanding=&onlyOverdue=`

sheet「账龄」。列：`往来单位编码 | 往来单位 | 0-30 天 | 31-60 天 | 61-90 天 | 90 天以上 | 未结合计 | 其中逾期 | 最长逾期 | 单据数`（与 `Analysis.vue` 账龄表同词同序）。末行 `total`（**随筛选变化**，坑 64，导出照抄），标签写「合计（N 个往来单位）」。说明行写 `{type} / 截止 {asOf} / 口径 {basis}`，并注明「合计是当前筛选结果的合计，与页面一致」。

> 实施偏差（M92）：设计稿里写的「未结金额 / 未逾期」两列没有——`AgingPartnerRow` 只有四个账龄桶 + `outstanding`（未结合计）+ `overdueAmount`（其中逾期），页面也是这么排的；「未逾期」是算出来的概念，页面没有就不该在导出里凭空多一列。
> 另：导出只覆盖「按往来单位」分组（`agingGroup === 'PARTNER'`），「按业务员」分组时前端按钮置灰——业务员维度另有 `AgingSalesmanSummary`，字段形状不同，不在本批。

## 6. 前端

新增 `src/utils/download.ts`（约 40 行）：

```
downloadFile(url, params) → 独立 axios GET(responseType:'blob')
  ├ 响应 content-type 含 application/json → 读文本、解析 message、ElMessage.error（401 顺手清 token 跳登录）
  └ 否则 → 从 content-disposition 取文件名（优先 filename*，回退 filename）
            → createObjectURL + <a download> + click → revokeObjectURL
```

六个页面各加一个 `导出` 按钮（`ElButton` + `:loading`），点击时把当前查询参数原样传下去，成功后 `ElMessage.success('已导出')`。**参数取法与查询完全一致**（同一个响应式对象），避免「页面看的是 12 月、导出的是全年」。

两个页面形态要特别处理：

- **`Ledger.vue` 是「明细账 / 总账」两个 tab 共用一个页面**：按钮不能只有一个。按当前 tab 调不同端点（`activeTab === 'detail' ? ledger : generalLedger`），文件名随 tab 变（`明细账_1405_….xlsx` / `总账_1405_….xlsx`）。判据：点导出时必须带上 `subjectCode`——没选科目时按钮置灰（与页面查询的可用条件一致），别让后端返 10001 再弹红条。
- **`report/Analysis.vue` 有 5 个 tab（账龄 / 按业务员 / 账龄明细 / 进价趋势 / 周转率）**：首批只给「账龄」这一个 tab 加导出按钮，其余 tab 不加（未做的能力宁可缺席，不要给个点了没反应的按钮）。

## 7. 测试（新建 `ReportExportTest`，15 例）

用 POI 把返回字节读回来断言（真实解析，不做字符串包含）：

| # | 用例 | 断言要点 |
|---|---|---|
| T1 | 资负表导出结构与接口一致 | sheet 名、标题、行数 = `rows.size() + 分组标题行数`、表头四列文本 |
| T2 | 资负表金额是数值 + 格式 | `CellType.NUMERIC`、`DataFormatString == "#,##0.00"`、`totalAssets` 与单元格差 < 0.00005 |
| T3 | 利润表小计行加粗 | 营业利润/利润总额/净利润三行的 `CellStyle.getFont().getBold()` 为真 |
| T4 | 现金流两个 sheet | sheet 数 = 2、名称正确、间接法 `OPERATING_NET` 行存在 |
| T5 | 现金流校验行 | 末行含「期初 + 净增加 = 期末」，`diff == 0` 时写「校验通过」 |
| T6 | 明细账期初/合计/期末行 | 首行数据前有「期初余额」、末尾三行文本齐全，期初值与 `openingBalance` 一致 |
| T7 | 总账每月出行 | 区间跨 3 个月 → 3 行（含无发生额月份，摘要「本月无发生额」） |
| T8 | 账龄合计随筛选 | 加 `minOutstanding` 后导出的合计 < 不加时的合计（坑 64 口径导出照抄） |
| T9 | 空数据 | 只有标题/表头/一行「本期无数据」，不抛异常 |
| T10 | 文件名与编码 | `filename*` 解码后 = `资产负债表_2026-12-26.xlsx`；header 里无裸中文 |
| T11 | content-type | 精确等于 xlsx 的 MIME |
| T12 | 行数上限 | 造 50,001 行（直接调内核）→ `10001` 且消息含「超过上限 50000」 |
| T13 | 权限注解一致 | 反射：六个 `export` 方法的 `@PreAuthorize` 值与对应查询方法**逐字相等** |
| T14 | 只读 | 导出前后 `fin_voucher` / `fin_voucher_line` / `fin_receivable` 行数与 `updated_time` 最大值不变 |
| T15 | 内核边界 | 行长度与列数不等 → `IllegalArgumentException`；sheet 名超 31 字符 → 截断不抛异常；`null` 单元格写空白不 NPE |

反向验证（写完必做两处）：

1. 把 D3 的 `MONEY` 分支改成 `setCellValue(String)` → T2 必须红（`CellType` 变 STRING）。
2. 把 D4 改成写公式 `SUM(...)` → T1/T6 必须红（读回是公式串）。

## 8. 不做

- **科目余额表 / 试算平衡表导出**——它是最该做的第二张（会计每月要交），但要先定「是否含未记账凭证」「是否列到明细级」两个口径，单独一组件做，不塞进首批
- 单据列表导出（采购/销售/库存页）——需先有「列可配置」
- 异步导出（大报表落盘 + 下载中心）——5 万行上限内同步够用
- 导出模板/自定义列/多语言表头
- PDF 导出、打印排版
- 导出审计与下载记录表
- 图表、透视表、条件格式

## 9. 已知局限

1. **金额精度**：POI 只有 `double`，18,4 的 `BigDecimal` 转 `double` 后可能末位有 1e-12 级误差；`#,##0.00` 显示到分不受影响，但若用户在 Excel 里把格式调到 4 位小数可能看到 `xx.xx00000001`。判据：金额绝对值 < 1e14 时 double 的间隔 < 0.0156，问题只出现在「显示 4 位以上小数」。
2. **时区/日期**：凭证日期是 `LocalDate`，写 `DATE` 列用 `LocalDate` + `yyyy-mm-dd` 单元格格式（不写 `java.util.Date`，避免时区偏移把 12-31 变成 12-30）。
3. **并发**：`SXSSFWorkbook` 每次请求独立实例，无共享状态；临时文件用 `setCompressTempFiles(true)` + `finally dispose()`。
4. **代理超时**：5 万行 xlsx 生成约 1~3 秒，nginx 默认 60s 够；前端 axios 超时给 60s（不是默认 15s，那会在大报表上假失败）。
5. **权限**：导出沿用查询权限码，意味着「能看就能导」；如果将来要求「可看不可导」，要新增独立权限码并三处同步（坑 49）。
6. **导出失败返回的是 JSON，不是文件**：`ResponseEntity<byte[]>` 抛异常时由 `GlobalExceptionHandler` 兜成 `Result` 的 JSON。前端按 `content-type` 分辨并弹提示没问题，但**不能支持「把导出链接复制到地址栏」这种用法**——那样用户会下载到一个 `.xlsx` 名字的 JSON 文件，双击打不开。页面必须走按钮（D9）。

## 10. 发布顺序与验收要点

无迁移，纯加功能，可一次发布：

1. 父 POM 加 POI 版本管理 → `finance` 加依赖 → 先 `mvn -o -q -DskipTests install -pl yichen-erp-finance` 确认离线可解析（**这是第一步的硬门槛**，本地缺依赖就得先联网拉）。
2. **Java 25 运行时先跑通一个 10 行的 xlsx**（`ExcelExporter` 的最小用例）：POI 5.4.1 + XMLBeans 5 在 JDK 21+ 上不应报错，但本项目跑 JDK 25，必须在写端点之前用一个测试用例确认「生成 + POI 读回」闭环可行——这是唯一的技术不确定性，早失败早换版本（候选 `5.5.1` / `6.0.1`，本地都有）。
3. 内核 + 六个端点 → `ReportExportTest` 15 例 → 两处反向验证。
4. 前端 `download.ts` + 六个按钮 → 浏览器逐个点导出，确认文件名/内容/金额是数值。
5. e2e `m92-report-export.mjs`：六个页面按钮在位、点资负表导出的文件名含「资产负债表」、点账龄导出的文件名含日期、无 500、无控制台错误。

真机验收判据（与第 1 节的数字对）：

- 导出资负表 → Excel 里 `资产合计 = 91998.42`、末行「校验通过」；
- 导出现金流 → 两个 sheet，「补充资料」末行「间接法经营净额 953.10 = 直接法 953.10」；
- 导出账龄 → 末行合计与接口 `total.outstanding` 相等；再加 `onlyOverdue=true` 再导一次，合计变小；
- 导出明细账选 `1405` → 期初 + 本期借 − 本期贷 = 期末，与页面一致。

## 11. 真机实测（2026-12-26，M92 收口）

**测试**：`ReportExportTest` 15 例全绿（3.1s，纯 POI 读回断言，不起 Spring 上下文）。两处反向验证均按预期变红并已恢复：

| 反向改动 | 变红的用例 |
|---|---|
| `writeValue` 里 `BigDecimal` 改写成 `toPlainString()`（金额变字符串） | T1 / T8 / T9 报 `Cannot get a NUMERIC value from a STRING cell` |
| `writeValue` 里金额改写成 `setCellFormula("SUM(1,1)")`（合计写公式） | T1 / T8 / T9 报 `expected: <1100.0> but was: <0.0>` |

**回归**：`ReportExportTest,ExportKernelTest,BalanceSheetTest,ProfitStatementTest,CashFlowTest,CashFlowIndirectTest,LedgerTest,ArapAgingTest,SalesmanAgingTest` 共 **115 例 0 失败**。

**真机六个端点全部 200**，`Content-Disposition` 两段齐全（ASCII 兜底 + RFC5987），例如 `资产负债表_2026-12-26.xlsx`、`应收账龄_2026-12-26.xlsx`。文件大小：资负表 5,035 / 利润表 4,807 / 现金流 5,925（2 sheet）/ 明细账 25,552（468 笔）/ 总账 4,626 / 账龄 4,608 字节。

**数字与接口逐项核对**（解包 xlsx 读单元格，再与同时刻接口 JSON 比）：

| 报表 | 接口 | xlsx |
|---|---|---|
| 资负表 | `totalAssets = 91998.4157`、`diff 0`、`balanced true` | 「资产合计」= 91998.4157，末行「资产合计 91998.42 = 负债与所有者权益合计 91998.42（差额 0.00）—— 校验通过」 |
| 利润表 | `metrics.netProfit = 2133.4157`、`revenue 4000`、`grossProfit 1079.4583` | 「四、净利润」2133.4157、「营业收入（管理口径）」4000.0、「毛利」1079.4583 |
| 现金流 | `netIncrease -17046.9`、`opening 20000`、`closing 2953.1`、`balanced true`、`indirect.reconciled true` | 净增加额 -17046.9、期末 2953.1；「补充资料」末行「间接法经营净额 953.10 = 直接法 953.10 —— 校验通过」 |
| 账龄 | `total.outstanding 2450`、`overdue 682`、`partnerCount 4` | 末行「合计（4 个往来单位）」：未结合计 2450、其中逾期 682；四档 2318 + 132 = 2450 自洽 |
| 明细账 1405 | `closingBalance 73948.2841 借`、`totalRows 468`、`periodDebit 81260.3777` | 数据行 468（总行 476 = 标题 + 2 说明 + 表头 + 期初 + 468 + 3 合计），末行「期末余额 73948.2841 借」 |
| 总账 1405 | `totalDebit 81260.3777`、`totalCredit 7312.0936`、`closing 73948.2841`、12 个月 | 「合计」行 81260.3777 / 7312.0936 / 73948.2841 借，月末余额与明细账期末一致 |

**浏览器回归** `e2e/m92-report-export.mjs`：**43 OK / 0 FAIL / 0 页面错误**。逐页点到「导出 Excel」并真的收下下载事件，断言文件名前缀（资产负债表 / 利润表 / 现金流量表 / 明细账 / 总账 / 应收账龄）、文件大小 > 1500 字节、无 `el-message--error`；两个负向：数量上「按业务员」分组时导出按钮置灰、明细账默认自动选首个科目即可导出。5 张截图 `e2e/m92-0{1..5}-*.png`。
