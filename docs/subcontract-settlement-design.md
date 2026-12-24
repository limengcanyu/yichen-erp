# M62 委外加工费结算（账期 + 已计/已付/未付 + 结算页）

> 立项日期：2026-12-24　状态：已交付（2026-12-24，见 §10）
> 前置：M60 委外加工（收货即生成 2202 应付）、M61 委外台账与在外物资余额

## 1. 问题

M61 把「料」这条线闭环了（在外物资余额与 1408 逐分对得上），**「钱」这条线还断着**，而且是两处：

1. **字段名与语义相反，误导用户**：`SubcontractView.paidProcessingAmount` 与 M61 台账行上的 `paidProcessingAmount`，算法都是「Σ 收货单 `processing_amount`」——这是**应计**（收货时挂上的应付），不是已付。前端两个页面都把它标成「已付加工费」。用户看到「已付 ¥50」会以为钱付了，实际一分未付，供应商来催款时对不上账。
2. **看不到付了没有**：收货生成应付后，只有财务「应付」页能逐笔核销，委外单页与委外台账页完全看不到 `payableId` 对应的应付还剩多少、什么时候到期、逾期几天。而且 M60 生成应付时**没有写 `dueDate`**（采购入库 M38 写了，委外漏了），逾期分析在委外上全是空。

一句话：**委外加工费现在只有「应付产生」，没有「到期与结清」的可见口径**。

## 2. 现状核实（动手前已查）

| 事实 | 位置 |
|------|------|
| 收货时按加工费生成应付：`bizType="SUBCONTRACT_RECEIPT"`、`bizId=收货单 id`、`bizDate=receiptDate`、**无 `dueDate`** | `SubcontractService.receive`（约 549–560 行） |
| 采购入库同位置**有** `dueDate`：`receiveDate + paymentTermDays(orderId, supplierId)`，供应商字段是 `BaseSupplier.creditDays`，缺省 30 | `PurchaseReceiveService.payableOf` + `paymentTermDays` |
| 应付实体已有 `dueDate / amount / settledAmount / invoicedAmount / bizDate / status` | `FinPayable` |
| 核销流水 `fin_settlement` 有 `settleType/targetId/amount/settleDate/status/reversedDate` | `FinSettlement`（`reversed_date` 由 M50/V58 补） |
| 核销与作废都在 `ArapService.settle` / `reverseSettlement`，同一事务内记账 | `ArapService` |
| 时点重放的正确写法已在用：`settle_date <= asOf AND (未作废 OR 作废日期 > asOf)`，且**不用** `settled_amount` | `AgingService` 类注释第 3 条（坑 63） |
| 发票模块只认 `PURCHASE_RECEIVE`（4 处硬编码），委外加工费进不了发票 | `InvoiceService` 111 / 509 / 520 / 570 行 |
| 委外单详情前端已有「已付加工费」标签（错标） | `views/purchase/Subcontract.vue:219` |
| M61 台账页也有一列「已付加工费」（同错） | `views/report/SubcontractLedger.vue:90` |

结论：**不改表结构**。`fin_payable.due_date` 早就有，缺的是委外这条链路没写、以及没有服务把「已付/未付」算出来。

## 3. 口径（D1–D12）

- **D1 应付产生口径不变**：收货时 `processing_amount > 0` 生成一张 2202 应付（`SUBCONTRACT_RECEIPT`），料钱不生成应付（M60 已定，本次不动）。
- **D2 三个金额**（同一张收货单、同一个委外单、同一个供应商三处都按这三个算）：
  - 应计 `accruedProcessingAmount` = Σ 收货单 `processing_amount`（**含已付**，是「欠过多少」）
  - 已付 `settledProcessingAmount` = 该单所有应付的核销流水**按 asOf 重放**
  - 未付 `unpaidProcessingAmount` = 应计 − 已付；为负说明账脏，**不抹平**，进体检（D8）
- **D3 重放口径与 M50 完全一致**：`settleType='PAY'`、`targetId=应付 id`、`settle_date <= asOf`、`status <> 'REVERSED' OR reversed_date > asOf`。`status='REVERSED'` 而 `reversed_date` 为空的行视为已作废不参与（M45 保证作废必写日期，NULL 只可能是脏数据）。
- **D4 到期日**：优先 `fin_payable.due_date`；为空时按 `biz_date + 供应商当前 creditDays（缺省 30）` 推算，并在行上标 `estimatedDue=true`，页面显示「（推算）」小字。**M62 起新收货的应付直接写 `dueDate`**（补齐 M60 的漏项），所以推算只影响历史数据。
- **D5 逾期**：`overdueDays = asOf − dueDate`；只有「未付 > 0 且 overdueDays > 0」才算逾期。既无 `dueDate` 又无 `biz_date` 的行 `overdueDays = null`，单独计 `noDueDateCount`（不当作逾期 0 天）。
- **D6 asOf**：应付按 `biz_date <= asOf` 进入；`biz_date` 为空回退 `created_time::date`（与 M50 同，不允许 NULL 把整行丢掉）。未来日期抛 `10001 截止日不能晚于今天`。
- **D7 合计跟筛选**：结算视图的合计是当前筛选结果之和（同 M50，与 M40「汇总一律全量」相反——它只在页面内自证，不跟总账对）。
- **D8 体检三项**（**不做「合计对账」**，见 Q5）：
  - `receiptWithoutPayable`：`processing_amount > 0` 但 `payable_id` 为空或查不到应付 → 「有加工费没挂应付」
  - `payableWithoutReceipt`：应付 `bizId` 指向的收货单不存在 → 删单残留
  - `amountMismatch`：`|payable.amount − receipt.processing_amount| > 0.01` → 金额被改
  任一项非空则 `healthy=false`，页面黄色提示条列出单号（不给红色告警，这是「账要查」不是「系统坏了」，同坑 73 的态度）。
- **D9 只读**：结算 tab 不提供付款与核销按钮，点行给「去财务 → 应付账款核销」的说明；核销仍走既有 `ArapService`（那里已有一整套超额/期间关账/作废守卫）。
- **D10 排序**：供应商维度「未付金额降序 → 逾期天数降序 → 供应商名」；明细「到期日升序（NULL 最后）→ 收货单号」。
- **D11 加工费为 0 的收货单**：明细照样列，标「无应付」，**不计入**应计/未付；供应商维度若只有这类单，`accrued=0` 且不进「有未付」列表（`onlyUnpaid` 筛选可隐藏）。
- **D12 命名就地改对，不并存**：`paidProcessingAmount` → `accruedProcessingAmount`（应计），前端两个页面标签改「已计加工费」。**已付/未付只在委外单详情与新的结算 tab 上给**，台账行不再加这两列——台账每行都要再查一次应付与核销流水，翻页 20 行就是 20 次聚合，收益不抵成本（`accrued` 已能回答「这张单欠过多少加工费」）。

## 4. 数据模型

**零新表、零迁移**。`fin_payable.due_date` 已存在；本期只补「委外收货写 dueDate」这一处写入，历史行靠 D4 推算兜底。

## 5. 实现清单

| 层 | 文件 | 改动 |
|----|------|------|
| 采购 | `PaymentTerms`（新建，purchase 模块 support 包） | `creditDays(Long supplierId)`：查 `BaseSupplier.creditDays`，查不到/供应商已删回 30（不 500）。**采购侧的 `PurchaseReceiveService.paymentTermDays` 改为调用它**，保住「订单级 paymentDays 覆盖供应商账期」的原逻辑，只把「供应商 → 天数」这一段收敛成唯一实现 |
| 采购 | `SubcontractService` | 收货生成应付补 `setDueDate(receiptDate.plusDays(PaymentTerms.creditDays(supplierId)))`；`buildView` 用 `ArapService` 的两个新只读方法算已付/未付，并把 `paidProcessingAmount` 改名应计 |
| 采购 | `SubcontractView` | `paidProcessingAmount` → `accruedProcessingAmount`；新增 `settledProcessingAmount`、`unpaidProcessingAmount`、`earliestDueDate`、`overdueDays`、`payableNos`（对账用，逗号拼接，最多 3 个 + `…`） |
| 财务 | `ArapService` | 新增两个**只读**方法：`payablesByIds(Collection<Long>)`（批量，空集合直接返回空表）、`settledMap(String settleType, Collection<Long> targetIds, LocalDate asOf)`（D3 重放口径的**唯一实现**）。既有 `settle`/`reverseSettlement` 一行不改 |
| 报表 | `SubcontractSettlementMapper`（新建） | 取数三段 `@Select`：委外收货单行（合 `fin_payable` 取 payableId/金额）、体检三项；核销重放走 `ArapService.settledMap`，不写第二份 SQL |
| 报表 | `SubcontractSettlementService`（新建） | `summary(asOf, supplierId, onlyUnpaid)` / `lines(supplierId, asOf)` / 到期日推算 / 体检 / 排序；已付金额来自 `ArapService.settledMap` |
| 报表 | `SubcontractSettlementController`（新建） | `GET /api/v1/reports/subcontract/settlement`、`.../settlement/lines`，方法级 `report:analysis` |
| 报表 | DTO 4 个（新建） | `SubcontractSettlementRow`（供应商维度）、`SubcontractSettlementResponse`（rows+合计+体检+asOf）、`SubcontractSettlementLine`（收货单维度）、`SubcontractSettlementCheck`（体检三项） |
| 报表 | `SubcontractLedgerRow` / `SubcontractMapper` | `paidProcessingAmount` → `accruedProcessingAmount`，SQL 列别名 `paid_processing_amount` → `accrued_processing_amount`（仅改名，不加列） |
| 前端 | `api/reportSubcontract.ts` | 加 `settlementSummary()` / `settlementLines()` |
| 前端 | `views/report/SubcontractLedger.vue` | 第三 tab「加工费结算」（懒加载）：4 张指标卡、按供应商表（应计/已付/未付/逾期天数/最早到期日）、`只看未付` 勾选、下钻到收货单抽屉、体检黄条；台账 tab 的「已付加工费」列改「已计加工费」 |
| 前端 | `views/purchase/Subcontract.vue` | 详情抽屉「已付加工费」改「已计加工费」，并补「已付 / 未付 / 最早到期 / 逾期天数」四项 |
| 测试 | `SubcontractSettlementTest`（新建） | 12 例（见 §6） |

**必跑的既有回归**（改了共享件，不能只跑新类，坑 65）：`PaymentTermTest`（8 例，账期口径被收敛到 `PaymentTerms`）、`SubcontractTest`（21 例，收货链路与 `buildView` 改名）、`SubcontractLedgerTest`（15 例，M61 台账字段改名）。

## 6. 测试计划（12 例）

| # | 用例 | 断言要点 |
|---|------|---------|
| 1 | 收货即生成应付且带 dueDate | `dueDate = receiptDate + creditDays`；供应商无 creditDays 时 = +30 |
| 2 | 应计 = Σ processing_amount | 两张收货单一笔 50 一笔 30 → 应计 80，料钱不计入 |
| 3 | 全额核销 → 已付=应计、未付=0、无逾期 | 状态不作为判据（用重放） |
| 4 | 部分核销 → 未付 = 差额、逾期按到期日算 | `overdueDays = asOf − dueDate` |
| 5 | 核销后作废 → 未付回到全额 | 作废日期 > asOf 时该笔仍算已付；= asOf 当天作废算未付（`reversed_date > asOf` 才排除） |
| 6 | asOf 历史时点重放 | 发料/收货之后但核销之前 → 未付=全额、已付=0 |
| 7 | 到期日为空的历史应付按推算并标 estimatedDue | 手工把 due_date 置 NULL，报表仍给到期日且 `estimatedDue=true` |
| 8 | 逾期天数与 noDueDateCount | 无 bizDate 且无 dueDate 的行 → `overdueDays=null` 且计数 +1 |
| 9 | 体检三项 | 人为造「收货无应付」「应付指向不存在收货单」「金额被改」各 1 例，`healthy=false` 且三类分别命中 |
| 10 | 与 AgingService 应付账龄交叉校验 | 同一 asOf 下 `agingService.detail(PAYABLE, supplierId, asOf)` 里 `bizType=SUBCONTRACT_RECEIPT` 的 outstanding 之和，等于本报表该供应商「未付」（只比正值部分；账龄会丢弃 outstanding≤0 的行） |
| 11 | 加工费为 0 的收货单 | 明细列出且标「无应付」，应计/未付不含它 |
| 12 | 未来日期 + 空账套 | `asOf` 超今天抛 10001；无任何委外收货时返回空 rows 且 `healthy=true`（不能因空数据报不健康） |

## 7. 不做清单（8 条）

1. **加工费发票**（`invoicedAmount` 继续恒 0）：发票模块 4 处硬编码只认 `PURCHASE_RECEIVE`，接委外要连带改红冲与跨月守卫，单列一个里程碑做，不在本期塞。
2. **按供应商合并付款**（一次付多张应付、自动分摊）：属财务通用能力，会动 `ArapService` 与应付页，委外只是受益方之一。
3. **委外单级付款条件**（`pur_subcontract.payment_days` 列）：供应商 `creditDays` 已能表达，加列要连改 DTO/表单/校验/迁移，收益不抵成本。
4. **付款申请单与审批链**：与 M30 审批体系是另一条线（付款单还没建）。
5. **预付款、加工费暂估与调差、价格趋势**：M60/M61 已列不做，延续。
6. **外币与汇率**：全仓尚无多币种，单开不合适。
7. **Excel 导入导出**：M61 已列不做，等全仓统一方案。
8. **自动催款提醒 / 邮件**：需要定时任务与邮件通道，不属于结算口径。

## 8. 自审

- **Q1：为什么加第三个 tab，不新开页面？** 同一业务对象（委外）、同一权限码（`report:analysis`）、同一路由。新开页面要改路由 + 侧栏（坑 49 两处），还会出现「委外两个页面给两个数字」的怀疑成本（坑 62）。懒加载保证首屏不变重。
- **Q2：为什么不给委外单加 `payment_days` 列？** 采购侧有这列是因为订单可能谈不同账期；委外加工多数按供应商统一账期，先不做（§7-3）。若将来要做，只需加列 + 优先级判断，不推翻本期口径。
- **Q3：D4 的「推算到期日」会不会和新数据冲突？** 不会：先取列、列空才推算，且带 `estimatedDue` 标记。M62 起新行都有列值，推算只服务历史。
- **Q4：已付为什么不用 `fin_payable.settled_amount`？** 那是当前值，带 `asOf` 就必然错（坑 63 已踩过）。且作废后回退必须看流水才能判断「在某个时点算不算已付」。
- **Q5：为什么体检不用「合计对账」？** 因为两侧（收货单加工费、应付金额）是同一事务写入的，合计恒等，差额只会来自单笔异常——「合计差 0.00 但要查三张单」这种报表回答不了任何问题。改成单笔三项体检，直接点名单号。
- **Q6：体检会不会对历史数据大面积误报？** 委外收货是 M60 才有的功能，不存在更早的遗留数据；真机现有 8 张单若全部 `payable_id` 齐、金额相等，体检就是绿的。若报出来，正好是本期要抓的问题。
- **Q7：交叉校验 AgingService 会不会因为账龄按 `due_date` 基准分档而不一致？** 只校验「未付合计」一列，不校验分档。两边未付都按流水重放，理论上恒等；不一致就是有人改了一边的重放条件，测试会立刻报。
- **Q8：改名会不会漏？** 已 grep 全仓：Java 4 处（`SubcontractView`、`SubcontractService:670`、`SubcontractLedgerRow`、M61 SQL 别名）+ 前端 3 处（`purchaseSubcontract.ts`、`reportSubcontract.ts`、两个 vue）+ 测试 1 处（`SubcontractLedgerTest:106`）。清单见 §9，改完用 `grep -rn paidProcessingAmount` 应归零。
- **Q9：`payableNos` 为什么要给？** 用户要去应付页核销，得知道核销哪一张。最多拼 3 个单号 + 省略号，避免一行撑爆（坑 43/59）。
- **Q10：重放为什么不各写一份，而要放进 `ArapService`？** 核销是这个服务的事实来源（写入、作废、记账都在这里），重放条件与它强绑定；放进报表或采购各写一份，就是两处「作废日期的判法」——M52 踩过同类（`cash_flow_category` 一个字段两个口径）。代价是 `ArapService` 多两个只读方法，不动既有写路径，风险远小于口径漂移。同理，**供应商账期天数**抽成 `PaymentTerms.creditDays`，让采购入库与委外加工费取同一个数（订单级覆盖逻辑仍留在采购侧）。

## 9. 改名影响面（`paidProcessingAmount` → `accruedProcessingAmount`）

| 文件 | 位置 | 处理 |
|------|------|------|
| `yichen-erp-purchase/.../dto/SubcontractView.java` | 字段 + 类注释 | 改名 + 新增 `settledProcessingAmount`/`unpaidProcessingAmount`/`earliestDueDate`/`overdueDays`/`payableNos`，注释重写三个金额定义 |
| `yichen-erp-purchase/.../service/SubcontractService.java` | `buildView` 里 `setPaidProcessingAmount` | 改名并改为三值计算 |
| `yichen-erp-report/.../dto/SubcontractLedgerRow.java` | 字段 | 改名（不加已付/未付，见 D12） |
| `yichen-erp-report/.../mapper/SubcontractMapper.java` | SQL 列别名（77 行 `paid_processing_amount`） | 同步改名 |
| `yichen-erp-ui/src/api/purchaseSubcontract.ts` | 类型字段 | 改名 + 新增字段 |
| `yichen-erp-ui/src/api/reportSubcontract.ts` | 类型字段 | 改名 + 新增结算两个接口的类型 |
| `yichen-erp-ui/src/views/purchase/Subcontract.vue` | 219 行标签 | 「已计加工费」+ 补四项 |
| `yichen-erp-ui/src/views/report/SubcontractLedger.vue` | 90 行列 | 「已计加工费」 |
| `yichen-erp-admin/.../SubcontractLedgerTest.java` | 106 行断言 | 改用新字段名 |

## 10. 交付记录（2026-12-24 完成）

### 10.1 落地清单

| 层 | 文件 | 说明 |
|----|------|------|
| 设计 | `docs/subcontract-settlement-design.md` | 本文档（§1–§9 + 本段） |
| 采购 | `purchase/support/PaymentTerms.java`（新） | 供应商账期唯一出处：`creditDays(Long)`，null / 不存在 / 负数一律回 `DEFAULT_CREDIT_DAYS=30` |
| 采购 | `purchase/service/PurchaseReceiveService.java` | `paymentTermDays` 改为委托 `PaymentTerms`（订单级 `paymentDays` 覆盖语义原样留在本类），删掉因此不再使用的 `BaseSupplier`/`BaseSupplierMapper` 导入与 `supplierMapper` 字段 |
| 采购 | `purchase/service/SubcontractService.java` | 收货生成应付时补 `dueDate = receiptDate + creditDays(supplierId)`（补齐 M60 漏项）；`buildView` 用 `ArapService.payablesByIds` + `settledMap` 算应计/已付/未付/最早到期/逾期/应付单号 |
| 采购 | `purchase/dto/SubcontractView.java` | `paidProcessingAmount` → `accruedProcessingAmount`，新增 `settledProcessingAmount`/`unpaidProcessingAmount`/`earliestDueDate`/`overdueDays`/`payableNos` |
| 财务 | `finance/service/ArapService.java` | 新增两个**只读**方法：`payablesByIds(Collection<Long>)`（空集合返回空表，不查库）、`settledMap("PAY", ids, asOf)`（时点重放，M50 口径的唯一实现，报表不许自己写 SQL） |
| 报表 | `report/mapper/SubcontractSettlementMapper.java`（新） | `selectLines(asOf)`（收货 × 应付 LEFT JOIN，别名 `payable_found_id`）、`selectOrphanPayables(asOf)`（`NOT EXISTS` 单条 SQL 查「应付找不到收货单」） |
| 报表 | `report/dto/` 6 个（新） | `SubcontractSettlementLine` / `Row` / `Totals` / `Check` / `Response` / `SubcontractOrphanPayable` |
| 报表 | `report/service/SubcontractSettlementService.java`（新） | `summary` / `lines` / `decorate` / `aggregate` / `totals` / `check` / `normalizeAsOf`；取数不分页、不按供应商下推 |
| 报表 | `report/controller/SubcontractSettlementController.java`（新） | `GET /api/v1/reports/subcontract/settlement`、`.../settlement/lines`，方法级 `report:analysis` |
| 报表 | `report/dto/SubcontractLedgerRow.java` + `report/mapper/SubcontractMapper.java` | 台账行字段与 SQL 别名同步改名 |
| 前端 | `api/reportSubcontract.ts` | 台账行改名 + 结算两个接口的类型（6 个 interface） |
| 前端 | `api/purchaseSubcontract.ts` | 改名 + 5 个新字段 |
| 前端 | `views/purchase/Subcontract.vue` | 「已付加工费」→「已计加工费」，并补已付 / 未付 / 最早到期（含逾期天数）/ 应付单号 |
| 前端 | `views/report/SubcontractLedger.vue` | 台账列改「已计加工费」；新增第三个 tab「加工费结算」（懒加载、4 张指标卡、8 列、体检黄条、下钻抽屉、`只看未付`、截止日禁未来） |
| 测试 | `SubcontractSettlementTest`（新，15 例） | 见 10.3 |
| 测试 | `SubcontractLedgerTest` | 断言改用 `getAccruedProcessingAmount()` |
| 回归 | `yichen-drama/e2e/m62-check.mjs`（新，29 项） | 见 10.3 |

零新表、零迁移、零新权限码（复用 `report:analysis`，所以坑 49 只剩「路由 + 侧栏」两处，而本期不加页面、侧栏不动）。

### 10.2 与设计的偏差（4 条，均为真机/编码时发现后主动修）

1. **D5 的 `noDueDateCount` 删掉（不可达）**：`pur_subcontract_receipt.receipt_date` 是 `NOT NULL`，推算分支永远成立，这个计数永远为 0。按坑 45/47 的经验，**不留永远不增的计数**——从 `Line`/`Totals`/聚合/前端类型/页面标签一并删除。
2. **D11 的「0 加工费供应商也能看到」改为「整行不出现」**：真机 `SCR202612-002~006`（5 张 0 加工费）与 `SCR202612-007` 把两个供应商各撑出一行 `应计 0 / 已付 0 / 未付 0`，页面上就是两行全 0 噪声、`supplierCount` 也被算成 2。改为聚合时跳过「加工费 0 且已付 0 且无体检问题」的行；但**有问题的行照样保留**（漏挂应付 / 金额不等不能被这条过滤吞掉）。明细接口 `lines()` 不受影响，仍能下钻到那张 0 加工费的收货单。
3. **`earliestDueDate` 从「逾期分支内赋值」提到「未付 > 0 就赋值」**：首版只在 `overdueDays > 0` 的 if 里 `setEarliestDueDate`，真机上「未逾期但未付 ¥50」的供应商整列空白，用户看不出哪天该付。而同一个字段在 `SubcontractService.buildView`（详情抽屉）里是无条件算的——**同一含义两处口径不一致**，正是坑 58「一张实体两个出口两副面孔」的变体，这次是「一个字段两个出口两套算法」。
4. **`overdueDays` 保留负值语义**：明细行未到期时是「还有 N 天」（负数，真机 −30），前端两个页面都只渲染 `> 0`（其余显示 `—`），不再另造 `daysToDue` 字段——同一个数两种读法由前端一处决定。

### 10.3 测试与回归

- `SubcontractSettlementTest` **15 例**（计划 12，多出 `dueTodayIsNotOverdue`、`earliestDueDateVisibleBeforeDue`、`zeroProcessingSupplierProducesNoRow` 三例，覆盖上面 10.2 的第 2、3 条）。
- 必跑回归四类 **60 例全绿**：`SubcontractTest` 21 + `PaymentTermTest` 9 + `SubcontractSettlementTest` 15 + `SubcontractLedgerTest` 15。
- 浏览器回归 `yichen-drama/e2e/m62-check.mjs` **29 项全过**（三个 tab 齐全 / 指标卡 50-20-30 / 未逾期也显示 2027-01-23 / 抽屉含应付单号与「推算」/ `只看未付` / 截止日回退到 12-01 表为空 / 未来日期禁选 / 采购委外详情「已计·已付·未付·最早到期·应付单号」/ 无接口异常）。
- 过程中两次真机/环境教训（已写进 AGENTS.md 坑 99、坑 100）：报表行级派生列不能只在异常分支赋值；改 `report` 后必须先 `install` 再跑 `-pl yichen-erp-admin` 的测试，否则跑的是旧 jar。

### 10.4 真机验收数据（`yichen_erp`，asOf 2026-12-24）

| 步骤 | 结果 |
|------|------|
| 初始 | 1 个供应商 / 1 张收货单（`SCR202612-001`）/ 应计 50.00 / 已付 0 / 未付 50.00 / 最早到期 2027-01-23（`estimatedDue=true`，历史应付无 `due_date`）/ 体检 healthy |
| 应付页核销 20 | 已付 20.00 / 未付 30.00，`overdueAmount=0`（到期日在 30 天后） |
| 作废该核销 | 已付回 0 / 未付回 50.00（**时点重放生效**，读的是流水不是 `settled_amount`） |
| 重新核销 20 | 已付 20.00 / 未付 30.00，作为浏览器回归的截图状态 |
| 未来截止日 | `asOf=2026-12-25` → `10001 截止日不能晚于今天`（单测覆盖） |
