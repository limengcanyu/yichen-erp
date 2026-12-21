# M33 期末结转损益（损益科目结平 → 本年利润 4103）

> 对标：用友/金蝶「期末损益结转」（转账生成：本年利润）、SAP 「损益科目按期间结平 + 保留盈余」的简化版、Odoo 无此动作（其利润表直接按发生额算）。
> 本文只做「把损益科目余额转到本年利润」，不做「本年利润 → 未分配利润」的年末结转，也不做期初余额。

## 1. 现状（先讲事实）

- `fin_account` 现在 6 个科目（真库实测）：1122 应收 / 1405 库存 / 2202 应付 / 5001 生产成本差异 / 6001 主营业务收入 / 6401 主营业务成本。**没有 4103 本年利润**，`category` 枚举只有 `ASSET/LIABILITY/INCOME/EXPENSE`，**没有 `EQUITY`**。
- 利润表 `ArapService.profitReport(from,to)` 直接扫区间内 `POSTED` 凭证行：`6001` 取「贷 − 借」当收入、`6401` 取「借 − 贷」当成本。**它不知道「结转」这回事**。
- `subjectBalance(from,to)` 按区间统计每个科目的借贷发生额与差额，是「区间发生额表」，**不是「期初 + 本期」的余额表**——系统里没有期初余额概念。
- M32 已有关账（`fin_period`）与记账准入（`FinanceService.post` 对已关期间抛 `30004`）。

**这套现状决定了 M33 的形状**：没有期初余额，所以「结转」只能是「把截至期末的累计余额结平」；而结平必然要往**已关账的期间**写凭证，所以必须给 `PERIOD_CLOSING` 开一个极窄的准入豁免——否则关账之后永远结不了账。

## 2. 方案取舍

| 方案 | 结论 |
|---|---|
| 结转额取「本期发生额」 | ❌ 没有期初余额体系，一旦历史某期漏结转，余额就永久留在损益科目上 |
| 结转额取「截至期末累计余额」 | ✅ 采用。每期都结转时它等于本期发生额，历史漏结转时它一次结清，重复结转时余额已是 0 自然无差额 |
| 每个损益科目出一张凭证 | ❌ 一次结账出 5 张凭证，台账噪音大 |
| 一张结转凭证承载所有损益科目 | ✅ 采用（用友/金蝶也是「一张转账凭证」） |
| 结转凭证也受关账准入 | ❌ 关账后永远结不了账 |
| `bizType=PERIOD_CLOSING` 走准入豁免 | ✅ 采用，豁免只认这一个 bizType，且系统**没有手工记账 HTTP 入口**，伪造不了 |
| 把结转做成「关账的一部分」 | ❌ 关账与结算是两个动作：关账后可能还要补账（反关），结转需要在账定下来之后再跑 |
| 年末「本年利润 → 未分配利润」 | ❌ 需要会计年度概念（现在只有自然月），单列后续 |

## 3. 口径（C1..C10）

- **C1 结转对象**：`category IN ('INCOME','EXPENSE')` 且 `status='ENABLED'` 的全部科目，取**截至该期间最后一天的累计余额**（`Σ借 − Σ贷`，只算 `POSTED` 凭证）。余额为 0 的科目不出分录。
- **C2 结转凭证**：`biz_type='PERIOD_CLOSING'`、`biz_id=fin_period.id`、`biz_no=PZ…`、`voucher_date=期间最后一天`。`uk_fin_voucher_biz(tenant_id,biz_type,biz_id)` 天然保证「一期一张」，不另建幂等表。
- **C3 分录方向**：科目累计余额在**贷方**（收入类）→ 借该科目、贷 4103；在**借方**（费用类）→ 借 4103、贷该科目。一张凭证里两类可以同时出现，借贷合计仍由 `post` 的平衡校验兜住。
- **C4 前置校验**：① 期间必须 `CLOSED`（`30002`「请先关账再结转损益」）；② 该期间已有未删除的 `PERIOD_CLOSING` 凭证时 `30002`「该期间已结转损益」；③ 全部损益科目累计余额都是 0 时 `30002`「该期间无损益可结转」，**不落空凭证**。
- **C5 关账准入豁免**：`FinanceService.post` 里 `requireOpen` 改为「`bizType != PERIOD_CLOSING` 才校验」，`voidVoucher` 同理。理由写在代码注释里：关账管的是业务不能再动，结转是关账之后的财务动作；豁免范围严格限定一个 bizType。
- **C6 利润表必须排除结转凭证**：`ArapService.profitReport` 加 `bizType != 'PERIOD_CLOSING'`。不排除的话，结转后 `6001` 被借平、`6401` 被贷平，收入/成本/毛利全部变 0——**这是本组件最容易被改坏的一条**，必须有测试锁住。
- **C7 科目余额表不排除结转凭证**：余额表看的是「真实凭证发生额」，结转凭证是真实凭证；两张报表口径不同是故意的。页面文案要说清。
- **C8 反结转 = 逻辑删除该期间的结转凭证与分录**（`deleted=true`），不是置 `VOID`。三条理由：① `uk_fin_voucher_biz` 是 `WHERE deleted = FALSE` 的部分索引，置 `VOID` 会让「重新结转」直接撞索引；② 结转凭证是期末计算产物（SAP 的结账程序重跑也是删旧建新），不是业务凭证，留在台账里挂一串已冲销记录只会污染列表；③ 逻辑删除后数据仍在库里，按 id 可追溯。只允许对 `CLOSED` 期间执行，且只允许反**最近一个已结转期间**（与 M32 反关账同一条思路）。
- **C9 结转不改变关账状态**，也不联动反关账。要改已结转期间的账，顺序是：反关账 → 反结转 → 改账 → 关账 → 再结转。
- **C10 新增科目 4103 本年利润**，`category='EQUITY'`（新增枚举值，前端 `CATEGORY` 映射补「所有者权益」）。`EQUITY` 不参与结转。4103 只承接结转额，不设期初。

## 4. 改动

**迁移 V43**
- `fin_account` 插 `4103 本年利润 / EQUITY`（`WHERE NOT EXISTS code`）。
- 权限种子 `fin:period:closing`（BUTTON，parent=130 会计期间；id 查真库 max 后续号）。
- `fin_account.category` 是 `VARCHAR(20)`，加 `EQUITY` 不需要改列（无 CHECK 约束）。

**后端**
- `ProfitTransferService`（finance）：`transfer(period)`、`rollback(period)`、`status(period)`。
  - 取科目与累计余额：一次取 `fin_account`（INCOME/EXPENSE）+ 一条聚合 SQL（按 `subject_code` 汇总 `Σ借/Σ贷`，`voucher_date <= 期末`，排除 VOID）。
  - 组装 `VoucherPostRequest`（`bizType=PERIOD_CLOSING`、`bizId=periodRow.id`、`voucherDate=期末`）→ 走既有 `financeService.post`。
- `FinPeriodService.requireOpen` 调用点保持在 `FinanceService`；豁免判断放 `FinanceService`（不在 period 服务里，避免让期间服务反知 bizType 语义）。
- `FinPeriodMapper` 加：`selectClosingVoucher(period)`（按期间末日期 + bizType 查结转凭证状态）。
- `FinPeriodService.list` 每行加 `closingStatus`（`NONE` / `POSTED` / `VOID`）+ `closingVoucherNo`，一次查询批量回填（按期间末日期批查，避免 N+1）。
- `FinPeriodController` 加 `POST /{period}/closing`、`POST /{period}/closing/rollback`。
- `ArapService.profitReport`：排除 `PERIOD_CLOSING`；DTO 加 `yearProfit`（4103 截至 `to` 的贷方净额）。

**前端**
- `Period.vue`：加「结转状态」列（未结转 / 已结转 · 凭证号 / 已反结转），行操作加「结转损益」「反结转」（权限 `fin:period:closing`，只在已关账行出现）。
- `ProfitReport.vue`：加第 5 张卡「本年利润（4103）」，把底部说明从「非会计期间结转」改为「已排除损益结转凭证」。
- `SubjectBalance.vue`：说明补一句「含损益结转凭证」。

## 5. 自审

- **Q1 为什么结「累计余额」而不是「本期发生额」？** 没有期初余额体系。本期法遇到「11 月漏结转」就永久留残额，而累计法第一次跑就把历史结清；两者在「每期都结转」时结果相同，所以没有理由选更脆的那个。
- **Q2 往已关期间写凭证，会不会破坏 M32 的关账语义？** 会破坏「绝对不许写」的字面语义，所以豁免写死在一个 bizType 上，并写进注释与文档；业务侧（入库/出库/发票/重估/冲销）全部不豁免。且系统没有手工记账 HTTP 入口，外部无法构造 `PERIOD_CLOSING` 凭证。
- **Q3 结转后利润表怎么不变？** 靠 C6 排除。这是唯一能让「利润表」和「科目余额表」同时正确的做法；不排除就会出现「结转一次收入变 0」。
- **Q4 4103 需不需要期初/方向约定？** 不需要。它只在结转时被贷记（盈利）或借记（亏损），余额即本年累计利润。
- **Q5 为什么不顺手做「本年利润 → 未分配利润」？** 那是年末动作，要先有「会计年度」（当前只有自然月）与「未分配利润 4104」科目；一次做两个层级会让「这期到底结到哪」变模糊。
- **Q6 反结转为什么要限「最近一个」？** 与反关账同理：允许跳跃反结转会让「哪个期间已结平」无法从单条记录解释。
- **Q7 结转凭证在凭证页能不能手工冲销？** 能冲销（`voidVoucher` 已豁免关账准入），但**手工冲销不等于反结转**：冲销只会让凭证变 `VOID`，`uk_fin_voucher_biz` 仍占位，重新结转会撞索引。所以重跑结账必须走「反结转」接口（逻辑删除）。页面文案要把这点写清，避免用户在凭证页冲销后卡住。

## 6. 测试计划（`ProfitTransferTest`，8 例）

1. **结转生成正确分录**：造 6001 贷 1000、6401 借 600、5001 借 100 → 结转凭证 3 行：借 6001 1000 / 贷 6401 600 / 贷 5001 100 / 贷 4103 300；借贷合计 1000。
2. **4103 余额 = 净利**：结转后 `subjectBalance` 的 4103 余额 = 300（贷）。
3. **利润表不受结转影响**：同区间 `profitReport` 的 `revenue=1000`、`cost=600`、`yearProfit=300`（C6 锁死）。
4. **重复结转 30002**；**反结转后再结转成功**。
5. **未关账期间结转 30002**「请先关账」。
6. **无损益余额结转 30002**「无损益可结转」，且不产生凭证。
7. **反结转只允许最近一个已结转期间**：结 11 月、12 月后反 11 月 → 30002。
8. **结转后损益科目余额归零**：结转后 `subjectBalance` 中 6001/6401/5001 的余额都是 0（累计口径）。

## 7. 这次不做

- 年末「本年利润 → 未分配利润」结转、会计年度概念。
- 期初余额录入 / 期初建账。
- 费用类科目扩充（6601/6602/6603 等）——现在系统只产生 6001/6401/5001 三类损益，扩充科目属主数据配置，与结转解耦。
- 结转通知、批量结转多期、结转前自动关账。

## 8. 交付记录（2026-12-21）

**改动文件**

| 类型 | 文件 |
|---|---|
| 迁移 | `V43__profit_transfer.sql`：4103 本年利润（EQUITY）+ 权限 `fin:period:closing`(133)；补 `fin_account.category` 注释 |
| 新增 | `dto/ClosingView.java`、`service/ProfitTransferService.java` |
| 改 | `service/FinanceService.java`（`BIZ_TYPE_PERIOD_CLOSING` 常量 + `post`/`voidVoucher` 准入豁免）、`service/FinPeriodService.java`（`findByPeriod` 公开、新增 `requireClosed`、`list()` 回填结转状态）、`service/ArapService.java`（利润表排除结转凭证 + `yearProfit`）、`dto/PeriodView.java`（+`closingStatus`/`closingVoucherNo`）、`dto/ProfitReportRow.java`（+`yearProfit`）、`controller/FinPeriodController.java`（两个接口）、`mapper/FinVoucherMapper.java`（`selectMaxDocNoIncludeDeleted`） |
| 前端 | `api/finance.ts`（`ClosingView`/`transferProfit`/`rollbackClosing`、`FinPeriod.closingStatus`、`ProfitReport.yearProfit`）、`views/finance/Period.vue`（提示条合并 + 「结转损益」列 + 结转/反结转按钮 + 列宽重排）、`views/finance/ProfitReport.vue`（5 卡改 CSS grid + 说明改写）、`views/finance/SubjectBalance.vue`（`EQUITY` 中文名） |
| 测试 | `ProfitTransferTest`（8 例） |
| 文档 | 本文、`AGENTS.md`、`docs/progress-log.md`、`docs/images/m33-*.png` |

**测试**：`ProfitTransferTest` 8 例全绿；ERP 全量 249 例（241 + 8）`BUILD SUCCESS`。

**实现中修正的两处**

1. **反结转从「置 VOID」改成「逻辑删除」**：`uk_fin_voucher_biz` 是 `WHERE deleted = FALSE` 的部分唯一索引，VOID 会占位，重新结转直接撞索引。改逻辑删除后索引放行，且数据留库可追溯。同时 `voidVoucher` 仍允许冲销结转凭证（关账豁免），但页面文案明确「手工冲销 ≠ 反结转」。
2. **凭证号生成改为「含已删除行取 max」**（`FinVoucherMapper.selectMaxDocNoIncludeDeleted`）：反结转账逻辑删除后，常规 max 会回退到被删那张，导致新凭证与已删凭证重号（部分唯一索引不报错，但审计上出现两个同名 PZ 号）。这是 AGENTS.md 已记录的同类坑在 finance 侧的第一次踩到。

**真机验收（2026-12，10 项全过）**

| # | 项 | 结果 |
|---|---|---|
| 1 | V43 迁移 | `fin_account` 新增 4103/EQUITY，`sys_permission` 新增 133 |
| 2 | 结转前损益余额 | 6001 贷 1560、6401 借 737.3713、5001 借 7.4 → 净利 815.2287 |
| 3 | 关账 2026-12 后结转 | 生成 PZ…-002，4 条分录，借=贷=1560 |
| 4 | 分录方向 | 借 6001 1560 / 贷 6401 737.3713 / 贷 5001 7.4 / 贷 4103 815.2287 |
| 5 | 余额表 | 4103 贷 815.2287；6001/6401/5001 全部归零 |
| 6 | 利润表 | 收入 1560、成本 737.3713、毛利 822.6287、毛利率 52.73%、本年利润 815.2287（**未被结转污染**） |
| 7 | 期间行 | 凭证数 40→41、借方合计 63813.7713→65373.7713、结转状态 POSTED + 凭证号 |
| 8 | 重复结转 / 未关账结转 | 均 30002，文案分别带凭证号与「请先关账」 |
| 9 | 反结转 | 状态回 NONE、凭证数回 40、4103 从余额表消失、损益余额复原 |
| 10 | 重新结转 | 新凭证号 PZ…-003（不重号）、金额与分录数不变 |

**浏览器回归（Playwright + Edge，0 页面错误）**：表头出现「结转损益」列 → 反结转后变橙色「未结转」+ 操作出现「结转」→ 重新结转变「已结转 PZ…-006」→ 利润表 5 张卡（本年利润 ¥815.23）→ 科目余额表 4103 类别显示「所有者权益」。过程中修掉一处表格总宽溢出（10 列压到 ~1200px，备注列不再被固定操作列遮挡）。
