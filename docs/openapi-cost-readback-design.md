# M21-A 开放平台成本回读（出库响应带成本 + 按单号批量读成本）

> 所属里程碑：M21 用料成本归集。本文件只覆盖 **A 段（ERP 侧开放平台）**，
> MES 侧落库与视图在 `yichen-mes/docs/material-cost-design.md`（M21-B）。

## 1. 问题

MES 已能算「用了几件料」（已发 / 已退 / 已报废 / 净耗 / 差异），但**一件料值多少钱它不知道**：成本口径只在 ERP（批次移动加权、退料按原出库单价回冲），MES 侧没有任何金额字段。

现在的链路是单向的：MES 发料 → Outbox → `POST /open/v1/inventory/outbound` → 返回 `bizNo/quantity/balanceQty/batchNos`，**唯独没有成本**。于是：

- 工单做完，只知道「多耗了 3 件」，不知道「多耗了 30 块钱」；
- 报废 2 件，无法计入损失金额；
- 想做成本归集与差异分摊（M21-C），先得把钱拿回来。

历史单（已发料但响应里没成本）也需要一次批量补齐，所以要一个**按单号批量读成本**的接口，而不只是改响应。

## 2. 口径（锁死）

1. **金额只有一处算：ERP**。MES 不自建标准价、不自算移动加权，避免两套成本账。
2. **出库成本 = Σ(批数量 × 批成本)**，直接取 `IssueResult.totalCostAmount`；跨批不同价时 `unitCost` 是**加权均价**（`averageUnitCost()`），不是某一批的单价。
3. **入库成本 = 实际落账价**：显式 `price` → 原出库回冲价（`sourceBizNo`）→ 该批次结存成本 → `DEFAULT` 桶成本 → 0。取哪一档由 `OpenApiWriteService` 现有逻辑决定，响应只把结果透出，不另算。
4. **幂等命中要回放成本**：`sys_open_idempotency.response_json` 已存整个响应体，命中时反序列化返回，因此重试拿到的是**首次过账时的成本**，不会被期间成本变动污染。这是「成本是快照」的关键。
5. **`unitCost` 与 `costAmount` 同源**：`costAmount = |quantity| × unitCost` 只在单一价时成立；跨批时以 `costAmount` 为准，`unitCost = costAmount / quantity`（数量为 0 给 0）。前端/调用方要用金额就以 `costAmount` 为准。
6. **出库流水的 `costAmount` 是正数、`quantity` 是负数**（既有约定），读接口返回时统一成「正数量 + 正金额 + `direction`」，别让调用方自己判符号。

## 3. 改动

### 3.1 写接口响应加两个字段（无迁移）

`StockWriteResponse` 增：

| 字段 | 含义 |
|------|------|
| `unitCost` | 本笔的单位成本（出库为跨批加权均价；入库为落账价） |
| `costAmount` | 本笔的成本总额（正数） |

`OpenApiWriteService.write` 两个分支各取一次：

- 出库：`issue.getTotalCostAmount()`、`issue.getAverageUnitCost()`
- 入库：`price`、`price × quantity`

响应体变大但向后兼容（老客户端忽略新字段）。

### 3.2 新读接口：按单号批量读成本

```
GET /api/v1/open/v1/inventory/costs?bizNos=MB202612170004,MB202612170005
权限：SCOPE_inventory:read      上限：50 个单号（与 in-transit 一致）
```

返回 `List<InventoryCostView>`：

| 字段 | 说明 |
|------|------|
| `bizNo` | 流水上的业务单号（MES 侧发料单号 = `externalNo`） |
| `materialId` / `warehouseId` / `batchNo` | 落到哪个物料仓批 |
| `quantity` | 正数（出库取绝对值） |
| `direction` | `IN` / `OUT` |
| `unitCost` | `costAmount / quantity`，数量 0 给 0 |
| `costAmount` | 正数 |
| `transTime` | 过账时间 |

- 一个 `bizNo` 可能对应多行（MES 一张领料单多行 → 多次 outbound，每次都带同一个 `externalNo`），所以返回的是**流水列表**，不是单号→一条。
- 查不到的单号**不补空行**，由调用方按缺失处理（与 `requisitions/status` 的 MISSING 语义不同：这里缺失就是「没推过或推失败」，不是业务状态）。
- 只读 `inv_transaction`，不碰台账；`deleted = false` 由 BaseMapper 兜。

### 3.3 无表结构变更

`inv_transaction` 已有 `biz_no / quantity / cost_amount / trans_time / batch_no`，`sys_open_idempotency.response_json` 已存响应，**本里程碑不新增迁移脚本**。

## 4. 测试（ERP，新增 `OpenApiCostTest` 4 例）

1. **出库响应带加权成本**：建两批不同成本（10 / 20），不指定批次出库 5 件跨批 → `costAmount = Σ`、`unitCost = costAmount/5`、`quantity` 正数。
2. **入库响应带落账价**：不传 price 时按结存成本落账，响应 `unitCost` 与台账 `cost_price` 一致。
3. **幂等命中成本不变**：同 `idempotencyKey` 重放 → `idempotent=true` 且 `costAmount` 与首次相同（即使中间改过台账成本）。
4. **批量读成本**：两张单 3 行流水 → 返回 3 条；`bizNos` 里塞一个不存在的单号不报错、不补空行；超过 50 个抛 10001。

## 5. 验收标准

- ERP `mvn test` 全绿（M21-A 后 +4 例）；`mvn -q clean package` 通过。
- 真机：真实出库调用后响应含 `unitCost/costAmount`；`GET /open/v1/inventory/costs?bizNos=` 能按 MES 领料单号查到与 `inv_transaction.cost_amount` 一致的值；重复投递同幂等键成本不变。
- 不动 ERP 前端；不新增页面。

## 6. 不做

- 不改 MES 表与页面（M21-B）。
- 不做生产领料记账凭证、不做差异分摊、不做期间成本（M21-C，需先定科目与期间口径）。
- 不做成本重算/历史成本追溯调整：成本是过账快照，改了主数据也不回改历史。
