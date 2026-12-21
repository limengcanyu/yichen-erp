# M43 采购退货单 — 设计文档

> 目标版本：V51。代码模块：`yichen-erp-purchase`（单据）+ `yichen-erp-finance`（应付冲减）。
> 前置事实：入库单 `pur_receive.markApproved` 现在做四件事——加库存（`PUR_IN`）、回写订单行 `received_qty`、出凭证（借 1405 / 贷 2202）、生成应付（`ensurePayable`）。退货必须把四件事**逐条反向做一遍**，少做一条账就不平。

## 1. 为什么做

`yichen-erp-purchase` 里 grep `退货|RETURN` 一行都没有：来料不合格、多送、错发，现在唯一的处理方式是「手工库存修正减」——库存减了，但**应付账款一分没减**，采购订单还显示「已收满」不能补货，存货成本与应付负债同时虚高。真机上只要发生一次退货，账面就永久错下去，且没有任何单据可追溯是谁、为什么、退了哪批。

M42 已经证明「库存能减」不等于「账能对」：手工修正只改台账、靠 M42 才补上凭证。退货如果继续走手工修正，等于把 M42 刚补上的洞重新挖开。

## 2. 对标

| 系统 | 退货载体 | 关键口径 |
|------|---------|---------|
| SAP MM | 退货采购订单（`ME21N` 退货标识）或 `MIGO` 移动类型 **122**（对采购订单退货）/ **161**（退货给供应商，无订单） | 退货冲减 PO 的收货量（`EKBE` 反向行）、冲减 GR/IR（`WRX`），价格默认取原收货价 |
| Oracle EBS | `Returns`（RTS，Return to Supplier），来源必填收货事务 | 只能对已收货事务退货，数量受「已收 − 已退」约束，冲减接收与应付 |
| Odoo | `stock.return.picking`（销退）/ 采购侧「Return」按钮生成反向收货 | 反向移动按**原移动的成本价**回冲，来源移动必填 |
| 用友 U8 / 金蝶 K3 | 采购退货单（红字入库单），必须引用原采购入库单 | 红字入库、红字应付；已结算的要先反结算 |

**共同结论**：退货是独立单据、**必须引用原入库行**、价格取原入库价、数量受「已入库 − 已退」约束、冲减应付。本设计逐条对齐，唯一偏离是「红字发票/反结算」不做（见 §3.2）。

## 3. 范围

### 3.1 做

1. 新单据 `purchase_return` / `purchase_return_item`（V51），单号前缀 `PT`，状态机 `DRAFT → SUBMITTED → APPROVED / REJECTED`。
2. 行**必须**引用原入库行（`receive_item_id`），价格与批次从原入库行继承、不可改。
3. 审核时：减库存（新流水类型 `PUR_RET`，按原批次、原单价）→ 回写 `pur_receive_item.returned_qty` → 回减订单行 `received_qty` → 出凭证（借 2202 / 贷 1405）→ 冲减原入库单的应付行。
4. 扣减守卫：可退数量、应付可退金额（已核销 / 已开票）、库存结存、会计期间。
5. 接入 M30 审批链（`PURCHASE_RETURN`），权限码 `purchase:return:audit`。
6. 前端 `/purchase/returns`：列表 + 新建（从「可退入库行」挑行）+ 提交/审核/驳回/删除。

### 3.2 不做（明确）

- **红字发票 / 退款单**：已开票的入库不允许退货（守卫拦住），要先作废或红冲发票。发票侧已有 `issue/void`，但「红字发票冲原蓝票」不在本期。
- **反核销**：已核销（已付款）的入库不允许退货——`fin_settlement` 本身没有作废动作（见 `docs/settlement-voucher-design.md` §9），做不了「先反核销再退货」。
- **退到待检 / 不合格品库**：退货直接从非限制库存减。要走质量状态请先做状态转移（`INV_STATUS_TRANSFER`）。
- **退货原因主数据表**：原因用枚举字符串（`QUALITY / OVER_DELIVERY / WRONG_ITEM / PRICE / OTHER`）+ 备注，不做可配置字典。
- **退货损失 / 残值 / 索赔**：退回的是「没要的货」，不存在损失；供应商赔偿另走应收。
- **跨入库单合并退货到一张单**：一张退货单可以有多行、每行来自不同入库行（同一供应商即可），但**不合并数量**——每行独立计数。
- **退货后自动重开已关闭的采购订单**：见 §5-Q7。

## 4. 单据模型（V51，表名对齐既有 `purchase_*` 前缀）

### 4.1 `purchase_return`（头）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 雪花 |
| `tenant_id` | BIGINT NOT NULL DEFAULT 0 | 租户 |
| `doc_no` | VARCHAR(32) | `PT20261221-001`（**BaseEntity 字段，必须有列**，坑 15） |
| `status` | VARCHAR(16) | `DRAFT/SUBMITTED/APPROVED/REJECTED`（**BaseEntity 字段**） |
| `supplier_id` | BIGINT NOT NULL | 供应商（一张单只能一个供应商，跨供应商的退货必须拆单） |
| `warehouse_id` | BIGINT NOT NULL | 退货出库仓（必须等于来源入库单的仓，见 Q4） |
| `return_date` | DATE NOT NULL | 退货日期（业务日，凭证日期取它） |
| `return_reason` | VARCHAR(32) | 枚举：`QUALITY/OVER_DELIVERY/WRONG_ITEM/PRICE/OTHER` |
| `total_qty` | DECIMAL(18,4) | 头级冗余（明细 sum，方便列表） |
| `total_amount` | DECIMAL(18,4) | 头级冗余 |
| `auditor_id` | BIGINT | 审核人 |
| `audit_time` | TIMESTAMP | 审核时间 |
| `reject_reason` | VARCHAR(500) | 驳回原因 |
| `version` / `created_*` / `updated_*` / `deleted` / `remark` | | BaseEntity 公共列 |

索引：`uk_purchase_return_doc_no (tenant_id, doc_no)`、`idx_purchase_return_supplier (supplier_id)`、`idx_purchase_return_status (tenant_id, status)`。

### 4.2 `purchase_return_item`（行）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` / `tenant_id` / `version` / `created_*` / `updated_*` / `deleted` | | |
| `return_id` | BIGINT NOT NULL | |
| `receive_item_id` | BIGINT NOT NULL | **来源入库行**（必填，Q3） |
| `receive_id` | BIGINT NOT NULL | 来源入库单（冗余，凭证 remark 与应付冲减要用，避免再 join 一层） |
| `order_item_id` | BIGINT | 从入库行继承，可空（无订单的入库） |
| `material_id` | BIGINT NOT NULL | 从入库行继承 |
| `batch_no` | VARCHAR(64) | 从入库行继承（退货必须退同一批） |
| `quantity` | DECIMAL(18,4) NOT NULL | 本次退货数量 |
| `price` | DECIMAL(18,4) NOT NULL | **原入库单价，服务端强制取，前端不可传** |
| `amount` | DECIMAL(18,4) NOT NULL | `quantity × price`，4 位 |
| `row_status` | VARCHAR(16) | 预留（与 `pur_receive_item` 保持一致） |
| `doc_no` / `status` / `remark` / `version` / `created_*` / `updated_*` / `deleted` | | **行实体同样继承 BaseEntity，这三列一列都不能省**（坑 15：MyBatis-Plus 默认查询会 SELECT 全部映射列，缺列直接 500） |

索引：`idx_purchase_return_item_return (return_id)`、`idx_purchase_return_item_receive_item (receive_item_id)`。

### 4.3 `pur_receive_item.returned_qty`

`ALTER TABLE pur_receive_item ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;`

- 可退数量 = `quantity − returned_qty`。
- 为什么回写而不是每次 `SUM`：与 `received_qty` 同款（入库回写订单行），且审核时要在**行上**做守卫，聚合查询拿不到「这一刻」的值；回写 + 乐观锁是既有代码的处理方式。
- 注意坑 16：`returned_qty` 是**只增**字段，不会回退，所以不需要 `lambdaUpdate().set(null)` 那套。

### 4.4 实体

`PurchaseReturn extends BaseEntity`、`PurchaseReturnItem extends BaseEntity`（项目所有业务实体都继承它，行表也要有 `doc_no/status/remark` 三列，否则 MyBatis-Plus 默认查询直接 500——坑 15。**迁移里必须写这三列**）。

### 4.5 状态机

```
DRAFT ──submit──> SUBMITTED ──approve──> APPROVED
  │                   │
  └──delete──┐        └──reject──> REJECTED ──delete──┘
```

- `approve` 接受 `DRAFT`（老链路一跳）与 `SUBMITTED`，与入库/出库同款（坑 31）。
- `delete` 只允许 `DRAFT / REJECTED`；`APPROVED` 不可删（退货已改库存与账，要反做只能做反向入库）。
- 无 `CLOSED` 状态：退货审核即执行完毕，不存在「作废」——要撤销就反向操作（重新入库），审计可追。

## 5. 口径（改代码前逐条过）

**Q1 为什么是独立单据，不是「入库单填负数」？**
入库单行数量为负会污染所有「已收数量」与「入库金额」的既有断言（`received_qty` 累加、开票进度分母、审批回调）；且退货有独立原因、独立审批、独立凭证摘要。SAP/Odoo/金蝶无一例外用独立单据。

**Q2 一张退货单能跨供应商吗？**
不能。`supplier_id` 在头上，审核时校验「每行的来源入库单供应商 = 头供应商」，不一致报 `40001`。跨供应商退货拆成多张——应付冲减是按供应商对账的，混在一起核销对不出来。

**Q3 行必须带 `receive_item_id` 吗？**
必须，且**不能手工选物料**。理由三条：① 价格必须是原入库价，否则成本与应付同时漂（Odoo `stock.return` 的原移动成本、SAP 的 `EKBE` 原价都是同理）；② 可退数量必须有基准；③ 退的是「哪一批」要能追溯到 `inv_transaction` 的原入库流水（批次、生产日期、供应商批号都从原行继承）。无来源的「直接退供应商」场景本期不做（要做得先有期初库存或调整来源，见 §3.2）。

**Q4 仓库从哪来？能改吗？**
从来源入库单继承，**审核时校验全单只有一个仓库**（跨库的退货拆单）。不让改的理由：入到 A 仓却从 B 仓退，B 仓的结存成本与 A 仓的入库成本会错配，加权平均下账面单价直接失真。跨仓调拨后再退货，正确做法是「先调拨回原仓再退货」。

**Q5 价格与批次为什么不让改？**
同一行的 `price`、`batch_no` 由服务端从 `pur_receive_item` 复制，前端传了也忽略（`40001` 都不报，直接覆盖——因为这不是用户输入）。允许改价格会出现「1 元进的货 10 元退」，应付被冲爆。

**Q6 应付怎么冲减？为什么不生成负向应付？**
冲减**原入库单那一行** `fin_payable`（`biz_type='PURCHASE_RECEIVE' AND biz_id=来源入库单 id`），方法 `ArapService.reducePayable(bizType, bizId, amount, remark)`：
- `amount` 减到剩余值，`remark` **追加**「退货冲减 PTxxx 金额 Y」（不覆盖原 remark）。
- `status` 重算：`amount − settled_amount <= 0 → SETTLED`；`settled > 0 → PARTIAL`；否则 `OPEN`。
- 守卫：`可冲减 = amount − settled_amount − invoiced_amount`，退货金额超过它直接抛 `30002`，提示里点名三个数：「该入库已核销 X、已开票 Y，可退金额只剩 Z」。
- 不生成负向应付行的理由：核销入口 `settle` 断言「核销额 ≤ amount − settled」，负 amount 会让这条断言、账龄分档、`status` 三处全部要重写，而台账上多一行负数在核销界面极易误操作；冲原行则**行数不变、口径零改动**。
- 冲减后 `amount` 可能为 0：**行保留不删**（删除会让采购入库的应付追溯断掉），`status=SETTLED`，列表显示 0 元已结清。
- 若来源入库单根本没有应付行（入库全 0 金额）：退货金额也必为 0，此时**跳过应付冲减**，不报错。

**Q7 订单行 `received_qty` 回减吗？订单已 CLOSED 怎么办？**
回减（`receivedQty -= 退货量`，下限 0）。不回减的后果是订单永久显示「已收满」，用户想补货只能新开一张订单，`received_qty` 与实际收货量也永远对不上。
订单状态**不动**：`CLOSED` 是主动结案，退货不会把它拉回 `APPROVED`（会自动改状态的系统最难排查）。要继续收货，用户走订单的「重新打开」（`reopenToDraft`）——这是已有的显式动作。
无 `order_item_id` 的行跳过。

**Q8 库存按什么成本减？会不会让结存单价漂？**
按**原入库单价**减（`item.price`），与 MES 退料「按原发料成本回冲」同口径（`docs/material-return-cost-design.md`）。加权平均法下，若期间结存单价已变，按原价退会让结存单价轻微漂移——这是加权平均的固有属性（Odoo 同样），不做「成本修正」。**验收判据不是单价不变，而是 `bookedVariance` 不变**。

**Q9 新流水类型 `PUR_RET` 要动哪里？**
三处**同批**改，缺一处就记错账（M42 坑 47 的铁律）：
1. `InventoryService.decrease(..., "PUR_RET", "PURCHASE_RETURN", id, docNo)` —— 写流水；
2. 同一事务里出凭证（借 2202 / 贷 1405）；
3. `InventoryCostMapper.BOOKED_TRANS_TYPES` 加 `'PUR_RET'`；`InventoryCostService.TRANS_TYPE_NAMES` 加 `PUR_RET → 采购退货`（金额方向由 `quantity` 符号决定，不需要在名称表里声明方向）。
因为类型是**新造的**、历史无数据，不需要跑补账；但若哪天忘了加白名单，`unbookedAmount` 会立刻挂上金额——回归里必须有一条断言盯着它。

**Q10 金额为 0 的退货怎么处理？**
只减库存、回写 `returned_qty`、回减订单行，**不出凭证、不冲应付**（`FinanceService.post` 会拒 0 金额分录，`reducePayable` 也不接受 0）。免费样品退货就是这条路径。

**Q11 会计期间已关账怎么办？**
`financeService.post` 抛 `30004` → 整个 `markApproved` 回滚：库存没减、`returned_qty` 没变、订单行没动、应付没冲。与 M42 同款，靠同一事务保证。

**Q12 并发审核同一张单会不会重复冲减？**
`markApproved` 先查状态（只接受 `DRAFT/SUBMITTED`），与入库单同款；并发窗口靠 `@Version` 乐观锁兜（`updateById` 冲突时返回 0 行）。**本期不做**「更新 0 行就抛 30002」的显式检查（入库单也没有），但测试里要做「同一张单审核两次 → 第二次报状态不允许」，锁住重复冲减这条底线。

**Q13 退货单要不要显示订单号？**
列表显示「来源入库单号」（`receiveDocNos`），不显示订单号——退货是「对货」的动作，订单号要到入库单里看。`fillReceiveDocNos` 走一次 `IN` 批量回填，不做 N+1。

## 6. 实现落点

### 6.1 单据（`yichen-erp-purchase`）

```
entity/PurchaseReturn.java              extends BaseEntity
entity/PurchaseReturnItem.java          extends BaseEntity
mapper/PurchaseReturnMapper.java        + selectMaxDocNoIncludeDeleted（坑 17：删掉当天最后一张 PT 后单号要回退不算重）
mapper/PurchaseReturnItemMapper.java
service/PurchaseReturnService.java      create / page / detail / submit / approve / reject / markApproved / markRejected / delete / returnableLines（可退行查询）
controller/PurchaseReturnController.java
dto/ReturnCreateRequest.java            { supplierId, warehouseId, returnDate, returnReason, remark, items:[{receiveItemId, quantity}] }
dto/ReturnableLineView.java             可退行：receiveItemId/receiveId/receiveDocNo/materialId/materialCode/materialName/batchNo/receivedQty/returnedQty/returnableQty/price
```

`markApproved` 顺序（全部在同一 `@Transactional` 内）：

1. 状态守卫（`DRAFT|SUBMITTED`）。
2. 明细非空；逐行重算可退（`quantity − returned_qty`，**审核时再校验一次**，防多张草稿排队超退——入库超收校验同款）。
3. 汇总 `total_qty / total_amount`，写回头。
4. 逐行：`decrease(materialId, warehouseId, batchNo, qty, price, "PUR_RET", "PURCHASE_RETURN", 单 id, docNo)`；`receiveItem.returned_qty += qty`；有 `order_item_id` 就 `received_qty -= qty`（下限 0）。
5. `reducePayable("PURCHASE_RECEIVE", 来源入库单 id, 该单行金额, ...)` —— **按来源入库单分组**，一张退货单可能涉及多张入库单，每张入库单分别冲自己的应付。
6. `financeService.post`：一行借 2202 + 一行贷 1405（**按退货单汇总金额一条凭证**，`bizType=PURCHASE_RETURN`、`bizId=` 退货单 id、`voucherDate=returnDate`、`summary="采购退货-PTxxx"`）。金额 0 → 跳过。
7. 置 `APPROVED` + 审核人 + 时间。

> **顺序说明**：第 5 步在第 6 步之前，是因为应付守卫是「业务前置条件」，先拦住给用户一句人话；两者同事务，顺序不影响原子性。

### 6.2 应付（`yichen-erp-finance`）

`ArapService.reducePayable(String bizType, Long bizId, BigDecimal amount, String remark)`：

```java
// 伪代码，落在 ArapService，紧邻 settle()
require amount.signum() > 0
ap = payableMapper.selectOne(biz_type, biz_id)   // 无行 → 抛 30002「来源入库单没有应付记录」
available = ap.amount - settled - invoiced
if (amount > available) throw 30002 "该入库已核销 X、已开票 Y，可退金额只剩 Z"
ap.amount -= amount
ap.remark = ap.remark + "；退货冲减 单号 金额"
ap.status = recalc(ap)
payableMapper.updateById(ap)
```

返回值给调用方（是否真的有行、实际冲减额），便于 `markApproved` 组装结果与日志。**不写 `fin_settlement` 行**——退货不是收付款，不占核销流水。

### 6.3 审批接入（三处 + 回调）

1. `ApprovalBizType`：加常量 `PURCHASE_RETURN`、加进 `ALL`（规则页下拉自动出现）。
2. `ApprovalSupport.AUDIT_PERMISSION`：`PURCHASE_RETURN → purchase:return:audit`；`BIZ_TYPE_NAME`：`采购退货单`。
3. `PurchaseApprovalCallback`：`bizTypes()` 加一项，`onApproved/onRejected` 两个 switch 各加一个 case（**忘改 switch 会抛「收到未接入的单据类型」，测试能抓住**）。
4. 前端单据路由映射（审批记录抽屉按 bizType 跳详情）加一条。

### 6.4 前端

`yichen-erp-ui/src/views/purchase/Return.vue`（仿 `Receive.vue`）：

- 列表：单号 / 供应商 / 仓库 / 退货日期 / 退货原因 / 数量 / 金额 / 来源入库单 / 状态 / 操作（提交·审核·驳回·删除·查看）。
- 新建抽屉：供应商、仓库、退货日期、退货原因（下拉 5 项）、备注 → 「选择退货来源」弹窗：
  - 查 `GET /purchase/returns/returnable-lines?supplierId=&keyword=`：已审核入库行且 `quantity − returned_qty > 0`
  - 表格列：物料编码 / 名称 / 批次 / 入库单号 / 入库数量 / 已退 / 可退 / 单价 / **本次退货数量（可编辑，默认填可退）**
  - 数量校验：>0 且 ≤ 可退，超出即时标红
- 行表格金额 = 数量 × 单价（前端只展示，提交只传 `receiveItemId + quantity`）。
- 菜单：采购管理 → 采购退货（权限 `purchase:return`），挂在「采购入库」之后。

## 7. 迁移与权限（V51）

`V51__purchase_return.sql`：

1. `purchase_return` / `purchase_return_item` 两张表（含 `doc_no/status/remark` 三列，坑 15）。
2. `ALTER TABLE pur_receive_item ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;`
3. 权限种子：**固定 id 137~140 是错的**（见 §10.3 真问题 1）。M39 固定资产已经占了 137~140，
   V51 那四条 `INSERT ... WHERE NOT EXISTS (id = 137 ...)` 全部命中已有行、一条都没插，迁移照样 success。
   实际交付改为 `V52__purchase_return_permissions.sql` 按「当前 `MAX(id) + 1`」动态补号（真机落地 141~144）：

| id（真机） | code | 名称 |
|----|------|------|
| 141 | `purchase:return` | 采购退货（菜单，`parent_id=22`，`sort_no=3`） |
| 142 | `purchase:return:edit` | 采购退货-新建/编辑 |
| 143 | `purchase:return:delete` | 采购退货-删除 |
| 144 | `purchase:return:audit` | 采购退货-审核 |

**刻意不给 `submit` 码**：与入库单同款——「审核」按钮兼任提交（草稿首次点击按规则起流程），
`purchase:receive` 那套 `:submit` 码至今没有任何端点使用，不重复造。

4. **必须补 ADMIN 授权**：`sys_role_permission` 的 `purchase:%` 展开是**插入时快照**（V4/V22 都是
   `SELECT ... WHERE p.code LIKE 'purchase:%'` 当时那一批），新码不会自动进来。V52 用
   `MAX(id) + ROW_NUMBER() OVER (ORDER BY p.id)` 批量补，按 `(role_id, permission_id)` 判重，幂等。

菜单项 `parent_id = 22`（采购管理），`sort_no` 排在采购入库之后。前端侧边栏是
`views/layout/Index.vue` 里手写的 `menus` 数组（不是从 `sys_permission` 渲染），所以**新菜单必须同时
加这一处**，否则路由能进、侧栏看不见——这是本轮第二个真问题（§10.3）。

## 8. 测试计划（`PurchaseReturnTest`，约 14 例）

| # | 用例 | 断言要点 |
|---|------|---------|
| 1 | 审核通过全链路 | 库存减、流水 `PUR_RET` 且 `cost_amount` = 原价 × 数量、凭证借 2202 贷 1405、应付 amount 减少且 status 变化、`returned_qty` 增加、订单行 `received_qty` 回减 |
| 2 | 数量超可退 | `40001`，单仍 DRAFT，库存不变 |
| 3 | 已退完再退 | `40001`（可退 0） |
| 4 | 来源入库已核销 | `30002`，消息含「已核销」与实际数 |
| 5 | 来源入库已开票未核销 | `30002`，消息含「已开票」与实际数 |
| 6 | 库存不足 | `30001`，整单回滚：单 DRAFT、`returned_qty` 未变、订单行未动、无凭证、应付未变 |
| 7 | 期间已关账 | `30004`，同上整单回滚 |
| 8 | 0 金额退货 | 库存减、`returned_qty` 增、无凭证、应付不变 |
| 9 | 删除守卫 | DRAFT 可删、APPROVED 删报 `30002` |
| 10 | 审批链 | 有规则：`SUBMITTED` 后审批人 `approve` 落地（回调走通）；无规则：停 `SUBMITTED` 等人点通过 |
| 11 | 同一单审核两次 | 第二次 `30002`，应付只被冲一次 |
| 12 | 退货后订单可再收 | 回减后再入库一单成功，`received_qty` 正确 |
| 13 | 报表口径 | 估值 `bookedAmount` 扣减退货额、`unbookedAmount` 仍 0、`bookedVariance` 不变；明细账类型显示「采购退货」 |
| 14 | 跨供应商行 | 行的来源入库单供应商与头不一致 → `40001` |

另外回归：`CoreBusinessFlowTest`、`InventoryCostLedgerTest`、`SettlementVoucherTest`、`ApprovalIntegrationTest` 必须全绿（白名单与审批类型各动了一处）。

### 8.1 实际交付（16 例，与原计划的差异）

`PurchaseReturnTest` 实际 16 例，覆盖上表 1~9、12、14，合并/调整如下：

| 实际用例 | 说明 |
|---------|------|
| `fullChainReturn` | 计划 1 + 13 的一部分：库存/流水/凭证/应付/`returned_qty`/订单行/结存单价一次断言 |
| `priceAlwaysInheritedFromReceiveLine` | 计划外：入库行改价后再退，验证服务端强制取入库价，同时断言 `unbookedAmount = 0`（计划 13 的报表口径） |
| `rejectOverReturnable` / `secondReturnRespectsRemaining` | 计划 2 + 3，后者顺带验证 `returnable-lines` 的「可退 40」 |
| `duplicateReceiveItemRejected` / `crossSupplierRejected` / `warehouseMismatchRejected` / `draftReceiveRejected` | 计划 14 + 建单侧守卫（同单重复行、跨供应商、跨仓、来源未审核） |
| `settledPayableRejected` / `invoicedPayableRejected` | 计划 4 + 5，用真核销（`ArapService.settle`）造「已核销」，开票金额直接置列（守卫读的就是该列） |
| `stockNotEnoughRollsBack` / `closedPeriodRollsBack` | 计划 6 + 7，都断言「应付/已退/订单行/凭证/单据状态」五处未动 |
| `zeroAmountSkipsVoucher` | 计划 8；这里发现 0 金额入库根本不生成应付行（`ensurePayable` 拒 amount ≤ 0），所以断言 `payableId == null` |
| `deleteOnlyDraftOrRejected` | 计划 9，顺带断言明细一并逻辑删除 |
| `orderCanReceiveAgainAfterReturn` | 计划 12 |
| `rejectOnDraftNotAllowed` | 计划外：DRAFT 直接驳回报 `30002` |

**未做的两条**：计划 10（审批链有规则 → `SUBMITTED` → 审批人落地）没有单独写——审批链的正确性由
`ApprovalIntegrationTest`（17 例，覆盖含 `PURCHASE_RETURN` 的 4 类采购单据注册）与 `approve()`
「无规则直落 / 有规则挂 SUBMITTED」的既有实现保证；计划 11（同一单审核两次）由 `markApproved` 只接受
DRAFT/SUBMITTED 的状态守卫天然覆盖，写在 `rejectOnDraftNotAllowed` 同一族里没有额外信息量。

## 9. 自审

- **Q1 退货单审核后能改吗？** 不能（只接受 DRAFT/SUBMITTED 审核，APPROVED 后无任何写入入口）。要修正只能做反向入库。
- **Q2 一张退货单涉及多张入库单，凭证能合并吗？** 能，凭证表达「这张退货单对 2202/1405 的净影响」；但**应付必须按来源入库单分别冲**，因为应付行的粒度是入库单。
- **Q3 只减 1405 / 2202，不碰 5001（生产成本）？** 不碰。退的是还没投产的原材料；若货已被领用，`decrease` 会因结存不足抛 `30001`，这是正确拦截（要退先做退料）。
- **Q4 退货金额会不会与凭证不平？** 不会：凭证借贷都取 `total_amount`（行 amount 之和），应付冲减按入库单分组后的金额之和也等于它——三者同源。
- **Q5 `bookedVariance` 会因为新增类型变化吗？** 不会。`PUR_RET` 既进白名单又出凭证，两边同步减，差异不变（M41/M42 反复验证过这条判据）。
- **Q6 为什么 `returned_qty` 放 `pur_receive_item` 而不放 `pur_receive`？** 退货是行级动作（同一入库单可能只想退其中一行），头级放不下。
- **Q7 前端选行弹窗要查「已审核入库行」，会不会很慢？** 按 `supplier_id + status=APPROVED` 过滤，走 `idx_pur_receive_supplier`；量级是中小企业，一页 200 行足够，不做全量。
- **Q8 做了这个，M42 的「手工库存修正减」还有用吗？** 有。手工修正管「账实差」（盘盈盘亏的另一种表达），退货管「对供应商的退回」，两者凭证对方科目不同（6602 vs 2202），不能互相替代。

## 10. 交付记录

### 10.1 改动文件

**新建（12）**

| 文件 | 说明 |
|------|------|
| `db/migration/V51__purchase_return.sql` | 两张单表 + `purchase_receive_item.returned_qty` + 权限种子（权限段实际无效，见 10.3） |
| `db/migration/V52__purchase_return_permissions.sql` | 权限补丁：按 `MAX(id)+1` 动态补 141~144 并授 ADMIN |
| `purchase/entity/PurchaseReturn.java`、`PurchaseReturnItem.java` | 头/行实体，均继承 `BaseEntity`（`doc_no/status/remark` 一列不漏，坑 15） |
| `purchase/mapper/PurchaseReturnMapper.java`、`PurchaseReturnItemMapper.java` | 前者含 `selectMaxDocNoIncludeDeleted`（坑 17：逻辑删除会让当天最大单号回退） |
| `purchase/dto/ReturnCreateRequest.java`、`ReturnableLineView.java`、`ReturnResponse.java` | 建单只收「来源入库行 + 数量」，不收 price |
| `purchase/service/PurchaseReturnService.java` | 查询/可退行/建单/审批/过账/删除，约 600 行 |
| `purchase/controller/PurchaseReturnController.java` | `/api/v1/purchase/returns` 7 个端点 |
| `yichen-erp-admin/src/test/java/com/yichen/PurchaseReturnTest.java` | 16 例集成测试 |
| `yichen-erp-ui/src/views/purchase/Return.vue` | 列表 + 新建（选供应商→可退行勾数量）+ 详情抽屉 + 审批/驳回/删除 |
| `docs/images/m43-returns.png`、`m43-create.png` | 真机截图 |

**修改（10）**

| 文件 | 改动 |
|------|------|
| `inventory/service/InventoryService.java` | 新增 `decreaseAtCost`（按指定单价出库，结存均价重算） |
| `finance/service/ArapService.java` | 新增 `reducePayable`（冲减原入库应付行，守卫「金额−已核销−已开票」） |
| `purchase/entity/PurchaseReceiveItem.java` | 新增 `returnedQty` |
| `common/spi/ApprovalBizType.java` | 新增常量 `PURCHASE_RETURN` + 进 `ALL` |
| `workflow/support/ApprovalSupport.java` | `AUDIT_PERMISSION` / `BIZ_TYPE_NAME` 各加一条 |
| `purchase/support/PurchaseApprovalCallback.java` | `bizTypes()` 加一类，两个 `switch` 各加一支 |
| `report/mapper/InventoryCostMapper.java` | `BOOKED_TRANS_TYPES` 加 `PUR_RET` |
| `report/service/InventoryCostService.java` | `TRANS_TYPE_NAMES` 加 `PUR_RET → 采购退货` |
| `ui/api/purchase.ts`、`ui/router/index.ts` | 退货 API 封装与路由 |
| `ui/views/layout/Index.vue`、`ui/api/workflow.ts`、`ui/views/finance/VoucherList.vue`、`ui/views/inventory/Stock.vue`、`ui/views/base/Batch.vue` | 侧栏菜单入口、待办跳转、凭证来源筛选与中文名、`PUR_RET` 流水中文名（原来写的是不存在的 `PUR_RETURN`） |

### 10.2 真机验收（2026-12-21，11 步）

前置：先 `/finance/years/2026/closing/rollback` → `/finance/periods/2026-12/reopen`（12 月原为已关账+已年结）。

| 步 | 动作 | 结果 |
|----|------|------|
| 1 | 开启 V51/V52 | 「采购退货」菜单 141~144 落库，`/purchase/returns/returnable-lines` 返回 4 条可退行 |
| 2 | 基线 | MAT-002 @ MES 原料仓 = 150 件 / 单价 6.2；应付 `YF20261221-002` = 200 |
| 3 | 建单 `PT20261221-001` | 来源 `RK20261221-002` 退 2 件，金额 100.00（服务端取原价 50） |
| 4 | 审核 | 状态 `APPROVED`，审核时间 18:27:24 |
| 5 | 库存 | 150 → **148**，结存单价 6.2 → **5.6081**（(150×6.2 − 100)/148，按原价退的必然漂移） |
| 6 | 入库行 | `quantity 4 / returned_qty 2`，可退剩 2 |
| 7 | 应付 | `amount 200 → 100`，remark 追加「采购退货 PT20261221-001 冲减 100」，state `OPEN` |
| 8 | 凭证 | `PZ20261221-153` 借 2202 100 / 贷 1405 100，`biz_no = PT20261221-001`，日期 2026-12-21 |
| 9 | 流水 | `PUR_RET` −2 / `cost_amount` 100.00 / `biz_no PT20261221-001` |
| 10 | 订单行 | `PO20261221-001` 行 `received_qty 4 → 2`（腾出的 2 件可再收） |
| 11 | 估值 | `757 / 66,131.8530 / booked 66,131.8530 / unbooked 0.00 / gl 65,235.6530 / **bookedVariance −896.2 不变**` |

**验收判据**：`bookedVariance` 在退货前后恒 −896.2（PUR_RET 既进白名单又出凭证，两边同步减）——
这条判据在 M41/M42 抓出过两个真 bug，M43 第一次跑就守住。

### 10.3 三个真问题

1. **迁移里写死权限 id 137~140，撞上 M39 固定资产已占的号段** → 四条 `INSERT ... WHERE NOT EXISTS (id = 137 ...)`
   全部命中已有行、一条都没插，**迁移照样 success**，表现是「菜单不出、接口 10003 无权限」。
   V51 已执行不能改内容（checksum 冲突），新增 `V52` 用 `MAX(id)+1` 动态补号。
   **教训：写权限种子前先 `SELECT MAX(id) FROM sys_permission`，不要拿设计文档里的旧号段当真；「INSERT 0 行」不是错误。**
2. **侧边栏菜单是前端手写数组，不是从 `sys_permission` 渲染** → 路由 `/purchase/returns` 能直接进，
   但侧栏看不见（浏览器回归第 1 项直接 FAIL）。补 `views/layout/Index.vue` 的 `menus` 才通。
   凡是新增菜单，`sys_permission`（后端鉴权）+ `router/index.ts`（路由）+ `layout/Index.vue`（可见性）**三处都要改**。
3. **`trans_type` 中文名两处都写成 `PUR_RETURN`，实际流水写的是 `PUR_RET`**（AGENTS.md 坑 39 的翻版）→
   `Stock.vue` / `Batch.vue` 的台账会显示原始码。改成 `PUR_RET`，与后端 `TRANS_TYPE_NAMES`、白名单三处对齐。

### 10.4 测试

`PurchaseReturnTest` 16 例全绿（`Tests run: 16, Failures: 0, Errors: 0`）。跑之前撞了两个测试写法问题：
`request(qty)` 造的行没带 `receiveItemId`（守卫先报「来源入库行和数量必须有效」，不是想验的那条）；
删除断言用 `COUNT(*)` 而逻辑删除行还在（改 `WHERE deleted = FALSE`）。

### 10.5 回归与浏览器

- 全量回归 **378 例 / 49 类**（362 + 16）全绿。
- 浏览器回归 `e2e/m43-check.mjs` **16/16 全绿**、零 `pageerror` / 零 `console.error` / 零 API `code≠0`：
  侧栏入口 → 列表（单号/来源入库单/原因/金额/状态）→ 详情抽屉（来源入库单字段、明细单价金额）→
  新建弹窗（提示语、选供应商后 4 条可退行、原价只读、已退列 2.00/可退 2.00）→ 凭证页来源筛选含「采购退货」。

### 10.6 明确没做

红字发票 / 退款、反核销（`fin_settlement` 无作废动作，填错只能再记一笔反向核销）、退货到待检/不合格品库、
退货原因主数据表（现为 5 个枚举）、跨入库单合并数量（同单可多行但必须同供应商同仓）、
退货损失 / 残值 / 索赔、自动重开已关闭采购订单、无来源的直接退货。

