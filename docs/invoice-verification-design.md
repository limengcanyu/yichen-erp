# 发票校验（行级三单匹配）设计 — M12-K-B

> 状态：设计（2026-12-17）。上一期 M12-K-A 只做到金额级（订单能看到「已入库 / 已开票金额」、发票能回溯到订单），本期的目标是把「已开票数量」做到行级，让采购订单行能与入库行、发票行逐行对上。

## 1. 为什么做、做到什么程度

**痛点**：现在一张进项发票只有一个总额，挂在应付单（=一张入库单）上。业务上三张单（采购订单 / 入库单 / 发票）对不上号时，只能靠人工翻单据；订单行也不知道「这批料开过多少票」。

**对标口径**

| 系统 | 对应功能 | 关键语义 |
|------|----------|----------|
| SAP MM | 发票校验（MIRO/LIV） | 发票行参照采购订单行/收货行做三单匹配，数量与价格按容差校验，差异挂「GR/IR 清算」 |
| Oracle EBS | 应付发票匹配（2-way / 3-way match） | 发票行匹配 PO 行或收货行，超量超价需人工放行 |
| 用友 / 金蝶 | 采购发票与入库单核销 | 发票有明细行，按入库行带出数量，核销后回写入库行已开票数量 |
| Odoo | Vendor Bill 关联 PO 行与收货 | 行级 `purchase_line_id`，账单行数量受已收数量约束 |

**本期范围（只做核心）**

- 进项发票支持明细行：一行对应一条**入库单行**（`purchase_receive_item`），数量不得超过该入库行未开票数量，单价默认带入库价、可改
- 开票（ISSUED）时行级累加 `purchase_receive_item.invoiced_qty`，作废（VOID）时回退
- 采购订单行能看到「已开票数量」（由其入库行的 `invoiced_qty` 汇总，展示字段，不落列）
- 旧的「只填总额」方式继续可用（不带明细行时按头级金额开票，行为与 M12-K-A 一致），避免破坏已有单据与脚本

**不做（明确划走）**

- 价格容差与「超价放行」（SAP 的 price variance / 容差组）：中小场景先靠人工改价，不做容差表
- GR/IR 中间科目与价格差异凭证：凭证体系目前只走「出库/入库审核时记账 + 发票只更额度」，不在本期拆
- 税额与不含税/含税换算：整个系统目前是价税合计口径，税务集成单独立项
- 销项发票明细行：销售侧没有「发货行 → 发票行」的强需求，保持总额
- 部分行开票后修改已开票行（红冲）：靠作废整张发票重开，不做行级红冲

## 2. 数据模型

### 2.1 新表 `fin_invoice_item`（V27）

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | BIGINT PK | 雪花 |
| `tenant_id` | BIGINT NOT NULL DEFAULT 0 | 租户 |
| `invoice_id` | BIGINT NOT NULL | 归属发票 |
| `line_no` | INT NOT NULL | 行号，从 1 开始 |
| `receive_item_id` | BIGINT | 来源入库单行（进项）；手工行可为 null |
| `order_item_id` | BIGINT | 冗余的采购订单行，便于按订单行汇总 |
| `material_id` | BIGINT NOT NULL | 物料 |
| `quantity` | DECIMAL(18,4) NOT NULL | 本次开票数量 |
| `price` | DECIMAL(18,4) NOT NULL DEFAULT 0 | 开票单价（默认取入库价） |
| `amount` | DECIMAL(18,4) NOT NULL DEFAULT 0 | 行金额 = 数量 × 单价 |
| 其余 | | `doc_no/status/version/created_*/updated_*/deleted/remark`（继承 `BaseEntity` 惯例，`doc_no/status` 可空） |

索引：`idx_fin_invoice_item_head (tenant_id, invoice_id)`、`idx_fin_invoice_item_receive (receive_item_id)`。

### 2.2 入库行加已开票数量（V27）

`ALTER TABLE purchase_receive_item ADD COLUMN invoiced_qty DECIMAL(18,4) DEFAULT 0;`

语义：该入库行被**已开票（ISSUED）**发票占用的数量。作废回退，草稿不占。

### 2.3 不新增列的地方

- `purchase_order_item.invoiced_qty` 不落库：它严格等于「该订单行所有入库行的 `invoiced_qty` 之和」，落列会多一个同步点（AGENTS 已有同类结论：已在表里的关系不要为展示再加冗余列）。用 `@TableField(exist=false)` 展示字段 + 一次 `in` 汇总。

## 3. 模块边界

finance 依赖不到 purchase（`purchase → finance` 是既有单向依赖），所以入库行读写走 SPI：

```java
// yichen-erp-common/.../common/spi/PurchaseReceiveTrace.java
List<ReceiveLine> receiveLines(Long receiveId);                 // 入库单 → 行（含未开票数量）
Map<Long, BigDecimal> orderItemInvoicedQty(Collection<Long> orderItemIds); // 订单行 → 已开票数量
void incrementInvoicedQty(Map<Long, BigDecimal> deltaByReceiveItemId);      // 开票累加
```

`ReceiveLine` 作为 common 记录类型（`receiveItemId / orderItemId / materialId / quantity / price / invoicedQty`）。purchase 侧 `PurchaseReceiveTraceImpl` 实现；finance 用 `ObjectProvider` 可选注入，缺失时（单模块启动）退化为「只能按总额开票」，不报错。

累加必须在校验后同事务执行，且用 `UPDATE ... WHERE invoiced_qty + ? <= quantity` 的条件更新兜住并发（返回 0 行即超开，抛 `30002` 回滚整单）。

## 4. 接口与口径

### 4.1 登记发票（扩展）

`POST /api/v1/finance/invoices`，`InvoiceCreateRequest` 增加：

```json
{ "invoiceType": "INPUT", "targetId": 123, "remark": "",
  "items": [ { "receiveItemId": 456, "quantity": 30, "price": 3.2 } ] }
```

规则：

1. `items` 为空 → 原行为：`amount` 必填、必须 ≤ 应付剩余可开票额
2. `items` 非空 → 只允许 `INPUT`；`amount` 可省略，服务端按行汇总（传了就校验与汇总一致，误差 0.01 内以汇总为准）
3. 每行：`receiveItemId` 必须属于 `targetId` 对应应付单的入库单（`fin_payable.biz_type='PURCHASE_RECEIVE' AND biz_id=receive_id`）；`quantity > 0`；`quantity ≤ 入库行 quantity - invoiced_qty`
4. `price` 省略时取入库行单价；行金额 = `quantity × price`（4 位小数 HALF_UP）
5. 头金额汇总仍要 ≤ 应付剩余可开票额（与 M12-K-A 的额度校验叠加，双保险）

### 4.2 开票 / 作废

- `issue`：先按原逻辑校验并更新 `fin_payable.invoiced_amount`，再对每行 `incrementInvoicedQty(+qty)`；条件更新失败 → 抛「入库行已开票数量超出本次入库数量，请刷新后重试」，整单回滚
- `void`：先回退 `fin_payable.invoiced_amount`，再 `incrementInvoicedQty(-qty)`；不允许出现负值（同为条件更新）

### 4.3 详情与订单行

- `GET /api/v1/finance/invoices/{id}` 返回 `items`（按 `line_no`）；头金额与行汇总不一致时以头为准（历史单无行）
- 采购订单详情：`PurchaseOrderResponse.items[].invoicedQty`（展示字段，来源 SPI 汇总），前端采购明细加「已开票」列；列表不加（列已多，且行级数字对列表无意义）
- 新增 `GET /api/v1/finance/invoices/receive-lines?payableId=`（`fin:invoice` 权限）：返回该应付单对应入库单的**可开票行**（`quantity - invoiced_qty > 0`），供前端「按入库行开票」下拉

## 5. 前端

发票登记弹窗（`views/finance/Invoice.vue`）在选进项且选了应付单后：

- 显示「按入库行登记」开关（默认关，保持旧流程）
- 打开后拉 `receive-lines`，表格列出物料 / 入库数量 / 已开票 / 本次数量（可编辑，≤ 剩余）/ 单价（可编辑）/ 行金额，底部合计
- 提交时把行带进 `items`，`amount` 传合计
- 发票详情抽屉对进项显示明细行表（物料 / 数量 / 单价 / 金额 / 来源入库行）
- 采购订单详情抽屉的采购明细表加「已开票」列（`invoicedQty`，0 显示 `-`）

## 6. 测试（`InvoiceVerificationTest`，继承 `PostgresIntegrationTest`）

1. 按入库行开票：入库 100 → 发票行 30 → 开票后入库行 `invoiced_qty=30`、订单行汇总 30、应付 `invoiced_amount=96`
2. 超开被拒：同一入库行再开 80（剩余 70）→ `PARAM_ERROR`，且 `invoiced_qty` 仍为 30
3. 作废回退：作废后 `invoiced_qty=0`、应付额度恢复、订单行汇总归零
4. 并发/条件更新：预置 `invoiced_qty=90` 再开 20 → 条件更新 0 行，整单回滚，应付额度不变（等价断言见测试内注释）
5. 老流程不回归：不带 items 的总额开票仍可用（复用 M12-K-A 用例）

## 7. 验收

- `mvn clean package` 全绿（72 + 5）
- 真机：用 `RK20261216-001`（MAT-002 100 件 3.2）按行开 30 → 订单行「已开票 30」；再开 70 → 行 100；作废 → 归零
- 浏览器回归：登记弹窗按行登记、详情明细表、订单详情已开票列，0 `pageerror` / 0 接口 `code≠0`
