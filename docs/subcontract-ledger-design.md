# 委外加工台账与在外物资余额（M61）设计

> 状态：设计稿（待实现）
> 前置：M60「委外加工」（`docs/subcontracting-design.md`，V65）
> 对标：SAP `ME2O`（Subcontracting Stocks）/ `MB5B` 的委外视图、Oracle EBS「Outside Processing 在制」、用友/金蝶「委外加工物资余额表」、Odoo `mrp.subcontracting` 的 vendor-location 余额

## 1. 问题

M60 上线后，委外单、发料、收货、退料都落库了，但**没有人能回答财务每月必问的三句话**：

1. 「1408 委外加工物资这个余额，是哪些供应商、哪些单在占着？」——M60 §8 第 6 条原本写「用存货估值 + 1408 明细账代替」，实测**替代不了**：`1408 明细账`（M40 `cost-ledger`）是按**物料**列账，`存货估值`（M40 `valuation`）是按**物料 × 仓库 × 批次**，两者都没有供应商维度。1408 上有 250 元，只能看到「料 A 250 元」，看不到「鑫达五金厂还欠我 20 件料 A」。
2. 「哪些单发了料还没收完、放了多久？」——委外单页能看单张，看不了跨单的「在外天数」排序。
3. 「仓库说料发出去了、供应商说没收到，差在哪？」——需要「按供应商 → 按单 → 按组件」三级下钻。

## 2. 现状核实（动手前已查）

| 项 | 现状 | 结论 |
|----|------|------|
| 数据源 | `pur_subcontract` / `_item` / `_component` / `_issue` / `_issue_item` / `_receipt` / `_receipt_item` / `_return` / `_return_item` 九张表，V65 已建 | **零新表、零迁移**，报表纯只读聚合 |
| 金额字段 | 发料 `pur_subcontract_issue_item.cost_amount`；退料 `pur_subcontract_return_item.cost_amount`；收货拆成 `component_cost_amount` + `processing_amount` + `total_amount` | 三个数都是「实际发生额」，不需要重算 |
| 数量字段 | `_item.quantity / received_qty`、`_component.required_qty / issued_qty / returned_qty` | 已发/已退是**事实累计**，净额在读取侧算（坑 51） |
| 1408 余额 | `FinanceService.subjectBalance(from, to)` → 按科目的 `balance`（借方方向） | 可直接取 `subjectCode = '1408'` |
| report 模块依赖 | `yichen-erp-report/pom.xml` 已依赖 `yichen-erp-purchase` + `yichen-erp-finance` | 报表放 report 模块即可，不必反向依赖 |
| 是否已有同类报表 | `grep -i "subcontract" yichen-erp-report` 无命中；`AgingService`（M50）是应收应付账龄，与委外无关 | 无重复实现（坑 62 已核） |
| 页面上已有入口 | 委外单页 `/purchase/subcontracts` 详情抽屉里有单张的发料/收货/退料 | 台账页要能**跳回**委外单页处理，不在台账里做写操作 |

## 3. 口径（D1–D12）

### D1 三个视图，一个接口族

| 视图 | 回答什么 | 粒度 |
|------|----------|------|
| A 单据台账 | 每张委外单的进度与金额 | 一行一单（分页） |
| B 在外物资（按供应商） | 每个供应商还欠我多少料、欠了多久、与 1408 差多少 | 一行一供应商 |
| C 在外物资明细 | 该供应商的哪几张单在占着 | 一行一单（下钻抽屉，不分页，最多 200 行） |

### D2 单据级金额口径

```
issuedAmount        = Σ pur_subcontract_issue_item.cost_amount   （该单全部发料，deleted = FALSE）
returnedAmount      = Σ pur_subcontract_return_item.cost_amount   （该单全部退料）
receivedCompAmount  = Σ pur_subcontract_receipt.component_cost_amount
paidProcessingAmount= Σ pur_subcontract_receipt.processing_amount  （坑 97：只算加工费，不取 total_amount）
outsideAmount       = max(0, issuedAmount − receivedCompAmount − returnedAmount)
lossAmount          = max(0, receivedCompAmount 已转出总额 − issuedAmount …)  见 D3
```

`outsideAmount` 就是「这张单在 1408 上还占着的钱」。**必须与 M60 `SubcontractService.buildView` 的 `outsideMaterialAmount` 表达式逐字一致**（同一公式两处实现，改一处必须改另一处；本设计把它抽成报表 SQL 常量 + 服务层注释互指）。

### D3 损耗不进「在外」，但要单列

M60 的规则是「收货按比例转出组件成本，料钱余额留在 1408，关单时提示」。于是收完货但不足量时：`outsideAmount > 0` 而 `pendingQty = 0`——这是**损耗/损耗待处理**，不是「在供应商处还在加工」。台账必须把它单独标出来（`lossAmount`），否则「收完了却还挂着 250 元」会被当成 bug 报上来。

判定：`pendingQty == 0 且 outsideAmount > 0` → 行标「损耗待处理」，并在备注列给「关单提示原文」同款文案。

### D4 时间口径

- 台账筛选日期：`pur_subcontract.subcontract_date`（业务日期，不是 `created_time`）。
- 「最后变动日」`lastMoveDate = max(issue_date, return_date, receipt_date)`；无子单时回退 `subcontract_date`。
- **不使用 `created_time`**：`created_time` 是录入时间，历史补录会让账龄虚高（与 M40「时间一律 `COALESCE(trans_time, created_time)`」不同——那里没有业务日期字段，这里有）。

### D5 账龄按「最后变动日」分档，不做 FIFO

分档：`0–30 / 31–60 / 61–90 / >90` 天（`asOf − lastMoveDate`）。

**明确不做批次级 FIFO 账龄**：一张单发料 3 次、收货 2 次，要把「先发的料先收」逐批复原，就得按发料明细做先进先出回放，而 M60 的收货只记「按比例转出」，根本没有「这次收的是哪一批料」的事实。硬造一个 FIFO 假设会给出「看起来很精确但业务上不存在」的数字。**单据级账龄的语义是「这笔在外款最晚一次变动距今多久」，说人话就是「多久没动了」，这才是要催的对象。**

### D6 1408 对账：差额判定用全量，页面汇总跟筛选

这是坑 41（汇总一律全量）与坑 64（合计跟筛选）的**混合情形**，必须拆成两个数：

| 数 | 口径 | 用途 |
|----|------|------|
| `filteredOutside` | 当前筛选（供应商/状态/关键字/只看未关单）命中的 `Σ outsideAmount` | 页面顶部「当前筛选合计」，回答「我看到的这批占了多少」 |
| `totalOutside` | 全部未关单（`status IN (APPROVED, SUBMITTED)` + `DRAFT` 无金额，见 D7）的 `Σ outsideAmount` | **对账唯一口径** |

```
glBalance   = 1408 科目截至 asOf 的余额（借方方向）
variance    = glBalance − totalOutside
balanced    = |variance| < 0.01      // 容差按界面两位小数（坑 42）
```

`variance ≠ 0` 时前端给**黄色提示 + 三种原因**（不是红条报警，与 M52 间接法同一条线）：
1. 有人用手工凭证动过 1408（账上调了、单据没动）；
2. 期初余额里手工录过 1408（本期没有对应委外单）；
3. 1408 上出现了委外三类以外的业务（`SUBCON_OUT / SUBCON_IN / SUBCON_RET` 之外）——将来若新增委外相关流水类型，**必须同步登记到本报表的 `SUBCON_TYPES` 常量**，否则新业务的凭证会让这里永久不平（坑 40/47 的同款陷阱）。

### D7 状态与「在外」的关系

| 状态 | 有在外金额？ | 进 `totalOutside`？ |
|------|--------------|---------------------|
| `DRAFT` / `REJECTED` | 不可能（未过账不能发料） | 否（金额恒 0，本来就不影响） |
| `SUBMITTED` | 可能有（M60 的 `APPROVED` 才允许发料，`SUBMITTED` 阶段其实为 0） | 是（防御式纳入，代价为 0） |
| `APPROVED` | 有 | 是 |
| `CLOSED` | **可能有**——M60 允许带着在外料关单（关单只提示、不拦） | **是**，且台账里标「已关单但仍有在外料」，这是最需要人工处理的一类 |

**关单不冲销 1408** 是 M60 的既有决定（§3 D14：关单只是终止业务，余额靠退料或手工凭证清理）。报表必须把这类单顶到最前面，否则财务永远不知道 1408 里那笔钱是哪来的。

### D8 接口

| 方法 | 路径 | 参数 | 返回 |
|------|------|------|------|
| GET | `/api/v1/reports/subcontract/ledger` | `pageNum, pageSize, keyword, supplierId, status, from, to, onlyOpen` | `{ records, total, summary }`，`summary` = 当前筛选的金额合计（`orderedQty / receivedQty / processingTotal / issued / receivedComp / returned / outside`） |
| GET | `/api/v1/reports/subcontract/outside` | `asOf`（默认今天） | `{ rows[], filteredOutside, totalOutside, glBalance, variance, balanced }`，`rows` 按 `outsideAmount` 降序 |
| GET | `/api/v1/reports/subcontract/outside/lines` | `supplierId, asOf` | `{ rows[] }`，最多 200 行，按 `lastMoveDate` 升序（最老的在前） |

权限统一 `@PreAuthorize("hasAuthority('report:analysis')")`——**零新权限码**，避免坑 49 的「权限行 + 路由 + 手写侧栏」三处里最麻烦的一处。

### D9 页面

`/report/subcontract`，标题「委外台账」，放侧栏「概览」组（与存货成本、工单成本同组），仅两处需改：`router/index.ts` + `layout/Index.vue`（坑 49）。

结构：顶部指标卡（在外合计 / 1408 余额 / 差额 / 损耗待处理单数）→ 两个 tab：

- **单据台账**：筛选（关键字/供应商/状态/日期区间/只看未关单）→ 表格（单号、供应商、日期、状态、成品进度、加工费、已发料、已转出、在外、最后变动日、在外天数、标记）→ 合计行 → 点单号跳 `/purchase/subcontracts?keyword=<docNo>`。
- **在外物资**：表格（供应商、在外金额、单数、最早/最后变动、账龄分档金额）→ 点行打开抽屉看 C 视图明细 → 顶部对账条（全量口径）。

### D10 只读，且不新增迁移

报表**无写接口、无新表、无新索引**。九张表的 `subcontract_id` 索引 V65 已建（`idx_pur_subcontract_*_parent`），聚合查询走它。

### D11 取数：一次 SQL 聚合，禁止 N+1

台账分页在 `pur_subcontract` 上做（`LIMIT/OFFSET`），金额用三个 `LEFT JOIN (SELECT subcontract_id, SUM(...) ... GROUP BY subcontract_id)` 派生表 join——**不要「查 20 张单再逐张查子单」**（20 张单 = 60 次查询）。`outside` 视图则一次性对全部单据聚合（不分页），行数上限由「供应商数」决定，天然小。

### D12 空态与假告警

- 系统里**一张委外单都没有、1408 也为 0** → 页面显示空态，**不显示对账条**（避免「差 ¥0.00」这种无意义告警）。
- 一张委外单都没有、但 1408 有余额 → 对账条显示「1408 有 ¥X，但没有任何委外单占用」，这是**真问题**（要么手工凭证动过、要么期初录错）。
- `asOf` 早于任何单据 → 空表 + 正常对账（`glBalance` 与 `totalOutside` 都按 asOf 截断）。

## 4. 数据模型

**零新表。** 只读聚合，字段全部来自 M60 九张表 + `fin_voucher_line`（经 `FinanceService.subjectBalance`）。

## 5. 实现清单

| 文件 | 动作 |
|------|------|
| `yichen-erp-report/.../mapper/SubcontractLedgerMapper.java` | 新建。4 段 `@Select`：台账分页、台账聚合、供应商在外、按单在外。手写 `deleted = FALSE`，**不写 `tenant_id`**（拦截器自动拼） |
| `yichen-erp-report/.../dto/SubcontractLedgerRow.java`、`SubcontractLedgerResponse.java`、`SubcontractOutsideRow.java`、`SubcontractOutsideResponse.java`、`SubcontractOutsideLine.java` | 新建 5 个 DTO |
| `yichen-erp-report/.../service/SubcontractLedgerService.java` | 新建。拼装、算账龄、取 1408 余额、算 variance、损耗标记 |
| `yichen-erp-report/.../controller/SubcontractLedgerController.java` | 新建。3 个 GET，`@RequestMapping("/api/v1/reports/subcontract")` |
| `yichen-erp-ui/src/api/reportSubcontract.ts` | 新建 |
| `yichen-erp-ui/src/views/report/SubcontractLedger.vue` | 新建（两 tab + 指标卡 + 下钻抽屉 + CSV 导出走 `utils/csv`） |
| `yichen-erp-ui/src/router/index.ts`、`views/layout/Index.vue` | 各加一行（坑 49 两处，无权限行） |
| `yichen-erp-admin/src/test/java/com/yichen/SubcontractLedgerTest.java` | 新建 |
| `yichen-drama/e2e/m61-check.mjs` | 新建 |

## 6. 测试计划（预计 12–14 例）

| # | 用例 | 断言要点 |
|---|------|----------|
| 1 | 无单据空态 | 台账 0 行、`summary` 全 0、`totalOutside = 0`、`glBalance = 0`、不判不平时 `balanced = true` |
| 2 | 单张单发料未收货 | `outside = issued`、`lastMoveDate = 发料日`、账龄 0 天 |
| 3 | 部分收货按比例 | `outside = issued − receivedComp`、`pendingQty > 0`、不进「损耗」标记 |
| 4 | 全部收完且料钱无余 | `outside = 0`、无损耗标记 |
| 5 | 损耗场景（发 100 收 98） | `pendingQty = 0` 且 `outside > 0` → 标「损耗待处理」，`lossAmount = outside` |
| 6 | 退料冲减 | 退料后 `outside` 减少、`returnedAmount` 累加 |
| 7 | 已关单但仍有在外料 | 进 `totalOutside`、台账标记「已关单仍有在外」、排序靠前 |
| 8 | 按供应商汇总 | 两供应商金额各自正确、行数正确、按金额降序 |
| 9 | 下钻明细 | 只含该供应商、按 `lastMoveDate` 升序、条数正确 |
| 10 | 1408 对账平 | 先过账发料，`glBalance == totalOutside`、`variance = 0`、`balanced = true` |
| 11 | 手工凭证动 1408 后不平 | 手工记一笔 1408 凭证 → `variance ≠ 0`、`balanced = false`、`reasons` 含「手工凭证」 |
| 12 | 筛选合计 vs 全量合计 | 筛一个供应商时 `filteredOutside < totalOutside`，`totalOutside` 不变（坑 64 的正例） |
| 13 | asOf 截断 | `asOf = 发料前一天` → `outside = 0`、`totalOutside = 0` |
| 14 | 台账分页与合计 | 两页数据不重不漏；`summary` 是全量筛选合计而不是当前页合计 |

## 7. 不做清单（9 条）

1. **批次级 FIFO 在外账龄**（D5：M60 没有「这次收的是哪批料」的事实，硬算等于编数）。
2. **在外物资的「数量」口径台账**——只做金额；数量口径受损耗/退料影响，与 1408 对不上账，看单详情即可。
3. **加工费暂估/调差、加工费价格趋势图**（M60 §8 第 3 条的延续）。
4. **月度趋势、饼图、供应商评分**——报表只回答余额与账龄，不做 BI。
5. **Excel 导入导出**（页面 CSV 导出沿用 `utils/csv`，不做服务端 Excel）。
6. **逾期自动预警/定时邮件**——先让人能看见，再谈推送。
7. **在台账页直接关单/退料**——只读，跳回委外单页操作（避免两处状态机）。
8. **供应商处库存盘点单**（M60 §8 第 5 条）。
9. **多币种加工费**（全系统统一不含税人民币）。

## 8. 自审

- **Q1：为什么不直接给委外单页加一个汇总条？** 单页是「单张单的工作台」，汇总条解决不了「按供应商看、按账龄排、与 1408 对账」这三件事；报表需要跨单聚合与独立入口。
- **Q2：`outsideAmount` 与 M60 `buildView` 是两份实现，会不会漂？** 会，这是本设计最大的维护风险。对策：① SQL 里把公式写成常量并在两处注释互指；② 测试用例 3/4/5/6 用**同一批造数**同时断言 `SubcontractService.detail().outsideMaterialAmount` 与报表 `outside` 相等——漂了立刻红。
- **Q3：`CLOSED` 单为什么还进 `totalOutside`？** 因为 M60 关单不冲销 1408（可以选择「带走在外料关单」）。若排除它，1408 会永久多出一笔无人认领的钱，对账永远不平。这类单在台账里单独标记，是**要人工处理**的清单。
- **Q4：`variance` 容差为什么是 0.01？** 与坑 42 一致：界面显示两位小数，阈值按显示精度，不按字段四位。
- **Q5：供应商名从哪来？** 报表 SQL 不 join `base_supplier`（跨模块表 + 多租户风险），改为服务层用 `BaseSupplierMapper.selectBatchIds` 批量回填名称；查不到时显示 `ID:xxx`（与 M60 视图同做法，避免报表页出现裸 ID 又避免在 SQL 里跨域 join）。
- **Q6：`asOf` 默认值？** 今天。**不允许未来日期**（`asOf > today` 抛 10001）——未来时点的余额没有意义，且会让「账龄为负」这种怪数出现（M51 的同类教训：入口层校验）。
- **Q7：单据台账要不要显示「在供应商处的组件明细」？** 不要，台账一行一单；要看组件去委外单详情。台账的列已经 12 个，再加就挤爆（坑 43/59）。
- **Q8：性能兜底？** 台账 SQL 的分页在头表，派生表聚合全表扫描九张表里最大的 `_issue_item`。真机数据量（几十张单、几百行明细）无压力；将来上万张单时再加 `WHERE subcontract_id IN (当前页 id)` 的两段式，本设计先按单段 SQL 写，注释里留这个扩展点。
- **Q9：`SUBCON_TYPES` 常量放哪？** report 模块的 `SubcontractLedgerService` 内（`SUBCON_OUT/SUBCON_IN/SUBCON_RET`），并在 `TransTypeScope` 注释里加一句「这三个类型同时被委外台账的 1408 对账使用」。
- **Q10：前端两个 tab 谁先加载？** 台账先（进页面即加载）；「在外物资」懒加载（第一次点 tab 才请求），因为它的聚合最重。

## 9. 与 M60 §8 第 6 条的关系

M60 §8 第 6 条原文：「委外台账报表、按供应商的在外物资余额表（用「存货估值 + 1408 明细账」代替）」——**本设计推翻这一条**，理由见 §1：估值与明细账都只有物料维度，替代不了供应商维度。M60 文档该条已就地标注「M61 已补做」。

## 10. 交付记录（2026-12-24 实施完成）

### 10.1 实际落地

| 层 | 文件 | 说明 |
|----|------|------|
| 取数 | `yichen-erp-report/.../mapper/SubcontractMapper.java` | 5 段 `@Select`（台账分页 / 计数 / 合计 / 按供应商汇总 / 下钻），`OUTSIDE_SQL` 常量是公式唯一出处 |
| 模型 | `.../dto/SubcontractLedgerRow、SubcontractLedgerSummary、SubcontractLedgerResponse、SubcontractOutsideRow、SubcontractOutsideResponse、SubcontractOutsideLine` | 6 个（设计写 5 个，实际把「合计」单独拆成 `SubcontractLedgerSummary`，见 10.2-1） |
| 服务 | `.../service/SubcontractLedgerService.java` | 三个入口 + 供应商名批量回填 + 行级派生 + 对账原因 |
| 接口 | `.../controller/SubcontractLedgerController.java` | `GET /api/v1/reports/subcontract/{ledger,outside,outside/lines}`，方法级 `report:analysis` |
| 前端 | `ui/src/api/reportSubcontract.ts`、`ui/src/views/report/SubcontractLedger.vue` | 两 tab（单据台账 / 在外物资余额）+ 下钻抽屉；台账先加载、在外物资懒加载 |
| 接线 | `ui/src/router/index.ts`、`ui/src/views/layout/Index.vue` | 路由 `/report/subcontract` + 侧栏「概览」组（坑 49 只剩这两处，零新权限码） |
| 测试 | `yichen-erp-admin/src/test/java/com/yichen/SubcontractLedgerTest.java` | 15 例（计划 12–14，实际 15，见 10.2-3） |
| 回归 | `yichen-drama/e2e/m61-check.mjs` | 21 项 + 两张截图 |
| 迁移 | 无 | 零新表零迁移，符合 §4 |

### 10.2 与设计稿的偏差（4 条）

1. **合计拆成独立 DTO**：设计把 `summary` 写成台账响应里的内联对象，实现时抽成 `SubcontractLedgerSummary`——它要同时承载「损耗金额」与「已关单仍有在外料单数」两个派生计数，内联会让 `SubcontractLedgerResponse` 变成一个巨型类；且 `outside` 视图将来也要复用这两个数。
2. **台账多两个筛选参数**：设计只有 `onlyOpen`，实现加了 `hasOutside`（只看还有在外料的单）。理由：D7 要求「已关单仍有在外料」的单顶到最前，靠 SQL 排序把它排第一没错，但用户往往只想看这一批，翻页时会漏；加一个勾选比排序更直接。同时 `outside` 接口支持可选 `supplierId`——否则 `filteredOutside` 与 `totalOutside` 永远相等，D8 的「两个合计」就成了死字段。
3. **测试 15 例而非 12–14**：多出的两例是「关键词/状态/日期筛选」合并算 1 例、以及「空态 vs 1408 有余额但没单」单列——后者是 D12 的判定分支，被 future 日期用例顺带覆盖时断言不清楚。
4. **分页不用 MyBatis-Plus 的 `IPage`**：自定义 `@Select` 走 MP 分页插件时，count 语句是从原 SQL 重写出来的，本项目既有代码没有一处这么用（全是 `Page` + `BaseMapper.selectPage`）。这里改成「手写 count + limit/offset」，并把 count 需要的三张派生表单独精简（只留 `SUM(total_cost_amount)` 一类，不 join `_item`），比让插件猜更可控。

### 10.3 测试与回归

- `SubcontractLedgerTest` **15 例全绿**（真实 PostgreSQL 18，Testcontainers）。覆盖：行金额与派生字段、与 `SubcontractService.detail().outsideMaterialAmount` 双向一致、合计跟筛选、`onlyOpen`/`hasOutside`、关键词与状态、损耗待处理、发料后与 1408 平衡、收货按比例转出+退料、供应商筛选不影响 `totalOutside`、`asOf` 历史重放（发料前一天 = 0）、账龄按「按单最后变动日」分档、已关单仍有在外料、下钻排序与参数校验、手工凭证动 1408 报差额三条原因、未来日期 10001 + 空态。
- 第一次跑 6 失败 4 错误：全部是**测试自己的造数不合法**（发料超过「单位用量 × 订单量」，M60 的应发校验直接拒），以及金额按「10 件 × 10.00」应为 100 而写成了 10/15/20 的旧数——与坑 31 同源：造数前先算一遍状态机与数量校验。
- 期间撞上**坑 50**（另两个仓库的 surefire 同时在跑，全局 `docker rm -f label=org.testcontainers=true` 把 PG 容器删掉）：第 2、3 次跑分别报 `Wait strategy failed. Container is removed` 与 `Connection refused`，第 4 次在别人刚起跑的空档一次 15/15 绿。**没有为此改一行业务代码。**
- 浏览器回归 `m61-check.mjs` **21 项全绿**：侧栏入口、表头列齐、指标卡、行内单号与供应商名（防坑 58 回退成 `ID:xxx`）、`已关单仍有在外` 标记、`只看还有在外料` 筛选（7 → 1）、在外物资 tab 的 1408 对账与四档账龄表头、下钻抽屉、未来日期禁选、无接口异常。

### 10.4 真机验收数据（2026-12-24）

在既有 M60 数据上补造一张单验证「损耗 + 关单仍有在外」这条最容易漏的组合：

| 步骤 | 结果 |
|------|------|
| 建单 `SC202612-008`（鑫达五金厂，成品 2 件，组件 2/件 → 应发 4） | 提交即 APPROVED（没配规则） |
| 发料 2 件（`MAT-LT-005` @ 12.50） | 1408 借 25.00 |
| 收货 2 件（最后一次吸收全部料钱） | 1408 贷 25.00 → 视图「在供应商处」= 0.00 |
| 再补发料 2 件 | 视图「在供应商处」= 50 − 25 = **25.00**，`pendingQty = 0` → 报表标 **损耗待处理 ¥25.00** |
| 关单 | 台账 `closedWithOutside = true`，`summary.closedWithOutsideCount = 1`，且该单被顶到台账第一行 |
| `GET /outside` | `totalOutside 37.50`、`glBalance 37.50`、`variance 0.00`、`balanced true`（25 鑫达 + 12.5 分析测试供应商） |
| `GET /outside?asOf=2026-12-23` | `totalOutside 0`、`glBalance 0`、`balanced true`、`anySubcontract true`（有单没料，能与「一张单都没有」区分） |
| `GET /outside?asOf=2026-12-30` | `10001 截止日不能晚于今天` |

结论：**在外金额与 1408 逐分对得上**，损耗与关单残留两种「账上有钱、业务上没人认领」的情形都能在页面上看到并被要求处理。
