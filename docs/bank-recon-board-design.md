# M82 银行对账看板：差异归因与月结对账矩阵

> 对标：SAP `FF67/FAGLL03` 现金对账看板、Oracle Cash Management `Reconcile Bank Statements` 与 `Cash Positioning`、用友/金蝶「银行对账余额调节表 + 未达账项明细」、Odoo `account.bank.statement.line` 的未达项追踪。
> 前置：M81（`docs/bank-reconciliation-design.md`）。M82 **不改 M81 的接口、口径与测试断言**，只在其上新增只读视角；唯一触碰 M81 代码的地方是把「对账单是否自平」这处判定从 Service 私有方法提升到实体（见 §6 第 7 条），行为不变。

## 1. 问题

M81 交付后，财务能录对账单、能勾对、能出余额调节表，但真机验收暴露了三个「数字有、结论没有」的缺口：

1. **调节表只给差额，不解释差额**。「企业侧未达 25 条」这个数字在真机上第一次出现时，用户无法回答「哪几条是真的漏记、哪几条其实两边都有只是没勾对、哪几条挂了半年该专项清理」——而这 25 条里有相当一部分属于第二类（企业记了、银行也记了、自动匹配因日期窗口错过），本来点一下就能消掉。
2. **未达账项没有账龄与追踪**。一条 2026-11 就挂着的未达项，到 2026-12 仍是未达，系统里看不到「它已经挂了两期」。没有这层信息，月结时只能凭记忆判断「这笔是老的还是新的」。
3. **没有「这个月银行账做完没有」的总览**。多个银行账户 × 多个期间的完成度全靠人记：哪个账户本月没建单、哪个建了还是草稿、哪个确认了但期初加收减支对不上期末，没有一张表能一眼看完。

## 2. 目标与非目标

**做**：一个只读看板页（月结矩阵 + 未达账项归因 + 可配对建议 + 账龄），三个只读接口，零新增表。

**不做**：任何写动作（勾对/忽略/确认仍在 M81 做）、自动调账凭证、Excel/CSV/PDF 导出、银企直连与流水导入、一对多匹配、多币种、`PeriodCloseChecklist` 新检查项、改现金流/总账/资负表取数、1001 库存现金对账。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | **不建任何新表**，全部现算 | 这些是「时点视图」：一旦落表，历史月份的未达数与账龄就定格在写入那一刻，之后补录凭证、补录流水、取消匹配都不会更新表，报表与事实脱节（M50 的核心教训：时点数字必须按流水重放，不读当前值） |
| D2 | 账龄基准日 = 该快照期间**期末日 t1**，不是今天 | 未达账龄回答的是「到这份对账单为止挂了多久」。用今天会让同一个月份的数字每天漂移，两个月报表无法对比（坑 62/64 同源判据：先问这个数字回答「当时」还是「现在」）。页面与接口都显式回 `asOf = t1`，前端在标题旁写「截至 2026-12-31」 |
| D3 | 分档沿用账龄表的 **0-30 / 31-60 / 61-90 / 90+（边界含上界）** | 全项目一套分档，避免「应收账龄按 30/60/90、银行未达按 15/45/75」这种两套口径。新建 `finance/support/AgeBucket.java`，**M82 用它，AgingService 本轮不回改**（回改要动 4 处 setter 与 M50 的断言，收益为零） |
| D4 | 归因只做**三条可判定事实**：`PAIRABLE`（两侧同额可勾对）、`SUSPECT_DUPLICATE`（同侧同额 ≥2 条）、`AGED`（>90 天） | 不做「疑似漏记」「金额近似（差几元）」「日期差几天」这类语义猜测：它们无法从数据里判定，猜错一次用户就不再信任整张表。三条都可以用一句 SQL 说清，也都带得出证据（配对项、重复项、日期） |
| D5 | 看板**只读**，勾对动作不搬过来 | M81 的勾对动作带完整守卫（草稿才可改、已确认要重开、一对一唯一索引）。在只读页再开一个写入口，守卫就要写两份，必然漂移。看板把「对账单号 + 行号 + 凭证号」全部列出来，用户拿号回 M81 操作 |
| D6 | 矩阵格的状态词是 **`自平`**，不是「已平/相符」 | 矩阵只能判 `期末 = 期初 + 收入 − 支出`（对账单自身是否自洽）；真正的「相符」要算四类未达（调节表 diff）。同一个词不能表达两件事（坑 54） |
| D7 | 矩阵**不出每格未达数** | 每格未达都要按「该期间期末为 t1、最早已确认期间首日为 t0」重算，账户数 × 期间数 次查询（5 账户 × 12 月 = 60 次）。未达只在选中「账户 + 期间」后由 `open-items` 算一次，矩阵保持 1 次查询 |
| D8 | 指标卡**跟账户筛选走**（刻意与存货估值表「汇总一律全量」相反，坑 41/64） | 卡片回答的是「我现在看的这个账户挂了多少」，页面内自证，不跟总账对账。接口注释写明这一取舍，测试锁死 |
| D9 | 新增一个只读权限码，不新增 create/action | 看板是给财务经理/审计看的，不该顺带授予录单能力 |
| D10 | 不改 `PeriodCloseChecklist` | 关账检查是「会计期间」维度、银行对账是「账户」维度；混进去会让没有银行账户的账套在关账时凭空多一条 WARN，且会把一批既有测试的前置条件改掉（坑 87）。「逾期未对账」先在本页标红，是否进关账检查下一轮单独定 |
| D11 | 复用 M81 的三条取数 SQL（未达两侧 + 余额），不复制口径 | 两套 SQL 一定漂移（坑 61）。M82 只新增「按期间批量查对账单」和「跨账户」这类 M81 没有的查询 |
| D12 | 上限保护：`months` 1–24、账户数 ≤ 50、单次未达返回 ≤ 2000 条（超出置 `truncated=true` 并回总数） | 真机企业侧未达 25 条、账户 1 个，规模很小；但大账套 12 个月 × 多账户不能拖垮页面 |
| D13 | 与 M81 的**交叉护栏**：同账户同期，`open-items` 的四类金额必须等于 M81 调节表的四类金额 | 两个接口各算一遍四类未达，是两套口径最容易漂移的地方。测试里直接调 `BankReconciliationService.reconciliation` 对账（T9） |
| D14 | 看板是**独立新页**，不在 M81 页面加 tab | 看板是「跨账户 × 跨期间」的总览，与「单账户单月一张单」的台账页性质不同；独立页还能让 M81 的 33 项回归脚本一行不改继续有效 |

## 4. 口径

### 4.1 期间快照的确定

| 概念 | 取值 |
|------|------|
| `asOf` 期间 | `open-items` 的 `period` 参数（`yyyy-MM`）；缺省 = 该账户**最新一张已确认对账单**的期间 |
| `t1` | 该期间末日（`2026-12` → `2026-12-31`） |
| `t0` | 该账户**最早一张已确认对账单**的期间首日（与 M81 完全一致） |
| 未达两侧 | 复用 `selectBookUnmatched(code, t0, t1)` / `selectBankUnmatched(code, t0, t1)` |

`period` 指定的期间还没有已确认对账单 → `10001`「该期间还没有已确认的银行对账单」。草稿期间不参与（未达口径依赖「这份对账单已确认」这个前提）。

### 4.2 账龄与分档

`ageDays = t1 − 单据日期`（企业侧取 `voucher_date`、银行侧取 `trade_date`），`t1` 当天 = 0。

| 分档 | 边界 |
|------|------|
| `0-30` | 0 ≤ age ≤ 30 |
| `31-60` | 31 ≤ age ≤ 60 |
| `61-90` | 61 ≤ age ≤ 90 |
| `90+` | age ≥ 91 |

### 4.3 三条归因标记

| 标记 | 判定 | 前端呈现 |
|------|------|----------|
| `PAIRABLE` | **相反侧**存在同方向、金额差 < 0.01 的未达项。方向映射：企业侧借方（企业已收银行未收）↔ 银行侧收入；企业侧贷方 ↔ 银行侧支出 | 行尾「可勾对」蓝 tag + 配对对象的对账单号/凭证号 |
| `SUSPECT_DUPLICATE` | **同侧**未达集合内，同方向、金额差 < 0.01 出现 ≥ 2 条 | 橙 tag「疑似重复 N 条」，展开显示同组单号 |
| `AGED` | `ageDays ≥ 91` | 红 tag「挂账 N 天」 |

一条可同时带多个标记。**全部不自动动作**。

`PAIRABLE` 只在「两侧都还挂着」时成立——若企业侧未达的等额分录已被某条流水勾对，它根本不进未达集合，自然不会误报。

**同额多条的配对规则（必须定死，否则实现含混）**：同侧同额有 N 条、对侧有 M 条时，先按「日期接近程度（`|dateA − dateB|` 升序）、再按 id 升序」贪心一对一配对；配上的两侧互相带 `pairWith`，剩下配不上的仍带 `PAIRABLE` 但 `pairWith = null`（前端提示「有等额对手方，请到银行对账逐条勾对」）。**不因配对而自动排除任何一条**。

### 4.4 首次出现期间与挂账期数

对每个未达项，遍历该账户**全部已确认期间**（≤ 24 期，按期间升序），找出「它第一次出现在未达集合里」的期间：

| 字段 | 含义 |
|------|------|
| `firstSeenPeriod` | 首次出现在未达集合的期间，如 `2026-11` |
| `periodsOutstanding` | 从 `firstSeenPeriod` 到 `asOf` 期间，共挂了几个已确认期间 |

判定身份用「分录行 id / 流水行 id」。**不做「同一笔业务换了凭证号」的归并**：那需要业务语义，本模块不给。

边界：若某未达项在**最早已确认期间**就已挂在未达里（即 t0 之前就已存在），`firstSeenPeriod` 取最早那张对账单的期间，`periodsOutstanding` 从它算起，不再往前追。

### 4.5 矩阵（月结完成度）

行 = 银行科目（`1002` 前缀、`ASSET`、`ENABLED`，与 M81 `accountOptions` 同一取数来源），列 = 最近 `months` 个自然月，**末列固定为当月**（滚动窗口，不支持指定末列期间）。

| 状态 | 条件 | 颜色 |
|------|------|------|
| `OK` | 已确认 且 `期末 = 期初 + 收 − 支` | 绿 |
| `MISMATCH` | 已确认 但上式不成立（`selfDiff ≠ 0`） | 橙红 |
| `DRAFT` | 有对账单但未确认 | 橙 |
| `MISSING` | 无对账单 且 期间已结束（末日 < 今天） | 红 |
| `CURRENT` | 无对账单 且 期间未结束（含当月） | 灰 |

优先级：已确认（`OK`/`MISMATCH`）> `DRAFT` > `MISSING`/`CURRENT`。

格内展示：状态点 + 单号（截断）+ 「N 笔」；`MISMATCH` 额外显示 `selfDiff`。

### 4.6 指标卡（4 张，跟账户筛选走）

| 卡 | 口径 |
|----|------|
| 本期已确认 | 账户筛选范围内、当期（当月）已确认的账户数 / 账户总数 |
| 逾期未对账 | 近 `months` 个月内状态为 `MISSING` 的格数 |
| 未达账项 | 各账户**最新已确认期间**的企业侧 + 银行侧未达条数之和 |
| 挂账金额 | 同口径两侧金额之和：企业侧按借/贷分别累加再合计、银行侧按收/支分别累加再合计，卡片分两段显示「企业 … / 银行 …」 |

另附一格「最老未达」：`max(ageDays)` 与对应单号。

**基准日不统一是刻意的**：每个账户按自己「最新已确认期间」的期末日算账龄，不筛选时卡片是「各账户各自基准」的汇总（不同账户可能停在不同月份）。这是正确的——账龄回答的是「相对它自己那份对账单挂了多久」；前端在卡片副标题写「各账户按各自最新已确认期间计」，避免被当成 bug。

「逾期未对账」卡副标题补一句「另有 N 格已确认但自平不成立」（`MISMATCH` 计数），让橙色格也有汇总数字。

## 5. 接口（3 个，全部只读）

统一前缀 `/api/v1/finance/bank-recon/board`，权限码 `fin:bank-recon:report`。

| # | 方法 | 路径 | 入参 | 出参 |
|---|------|------|------|------|
| 1 | GET | `/matrix` | `accountCode?`、`months?`（默认 12，1–24） | `BankReconMatrixView{ periods[], rows[{accountCode, accountName, cells[{period, status, statementNo, lineCount, begin, end, inTotal, outTotal, selfDiff}]}], truncated, generatedAt }` |
| 2 | GET | `/summary` | `accountCode?`、`months?` | `BankReconBoardSummaryView{ accounts[], currentPeriod, confirmedCurrent, totalAccounts, overdueCells, openItemCount, bookOpenAmount, bankOpenAmount, oldest{side, docNo, ageDays, amount}, truncated }` |
| 3 | GET | `/open-items` | `accountCode`（必填）、`period?` | `BankReconOpenItemsView{ accountCode, accountName, period, asOf, periodFrom, totals{bookReceiptNotBank, bookPaymentNotBank, bankReceiptNotBook, bankPaymentNotBook}, bookItems[], bankItems[], truncated }` |

`accountCode` 为空时 `matrix` / `summary` 覆盖全部 1002 账户；`open-items` 必填。

**配对建议不做独立数组**：`open-items` 的两侧明细里，带 `PAIRABLE` 的行通过 `pairWith` 指向对方（`BOOK|BANK` + 单号 + 行号），前端「可勾对建议」页签就是「过滤出带 `PAIRABLE` 的企业侧行、备注列展示对方」——同一份数据不出两遍。

`open-items` 的两侧明细统一结构 `BankOpenItemView`：

| 字段 | 说明 |
|------|------|
| `side` | `BOOK` / `BANK` |
| `date` | 企业侧 `voucher_date` / 银行侧 `trade_date` |
| `docNo` | 凭证号 / 对账单号 |
| `lineRef` | 企业侧 `line_no` / 银行侧 `seq` |
| `summary`、`counterparty` | 摘要、对方（仅银行侧有） |
| `direction` | `IN` / `OUT` |
| `amount` | 正数 |
| `ageDays`、`bucket` | §4.2 |
| `flags` | `PAIRABLE` / `SUSPECT_DUPLICATE` / `AGED` |
| `pairWith` | `PAIRABLE` 时给出对方 `side + docNo + lineRef` |
| `firstSeenPeriod`、`periodsOutstanding` | §4.4 |

`flags` 里 `PAIRABLE` 与 `pairWith` 一一对应；`SUSPECT_DUPLICATE` 附 `duplicateGroup`（同组单号列表）；`AGED` 不附数据（`ageDays` 已在行上）。

**排序**：两侧明细均按「`ageDays` 降序（最老在前）→ 金额降序 → 单号升序」，让最该处理的老账排在最上面。

### 5.1 参数校验

| 情况 | 错误码 | 文案 |
|------|--------|------|
| `accountCode` 非 `1002` 前缀 / 不存在 / 已停用 | 10001 | 与 M81 同一句（复用 `requireAccount`） |
| `months` ∉ [1, 24] | 10001 | 「查询月数需在 1~24 之间」 |
| `period` 格式非 `yyyy-MM` | 10001 | 「期间格式应为 yyyy-MM」 |
| 账户无任何已确认对账单 | 10001 | 「科目 X 还没有已确认的银行对账单」 |
| 指定 `period` 无已确认对账单 | 10001 | 「2026-10 还没有已确认的银行对账单」 |
| 账户数 > 50 | — | 三个接口均截断并回 `truncated=true`（不报错，看板要能打开） |

## 6. 实现要点

1. `BankReconBoardService`（新）：`matrix` / `summary` / `openItems` 三个方法 + 私有的「按期间批量查对账单」「算未达两侧」「算账龄与标记」「算首次出现期间」四段。
2. 新增 mapper 方法（`FinBankStatementMapper`）：
   - `selectByAccountsAndPeriodRange(accountCodes, from, to)`：一次取多账户多期间的对账单（矩阵/汇总用，避免 N×M 次查询）。
3. `open-items` 的「首次出现期间」按账户遍历已确认期间逐期算未达（期数 ≤ 24，每期两次 SQL → 最多 48 次轻查询，单账户可接受；真机仅 2 期）。
4. 四类金额与 M81 调节表**必须由同一份未达列表算出**（不重写 SQL），并在响应里回 `periodFrom/asOf`，便于用户核对两侧口径一致。
5. 迁移 `V78`：权限一条（MENU `fin:bank-recon:report`，parent `fin:manage`，path `/finance/bank-recon-board`，sort 66），**逐条动态取号 + ADMIN 幂等授权**（坑 48/56）。
6. `AgeBucket` 工具类：`bucketOf(int ageDays)` 返回四个常量之一 + `AGED_THRESHOLD = 90`。
7. **「是否自平」只留一份**：M81 的 `BankReconciliationService.isBalanceMismatch(FinBankStatement)` 是私有方法，M82 的矩阵也要判同一件事。做法是在 `FinBankStatement` 上新增 `public BigDecimal selfDiff()`（`end − (begin + in − out)`）与 `public boolean selfBalanced()`，Service 的私有方法改为委托实体；M81 的返回值与 23 例断言不变（坑 61：重复的判定不复制第二份）。
8. 矩阵与汇总的对账单数据用**新增的批量查询**一次取回（`selectByAccountsAndPeriodRange`），不逐格查；`inTotal/outTotal` 直接用对账单自身的冗余列，与列表页同一来源。

## 7. 前端（`views/finance/BankReconBoard.vue`，新建）

- 顶部：口径提示条（灰）「未达账龄以对账单期末日为基准；本页只读，勾对请到『银行对账』」
- 工具栏：账户下拉（含「全部」）+ 月数下拉（6 / 12 / 24）+ 刷新
- 指标卡 4 张 + 「最老未达」小卡（一排，`metric-card` 复用现有样式）
- 月结矩阵表：首列「银行科目」`fixed`，期间列每列 **96px**（12 期合计 1,152 + 首列 260 = 1,412px，容器窄时横向滚动）；选 24 期时必然横向滚动，只 `fixed` 首列（坑 38/59 的列宽预算）
- 未达明细区（矩阵下方）：`el-tabs` 三个页签「企业已记银行未记」「银行已记企业未记」「可勾对建议」；表格 8 列（日期 100 / 单号 150 / 行 60 / 摘要 240 / 方向 70 / 金额 120 / 账龄 130 / 标记 200），合计 1,070px
- 点矩阵格 → 加载该账户该期间的未达明细（页签自动切到「企业侧」）；**点 `MISSING` / `CURRENT` 格不发请求**，只提示「2026-10 还没有银行对账单，先到『银行对账』建单」（否则会拿到 10001 红条，用户以为页面坏了）
- 标记 tag：可勾对（蓝）/ 疑似重复（橙，含 tooltip 列出同组单号）/ 挂账 N 天（红）
- 空态：无已确认对账单时矩阵照常渲染（全 `MISSING`/`CURRENT`），指标卡显示 0 并在副标题写「暂无已确认对账单」

## 8. 测试（`BankReconBoardTest`，21 例）

| # | 用例 |
|---|------|
| T1 | 矩阵期间列数 = `months`，末列 = 当月，格式 `yyyy-MM` |
| T2 | 历史月无对账单 → `MISSING`；当月无对账单 → `CURRENT` |
| T3 | 有草稿 → `DRAFT`（且不因草稿影响 `MISSING` 判定） |
| T4 | 已确认且自平 → `OK`，`selfDiff = 0` |
| T5 | 已确认但期初+收−支≠期末 → `MISMATCH`，`selfDiff` 符号与金额正确 |
| T6 | `accountCode` 筛选只回该账户；不传则回全部 1002 账户 |
| T7 | `months` = 0 / 25 → 10001；1 与 24 可用 |
| T8 | 非 1002 科目（如 1001） → 10001 |
| T9 | **交叉护栏**：`open-items` 四类金额 == M81 调节表四类金额（同账户同期） |
| T10 | 账龄：t1 当天 = 0、`t1−30` 落 `0-30`、`t1−31` 落 `31-60`、`t1−91` 落 `90+` |
| T11 | `PAIRABLE`：两侧同额 → 两侧都带标记且 `pairWith` 互相指向对方 |
| T12 | 方向相反（企业借 vs 银行支出）不算可配对 |
| T12b | 同额多对多：企业侧 2 条、银行侧 1 条 → 只有日期最近的那条带 `pairWith`，另一条带 `PAIRABLE` 但 `pairWith` 为空 |
| T13 | 金额差 0.02 不算可配对 |
| T14 | `SUSPECT_DUPLICATE`：同侧同额两条 → 两条都标 |
| T15 | `AGED`：`ageDays = 91` 标、90 不标 |
| T16 | 一条可同时带 `PAIRABLE` + `AGED` |
| T17 | `IGNORED` 流水不进 `open-items`（M81 D8 的延续：忽略＝这笔不需要对） |
| T18 | `firstSeenPeriod` / `periodsOutstanding`：11 月就未达、12 月仍未达 → `2026-11` / 2 |
| T19 | 指标卡跟账户筛选走：筛选单账户时合计只含该账户，不筛选时含全部（刻意与坑 41「汇总一律全量」相反，接口注释要写明） |
| T20 | 账户无已确认对账单：`matrix` 正常返回、`open-items` 报 10001 且文案点名期间 |

必跑回归：`BankReconciliationTest`（23 例）+ `AgingTest`、`ChartOfAccountsTest`、`BalanceSheetTest`、`CashFlowIndirectTest` 等相邻财务类（防「新增只读服务影响既有取数」）。

## 9. 实施计划

1. 后端：`V78` 权限 + `AgeBucket` + 3 个 DTO + `BankReconBoardService` + `Controller`（3 端点）
2. 测试：`BankReconBoardTest` 21 例 + 必跑回归
3. 前端：`BankReconBoard.vue` + `api/finance.ts` + 路由 + 侧栏（三处同批，坑 49）
4. 真机验收 + 浏览器回归（`e2e/m82-bank-recon-board.mjs`）+ 文档同步 + 提交推送 + 查 CI

## 10. 交付记录（2026-12-25 交付）

- [x] `V78__bank_recon_board.sql`：只加一条只读权限 `fin:bank-recon:report`（MENU，parent `fin:manage`，path `/finance/bank-recon-board`，sort 66，动态取号 + `NOT EXISTS`）+ ADMIN 幂等授权（`MAX(id)+ROW_NUMBER`）。**零新增表**（D1）。
- [x] 后端：`BankReconBoardController` 3 个 GET；`BankReconBoardService`（矩阵 / 指标卡 / 未达明细，含 `resolveAccounts`、`loadStatements`、`resolveTarget`、`markDuplicates/markPairs/greedyPair`、`fillFirstSeen`、`sortItems`）；`AgeBucket` 分档常量；4 个 DTO。
- [x] 复用而非复制：`BankReconciliationService.requireAccount`（private → public）、`FinBankStatement.selfDiff()/isSelfBalanced()`（从 Service 提为实体方法，M81 改为委托，23 例断言未动）。
- [x] 测试 `BankReconBoardTest` **21 例全绿**（T1~T20 + T12b），锁住 D4 三条归因、D3 分档边界、D6 状态词、D7 矩阵不出未达数、D8 合计跟筛选、D11 与 M81 四类金额一致（T9）、D12 上下限。
- [x] 前端 `views/finance/BankReconBoard.vue`（账户筛选 + 近 N 月切换 + 5 张指标卡 + 动态期间列矩阵 + 未达抽屉含四类金额与两张明细表）；`api/finance.ts` +3 函数 +6 类型；路由 `finance/bank-recon-board`；手写侧栏 +1（坑 49 三处同批）。`vue-tsc` 与 `vite build` 通过。
- [x] 真机验收（Flyway v77 → v78）：矩阵末列 2026-12 = 自平、`BS202612-001` 期末 2,059.00、2026-07~11 五格「缺」；指标卡当月已对账 1/1、逾期 5 格、自平不成立 0 格、未达 26 条（企业侧 25 + 银行侧 1）、企业侧 3,260.20 / 银行侧 0.50、最老 26 天。
- [x] 交叉护栏真机复核（T9 的生产版）：未达四类金额 `2,117.40 / 1,142.80 / 0.50 / 0.00` 与 M81 调节表 `statementId` 查询结果逐项相等，调节表 `diff = 0.00 / balanced = true`。
- [x] 浏览器回归 `e2e/m82-bank-recon-board.mjs` **42 OK / 0 FAIL**，4 张截图（侧栏、矩阵、未达抽屉、切近 3 个月）。
- [x] 文档同步：`AGENTS.md` §7 标题改「M82 交付」+ M82 段 + 坑 148/149/150；`docs/progress-log.md` M82 章；`e2e/README.md` m82 行；本文 §10 / §10.1。

### 10.1 实现偏差（3 处，均为「更省事 / 更单一来源」，行为与设计一致）

1. **矩阵与指标卡的多账户多期间对账单没有新增 mapper 方法**：设计 §5 提到 `selectByAccountsAndPeriodRange`，实际用 MyBatis-Plus `LambdaQueryWrapper` 的 `in(accountCode) + between(period, ...)` 一次取回。理由：条件完全动态、无需 SQL 调优，多一个手写 SQL 就多一处要跟口径同步的地方。
2. **`requireAccount` 直接复用而非另写一份**：把 `BankReconciliationService.requireAccount` 由 private 改 public 并在注释里写明「M82 复用」。理由：两份「只认 1002 前缀 + 账户必须存在」的校验必然在文案与判定上漂移。
3. **`selfDiff/isSelfBalanced` 从 Service 提到实体**：M81 原来在 Service 里算「期末 ≠ 期初 + 收支」，M82 要用同一判据，于是提成 `FinBankStatement` 的方法、M81 改为委托。理由：同一个「自平」定义出现在矩阵格、指标卡、M81 列表三处，只能有一份实现；M81 的 23 例断言全部未改即证明行为不变。

### 10.2 实现期新增的两条工程教训

- `el-table` 带 `fixed` 列时，单元格内容在 DOM 里会出现**副本**，Playwright 严格模式下 `.cell` 命中 2 个元素；`el-drawer` 关闭后 DOM **保留**（只是隐藏），用 `count()===0` 判「已关闭」永远失败。两条都已写进 `AGENTS.md` 坑 148。
- 对账单流水的 `trade_date` 受 M81「必须落在对账期间内」约束，所以「长账龄 + 可勾对」这种组合只能靠**企业侧凭证日期**造老账、银行侧流水留在本期；写成「银行侧流水也造 95 天前」会直接被 M81 的 10001 拦住（坑 150）。
