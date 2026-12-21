# M34 期初余额录入（V44）

> 状态：设计待确认 → 实现 → 测试 → 验收
> 前置：M32 会计期间关账（V42）、M33 期末结转损益（V43）

## 1. 现状与缺口

M33 之后财务链条已经是「业务审核自动记账 → 关账 → 结转损益」，但整条链的起点是空的：

| 缺口 | 具体表现 |
|---|---|
| **没有期初余额** | 系统从「第一张业务单」开始记账。一家已经营多年的企业上线时，库存 60 万、应收 20 万、实收资本 100 万这些「上手前的数」无处安放。现在的做法只能是让用户自己拼一张业务单，既不合规也对不上账 |
| **科目余额表只有「区间发生额」** | `FinanceService.subjectBalance(from,to)` 只统计 `voucher_date` 落在区间内的分录，`balance = 本区间借 − 本区间贷`。查「2026-12」拿到的其实是「12 月净发生额」，不是「12 月末余额」——这不是标准余额表的形状 |
| **`4103 本年利润` 从 0 起算** | M33 结转把当年的净利滚进 4103，但 4103 本来应该还有一个「年初结转过来的上一年未分配利润」。现在它是纯 0 起点 |
| **可录科目太少** | `fin_account` 只有 6 个科目（1405 库存商品 / 1122 应收 / 2202 应付 / 6001 收入 / 6401 成本 / 5001 生产成本）+ M33 的 4103。没有现金、没有银行存款、没有实收资本，期初录入只能录库存与往来，功能形同虚设 |

## 2. 方案取舍

### 2.1 期初余额落在哪里

| 方案 | 做法 | 评价 |
|---|---|---|
| A. 新建 `fin_opening_balance` 表 | 科目 + 借方 + 贷方 + 期初日期 | 报表要单独查这张表再合并，**利润表、余额表、结转、成本重估每一处都要记得带上它**，漏一处就少一块余额；而且「凭证是唯一真值」这条原则被打破，两套账早晚对不上 |
| B. **复用 `fin_voucher`，`biz_type='OPENING'`** | 期初就是一张 N 条分录的普通凭证 | 所有既有逻辑（余额统计、贷方净额、关账校验、结转取余额）**不改一行就自动包含期初**；不建表；防重复直接用现成的 `uk_fin_voucher_biz` |
| C. 在 `fin_account` 加初值列 | `opening_debit` / `opening_credit` | 只能录「科目级初值」，录一次就永久固定，改不动、查不到、无凭证可追溯；且无法表达「哪个日期之前」 |

**选 B。** 理由与 M33 一致：本项目的财务真值只有一个——`fin_voucher`。任何「余额」都必须是凭证算出来的，否则报表之间一定会出现无法解释的差额。

### 2.2 期初日期怎么定

用户填的不是日期，是**启用期间**（`yyyy-MM`），后端算 `期初日期 = 该期间首日 − 1 天`：

- 用户填「2026-12 启用」→ 期初凭证日期 = `2026-11-30`。
- 查 2026-12 的余额表时，期初凭证落在区间外 → 自然被算进「期初余额」列，而不是「本期发生额」。
- 如果让用户直接填日期，十有八九会填成「2026-12-01」，那一笔就混进 12 月发生额，期初列永远是 0——这是用友/金蝶都踩过的经典坑，本设计从入口就堵掉。

## 3. 口径决策

**C1 期初 = 一张 `biz_type='OPENING'`、`biz_id=0`、`biz_no='期初-{period}'` 的 POSTED 凭证。**
`biz_id=0` 是一个「账套级」哨兵（不是业务单 id），配合 `uk_fin_voucher_biz (tenant_id,biz_type,biz_id) WHERE deleted=FALSE` 天然保证「一期账套只有一张期初」。`biz_id` 是 `NOT NULL`，用 0 而不是 null。

**C2 期初日期 = 启用期间首日 − 1 天，由后端算，前端不可直接传日期。**
额外校验：启用期间不能是未来月份（`> 本月` 报 10001）。允许等于本月（「本月启用」= 期初日期为上月最后一天）。

**C3 只允许资产 / 负债 / 所有者权益类科目，禁止损益类（INCOME / EXPENSE）。**
两个理由：① 会计上期初的损益类余额必然为 0（上一年已经结转完），能录就是错账；② **这一条同时让利润表免于被污染**——`ArapService.profitReport` 按 6001/6401 算收入成本，期初里根本不可能出现这两个科目，不需要给它再加排除条件。报错文案要写「损益类科目不允许录入期初余额（上一年度已结转）：6001 主营业务收入」。

**C4 一行只能填一边，同一科目不得重复。**
借、贷同时有值或同时为 0 → 10001；同一科目出现两行 → 10001（提示合并成一行净额）。
C4 与 `FinanceService.post` 已有的「每条分录借或贷有且仅有一个正数」是同一条约束，但**要在 service 层先校验并给中文文案**——`post` 报的是「每条分录的借方或贷方必须有且仅有一个正数金额」，用户看不懂这是期初录入的哪一行。

**C5 借贷合计必须相等，不等直接拦在录入层。**
复用 `ErrorCode.VOUCHER_NOT_BALANCE`（30003），文案带差额：「期初余额借贷不平衡：借方 1000.0000 / 贷方 800.0000，差额 200.0000」。`post` 里还会再校验一遍（同一口径，双保险，不冲突）。

**C6 `OPENING` 是第二个「不检查期间是否关账」的 bizType。**
期初日期通常是「上月末」，那一个月很可能已经关账（甚至本来就是关账状态下才来补期初）。所以 `FinanceService.post` / `voidVoucher` 的豁免从「`BIZ_TYPE_PERIOD_CLOSING` 单个判断」改成「**豁免白名单**：`PERIOD_CLOSING`、`OPENING`」。**白名单必须是常量集合而不是 `if` 套 `if`**，第三个例外出现时只改一处。

**C7 重建 = 逻辑删除旧凭证 + 旧分录，再新建。**
沿用 M33 的教训：不置 VOID（VOID 会占住 `uk_fin_voucher_biz` 的部分唯一索引，重录直接撞索引）。分录也必须一起逻辑删除，否则余额统计会把已删凭证的分录算进去（余额统计是先查凭证再按 `voucher_id in` 查分录，凭证删了分录就取不到——但留垃圾行会让「按凭证 id 反查分录」的对账脚本出错，一并删干净）。
凭证号走 `selectMaxDocNoIncludeDeleted`（M33 已改），重建后 PZ 号递增不重号。

**C8 科目余额表改成标准三段式。**
- `openingBalance`（期初余额，`voucher_date < from` 的累计，按科目方向）——**新增字段**
- `debitTotal` / `creditTotal`（本期借方/贷方发生额）——语义不变
- `balance`（**期末余额** = 期初 ± 本期净额）——**语义变更**（原来是「本期净额」）

方向统一走 `debitSide = ASSET || EXPENSE`（EQUITY 天然走贷方，M33 已确认）。`from = null` 时**期初一律返回 0**（没有起点就没有期初），此时期末余额 = 输入区间内的净额。
行集合从「本期有发生额的科目」扩成「期初有余额 **或** 本期有发生额的科目」——只有期初没有本期发生的科目必须出现在表里，否则期初列的数据没有行可放。

**C9 期初凭证不参与「本期发生额」，但参与「期初余额」和「4103 截至期末净额」。**
`ProfitReportRow.yearProfit` 取的是 `subjectNetCredit("4103", to)`（截至 to 的累计），期初录了 4103 贷方 5 万，它就会含这 5 万——**这是正确语义**（年初结转过来的利润本来就该在当前年度利润里滚着）。文档与页面提示都要写清：本年利润 = 4103 截至期末余额，不是「本期净利」。

**C10 期初之后已经有凭证时，只提示不拦。**
`GET /finance/opening` 返回 `laterVoucherCount`（期初日期之后、非 OPENING 的凭证数）。页面显示「期初日期之后已有 N 张凭证，改期初会改变这些月份的余额起点，但不会改动任何已有凭证」。允许改，因为用户可能就是要修正上线的期初数。

**C11 权限两档。**
`fin:opening`（菜单 / 查看，id=134，parent=100）、`fin:opening:write`（录入与重建，id=135，parent=134）。期初影响所有报表，写权限不与「会计期间」共用。

**C12 V44 顺带补两个最常用资产科目。**
`1001 库存现金`（id=8）、`1002 银行存款`（id=9），都是 ASSET，`ENABLED`。没有任何代码引用这两个科目码（自动记账的科目是写死的 1405/2202/1122/6001/6401），**加它们零风险**；不加则期初只能录「库存商品 + 应收 + 应付」，连现金都没有，功能没法演示也没法用。
`INSERT ... WHERE NOT EXISTS (id / code)` 兜重复执行，id 先查真库 max（现为 7）。

## 4. 改动清单

### 4.1 迁移 V44

`V44__opening_balance.sql`：
- `fin_account` 插 `id=8/1001/库存现金/ASSET`、`id=9/1002/银行存款/ASSET`
- `sys_permission` 插 `134/100/期初余额/fin:opening/MENU`、`135/134/录入期初/fin:opening:write/BUTTON`
- `sys_role_permission` 给 ADMIN(role_id=1) 绑这两个权限
- **不建表、不改表结构**

### 4.2 后端（yichen-erp-finance）

| 文件 | 改动 |
|---|---|
| `dto/OpeningBalanceRequest.java` | 新增：`period`（yyyy-MM）、`List<Line> lines`（`subjectCode` / `debitAmount` / `creditAmount`） |
| `dto/OpeningBalanceView.java` | 新增：`exists` / `period` / `voucherDate` / `voucherNo` / `totalAmount` / `lineCount` / `laterVoucherCount` / `lines[]`（科目码、名称、类别、借、贷） |
| `service/OpeningBalanceService.java` | 新增：`view()`、`save(req)`（校验 C3/C4/C5 → 删旧 → `financeService.post`）、`openingDateOf(period)` |
| `service/FinanceService.java` | ① 新增 `BIZ_TYPE_OPENING = "OPENING"`；② 两处豁免改成 `PERIOD_CLOSING_EXEMPT = Set.of(PERIOD_CLOSING, OPENING)` 判断；③ `subjectBalance` 加期初余额与行集合扩展 |
| `dto/SubjectBalanceRow.java` | 新增 `openingBalance`，`balance` 注释改为「期末余额 = 期初 ± 本期净额」 |
| `controller/FinanceController.java` | 新增 `GET /finance/opening`、`POST /finance/opening` |

`OpeningBalanceService.save` 的顺序固定：
1. 校验 `period` 格式与「非未来月份」；
2. 查科目（存在、ENABLED、非 INCOME/EXPENSE）、逐行校验 C4、合计校验 C5；
3. 查已有 OPENING 凭证 → 有则 `lineMapper.delete(按 voucherId)` + `voucherMapper.deleteById`；
4. 组装 `VoucherPostRequest`（`bizType=OPENING`、`bizId=0`、`bizNo=期初-{period}`、`voucherDate=期初日期`、`remark=期初余额（{period} 启用）`）→ `financeService.post`；
5. 返回 `view()`。

**步骤 3 必须在事务里且必须放在 post 之前**：反过来的话新凭证先插进去，旧凭证才删，中间那一刻索引里有两行（其实索引是 deleted=FALSE，旧行还没删干净时会撞），顺序错了就是 `DuplicateKeyException`。

### 4.3 前端（yichen-erp-ui）

| 文件 | 改动 |
|---|---|
| `api/finance.ts` | 新增 `OpeningBalance` / `OpeningLine` / `OpeningPayload` 类型与 `getOpening()` / `saveOpening()`；`SubjectBalanceRow` 加 `openingBalance` |
| `views/finance/Opening.vue` | 新增页面（约 220 行）：未录入态 = 启用期间选择 + 科目表格（借方/贷方两列 `el-input-number`）+ 底部合计与差额提示 + 「保存期初」；已录入态 = 只读表格 + 「重建期初」（点击切到编辑态并回填） |
| `views/finance/SubjectBalance.vue` | 加「期初余额」列；「余额」列改名为「期末余额」；提示语补「期初余额 = 查询起始日之前的累计，由期初录入写入」 |
| `router/index.ts` | 新增 `finance/opening`（`meta.permission='fin:opening'`，title「期初余额」） |

`Opening.vue` 的两处细节（都是前几轮踩过的）：
- **表格总宽必须先算**：科目码 110 / 名称 160 / 类别 100 / 借方 150 / 贷方 150 / 说明 160 ≈ 830，留足余量，不要再出现「被操作列遮挡」。
- 差额提示用 `el-alert`（type 随差额变化：`success` 平衡 / `error` 不平衡），不用 `ElMessage`——输入过程中每敲一次都弹消息会疯。

### 4.4 测试（yichen-erp-admin/src/test/java/com/yichen/OpeningBalanceTest.java）

10 例，见 §6。

## 5. 自审

**Q1 期初凭证会不会被 M33 的结转「再结一次」？**
不会。`ProfitTransferService.transfer` 只取 `category IN (INCOME,EXPENSE)` 的科目余额，期初凭证里禁掉了损益类；4103 是 EQUITY，不进结转范围。反过来，期初录了 4103（年初未分配利润），结转会在这个基础上继续累加——语义正确。

**Q2 期初凭证会不会被 `profitReport` 算成收入？**
不会。`profitReport` 只看 6001/6401，C3 禁止期初录这两科。**这一条有测试兜（第 9 例）**，因为它是「靠约束而不是靠代码过滤」的间接保证，一旦哪天放宽 C3 就会静默污染报表，必须钉住。

**Q3 余额表的语义改了（`balance` 从本期净额变期末余额），会不会影响别的调用方？**
全项目只有 `FinanceController.subjectBalance` 一个调用方，`ProfitTransferService` 用的是自己的 `netDebitBySubject`，`ArapService` 用的是 `subjectNetCredit`。已 grep 确认无其他消费方。前端只有一个页面，列名一改即对齐。

**Q4 改了 `subjectBalance` 的行集合（期初有余额的科目也要出行），会不会让 M33 的断言「反结转后 4103 不出现在余额表」失效？**
不会。4103 的期初余额是 0（测试库里没有期初凭证），反结转后本期无发生额 → 两个条件都不满足 → 不出现。但**这条断言现在依赖「测试库没有期初」，别的测试类若造了期初就会串**——所以 `OpeningBalanceTest` 必须在 `@BeforeEach` 里清掉 OPENING 凭证（或使用独立 bizType 哨兵），不能污染 KEEP 清单之外的共享数据。

**Q5 期初日期落在「已关账期间」，`requireOpen` 放行后会不会让关账形同虚设？**
不会。豁免只认 `OPENING` 这一个 bizType，而 `OPENING` 凭证只能由 `OpeningBalanceService.save` 生成（`bizId=0` 固定），没有手工记账 HTTP 入口，外部构造不出。这一点与 M33 的 `PERIOD_CLOSING` 同构。

**Q6 两张「账套级」凭证（OPENING 与未来的年末结转）会不会撞 `biz_id`？**
现在不会：`biz_type` 不同，索引是 `(tenant_id, biz_type, biz_id)` 三元组。将来做「年末利润→未分配利润」时用 `YEAR_CLOSING` + `biz_id=年份` 即可，不需要改索引。

**Q7 用户先做了 3 个月业务，再回来录期初，会不会把已出的报表改坏？**
会改——余额起点变了，所有报表的数都变。这是**用户明确的意图**（修正上线期初）。页面必须把 `laterVoucherCount` 显式摆出来（「期初日期之后已有 N 张凭证」），让人知道自己在改什么；不做静默修改。

**Q8 期初录入允许「全部为 0」吗？**
不允许（10001「期初余额不能全为 0，请至少录入一个科目」）。全 0 的凭证没有任何会计意义，只会让余额表多出一行噪音；用户想清空期初应该用「重建」而不是录一张全 0 的。

**Q9 期初余额要不要支持「数量」维度（库存 1000 件 × 60 元）？**
不做。本项目的库存金额由 `inv_stock` 移动加权算出，期初库存的正确做法是「录一张库存期初单」而不是在财务录金额——那是库存模块的事，混在财务期初里会出现两边数量对不上。本期只做金额（见 §7）。

## 6. 测试计划（10 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 录 4 个科目、借贷各 100 万 | 生成 1 张 OPENING 凭证、4 条分录、`bizId=0`、`voucherDate = 期间首日-1` |
| 2 | 借贷不等 | `30003`，文案含差额；库中 0 张 OPENING 凭证 |
| 3 | 录 6001（损益类） | `10001`，文案点名科目 |
| 4 | 同一科目借、贷同时填 | `10001` |
| 5 | 同一科目出现两行 | `10001` |
| 6 | 全部为 0 | `10001` |
| 7 | 重复保存（期初后再次保存） | 旧凭证逻辑删除、新凭证号更大、库里只有 1 张有效 OPENING |
| 8 | 余额表三段式 | 期初 1000 / 本期借 200 贷 50 → 期末 1150（资产）；`openingBalance` 与手算一致 |
| 9 | 期初不影响利润表 | 录完期初后 `profitReport` 的 revenue/cost 与录入前完全一致 |
| 10 | 期初期间已关账时仍可录入 | 先关账 2026-11 → 录 2026-12 启用（期初日 2026-11-30）→ 成功；且该凭证不能被 `voidVoucher` 以外的方式改动 |

## 7. 不做

- **期初库存数量/批次**（应走库存期初单，单列组件）
- **期初往来明细**（应收/应付按客户/供应商对账龄，需要期初单据而不是科目总额）
- **会计年度 / 年末 4103 → 未分配利润**（需先有 4104 与年度概念，M35 候选）
- **科目表体系化扩充**（只补 1001/1002；完整科目表 + 辅助核算单列）
- **多账套 / 多币种期初**
- **期初录入的审批流**（`OPENING` 不进 M30 的 8 类单据）

## 8. 交付记录

**交付时间**：2026-12-21（M34） · **迁移** V44 · **测试** 8 例（全仓 39 类 257 例）· **页面** 新增「期初余额」（财务 → 第 8 项）

### 8.1 实际改动文件

| 文件 | 类型 | 说明 |
|---|---|---|
| `db/migration/V44__opening_balance.sql` | 新增 | 1001/1002 科目（id 8/9）、权限 134/135、ADMIN 绑定 |
| `finance/dto/OpeningBalanceRequest.java` | 新增 | `period` + `lines[{subjectCode, debitAmount, creditAmount}]` |
| `finance/dto/OpeningBalanceView.java` | 新增 | `exists/period/voucherDate/voucherNo/totalAmount/lineCount/laterVoucherCount/lines[]` |
| `finance/service/OpeningBalanceService.java` | 新增 | `view` / `save` / `selectableSubjects` / `openingDateOf` / `validateLines` |
| `finance/service/FinanceService.java` | 改 | `BIZ_TYPE_OPENING`、`PERIOD_CLOSED_EXEMPT` 集合、`IN_CHUNK`、`subjectBalance` 三段式 + `accumulate` |
| `finance/dto/SubjectBalanceRow.java` | 改 | 新增 `openingBalance`，`balance` 注释改「期末余额」 |
| `finance/controller/FinanceController.java` | 改 | `GET /finance/opening`、`GET /finance/opening/subjects`、`POST /finance/opening` |
| `test/java/com/yichen/OpeningBalanceTest.java` | 新增 | 8 例 |
| `ui/src/api/finance.ts` | 改 | `SubjectBalanceRow.openingBalance`、`OpeningLine/OpeningBalance/OpeningSubject`、三个接口封装 |
| `ui/src/views/finance/Opening.vue` | 新增 | 未录入 = 编辑器；已录入 = 摘要 + 只读表 + 「重建期初」 |
| `ui/src/views/finance/SubjectBalance.vue` | 改 | 加「期初余额」列、「余额」→「期末余额」 |
| `ui/src/router/index.ts` | 改 | `finance/opening` 路由；余额表 desc 改为「期初余额、本期发生额与期末余额」 |
| `ui/src/views/layout/Index.vue` | 改 | 侧边菜单财务分组补「期初余额」 |

**与 §4 计划的偏差（3 处，均已处理）**：
1. **计划漏了侧边菜单**：菜单不是从 `sys_permission` 生成的，而是 `layout/Index.vue` 里硬编码的 `menus` 数组。只加路由不加菜单，页面能直接访问但侧边栏看不到（浏览器回归第一轮就是这样发现的）。
2. **测试 10 条计划 → 8 个方法**：计划第 4/5/6 条（借双填 / 同科目重复 / 全 0）合并进 `lineLevelValidation` 一个方法内三段断言，断言口径未减。
3. **多了一个 `GET /finance/opening/subjects`**：前端科目下拉需要「可选科目 + 已用标记」，不返回已禁用与损益类科目，比前端自己过滤更可靠（也让「为什么 6001 不在列表里」有唯一答案）。

### 8.2 测试（8 例，全绿）

| 用例 | 断言 |
|---|---|
| `saveProducesOpeningVoucher` | 1 张 OPENING、4 条分录、`bizId=0`、`voucherDate=期间首日-1` |
| `unbalancedRejected` | `30003`，文案含差额；库中 0 张 OPENING |
| `profitAndLossSubjectRejected` | `10001`，文案点名 6001 |
| `lineLevelValidation` | 借双填 / 同科目两行 / 全 0 三句文案 |
| `resaveRebuilds` | 旧凭证 + 旧分录逻辑删除、新号更大、库里 1 张有效 |
| `subjectBalanceThreeSections` | 期初 1000 + 借 200 − 贷 50 = 期末 1150 |
| `openingDoesNotPolluteProfitReport` | 录期初前后 `profitReport` 的 revenue/cost 完全一致 |
| `openingAllowedIntoClosedPeriod` | 关账 2026-11 后仍能录 2026-12 启用 |

回归：`ProfitTransferTest`、`FinPeriodCloseTest`、`CoreBusinessFlowTest` 21 例全绿（`balance` 语义从「本期净额」变「期末余额」未破坏既有断言，因为测试库无期初凭证）。

全量：**39 类 257 例全绿**（249 + 8）。本机 Docker 内存不足一次跑完，分 8 批执行，每批前清 `label=org.testcontainers=true` 容器。

### 8.3 真机验收（2026-12-21，V44 已迁移）

| # | 项 | 结果 |
|---|---|---|
| 1 | V44 迁移 | 日志 `Migrating schema "public" to version "44 - opening balance"`，`fin_account` 增至 9 行、`sys_permission` 增至 135 |
| 2 | 初始态 | `exists=false`、`lineCount=0` |
| 3 | 录入 1122 借 5000 / 2202 贷 5000 | 凭证 `PZ20261221-007`、期初日 `2026-11-30`、`laterVoucherCount=41` |
| 4 | 覆盖重建 6000/6000 | 新凭证 `PZ20261221-008`；库里 2 行凭证（旧 `deleted=t`）、有效分录净额 6000（不是 11000） |
| 5 | 演示态 3 行 28000 | `PZ20261221-009`、3 行、借贷合计 28000 |
| 6 | 6 条业务规则 | 未来期间 `10001`、不平衡 `30003`（带差额）、损益类 `10001`、借双填 `10001`、同科目重复 `10001`、全 0 `10001`，文案逐条正确 |
| 7 | 余额表三段式（2026-12） | 1002 期初 20000 / 期末 20000；1122 期初 8000 + 借 1560 = 9560；2202 期初 28000 + 贷 61505.30 = 89505.30；4103 期初 0 / 期末 815.23；5001/6001/6401 期初 0 |
| 8 | 利润表未被污染 | 期初不含损益科目，`profitReport` 的 revenue 1560 / cost 737.37 / yearProfit 815.23 与 M33 一致 |

**真机数据保留说明**：验收未清理期初，真库当前保留 2026-12 启用的期初（1002 借 20000 / 1122 借 8000 / 2202 贷 28000，`PZ20261221-009`）。因此资产负债表口径比 M33 记录时**资产与负债各多 28000**，`资产 = 负债 + 权益` 恒等关系不变（90320.53 = 89505.3 + 815.23）。若要回到 M33 基线，逻辑删除 `biz_type='OPENING'` 的凭证与分录即可（页面上没有「清空期初」入口，这是有意的：期初只能被重建，不能被删成「不存在」）。

### 8.4 浏览器回归

脚本 `yichen-drama/e2e/m34-check.mjs`（playwright-core + 本地 Edge，headless）：

- 期初页摘要：`启用期间 2026-12 / 期初日期 2026-11-30 / 期初凭证 PZ20261221-009 / 借贷合计 ¥28,000.00`，明细 3 行
- 警示条：`期初日期之后已有 41 张凭证：重建期初会改变这些月份的余额起点，但不会改动任何已有凭证`
- 编辑态：3 行回填、`借方合计 ¥28,000.00 贷方合计 ¥28,000.00`、`借贷平衡，可以保存`、`期初日期 = 2026-11-30（期间首日 - 1 天）`、取消可回只读态
- 余额表：表头 7 列 `科目编码 | 科目名称 | 类别 | 期初余额 | 借方发生额 | 贷方发生额 | 期末余额`，三个科目数值与 §8.3 第 7 项一致
- `el-message--error` 组件 0 个、控制台/页面错误 0 条

**回归发现并修掉的问题**：侧边菜单缺「期初余额」（见 §8.1 偏差 1）；余额表路由是 `/finance/balance` 而不是 `/finance/reports/subject-balance`（脚本首轮 404 空表）。

### 8.5 截图

| 文件 | 内容 |
|---|---|
| `docs/images/m34-opening-saved.png` | 已录入态：4 项摘要 + 41 张凭证警示 + 3 行明细 |
| `docs/images/m34-opening-edit.png` | 编辑态：启用期间 + 3 行科目编辑 + 借贷平衡提示 |
| `docs/images/m34-subject-balance.png` | 余额表 7 列（期初 / 借发 / 贷发 / 期末）+ 侧边菜单「期初余额」 |

