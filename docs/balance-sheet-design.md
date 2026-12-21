# M35-A 资产负债表设计

> 目标：补上三大报表里最后缺的一张——**资产负债表**（期末 / 年初两列，资产 = 负债 + 所有者权益）。
> 对标：SAP `F.01`（Financial Statements）、Odoo `account.report`（Balance Sheet）、用友/金蝶标准资产负债表。
> 只对齐中小离散制造的核心口径，不做「财务报表版本（FSV）」配置化。

## 1. 现状与缺口

M33 结转损益、M34 期初余额之后，账上第一次同时具备「期初 + 本期发生 + 期末余额」三段数据，但**没有一张报表能验证「资产 = 负债 + 所有者权益」**：

| 已有 | 日期 | 说明 |
|---|---|---|
| 科目余额表 `/finance/balance` | M34 | 三段式，按科目列出期初/借发/贷发/期末 |
| 经营利润表 `/finance/profit` | M12/M33 | 收入 / 成本 / 毛利 / 本年利润 |
| **资产负债表** | — | **缺** |

科目侧缺口：`fin_account` 只有 9 个科目，权益类只有 `4103 本年利润`，**没有实收资本、没有未分配利润**。资产负债表要出得像一张真报表，至少要有这两行。

真机当前数据（2026-12，已结转、已录期初）正好是最理想的验收场景：

```
资产：1002 借 20000 + 1122 借 9560 + 1405 借 60760.53 = 90320.53
负债：2202 贷 89505.30
权益：4103 贷 815.23
校验：90320.53 = 89505.30 + 815.23  ✓
```

## 2. 方案取舍

### 2.1 数据来源：复用 `subjectBalance`，不新建取数 SQL

`FinanceService.subjectBalance(null, date)` 的语义已经就是「截至 date 各科目余额」：`from = null` → 期初一律 0，`balance = 0 ± 本期净额`，方向按 `debitSide = ASSET || EXPENSE` 处理。**资产负债表只需要这一份数据**，不需要新的凭证/分录查询。

两条注意：
- `IN` 分片、租户拦截、不做 join 这些坑在 `subjectBalance` 里已经处理过，直接复用等于继承全部修复；
- **年初列 = 再调一次 `subjectBalance(null, 年度首日 − 1 天)`**，不缓存、不落快照。

### 2.2 行结构：后端返回扁平 `rows`，带 `section / level / summary / total`

模板替代方案对比：

| 方案 | 结论 |
|---|---|
| A. 建 `fin_report_template` 表（FSV 配置化，SAP 做法） | ❌ 中小企业不需要，配置一张表要多一套 CRUD + 校验 + 权限，收益极低 |
| B. 后端返回三段嵌套对象（assets{lines[], total} 等） | ❌ 前端要拼三块、层深、类型多 |
| **C. 扁平 `rows[]` + `section` / `level` / 标记位** | ✅ 前端一次循环渲染两栏，左右分栏只按 `section` 过滤 |

选 C。`section` 取值 `ASSET` / `LIABILITY` / `EQUITY`；`level = 1` 是大类与小计，`2` 是明细行；`total = true` 标「资产合计 / 负债合计 / 所有者权益合计」；`summary = true` 标「流动资产」这类小计。

### 2.3 合计行按「整类科目求和」，不按「明细行相加」

**这是本设计最重要的一条。** 如果合计 = 明细行之和，那么将来新增一个资产科目（比如再加 `1123 预付账款`）而忘了改行定义，报表会**静默少算且立刻不平**，而且没有人知道为什么。

所以：
- 明细行 = 行定义里列出的科目（显式映射，可读）；
- **合计行 = 该类（category）所有科目的余额之和**（保证与会计恒等式一致）；
- 返回里额外给 `unmapped[]`：有余额但没被任何行定义覆盖的科目（码 + 名称 + 金额），页面上有则提示「有 N 个科目未归集到报表行」。

这样「不平」只剩一种可能：**科目 category 缺失或非法**（不在四类里）。这种情况也照实返回 `diff`，不掩盖。

### 2.4 未结转的损益必须并入「本年利润」行

会计恒等式的原始形式是：

```
Σ(资产借方净额) = Σ(负债贷方净额) + Σ(权益贷方净额) + Σ(损益贷方净额)
```

若当月还没做期末结转（M33 的结转是可选动作），`6001/6401` 还挂着余额；此时把损益类排除掉，负债+权益就会少一块，报表直接不平。所以：

**`本年利润` 行 = `4103` 余额 + Σ(所有 `INCOME` / `EXPENSE` 科目余额，折成贷方净额)**

已结转时损益科目余额为 0，并入 0，不重复计算；反结转后 `4103` 归 0、损益有余额，并入损益净额，仍然正确。**部分结转（只结了 6001 没结 6401）也正确**——这是选择「并入」而不是「按 4103 取值」的唯一理由。

## 3. 口径决策

**C1 报表日 `date` 是唯一入参，默认今天。** 期末列 = 截至 `date`；年初列 = 截至 `date` 所在年度 1 月 1 日的**前一天**（即上年 12-31）。不做「任意两期对比」，那是管理报表不是资产负债表。

**C2 只算 `POSTED` 凭证。** 与 `subjectBalance` 同源，`VOID` 与未记账凭证不计入。已冲销（`VOID`）的凭证不参与，冲销生成的**红字凭证**是 `POSTED` 的、正常参与——这是「冲销」与「作废」两种做法的差别，沿用既有口径。

**C3 余额方向：资产取借方净额，其余三类取贷方净额。** `debitSide = ASSET || EXPENSE`（M34 已定）。资产类出现负数（如 `1122` 贷方余额）**照原样负数列示，不做重分类**——「应收账款贷方余额要不要重分类到预收账款」是配置化问题，本项目不做，文档写清。

**C4 0 余额的行照常返回。** 报表结构要完整（用户看的是模板，不是余额清单）；前端用 `¥ 0.00` 而不是空白，合计行永远在最后。

**C5 平衡校验回给前端，不在后端抛异常。** 返回 `diff = 资产合计 − 负债和权益合计` 与 `balanced = (diff == 0)`。**不平是数据问题不是接口错误**：抛 500 会让用户看不到哪里不平，返回 `diff` 让用户能自己判断（最可能是某个科目 category 配错）。

**C6 明细行定义写死在 `BalanceSheetService` 的静态列表里。** 与 `ApprovalSupport` 的 `biz_type → 权限码` 映射同一性质：**新增科目要同步改一处**，写进注释与设计文档。当前 6+3 行：

| section | 行 | 科目 |
|---|---|---|
| ASSET | 货币资金 | 1001 库存现金、1002 银行存款 |
| ASSET | 应收账款 | 1122 |
| ASSET | 存货 | 1405 |
| LIABILITY | 应付账款 | 2202 |
| EQUITY | 实收资本 | 4001 |
| EQUITY | 本年利润 | 4103 + 全部损益类 |
| EQUITY | 未分配利润 | 4104 |

**C7 权限复用 `fin:report`，V45 只补两个科目。** `fin:report` 已经同时管着科目余额表与利润表两个页面（名字还叫「科目余额表」，是历史包袱），再挂资产负债表不增加风险；资产负债表没有写操作，不需要 BUTTON 权限。V45 只插 `4001 实收资本`、`4104 未分配利润`（`EQUITY`、`ENABLED`、id 10/11），**不加表、不加权限、不加角色绑定**。

**C8 接口 `GET /api/v1/finance/reports/balance-sheet?date=`，返回 `BalanceSheetView`。**

```json
{
  "date": "2026-12-31",
  "beginDate": "2025-12-31",
  "rows": [
    { "section": "ASSET", "level": 2, "name": "货币资金", "codes": "1001,1002", "endAmount": 20000.00, "beginAmount": 0, "summary": false, "total": false },
    { "section": "ASSET", "level": 1, "name": "资产合计", "codes": "", "endAmount": 90320.5287, "beginAmount": 0, "summary": false, "total": true }
  ],
  "unmapped": [],
  "totalAssets": 90320.5287,
  "totalLiabilities": 89505.3000,
  "totalEquity": 815.2287,
  "totalLiabEquity": 90320.5287,
  "diff": 0.0000,
  "balanced": true
}
```

`codes` 回给前端不是必需的，但**调试时能一眼看出这一行由哪些科目组成**，比翻代码强，成本只是拼接一个字符串。

**C9 `date` 传未来日期不拦。** 资产负债表看的是「截至某日」，未来日期等于当前全量（自动含未发生的 0），拦它没有意义；与 M34 期初「拒未来月份」不同——那是往未来记账，这是读。

**C10 科目停用（`status != ENABLED`）照常参与报表。** 停用只挡「新凭证记账」（`FinanceService.post` 校验），历史余额还在账上，报表必须体现——漏掉一个停用科目就是平不了。

## 4. 改动清单

### 4.1 迁移 V45

`V45__balance_sheet_accounts.sql`：
- `fin_account` 插 `id=10 / 4001 / 实收资本 / EQUITY / ENABLED`、`id=11 / 4104 / 未分配利润 / EQUITY / ENABLED`
- `INSERT ... WHERE NOT EXISTS (code)` 兜重复执行
- **不加表、不加权限、不改表结构**

### 4.2 后端（yichen-erp-finance）

| 文件 | 改动 |
|---|---|
| `dto/BalanceSheetRow.java` | 新增：`section` / `level` / `name` / `codes` / `endAmount` / `beginAmount` / `summary` / `total` |
| `dto/BalanceSheetView.java` | 新增：`date` / `beginDate` / `rows` / `unmapped`（`List<UnmappedRow>`：code/name/amount）/ 五个合计与 `diff` / `balanced` |
| `service/BalanceSheetService.java` | 新增：`build(LocalDate date)`，内部 `balanceMap(LocalDate asOf)` 调 `financeService.subjectBalance(null, asOf)` 转 `Map<String, BigDecimal>` |
| `controller/FinanceController.java` | 新增 `GET /finance/reports/balance-sheet`（`hasAuthority('fin:report')`） |

`BalanceSheetService.build` 顺序：
1. `date == null` → 今天；`beginDate = date.withDayOfYear(1).minusDays(1)`
2. `end = balanceMap(date)`、`begin = balanceMap(beginDate)`
3. 按行定义生成明细行（值 = `codes` 里各科目余额求和）
4. 生成合计行：`ASSET` 合计 = `end` 里所有 category=ASSET 的科目相加；`LIABILITY` / `EQUITY` 同理；`EQUITY` 合计再单独加损益
5. 算 `unmapped`：遍历 `end`/`begin` 出现的科目码，不在任何行定义里 → 收进来
6. 算 `diff` 与 `balanced`（保留 4 位小数，`compareTo(ZERO) == 0`）

**`Σ` 必须用 `BigDecimal.add` 且全程不 `double`**（AGENTS.md 核心原则 3）。

### 4.3 前端（yichen-erp-ui）

| 文件 | 改动 |
|---|---|
| `api/finance.ts` | 新增 `BalanceSheetRow` / `BalanceSheetView` 类型 + `balanceSheet(date?)` |
| `views/finance/BalanceSheet.vue` | 新增页面：工具栏（日期 + 查询 + 平衡标签）+ 左右两栏（左资产、右负债和权益）+ 每栏三列表格（项目 / 期末余额 / 年初余额）+ 合计行加粗 + 未归集提示 |
| `router/index.ts` | 新增 `finance/balance-sheet`（`meta.permission='fin:report'`，title「资产负债表」） |
| `views/layout/Index.vue` | 财务分组菜单补「资产负债表」（放在「科目余额表」之后） |

两栏用 CSS `grid-template-columns: 1fr 1fr` + `gap`，窄屏（<1200px）降成单列（与既有响应式三档一致）。

### 4.4 测试（yichen-erp-admin/src/test/java/com/yichen/BalanceSheetTest.java）

8 例，见 §6。

## 5. 自审

**Q1 为什么不直接用 `profitReport` 的写法各查一次凭证？**
因为资产负债表要的是「每个科目的截至日余额」，`subjectBalance` 已经把这件事做完且做得更稳（分片、不做 join、方向统一）。再写一套凭证遍历，等于复制三处坑。

**Q2 相邻两个月做资产负债表，会不会出现「上月期末 ≠ 本月年初」？**
不会。两者的 `beginDate` 都是同一个「当年 1 月 1 日前一天」，与报表月无关；而「上月期末」是 `asOf = 上月末`，本来就不该等于「年初」。跨年后新一年的年初 = 上一年 12-31，此时 `asOf = 12-31` 与 `beginDate = 12-31` 相等，两张报表自然衔接。

**Q3 期间关账了还能出报表吗？**
能。关账只拦写（`FinanceService.post` / `voidVoucher`），不拦读。这也是审计看历史报表的前提。

**Q4 年初列永远是 0 会不会被当成 bug？**
真机 2026 年启用、期初落在 2026-11-30，所以 2025-12-31 的余额就是 0——**这是事实**。页面要加一句提示：「年初余额 = 上一年 12 月 31 日的余额；账套在本年度启用的，年初为 0」。

**Q5 如果把某个科目 category 改成 LIABILITY，报表会怎样？**
合计行会跟着变（按 category 求和），但明细行定义里它还在「资产」那一段 → 明细与合计对不上。这是**故意留给人工判断**的：改 category 属于账套重构，报表工具不应该替用户猜。`unmapped` 不会报它（它仍被某行覆盖），所以文档要写清「改 category 必须同步改行定义」。

**Q6 `5001 生产成本差异` 是 EXPENSE，但它其实是存货的价差，放进「本年利润」合理吗？**
在当前账套里 `5001` 被 M33 当作损益结转到 `4103`，所以并入本年利润与结转口径一致。**真正的存货成本差异应该在存货科目里**（`1405` 已经承担了实际成本），`5001` 只是差异归集科目——这一点 M21-C-1 已经定过，不在本设计里改。

**Q7 需要给 MES 提供开放接口吗？**
不需要。资产负债表是财务期末报表，MES 不消费。**MES 侧零改动。**

## 6. 测试计划（8 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 空账套（无任何凭证） | `rows` 非空（结构完整）、所有金额 0、`balanced=true` |
| 2 | 期初 + 业务凭证 | 资产合计 = 负债 + 权益，`diff=0` |
| 3 | **未结转损益时并入本年利润** | 记 6001 贷 1000（借 1122）→ 资产 1000、本年利润行 1000、`balanced=true` |
| 4 | **已结转后不重复计算** | 再记结转凭证（借 6001 1000 / 贷 4103 1000）→ 本年利润仍 1000（不是 2000） |
| 5 | 年初列只含上年度凭证 | 造 2025-12-31 与 2026-01-02 各一笔 → 年初列只有前者 |
| 6 | 余额方向 | 负债取贷方净额（贷 500 显示 500 不是 −500）；资产的贷方余额显示负数 |
| 7 | 0 余额行仍返回 | 未发生的「实收资本」行存在且 `endAmount=0` |
| 8 | `VOID` 凭证不计入 | 记账后作废 → 报表回到未记账状态 |

## 7. 不做

- 财务报表版本（FSV）配置化、多套报表模板
- 现金流量表、所有者权益变动表
- 任意两期对比、多期趋势
- 应收账款/应付账款的账龄重分类（贷方余额重分类到预收/预付）
- 外币折算、合并报表
- 报表导出 Excel / CSV（科目余额表已有 CSV，资产负债表等用户提出再加）
- 报表快照落库（每次实时算，量级足够）

## 8. 交付记录

**交付日期**：2026-12-21 ｜ **范围**：ERP 单侧（MES 零改动）｜ **迁移**：V45

### 8.1 实际改动文件（13 个）

| # | 文件 | 类型 | 内容 |
|---|------|------|------|
| 1 | `yichen-erp-admin/src/main/resources/db/migration/V45__balance_sheet_accounts.sql` | 新增 | 补 `4001 实收资本`(id 10)、`4104 未分配利润`(id 11)，`WHERE NOT EXISTS (id / code)` 兜重复 |
| 2 | `yichen-erp-finance/.../dto/BalanceSheetRow.java` | 新增 | `section/level/name/codes/endAmount/beginAmount/summary/total` |
| 3 | `yichen-erp-finance/.../dto/BalanceSheetView.java` | 新增 | `date/beginDate/rows/unmapped/totalAssets/totalLiabilities/totalEquity/totalLiabEquity/diff/balanced` |
| 4 | `yichen-erp-finance/.../service/BalanceSheetService.java` | 新增 | `ROWS` 七条行定义 + `balanceMap` / `lineAmount` / `sumByCategory` / `signed` / `unmapped` |
| 5 | `yichen-erp-finance/.../controller/FinanceController.java` | 改（+11 行） | 注入 `BalanceSheetService`，加 `GET /finance/reports/balance-sheet` |
| 6 | `yichen-erp-admin/src/test/java/com/yichen/BalanceSheetTest.java` | 新增 | 8 例 |
| 7 | `yichen-erp-ui/src/api/finance.ts` | 改（+39 行） | `BalanceSheetRow` / `BalanceUnmappedRow` / `BalanceSheetView` + `balanceSheet()` |
| 8 | `yichen-erp-ui/src/views/finance/BalanceSheet.vue` | 新增 | 两栏报表页 |
| 9 | `yichen-erp-ui/src/router/index.ts` | 改（+1 行） | `finance/balance-sheet` → `meta.permission='fin:report'` |
| 10 | `yichen-erp-ui/src/views/layout/Index.vue` | 改（+1 行） | 侧边菜单「资产负债表」（紧跟科目余额表） |
| 11 | `docs/balance-sheet-design.md` | 新增 | 本文件 |
| 12-13 | `docs/images/m35-balance-sheet.png`、`m35-balance-sheet-asof.png` | 新增 | 浏览器回归截图 |

### 8.2 与计划的偏差（3 处）

1. **报表日参数名落地为 `date`**（计划写 `asOf`）：与既有 `/finance/reports/profit` 的 `from/to` 风格统一都走「报表口径」，且 `date` 更贴合「报表日」这个会计术语。
2. **`unmapped` 行的字段从简**：只回 `code/name/category/endAmount/beginAmount`，不带 `section`——未归集科目本身就没有归属栏，带上只会诱导前端把它塞进某栏。
3. **前端日期选择器用 `el-date-picker type=date` 而非文案手输**：设计稿写「输入报表日」，实际用日期控件（与原 `Opening.vue` 选择月份的做法一致），placeholder 保留「报表日（默认今天）」。

### 8.3 测试结果：`BalanceSheetTest` 8 例一次全绿（24.19s）

| # | 用例 | 断言要点 |
|---|------|----------|
| 1 | `emptyBooksStructureComplete` | 空账套返 11 行、结构完整、全部 0、`balanced=true`、`diff=0` |
| 2 | `identityHoldsWithOpeningAndBusiness` | 期初 + 业务凭证后 资产 = 负债 + 权益 |
| 3 | `unclosedProfitMergedIntoCurrentYear` | 未结转时损益净额并入「本年利润」行 |
| 4 | `closedProfitNotDoubleCounted` | 结转后本年利润仍是 1000 不是 2000（4103 + 损益=0） |
| 5 | `beginColumnOnlyLastYear` | 年初列只含上年度凭证，本年度凭证不进 |
| 6 | `assetCreditBalanceShowsNegative` | 资产类贷方余额显示负数（不做重分类） |
| 7 | `zeroRowsStillReturned` | 0 余额行照常返回（行定义是配置，不是结果） |
| 8 | `voidVoucherExcluded` | VOID 凭证不计入 |

> 全量口径：39 个测试类 257 例 + 本类 8 例 = **40 个测试类 265 例**。

### 8.4 真机验收（2026-12-21，报表日 2026-12-31）

| 项 | 期望 | 实际 | 结论 |
|----|------|------|------|
| V45 迁移 | 应用到 v45 | `now at version v45`，34ms | ✅ |
| 货币资金（1001,1002） | 20000 | 20,000.0000 | ✅ |
| 应收账款（1122） | 9560 | 9,560.0000 | ✅ |
| 存货（1405） | 60760.5287 | 60,760.5287 | ✅ |
| 资产合计 | 90320.5287 | 90,320.5287 | ✅ |
| 应付账款（2202） | 89505.3 | 89,505.3000 | ✅ |
| 本年利润（4103 + 损益） | 815.2287（已结转，损益=0） | 815.2287 | ✅ |
| 所有者权益合计 | 815.2287 | 815.2287 | ✅ |
| 负债和所有者权益合计 | 90320.5287 | 90,320.5287 | ✅ |
| `diff` / `balanced` | 0 / true | 0.0 / true | ✅ |
| `unmapped` | 空（11 个科目全部归集） | `[]` | ✅ |
| 年初列 | 全 0（账套 2026 启用） | 全 0.0000 | ✅ |
| 报表日 2026-11-30（期初日） | 资产 28000 = 负债 28000、权益 0 | 28000 / 28000 / 0，`diff=0` | ✅ |
| 报表日省略 | 默认今天 2026-12-21 | `asOf=2026-12-21`，与 12-31 同值 | ✅ |

### 8.5 浏览器回归（Playwright + Edge headless）

脚本 `/Users/rock/IdeaProjects/yichen-drama/e2e/m35-check.mjs`，9 项断言全过：

- 两栏标题 = `资产` / `负债和所有者权益`；平衡标签 = `借贷平衡`
- 期间提示 = `期末 = 截至 2026-12-21；年初 = 截至 2025-12-31`
- 左栏 4 行（3 明细 + 资产合计）、右栏 7 行（3 明细 + 3 合计 + 应付），数字与接口逐项一致
- 未归集提示块不渲染（`unmapped` 为空）
- 报表日切 2026-11-30 → 资产合计 `¥ 28,000.00`，提示同步刷新
- `.el-message--error` = 0，`pageerror` / `console.error` = 0

![资产负债表](images/m35-balance-sheet.png)

![切换报表日](images/m35-balance-sheet-asof.png)
