# 在制差异（WIP_MISMATCH）分层归因设计（M126）

> 目标：让生产成品成本报表里的 `wipDiff = -827.9377` 变成「三行可解释、每行能指到具体笔数」的结构，
> 而不是笼统一句「总账在制与流水在制差 -827.94」。本里程碑**只读**：不写凭证、不动流水、不清洗历史。

## 1 背景

M76 遗留三项差异，M125 只收口了 `RECEIPT_UNSPLIT`。剩下 `WIP_MISMATCH`（−827.9377）与
`VARIANCE_UNSETTLED`（−195.5087）两项同源：都在 5 开头科目「凭证侧 vs 流水侧」对不齐上。

M125 前后这两个数字只在 5001 / 5002 之间搬动了位置、总量没变：

| 时点 | 5001 diff | 5002 diff | 合计 |
|------|-----------|-----------|------|
| M125 前 | −571.0885 | −256.8492 | −827.9377 |
| M125 后 | −814.3128 | −13.6249 | −827.9377 |

合计恒定说明：**M125 的重估只是把差额改了归属科目，没触及差额的成因**。本里程碑就是把成因拆开。

## 2 现状口径（`ProductionCostSummaryService`）

```java
wipFlow = materialAmount − receiptAmount + collectedAmount − revaluationAmount   // 流水口径
wipGl   = balance5001 + balance5002 + balance5101                                  // 凭证口径
wipDiff = wipGl − wipFlow

should5001 = materialAmount − receiptMaterialAmount
should5002 = allocatedAmount − revaluationAmount − receiptFeeAmount
diff(row)  = actual(row) − should(row) − adjust(row)
```

其中 `receiptFeeAmount = receiptAmount − receiptMaterialAmount`（`buildFlow`，第 147 行），
`receiptMaterialAmount` 在 SQL 里按「有材料分项取材料额、无分项取整额」算（`selectFlowBefore`）。

关键事实：`adjust`（成本口径订正 `PROD_SPLIT_FIX`）在 5001 与 5002 上正负互抵，**不改变 wipDiff 总量**——
这就是现有「成本口径订正」按钮怎么点都不会让 wipDiff 变小的原因，也是本里程碑要解释清楚的一点。

## 3 真机取证（2026-12-30，period=2026-12）

### 3.1 凭证侧按业务类型拆到分录级

| 科目 | biz_type | 借 | 贷 | 笔 |
|------|----------|---|---|---|
| 5001 | PROD_ISSUE | 5264.0335 | 0 | 57 |
| 5001 | PROD_SPLIT_FIX | 1081.5604 | 0 | 1 |
| 5001 | COST_ADJUST | **7.4000** | 0 | 1 |
| 5001 | PROD_RECEIPT | 0 | **6941.6194** | 61 |
| 5002 | OVERHEAD_ALLOC | 8000.0000 | 0 | 1 |
| 5002 | COST_ADJUST | 2975.7624 | 10089.7107 | 327 |
| 5002 | PROD_SPLIT_FIX | 0 | 1081.5604 | 1 |
| 5002 | PROD_RECEIPT | 0 | **0** | 0 |

（`PERIOD_CLOSING` 借 5001 849.5604 属期末结转，报表 `balanceOf` 已排除，不参与。）

两个刺眼的事实：

1. **完工凭证从来没往 5002 拆过一行**（`PROD_RECEIPT` 贷 5002 = 0），5001 贷方吃下全额 6941.6194。
2. **有且只有一笔重估把对方科目记到了 5001**（`CA20261218-006`，借 5001 7.4），其余 326 张都记 5002。

### 3.2 归因一：完工拆行镜像 821.7128（对 wipDiff 合计为 0）

完工流水按「有无材料分项」分组（`trans_type='MES_IN' AND biz_type='MES_WORK_ORDER'`）：

| 形态 | 笔数 | 成本额 | 材料分项 |
|------|------|--------|----------|
| 三列全 NULL（未拆） | 57 | 5713.2474 | 0 |
| 有材料分项 | 11 | 1028.3720 | 206.6592 |
| 材料额 > 总额（偏斜） | 3 | 200.0000 | 269.1148 |

`receiptMaterialAmount = 5713.2474 + 206.6592 + 200 = 6119.9066`，故 `receiptFeeAmount = 821.7128`。

`ProductionVoucherPoster` 的拆行规则是 `material = min(materialCost, |amount|)`：有材料分项就拆、
没有就整额贷 5001。11 笔有分项的完工**本应**拆出 821.7128 到 5002，但凭证是整额贷 5001 ——
因为**这 11 笔的分项是 M125 重估时才回填到流水上的**（`stampBreakdownOnReceipts`），记账当时
`materialCost` 还是 null（`WorkOrderServiceImpl#writeOutbox` 的 `costPending=true`）。

于是报表 should 按「有分项=拆行」算、凭证按「无分项=整额」记，两边差 821.7128：
5001 多背 821.7128 贷方、5002 少背 821.7128 贷方，**互为镜像，合计为 0**。

> 结论：这是一对「只影响两行展示、不影响 wipDiff」的假差异。用户看到的「5001 差 −814、5002 差 −13」
> 里各有 821.7128 属于它，真正的账务差只有 −7.4 / −835.34。

### 3.3 归因二：5001 上的旧口径重估 7.4

`PZ20261218-001 / CA20261218-006`（工单 `WO-M21C-0001`，在库 1 件、已出库 1 件，diff −3.7）：

```
贷 1405 3.7000
贷 6401 3.7000
借 5001 7.4000     ← 对方科目应该是 5002
```

`CostAdjustVoucherPoster` 现在写死 `VARIANCE = "5002"`，所以这是 **M86 之前**（差异科目还在 5001）
生成的存量凭证，不是当前代码的缺陷。金额 7.4，单笔，登记不清洗。

### 3.4 归因三：凭证与流水重估差 835.3377

| 副本 | 笔 | 金额 |
|------|----|------|
| 库存流水 `COST_ADJ + COST_REALIZED`（挂完工流水） | 335 | 6278.6106 |
| 会计凭证 `COST_ADJUST` 的 5002 净额（贷 − 借） | 327 | 7113.9483 |
| 成本调整单 `inv_cost_adjust` 的 `diff_amount` | 336 | 5526.4737 |

按金额容差 5 厘双向配平（同号、差 ≤ 0.005 视为同一笔）：配成 259 对，仍剩
**76 笔流水（2334.1895）在凭证侧找不到、68 笔凭证（3169.5279）在流水侧找不到**，净差 835.3377。

未配对笔的画像很集中：

- `biz_no` 是 `SEED-M7B`、`COST-BUMP`、`M22C1-REFILL`、`WO-1797841822228`、`MI20261214-004` 这类**种子/历史单号**，
  `quantity = 0`，`trans_time` 全部落在 `2026-12-24 ~ 12-26 09:34` 的一次性灌库窗口；
- 凭证侧对不上的是 `CA20261224-*` 这批老调整单（`1709.4`、`188.034 ×3`、`170.94 ×5` 等）。

**三副本口径互不相等是既有事实**：调整单只记「在库」`diff_amount`（已实现段在 `realized_diff_amount`），
流水记 `COST_ADJ`（在库）+ `COST_REALIZED`（已实现），凭证按调整单出。真机 `Σdiff=5526.4737`、
`Σdiff+Σrealized=7233.7483`、流水 6278.6106 —— 三套都不是同一个数，说明「部分出库的已实现段」
只进凭证不进流水（M89 已认定的固有口径，本里程碑不修）。

### 3.5 三个归因合起来正好是 wipDiff

```
wipDiff = −835.3377（重估：凭证比流水多记 5002 贷方）
          + 7.4      （5001 上的旧口径重估借方）
          − 821.7128 + 821.7128（拆行镜像，相消）
        = −827.9377  ✓
```

逐项复算（`actual − should − adjust`）：

- 5001：`−588.6255 − (5264.0335 − 6119.9066) − 1081.5604 = 7.4 − 821.7128 = −814.3128`
- 5002：`−195.5087 − (8000 − 6278.6106 − 821.7128) + 1081.5604 = −835.3377 + 821.7128 = −13.6249`

若把「拆行镜像」从 should 侧还原（即 5001 应记全额、5002 不扣完工工费），两行立刻变成 `7.4` 与 `−835.3377`。

## 4 设计

### D1 拆行镜像单列，不进两行 diff

新增流水侧口径 `receiptSplitMirror`：

```
完工工费段 = Σ over 完工流水 ( |cost| − min(materialCost>0 ? materialCost : |cost|, |cost|) )
receiptSplitMirror = 完工工费段 − Σ(凭证 PROD_RECEIPT 贷 5002)
```

真机：`821.7128 − 0 = 821.7128`。

- 未来新完工两边同步增长（poster 拆行、流水带分项），`receiptSplitMirror` 恒为 0；
- 5001 的 `should` 加回 `+ receiptSplitMirror`、5002 的 `should` 加回 `+ receiptSplitMirror`，
  使两行 diff 变成「纯账务差」（7.4 与 −835.3377），合计仍等于 wipDiff；
- 两行新增展示列 `splitMirror`，前端在该列 hover 提示「凭证未拆行、仅在展示层还原，不参与合计」。

判据依据：镜像的定义**必须减掉凭证已拆的部分**，不能只按流水算——只按流水算会让
M86 之后的新完工（凭证已拆）被重复计一次镜像。

### D2 重估差分层：按「单号族 + 双向未配对」拆开

新增 `revaluationBreakdown`：

| 字段 | 含义 | 真机 |
|------|------|------|
| `flowAmount` / `flowCount` | 流水 `COST_ADJ+COST_REALIZED`（挂完工流水） | 6278.6106 / 335 |
| `voucherAmount` / `voucherCount` | 凭证 `COST_ADJUST` 的 5002 净额 | 7113.9483 / 327 |
| `voucherFlowGap` | 上两者之差 | −835.3377（凭证侧多） |
| `unpairedFlow*` / `unpairedVoucher*` | 容差 0.005 配平后的双向未配对清单（每侧前 50 笔） | 76 / 68 |
| `bulkFlowCount` / `bulkVoucherCount` | 未配对清单里命中「灌库批次」的笔数 | 按下面判据现算 |
| `unpairedFlow[]` / `unpairedVoucher[]` | 明细行（`bizNo` / `amount` / `bizDate` / `bulk`） | — |
| `subjectLegacyAmount` | 记到 5001 的重估分录 | 7.4 / 1 笔 |

**灌库批次判据（实现与原设计不同，以本节为准）**：原设计写「`trans_time` 早于最早一张 `COST_ADJUST` 凭证」，
实测**判据失效**——真机首张 `COST_ADJUST` 是 12-18 的 `CA20261218-006`（一笔记到 5001 的旧口径单），
早于种子灌库窗口（12-24 ~ 12-26 09:34），于是全部种子流水都被判成「不早于首张凭证」= 一个都识别不出来。

改为**现算密度**：把未配对流水/凭证按 `trans_time`（流水）或 `voucher_date`（凭证）分到「同一分钟」桶里，
单桶同侧笔数 ≥ `BULK_MIN = 20` 即判为灌库批次，行上打 `bulk = true`。判据不写死日期，换库自动适应；
正常业务不可能一分钟内出 20 笔重估，误判只会把真错账标成「历史灌库」，金额仍在 `unpaired*Amount` 里，
不影响 `explained` 与 `residual`。文案仍是「历史灌库数据，按既定结论不清洗」。

> 原设计里的 `legacyFlow*` / `legacyVoucher*` 两组字段**没有实现**：理由是「是不是历史灌库」由上面这个
> 密度判据回答，再单列两组金额会让同一笔钱在响应体里出现两次（D1 的镜像已有一次教训）。需要看具体单号
> 直接看 `unpairedFlow[]` / `unpairedVoucher[]` 的 `bizNo`。

### D3 只读端点

`GET /api/v1/reports/production/cost-summary` 的响应体新增两个块（不新增端点、不新增权限码）：

```json
"wipDiffBreakdown": {
  "revaluationVoucherGap": -835.3377,
  "subjectLegacyAmount": 7.4,
  "receiptSplitMirror": 821.7128,
  "explained": -827.9377,
  "residual": 0.0000
},
"revaluationBreakdown": { ...D2 字段... }
```

`explained` 必须恒等于 `wipDiff`，`residual` 必须为 0；不为 0 就是分层漏了一类，属于**测试要红**的硬条件
（不是「允许有残差」的软提示）。

### D4 不做的三件事（写进文档、写在接口注释里）

1. **不清洗历史种子流水**（M123 起既定结论）：种子是造数痕迹，清洗等于改历史账。
2. **不给 `CA20261218-006` 补订正凭证**：7.4 属 M86 前口径，登记即可；补凭证会让 12-18 已结期间重开。
3. **不把「部分出库已实现差额」并进分层**：它是 M89 认定的三副本固有口径，混进来会让 `residual`
   永远不为 0，把「能自证的分层」变成又一个说不清的差额。

## 5 契约与兼容

- 响应体只**新增**字段，不改既有字段语义；前端旧版本读到未知字段直接忽略。
- `wipGl / wipFlow / wipDiff` 三个数的算法不动（否则历史对比全变），只在其旁边加解释块。
- 单次查询新增 3 条 SQL（完工工费段、凭证已拆 5002、双向未配对），都在 `ProductionCostSummaryMapper` 里，
  走 `toDate` 参数、不扫全表分区。

## 6 测试清单（`WipDiffAttributionTest`，7 例）

| 编号 | 场景 | 断言 |
|------|------|------|
| N1 | 空库 | `wipDiff=0`、`explained=0`、`residual=0` |
| N2 | 完工带分项 + 凭证拆行 | `receiptSplitMirror=0`、5001/5002 两行 diff 均为 0 |
| N3 | 完工带分项但凭证整额贷 5001（M125 回填形态） | `mirror=821.7128` 形态、两行 diff 均归零、`explained=wipDiff` |
| N4 | 重估凭证比流水多 100 | `revaluationVoucherGap=−100`、`explained=−100` |
| N5 | 重估记到 5001 | `subjectLegacyAmount=7.4`、`explained` 增加 7.4 |
| N6 | 双向未配对（各造 2 笔金额不同） | `unpairedFlowCount/Amount` 与 `unpairedVoucherCount/Amount` 精确 |
| N7 | 灌库批次识别 | 同一分钟内造 20 笔未配对流水，`bulkFlowCount = 20` 且每行 `bulk = true` |

反向验证（三条，必须实红后恢复）：

1. 把 `receiptSplitMirror` 里的「减凭证已拆」去掉 → N2 红（新完工被重复计镜像）。
2. 把 5001 should 的 `+ mirror` 去掉 → N3 红（两行 diff 回到 −814/−13，`explained ≠ wipDiff`）。
3. 把 `explained` 改成「只算 revaluationVoucherGap」→ N5 红（`residual=7.4`）。

回归：`CostRealizedFlowTest`、`ProductionCostSummaryTest`（既有 29 例那批）必须全绿。

## 7 前端

`Analysis.vue`（生产成品成本 tab）在 `wipDiff` 指标卡下方加三行解释（可折叠）：

```
在制差异 −827.94 = 重估凭证差 −835.34 + 旧口径重估 7.40 + 拆行镜像 0.00（相消）
```

- 每行点开显示笔数与金额（来自 `revaluationBreakdown`）；
- `residual ≠ 0` 时用黄色提示「分层漏了一类，请反馈」；
- 不新增页面、不新增权限码（沿用 `report:analysis`）。

## 8 验收判据（真机）

1. `GET /reports/production/cost-summary?period=2026-12` 返回 `wipDiffBreakdown.explained = −827.9377`、
   `residual = 0`、`revaluationVoucherGap = −835.3377`、`subjectLegacyAmount = 7.4`、
   `receiptSplitMirror = 821.7128`（数字逐分对上，容差 0.01）。
2. 5001 / 5002 两行的 `diff` 变成 `7.4` / `−835.3377`，`splitMirror` 列显示 821.7128。
3. `revaluationBreakdown.unpairedFlowCount + unpairedVoucherCount` 与 SQL 手工核对一致。
4. 前端三行解释与接口数字一致；`residual=0` 时不出现黄色提示。

## 9 风险

| 风险 | 处置 |
|------|------|
| 分层公式对不上历史期间（2026-11 等） | 三块都按 `toDate` 累计口径算，不按期间切片；验收额外跑 11 月 |
| 未来完工既有拆行又有整额，镜像可能正负混杂 | 公式是净额（工费段 − 已拆），正负混杂时仍正确；N2/N3 各覆盖一侧 |
| 灌库批次判据依赖「一分钟 ≥20 笔」的密度 | 灌库本身不会跨分钟，正常业务也不可能一分钟 20 笔；极端情况下真错账被标成 `bulk` 只影响展示标记，金额仍计入 `unpaired*Amount`，`explained` / `residual` 不受影响 |
