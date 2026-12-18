# 产成品入库按工单材料成本定价（M22-A）

> 状态：设计已定，准备开发
> 关联：ERP `docs/openapi-cost-readback-design.md`（M21-A）、MES `docs/material-cost-design.md`（M21-B）
> 对标：SAP PP/CO 生产订单收货（MB31）与结算（KO88）、用友/金蝶「产成品入库成本」

## 1. 断点在哪

MES 完工 → `WO_COMPLETED` → ERP `POST /open/v1/inventory/inbound`，请求里的 `price` 是 MES 配置项 `yichen.mes.erp.default-inbound-price`（真机现在是 10）。

M21 已经把「领料实际成本」落到 MES 的 `wo_material_issue_line.issued_cost_amount`，但这条链到成品入库就断了：**库存里的成品金额是一个配置常量，与该工单实际消耗多少料、料价多少毫无关系**。后果有三个：

1. 成品库存金额不可信，销售出库结转的成本跟着错；
2. 毛利算不出来（收入是真实的，成本是 10 元/件）；
3. 材料成本与成品成本两本账，永远不知道差异多少。

## 2. 对标口径

| 系统 | 做法 | 本方案取舍 |
|------|------|-----------|
| SAP PP/CO | 生产订单归集 261 发料，101 收货按「订单计划成本 / 标准成本」暂估，KO88 结算差异 | 取「按实际材料成本入账」，人工与制造费用、结算差异留 M22-C |
| 用友 / 金蝶 | 产成品入库单必须填成本，支持按材料成本 / 手工录入 / 标准成本 | 与本方案一致，取「按材料成本」 |
| Odoo MRP | 成品 valuation 按 BOM 标准价（`price_compute`） | 不采用：没有标准成本主数据，硬做会变成第二个常量 |

结论：**先把「实际材料成本」接上，人工与制造费用不做假数据**。中小离散制造最常见的成本失真不是没算人工，而是成品按固定价入账。

## 3. 口径（8 条，锁死）

1. **材料成本净额** = Σ`issued_cost_amount` − Σ`returned_cost_amount`，取该工单下**全部领料行**（含倒冲单、计划外领料）。退料要冲减：退回库房的料没进成品。
2. **报废不冲减材料成本**：报废的料已经消耗掉，它的成本就是这张工单的损失，要从成品成本里体现，不能凭空消失（与 M20「报废不减净耗」口径一致——净耗是数量口径，成本是金额口径，两者都不减报废）。
3. **分母是合格入库数量**（`producedQty`），不含报废数量：报废品不进成品库存，不能分摊成品成本。
4. **完整性门槛**：只要该工单存在一行「`issue_qty > 0` 且 `issued_cost_amount = 0`」，就判定「成本未归集」（`costPending=true`），**不传金额**，ERP 退回原来的默认价逻辑并留痕。理由：用 0 或部分金额入账，等于给库存记一个必然错的数，而且没人会发现。
5. **只有一个方向**：MES 算、ERP 记账。ERP 不反向去 MES 读成本，避免形成第二套成本账与循环依赖。
6. **传总额不传单价**：`materialCostAmount` 是金额合计，由 ERP 自己除。两边各算一次单价必然舍入出两个数，金额对不上。
7. **幂等不做自动改账**：入库幂等键仍是 `WO:<单号>:FIN`，重复投递回放首次响应与成本（M21-A 已有 `sys_open_idempotency.response_json` 快照）。材料成本后来变了也不自动调整成品金额——那属于成本重估（M22-B）。
8. **精度**：ERP 的 `cost_price` 是 `DECIMAL(18,4)`，单价只能 4 位；`cost_amount = price × qty`，与 `materialCostAmount` 的尾差 ≤ `0.005 × qty`。尾差写进流水 `remark`：「材料成本归集 X，入账 Y」，超过 1 元级差异要能在报表上被看见，而不是悄悄抹掉。

## 4. 定价优先级（ERP 侧）

`OpenApiWriteService` 入库分支改为：

1. `req.price` 显式传入 → 用它（人工补价、外部系统自带价，优先级最高）；
2. `req.materialCostAmount > 0` → `price = materialCostAmount / quantity`（scale 4, HALF_UP）；
3. `sourceBizNo` 存在 → 按原出库单价回冲（退料/红冲，现有逻辑）；
4. 该批次结存成本 → DEFAULT 桶结存成本（现有逻辑）；
5. 都没有 → 0（现有逻辑，理论上只有新物料首笔）。

材料成本入账时，流水 `remark` 追加 `材料成本归集 <金额>`；若尾差绝对值 ≥ 0.01，追加 `入账 <金额>（尾差 <差>）`。

## 5. 传输契约

ERP `StockWriteRequest` 新增：

| 字段 | 类型 | 含义 |
|------|------|------|
| `materialCostAmount` | `BigDecimal` | 本工单材料成本净额（总额）；空或 ≤0 表示没有归集数据，走原有定价 |

MES `StockWriteRequest` 同步加同名字段（**两仓同名类必须逐字段对齐**，Jackson 静默丢字段的坑已经踩过两次）。

MES `WorkOrderCompletedPayload` 新增：

| 字段 | 类型 | 含义 |
|------|------|------|
| `materialCostAmount` | `BigDecimal` | 材料成本净额，`costPending=false` 时才有值 |
| `costPending` | `Boolean` | true = 存在未回填成本的领料行，本次不入账材料成本 |

## 6. 改动清单

**ERP**
- `yichen-erp-openapi/.../dto/StockWriteRequest.java`：+`materialCostAmount`
- `yichen-erp-openapi/.../service/OpenApiWriteService.java`：定价分支 + 流水备注留痕
- 测试 `yichen-erp-admin/src/test/java/com/yichen/OpenApiProductionCostTest.java`（新）

**MES**
- `yichen-mes-execution/.../service/WorkOrderMaterialCostCalculator.java`（新）：按工单汇总净材料成本 + 完整性判定
- `yichen-mes-execution/.../service/impl/WorkOrderServiceImpl.java`：`writeOutbox` 的 `WO_COMPLETED` 分支填两个字段
- `yichen-mes-openapi/.../dto/WorkOrderCompletedPayload.java`、`dto/StockWriteRequest.java`：+字段
- `yichen-mes-openapi/.../outbox/WorkOrderCompletedHandler.java`：传值；`costPending=true` 时不传并 WARN
- 测试 `yichen-mes-admin/src/test/java/com/yichen/mes/WorkOrderMaterialCostTest.java`（新）
- 前端 `WorkOrder.vue` 差异区把「净耗成本」旁边补一句「= 完工入库成本（同一口径）」，不新增请求

## 7. 边界

| 场景 | 行为 |
|------|------|
| `producedQty = 0` | 不入库（现有逻辑，MES 侧直接跳过） |
| 材料成本净额为 0（全退货） | 不传金额（`materialCostAmount=null`）→ ERP 走默认价；这类工单本身异常，靠 `costPending` + 差异视图暴露 |
| 部分领料成本回填（既有已回填又有未回填） | 判 `costPending=true`，整体不入账材料成本（宁可暂估，不做半截账） |
| 负净额（退料金额 > 领料金额，理论上不该出现） | 不传金额，`costPending=true`，日志 WARN 点名工单 |
| 工单跨月完工、成本后补 | M22-A 不改历史入库金额；重估与调整见 M22-B |

## 8. 测试

ERP（`OpenApiProductionCostTest`）
1. 传 `materialCostAmount=100`、`quantity=3` → 流水 `cost_price=33.3333`、`cost_amount=99.9999`，remark 含「材料成本归集 100」与尾差。
2. 同时传 `price=12` 与 `materialCostAmount=100` → 以 12 为准（显式价优先）。
3. `materialCostAmount=0` / 空 → 走原逻辑（沿用结存成本），不会按 0 入账。
4. 响应 `unitCost/costAmount` 与流水一致（M21-A 回传口径不破）。

MES（`WorkOrderMaterialCostTest`）
1. 两张领料单（10×3.2 + 5×6）= 62，退 3 件 → 净 52.4，`costPending=false`。
2. 含一行 `issued_cost_amount=0` → `costPending=true`、金额 null。
3. 报废 2 件不影响材料成本净额。
4. 完工 payload 两个字段填充正确（用真实类替身验证 handler 传值）。

## 9. 验收

- 两仓 `mvn clean package` 全绿（ERP 126→130，MES 201→205 预期）。
- 真机：新建工单（计划 2，MAT-002 单耗 1）→ 领料 2 件（成本 6.4）→ 完工 → ERP 流水 `MES_IN` 的 `cost_amount = 6.4`、`cost_price = 3.2`，`biz_no = WO…`；对比 MES 差异视图「净耗成本 6.40」。
- 浏览器：工单抽屉差异区出现「= 完工入库成本」提示，无新增报错。
- 反例：构造一张含未回填行的工单完工 → ERP 按默认价入账、流水 remark 含「材料成本未归集」。

## 10. 不做（后续里程碑）

- 人工成本与制造费用归集（工时费率 × 工序工时）：需要工时单价主数据，M22-C。
- 成本重估 / 补记（成本后补时调整历史入库金额）：M22-B。
- 差异分摊与结算凭证（材料价差、用量差异进 材料成本差异 科目）：依赖 M21-C 的科目口径。
- 标准成本、成本中心、按工序归集：中小企业场景不追。

## 11. 实现与验收记录（2026-12-18 完成）

**ERP 落地**：`StockWriteRequest.materialCostAmount`（总额）、`OpenApiWriteService` 入库分支在 `req.price` 之后插入材料成本分支（`price = amount / quantity`，四位 `HALF_UP`），构造 `costRemark`：基础写「材料成本归集 X」，单价尾差绝对值 ≥0.01 时追加「，入账 Y（尾差 Z）」（X = unitPrice × quantity 是舍入后金额）。入库成功后按 `bizType=MES_WORK_ORDER / bizId=record.getId() / transType=MES_IN` UPDATE 流水 `remark`。测试 `OpenApiProductionCostTest` 4 例（100/3 → 33.3333 / 99.9999、1000/300 → 999.99 + 尾差 -0.01、显式 price 12 优先且不写归集说明、金额 0/缺省沿用结存 25）。

**MES 落地**（详见 MES `docs/material-cost-design.md` §8）：净额汇总 SQL、`WorkOrderMaterialCostCalculator`、`WO_COMPLETED` 载荷两字段、`WorkOrderCompletedHandler` 三分支。测试 `WorkOrderMaterialCostTest` 4 例。

**真机**（2026-12-18）：`WO202612180001`（计划 1）→ `MR202612180001` 领 `MAT-002` 1 件（ERP 出库 `-1.0000 / 3.2000`）→ 领料行 `issued_cost_amount 3.2000` → 报工 1 件 → 完工 → ERP 入库 `MI20261218-001`：`quantity 1 / cost_amount 3.2000 / balance 17`，`remark = 材料成本归集 3.2`。同一物料在 M21-B 前的入库走默认价（10），说明定价口径已切到工单实耗。

**反例（未单独造数，由单测覆盖）**：含未回填行的工单 → `costPending=true` 不传金额 → ERP 退回默认价并 WARN；`costPending` 不写进 ERP 流水（流水只看最终入账价），排查靠 MES 侧日志与 outbox payload。

**测试数**：ERP 130（126→130）、MES 205（201→205）。
