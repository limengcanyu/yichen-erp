# 产成品成本重估（M22-B）设计

> 前置：M22-A 已让 MES 完工入库按「工单材料成本净额」定价（`docs/finished-goods-material-cost-design.md`）。
> 本文解决它的尾巴：**成本算不出来时先用默认价入库，事后算出来了怎么改账**。

## 1. 问题

M22-A 的完整性门槛是「有一行领料没回填金额就不传金额」，ERP 退回默认价（配置项
`yichen.mes.erp.default-inbound-price`）。这个降级是必要的（总比传 0 好），但它留下一个
**金额已经记进存货、口径却是错的**状态：

- 完工时领料成本还没回写（Outbox 异步、ERP 慢、历史单回填），成品按默认价入了库；
- 事后成本补齐（回填接口 / 退料回写 / 重试），MES 侧净耗金额有了，**ERP 里的成品金额还是默认价**；
- 于是「材料 → 成品」成本链在最后一步仍然断着，而且这次断在一个**已经结账的金额**上。

## 2. 目标与非目标

**目标**

1. 成本补齐后能把已入库的成品金额改成工单实际材料成本；
2. 改动**可追溯**：谁、什么时候、把哪个工单、从多少改到多少、差多少，能在 ERP 里查到单据；
3. 幂等：同一工单同一目标金额重复调用只生效一次；
4. 不破坏台账历史：**不改原入库流水**，另记一条调整流水与一张调整单。

**非目标（留给后续）**

- 成本差异的会计凭证（材料价差进「材料成本差异」科目）：依赖 M21-C 的科目口径，本次只动存货金额；
- 已出库部分的成本追溯（成品已经卖掉，成本差异要进销售成本还是当期损益）：需要期间结账概念，不做；
- 人工与制造费用（M22-C）；
- 标准成本与实际成本对比、成本中心。

## 3. 口径（先定性，再定算法）

### 3.1 只重估「这张单还在库里的数量」

成品入库后可能已经发出去一部分。重估不追溯已出库部分，**只调整「本单入库量中还在手」的那部分**：

```
新单价   = 目标成本总额 / 本单入库数量                      （四位 HALF_UP）
调整数量 = min(本单入库数量, 当前在手量)                     （已出库部分不追溯）
差额     = (新单价 − 本单原入库单价) × 调整数量
台账金额 = 原台账金额 + 差额                                 （均价 = 新金额 / 在手量）
```

- 为什么分母是「本单入库数量」而不是「在手量」：单位成本是这张工单的属性，跟在手量无关。
  用 100 元成本生产 10 件 → 10 元/件，卖掉 4 件后剩下的 6 件也该是 10 元/件。
- 为什么差额乘的是「本单数量」而不是「整批在手量」：**同一批次（同物料+同仓+同批）常叠着多张入库单**，
  每张单的入库单价不同。按整批在手量算差额、并把 `cost_price` 直接置成新单价，会把别的单的成本一起改掉
  ——M22-C-1 真机实测：重估工单 A 的 1 件（原价 63.2，目标 83.2），同批 20 件全被按 83.2 重算（1664），
  而正确结果是台账 235.8 + 20 = 255.8。所以原入库单价必须取**这张单流水自己的** `|cost_amount| / quantity`，
  不能取结存均价。
- 为什么已出库部分不追溯：已卖掉的 4 件的成本已经结转进销售成本，再改它会与已出的凭证打架。
  这部分差异就是 M21-C 的「已实现差异」，本次不处理。

### 3.2 「差额太小」不动账

`|目标金额 − 原入库金额| < 0.01` 视为一致，返回 `skipped=true`，不生成单据。
理由：MES 与 ERP 各自四位舍入，1 分以内的差异反复生成调整单只会污染台账。

### 3.3 只重估「按默认价入的库」

MES 侧只在 `wo_order.finished_cost_amount IS NULL`（完工时没传材料成本）时才发起重估。
一旦重估成功，把目标金额写进这一列，**后续不再自动重估**——同一张工单的成品金额只纠正一次。

要再改（例如退料发生在上次重估之后）走手工接口，并且由人判断。

### 3.4 幂等键带金额

`CA:{工单号}:{目标金额}`。同一金额重复调用命中幂等回放；金额变了则是不同请求，会再调整一次
（这一次的差额按「本单量 ∩ 在手量」算），这是期望行为。

## 4. 数据模型（V33）

新表 `inv_cost_adjust`（一次过账，无草稿态，对标 SAP MR22 物料重估凭证 / 用友成本调整单）：

| 列 | 类型 | 说明 |
|----|------|------|
| id | BIGINT | 雪花 |
| doc_no | VARCHAR(32) | 单号 `CA` + yyyyMMdd + 3 位流水 |
| work_order_no | VARCHAR(64) | MES 工单号（= 原入库流水 `biz_no`） |
| material_id / warehouse_id / batch_no | BIGINT / BIGINT / VARCHAR(64) | 定位台账行 |
| quantity | DECIMAL(18,4) | 原入库数量 |
| revalued_qty | DECIMAL(18,4) | 实际调整数量 = min(原入库数量, 当前在手量) |
| old_price / new_price | DECIMAL(18,4) | 本单原入库单价 / 目标单价 |
| old_amount / new_amount / diff_amount | DECIMAL(18,4) | 调整数量的金额前后与差额 |
| trans_id | BIGINT | 调整流水 id（`inv_transaction`） |
| status | VARCHAR(16) | `ADJUSTED` / `SKIPPED`（跳过也留单，便于回答「为什么没改」） |
| remark | VARCHAR(255) | 「工单 X 到位材料成本 Y」 |
| 审计列 | | `tenant_id/version/created_*/updated_*/deleted`（继承 `BaseEntity`） |

索引：`uk_inv_cost_adjust_doc_no`（不区分 deleted，单号生成要含已删行）、`idx_inv_cost_adjust_wo (work_order_no)`。

`inv_stock` 不加列：成本单价本来就只有一个，改它就是重估。
`inv_transaction` 不加列：调整记 `trans_type = COST_ADJ`、`quantity = 0`、`cost_amount = 差额`。

## 5. 接口

### 5.1 ERP 开放平台（MES 调用）

`POST /api/v1/open/v1/inventory/cost-adjust`，scope `inventory:write`：

```json
{ "workOrderNo": "WO202612180001", "materialCostAmount": 12.60, "idempotencyKey": "CA:WO202612180001:12.6" }
```

响应：

```json
{ "docNo": "CA202612180001", "workOrderNo": "WO202612180001", "adjusted": true,
  "skipped": false, "skippedReason": null, "quantity": 2, "revaluedQty": 2,
  "oldPrice": 10.0000, "newPrice": 6.3000, "oldAmount": 20.0000, "newAmount": 12.6000,
  "diffAmount": -7.4000, "balanceQty": 2, "idempotent": false }
```

错误：

- `40004`（不存在）：该工单在该租户没有 `MES_IN` 入库流水 —— 要么没完工入库，要么单号传错；
- `10001`：`materialCostAmount <= 0`、工单号为空、幂等键不合规；
- `30002`：台账行当前量为 0（货已经发完），无法重估。

### 5.2 ERP 管理端查询

`GET /api/v1/inventory/cost-adjusts?pageNum&pageSize&workOrderNo&docNo`（权限 `inv:stock:view`），
列表返回单据；`GET /{id}` 详情。页面（`/inventory/cost-adjusts`）本次一并给，否则用户只能查库。

### 5.3 MES 手工重估

`POST /api/v1/execution/orders/{id}/revalue-cost`（权限 `exe:wo:edit`）：对已完工且
`finished_cost_amount` 为空的工单，按当前净耗金额补一次重估。已重估过返回
`10005`/`30002` 语义的明确提示（「该工单已完成成本归集，如需再调请用金额接口」——本次先直接拒绝）。

## 6. 改动清单

**ERP**

- `V33__cost_adjust.sql`：新表 + 两个索引；
- `InvCostAdjust`（entity，继承 `BaseEntity`）、`InvCostAdjustMapper`（含 `selectMaxDocNoIncludeDeleted`）；
- `InventoryService.adjustCost(...)`：定位台账 → 算差额 → 改 `cost_price` → 写 `COST_ADJ` 流水 → 返回结果；
  **不在这里插单据**，单据由 `InvCostAdjustService` 落（库存服务不依赖单据表，保持单向）；
- `InvCostAdjustService`：单号生成 + 单据落库 + 幂等交给开放平台；
- `OpenApiCostAdjustService`（openapi 模块）+ `CostAdjustRequest/Response` + controller 方法；
- `InvCostAdjustController`（管理端列表/详情）+ 前端 `views/inventory/CostAdjust.vue` + 路由/菜单/权限种子。

**MES**

- `V29__finished_cost.sql`：`wo_order` 加 `finished_cost_amount DECIMAL(18,4)`、`finished_inbound_no VARCHAR(64)`；
- `WorkOrderCompletedHandler`：入库成功后把「本次提交的金额（可能为 null）」与 `bizNo` 回写工单；
- `ErpOpenApiClient.adjustCost(...)` + `ErpCostAdjustRequest/Response`；
- `MaterialCostRecorder` 写完金额后调 `FinishedCostRevaluator.tryRevalue(workOrderId)`（try/catch 只 WARN）；
- `FinishedCostRevaluator`：判断「已完工 + 未归集 + 净额完整」→ 调 ERP → 回写 `finished_cost_amount`；
- `POST /execution/orders/{id}/revalue-cost` 手工入口；
- 前端工单抽屉：`finished_cost_amount` 有值显示「成本已归集 ¥X」，为空且已完工显示「成本未归集（默认价入库）」。

## 7. 并发与一致性

- 重估在 `@Transactional` 内：改台账 + 写流水 + 插单据同事务，任一步失败全回滚；
- 台账成本单价用条件更新兜并发：`UPDATE inv_stock SET cost_price = ? WHERE id = ? AND version = ?`，
  更新 0 行抛 30002（有人同时在动这行，让调用方重试）；
- 重复调用靠幂等键 + 「差额 < 0.01 跳过」双保险；
- MES 侧触发只在 Outbox 线程里 `try/catch` 包住：重估失败不能让已经成功的领料回写判成失败。

## 8. 测试

**ERP（`CostAdjustTest`，5 例）**

1. 默认价 10 入 2 件 → 目标 12.6 → 单价 6.3、台账金额 12.6、差额 −7.4、流水 `COST_ADJ` 一条（quantity 0）；
2. 已出 1 件（在手 1）→ 目标 12.6 → 只调在手 1 件，差额 = (6.3−10)×1 = −3.7；
3. 目标金额与原金额差 < 0.01 → `skipped=true`、不写流水、单据 `status=SKIPPED`；
4. 同一幂等键重复调用 → `idempotent=true`、台账金额不再变；
5. 工单无入库流水 / 在手量为 0 → 分别 40004 / 30002（在手量 0 时没有可调整的量）。

**MES（`FinishedCostRevaluationTest`，3 例）**

1. 完工时 `costPending` → `finished_cost_amount` 为 null；成本补齐后手工接口触发 → 调了 ERP 且回写金额；
2. 已有 `finished_cost_amount` 的工单再调 → 拒绝且不发起 HTTP；
3. 净额仍不完整（有未回填行）→ 不发起 HTTP，返回明确提示。

## 9. 验收

- 两仓 `mvn -q clean package` 全绿（ERP 130→135、MES 205→208 预期）；
- 真机：造一张「完工时成本未归集」的工单（先把一张领料行的金额清零 → 完工入库走默认价 10）→
  回填成本 → 调 MES 重估接口 → ERP 台账金额变为材料成本、`inv_cost_adjust` 有单、流水 `COST_ADJ` 可查；
- 浏览器：ERP 成本调整列表页可见该单（工单号/差额/前后单价），MES 工单抽屉显示「成本已归集」；
- 反例：同一幂等键重放金额不变；差额 0.001 不生成调整流水。

## 10. 不做

- 已出库部分的成本追溯与差异凭证；
- 按物料大类/期间的批量重估（SAP MR22 的物料清单模式）；
- 重估审批流（自动化重估没有审批人，手工入口按角色控权即可）；
- 与 MES 的标准成本、成本中心、作业类型集成。

## 11. 验收记录（2026-12-18，真机 + 浏览器）

**单测**：ERP `CostAdjustTest` 5 例、MES `FinishedCostRevaluationTest` 3 例全绿；两仓全量 ERP 135 / MES 208。

**真机链路**（批次 `M22B-TEST-001`，避开既有 17 件存量，数字干净）：

1. `WO202612180002` 计划 1 → 下达 → 手工领料 `MR202612180002` 发 `MAT-002` 1 件（ERP 出库成本 3.20）；
2. 人为把领料行 `issued_cost_amount` 清零（模拟成本回写未到位）→ 报工 1 件 → 工序完工 → 工单完工 `force=true`；
3. ERP 完工入库 `MI20261218-002`：批次 `M22B-TEST-001`、数量 1、金额 **10.0000**（默认价暂估）；
   MES 工单 `finished_inbound_no=MI20261218-002`、`finished_cost_amount` 为空 —— 暂估态可被识别；
4. 补回领料成本 3.20 → `POST /api/v1/execution/orders/{id}/revalue-cost`：
   `CA20261218-001`，`oldPrice 10.0000 → newPrice 3.2000`，`diffAmount -6.8000`；
5. ERP 台账该批次 `cost_price 3.2000`、金额 3.2000；`inv_transaction` 多一条 `COST_ADJ / quantity 0 / cost_amount -6.8000`，remark「成本重估：工单 WO202612180002 材料成本归集 3.2」；
6. MES 工单 `finished_cost_amount=3.2000`；再次调用返回 `30001 已按材料成本归集（3.2），不再重复重估`。

**浏览器**（`/tmp/pw/browser-m22b.cjs`，Edge headless，11 断言全 PASS、零 pageerror / 零 4xx）：

- ERP `/inventory/cost-adjusts`：列表见 `CA20261218-001`、状态「已重估」、`10.0000 → 3.2000`、差额 `-6.80`；详情抽屉有工单号、原入库数量 1.00、备注归集金额；
- MES `/execution/wo` → 工序抽屉：显示「成品成本已归集 / 入库成本 ¥3.20（MI20261218-002）」。

