# M44 销售退货单 — 设计文档

> 状态：**已交付**（M44，2026-12-22）。设计口径见 §5，交付与真机数字见 §10。
> 对标：SAP 退货订单（RE）+ 退货交货、Oracle RMA、Odoo `stock.return` + 退款、用友/金蝶销售退货单（红字发货单）。

## 1. 为什么做

M43 把采购侧的「来料不合格」补成了正规单据，销售侧的同款缺口还在：

```bash
grep -rn "退货\|RETURN" yichen-erp-sales/src/main/java | grep -v "return "   # 零命中
```

现在客户退货只有一条路——**手工库存修正增**（`InventoryController.adjust`）。后果比采购侧更严重，因为它同时踩了三本账：

1. **库存回来了，应收没减**：客户欠款仍按原出库金额挂着，业务上已经不可能收回。
2. **收入与成本都不回冲**：出库时已经 借 1122 / 贷 6001 确认收入、借 6401 / 贷 1405 结转成本，退货后这两组分录原样留着 → **毛利虚增**（收入在、货也回来了）。
3. **订单显示已发满**：`sales_delivery_item` 与订单行 `delivered_qty` 都还是原数量，补发时被「超发校验」拦死，只能靠改订单数量绕。

所以这是一条主流程级的缺口，不是补丁能盖住的。

## 2. 对标

| 系统 | 对象 | 关键语义 |
|------|------|----------|
| SAP | 退货订单（订单类型 RE）→ 退货交货（`VL01N` 移动类型 651）→ 贷项凭证 | 退货交货**引用原交货单**、按原价、库存回收到指定库存地点、财务走贷项凭证冲收入与应收 |
| Oracle | RMA（Return Material Authorization） | 必须挂原销售订单行，`RMA` 有独立单号与审批，收货按原成本、应收自动冲减 |
| Odoo | `stock.return`（向导）+ 退款单 | 从原拣货单反向生成，数量受原出库量约束；退款单冲减发票与应收 |
| 用友 / 金蝶 | 销售退货单（红字发货单/红字出库单） | 独立单据、引用原发货单、按原售价、生成红字出库与红字应收 |

**共性四条**：① 独立单据、有单号、有审批；② **必须引用原出库行**，不允许无来源的直接退货；③ 数量受「已出库 − 已退」约束；④ 库存回收 + 应收冲减 + 收入/成本回冲，三者一起动。

**本系统的刻意偏离**（与 M43 同源，都因为下游没有对应动作）：
- **不做红字发票**：发票模块没有冲销动作（`fin_invoice` 只能开不能红冲），所以退货要求「该笔应收的已开票部分必须先处理」，用守卫拦住而不是假装能冲。
- **不做退款单**：`fin_settlement` 没有作废/红字，退款只能靠「反向核销」人工处理，不新建单据表达。
- **不做换货单**：换货 = 退货 + 新出库，两步操作，不引入第三张单据。

## 3. 范围

### 3.1 做

- 表 `sales_return` / `sales_return_item`（V53），`sales_delivery_item` 加 `returned_qty`、`cost_amount`。
- 单号 `XT{yyyyMMdd}-{seq}`（销退），状态机 `DRAFT → SUBMITTED → APPROVED / REJECTED`，可作废（`CLOSED`）。
- 接口六个：列表 / 可退行查询 / 详情 / 新建 / 审核 / 驳回 / 删除（与 M43 采购退货一一对应）。
- 审核落地：库存回收入库（按原出库成本）+ 冲减原出库单应收 + 一张四行凭证（收入回冲 + 成本回冲）+ 回写 `returned_qty`。
- 审批链接入：`ApprovalBizType.SALES_RETURN` + 权限码 `sales:return:audit` + `SalesApprovalCallback`。
- 报表口径：`SALE_RET` 进 `BOOKED_TRANS_TYPES`（第八类）、账页中文名「销售退货」。
- 前端：`views/sales/Return.vue`、`api/sales.ts`、路由、**侧栏菜单数组**（坑 49 三处都要改）。
- 出库超发校验改为认 `returned_qty`（见口径 ③），让退回的货可以补发。

### 3.2 不做（明确）

- 红字发票与贷项凭证、退款单、换货单（同一张单里既退又发）。
- 反核销（`fin_settlement` 无作废动作，见 `docs/settlement-voucher-design.md` §9）。
- 退到待检/不合格品库（退货一律回原出库仓，理由：中小企业没有独立退货仓流程，真要有不合格再走盘点或状态转移）。
- 退货原因主数据表（沿用常量，与 M43 一致）。
- 跨出库单合并数量、部分行分次退的「退货计划」、退货损失与索赔、运费与保险的分摊。
- 退货后自动重开已关闭的销售订单（`CLOSED` 是主动放弃，退货不该悄悄改它）。
- 无来源的直接退货（赠品、样品退回只能走手工库存修正增）。

## 4. 单据模型（V53）

表名前缀对齐既有 `sales_*`（AGENTS.md 里写的 `sal_` 与实现不符，M43 已记过同类问题）。

### 4.1 `sales_return`（头）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 雪花 |
| `tenant_id` | BIGINT | 多租户 |
| `doc_no` | VARCHAR(32) | `XT20261222-001`，唯一索引 `(tenant_id, doc_no) WHERE deleted=FALSE` |
| `customer_id` | BIGINT | 客户（= 原出库单客户，建单时校验一致） |
| `warehouse_id` | BIGINT | 退回仓库（= 原出库仓，跨仓必须拆单） |
| `delivery_id` | BIGINT | **来源出库单**（一张退货单只对应一张出库单，简化引用链） |
| `delivery_doc_no` | VARCHAR(32) | 冗余单号，列表直接显示不走 join |
| `return_date` | DATE | 退货日期，默认今天，决定凭证日期 |
| `reason` | VARCHAR(24) | `QUALITY` / `WRONG_ITEM` / `OVER_DELIVERY` / `PRICE` / `OTHER` |
| `total_qty` / `total_amount` | DECIMAL(18,4) | 头级冗余（明细 sum 回填） |
| `status` | VARCHAR(16) | `DRAFT` / `SUBMITTED` / `APPROVED` / `REJECTED` / `CLOSED` |
| 审计列 | | `version` / `created_*` / `updated_*` / `deleted` / `remark` |

### 4.2 `sales_return_item`（行）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` / `tenant_id` / `version` / 审计列 | | 同上（继承 `BaseEntity`，坑 15：DDL 必须对全列） |
| `return_id` | BIGINT | 头 |
| `delivery_item_id` | BIGINT | **来源出库行**，同单内唯一（`uk_sales_return_item_delivery_item` 不去重，靠应用层校验） |
| `order_item_id` | BIGINT | 冗余到订单行，便于回写与追溯 |
| `material_id` | BIGINT | 物料 |
| `quantity` | DECIMAL(18,4) | 退货数量（> 0） |
| `price` | DECIMAL(18,4) | **取自原出库行 `price`**，请求里不收 |
| `amount` | DECIMAL(18,4) | `price × quantity`，服务端算 |
| `unit_cost` / `cost_amount` | DECIMAL(18,4) | 单位成本 / 成本金额，审核时按原出库行成本摊到本次退量 |
| `outbound_qty` / `returned_qty` | DECIMAL(18,4) | 展示字段（`@TableField(exist=false)`）：原出库量、该行已退量 |

### 4.3 `sales_delivery_item` 补两列

```sql
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS cost_amount  DECIMAL(18,4);
```

- `returned_qty`：累计已退（可退 = `quantity − returned_qty`）。
- `cost_amount`：**M44 起出库审核时回写该行的实际出库成本**（`issue.getTotalCostAmount()`）。这是退货能「按原成本回冲」的唯一可靠来源，见口径 ⑤。历史行为 NULL。

### 4.4 状态机

```
DRAFT ──submit──> SUBMITTED ──approve(末步)──> APPROVED
  │                   │
  │                   └──reject──> REJECTED
  └──delete──> (逻辑删除)          └──delete──> (逻辑删除)
APPROVED ──close──> CLOSED（作废，不回滚已发生的库存/应收/凭证）
```

与 M43 一致：`approve` 不只认 `SUBMITTED`，**草稿首次「审核」= 发起审批**（有规则走流程、无规则直接 `markApproved`）。

## 5. 口径（改代码前逐条过）

**① 必须引用原出库行，价格强制取原出库单价。**
`ReturnCreateRequest` 只收 `deliveryItemId + quantity`（+ 单据头字段）。前端传 `price` 一律忽略，服务端回查 `sales_delivery_item.price`。理由：退货金额直接决定应收冲减额与收入回冲额，让前端传价就等于让前端决定财务数据。

**② 可退量 = 已出库 − 已退，累加走库内计算。**
`returned_qty` 用 `setSql("returned_qty = returned_qty + {0}", qty)`，不「先查再写」——两张草稿同时审核时先查再写会超退（M43 同款，测试 `secondReturnRespectsRemaining` 锁死）。

**③ 不回减 `delivered_qty`，改在出库超发校验里认 `returned_qty`（与 M43 刻意不同）。**
M43 采购退货把订单行 `received_qty` 回减了，因为「退回的货可以再收」是唯一正确语义。销售侧不能照搬：

- `delivered_qty` 是 **M29 承诺达成率的唯一真值**（`delivered_qty >= quantity` 即结案）。回减会把已经按期交付的订单翻回「未交」，历史月份达成率会被追溯改写。
- `delivered_qty` 也是 **M24-A `open-items` 的取数依据**（`delivered_qty < quantity` 的行算未交）。回减会让退回的数量重新变成 MRP 需求 → 自动多生产。

所以：**`delivered_qty` 保持不减**，出库校验改为
`可发 = quantity − delivered_qty + 该订单行已退数量`，退货后可以补发；报表与 MRP 口径完全不动。代价是「毛已发」与「净已发」在列表上必须分开显示（订单行加 `returnedQty` 展示字段，`净已发 = delivered − returned`）。

**④ 应收冲减打在原出库单那一行，守卫「已核销 + 已开票」。**
新增 `ArapService.reduceReceivable(bizType, bizId, amount, remark)`，是 `reducePayable` 的镜像（冲原行而不是插负行，理由见 M43 §5③）：可冲减 = `amount − settled − invoiced`，超了抛 `30002` 并点名「已核销 X、已开票 Y，可冲减只剩 Z（需先红冲发票或反核销）」。金额为 0 的出库（`revenueTotal = 0`，不会生成应收）返回 `null`，不算错。

**⑤ 库存回收按「原出库行的实际成本」，不按当前结存均价。**
来源是 `sales_delivery_item.cost_amount`（M44 起回写）。分摊到本次退量：
`cost = cost_amount × (退货数量 ÷ 原出库数量)`，4 位小数 `HALF_UP`；`unit_cost = cost ÷ 退货数量`（除不尽只用于展示，账面以 `cost_amount` 为准）。

历史出库行 `cost_amount` 为 NULL 时（M44 之前出的货），按流水兜底：`SUM(inv_transaction.cost_amount) WHERE biz_type='SALES_DELIVERY' AND biz_id=? AND material_id=?`；再查不到按 0 记（不抛异常，退货不能因为查不到历史成本就卡死，但要在 `remark` 里留痕「成本按 0 记」）。
理由：M18 退料、M41 退料回冲都是「按原发料成本回冲」，不把期间变动的结存价差灌进损益（见 `docs/material-return-cost-design.md` 的同一结论）。

**⑤-a 退回的批次按原出库流水的批次与数量比例分摊，不能塞进一个「拼接批次」。**
`sales_delivery_item.batch_no` 在一次出库跨多批时是拼接串（`M44-A,M44-B`），直接拿来当入库批次会造出一个不存在的批次号。做法：查 `inv_transaction`（`biz_type='SALES_DELIVERY' AND biz_id=出库单 AND material_id=物料`）拿到每批「批次 + 数量 + 成本」，按各批数量比例把本次退量摊到各批（尾差给最后一批），逐批 `increaseTx(...)` 回原批次。
单批次出库（绝大多数）就是一条流水，摊分退化为「原批次 + 全额」。同一退货行因此可能写多条入库流水，**但凭证与应收仍是一张单一份**（金额先汇总再记账）。

**⑥ 凭证四行，两组借贷各自平衡，绝不能只出一行。**

```
借 1405 库存商品      cost        （货回来了）
  贷 6401 主营业务成本 cost
借 6001 主营业务收入   revenue     （收入冲回）
  贷 1122 应收账款     revenue
```

只出「借 1405 / 贷 1122」会得到「存货增加、应收减少、收入与成本都不动」——资产一增一减看着平，但**毛利被永久虚增**，这正是当前手工修正的老问题。售价与成本金额不同，两组必须分开记。

**⑦ `SALE_RET` 是第八个进账类型，且新业务无历史流水、不需要补账。**
`BOOKED_TRANS_TYPES` 加 `SALE_RET`（坑 40：改了必须同步账页中文名「销售退货」，否则明细账显示原始码）。与坑 47 的区别：坑 47 说的是「给已有历史流水补记账」必须白名单与补账同批；这里是**新类型、上线前库里没有一条 `SALE_RET` 流水**，所以不需要补账接口，`unbookedAmount` 也不会跳变。验收判据：退货前后 `bookedVariance` **纹丝不动**（仍 −896.2）。

**⑧ 库存、应收、凭证、退货数量四者同事务。**
`markApproved` 上 `@Transactional`；期间已关账（`FinanceService.post` 抛 `30004`）→ 整单回滚：单仍 `DRAFT`、流水 0 条、库存未变、`returned_qty` 未动。

## 6. 实现落点

### 6.1 单据（`yichen-erp-sales`）

- 实体 `SalesReturn`、`SalesReturnItem`（继承 `BaseEntity`，DDL 对全列）。
- `SalesReturnMapper`（含 `selectMaxDocNoIncludeDeleted`，坑 17：逻辑删除会让 max 回退撞唯一索引）、`SalesReturnItemMapper`。
- DTO：`ReturnCreateRequest`（`deliveryId` + `List<Line{deliveryItemId, quantity}>` + `reason` + `remark`）、`ReturnableLineView`（出库行 id、物料、批次、`outboundQty`、`returnedQty`、`returnableQty`、`price`）、`SalesReturnResponse`（order + items，与 `DeliveryResponse` 同形）。
- `SalesReturnService`：`page / detail / returnableLines / create / approve / reject / markApproved / deleteReturn / generateDocNo`，结构照抄 `PurchaseReturnService`（约 600 行）。
- `SalesReturnController`：`/api/v1/sales/returns` 下 list / returnable-lines / {id} / create / approve / reject / delete。

### 6.2 库存与财务（`yichen-erp-inventory` / `yichen-erp-finance`）

- **库存入库复用既有 `InventoryService.increaseTx(materialId, warehouseId, batchNo, quantity, price, transType, bizType, bizId, bizNo)`，不新增方法**：它已经支持「指定批次 + 指定单价 + 任意 trans_type」，内部均价按 `(原总量×原成本 + 本次金额) / 新总量` 重算——正好是「按原出库成本回冲」要的语义（M43 加的 `decreaseAtCost` 是它的反向）。硬造一个 `increaseAtCost` 会多一条维护路径，测试还得证明两者一致。
- `ArapService.reduceReceivable(...)`：`reducePayable` 的镜像。
- `SalesDeliveryService.markApproved`：只加一行 `item.setCostAmount(issue.getTotalCostAmount())` + `updateById`（供退货取原成本）。**不改任何既有分录与应收口径**。

### 6.3 审批接入（三处 + 回调）

- `ApprovalBizType` 加 `SALES_RETURN`（并进 `ALL`）。
- `ApprovalSupport`：`AUDIT_PERMISSION` 加 `sales:return:audit`、`BIZ_TYPE_NAME` 加「销售退货单」。
- `SalesApprovalCallback`：注入 `returnService`、`bizTypes()` 加一类、两个 `switch` 各加一支（`markApproved` / `markRejected`）。

### 6.4 报表

- `InventoryCostMapper.BOOKED_TRANS_TYPES` 加 `SALE_RET`（注释「七类」改「八类」）。
- `InventoryCostService.TRANS_TYPE_NAMES` 加 `SALE_RET → 销售退货`。

### 6.5 前端

- `api/sales.ts`：`ReturnItem` / `SalesReturn` / `ReturnableLine` 三组类型 + 7 个函数。
- `views/sales/Return.vue`：列表（单号/客户/退回仓/来源出库单/日期/原因/数量/金额/状态）、新建弹窗（先选出库单、列可退行、填数量、跨仓提示拆单）、详情抽屉 + `ApprovalTrace biz-type="SALES_RETURN"`、驳回归必须 `.catch(() => null)`。
- `router/index.ts` 加 `sales/returns`；**`views/layout/Index.vue` 的 `menus` 数组加一项**（坑 49）。
- 三处映射同步：`api/workflow.ts` 的 `BIZ_ROUTES`、`views/finance/VoucherList.vue`（筛选 + `BIZ_LABELS`）、`Stock.vue` / `Batch.vue` 的 `trans_type` 中文映射与筛选。

## 7. 迁移与权限（V53）

```sql
-- V53__sales_return.sql
-- 1) sales_return / sales_return_item（全 BaseEntity 列）
-- 2) sales_delivery_item 补 returned_qty / cost_amount
-- 3) 权限种子：sales:return / :edit / :delete / :audit，parent_id 用 code 反查 biz:sales（销售管理，V2 的 id=23，但迁移里不写死）
```

**权限 id 一律动态取**（坑 48）：`(SELECT COALESCE(MAX(id),0)+1 FROM sys_permission)` 逐条插入，ADMIN 授权用 `MAX(id) + ROW_NUMBER() OVER (ORDER BY p.id)` + `NOT EXISTS(role_id, permission_id)` 幂等。M43 之后 `sys_permission` 最大 id 是 144（V52 落地 141~144），但**迁移里不写死这个数字**；父节点同样 `(SELECT id FROM sys_permission WHERE code = 'biz:sales')`。

## 8. 测试计划（`SalesReturnTest`，约 15 例）

| # | 用例 | 断言重点 |
|---|------|----------|
| 1 | `fullChainReturn` | 库存回增、应收冲减、凭证四行、`returned_qty`、状态 APPROVED |
| 2 | `priceAlwaysInheritedFromDeliveryLine` | 请求里塞 price 被忽略，落库价 = 原出库价 |
| 3 | `rejectOverReturnable` | 超退抛 30002/10001 |
| 4 | `secondReturnRespectsRemaining` | 先退 2 再退剩余，第三次被拒 |
| 5 | `duplicateDeliveryItemRejected` | 同一行在请求里出现两次 |
| 6 | `crossCustomerRejected` | 出库单客户与退货客户不一致 |
| 7 | `warehouseMismatchRejected` | 退回仓 ≠ 原出库仓 |
| 8 | `draftDeliveryRejected` | 未审核出库单不能退 |
| 9 | `settledReceivableRejected` | 已核销 → 拒绝并点名 |
| 10 | `invoicedReceivableRejected` | 已开票 → 拒绝并点名 |
| 11 | `stockReturnedAtOriginalCost` | 退回来的库存均价 = 原成本价，不是当前结存均价 |
| 12 | `closedPeriodRollsBack` | 关账后审核整单回滚（单仍 DRAFT、流水 0、`returned_qty` 未动） |
| 13 | `zeroRevenueSkipsVoucher` | 0 金额出库对应的退货不出凭证 |
| 14 | `deleteOnlyDraftOrRejected` | 已审核不可删 |
| 15 | `deliveredQtyNotReducedButCanReship` | `delivered_qty` 不变、补发不被超发校验拦 |

## 9. 自审

**Q1 为什么不能复用出库单做「负数量出库」？**
负数量会穿透 `issue` 的 FIFO 分配（`quantity<=0` 没有定义），而且出库单的 `delivered_qty` 回写、应收 `ensureReceivable` 的幂等键都按正数金额写死。独立单据 + 冲原行是 M43 验证过的形状。

**Q2 为什么一张退货单只能对应一张出库单？**
引用链简单：`reduceReceivable` 的幂等键是「原出库单 id」，一张退货单跨两张出库单就要冲两行应收，头级冗余字段也要变成一对多。跨单退货业务上极少（客户一次退的货通常来自同一批交付），真需要就建两张单。M43 采购退货也是同一条约束。

**Q3 退货金额口径是售价还是成本？**
两个都要：**冲应收/冲收入用售价**（`amount`），**回冲成本用原成本**（`cost_amount`）。混用会一边虚增毛利、一边让存货账对不上。

**Q4 已开票的应收怎么办？**
直接拒绝（`30002` 点名），提示先红冲发票。理由与 M43 一致：发票模块没有红冲动作，系统不能假装冲了。这不是缺陷漏做，是**用守卫把上游缺口显式暴露**。

**Q5 `returned_qty` 放在 `sales_delivery_item` 而不是订单行，够用吗？**
够。可退量与可补发量都按「出库行」聚合；订单行层面的「已退合计」由 `sales_delivery_item` 按 `order_item_id` 汇总得到（列表用一次 `IN` 批量回填，不做 N+1）。

**Q6 退货后 MRP 会不会把退回来的货当成新需求？**
不会。`open-items` 只看 `delivered_qty < quantity`，而 `delivered_qty` 不减（口径 ③）。这也正是不能照抄 M43 的原因——采购侧回减 `received_qty` 是安全的，销售侧回减会让 MES 重新净需求、多下工单。

**Q7 期间关账与反年结的影响？**
凭证日期取 `return_date`（默认今天），关账拦的是「往已关月份补账」；测试 12 例锁死整单回滚。真机验收需要 2026-12 处于 OPEN（当前就是 OPEN，M43 验收后未恢复关账）。

**Q8 会不会让存货对账变差？**
不会，且是修正。`SALE_RET` 进白名单后，回放的存货金额与 1405 同步增加，`bookedVariance` 应纹丝不动（口径 ⑦）。**如果它变了，说明金额方向或白名单出了问题**——这是验收的第一判据。

**Q9 为什么要有 `cost_amount` 新列，不能从流水现查？**
流水 `inv_transaction` 只有 `biz_id`（出库单）+ `material_id`，同一出库单同一物料若跨多批次，`SUM(cost_amount)` 能求和但**无法拆到具体行**；而退货是按行退的。把行成本在出库时就落库，退货取行成本即可，也顺便修掉「事后查不到行成本」这个既有短板。回写只是一行 `updateById`，不影响任何既有分录。

**Q10 为什么单元格成本要摊批次，而不是把退量一股脑按均价入一个批次？**
批次账是 MES 追溯与 FIFO 的依据。退货把数量塞进一个挂着「拼接批次号」的假批次，之后 FIFO 出库会按这个假批次计算，批次追溯就断了。按原流水比例摊回原批次，等于「这些货回到它原来的批次里」，FIFO 与追溯都自洽。摊分只影响库存维度，凭证金额仍是单头汇总，不会因为多批变成多张凭证。

**Q11 复用 `increaseTx` 会不会被将来改坏？**
风险点只有一个：它内部按「移动加权平均」重算 `cost_price`，若有人把 `price` 当成「售价」传进来，结存成本就会被污染。文档与代码注释都要写清「这里的 price 是**成本单价**，退货取原出库成本，不是原售价」——这也是为什么退货行的 `price`（售价）与 `unit_cost`（成本）必须是两个字段，绝不能合并。

## 10. 交付记录

### 10.1 改动文件

**新建（13）**

| 文件 | 说明 |
|------|------|
| `db/migration/V53__sales_return.sql` | 两张单表 + `sales_delivery_item` 补 `returned_qty`/`cost_amount` + 权限四条（`MAX(id)+1` 动态取号，145~148） |
| `sales/entity/SalesReturn.java`、`SalesReturnItem.java` | 头/行实体；头多一列 `total_cost`（售价与成本分开记，§4.1 表未列，实现时补） |
| `sales/mapper/SalesReturnMapper.java`、`SalesReturnItemMapper.java` | 前者含 `selectMaxDocNoIncludeDeleted`（坑 17），后者含 `sumReturnedByOrderItem` |
| `sales/dto/SalesReturnCreateRequest.java`、`SalesReturnableLineView.java`、`SalesReturnResponse.java` | 建单只收「来源出库行 + 数量」；DTO 再多带可选 `customerId`/`warehouseId` 供跨客户/跨仓校验 |
| `sales/service/SalesReturnService.java` | 查询/可退行/建单/审批/过账/作废/删除 + `resolveItemCost`/`restoreStockByOriginalBatches`，约 600 行 |
| `sales/controller/SalesReturnController.java` | `/api/v1/sales/returns` 8 个端点（含 `close`） |
| `inventory/dto/BatchOutflow.java` | 原出库批次摊分用的只读视图（batchNo / quantity / costAmount） |
| `yichen-erp-admin/src/test/java/com/yichen/SalesReturnTest.java` | 17 例集成测试（计划 15 例，实现时多 `restoreSpreadsAcrossOriginalBatches`、`rejectOnDraftNotAllowed`） |
| `yichen-erp-ui/src/views/sales/Return.vue` | 列表 + 新建（选出库单→可退行勾数量）+ 详情抽屉 + 审核/驳回/作废/删除 |
| `docs/images/m44-returns.png`、`m44-create.png` | 真机截图 |

**修改（15）**

| 文件 | 改动 |
|------|------|
| `finance/service/ArapService.java` | 新增 `reduceReceivable`（镜像 `reducePayable`，守卫「金额−已核销−已开票」） |
| `sales/entity/SalesDeliveryItem.java` | 新增 `returnedQty`、`costAmount`（出库时落成本总额，退货时按比例取） |
| `sales/mapper/SalesDeliveryItemMapper.java` | 新增 `sumReturnedByOrderItem` |
| `sales/service/SalesDeliveryService.java` | `markApproved` 回写 `cost_amount`；新增 `allowableToDeliver`（`quantity − delivered_qty + 已退量`），`create` 与 `markApproved` 两处改用它 |
| `inventory/mapper/InvTransactionMapper.java` | 新增 `selectOutboundBatches`（`-SUM(quantity)`、`quantity < 0`、按最早流水排序） |
| `inventory/service/InventoryService.java` | 新增只读 `outboundBatches(bizType, bizId, materialId)` |
| `common/spi/ApprovalBizType.java` | 新增 `SALES_RETURN` 并进 `ALL` |
| `workflow/support/ApprovalSupport.java` | 权限码 `sales:return:audit`、名称「销售退货单」 |
| `sales/support/SalesApprovalCallback.java` | `bizTypes()` 加一类，两个 `switch` 各加一支 |
| `report/mapper/InventoryCostMapper.java` | `BOOKED_TRANS_TYPES` 加 `SALE_RET` |
| `report/service/InventoryCostService.java` | `TRANS_TYPE_NAMES` 加 `SALE_RET → 销售退货` |
| `ui/api/sales.ts` | 退货 8 个 API + 类型 |
| `ui/router/index.ts`、`ui/views/layout/Index.vue` | 路由 + 侧栏菜单入口（坑 49 三处） |
| `ui/api/workflow.ts`、`ui/views/finance/VoucherList.vue` | 待办跳转 `SALES_RETURN`、凭证来源筛选与中文名 |
| `ui/views/inventory/Stock.vue`、`ui/views/base/Batch.vue` | `SALE_RET → 销售退货` 流水中文名、追溯跳转 |

### 10.2 真机验收（2026-12-22）

前置：真机库原为 V52，启动后 Flyway 自动执行 V53（`Successfully applied 1 migration ... now at version v53`）。
权限落 145~148 并授 ADMIN(role_id=1) 四条。

| 步 | 动作 | 结果 |
|----|------|------|
| 1 | 基线 | 出库单 `SD20261221-002`（客户 华东贸易有限公司 / MES 原料仓）2 件 × ¥100；应收 `YS20261221-002` = 200；MAT-001 @ MES 原料仓 = 115 件 / 单价 13.2787 |
| 2 | 可退行 | `GET /sales/returns/returnable-lines?deliveryId=…` 回 1 行：出库 2 / 已退 0 / 可退 2 / 售价 100 |
| 3 | 建单 | `XT20261222-001` 退 1 件，售价 100.00、`totalCost` 草稿期为 0 |
| 4 | 审核 | `APPROVED`，售价 100.00 / 成本 **13.2787**（= 该出库流水 26.5574 ÷ 2） |
| 5 | 库存 | 115 → **116**，结存单价 13.2787 不变（按原成本回增，均价不动） |
| 6 | 流水 | `SALE_RET` +1 / `cost_amount` 13.2787 / `biz_no XT20261222-001` / `balance_qty 116` |
| 7 | 出库行 | `returned_qty 0 → 1`；`cost_amount` 原为 NULL，按流水**兜底回写 26.5574**（整行出库成本，不是退货部分） |
| 8 | 应收 | `YS20261221-002` 200 → **100**，state 仍 `OPEN` |
| 9 | 凭证 | `PZ20261222-001`：借 1405 13.2787 / 贷 6401 13.2787；借 6001 100 / 贷 1122 100 |
| 10 | 可退行 | 出库 2 / 已退 1 / 可退 **1** |
| 11 | 估值 | 758 / 66,145.1317 / booked 66,145.1317 / unbooked 0.00 / gl 65,248.9317 / **bookedVariance −896.2 不变** |

**验收判据**：`bookedVariance` 前后恒 −896.2（`SALE_RET` 既进白名单又出凭证）；`unbookedAmount` 仍 0.00。
两条都守住，说明 M44 没有把「已记账业务」漏成「未记账」。

### 10.3 两个真问题

1. **`sales_delivery_item` 的历史行没有成本总额，退货成本只能从流水兜底**：V53 只加了列，没回填。
   若 `resolveItemCost` 只认 `cost_amount`，M44 之前出的所有出库单退货都会算出成本 0（凭证少两行、COGS 不回冲）。
   实现是「优先 `cost_amount`，NULL 时按 `SALE_OUT` 流水 `-SUM(cost_amount)/-SUM(quantity)` 兜底，并顺带回写」——
   真机第 7 步就是这个分支跑出来的：NULL → 26.5574。
2. **「可发数量」不能靠回减 `delivered_qty`**：退货后订单行 `delivered_qty` 原样留着（历史与快照都不动），
   改在 `allowableToDeliver = quantity − delivered_qty + SUM(returned_qty)` 里认已退量。
   这样「退 1 件能补发 1 件」成立，而订单行的「已发」仍是真实的实发累计——两种口径互不污染。

### 10.4 测试

`SalesReturnTest` **17 例全绿**（`Tests run: 17, Failures: 0, Errors: 0`）。
过程中修了三处**测试/实现自身**的问题（都不是业务口径错）：
① 缺 `import` 与两个 DTO 字段（`customerId`/`warehouseId`）导致 test-compile 失败；
② 首次跑整类 5 例 error，根因是同机 jxf-boot 的测试清理脚本 `docker rm -f $(docker ps -aq --filter label=org.testcontainers=true)`
把本项目的 PG 容器删了（坑 50 复现，等对方跑完即恢复）；
③ `deleteOnlyDraftOrRejected` 断言「作废不回滚库存」写 90，实际 92（100 出库 10、退货回增 2）——期望值笔误，已改成 92 并注明算式。

### 10.5 回归与浏览器

- 全量回归 **395 例 / 48 类**（378 + 17）全绿。
- 浏览器回归 `e2e/m44-check.mjs` **21/21 全绿**、零 `pageerror` / 零 `console.error` / 零 API `code≠0`：
  侧栏「销售退货单」入口 → 列表（单号 / 客户 / 来源出库单 / 原因 / 退货金额 100.00 / 退货成本 13.28 / 已审核 / 作废按钮）→
  详情抽屉（来源出库单、退货金额与退货成本分开、明细 MAT-001 成本单价 13.28）→
  新建弹窗（选出库单后 1 条可退行、已退 1.00 / 可退 1.00、原售价只读、客户与仓库只读带出）→
  凭证页来源筛选含「销售退货」并能筛出 `PZ20261222-001`（¥113.28）→ 库存台账页正常。

### 10.6 明确没做

红字发票 / 贷项凭证、退款单与换货单、反核销（`fin_settlement` 无作废动作）、退到待检/不合格品库、
退货原因主数据表（5 个枚举）、跨出库单合并数量（一张退货单只挂一张出库单）、退货计划与 RMA 号、
退货损失与索赔、运费/保险分摊、自动重开已关闭销售订单、无来源的直接退货。
