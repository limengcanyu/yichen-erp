# M147 增值税申报底稿：按月汇总销项 / 进项 / 应纳（含分税率附表）

> **已交付**（2027-01-02）。真机数字取 `yichen_erp`、`2027-01-02`、Flyway **v110**；实测见 §9。
> 目标：M144（进项）/ M145（销项）/ M146（录入口径）把「税额怎么算、记到哪」全部打通，但**到现在为止没有任何一张报表回答「这个月该交多少税」**——只能自己去科目余额表里翻 2221-01 / 2221-02 两个子科目再心算。M147 补这张底稿：按期间给出销项、进项、上期留抵、本期应纳、期末留抵，并给出**分税率明细**（申报表附表口径）。

## 1 现状（真机证据）

**税额已经记进账了，但没有任何汇总出口**：

| 事实 | 真机值 |
|------|--------|
| `fin_account` 的增值税子科目 | `2221 应交税费`（父级，不记账）、`2221-01 应交增值税-进项税额`、`2221-02 应交增值税-销项税额`，三个都是 `LIABILITY` |
| `fin_voucher_line` 中 `2221-01/02` 的发生额 | 只有 **2027-01** 一个期间：2221-01 借 **325.0000** / 贷 **78.0000**；2221-02 借 **39.0000** / 贷 **260.0000** |
| 业务单据侧（已审核） | 采购入库 13% 3 行 税 **325**、采购退货 13% 2 行 税 **78**、销售出库 13% 2 行 税 **260**、销售退货 13% 1 行 税 **39** → **账载与单据逐分对齐** |
| 未拆税历史行 | `purchase_receive_item` 31 行 / 金额 63,344.80、`purchase_return_item` 1 行 / 100.00、`sales_delivery_item` 33 行 / 5,060.00、`sales_return_item` 3 行 / 400.00，`tax_amount` 全为 NULL（M144/M145 之前的含税数据） |
| `fin_period` 现有期间 | 只有 `2026-11`、`2026-12` 两行且都是 `OPEN`；**2027-01 没有期间记录**，但凭证已记在 2027-01 |
| 前端增值税相关页面 | `grep -rl "增值税" yichen-erp-ui/src` **零命中**；`/finance/*` 15 个页面里没有申报类 |
| 后端 vat 端点 | `yichen-erp-finance` 里 `vat / Vat` 只命中 `BalanceSheetView` 之类无关字段，**没有任何申报接口** |

**结论**：数据是全的（账载与单据两套都能对上），缺的是「把 2221-01/02 按月翻出来、把留抵接上、把税率分档摊开」这一层。这一层不需新表、不需迁移，是纯查询报表。

## 2 对标

| 系统 | 对应能力 | 本设计取舍 |
|------|---------|-----------|
| 中国增值税申报（一般纳税人） | 主表「销项税额 / 进项税额 / 上期留抵 / 应纳税额 / 期末留抵」+ 附表一（销项分明细，按税率与发票种类）+ 附表二（进项分明细） | **主要对标对象**：主表口径完全照搬；附表只做「按税率分档」，不做发票种类（专票/普票/农产品收购等）——中小企业核心流程用不到 |
| SAP | 税码 `MWSKZ` + 税报表（`S_ALR_*` 税务报表 / 高级税务 `TAXREP`） | 取「按税码/税率分档」的思路，不引入税码主数据（M146 D12 已定不做税码体系） |
| Oracle EBS | `ZX` 税 regime + `eBtax` 报表 | 取「主表 + 明细两层」结构 |
| 用友 / 金蝶 | 「增值税申报表」按期间取数，销项/进项直接读应交税费子科目，附表按税率分行 | 与小企业习惯最贴：**账载为准**，单据只做勾稽 |
| Odoo | `account.tax.report` 行 + `tax.report.line` 标签聚合 | 取「报表行可解释」的形态；不做自定义报表设计器 |

## 3 决策（D1~D10）

| # | 决策 | 理由 |
|---|------|------|
| D1 | **主表账载为准**：销项、进项、应纳全部取 `fin_voucher_line` 中 `2221-01` / `2221-02` 的发生额；**附表（分税率）取业务单据行快照**，两者算差额 `docDiff` **并列展示、不抹平** | 申报数与账面数必须能自证一致（税务稽查先看账），所以主表只能读凭证；分税率只有单据行有 `tax_rate`，所以附表只能读单据。差额本身是有用信息（手工调账、未走单据的凭证），抹平了就失去诊断价值（坑 73 同源） |
| D2 | 按 `voucher_date` 的年月分期间，**不依赖 `fin_period` 是否已建**；期间状态只做提示（无记录 = 「无期间记录」，OPEN = 「未关账」，CLOSED = 「已关账」） | 真机 2027-01 有凭证却没有 `fin_period` 行。若报表要求「期间必须存在」，一开年就取不到数（坑 76 的「全局守卫在小数据量库里恒为 0」反向版本） |
| D3 | 销项净额 = `2221-02` 贷 − 借；进项净额 = `2221-01` 借 − 贷；**允许负数**（红冲期、退货多于销售时） | 退货走反向分录（M145 借 2221-02 39），只看贷方会把退货后的销项算高 39 |
| D4 | 上期留抵 = `2221` 科目树在**期初凭证 + 本期之前的全部发生额**上的借方余额（借 − 贷，负数即应交未交）；本期应纳 = 销项净 − 进项净 − 上期留抵；应纳 < 0 时「期末留抵 = −应纳」 | 增值税申报的标准勾稽：应纳 = 销项 − 进项 − 留抵。期初是**借方**余额（可抵扣），写成「负债」方向会把应纳算反 |
| D5 | **排除 `biz_type = 'PERIOD_CLOSING'`**（结转损益），并为「将来做月末转出未交增值税」留明确注释：一旦出现借 `2221-02` 贷 `2221-03` 这类凭证，必须同步加排除，否则销项会被自己冲掉 | 与坑 67 同一原则（期间发生额报表必须排除结转）；现在结转只走 4103，不涉 2221，但这是**一年后一定会踩的坑**，写在代码注释里比事后查账便宜 |
| D6 | 附表按行快照 `tax_rate` 分档：0 / 6% / 9% / 13% / 其他；销项档内 `net`、`tax` 累加且**退货取负**；`tax_rate IS NULL` 的历史行单列「未拆税」一档，`tax` 恒 0、只报金额与行数 | 税率必须认行快照（M144 D3 已定「不重取物料当前值」），否则改物料税率会改历史申报数；历史含税行没有税额可言，必须显式列出来让用户知道「这部分没进申报」 |
| D7 | 返回结构：`period / periodStatus / outputTax / outputReverse / outputNet / inputTax / inputReverse / inputNet / openingCredit / payable / closingCredit / docDiffOutput / docDiffInput / rows[] / historyRows` | 主表六个数 + 两张附表 + 两个差额，正好覆盖申报表主表与附表一/二的核心行 |
| D8 | 页面 `/finance/vat-filing`，**复用权限码 `fin:report`**；不新增权限种子、不改侧栏手工菜单以外的结构（侧栏仍要加一项，坑 49 三处同步） | 坑 62：口径类报表复用既有端点/权限能省掉「迁移 + 角色授权 + 路由」三处改动；但侧栏菜单是手写数组，必须加（坑 49） |
| D9 | **不新增表、不落库、无迁移**（纯查询）；申报底稿随时可按任意期间重算 | 底稿是对账产物不是业务单据；落库会引出「重算后与旧稿不一致」的新问题 |
| D10 | MES 侧不动；不接金税/发票平台 | 申报底稿是内部对账工具，与开票系统对接属集成范畴 |

## 4 影响面

| 层 | 改动 |
|----|------|
| 迁移 | 无 |
| 后端 | 新增 `finance/service/VatFilingService.java`、`finance/dto/VatFilingView.java`（含 `VatRateRow`、`VatHistoryRow`）、`finance/controller/VatFilingController.java`（`GET /api/v1/finance/vat-filing?period=YYYY-MM`）；复用 `FinanceService` 的凭证行查询 |
| 测试 | `VatFilingTest`（约 9 例） |
| 前端 | `views/finance/VatFiling.vue`、`api/finance.ts` 加类型与方法、`router/index.ts` 加路由、`views/layout/Index.vue` 侧栏加「增值税申报底稿」 |
| e2e | `e2e/m147-vat-filing.mjs` |

## 5 判据（验收时要能逐条指出来）

1. **真机 2027-01 三个数必须对上**：销项净 **221.0000**（260 − 39）、进项净 **247.0000**（325 − 78）、本期应纳 **−26.0000**（221 − 247，负数即期末留抵 26）。
2. 上期留抵方向正确：期初无留抵时 `openingCredit = 0`；人为造一期「进项 100 未抵完」后，下一期 `openingCredit = 100`，应纳从 0 变 −100。
3. 账载与单据一致时 `docDiffOutput = 0`、`docDiffInput = 0`；插一张手工凭证（借 2221-02 → 贷 1122）后 `docDiffOutput ≠ 0`，页面给出三种可能原因而不是红条报警。
4. 未拆税历史行**不计入税额**：`historyRows` 里 4 类单据各有行数与金额（真机 31/1/33/3 行），`tax` 恒 0，且这些行不出现在任何税率档里。
5. `2027-01` 这种**没有 `fin_period` 记录**的期间能正常出数，状态显示「无期间记录」；`2026-12`（OPEN）显示「未关账」。
6. 结转损益凭证（`biz_type = 'PERIOD_CLOSING'`）不影响销项/进项：造一张引用 `2221-02` 的结转凭证后数字不变。
7. 应纳为负时页面显示「期末留抵」，不显示「应纳 −26」（用户看的是申报表，负数应解释为留抵）。
8. 附表税率档合计 = 主表：`Σ rows[OUTPUT].tax = outputNet`、`Σ rows[INPUT].tax = inputNet`（同一份数据两种切法，必须自证）。

## 6 反向验证计划（R1~R5，每条改一处 → install 模块 → 跑单方法 → 记录红 → 恢复 → 重装，坑 263/268）

| # | 改坏点 | 预期变红的用例 |
|---|--------|--------------|
| R1 | 销项取 `2221-02` 借方而非贷方 | `realMachineJanuaryFigures`（销项变 39） |
| R2 | 退货不冲减（只累加贷方 / 附表退货取正） | `salesReturnReducesOutputTax`、`realMachineJanuaryFigures` |
| R3 | 上期留抵方向写反（期初借方余额当负债加） | `openingCreditCarriesForward`（应纳变 +200 之类） |
| R4 | 附表税率取物料当前 `tax_rate` 而非行快照 | `rateRowsUseLineSnapshot`（改物料税率后档位错） |
| R5 | 不排除 `PERIOD_CLOSING` | `closingVoucherExcluded`（销项被结转凭证冲掉） |

## 7 与 M144 / M145 / M146 的关系

```
M144 采购进项（税率 → 入库行 → 2221-01）
M145 销售销项（税率 → 出库行 → 2221-02）        →  M147 申报底稿（按月汇总 + 分税率附表 + 留抵勾稽）
M146 录入口径（价内/价外，决定 net/tax 怎么拆）
```

M147 是增值税主线的**出口**：前三期解决「税算得对不对、记到哪」，这一期解决「怎么报出去、报的数跟账对不对得上」。做完之后这条线只剩「税收优惠类扩展」（免税、简易计税、差额征税）未做，属于非中小企业核心流程，不排期。

## 8 已采纳的口径（2027-01-02 按推荐项全部采纳）

1. **主表账载为准、附表单据为准、中间差额并列展示（D1）**——是否接受？备选是「全读单据」（与总账可能不一致，申报数与账面数打架）或「全读账」（没有分税率，报不了附表）。
2. **不依赖 `fin_period` 存在（D2）+ 复用 `fin:report` 权限（D8）**——是否接受？备选是「没建期间就不给报」（一开年取不到数）和「新增 `fin:vat` 权限码」（多改迁移 + 角色授权两处，坑 48/49）。
3. **留抵按期初 + 历史累计重算、不单独建表存「上期留抵」（D4/D9）**——是否接受？备选是落一张 `fin_vat_carry` 表记每期留抵（多一套要维护的冗余数据，且真机只有一个月的数据，重算成本为零）。

推荐全部采纳推荐项。若第 3 项你希望「留抵落库以便与税局申报数人工对齐」，本期会拆成 M147（底稿）+ M148（留抵台账）两轮，不要混在一轮里。

> **结论（2027-01-02）**：三项全部按推荐项采纳——主表账载 / 附表单据 / 差额并列、不依赖 `fin_period` 且复用 `fin:report` 权限、留抵按期初 + 历史累计重算不建表。本期不动 `fin_period`、不新增权限码、不新增表。

## 9 实测（2027-01-02）

### 9.1 单测 `VatFilingTest`（10 例全绿，`-Dtest=VatFilingTest`）

| 用例 | 锁住的口径 |
|------|-----------|
| `realMachineJanuaryFigures` | 真机 2027-01 复刻：销项 260 / 退货 39 → 净 221；进项 325 / 退货 78 → 净 247；应纳 −26、期末留抵 26 |
| `fullReturnMakesZero` | 全额退货后销项净额为 0，不出现负零、不抛异常（D3） |
| `openingCreditCarriesForward` | 上月手记「借 2221-01 100 / 贷 2202 100」→ 本期 `openingCredit = 100`、应纳 −100（D4 方向） |
| `periodStatusDoesNotBlock` | `fin_period` 无行 → `NONE`；插 OPEN → `OPEN`；改 CLOSED → 仍出数（D2） |
| `periodValidation` | `2027-13` 抛 `10001` 且提示 `yyyy-MM`；空期间全 0 |
| `rateRowsUseLineSnapshot` | 出库后把物料税率改 6%，附表仍出 0.13 档（D6） |
| `historyRowsListedNotCounted` | 三列整体置 NULL 的行进 `historyRows`、税额恒 0，且 `docDiffOutput = 130`（D1 + 坑 267） |
| `rateRowsSumEqualsMainTable` | Σ 各档税额 = 主表净额（判据 8） |
| `closingVoucherExcluded` | `PERIOD_CLOSING` 借 2221-02 130 不冲减销项（D5） |
| `manualVoucherShowsInDocDiff` | 手工调账 10 → 账载 120 / 单据 130 / `docDiffOutput = −10`、`docConsistent = false` |

与既有税回归合并跑：`TaxModeTest(16) + SalesOutputTaxTest(16) + PurchaseTaxTest(14)` **46 例全绿**（价内行为零变化，判据 3 的同源要求）。

### 9.2 反向验证 R1~R5（每轮：改一处 → install → 跑单方法 → 记红 → 恢复 → 重装）

| # | 改坏点 | 实测变红 |
|---|--------|---------|
| R1 | 销项写成 `借 − 贷` | 销项净额 期望 `221.0000` 实际 **`-221.0000`** |
| R2 | 附表退货行不取负（`SUM(i.tax)`） | 销项各税率档合计 期望 `221.0000` 实际 **`299.0000`**（260 + 39） |
| R3 | 留抵写成 `+ openingCredit` | 应纳 期望 `-100.0000` 实际 **`100.0000`** |
| R4 | 附表税率取物料现值 | 税率 期望 `0.1300` 实际 **`0.0600`** |
| R5 | 不排除 `PERIOD_CLOSING` | 销项净额 期望 `130.0000` 实际 **`0.0000`**（被结转凭证冲掉） |

R4 第一版用「同 `GROUP BY` 下的子查询」改坏，PostgreSQL 直接报 `subquery uses ungrouped column`（这本身也是一种保护），最终用 `MIN(子查询)` + `GROUP BY 子查询` 才使反证落到断言上——**反证要么落在断言上，要么先确认改坏方式本身没被数据库挡掉**。

### 9.3 真机（18080 换 M147 jar，`clean package`，Flyway 仍 v110，无迁移）

`GET /api/v1/finance/vat-filing?period=2027-01`：

```
periodStatus NONE | outputTax 260 / outputReverse 39 / outputNet 221
inputTax 325 / inputReverse 78 / inputNet 247
openingCredit 0 | payable -26 | closingCredit 26
docDiffOutput 0 / docDiffInput 0 / docConsistent true
rows: INPUT 13% 5 行 1900.00/247.00/2147.00 | OUTPUT 13% 3 行 1700.00/221.00/1921.00
historyRows: SD 1 行 300.00 | SR 2 行 -300.00 → historyCount 3 / historyAmount 0.00
```

与 §1 的真机 SQL 手算逐分一致（判据 1）。`2027-01` 无 `fin_period` 行仍出数（判据 5）。2026-12 切换后应纳 0、历史行 58 行 / 66,752.80（真机 M144 之前的含税历史数据，判据 4）。

### 9.4 浏览器回归 `e2e/m147-vat-filing.mjs`（24 OK / 0 FAIL）

侧栏「增值税申报」入口（坑 49 三处同步）→ 接口基线 → 5 张指标卡逐卡比对 → 期间状态「未建期间行」→「账载与单据一致」且不弹 warning → 分税率表行数/档位金额/百分比显示 → 历史行表行数与脚注合计 → 口径说明五条 → 切 2026-12（状态「开放」、应纳归零）→ 无 pageerror / 无 `code≠0`。截图：`e2e/m147/01-vat-filing-2027-01.png`、`02-vat-filing-2026-12.png`。

### 9.5 落地文件

| 层 | 文件 |
|----|------|
| DTO | `finance/dto/VatFilingView.java`、`VatRateRow.java`、`VatHistoryRow.java` |
| 取数 | `finance/mapper/VatFilingMapper.java`（3 个 `@Select`：凭证行 / 期初留抵 / 四段 UNION 单据行） |
| 服务 | `finance/service/VatFilingService.java`（`TOLERANCE = 0.01`、`periodStatus` 三态、`mergeByRate`） |
| 接口 | `finance/controller/VatFilingController.java`（`/api/v1/finance/vat-filing`，`fin:report`） |
| 测试 | `yichen-erp-admin/src/test/java/com/yichen/VatFilingTest.java`（10 例） |
| 前端 | `views/finance/VatFiling.vue`、`api/finance.ts`（`VatFiling` / `VatRateRow` / `VatHistoryRow` / `vatFiling`）、`router/index.ts`、`views/layout/Index.vue` |
| e2e | `e2e/m147-vat-filing.mjs`（24 断言） |

不新增表、不新增迁移、不新增权限码、不写任何凭证。
