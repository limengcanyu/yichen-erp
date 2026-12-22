# M49 采购报价单（Supplier Quotation）设计

> 里程碑：M49 ｜ 迁移：`V57__purchase_quotation.sql` ｜ 状态：设计待确认
> 对标：SAP `ME41`（询价单 RFQ）/ `ME47`（维护报价 ME47）/ 报价比价 `ME49`；Odoo `purchase.order` 的 RFQ 状态阶段；用友/金蝶的「采购报价单 + 比价」
> 与 M48 的关系：**互为镜像**（销售报价 → 销售订单 / 采购报价 → 采购订单），实现模式复用，但有 **3 处刻意不同**（见 §4.3、§5-②、§5-⑧），照抄 M48 会出错

## 1. 缺口

采购链路的入口是「请购单」，但请购单只有「要什么、要多少、什么时候要」，没有价格；采购订单的价格只能**手填**。这带来三个实际缺口：

1. **没有询价痕迹**：采购员打电话问了三家，价格记在微信/Excel 里，系统里查不到「当时问过谁、报价多少」。审计要追「这个价怎么来的」时无据可依。
2. **没有比价依据**：同一物料今天有几家报价、哪家更便宜，只能凭记忆。
3. **没有价格时效**：报价是「有效期」概念（钢材一周一价、包材一月一价），手填进 PO 的价格没有过期提醒。

SAP 的做法是「询价单（RFQ）→ 多家报价（Quotation）→ 比价 → 分配采购订单」；中小企业不需要完整 RFQ 单据层（见 §9 Q1），但「按供应商记报价 + 横向比价 + 转采购订单」是核心。

## 2. 三条规则

- **R1 报价单不产生任何业务副作用**：不占库存、不进在途、不出应付/凭证、不进 MRP 供给池。**在途的既有口径是「已审核未收货的 PO 差额 + 未转单的 PR 量」两段**（`OpenApiQueryService.loadInTransit`），报价单两段都不占——它既不是承诺、也不是需求。报价单对系统的影响只有「被转成 PO」这一条出口。
- **R2 有有效期**：`valid_until` NULL = 长期有效；过期**不允许提交、不允许转单**。过期是**查询期动态判定**（`expired` / `expiredDays` 是展示字段），不落状态、不引定时任务（与 M48 同）。
- **R3 整单、只转一次**：转单生成一张 `DRAFT` 采购订单，明细与账期全继承；订单仍需提交 + 审批才成立合同。转单后报价单置 `CONVERTED` 并记录订单 id/no/time。

## 3. 状态机

```
DRAFT ──submit──> SUBMITTED ──approve──> APPROVED ──convert──> CONVERTED
  │                   │                     │
  │                   ├──reject──> REJECTED ┤
  │                   │               │     │
  │                   │         reopen│     │
  │                   │               └──> DRAFT
  │                   │                     │
  │                   └──close──> CLOSED <──┘
  └──(close 不放开草稿：草稿直接删除)──
```

- `DRAFT` / `REJECTED`：可编辑、可删除、可提交。`reopen` 只从 `REJECTED` 回 `DRAFT`。
- `SUBMITTED`：在审批中，可批准/驳回/关闭（`close` 前先 `approvalEngine.cancel`）。
- `APPROVED`：可转单、可关闭。过期时 `convert` 报 `30002`。
- `CONVERTED` / `CLOSED`：终态，只能看。**`close` 不放开 `DRAFT`**（草稿请直接删除，文案分开写，坑 18）。
- **过期不落状态**：`expired = valid_until != null && valid_until < today`，与状态正交。

## 4. 数据模型（V57）

### 4.1 `pur_quotation`（采购报价单头）

| 列 | 类型 | 说明 |
|---|---|---|
| `id` / `tenant_id` / `doc_no` / `status` / `remark` / `version` / 审计列（`created_by/created_time/updated_by/updated_time`） / `deleted` | — | `BaseEntity` 全字段，一个都不能少 |
| `supplier_id` | BIGINT NOT NULL | 供应商（**一张单一个供应商**，见 §9 Q1） |
| `quotation_date` | DATE NOT NULL | 报价日期 |
| `valid_until` | DATE NULL | 有效期至；NULL = 长期。**必须 `>= quotation_date`** |
| `payment_days` | INTEGER NULL | 账期天数；NULL = 转单时用供应商 `credit_days` |
| `total_amount` | DECIMAL(18,4) DEFAULT 0 | 折后总额 |
| `auditor_id` / `audit_time` | — | 审批痕迹（`reopen` 时清空） |
| `converted_order_id` / `converted_order_no` / `converted_time` | — | 转单回执（id 供跳转、no 供审计快照） |
| `source_requisition_id` / `source_requisition_no` | BIGINT / VARCHAR(32) NULL | 可选来源请购单，**仅作展示与追溯，不参与任何校验** |

`status` 六态 CHECK：`DRAFT / SUBMITTED / APPROVED / REJECTED / CONVERTED / CLOSED`。

索引：`uk_pur_quotation_doc_no (tenant_id, doc_no) WHERE deleted = false`、`idx_pur_quotation_supplier (tenant_id, supplier_id)`、`idx_pur_quotation_status (tenant_id, status, valid_until)`。

> 两张表的建表脚本必须把 `BaseEntity` 的 11 个字段全部建出来（`id / tenant_id / doc_no / status / remark / version / created_by / created_time / updated_by / updated_time / deleted`），少一个就是坑 15 的 `Unknown column`。

### 4.2 `pur_quotation_item`（报价明细）

| 列 | 类型 | 说明 |
|---|---|---|
| `id` / `tenant_id` / `doc_no` / `status` / `remark` / `version` / 审计列 / `deleted` | — | `BaseEntity` 全字段。**`doc_no` 有列但不填**、`status` 默认 `'ENABLED'`（`purchase_order_item` 就是这套）。**不需要 `row_status`**——那是 PO 明细专有（收货按行关闭），报价行没有下游状态 |
| `quotation_id` | BIGINT NOT NULL | 头 id |
| `material_id` | BIGINT NOT NULL | 物料 |
| `quantity` | DECIMAL(18,4) NOT NULL | 报价数量（>0） |
| `price` | DECIMAL(18,4) NOT NULL | 供应商原价（≥0） |
| `discount_rate` | DECIMAL(9,4) DEFAULT 0 | 行折扣率 0~100 |
| `unit_price` | DECIMAL(18,4) | 折后单价（落库快照） |
| `amount` | DECIMAL(18,4) | 折后金额 |
| `delivery_date` | DATE NULL | 供应商承诺交期（可空 = 转单时按物料 `lead_time_days` 推算，与 PO 行为一致） |

CHECK：`discount_rate BETWEEN 0 AND 100`。

### 4.3 与 M48 的一处**刻意不同**：明细去重键

| | 销售报价 → 销售订单 | 采购报价 → 采购订单 |
|---|---|---|
| 目标单据的去重键 | `SalesOrderService.validateRequest`：**物料级**（`seen.add(materialId)`） | `PurchaseOrderService.validateRequest`：**物料 + 交期**（`materialId@deliveryDate`，M24-F 为「请购拆行转单」改的） |
| 所以报价单必须 | 物料级（同物料只能一行） | **物料 + 交期**（同物料允许多行不同交期） |

这是 AGENTS.md 坑 57 的反向应用：**A 单转 B 单，A 的明细唯一键必须是 B 的校验键的超集**。销售侧 B 更严（物料级），所以 A 也只能物料级；采购侧 B 更宽松（允许同物料多交期），所以 A 也应允许——**照抄 M48 的物料级去重会让「同一物料分批到货」这个采购最常见的场景无法录入**（一次询价分两批到货，是常态）。

### 4.4 `purchase_order` 加两列

`source_quotation_id BIGINT NULL`、`source_quotation_no VARCHAR(32) NULL`（与 `source_pr_id/source_pr_no` 同构）。**加列必须与实体字段同批**（坑 15），并补 `idx_purchase_order_source_quotation (tenant_id, source_quotation_id)`。

### 4.5 权限（动态取号，逐条 INSERT）

真机当前 `MAX(sys_permission.id) = 158`（M48 的 `sales:quotation:delete`），本里程碑从 159 起：

| 权限码 | 类型 | 说明 |
|---|---|---|
| `purchase:quotation` | MENU | 采购报价单页 `/purchase/quotations`，`sort_no = 14`（沿用 M48 的连续递增值：既有采购菜单是 0/1/2/3，销售是 1/2/9/10/12，取 14 不重排既有菜单；**侧栏实际顺序由 `Index.vue` 的 `menus` 数组决定**，那里插在「采购订单」之前，符合请购 → 报价 → 订单的业务流） |
| `purchase:quotation:edit` | BUTTON | 新增/修改 |
| `purchase:quotation:submit` | BUTTON | 提交 |
| `purchase:quotation:audit` | BUTTON | 审核/驳回 |
| `purchase:quotation:convert` | BUTTON | 转采购订单 |
| `purchase:quotation:close` | BUTTON | 关闭 |
| `purchase:quotation:delete` | BUTTON | 删除 |

**7 条独立 INSERT**（坑 56：一条 `INSERT ... SELECT FROM (VALUES ...)` 会让每行算出同一个 `MAX(id)+1` 撞主键），role 授权用 `NOT EXISTS(role_id, permission_id)` 幂等。

## 5. 口径（最容易被改坏的十一条）

1. **报价单零副作用**：`in-transit`（= 已审核 PO 未收 + 未转单 PR）/ `stock-summary` / MRP 供给 / 应付 / 凭证全部**不认**报价单。它唯一的下游是「转 PO」。
2. **明细去重键 = `materialId@deliveryDate`**（§4.3），与 PO 校验一致；同一物料两个交期是**合法**的，同物料同交期（含都为 NULL）才拒。
3. **金额算法与 M48 完全一致**：`unitPrice = price × (100 − discountRate) / 100`（4 位 HALF_UP）、`amount = unitPrice × quantity`（4 位 HALF_UP）。转单把 `unitPrice` 原样写进 PO 行 `price`，于是**报价单总额 ≡ 转单后 PO 总额**恒等（PO 侧 `amount = quantity × price` 同一乘法，DB 舍入到 4 位，结果一致）。
4. **交期为空时转单由 PO 侧推算**：PO 的 `resolveDeliveryDate` 规则是「显式优先，否则 `orderDate + 物料 lead_time_days`，再否则 NULL」。报价行 `delivery_date` 为空时转单**不伪造日期**，直接留空让 PO 走自己的推算——所以「报价单行交期为空」时 PO 行交期可能不是空，这是 PO 的既有语义，不是转单 bug。**金额恒等不受影响**。
5. **有效期校验三处**：建单/改单 `valid_until >= quotation_date`；`submit` 与 `convert` 前 `assertNotExpired`（文案带日期）；**列表 `onlyExpired` 只算未结单**（`status IN (DRAFT,SUBMITTED,APPROVED,REJECTED) AND valid_until < today`），已转单/已关闭不算「过期待处理」。
6. **`onlyOpen` = 状态不在 `(CONVERTED, CLOSED)`**（与 M48 同）。
7. **转单只接受 `APPROVED`**，用 `LambdaUpdateWrapper` 条件更新 `eq(status,'APPROVED')` + 检查影响行数做 CAS（坑 52），并显式 `.set(updated_time/updated_by)`（坑 37）。并发转单第二个请求报 `SYSTEM_ERROR`「已被他人转单」。
8. **比价口径见 §7 的两行表**：默认 `validOnly=true` 只回「`APPROVED` + 未过期」；`validOnly=false` 含 `DRAFT/SUBMITTED/APPROVED`（仍要求未过期）。**`CONVERTED` / `CLOSED` 两种口径都不回**。按 `unit_price` 升序、NULL 交期排最后；比价按「物料」横向拉多个供应商，不跨物料。
9. **`delete` 只放开 `DRAFT`**（与 M48 一致：`SalesQuotationService.delete` 只认 `DRAFT`）。坑 18 的「驳回单可删」是请购单的既有行为，报价单不复用——报价单被驳回时「改一改再提交」比「删了重建」更贴近实际。
10. **来源请购单是纯展示**：`source_requisition_id/no` 由前端选择或开放平台传入，**不校验存在性、不联动请购单状态、不占用请购数量**。要「按请购行询价」属于 RFQ 两层结构，明确不做（§9 Q1）。
11. **两个可空字段必须走显式 `set`，`updateById` 会把它们漏掉**（坑 16）：`valid_until` 与 `payment_days` 都允许 NULL，而 `updateById` 跳过 null 字段。M48 只对 `payment_days` 做了 `lambdaUpdate().set(...)` 补偿，**`valid_until` 从「有日期」改成「空」时改不动**——这是 M48 遗留的真缺陷（见 §9 Q15）。M49 必须**两个字段都显式 set**，并在测试里锁死「有 → 空」的改写路径。

## 6. 落点

### 6.1 后端（`yichen-erp-purchase`）

| 文件 | 动作 |
|---|---|
| `entity/PurchaseQuotation.java`、`PurchaseQuotationItem.java` | 新建（不重复声明 `docNo/status/remark`，它们在 `BaseEntity`） |
| `mapper/PurchaseQuotationMapper.java`、`PurchaseQuotationItemMapper.java` | 新建，纯 `BaseMapper`。单号照抄 M48：`likeRight(docNo, "PQ"+yyyyMMdd+"-") + orderByDesc(docNo) + last("limit 1")` 取当日最大号 +1。**唯一索引是 `(tenant_id, doc_no) WHERE deleted = false` 部分索引**，所以删除后会重用号（与 `purchase_order` / `sales_quotation` 同），不需要坑 17 的 include-deleted 写法 |
| `dto/PurchaseQuotationRequest.java`、`PurchaseQuotationResponse.java`、`QuotationConvertRequest.java`、`QuotationConvertResponse.java`、`QuotationCompareRow.java` | 新建 |
| `service/PurchaseQuotationService.java` | 新建：page/detail/create/update/delete/submit/approve/reject/markApproved/markRejected/reopen/close/convert/fillExpired/assertNotExpired/saveItems/generateDocNo/validateRequest/compare。`submit` 把 `total_amount` 作为 `amount` 传给 `approvalEngine.start(...)`，审批规则按金额区间匹配（与 M48 同） |
| `controller/PurchaseQuotationController.java` | 新建，11 个端点 + 1 个比价 |
| `support/PurchaseApprovalCallback.java` | **改**：`bizTypes()` 加 `PURCHASE_QUOTATION`，`onApproved/onRejected` 各加一个 case |
| `entity/PurchaseOrder.java` | **改**：加 `sourceQuotationId/sourceQuotationNo` |
| `service/PurchaseOrderService.java` | **改**：加 `assignSourceQuotation(orderId, quotationId, quotationNo)`。**不能加 `create(req, Long, String)` 重载**——该签名已被「请购转单」占用（`sourcePrId, sourcePrNo`），Java 无法区分，只能事后回填 |

### 6.2 跨模块（必须同批，坑 55）

| 文件 | 动作 |
|---|---|
| `yichen-erp-common/.../spi/ApprovalBizType.java` | 加 `PURCHASE_QUOTATION`，并在 **`ALL`** 里排在 `PURCHASE_ORDER` 之前 |
| `yichen-erp-workflow/.../support/ApprovalSupport.java` | `AUDIT_PERMISSION` → `purchase:quotation:audit`；`BIZ_TYPE_NAME` → 「采购报价单」 |

**四处缺一不可**：① `ALL`（规则页白名单）② `ApprovalSupport` 两个映射 ③ `bizTypes()` ④ 回调两个分支。只做 ②③④ 不做 ① 会让规则页选不到类型；只做 ①② 不做 ③④ 会让审批走到最后一步抛「没有回调」把单据卡死。

### 6.3 前端（`yichen-erp-ui`）

| 文件 | 动作 |
|---|---|
| `api/purchaseQuotation.ts` | 新建（12 个函数，全部 `/v1` 前缀） |
| `views/purchase/Quotation.vue` | 新建：列表 9 列 + 「只看未结」「只看已过期」+ 「比价」抽屉 + 新建/编辑弹窗 + 详情抽屉 + 转单确认 + CSV |
| `router/index.ts` | 加 `/purchase/quotations` 路由 |
| `views/layout/Index.vue` | **手写 `menus` 数组**加一项（坑 49 三处齐改） |
| `views/purchase/PurchaseOrder.vue` | 加「来源报价」列 + 详情项 + CSV 列 |
| `api/purchase.ts` | `PurchaseOrder` 类型加两个字段 |

## 7. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/purchase/quotations` | `purchase:quotation` | 参数 `pageNum/pageSize/keyword/status/onlyOpen/onlyExpired/supplierId` |
| GET | `/api/v1/purchase/quotations/{id}` | `purchase:quotation` | 返回 `{quotation, items}` |
| POST | `/api/v1/purchase/quotations` | `:edit` | 建单（`DRAFT`） |
| PUT | `/api/v1/purchase/quotations/{id}` | `:edit` | 改单（仅 `DRAFT/REJECTED`，驳回单改后回草稿） |
| DELETE | `/api/v1/purchase/quotations/{id}` | `:delete` | 仅 `DRAFT/REJECTED` |
| POST | `/api/v1/purchase/quotations/{id}/submit` | `:submit` | 过期则 `30002` |
| POST | `/api/v1/purchase/quotations/{id}/approve` | `:audit` | 有在途流程走引擎，否则直接落地 |
| POST | `/api/v1/purchase/quotations/{id}/reject` | `:audit` | body `{comment}` |
| POST | `/api/v1/purchase/quotations/{id}/reopen` | `:submit` | 仅 `REJECTED` → `DRAFT`，清审批痕迹 |
| POST | `/api/v1/purchase/quotations/{id}/close` | `:close` | `SUBMITTED/APPROVED`；有在途流程先 `cancel` |
| POST | `/api/v1/purchase/quotations/{id}/convert` | `:convert` | body 可选 `{orderDate, remark}`，返回 `{orderId, orderNo}` |
| GET | `/api/v1/purchase/quotations/compare` | `purchase:quotation` | 参数 `materialId`（必填）、`validOnly`（默认 true）、`limit`（默认 20/上限 100）。**字面路径必须优先于 `/{id}`**：Spring 的模式匹配本身会让常量路径赢，但 Controller 里仍把 `/compare` 声明在 `/{id}` 之前，避免 `@PathVariable Long id` 把 `compare` 当 id 转换（否则报 400 而不是 404） |

**比价返回**（`QuotationCompareRow`）：`quotationId`、`docNo`、`supplierId/No/Name`、`quotationDate`、`validUntil`、`expired`、`quantity`、`price`、`discountRate`、`unitPrice`、`deliveryDate`、`status`。按 `unitPrice` 升序，`deliveryDate` 为 NULL 的排最后。

`validOnly` 的两种口径（**终态永远不参与比价**）：

| `validOnly` | 参与比价的状态 | 用途 |
|---|---|---|
| `true`（默认） | 仅 `APPROVED` 且 `valid_until` 为空或 `>= today` | 采购员据此下单，只看「审核过、还新鲜」的价格 |
| `false` | `DRAFT` / `SUBMITTED` / `APPROVED`（仍要求未过期） | 报价刚录进来、还没走审批，先看横向水平 |

`CONVERTED` / `CLOSED` 在两种口径下都**不返回**——已成交或已作废的价格不是「可参考的报价」。

## 8. 与既有模块的边界

| 模块 | 关系 |
|---|---|
| 请购单（`pur_requisition`） | 报价单可记录 `source_requisition_id/no`，**纯展示**；不占请购量、不联动状态 |
| 采购订单（`purchase_order`） | 转单出口；PO 加 `source_quotation_*` 两列回溯 |
| 开放平台 | M49 **不加**写接口（报价单是内部采购动作，MES 不参与）；读接口也不对外 |
| MRP / 在途 / 库存 / 应付 / 凭证 | **零关系**（R1） |
| 审批引擎（`workflow`） | 已接入 11 类业务单据（请购/订单/入库/退货 + 销售订单/报价/出库/退货 + 盘点/调拨/状态转移），M49 成为第 12 类 |

## 9. 自审

**Q1：为什么不做「询价单（RFQ）+ 多供应商报价子单」两层？**
SAP 的 RFQ 是一张单发给 N 个供应商，各自回报价挂在同一 RFQ 下（`EKPO` 的 `ANFNR`）。本项目的实际场景是「采购员问三家、回来录三张」，做两层会变成「先建一张没有金额的 RFQ，再建三张挂在下面的报价」，录单步骤翻倍，而 RFQ 本身不承载任何业务（不占量、不出单）。**决定：一张报价单 = 一个供应商**，跨供应商的「同一件事」通过 §7 的 `compare` 横向比价实现。将来真要做 RFQ，只需加 `rfq_no` 字段把多张报价单聚合，不需要改结构。

**Q2：为什么采购侧做折扣而不做税率？**
税率（进项税）在本项目没有承载点：`purchase_receive`/`purchase_order` 的金额都是**不含税**口径，发票侧（`fin_invoice`）有独立金额，`ensurePayable` 用的是入库金额。引入税率必须同时改 PO、入库、应付、发票四条链路，属于独立里程碑。折扣率只影响行单价，转单后 PO 只需要一个 `price`，零外部影响——与 M48 算法完全复用。

**Q3：折扣 100% 允许吗？**
允许（`discount_rate = 100` → `unitPrice = 0`），语义是「免费样品/赠品」。但这会带出与 M48 同款的下游缺陷：`PurchaseReceiveService` 入库时若按 0 金额记应付，`ensurePayable` 会以「金额必须大于 0」拒绝（与 M48 Q3 记录的销售侧 0 金额缺陷同源）。**决定：报价单允许 0 元行，转单也允许，但入库时撞到即报错**——这是既有 PO 链路的问题，不在 M49 修（另开单）。测试用例只锁「允许保存与转单」，不锁入库。

**Q4：转单时要不要校验供应商信用/黑名单？**
不做。供应商没有信用额度概念（M47 只做了客户侧），也没有黑名单字段。§11 明确不做。

**Q5：报价单能否被多个 PO 引用（部分转单）？**
不做，与 M48 Q1 同：部分转单要维护「累计已转量」，与 `delivered_qty`/`received_qty` 的语义纠缠（坑 51 的教训是「累计量 + 冲减量必须分开」），而采购的实际做法是「这家报的价只买这一批」，第二批重新询价（价格会变）。**只做整单一次转**。

**Q6：过期后能不能转？**
不能，`convert` 前 `assertNotExpired`（`valid_until < today` 即拒，文案带日期）。也不能通过「改有效期」绕过——改单只放开 `DRAFT/REJECTED`，`APPROVED` 的单改不了，要延续价格必须重新报价。这是刻意的：价格时效就是报价单存在的意义。

**Q7：`valid_until = today` 算过期吗？**
不算。判定是 `valid_until < today`（当天仍有效，最后一天可以下单）。测试锁死这一条：`validUntil = today` 提交与转单都通过。

**Q8：比价为什么不看「未审批」的报价？**
默认 `validOnly = true` 只回 `APPROVED`——采购员在比价时看到的应该是「已经过审的、可以据此下单的价格」。参数可放开（`validOnly = false`）用于「报价刚录进来、先看看横向水平」的探查场景，但页面默认关闭。

**Q9：`compare` 需要分页吗？**
不需要。同一物料的有效报价在中小企业通常 2~5 家，`limit` 默认 20、上限 100 足够；返回超过上限时按 `unitPrice` 升序截断（便宜的在前面，截断不影响决策）。不做分页是为了让页面能一次画出对比。

**Q10：转单后 PO 的 `orderDate` 用什么？**
请求可指定（默认今天）。**不继承报价日期**——报价是「什么时候报的价」，订单是「什么时候买的」，两者语义不同（与 M48 一致）。

**Q11：报价行的 `quantity` 是「供应商能供多少」还是「我要买多少」？**
是**本次报价对应的采购数量**（我要买的数量，供应商按这个数量报价）。所以转单时 PO 行的 `quantity` 直接继承，不做「可供量」上限校验。真正的「可供量」是供应商产能问题，不在系统里管。

**Q12：供应商停用后，已有报价单还能转单吗？**
能。报价单是历史事实，转单只校验状态与有效期，不重新校验供应商 `status`（与 M48「客户停用不拦转单」一致）。但**新建/改单**时必须校验供应商存在（`selectById != null`，不查 `status`——与 `PurchaseOrderService.validateRequest` 的实际判断保持一字不差，避免报价单比订单更严导致「报价能存、转单被拒」）。

**Q13：`compare` 里同一供应商多张有效报价怎么办？**
都回（按 `unitPrice` 升序），由采购员看日期与有效期自己选。不去重——「同一供应商上周报 10 元、这周报 9 元」本身就是有用信息。

**Q14：为什么 `source_requisition_*` 要存但又不校验？**
存是为了「三个月后有人问这个价是哪张请购带出来的」能答上；不校验是因为一旦校验存在性，就要处理「请购被删/被关闭」的级联，而这种级联对报价单没有业务意义（报价单成立不依赖请购单还在）。与 M48 的 `converted_order_no` 字符串快照同一种取舍。

**Q15：M48 的 `validUntil` 清空缺陷要不要在 M49 一起修？**
`SalesQuotationService.update` 只对 `paymentDays` 做了显式 `set`，`validUntil` 靠 `updateById` → 从有日期改成空时**改不动**（坑 16）。这是 M48 的真缺陷，但修它属于动已交付的销售侧代码 + 补一个 M48 的测试，与 M49 主交付混在一起会让"哪里改坏了"难以定位。**决定：M49 主交付不动 M48，把它与 `Stock.vue`/`Batch.vue` 的 `COST_ADJ` 映射一起列为 M49-B 收尾小修**（两处都是「已知缺陷、修复 ≤ 3 行、各配一个测试/断言」）。M49 自身的 `valid_until` 与 `payment_days` 从一开始就双字段显式 set。

## 10. 测试计划（`PurchaseQuotationTest`，22 例）

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | `createQuotation` | `PQ` 单号、`DRAFT`、总额正确、明细落库 |
| 2 | `discountAmountAlgorithm` | `price=10, discount=33.33, qty=3 → unitPrice=6.6670, amount=20.0010` |
| 3 | `discountBoundaries` | 0 与 100 通过；-1 与 101 被拒（`10001`） |
| 4 | `sameMaterialDifferentDeliveryAllowed` | 同物料两行不同交期**通过**（与销售侧相反，锁死 §4.3） |
| 5 | `sameMaterialSameDeliveryRejected` | 同物料同交期（含都为 NULL）被拒 |
| 6 | `editAndDeleteGuards` | 改单只放开 `DRAFT/REJECTED`、删除只放开 `DRAFT`；`SUBMITTED` 改/删报 `30002` |
| 7 | `nullableFieldsCleared` | 改单把 `valid_until` 与 `payment_days` 从有值改成 NULL，读回必须都是 NULL（锁死 §5-11 双字段显式 set） |
| 8 | `approveWithoutRule` | 无审批规则时提交后 `SUBMITTED`，`approve` 直接 `APPROVED` |
| 9 | `rejectClearsAuditTraceOnReopen` | 驳回 → `REJECTED`，`reopen` → `DRAFT` 且 `auditor_id/audit_time` 为 NULL |
| 10 | `expiredCannotSubmit` | `valid_until` 已过 → `submit` 报 `30002` |
| 11 | `nullValidityNeverExpires` | `valid_until = null` 永不过期，可提交可转单 |
| 12 | `validUntilTodayStillValid` | `valid_until = today` 提交与转单都通过（Q7） |
| 13 | `validUntilBeforeQuotationDateRejected` | 建单即 `10001` |
| 14 | `convertInheritsEverything` | 供应商、明细、账期、金额全继承；PO 为 `DRAFT`、`source_quotation_no` 回填 |
| 15 | `quotationTotalEqualsOrderTotal` | 报价总额 ≡ PO 总额（含折扣行） |
| 16 | `convertOnlyOnce` | 第二次 `30002`，文案含订单号 |
| 17 | `convertGuards` | `DRAFT`/`SUBMITTED`/过期 `APPROVED` 都不许转 |
| 18 | `terminalStates` | `CONVERTED`/`CLOSED` 下所有动作都被拒 |
| 19 | `quotationNotInTransit` | 造一张 `APPROVED` 报价单后，`purchaseInTransit` 的 `purchaseOrderQty` 与 `requisitionQty` **两个分量都不变**（在途只认已审核 PO 与未转单 PR） |
| 20 | `pageFilters` | `onlyOpen` 排除 `CONVERTED/CLOSED`；`onlyExpired` 只回未结的过期单 |
| 21 | `compareByMaterial` | 只回 `APPROVED` 且未过期；按 `unitPrice` 升序；`validOnly=false` 含草稿不含终态；超 `limit` 截断 |
| 22 | `requestValidation` | 供应商/物料/数量/单价校验的顺序与文案 |

## 11. 明确不做

- 询价单（RFQ）单独立单据、多供应商报价子单两层结构（Q1）
- 税率 / 含税价 / 税额分摊（Q2）
- 数量阶梯价、价格条件（SAP `KONV`）、供应商协议价/框架合同
- 最小起订量（MOQ）、最小包装量、装箱率
- 部分转单 / 按行按量转（Q5）
- 报价单参与 MRP 供给池或在途（R1）
- 报价 → PO 的价格差异报表、采购降本分析
- 报价单打印 PDF / 邮件发送给供应商
- 报价版本历史（改价即覆盖）
- 过期自动通知 / 自动关闭
- 从 PO 复制生成报价、从报价生成请购
- 开放平台读写接口
- 供应商信用/黑名单校验（Q4）
- 0 金额入库的既有缺陷（Q3，另开单）
- M48 `validUntil` 清空缺陷（Q15，列入 M49-B 收尾小修，不混进本里程碑）

## 12. 交付记录

### 12.1 改动文件

**新增（后端）**

| 文件 | 说明 |
|------|------|
| `yichen-erp-admin/src/main/resources/db/migration/V57__purchase_quotation.sql` | `pur_quotation` + `pur_quotation_item` 两表（全 `BaseEntity` 11 列 + 业务列 + CHECK + 3 索引）；`purchase_order` 加 `source_quotation_id / source_quotation_no` + 索引；7 条权限（`purchase:quotation` 及 `:edit/:submit/:audit/:convert/:close/:delete`，逐条 `INSERT` 用 `(SELECT COALESCE(MAX(id),0)+1)` 动态取号）+ ADMIN 授权 |
| `purchase/entity/PurchaseQuotation.java` | 含 `@TableField(exist=false)` 的 `supplierName / expired / expiredDays` |
| `purchase/entity/PurchaseQuotationItem.java` | 明细 |
| `purchase/mapper/PurchaseQuotationMapper.java`、`PurchaseQuotationItemMapper.java` | 纯 `BaseMapper` |
| `purchase/dto/PurchaseQuotationRequest.java`、`PurchaseQuotationResponse.java`、`QuotationConvertRequest.java`、`QuotationConvertResponse.java`、`QuotationCompareRow.java` | 入参 / 出参 / 比价行 |
| `purchase/service/PurchaseQuotationService.java` | page / detail / create / update / delete / submit / approve / reject / markApproved / markRejected / reopen / close / convert / compare + `assertNotExpired` / `fillExpired` / `fillSupplierNames` |
| `purchase/controller/PurchaseQuotationController.java` | 12 个端点，`/compare` 声明在 `/{id}` 之前（否则被路径变量吞掉） |

**改动（后端）**

| 文件 | 改动 |
|------|------|
| `common/spi/ApprovalBizType.java` | 加 `PURCHASE_QUOTATION` 常量并进 `ALL` 白名单（坑 55 ①，少了它规则页选不到该类型） |
| `workflow/support/ApprovalSupport.java` | `AUDIT_PERMISSION` + `BIZ_TYPE_NAME` 各 1 行（坑 55 ②） |
| `purchase/support/PurchaseApprovalCallback.java` | `bizTypes()` 5 项、`onApproved` / `onRejected` 各加 `PURCHASE_QUOTATION` 分支，注入 `quotationService`（坑 55 ③④） |
| `purchase/entity/PurchaseOrder.java` | 加 `sourceQuotationId / sourceQuotationNo` |
| `purchase/service/PurchaseOrderService.java` | 加 `assignSourceQuotation(orderId, quotationId, quotationNo)`——`create(req, Long, String)` 的第三个参数已被请购转单占用，报价转单只能事后回填来源 |
| `purchase/service/PurchaseQuotationService#detail` | 交付中补 `fillSupplierNames`（见 12.3） |

**新增（前端）**

`ui/src/api/purchaseQuotation.ts`、`ui/src/views/purchase/Quotation.vue`。

**改动（前端）**

`ui/src/router/index.ts`（加 `purchase/quotations` 路由）、`ui/src/views/layout/Index.vue`（手写 `menus` 数组加「采购报价单」，坑 49）、`ui/src/views/purchase/PurchaseOrder.vue`（「来源请购单」+「来源报价」两列合并为「来源单号」一列）、`ui/src/api/purchase.ts`（`sourceQuotationId / sourceQuotationNo`）。

**测试与验收**

`yichen-erp-admin/src/test/java/com/yichen/PurchaseQuotationTest.java`（23 例）、`yichen-drama/e2e/m49-check.mjs`（49 项断言）、`docs/images/m49-{list,form,detail,compare,order-source}.png`。

### 12.2 真机验收（2026-12-22）

- V57 迁移在真机执行成功（`now at version v57`），权限落库 159~165。
- 构造 6 张报价：鑫达五金厂（2 行，`25×90% = 22.5` + `40`，合计 425，账期 60）→ 提交 → 批准 → **转单生成 `PO20261222-001`**；端到端供应商（22 元 5% 折 → 20.9）；分析测试供应商（28 元，`valid_until` 直改到 2026-12-15 造过期）；一张长期有效草稿。
- **转单核对**：`purchase_order_item` 落的是折后价 `22.5000 / 40.0000`（不是原价 25），行交期 2026-12-29 / 2026-12-30 逐行继承，`payment_days = 60` 继承，`source_quotation_no = PQ20261222-001`。
- **比价核对**：`validOnly=true` 按 `unitPrice` 升序 `20.9 → 22.5 → 28.0`，过期的 003 与已转单的 001 都被排除；`validOnly=false` 把草稿一起列出。
- **过期核对**：`expired=true / expiredDays=7`，列表红字 + 标签，抽屉提示「报价已过期，不能转单」，无转单按钮。

### 12.3 交付中发现的真问题

1. **详情接口没回填供应商名**（真缺陷）：`page` 调了 `fillSupplierNames`，`detail` 漏了，抽屉里只能显示供应商 id（`2132283858350010369`）。修法：`detail` 同样回填。**教训**：展示字段的「回填」必须和列表一起想，凡在实体上挂 `@TableField(exist=false)` 的展示字段，每个出口（page / detail / 导出）都要过一遍。
2. **过期报价仍渲染「转采购订单」按钮**（真缺陷）：原写法 `:disabled="row.expired"`，按钮在但点不动，用户会反复点。改成过期直接不渲染（列表与抽屉两处），只留一句「请回到草稿改有效期或重新报价」。与 `canClose` 的既有思路一致：**不渲染点了必被拒的按钮**。
3. **比价抽屉 720px 装 9 列，最后三列被挤出可视区**（坑 43 复现）：抽屉加宽到 1000px，列宽按总和反算（`#40 + 供应商132 + 折后单价88 + 原价84 + 折扣74 + 数量70 + 交期104 + 有效期104 + 报价单142 + 状态88 = 926 ≤ 952`）。中途踩了两次：折扣 64 时 `5.00%` 的 `%` 掉第二行、原价 74 时 `22.0000` 折成 `22.000/0`——**定宽列必须按「最长值 + padding」算，不能只按表头宽度算**。
4. **采购订单页加「来源报价」列把「已开票」挤成「已开」**（坑 43）：两列来源（请购 150 + 报价 146）并存占 296px。改成**一列「来源单号」150px**——一张订单只有一个来源（手工 / 请购转单 / 报价转单），PR 号可点击跳转、PQ 号灰色显示，靠前缀区分。合并后总宽比加列前还省 84px（顺带把订单日期 120→112、总金额 130→124、已开票 160→136、状态 100→92、交期 130→112）。
5. **设计文档 §9 Q12 与实际实现不一致**：原稿写「校验供应商 `status = 'ACTIVE'`」，实际 `PurchaseOrderService.validateRequest` 只查存在性。实现跟随真实代码，文档已改（见 Q12）。

### 12.4 测试结果

`PurchaseQuotationTest` **23 例全绿**（45.5s，真实 PostgreSQL 18 Testcontainers）。设计文档 §10 列 22 例，实际多一例 `convertKeepsNullDeliveryForPoToResolve`（报价行交期留空 → 转单后 `delivery_date` 为空，由 PO 的 `resolveDeliveryDate` 按 `leadTimeDays` 推算，**不在报价侧兜底**）。

首轮 22 绿 1 红：`sameMaterialDifferentDeliveryAllowed` 断言 85、实际 75（`3×10 + 5×9`），是测试自身算错，非代码缺陷。

### 12.5 浏览器回归

`e2e/m49-check.mjs` **49 项全通过**。四条断言在第一次运行时暴露了 12.3 的问题 1~3，修完后重跑全绿：侧栏入口（坑 49）、列表 8 列、「只看未结 / 只看已过期」两个布尔筛选、比价抽屉（`validOnly` 行数差异 + 最低价置顶 + `best-price` 绿标）、详情抽屉、新建（折扣算法 `40×87.5% = 35.0000`、合计 105）、提交 → 批准 → 转单 → 二次转单按钮消失、采购订单页「来源单号」列、无接口错误与 JS 报错。

> 截图：`docs/images/m49-list.png`（列表）、`m49-form.png`（新建）、`m49-detail.png`（过期详情）、`m49-compare.png`（比价）、`m49-order-source.png`（订单来源单号）

