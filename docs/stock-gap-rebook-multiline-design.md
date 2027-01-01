# M134 缺口重记账：多行族补凭证（销售退货四行 / 委外收货三行）

> 承接 M131/M132/M133。M132 把「科目摆法唯一确定」的族补到 8 族 9 项，把两个**多行族**刻意排除在外，
> 原因写在 `NOT_REGISTERED` 里。本文档把这两个族补上——不是「科目猜不出来」，而是**金额只能从单据侧取**。
> 补完覆盖 **10 族 11 项**，缺口台账上「可修」第一次覆盖全部真业务族。

## §1 起因：两个族卡在「金额从哪来」

`StockGapRebookService.NOT_REGISTERED` 里写着：

```
SALES_RETURN                   → 销售退货凭证是四行（成本回冲 + 收入冲减），两行模板会漏收入侧
PURCHASE_SUBCONTRACT_RECEIPT   → 委外收货是三行（组件 1408 + 加工费 2202），金额要按组件/加工费拆分，流水侧拿不到拆分
```

两个原因本质是同一件事：**流水侧只有一个带符号金额，拆不出凭证需要的多组金额**。

- 销售退货：流水侧 `SALE_RET` 只记退货成本；凭证还要记**收入冲减**（`6001` / `1122`），这个金额流水里没有。
- 委外收货：流水侧 `SUBCON_IN` 只记成品入库成本（组件 + 加工费合计）；凭证要拆成 `1408 组件` 与 `2202 加工费` 两行。

但这两个金额**在单据上已经落库了**：

| 族 | 单据表 | 金额字段 | 出处 |
|---|---|---|---|
| 销售退货 | `sales_return` | `total_cost`、`total_amount` | `SalesReturnService:418-444`（四行：借 1405/贷 6401 用 `totalCost`；借 6001/贷 1122 用 `totalAmount`；两组各自平衡、0 金额整组跳过） |
| 委外收货 | `pur_subcontract_receipt` | `component_cost_amount`、`processing_amount`、`total_amount` | `SubcontractService:651-664`（三行：借 1405 用 `totalAmount`；贷 1408 用 `componentCostAmount`；贷 2202 用 `processingAmount`；0 金额不加行，坑 35） |

所以缺的不是「猜科目」，是一个**从单据取金额的口子**。

## §2 口径

照既有 poster 抄，不重算、不改单据：

- **销售退货**：`借 1405 total_cost / 贷 6401 total_cost` + `借 6001 total_amount / 贷 1122 total_amount`，
  两组各自借贷平衡；某组金额为 0 时**整组不出**（`SalesReturnService` 就是这样 `if (signum() > 0)` 的）。
- **委外收货**：`借 1405 total_amount / 贷 1408 component_cost_amount / 贷 2202 processing_amount`，
  0 金额的行不出（坑 35）。

## §3 设计

### D1 新增多行模板 `DocLinesTemplate`

```java
public record DocLine(String field, String subject, Side side, String label) {}
public enum Side { DEBIT, CREDIT }
public record DocLinesTemplate(String family, String voucherBizType, String table,
                               String dateColumn, String statusColumn, Set<String> allowedStatus,
                               List<DocLine> lines, String totalField) {}
```

登记两条：

| 族 | 凭证 biz_type | 表 | 日期列 | 状态 | 行 |
|---|---|---|---|---|---|
| `SALES_RETURN` | `SALES_RETURN` | `sales_return` | `return_date` | `APPROVED` | 借1405 `total_cost` / 贷6401 `total_cost` / 借6001 `total_amount` / 贷1122 `total_amount` |
| `PURCHASE_SUBCONTRACT_RECEIPT` | `PURCHASE_SUBCONTRACT_RECEIPT` | `pur_subcontract_receipt` | `receipt_date` | `POSTED` | 借1405 `total_amount` / 贷1408 `component_cost_amount` / 贷2202 `processing_amount` |

同名字段（`total_cost`）出现两次是**故意的**：一条借、一条贷，各自成行，不合并。

### D2 三条硬校验：任一不过就拒绝，绝不「猜着补」

1. **单据存在且未删除**；
2. **单据状态在允许集合里**（销售退货必须 `APPROVED`；作废/关闭的单据当年就不该有凭证，补了等于给废单记账）；
3. **单据主金额与台账流水净额一致**（`|台账 invAmount|` 对比 `total_cost` / `total_amount`，容差 1 分）：
   台账的 `invAmount` 来自库存流水，凭证必须与它对上；**单据金额被改过**（改单、二次审批、历史数据不一致）时拒绝补账，
   原因里同时写出两个金额，让人去核——「补一张与流水对不上的凭证」比「不补」危险得多（坑 44 同源）。

### D3 落账日期与跨期

用**单据业务日期**（`return_date` / `receipt_date`），走 M133 的 `carried()`：原期间已关账则记入当期，
备注追加「原期间 X 已关账，跨期记入 Y（原单号 Z）」。

### D4 幂等

按 `(biz_type, biz_id)` 查已有凭证（`uk_fin_voucher_biz` 的口径），命中即 `SKIPPED`。

### D5 只补 `MISSING`；`VOIDED` 不受影响

`VOIDED` 走「照抄原 VOID 凭证全部分录」，本来就能覆盖多行，不需要模板。

### D6 取值方式：report 模块自建只读 mapper

`report` 不能依赖 `sales` / `purchase`（AGENTS §3 依赖方向：业务模块之间不互相依赖）。新增
`GapDocAmountMapper`（`@Select` 直查 `sales_return` / `pur_subcontract_receipt` 的金额与状态），纯读不写。
与 `InventoryCostMapper` 已有的跨表 SQL 同一套路。

### D7 刻意不做

- 不重算金额（单据上是什么就用什么；重算等于让两套口径去打同一笔账，坑 224）；
- 不补对应的应收/应付（台账只补**凭证载体**，往来由单据侧生成，见 `SalesReturnService` 的 `reduceReceivable`）；
- 不做税额拆分（`total_amount` 是什么就记什么）；
- 不改单据、不改流水。

## §4 影响面（改动文件）

| 文件 | 改什么 |
|---|---|
| `report/.../service/StockGapRebookService.java` | `DocLinesTemplate` / `DocLine` / `Side`；`DOC_TEMPLATES` 两条；`isRepairable` / `whyNotRepairable` / `rebookOne` 认多行；`rebookDocLines()`；`NOT_REGISTERED` 删两条 |
| `report/.../mapper/GapDocAmountMapper.java` | 新建：`selectSalesReturn` / `selectSubcontractReceipt`（金额 + 状态 + 日期） |
| `report/.../support/VoucherBizFamily.java` | 补 `PURCHASE_SUBCONTRACT_RECEIPT` 中文名（此前显示族名） |
| 测试 `StockGapRebookMultiLineTest` | 新建 5 例 |
| `AGENTS.md`、`docs/progress-log.md` | 文档与踩坑 |

## §5 测试计划（`StockGapRebookMultiLineTest`，5 例）

1. `salesReturnFourLines`：单据 `total_cost=100`、`total_amount=300`，流水净额 100 → 四行
   借1405 100 / 贷6401 100 / 借6001 300 / 贷1122 300；
2. `salesReturnSkipsZeroGroup`：`total_cost=0`、`total_amount=300` → 只出收入两行（成本组整组不出）；
3. `salesReturnAmountMismatchRejected`：单据 `total_cost=999`、流水净额 100 → `FAILED`，原因同时点出
   `999` 与 `100`；
4. `subcontractReceiptThreeLines`：`component=350`、`processing=150`、`total=500`，流水净额 500 →
   借1405 500 / 贷1408 350 / 贷2202 150；
5. `subcontractZeroProcessingTwoLines`：`processing=0` → 只出 借1405 350 / 贷1408 350。

**反向验证**：把 `rebookDocLines` 的金额改成「按流水净额全挂第一行」（即退回两行思维）→ 用例 1/4 红
（科目与行数都不对）。

## §6 真机验收判据

1. 造一张 `sales_return`（`APPROVED`，`total_cost=100`、`total_amount=300`）+ 对应 `SALE_RET` 流水（100）
   → 台账 `repairable=true` → rebook → 四行科目金额全对；
2. 造一张 `pur_subcontract_receipt`（`POSTED`，350/150/500）+ `SUBCON_IN` 流水（500）→ rebook → 三行全对；
3. 把某张单据金额改掉（模拟改单）→ rebook → `FAILED` 且原因点出两个金额（**拒绝比错补重要**）；
4. 清理全部造数 → 缺口台账 `docCount`、`gap`、`reconciled` 回到执行前。

## §7 风险

- **单据金额与流水不一致会大面积拒绝**：这是刻意设计。真机若出现成批拒绝，说明单据与流水确实分叉了
  （改单、二次审批、历史补录），该由人去核单据，而不是让系统补一张对不上的凭证。
- **单据状态集合写死**：销售退货只认 `APPROVED`、委外收货只认 `POSTED`。将来若加新状态（如 `PARTIAL`），
  这里要同步——否则会静默拒绝。
