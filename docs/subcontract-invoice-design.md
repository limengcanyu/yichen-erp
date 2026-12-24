# M63 委外加工费的「票」：进项总额票可红冲 + 结算页已开票/未开票

> 立项日期：2026-12-24　状态：设计待确认
> 前置：M60 委外加工（收货生成 2202 应付）、M62 委外加工费结算（应计/已付/未付）、M46 红字发票

## 1. 问题

M62 把「已计 / 已付 / 未付」闭环了，**「票」这条线还有两个洞**，一个是要命的：

1. **（硬缺陷）进项「总额票」永远不能红冲**：`InvoiceService.createRed` 第 232 行有一道无条件守卫——

   ```java
   if (originalItems.isEmpty() && "INPUT".equals(original.getInvoiceType())) {
       throw ... "原发票没有明细行，红冲后无法回退入库行已开票数量，请先按入库行重新开票"
   ```

   而这句守卫防的事情（回退入库行已开票数量）在原票**没有明细行**时根本不存在——`applyInvoicedQty` 对空明细直接 `return`。后果是：**进项发票只要不是「按入库行」开的，就没有任何纠错通道**——当月还能作废，跨月就是死局（作废被「跨月不能作废」拦、红冲被这道守卫拦），`fin_payable.invoiced_amount` 被永久占着，这张应付再也开不出票。
   委外加工费**只能按总额开**（下面第 2 条），所以这条缺陷是委外这条线**必然踩到**的，不是理论问题。销售侧的总额票（`outputRedDecreasesReceivableInvoiced`）是通的，说明拦的是「进项 + 无行」这个组合，不是技术限制。

2. **委外收货单没有行表，只能按总额开票**：`pur_subcontract_receipt` 是头级一个 `processing_amount`，没有 `_item`。所以「按入库行开票」这条路对委外天然不成立——这不是要修的，是要承认的（见 §7 不做清单第 1 条）。

3. **（可见性）结算页只看得到钱、看不到票**：M62 的「加工费结算」有应计/已付/未付，但财务最常问的另一句是「**这张单的票收到没有**」。`fin_payable.invoiced_amount` 早就有了，应付页也显示「已开票」，但委外这条线上没有任何地方能看到——用户必须去「财务 → 发票」按单号翻。

一句话：**委外加工费现在「能开票」，但开错了改不了（P1），开没开也看不出来（P3）**。

## 2. 现状核实（动手前已查）

| 事实 | 位置 |
|------|------|
| 进项发票的 `targetId` 就是 `fin_payable.id`，额度 = `amount − invoiced_amount`，**不校验 `bizType`** | `InvoiceService.loadTarget` / `ensureWithinLimit` |
| 所以**委外应付已经能按总额开进项票**，M62 说的「委外进不了发票」只对「按入库行开票」成立 | `InvoiceService.create`（无按行时不碰 bizType） |
| 逐笔硬编码 `PURCHASE_RECEIVE` 的 4 处：按行开票、列表「来源采购订单」两跳筛选、`fillPurchaseOrderNo`、`openReceiveLines` | `InvoiceService` 111 / 509 / 520 / 570 行 |
| 红冲总额票的「金额路径」其实已经写好了：`originalItems.isEmpty()` → `total = 原票金额`、`items` 空 | `createRed` 248 行 |
| 冲减 `invoiced_amount` 与作废回滚都在 `issue` / `voidInvoice`，带 `version` 乐观锁 | `updateTargetInvoiced` |
| 红冲上限 = 原票金额 − 已开红字（只算 `ISSUED`），单号前缀 `HZ` | `redLimitOf` |
| 发票列表已有「来源单据」列 = `sourceNo` = 应付的 `bizNo`（委外时就是收货单号 `SCR…`），**P3 的溯源基本够用，缺的只是「开到哪一步」** | `Invoice.vue:41` |
| `FinInvoice` 有 `invoiceDate`（税局开票日）、`issuedTime`、`status`（`DRAFT`/`ISSUED`/`VOID`）、`direction` | `FinInvoice` |
| M62 结算明细行已带 `payableId / payableNo / payableAmount`，只差开票两列 | `SubcontractSettlementLine` |

## 3. 口径（D1–D9）

- **D1 去掉「进项红冲必须有明细行」的无条件守卫**：原票无明细 → 红字也无明细，只回冲 `fin_payable.invoiced_amount`。守卫改成「原票**有**明细且明细带 `receiveItemId` 时」才要求行级回退（那是 `applyInvoicedQty` 自己会做的事）。
- **D2 总额票允许部分红冲，只按金额**：`amount ≤ 原票金额 − 已开红字`。不允许给总额票「造明细行」——没有原行可引用，凭空造行等于编账。有明细的原票仍只走行路径（数量上限照旧）。
- **D3 红冲的其他守卫一条不动**：原票必须 `ISSUED`、红字不能再红冲、跨月只能红冲不能作废、同一退货单不能重复红冲、退货单金额上限。
- **D4 结算页与委外详情新增两个数**：
  - 已开票 `invoicedProcessingAmount` = 该收货单对应应付的**发票净额按 asOf 重放**
  - 未开票 `uninvoicedProcessingAmount` = 应计 − 已开票（可为负，表示「票比账多」，不抹平）
- **D5 已开票必须按发票表重放，不读 `invoiced_amount`**（坑 63 同源：那是当前值、没有历史）：`fin_invoice` 里 `status='ISSUED'`、`coalesce(invoice_date, created_time::date) <= asOf`，`NORMAL` 加、`RED` 减。作废（`VOID`）自然不计入。
- **D6 四个数并列且无包含关系**：应计 / 已开票 / 已付 / 未付。**已开票 ≠ 已付**——先票后款、先款后票都合法，页面脚注写清，不合并成「已结算」。
- **D7 `invoiced_amount` 与发票净额的单笔对账进体检**：结算页体检加第四项 `invoicedMismatch`（只对委外收货生成的应付，容差 1 分）。这条能抓住 P1 修好之前留下的脏数据，也是「发票表重放」与「应付当前值」两个口径的守卫。
- **D8 委外详情 `SubcontractView` 同步加 `invoicedProcessingAmount` / `uninvoicedProcessingAmount`**，与结算页同算法同出处（坑 99：一个字段两个出口两套算法是硬伤）。
- **D9 只读**：本期不开票、不作废、不红冲的入口都还在「财务 → 发票」；结算页只显示状态 + 一行说明。

## 4. 数据模型

**零新表、零迁移、零新权限码**（复用 `report:analysis`；发票页不动路由与侧栏）。

## 5. 实现清单

| 层 | 文件 | 改动 |
|----|------|------|
| 财务 | `finance/service/InvoiceService.java` | `createRed` 去掉无条件守卫（D1）；`createRed` 里「原票无明细」时明确走金额路径并把注释写清（D2） |
| 财务 | `finance/mapper/FinInvoiceMapper.java`（或新增只读查询） | 新增「按应付 id 批量取发票净额」的条件聚合：`SUM(CASE WHEN direction='NORMAL' THEN amount ELSE -amount END)`，带 `status='ISSUED'` 与 asOf 条件 |
| 财务 | `finance/service/ArapService.java` | 新增只读 `Map<Long, BigDecimal> invoicedMap(Collection<Long> payableIds, LocalDate asOf)`（与 M62 的 `settledMap` 并列，报表唯一出处） |
| 采购 | `purchase/service/SubcontractService.java` + `purchase/dto/SubcontractView.java` | `buildView` 补已开票/未开票（D8） |
| 报表 | `report/service/SubcontractSettlementService.java` | `decorate` 补 `invoicedAmount`/`uninvoicedAmount`；`aggregate`/`totals` 累加；体检加第四项（D7） |
| 报表 | `report/dto/`：`SubcontractSettlementLine` / `Row` / `Totals` / `Check` | 加 `invoicedAmount`、`uninvoicedAmount`、`invoicedMismatchCount`、`invoicedMismatch[]` |
| 前端 | `api/reportSubcontract.ts` / `api/purchaseSubcontract.ts` | 类型加字段 |
| 前端 | `views/report/SubcontractLedger.vue` | 指标卡 4→5（应计 / 已开票 / 已付 / 未付 / 其中逾期）；供应商表加「未开票」列；下钻抽屉加「已开票 / 未开票」两列与 `amountMismatch` 旁的开票标记；脚注写四个数关系 |
| 前端 | `views/purchase/Subcontract.vue` | 详情抽屉补「已开票 / 未开票」两项 |
| 测试 | `SubcontractInvoiceTest`（新，约 14 例） | 见 §6 |
| 回归 | `CreditNoteTest`（13 例）、`InvoiceVerificationTest`、`SubcontractSettlementTest`（15）、`SubcontractTest`（21）、`PaymentTermTest`（9） | 必跑 |

## 6. 测试计划（14 例）

| # | 用例 | 断言要点 |
|---|------|----------|
| 1 | 委外应付按总额开票 | 应付 `invoiced_amount` +金额；发票 `sourceNo` = 收货单号 |
| 2 | 超额开票 | `10001`，提示剩余额度 |
| 3 | **总额票整单红冲（P1 回归位）** | 能建出红字、`items` 为空、`invoiced_amount` 归零 |
| 4 | 总额票部分红冲 30 | `invoiced_amount` 剩 70；红字金额 30 |
| 5 | 红冲超额度 | `10001`，提示可红冲额度 |
| 6 | 红冲后再开票 | 额度释放，可再开 70 |
| 7 | 作废红字票 | `invoiced_amount` 回到原票金额 |
| 8 | 进项按行票红冲仍走行路径 | 行已开数量回退，`items` 非空（防 D2 改坏既有路径） |
| 9 | 结算页已开票/未开票 | 应计 50、开 20 → 已开票 20、未开票 30 |
| 10 | asOf 重放：发票日期在 asOf 之后 | 历史 asOf 已开票为 0 |
| 11 | asOf 重放：红字在 asOf 之后开出 | 历史 asOf 仍是已开票原额 |
| 12 | 作废发票不计入已开票 | `VOID` 排除 |
| 13 | 委外详情与结算页一致 | 同一个数两处相等（D8） |
| 14 | 体检第四项 | 手工把 `invoiced_amount` 改成 99 → `invoicedMismatchCount=1` |

## 7. 不做清单（8 条）

1. **委外按收货行开票**：收货单是头级金额（无 `_item` 表），要做就得改 M60 的数据模型；委外已能按金额部分开票，行级只多「粒度」不增加能力。
2. **税率 / 含税价 / 税额**：全系统统一不含税（M48 已否决）。
3. **专票 / 普票、发票号分行、币种**：一张票一个号码一种币，与现有模型一致。
4. **一张发票跨多张应付合并开**：`targetId` 单值模型，改动面覆盖发票、红冲、核销，收益低。
5. **「已开票」进 2202 或生成凭证**：发票登记不记账（M46 已定，进项税没有科目体系前不碰）。
6. **结算页按开票状态筛选**：先给「未开票」列，等真机确有需要再加筛选（避免与 `只看未付` 组合出四种语义）。
7. **Excel 导入导出 / 发票批量登记**。
8. **与税局、航信、电子发票平台对接**。

## 8. 自审（Q1–Q8）

- **Q1 为什么不在 `invoiced_amount` 上加「已开票历史」而要读发票表？** 加一列历史就是再造一张流水表；`fin_invoice` 本身就是流水（正票 + 红字 − 作废排除），重放口径与 M50 账龄、M62 已付完全一致，坑 63 的教训一致。
- **Q2 去掉守卫后，会不会出现「红字冲了行、行数量没回退」？** 只有原票**有**明细时才会走行回退（`applyInvoicedQty` 按 `receiveItemId` 累加），没有明细时没有行可回退——这正是原守卫写错的地方。
- **Q3 总额票部分红冲是否会让「红字 > 原票某一行」这种不成立的关系出现？** 总额票没有行，关系只在头金额上：`Σ 红字 ≤ 原票金额`（`redLimitOf` 保证）。有明细的票仍按行数量校验。
- **Q4 并发：两个人同时给同一张应付开票？** 额度校验 + `version` 乐观锁（`updateTargetInvoiced` 更新 0 行抛 `INVALID_DOC_STATUS`），M46 已有，本期不动。
- **Q5 已开票为什么不能简单读 `fin_payable.invoiced_amount`？** 它是当前值。用户把截止日调到 11-30，读当前值会把 12 月的票算进 11 月（坑 63 原样复现）。
- **Q6 四个数会不会让用户更糊涂？** 应计（欠过多少）/ 已开票（票到了多少）/ 已付（钱付了多少）/ 未付（还欠多少钱），脚注一句「已开票与已付互不包含」。财务本来就要这四个。
- **Q7 体检第四项会不会因为「历史脏数据」让真机一直红？** 是黄色提示不是报警（同 M52/M61 态度），且只覆盖 `SUBCONTRACT_RECEIPT`；真机当前委外应付 `invoiced_amount` 全为 0、也无委外发票，预期 healthy。
- **Q8 purchase 模块缺失时报表怎么办？** 结算报表本来就在 report 模块、通过 `ArapService` 取数，不依赖 purchase 的 SPI；`invoicedMap` 只查财务自己的表，无 `ObjectProvider` 多实现歧义（坑 53 不涉及）。

## 9. 影响面（改动会不会碰坏既有）

| 既有能力 | 影响 | 处理 |
|----------|------|------|
| 进项按入库行开票 / 红冲 | 不动 | 用例 8 锁住 |
| 销项总额票红冲 | 不动（本来就是通的） | `CreditNoteTest` 13 例必跑 |
| 发票作废（当月/跨月守卫） | 不动 | 同上 |
| M62 结算页（应计/已付/未付/逾期/体检三项） | 只加列与第四项体检 | `SubcontractSettlementTest` 15 例必跑 |
| 委外详情抽屉 | 只加两项 | `SubcontractTest` 21 例必跑 |
| 应付页「已开票」 | 不动（当前值语义正确） | — |
| e2e `m62-check.mjs` | 指标卡从 4 张变 5 张、表头多「未开票」 | 同步改 m62 脚本并在 M63 复跑；新写 `m63-check.mjs` |

## 10. 交付记录（M63 实际落地）

### 10.1 落地清单

**新增（2）**

| 文件 | 作用 |
|------|------|
| `yichen-erp-finance/.../dto/InvoiceNetRow.java` | 发票净额按应付分组的一行（`targetId` + `netAmount`），只给 `sumInputInvoicedByPayables` 用 |
| `yichen-erp-admin/src/test/java/com/yichen/SubcontractInvoiceTest.java` | 14 例：开票 2 / 红冲 6 / 与结算页对齐 6 |

**修改（10，无迁移、无新权限码）**

| 文件 | 改动 |
|------|------|
| `yichen-erp-finance/.../mapper/FinInvoiceMapper.java` | 新增 `sumInputInvoicedByPayables(ids, asOf)`：`SUM(NORMAL − RED)`、`status='ISSUED'`、`COALESCE(invoice_date, created_time::date) <= asOf`、按 `target_id` 分组 |
| `yichen-erp-finance/.../service/ArapService.java` | 注入 `FinInvoiceMapper`，新增 `invoicedMap(payableIds, asOf)`（空集合直接返回空 Map，不查库） |
| `yichen-erp-finance/.../service/InvoiceService.java` | **删掉 `createRed` 里「进项票必须有明细行」的无条件守卫**（D1 的全部代码改动就是删这一段） |
| `yichen-erp-purchase/.../dto/SubcontractView.java` | 加 `invoicedProcessingAmount` / `uninvoicedProcessingAmount` |
| `yichen-erp-purchase/.../service/SubcontractService.java` | `buildView` 用 `invoicedMap` 求和，与结算页同算法（D8） |
| `yichen-erp-report/.../mapper/SubcontractSettlementMapper.java` | `selectLines` 多选 `p.invoiced_amount`（体检第四项要比「应付当前值 vs 发票净额」） |
| `yichen-erp-report/.../dto/SubcontractSettlementLine.java` | 加 `invoicedAmount` / `uninvoicedAmount` / `payableInvoicedAmount` / `invoicedMismatch` |
| `report/dto/SubcontractSettlementRow.java`、`...Totals.java`、`...Check.java` | 行与合计加 `invoicedAmount` / `uninvoicedAmount`；体检加第④项 `invoicedMismatchCount` + `invoicedMismatch[]` |
| `yichen-erp-report/.../service/SubcontractSettlementService.java` | `decorate` 一次性取 `invoicedMap` 并算未开票、判第④项；`aggregate` / `totals` 累加；`check` 第四项；`healthy` 加一项 |
| `yichen-erp-ui/src/api/reportSubcontract.ts`、`api/purchaseSubcontract.ts`、`views/report/SubcontractLedger.vue`、`views/purchase/Subcontract.vue` | 类型补字段；结算页指标卡改 5 张（flex 等宽，逾期收进未付卡副标题）、供应商表与下钻抽屉加「已开票 / 未开票」、体检黄条加第四条、脚注写四数互不包含；委外详情加「已开票 / 未开票」 |

### 10.2 与原设计的偏差

1. **指标卡最终 5 张，不是 6 张**：设计想「应计 / 已开票 / 未开票 / 已付 / 未付 / 其中逾期」六数并列，实际 Element Plus 栅格没有 5 等分（24 不被 5 整除，6 张挤在 1560px 下每张 ~230px 会把 `¥12,345.00` 折行）。落地改用 flex 等宽 5 张，把「其中逾期」写进「未付」卡副标题——逾期本来就是未付的子集，放同一张卡语义更准。
2. **总额票部分红冲：`uninvoicedAmount` 允许为负**：`redLimitOf` 只挡「红字 ≤ 原票金额」，两张不同的票各自红冲到额度上限时，合计净额可能低于 0（业务上不多见但要能显示）。页面用 `warn` 标色而非 `danger`，体检第四项不把这种情况算脏（它比的是应付当前值 vs 发票净额，两者同为负也相等）。

### 10.3 测试与回归（实际执行）

**新增 `SubcontractInvoiceTest` 14 例全绿**（`/tmp/m63-test3.log`，52.5s）

| # | 用例 | 锁住什么 |
|---|------|---------|
| 1 | `inputInvoiceOnSubcontractPayable` | 委外应付按总额开票：来源单号是收货单号、无明细行、`invoiced_amount` 累加 |
| 2 | `invoiceOverPayableRejected` | 超额开票 → 10001，提示剩余额度 |
| 3 | `redOnTotalInvoiceWorks` | **总额票整单红冲能建出来**（M63 修的硬缺陷），红后 `invoiced_amount` 归零 |
| 4 | `partialRedOnTotalInvoice` | D2：总额票只冲 30，净额 20 |
| 5 | `redOverLimitRejected` | 超可红冲额度 → 10001 |
| 6 | `redReleasesInvoiceLimit` | 红冲后额度释放，可再开 |
| 7 | `voidRedRestoresInvoiced` | 红字作废把冲掉的加回来 |
| 8 | `redOnLineInvoiceStillUsesLines` | **有明细的原票仍走行路径**（红字复制明细），D2 没把既有路径吞掉 |
| 9 | `settlementShowsInvoiced` | 应计 50 / 开 20 → 已开票 20、未开票 30、未付仍 50（四数互不包含） |
| 10 | `invoicedReplaysByInvoiceDate` | asOf 在开票日之前 → 历史时点已开票 0 |
| 11 | `redAfterAsOfDoesNotAffectHistory` | 红字晚于 asOf → 历史看到原票金额 |
| 12 | `voidedInvoiceExcluded` | 作废票不计入已开票 |
| 13 | `detailMatchesSettlement` | 委外详情与结算页同算法（坑 99 防复现） |
| 14 | `checkDetectsInvoicedMismatch` | 体检第四项：手工改脏 `invoiced_amount` → 计数 1、行标问题 |

**回归 62 例全绿**（`/tmp/m63-reg1.log`）：`SubcontractTest` 21 + `PaymentTermTest` 9 + `SubcontractSettlementTest` 15 + `InvoiceVerificationTest` 4 + `CreditNoteTest` 13。发票侧两道守卫被改过，`CreditNoteTest`（销项红冲 13 例）与 `InvoiceVerificationTest` 必须跑，两轮均绿。

**真机第一次跑就找出 D2 的实现缺口**：整单红冲通过，`amount=5` 的部分红冲被「红冲总额与明细行合计不一致（明细合计 20.0000）」挡住——无明细分支的 `total` 仍取原票金额。修 `createRed` 两处（`total` 取 `req.amount` 缺省回原票金额；一致性校验只在有明细时生效），重建后真机通过。已记入 AGENTS.md 坑 101。

**浏览器回归**：`e2e/m63-check.mjs` 19 项全 OK；`e2e/m62-check.mjs` 按新表头/新卡片同步后复跑 29 项全 OK。

### 10.4 真机数据（2026-12-24）

| 项 | 值 |
|----|-----|
| 委外应付 | `YF20261224-001`（`id=2135924446584684545`）金额 50，来源 `SCR202612-001` |
| 开进项票 | `JX20261224-001` 20 元（`2026-12-24` 签发，无明细行） |
| 红字票 | `HZ20261224-001` 5 元（D2 部分红冲，签发后作废通道不动） |
| 应付 `invoiced_amount` | 15（50 的票开 20、冲 5 的净额） |
| 结算接口 | 应计 50 / 已开票 15 / 未开票 35 / 已付 20 / 未付 30 / 逾期 0 |
| 体检 | `healthy=true`，四项计数全 0 |
| 下钻明细 | `SCR202612-001` 加工费 50、已开票 15、未开票 35、已付 20、未付 30、`invoicedMismatch=false`；`SCR202612-002~006`（加工费 0）全 0 且不占供应商行 |

**时点口径的真机验证**：把 `asOf` 改成 `2026-12-01`，同一页面变成「应计 0 / 已开票 0 / 未付 0」——发票日与收货日都在之后，说明重放口径生效（不是读当前值）。
