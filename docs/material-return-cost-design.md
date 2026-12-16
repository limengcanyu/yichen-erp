# 退料按原发料成本回冲 ERP（M7-D 成本口径补全）设计

> 对标 SAP 的 261/262（退料默认回到原发料价格）、Oracle 的 WIP Return 按原始领料成本冲减。核心是：**退料的成本跟着原发料走，不跟着当前结存走。**

## 1. 问题

MES 的红冲/退料只推数量（`MATERIAL_RETURNED` 载荷不传 price），ERP 开放接口在 `price` 为空时**沿用当前结存成本**。物料在领用与退回之间只要发生过别的入库（采购到货、盘盈），结存成本就变了，于是：

- 领 100@10 出了 10 件（成本 100）；
- 期间又采购一批 30 元，移动加权把结存拉到 11.7；
- 退 2 件时按 11.7 入账（23.4），比当初 20 多出 3.4 —— 这 3.4 凭空进了存货金额，既不是损耗也不是价差，台账对不平。

## 2. 口径

| 场景 | 入账价 |
|------|--------|
| 整单红冲（`REVERSED`） | 原领料单该物料的出库单价 |
| 部分退料（`RT` 单） | 被退的那张领料单该物料的出库单价 |
| 找不到原出库（历史数据、跨仓） | 退回旧行为：现结存成本；仍无台账则 0 |
| 调用方显式传 `price` | 以传入为准（优先级最高） |

原出库单价 = ERP `inv_transaction` 里 `biz_no = 原领料单号 且 material_id/warehouse_id 匹配` 的出库行 `|cost_amount| / |quantity|`。注意出库流水的数量为负、成本金额记正数（`writeTransaction` 只对数量取负），直接用 `cost_amount / quantity` 会得到负单价。

## 3. ERP 改动（`yichen-erp`）

1. `StockWriteRequest` 新增 `sourceBizNo`：本次入库冲销的原出库业务单号。
2. `InventoryService` 新增 `findOutboundUnitCost(bizNo, materialId, warehouseId)`，按业务单号反查出库单价，查不到返回 `null`（不抛异常，退料不能因为查不到价就失败）。
3. `OpenApiWriteService` 入库定价顺序改为：`req.price` → `sourceBizNo` 原出库单价 → 现结存成本 → 0。
4. 幂等键与文档号规则不动：重投同一退料单不会重复入账。

## 4. MES 改动（`yichen-mes`）

1. `MaterialReturnedPayload` 新增 `sourceIssueDocNo`：被退/被冲的**原领料单号**。
2. `issueDocNo` 语义保持不变 = **本次要入账的单号**（红冲时就是原单号，退料时是 `RT` 单号），幂等键仍为 `MR:<issueDocNo>:<行号>:RET`，红冲与退料不会撞键。
3. `MaterialReturnHandler` 请求带 `sourceBizNo = sourceIssueDocNo ?: issueDocNo`；文案按来源区分：同号是「领料红冲」，不同号是「退料（原领料单 X）」。
4. 两处生成载荷：`MaterialIssueServiceImpl.reverse` 填 `sourceIssueDocNo = 原单号`；`MaterialReturnServiceImpl.post` 填 `sourceIssueDocNo = 被退领料单号`。

## 5. 测试

ERP（`OpenApiReturnCostTest`）：
1. 先 10@10 建账，再 10@30 入库把结存拉到 20；对 10@10 的出库单退 5（带 `sourceBizNo`）→ 入库流水 `cost_amount=50`（按 10，而不是 100）。
2. 退料后结存成本不被"稀释/抬高"到现价：`cost_price` 仍按 10 计入加权，与手算一致。
3. `sourceBizNo` 指向不存在的单 → 回落到现结存成本，不报错。
4. 显式传 `price` 时以传入为准（优先级最高）。

MES：
5. 退料 Outbox 载荷 `sourceIssueDocNo` = 被退领料单号，`issueDocNo` = `RT` 单号。
6. 红冲载荷 `sourceIssueDocNo` = `issueDocNo` = 原单号。

## 6. 验收标准

- 两仓 `mvn test` 全绿（ERP 35→**39**，MES 保持 **107**，本轮只加断言不加用例）。
- 真机：ERP 结存成本 10 → 采购/入库抬到 11.7 → MES 退 1 件 → `inv_transaction` 退料行 `cost_amount` 仍按 10 计，结存 `cost_price` 不被拉到 11.7。
- 红冲路径回归：无 `sourceBizNo` 历史事件重投仍走"沿用结存成本"，不报错。

### 6.1 真机验收记录（2026-12-16）

| 步骤 | 操作 | ERP 结果 |
|------|------|----------|
| 基线 | MAT-001 结存 108 @ 10 | — |
| 领料 | `MR202612160006` 发 8（批次 `MAT-001-20261216-0003`） | `MES_ISSUE -8`，`cost_amount=80`，结存 100 @ 10 |
| 抬价 | 开放平台入库 `COST-BUMP` 20 @ 30 | 结存 120 @ **13.3333** |
| 退料 | `RT202612160008` 退 1（`sourceBizNo=MR202612160006`） | `MES_WORK_ORDER +1`，`cost_amount=**10**`（原发料价，非 13.3333），结存 121 @ 13.3058 |
| 红冲 | `MR202612160008` 发 3 后整单红冲 | 出库/入库各 `39.9174`（= 3 × 13.3058 原出库单价），结存回到 121 @ 13.3058 |

- 反证：若不按原价而按现结存价，退 1 件应记 13.3333，结存会被抬到 13.3333；实际为 13.3058，与 `(1600+10)/121` 手算一致。
- `sys_outbox` 载荷确认：`{"issueDocNo":"RT202612160008","sourceIssueDocNo":"MR202612160006",...}`；领料/倒冲单 `sourceIssueDocNo` 与 `issueDocNo` 相同。
- 浏览器回归 9 条断言全绿（领料列表行、详情行「实发 8 / 已退 1 / 可退 7 / 部分退回」、退料记录 `RT202612160008` 与备注、无 `pageerror`）。

## 7. 不做

- 不做退料价差凭证：按原价回冲本身就不产生价差；真正的价差来自采购发票与入库价不一致，属采购/财务范畴。
- 不改 `inv_transaction` 表结构：单价可由 `cost_amount / quantity` 还原，不新增冗余列。
- 不做跨仓库退料：退料仓库固定为配置的领料仓，跨仓需求没有真实场景。
