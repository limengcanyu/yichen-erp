# M60 委外加工（Subcontracting）设计

> 对标：SAP MM 委外采购订单（`EKKO` 项目类别 L + 组件 541/101 移动类型）、Odoo `mrp.subcontracting`（外协 BoM）、用友「委外加工单」、金蝶「委外订单」。
> 只对齐中小离散制造的核心形态：**我方供料 → 供应商加工 → 收回成品付加工费**。多道外协串联、外协 BOM 版本、加工费暂估调差不在本期（见 §8）。

## 1. 问题

现有采购链路只覆盖「买东西」：采购申请 → 采购订单 → 采购入库 → 退货 → 开票 → 应付。但离散制造里有一类完全不同的采购——**表面处理、热处理、电镀、喷涂**这类工序外协：物料还是我方的东西，只是运到供应商处加工，付出去的是「加工费」而不是「货款」。

现在的做法只能二选一，两种都错：

- 当普通采购：按成品采购入库，成本里只有加工费，**我方发出去的原材料成本彻底丢失**（存货凭空少一块、1405 与实物对不上）。
- 手工调账：拿「其他出库」把料发出去、再手工做凭证，单据链断裂，供应商处有多少料、哪些已收回、加工费付了多少，全靠 Excel。

本期补齐这条链路，并把「在外委外物资」做成账上能看见的科目（`1408`）。

## 2. 现状核实（动手前先确认，避免重复造）

| 能力 | 现状 | 本期怎么用 |
|---|---|---|
| 库存增减与批次成本 | `InventoryService.issue/increase` 已支持按批次 FIFO/FEFO 出库、返回 `IssueResult`（数量 + 金额 + 成本单价） | 发料调 `issue`，拿实际成本金额；收回调 `increase`，用算出的单位成本建批次 |
| 库存流水类型白名单 | `TransTypeScope.BOOKED_SQL` + `LABELS` 是唯一出处，`UNBOOKED` 兜底未知类型 | 新增 `SUBCON_OUT / SUBCON_IN / SUBCON_RET` 三类，**同一批进白名单 + 中文名**（坑 39/40） |
| 凭证 | `FinanceService.post` 幂等（同 bizType+bizNo 返回原凭证），每条分录必须恰好一个正数金额 | 三张凭证都走它；金额为 0 的分录不加行（坑 35） |
| 应付 | `ArapService.ensurePayable(ArapCreateRequest)`，按 `bizType + bizNo` 幂等 | 收货过账时按**加工费**生成应付，`bizType=SUBCONTRACT_RECEIPT` |
| 审批链 | `ApprovalBizType.ALL` + `ApprovalSupport` 两个 map + 各模块 `ApprovalCallback`，四处在同批改（坑 55） | 委外加工单接审批；发料/收货是作业动作，不接 |
| 会计科目 | `fin_account` 只有 1403/1405/1406，没有委外物资科目 | V65 新增 `1408 委外加工物资`（动态取号，坑 48/56） |
| 资产负债表 | `BalanceSheetService` 的「存货」行固定列 `1403/1405/1406/5001/5002/5101` | 补 `1408`，否则收到的料挂在账上而报表看不见（M51 同源） |
| BOM | ERP 侧没有 BOM（BOM 在 MES） | 组件清单在委外单上手工填，明确不从 MES 拉（§8） |

## 3. 口径（锁死）

**D1 单据形态**：一张 `pur_subcontract`（委外加工单）= 一个供应商 + N 个成品行；每个成品行下挂 M 个组件行。发料单 `pur_subcontract_issue` 与收货单 `pur_subcontract_receipt` 都是**加工单的子单据**（`subcontract_id` 外键），可多次、可部分。不建独立的「委外库存」表——实物在供应商处，账在 `1408`。

**D2 状态机**：
- 加工单：`DRAFT → SUBMITTED → APPROVED → CLOSED`，另可 `REJECTED`（回到可编辑）。只有 `APPROVED` 能发料/收货，`CLOSED` 是手工关单（还有未收完的料时提示但允许关）。
- 发料单 / 收货单：明细录完直接过账（状态 `POSTED`），草稿期可删。**不做红冲**（§8），录错就删掉重录（草稿）或走「委外退料」。
- 一份加工单可以有多张发料单、多张收货单，累计量分别落在组件行 `issued_qty/returned_qty` 与成品行 `received_qty` 上。

**D3 记账三张凭证**（科目口径与用友/金蝶一致）：

| 动作 | 分录 | 金额来源 |
|---|---|---|
| 委外发料 `SUBCON_OUT` | 借 `1408 委外加工物资` / 贷 `1405 库存商品` | 组件出库的实际成本（`IssueResult.amount`） |
| 委外退料 `SUBCON_RET` | 借 `1405` / 贷 `1408` | 按原发料单价 × 退回量 |
| 委外收货 `SUBCON_IN` | 借 `1405` / 贷 `1408` / 贷 `2202 应付账款` | 组件成本 +（加工费），两笔分开列行 |

- 贷 `1408` 的金额 = 本成品行**已发料金额**按「本次收货量 ÷ 本行订单数量」的比例转出，**最后一次收货吸收尾差**（与折旧/摊销同范式，坑 36）。这样正常损耗也自然进了成品成本（发 100 件料收回 98 件，4 元料钱全摊到 98 件上）。
- 加工费 = 本次收货量 × 行单价；`revenueTotal` 意义上的 0 金额守卫同样适用：**加工费为 0 时不生成应付**（免费打样），但凭证照记、成本照转（坑 60）。

**D4 成本单价**：收货行的 `unitCost = (转出的组件成本 + 加工费) ÷ 收货数量`，按此建库存批次（`InventoryService.increase` 带 `price`）。**不用**「平均价 + 加工费」的写法——委外批次的成本必须自带料钱，否则出库结转 COGS 会漏。

**D5 发料量约束**：`已发量 + 本次 ≤ 应发量（= qty_per_unit × 订单数量）`，超发直接 `40001` 拒绝；允许少发。组件行 `requiredQty` 落库时算好（`qty_per_unit × quantity`），订单数量改了就重算（改单只在 `DRAFT/REJECTED` 允许）。

**D6 组件清单一律手填**：不从 MES BOM 拉、不做替代料、不做「按 BOM 自动带出」。理由是 ERP 侧没有 BOM，跨系统拉 BOM 会把 ERP 反向依赖到 MES（§8 已列）。

**D7 零新科目口径争议**：组件出库贷 `1405` 而不是 `1403`——本系统入库无论物料类别都进 `1405`（V11 至今），发出必须与入账同科目，否则一边 1403 一边 1405 会对不平。`1408` 只做「在外的委外物资」，收货即清零。

**D8 审批**：`ApprovalBizType.SUBCONTRACT`，四处同批（`ALL` 白名单、`AUDIT_PERMISSION`、`BIZ_TYPE_NAME`、`PurchaseApprovalCallback`）。审批权限码 `purchase:subcontract:audit`；单据权限 `purchase:subcontract`（菜单 + 增改删 + 发料 + 收货 5 个码，动态取号，坑 48/56）。

**D9 期间关账**：发料/收货都写库存流水与凭证，所以受「期间已关账」约束（与 M43/M44 一致：`periodClosed(date)` 抛 `30004`）。加工单本身不校验期间。

**D10 无审批链时的兜底**：加工单 `SUBMITTED` 后若租户没配规则，走既有 `ApprovalEngine` 的「无规则直通」语义（M30 已定），不在本模块另写一套。

**D11 委外退料**：组件行可退（`returned_qty`），退回量 ≤ 已发量 − 已耗用量；退料单 `pur_subcontract_return` 复用同一套组件明细，凭证按 D3。**退料不回补发料统计**——`issued_qty` 是「曾发出多少」这个事实，净额算在读取侧（坑 51 同范式）。

**D12 关单守卫**：`CLOSED` 前检查「每个成品行 `received_qty ≥ quantity`」与「组件行无未退回的多余料」，两个条件都不满足时**只提示不拦**（允许「料不要了」的现实场景），提示文案写明「还有 N 件料在供应商处、金额 ¥X，关单后需手工处理」。反而硬拦的是：**存在草稿发料/收货单时不允许关单**。

**D13 列表口径**：加工单列表显示「成品 / 数量 / 已收 / 加工费单价 / 已付加工费 / 状态」，`已付` = 已过账收货单的加工费合计；组件累计发料不进列表（在详情抽屉里），避免宽表（坑 43/59）。

**D14 零新报表**：本期只出单据与账，不做「委外台账报表」（§8）。但详情抽屉里给「本单料/费/收回成本」三个小计。

**D15 数据量**：一张单成品行 ≤ 50、每行组件 ≤ 50、单次发料明细 ≤ 200，超过直接 `10001`（防止页面一次塞几千行把前端拖死）。

**D16 幂等**：发料/收货都按 `IdWorker` 生成单号 `SCL{yyyyMM}-NNN` / `SCR{yyyyMM}-NNN`（含已删行取号，坑 17），凭证 `bizNo` 用这两个单号——重复提交同一张单不会重复记账（`FinanceService.post` 幂等）。

## 4. 数据模型（V65）

```sql
-- 委外加工单
pur_subcontract(id, tenant_id, doc_no, supplier_id, subcontract_date, status,
                total_processing_amount, remark, 审计字段, version, deleted)
pur_subcontract_item(id, ..., subcontract_id, line_no, material_id, quantity,
                     unit_price, received_qty, issued_component_amount, remark)
pur_subcontract_component(id, ..., item_id, line_no, material_id,
                          qty_per_unit, required_qty, issued_qty, returned_qty, remark)
-- 发料 / 收货 / 退料
pur_subcontract_issue(id, ..., doc_no, subcontract_id, issue_date, status,
                      total_cost_amount, remark)
pur_subcontract_issue_item(id, ..., issue_id, component_id, material_id, batch_no,
                           quantity, cost_amount, unit_cost, remark)
pur_subcontract_receipt(id, ..., doc_no, subcontract_id, receipt_date, status,
                        component_cost_amount, processing_amount, total_amount, remark)
pur_subcontract_receipt_item(id, ..., receipt_id, item_id, material_id, batch_no,
                             quantity, component_cost_amount, processing_amount,
                             unit_cost, remark)
pur_subcontract_return(id, ..., doc_no, subcontract_id, return_date, status,
                       total_cost_amount, remark)
pur_subcontract_return_item(id, ..., return_id, component_id, material_id, batch_no,
                            quantity, cost_amount, unit_cost, remark)
```

- 全部 `extends BaseEntity`（`id` 雪花、`tenant_id`、`version`、审计字段、`deleted`、**`remark` 必须建**——M59-B 就栽在子表漏 `remark`）。
- 唯一索引：`uk_pur_subcontract_doc_no(tenant_id, doc_no) WHERE deleted=FALSE`，发料/收货/退料同形。
- 索引：`subcontract_id`、`material_id`、`status`、`subcontract_date`。
- 科目种子：`1408 委外加工物资`（`ASSET`，`cash_flow_category='OPERATING'`），`INSERT ... WHERE NOT EXISTS` + `MAX(id)+1` 动态取号，**一行一条**（坑 56）。
- 权限种子：`purchase:subcontract` 菜单 + `:edit / :delete / :submit / :audit / :issue / :receive` 六个按钮，动态取号；ADMIN 角色授权用 `ROW_NUMBER()` 幂等（坑 48）。

## 5. 接口（`/api/v1/purchase/subcontracts`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/` | 分页（关键字 = 单号/供应商/物料；状态；日期区间） |
| GET | `/{id}` | 详情（头 + 成品行 + 组件行 + 发料/收货/退料记录 + 三个小计） |
| POST / PUT | `/`、`/{id}` | 新建/改单（仅 `DRAFT/REJECTED`） |
| DELETE | `/{id}` | 删除（仅 `DRAFT/REJECTED`，坑 18） |
| POST | `/{id}/submit` | 提交审批 |
| POST | `/{id}/close` | 关单（D12 守卫） |
| POST | `/{id}/issues` | 发料过账（明细：`componentId / quantity / batchNo?`） |
| POST | `/{id}/returns` | 退料过账 |
| POST | `/{id}/receipts` | 收货过账（明细：`itemId / quantity`） |

审批走既有 `/api/v1/workflow/**`（`approve/reject`），本模块不新增审批接口。全部 `@PreAuthorize` 按 D8 的权限码。

## 6. 前端

新增页面 `views/purchase/Subcontracts.vue` + `api/purchase.ts` 追加 + `router/index.ts` 一条 + `layout/Index.vue` 手写 `menus` 加「委外加工」（**三处齐，坑 49**）。

- 列表：单号 / 供应商 / 状态 / 加工单日期 / 成品 / 数量 / 已收 / 加工费 / 已付加工费 / 操作（提交 / 关单 / 删除）。
- 详情抽屉（宽 1000px，三段）：① 成品行（含「已发料金额 / 已收数量」）② 组件行（应发 / 已发 / 已退 / 差额）③ 发料 · 收货 · 退料记录（三个 tab，带单号与金额）。
- 发料弹窗：按组件行列出「待发量」，填本次数量与批次（可空 = 自动取批），实时算「预计成本」需要后端预览接口——**本期不做预览**，过账后看结果（§8）。
- 列宽先算总和再落（坑 43/59/91）：12 列定宽合计控制在 1180px 内。

## 7. 测试计划（`SubcontractTest`，18 例）

1. 建单：成品行 + 组件行落库，`requiredQty = qtyPerUnit × quantity`
2. 改单重算 `requiredQty`；`APPROVED` 后禁止改单
3. 提交 → 审批通过 → `APPROVED`；驳回 → `REJECTED` 可再改
4. 非 `APPROVED` 发料被拒
5. 发料过账：库存减、`SUBCON_OUT` 流水、凭证 借 1408 / 贷 1405、金额 = 出库实际成本
6. 发料超发被拒（`issued + 本次 > required`）
7. 发料累计 `issued_qty` 正确，多次发料累计不覆盖
8. 组件库存不足被拒（沿用 `InventoryService` 的错误码）
9. 收货过账：`SUBCON_IN` 入库、批次单位成本 =（组件成本 + 加工费）÷ 数量
10. 收货凭证三行：借 1405（合计）/ 贷 1408（组件）/ 贷 2202（加工费）
11. 收货生成应付（`SUBCONTRACT_RECEIPT`，金额 = 加工费），加工费为 0 时不生成
12. 部分收货：按数量比例转组件成本，最后一次收货后 `1408` 归零（含尾差）
13. 损耗场景：发 100 件料收 98 件，成品单位成本含全部料钱、`1408` 仍有余额（未关单）
14. 退料：`SUBCON_RET` 流水 + 凭证反向 + `returned_qty` 增加、`issued_qty` 不变
15. 退料超量被拒（`退回 > 已发 − 已耗用`）
16. 已关账期间发料被拒（`30004`）
17. 关单：有草稿单时拒绝；未收完时允许但返回提示文案
18. 资产负债表「存货」行含 `1408`（发料后、收货前能看到在外物资）
19. 期间关账检查不新增项（委外凭证就是普通凭证，`PeriodCloseChecklist` 不需要新 code）

## 8. 不做清单（10 条）

1. **多道外协串联**（A 供应商粗加工 → B 供应商精加工）——一张单一个供应商，串联就开两张单。
2. **委外 BOM 版本 / 从 MES 拉 BOM / 替代料**——组件手填（D6）。
3. **加工费暂估与调差、加工费价格历史**。
4. **委外不良品让步接收 / 返工**——不良就少收，损耗进成品成本（D3）。
5. **供应商处库存盘点**——不在账内的实物不盘点，靠发料/退料/收货三个数对账。
6. ~~**委外台报账表、按供应商的在外物资余额表**（用「存货估值 + 1408 明细账」代替）~~——**M61 已补做**（`docs/subcontract-ledger-design.md`）：估值与 1408 明细账都只有物料维度，答不了「哪个供应商还欠我多少料」。
7. **发料前的成本预览接口**（要预览就得先把批次选好，等于把出库逻辑复制一遍）。
8. **委外单 Excel 导入导出**。
9. **外币加工费、税率/含税价**（全系统统一不含税）。
10. **发料 / 收货单的红冲**——草稿可删，已过账录错就开反向的退料单（与 M18「作废 vs 删除」同一条线，坑 18）。

## 9. 自审

**Q1：为什么把「发料」做成借 1408 而不是直接借 5001 生产成本？**
借 5001 会让在制品虚增：料在供应商处、还没加工完，实务上属「委托加工物资」（SAP 也是单独科目）。放 1408 的另一个好处是资产负债表能一眼看到「在外有多少料」，这正是现在最缺的信息。

**Q2：收货时组件成本按「本行已发料金额 × 本次收货量 ÷ 订单数量」，如果组件有剩余没收回怎么办？**
那是「料不要了」的场景：关单前提示在外的数量与金额（D12），关单后 1408 余额仍在，由财务手工处理。**不做自动清理**——自动把余额冲进 6401 会把「管理问题」变成「成本」，用户在利润表上看不出来。

**Q3：为什么发料/收货不接审批？**
审批是为了「商务决策」（要不要买、价钱合不合适）。发料是仓管按已批准的加工单执行，收货是检验合格后入库，都属于执行动作；给它们加审批会让仓库每发一次料就卡一次，中小企业一定绕过去（私下发料）。这条与 M30 接入 9 类单据时的判断一致：**接审批的都是「会改变对外承诺」的单据**。

**Q4：加工费和料钱混在一个凭证里，财务能拆开看吗？**
能——`pur_subcontract_receipt` 上 `component_cost_amount` 与 `processing_amount` 分两列，凭证也是分开的两条贷方。凭证摘要写明「委外收货 组件/加工费」。

**Q5：`issued_qty` 与 `returned_qty` 为什么不像销售退货那样只留累计量？**
正是坑 51 的结论：`issued_qty` 是「曾发出多少」的事实，退料另立 `returned_qty`，净额（在外的量）= `issued − returned − 已耗用` 在读取侧算。混写会让「到底发过多少」随退料漂移。

**Q6：一张加工单多个成品行时，发料成本怎么分到成品行？**
组件行挂在成品行下（`item_id`），天然分开——同一物料给两个成品行用就填两行组件。不做「共享组件池」。

**Q7：为什么不复用采购订单 + 项目类别（SAP 的做法）？**
SAP 用「采购订单 + 项目类别 L + 组件」一套对象承载，很优雅，但本项目采购订单已被「请购 → 订单 → 入库 → 退货 → 开票」这条链占满，硬塞委外会让 `PurchaseOrderService` 里到处是 `if (委外)` 分支。独立单据的代价是多两套 CRUD，收益是两条链互不影响——与 M48 报价单不复用销售订单同一判断。

**Q8：`SubcontractTest` 18 例够吗？**
覆盖了「建单 → 审批 → 发料 → 部分收货 → 收完 → 退料 → 关单 → 报表含 1408」全链路，以及五个守卫（超发/超退/库存不足/关账/草稿不能关单）。缺的是并发（两个仓管同时发同一组件）——本期用 `updateById` 返回 0 行报错兜（坑 52 的做法），不加专门用例。

## 10. 交付记录

### 10.1 落地范围（2026-12-24）

| 层 | 内容 |
|----|------|
| 迁移 | `V65__subcontracting.sql`：9 张表（`pur_subcontract` + `_item` + `_component` + `_issue` + `_issue_item` + `_receipt` + `_receipt_item` + `_return` + `_return_item`）、科目 `1408 委外加工物资`、7 条权限（`purchase:subcontract` + `:edit` / `:delete` / `:submit` / `:audit` / `:issue` / `:receive`）、ADMIN 幂等授权 |
| 后端 | 9 实体 + 9 Mapper（4 个带 `selectMaxDocNoIncludeDeleted`）+ 8 DTO + `SubcontractService` + `SubcontractController`（12 个接口，含 `/approve`、`/reject`） |
| 审批 | `ApprovalBizType.SUBCONTRACT` + `ALL` 白名单、`ApprovalSupport` 两处映射、`PurchaseApprovalCallback` 四处同批（坑 55） |
| 记账 | `TransTypeScope` 加 `SUBCON_OUT / SUBCON_IN / SUBCON_RET` 与中文名；`BalanceSheetService` 存货行补 `1408` |
| 前端 | `views/purchase/Subcontract.vue`（列表 + 新建/编辑抽屉含成品行与组件展开行 + 详情抽屉含成品/组件/发料/收货/退料三页签 + 发料/收货/退料弹窗）、`api/purchaseSubcontract.ts`、路由 `purchase/subcontracts`、侧栏「委外加工」（坑 49 三处齐） |

### 10.2 与设计稿的偏差（实施中修正）

| # | 设计稿 | 实际 | 原因 |
|---|--------|------|------|
| 1 | §4 头表未列 `warehouse_id` | 补 `warehouse_id`（发料/收料仓库） | 发料要从固定仓库出、收货回同一仓库，缺它发料得让用户每次选仓 |
| 2 | §3 发料/收货/退料「草稿期可删」 | 无草稿态，过账即 `POSTED`，不可删 | 子单据一过账就动库存与凭证，留一个「可删草稿」得多写一套冲销；与采购入库单一致 |
| 3 | §7 第 13 例「损耗场景成品单位成本含全部料钱」 | 按比例转出：单位成本 =（已发料金额 × 本批收货量 ÷ 订单数量 + 加工费）÷ 本批数量；料钱余额留 1408，由关单提示兜底 | 「全料钱摊到少量成品」会把损耗料钱算进存货；余额留在 1408 才有据可查 |
| 4 | 取号只写「SC{期间}-NNN」 | 子单据 `SCL/SCR/SCT{期间}-NNN`，且 `nextDocNoOf` 只认纯数字后缀 | 首版子单号写成 `SCL202612--001`（期间段自带 `-` 又补一个）；脏号 `-01` 被 `parseInt` 当 −1 解析，序列退化成 `-000`（新坑，见 AGENTS.md） |
| 5 | §3 未提「已付加工费」口径 | `paidProcessingAmount` 改为只累加收货单 `processing_amount` | 收货单金额含转出的料钱，原实现把料钱算成加工费 |

### 10.3 测试与回归

- `SubcontractTest` 21 例（原 19 + 新增「审核按钮草稿即通过、关单后不能再审核」与「子单号无双横线且符合 `[A-Z]{3}yyyyMM-\d{3}`」）。
- 浏览器回归 `yichen-drama/e2e/m60-check.mjs` 30 项全绿：侧栏入口、列表回填（供应商/成品摘要/加工费/状态）、新建抽屉（成品行 + 展开行加组件后**不再自动收起**）、保存→审核→发料→收货→关单全链路、子单号格式、在供应商处归零、凭证号、无接口/页面异常。截图 `e2e/m60-subcontract.png`、`e2e/m60-subcontract-form.png`。

### 10.4 真机验收（2026-12-24）

单据 `SC202612-001`：成品 `MAT-FAR-001 × 10`、组件 `MAT-LT-005 × 2/件`（备料 200 @ 12.50）。
- 发料 20 → 库存 180、`SCL202612-001`、凭证 `PZ20261224-069`（借 1408 250.00 / 贷 1405 250.00）。
- 收货 10 → 凭证 `PZ20261224-070`：借 1405 300.00（组件 250 + 加工费 50）、贷 1408 250.00、贷 2202 50.00；成品 `DEFAULT` 批次 10 @ 30.00；应付仅 50.00。
- `outsideMaterialAmount` 250 → 0；关单提示未收完时给出「还有 10 件未收回；还有 ¥250.00 的料在供应商处」。
- 退料 0 件被拒（10001 退料数量必须大于 0），符合预期。
