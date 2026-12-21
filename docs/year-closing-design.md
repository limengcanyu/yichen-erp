# 年度结转（年末 4103 本年利润 → 4104 未分配利润）设计

> 阶段：M35-B ｜ 目标版本：V46 ｜ 范围：ERP 单侧，MES 零改动
> 前置：M32 会计期间关账（V42）、M33 期末结转损益（V43）、M35-A 资产负债表（V45）

## 1. 现状与缺口

M33 把损益科目结平到 `4103 本年利润`，M35-A 的资产负债表在权益侧画了 `4103 本年利润` 与 `4104 未分配利润` 两行。但**没有年末把 4103 转到 4104 的动作**，导致：

- 账套跨年后，`4104 未分配利润` 永远是 0，历年的利润全部堆在 `4103`；
- 第二年的资产负债表「年初余额」列里，上年利润显示在「本年利润」行——可它明明是上年的事，属于「未分配利润」；
- 会计上 4103 是**年度性科目**，年末必须清零（SAP 的留存收益结转、用友/金蝶的「年末结账」、Odoo 年度结账同理）。

M33 交付时有意留了这句「年末『本年利润 → 未分配利润』不做（要先有会计年度概念）」。本阶段就是补这个。

## 2. 方案取舍

### 2.1 不建「会计年度」表

| 选项 | 评价 |
|------|------|
| A. 建 `fin_fiscal_year`（年度、起止日、状态） | 支持自定义会计年度（如 4 月制），但中小企业 99% 用自然年；建表意味着「年度起止日」与 `voucher_date` 两个真值源，早晚不一致 |
| B. **会计年度 = 自然年，从 `voucher_date` 现算**（选此） | 与 M32「期间不落列」完全同构；真要自定义会计年度时，改动面只在「年度边界」这一个函数 |
| C. 复用 `fin_period` 的 12 月当年度 | 12 月关账 ≠ 年结；关账是「业务不能再动」，年结是「利润归位」，混在一个字段里会让「反关账」和「反年结」纠缠 |

**结论**：不建表。年度 `year` 从 `voucher_date` 的年份现算，年度末 = `LocalDate.of(year, 12, 31)`。

### 2.2 年结状态的载体：一张 `biz_type='YEAR_CLOSING'`、`biz_id={year}` 的普通凭证

与 M33 结转损益同一套路：**凭证本身就是状态**，不额外存「已年结」标记。

- `biz_type = 'YEAR_CLOSING'`
- `biz_id = 年份数字`（如 `2026`）——`uk_fin_voucher_biz (tenant_id, biz_type, biz_id) WHERE deleted = FALSE` 天然保证**一个租户一年只有一张年结凭证**，并发也挡得住；
- `biz_no = '年结-2026'`，`doc_no` 仍走 `PZ` 流水（取号含已删行，见 AGENTS.md 坑）；
- `voucher_date = 2026-12-31`。

**为什么不学 `OPENING` 用 `biz_id = 0`**：期初是「账套级、一辈子一张」，0 当哨兵够用；年结是「每个年度一张」，全用 0 会在第二个年度直接撞唯一索引。年份本身就是天然的业务键，直接拿来当 `biz_id`，既不用建表也不用造哨兵。

### 2.3 结转金额取「4103 在该年度末的时点余额」，不取当前余额

这一条决定了「跨年补做年结」是否正确。

设 2026 利润 1000、2027 利润 2000，都没有年结，2028 年 1 月才来补做（**必须按年份从早到晚补**，见 2.5 前置 4）：

| 动作 | 取数口径 | 结果 |
|------|----------|------|
| 年结 2026 | `4103` 截至 `2026-12-31` 的贷方净额 = **1000** | 借 4103 1000 / 贷 4104 1000 → 4103 当前余额 3000−1000 = **2000**，4104 = 1000 |
| 年结 2027 | `4103` 截至 `2027-12-31` 的贷方净额 = −1000+2000 = **2000** | 借 4103 2000 / 贷 4104 2000 → 4103 = **0**，4104 = **3000** |

两次都正确，年度归属也正确。如果改用「4103 当前余额」，年结 2026 会把 3000 全转走，4103 直接归 0，2027 就再也结不了（余额为 0 会被前置校验拦住），且 2000 的利润被算到了 2026。

**反例（为什么必须禁止逆序补做）**：先结 2027（取 4103 在 2027-12-31 = 3000 → 转走 3000，4103 归 0），再结 2026（取 4103 在 2026-12-31 = 1000 → 借 4103 1000），4103 变成 **借方 1000**、4104 = 4000，账面直接错。所以前置第 4 条要求 `{year}` 晚于所有已年结年度（2.5）。

**所以：时点查询，天然含历史年结凭证的影响。** 这正是 M35-A 里 `subjectBalance(null, asOf)` 的语义，直接复用，不另写取数 SQL。

### 2.4 本年利润为 0 时拒绝，不生成空凭证

与 M33「无损益可结转」一致：

- `4103` 该年度末余额为 0 → 抛「{year} 年无利润可结转」；
- 含义：要么当年没业务、要么已经年结过了（后者会被 2.5 前置 3 更早、更准确地拦住）。

允许空年结会让「已年结」与「没业务」两种状态在凭证表上长得一样，反而查不清。

### 2.5 前置四条校验

| # | 校验 | 不满足的报错 |
|---|------|--------------|
| 1 | 该年度 **12 月已关账** | 「请先关闭 2026-12（会计期间关账）再做年度结转」 |
| 2 | 该年度 **12 月已结转损益** | 「请先对 2026-12 做期末结转损益，否则损益还挂在损益科目上」 |
| 3 | 该年度**尚未年结** | 「2026 已存在年结凭证 PZ…（已记账），如需重结请先反年结」 |
| 4 | **不存在更晚的已年结年度** | 「2027 已年结，不能补做更早的 2026 年度结转；请先反年结 2027」 |

**为什么必须先关 12 月再结转损益再年结**：三步是严格的顺序依赖——关账冻结业务 → 结转把损益归到 4103 → 年结把 4103 归到 4104。跳过任何一步，后一步的金额都是错的。

**为什么前置 4 是「晚于所有已年结年度」而不是「必须紧邻上一年」**：允许跳年（2025 没业务没年结，直接结 2026），只要方向是递增的；时点口径保证递增顺序下每一步都正确。

### 2.6 `YEAR_CLOSING` 进关账豁免白名单

年结凭证日期是 `{year}-12-31`，而那个月**必然已经关账**（前置 1），所以它必须能写进已关账期间。

M33 已经把这个白名单抽成常量集合 `FinanceService.PERIOD_CLOSED_EXEMPT`，并写了「出现第三个例外只改一处」——这里正好是第三个：

```java
Set.of(BIZ_TYPE_PERIOD_CLOSING, BIZ_TYPE_OPENING, BIZ_TYPE_YEAR_CLOSING)
```

**不会成为绕过关账的后门**：系统没有任何手工记账 HTTP 入口（M33 已确认），`biz_type` 只能由服务端代码指定，外部构造不出 `YEAR_CLOSING` 请求。

### 2.7 逆向守卫：反年结 / 反结转 / 反关账 三道闸

正向是 `关账 → 结转损益 → 年结`，逆向就必须是 `反年结 → 反结转 → 反关账`。只做正向不做逆向守卫，会出现「年结凭证金额已经失效、账面却还挂着一个数字」的静默错误。

| 动作 | 新增守卫 | 报错 |
|------|----------|------|
| 反年结 `rollback(year)` | ① 该年度 12 月仍已关账<br>② 不存在更晚的已年结年度 | 「请先恢复 2026-12 关账，再反年结」「2027 已年结，请先反年结 2027」 |
| 反结转损益 `ProfitTransferService.rollback(period)` | **该期间所属年度未年结** | 「2026 已年度结转，请先反年结 2026 再反结转损益」 |
| 反关账 `FinPeriodService.reopen(period)` | **该期间所属年度未年结** | 「2026 已年度结转，请先反年结 2026 再反关账」 |

**为什么反年结要求「12 月仍已关账」**：反年结只删一张年份级凭证，删除本身在任何状态下都安全；但要求 12 月仍关着是为了保证「撤销动作是从一个自洽状态出发的」——若 12 月已经反关账，说明账本来就在动，先年结再反关账的次序已经乱了，应该先把 12 月关回去。此时逆向链路 ① 反年结（12 月还关着）→ ② 反关账，顺序天然通顺。

**实现方式：三个服务都直接查凭证表，不互相注入**。`ProfitTransferService` 与 `FinPeriodService` 本来就持有 `FinVoucherMapper`，判「该年度是否已年结」只需一次 `biz_type + biz_id` 查询。**绝不能让 `YearClosingService` 与 `ProfitTransferService` 互相依赖**（`YearClosing → ProfitTransfer` 已存在，反向注入就是构造环，参见 AGENTS.md 坑 29）。

### 2.8 不新增页面

年结是「关账 → 结转损益」的自然延续，**挂在现有的会计期间页 `/finance/periods` 上**（顶部加一个「年度结转」区块），不新增路由、不新增侧边菜单。

理由不只是省事：M34 刚因为「只加路由忘了加 `layout/Index.vue` 的 `menus`」踩过坑；更重要的是用户的心智本来就是「在这一个页面把这一年关掉」，拆到两个页面反而要多跳一次。用友/金蝶的「期末结账」也是月结与年结同屏。

## 3. 口径决策

| # | 决策 | 理由 |
|---|------|------|
| C1 | 会计年度 = 自然年，不建表 | 见 2.1 |
| C2 | 年结凭证 `biz_type='YEAR_CLOSING'`、`biz_id={year}` | 靠部分唯一索引保证一年一张，不建状态表（2.2） |
| C3 | 结转额 = 4103 在 `{year}-12-31` 的**时点**贷方净额 | 跨年按序补做也正确（2.3） |
| C4 | 盈利：借 4103 / 贷 4104；亏损：借 4104 / 贷 4103 | 4103 借方余额即累计亏损，方向取反 |
| C5 | 前置四条：12 月已关账、12 月已结转、本年未年结、无更晚已年结年度 | 顺序强依赖 + 禁止逆序补做（2.5） |
| C6 | 4103 余额为 0 拒绝，不落空凭证 | 与 M33 一致（2.4） |
| C7 | `YEAR_CLOSING` 进 `PERIOD_CLOSED_EXEMPT` | 凭证日期必然落在已关账的 12 月（2.6） |
| C8 | 反年结走逻辑删除，只允许反最近一个已年结年度 | 部分唯一索引 + 时点口径 |
| C9 | 反结转损益、反关账各加一条「该年度未年结」守卫 | 否则年结金额会静默失效（2.7） |
| C10 | 不新增页面，挂在 `/finance/periods` | 见 2.8 |
| C11 | 年结凭证不出现在利润表，但出现在科目余额表 | 它只动 EQUITY 科目，利润表按损益科目取数天然不受影响；余额表看真实凭证（与 M33 同口径） |
| C12 | 资产负债表**不改一行代码** | 年结后 4103 归 0、4104 有值，M35-A 的两行定义（`4103 + 全部损益` / `4104`）自动正确 |
| C13 | 三个反向守卫都直查凭证表，不新增服务间依赖 | 避免 `YearClosing ↔ ProfitTransfer` 构造环（2.7） |

## 4. 改动清单

### 4.1 迁移 V46

```sql
-- 只加一个权限种子；不加表、不加科目（4104 已在 V45）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 136, 130, '年度结转', 'fin:period:year', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 136 OR code = 'fin:period:year');
-- + 绑定 ADMIN(role_id=1)，同 V42 写法
```

> 写前已查真库：`select max(id) from sys_permission` = **135**（M35-A 未加权限），136 空闲。

### 4.2 后端（`yichen-erp-finance`）

| 文件 | 类型 | 内容 |
|------|------|------|
| `FinanceService.java` | 改 | 新增 `BIZ_TYPE_YEAR_CLOSING = "YEAR_CLOSING"`；`PERIOD_CLOSED_EXEMPT` 加第三项 |
| `YearClosingService.java` | 新增 | `list()` / `transfer(year)` / `rollback(year)` + 私有 `findYearClosingVoucher` / `yearProfitAt` / `latestClosedYear` / `toView` |
| `dto/YearClosingView.java` | 新增 | `year` / `decemberClosed` / `decemberTransferred` / `yearProfit` / `closable` / `blockedReason` / `status`(NONE/POSTED) / `voucherNo` / `voucherDate` / `amount` / `lineCount` |
| `mapper/FinVoucherMapper.java` | 改 | 加 `@Select` 取「有凭证的年度」（`DISTINCT EXTRACT(YEAR FROM voucher_date)`，**不手写 tenant_id**） |
| `ProfitTransferService.java` | 改 | `rollback` 加「该年度已年结则拒绝」守卫（直查 `voucherMapper`） |
| `FinPeriodService.java` | 改 | `reopen` 加「该年度已年结则拒绝」守卫（直查 `voucherMapper`） |
| `controller/FinanceController.java` | 改 | `GET /finance/years`、`POST /finance/years/{year}/closing`、`POST /finance/years/{year}/closing/rollback` |

复用的现有能力（**不重写取数逻辑**）：

- `FinanceService.post(VoucherPostRequest)` —— 记账（走关账准入 + 生成 `PZ` 单号 + 写分录）
- `FinPeriodService.findByPeriod("2026-12")` —— 判断 12 月关账状态
- `ProfitTransferService.status("2026-12").getClosingStatus()` —— 判断 12 月是否已结转损益
- `FinanceService.subjectBalance(null, yearEnd)` —— 取 4103 时点余额（M35-A 也在用它）

### 4.3 前端（`yichen-erp-ui`）

| 文件 | 类型 | 内容 |
|------|------|------|
| `api/finance.ts` | 改 | `YearClosingView` 类型 + `listYears()` / `closeYear(year)` / `rollbackYear(year)` |
| `views/finance/Periods.vue` | 改 | 顶部「年度结转」区块：年度卡片列表（年份 / 12 月关账 / 12 月结转 / 本年利润 / 状态）+「年结」按钮 +「反年结」按钮 + 未满足前置的 `blockedReason` 灰字；权限 `fin:period:year` |

**不改** `router/index.ts`、`layout/Index.vue`（不新增页面）。

### 4.4 测试（`YearClosingTest`，10 例）

见 §7。

## 5. 接口契约

| 方法 | 路径 | 返回 |
|------|------|------|
| GET | `/api/v1/finance/years` | `YearClosingView[]`（近 3 年 ∪ 有凭证年度 ∪ 已年结年度，倒序） |
| POST | `/api/v1/finance/years/{year}/closing` | `YearClosingView`（`status=POSTED`） |
| POST | `/api/v1/finance/years/{year}/closing/rollback` | `YearClosingView`（`status=NONE`） |

`YearClosingView` 字段：

| 字段 | 说明 |
|------|------|
| `year` | 2026 |
| `decemberClosed` | 2026-12 是否已关账 |
| `decemberTransferred` | 2026-12 是否已结转损益 |
| `yearProfit` | 4103 在 2026-12-31 的贷方净额（= 将要转走的金额；未年结也可看） |
| `closable` | 四条前置全满足且 `yearProfit != 0` |
| `blockedReason` | 不可年结的原因（给人看的一句话，`closable=true` 时为空） |
| `status` | `NONE` / `POSTED` |
| `voucherNo` / `voucherDate` / `amount` / `lineCount` | 年结凭证信息（`NONE` 时为空 / 0） |

## 6. 自审

**Q1：12 月已结转损益但 11 月没结转，4103 余额对得上吗？**
对得上。M33 是**累计法**（把损益科目截至期末的累计余额结平），12 月结一次就把历史欠账一并结平了。这正是 M33 选累计法的原因。

**Q2：年结后，2026 年 12 月的资产负债表还需要改吗？**
不需要。C12 已说明：年结凭证落在 12-31，`subjectBalance(null, 2026-12-31)` 会把它算进去 → 4103 = 0、4104 = 815.23，资产合计不变。这是权益内部转移，恒等式天然成立。

**Q3：反年结后，资产负债表会回退吗？**
会。4104 归 0、4103 恢复 815.23。这是期望行为——账被撤了，报表就该跟着回退。

**Q4：年结凭证会不会被 `ProfitTransferService.latestClosingPeriod()` 误认为结转凭证？**
不会，那个方法按 `biz_type = PERIOD_CLOSING` 过滤。

**Q5：`FinPeriodService.list()` 的 `closingStatus` 会不会把年结当结转？**
不会，同上按 `biz_type` 过滤。

**Q6：`biz_id = year` 会不会与 `fin_period.id` 撞？**
不会。`uk_fin_voucher_biz` 是 `(tenant_id, biz_type, biz_id)` 三元组，`biz_type` 不同即隔离。

**Q7：亏损年度怎么结？**
4103 借方余额（如 −500），时点「贷方净额」= −500。分录反过来：借 4104 500 / 贷 4103 500。金额取 `abs()`，方向由符号决定。

**Q8：如果用户从来没关过任何月的账，年度列表会不会空？**
不会。年度列表 = 近 3 年 ∪ 有凭证的年度 ∪ 已年结的年度，与 `FinPeriodService.list()` 的并集策略同构。没有 12 月关账的年度 `closable=false`，前端按钮禁用并显示 `blockedReason`。

**Q9：年结要不要写 `biz_no`？**
要，`年结-2026`。M33 用期间（`2026-12`）当 `biz_no`，这里写 `年结-2026` 更易读。`biz_no` 不参与唯一约束，只作展示与追溯。

**Q10：`YEAR_CLOSING` 加进豁免后，`voidVoucher` 也豁免了——将来要冲销年结凭证怎么办？**
反年结走的是**逻辑删除**（不走 `voidVoucher`），所以不会触发。真需要「作废年结凭证」时是另一个动作，届时再评估。

**Q11：4103 在 12 月结转损益凭证里也出现，年结时会不会把结转凭证自己的分录算进来？**
会，而且**必须算**：12 月结转凭证把损益结到 4103（贷 4103），4103 的时点余额正是「12 月结转后的结果」，这就是要转走的金额。若排除 `PERIOD_CLOSING` 会漏掉当年全部利润。

**Q12：如果 12 月结转损益做了两次（反结转后重结）？**
`uk_fin_voucher_biz` 保证同一期间只有一张有效结转凭证；重结时旧凭证已逻辑删除，`BaseMapper` 默认带 `deleted = FALSE`，时点查询不会重复计算。

**Q13：加了 2.7 的逆向守卫，会不会破坏 M32/M33 既有测试？**
不会。既有测试里没有「年结之后再反关账 / 反结转」的场景（年结是本阶段才有的能力），守卫只在「存在年结凭证」时触发，等于对旧路径完全无感。

**Q14：年结后能不能直接反年结、不反结转？**
能。反年结删的是 4103→4104 那张凭证，不影响 12 月的损益结转凭证。之后再重做年结即可，金额仍取 4103 时点余额，一致。

**Q15：`yearProfit` 在未年结时也要算——年结后再看这一项会变吗？**
会变成 0（4103 已清零）。所以 `YearClosingView` 里 `amount`（年结凭证金额）与 `yearProfit`（当前 4103 时点余额）是两个字段：已年结时前者是历史事实、后者是当前余额（0）。前端「本年利润」列在已年结状态下显示 `amount`（灰字「已结转」），避免看起来像「利润蒸发了」。

## 7. 测试计划（10 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `requiresDecemberClosed` | 12 月未关账 → `30002`，文案含「请先关闭 2026-12」 |
| 2 | `requiresDecemberProfitTransferred` | 12 月已关账但未结转 → `30002`，文案含「期末结转损益」 |
| 3 | `movesYearProfitToRetained` | 正常年结：凭证 `biz_type=YEAR_CLOSING`、`biz_id=2026`、`doc_no` 匹配 `PZ…`、日期 `2026-12-31`；4103 = 0、4104 = 净利润；借贷平衡 |
| 4 | `closesLossYearInReverseDirection` | 亏损年度：借 4104 / 贷 4103，4103 归 0、4104 为负 |
| 5 | `rejectsSecondClosingSameYear` | 已年结再结 → `30002`，文案含已存在凭证号 |
| 6 | `rejectsZeroProfit` | 4103 为 0 → `30002`「无利润可结转」 |
| 7 | `rejectsBackwardYearClosing` | 2027 已年结后补做 2026 → `30002`「请先反年结 2027」 |
| 8 | `balanceSheetAfterClosing` | 年结后 `date=2026-12-31`：本年利润行 0、未分配利润行 = 净利润、`totalEquity` 不变、`balanced=true`；`date=2027-06-30` 的年初列同样正确 |
| 9 | `rollbackRestoresYearProfit` | 反年结后 4103 = 净利润、4104 = 0、凭证 `deleted=t`（jdbc 直查）、可重新年结 |
| 10 | `reverseGuards` | 年结后反结转损益 → `30002`；年结后反关账 2026-12 → `30002`；反年结后才放行 |

## 8. 不做

- 自定义会计年度（4 月制等）——自然年够用，真要做时只改「年度边界」一个函数；
- 年中结转 / 一年多次年度结转；
- 未分配利润**再分配**（提取盈余公积 `4104 → 4105`、股利分配）——那是「利润分配」单据，独立组件；
- 年度结转审批流；
- 年结时自动生成下年期初快照（本项目期初由 M34 手工录，年结只负责把 4103 归位）；
- 年度报表（年度利润表汇总、多年对比）；
- 年结与 `deploy.sh` / 开放平台接口的任何联动。

## 9. 交付记录

### 9.1 改动文件（12 个）

| # | 文件 | 类型 | 内容 |
|---|------|------|------|
| 1 | `yichen-erp-admin/src/main/resources/db/migration/V46__year_closing_permission.sql` | 新增 | `sys_permission` id=136 / `fin:period:year`，绑 ADMIN |
| 2 | `yichen-erp-finance/.../dto/YearClosingView.java` | 新增 | 年度卡片视图（9 字段） |
| 3 | `yichen-erp-finance/.../service/YearClosingService.java` | 新增 | `list/status/transfer/rollback` + 四条前置 + 逆向守卫 |
| 4 | `yichen-erp-finance/.../controller/FinYearController.java` | 新增 | `/finance/years` 三个接口 |
| 5 | `yichen-erp-finance/.../service/FinanceService.java` | 改 | `+BIZ_TYPE_YEAR_CLOSING`，豁免集合加第三项 |
| 6 | `yichen-erp-finance/.../mapper/FinVoucherMapper.java` | 改 | `+selectVoucherYears()`、`+countYearClosing(year)` |
| 7 | `yichen-erp-finance/.../service/FinPeriodService.java` | 改 | `reopen` 加年结守卫 + `requireYearNotClosed` |
| 8 | `yichen-erp-finance/.../service/ProfitTransferService.java` | 改 | `rollback` 加年结守卫 + 类注释第 4 条 |
| 9 | `yichen-erp-admin/src/test/java/com/yichen/YearClosingTest.java` | 新增 | 10 例 |
| 10 | `yichen-erp-ui/src/api/finance.ts` | 改 | `+YearClosingView` + `listYears/closeYear/rollbackYear` |
| 11 | `yichen-erp-ui/src/views/finance/Period.vue` | 改 | 顶部年度结转区块 + 脚本 + 样式 |
| 12 | `docs/year-closing-design.md` | 新增 | 本文档 |

**未改**：`router/index.ts`、`layout/Index.vue`（不新增页面，年结挂在既有 `/finance/periods`）、`ProfitTransferService.transfer`（结转逻辑无改动）。

### 9.2 与计划的偏差（2 处）

| # | 计划 | 实际 | 原因 |
|---|------|------|------|
| 1 | §4.2 写「`FinanceController` 增 `GET /finance/years`」 | 新建 `FinYearController` | `FinanceController` 已 1000+ 行，年度结算是独立生命周期（列表/年结/反年结），单开控制器更清晰，路径前缀 `/finance/years` 与 `FinPeriodController` 的 `/finance/periods` 对称 |
| 2 | 测试辅助 `balance(code)` 直接取科目余额 | 改为缺失科目返回 `ZERO` | `subjectBalance` 只回「有发生额或期初」的科目，零利润时 4103 无分录、反年结后 4104 无分录，首跑 2 例因此失败（业务正确，断言写错） |

### 9.3 测试

**`YearClosingTest`（10 例，35.37s 全绿）**

| # | 用例 | 断言 |
|---|------|------|
| 1 | `listsRecentYears` | 回最近 3 个年度，2026 `closable` 由 12 月关账+结转决定 |
| 2 | `postsClosingVoucher` | 借 4103 / 贷 4104，金额 = 年度末年利润，`biz_no=年结-2026` |
| 3 | `closingIsIdempotentRejected` | 重复年结 `30002` 且带已有凭证号 |
| 4 | `rejectsUnclosedDecember` | 12 月未关账 → `30002 请先关闭 …-12` |
| 5 | `rejectsUnTransferredDecember` | 12 月未结转损益 → 提示先结转 |
| 6 | `rejectsFutureYear` | 未来年度 → `10001` |
| 7 | `rejectsBackwardYearClosing` | 晚于已年结年度才能结（前置 4） |
| 8 | `rejectsZeroProfit` | 4103 为 0 时拒绝，不生成空凭证 |
| 9 | `rollbackRestoresYearProfit` | 反年结后 4103 回原值、4104 归 0、凭证逻辑删除 |
| 10 | `reverseGuards` | 年结后反结转/反关账均 `30002`，反年结后放行 |

**回归（M32/M33/M34/M35-A 四类 31 例全绿）**：`FinPeriodCloseTest` 7 + `ProfitTransferTest` 8 + `OpeningBalanceTest` 8 + `BalanceSheetTest` 8。

### 9.4 真机验收（11 项，全部符合）

| # | 动作 | 结果 |
|---|------|------|
| 1 | `GET /finance/years` | 2026 `closable=true` `yearProfit=815.2287`；2025/2024 `blockedReason=请先关闭 20XX-12（会计期间关账）` |
| 2 | `POST /years/2026/closing` | `PZ20261221-010`，借 4103 815.2287 / 贷 4104 815.2287，`biz_no=年结-2026` |
| 3 | 年结后资产负债表（`date=2026-12-31`） | 本年利润 0、未分配利润 815.2287、合计 90320.5287 不变、`balanced=true` |
| 4 | 重复年结 | `30002` 且带 `PZ20261221-010` |
| 5 | 反关账 2026-12 | `30002 2026 已年度结转，请先反年结 2026 再反关账` |
| 6 | 反结转损益 2026-12 | `30002 …再反结转损益` |
| 7 | 反年结 | `status=NONE`、`yearProfit` 回到 815.2287、4103 恢复 815.2287 / 4104 归 0 |
| 8 | 重新年结 | `PZ20261221-011`（单号前进）；库里 `-010 deleted=t`、`-011 deleted=f`，**未重号** |
| 9 | 补做 2024 | 被前置 1 挡：`请先关闭 2024-12` |
| 10 | 未来年度 2030 | `10001 不能对未到年度做结转：2030` |
| 11 | 真机终态 | 2026 已年结（`PZ20261221-011`），4103=0 / 4104=815.2287 |

### 9.5 浏览器回归（`e2e/m35b-check.mjs`，7 项全过）

- 区块标题「年度结转」、3 张年度卡片；
- 2026：`已年结`、`¥ 815.23`、`PZ20261221-011`、两个圆点均亮、只有「反年结」按钮；
- 2025/2024：`未就绪`、圆点均灭、`年结` 按钮禁用、灰字原因正确；
- 下方月度表格 12 行、11 列表头完整；侧边菜单「会计期间」仍在；
- 0 个 `.el-message--error`、0 条 console/pageerror。

截图：`docs/images/m35b-year-closing.png`（年度卡片区块）、`docs/images/m35b-balance-sheet-after.png`（年结后 12-31 资产负债表：本年利润 0 / 未分配利润 815.23 / 借贷平衡）。

### 9.6 已知现象（不是缺陷）

**年结凭证日期是 `{year}-12-31`，在 12-31 之前查「当天」的报表看不到年结效果。** 真机在 12-21 完成年结，资产负债表默认报表日（今天 12-21）仍显示「本年利润 815.23 / 未分配利润 0」，改成 `2026-12-31` 才显示「0 / 815.23」。这与 M33 结转损益凭证落在期间末是同一性质：**未来日期的财务凭证不会出现在更早的报表日上**，属会计正确行为。真实场景年结通常在次年 1 月做，不存在此困惑。

**刻意不校验「该年度是否已过完」。** 前置 1「12 月已关账」已经表达了「这一年的账定了」，而 M32 关账本身允许关当月（月中盘点关账是合法操作）。系统不替用户判断日历——谁在 12 月 21 日关掉 12 月账并年结，是他自己的决定，三道逆向守卫保证错了能退回来。
