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

## §8 真机实证与两处修正（2027-01-01）

### 8.1 修正一：核对字段必须是「流水侧也有的那个金额」

§5 用例 2 原写「`total_cost=0`、`total_amount=300` → 只出收入两行」，实际**不可能发生**：
台账的 `invAmount` 来自库存流水，销售退货流水只记成本，`total_cost=0` 时流水净额也是 0，
`isRepairable` 早已以「库存流水金额为 0」把它挡在门外。改为「收入为 0 → 只出成本两行」（赠品退货），
这才是真机可能出现的形状。口径：**用于核对的字段（`primaryField`）必须两侧都有**，
用于记分录的字段可以只有单据侧有。

### 8.2 修正二：用例从 5 例变 6 例

补一例「单据未审核 → 拒绝」（`SUBMITTED` 的销售退货单不该有凭证，补了等于给未审核单据造假账），
状态闸门单独锁一条。

### 8.3 真机五条实测

重打 jar（`install report` + `package admin`）→ 重启 18080；备份 `/tmp/m134-before.sql`（`sales_return` + `pur_subcontract_receipt`，4.4 KB）。

| # | 造数 | 结果 |
|---|---|---|
| ① | `sales_return` `M134V-SR-1`（APPROVED，cost 100 / amount 300）+ `SALE_RET` 流水 +10×100 | 台账 `MISSING`、族名「销售退货」、`repairable=true` |
| ② | 同批 `pur_subcontract_receipt` `M134V-VR-1`（POSTED，350/150/500）+ `SUBCON_IN` 流水 +10×500 | 台账 `repairable=true` |
| ③ | 一次 rebook 两张 | `repaired 2 / failed 0`。`PZ20270101-011`（委外）三行 **借1405 500 / 贷1408 350 / 贷2202 150**，日期 `2026-12-18`；`PZ20270101-012`（销售退货）四行 **借1405 100 / 贷6401 100 / 借6001 300 / 贷1122 300**，日期 `2026-12-20`，借方合计 400 |
| ④ | `M134V-SR-2`（单据 cost 改成 999，流水仍 100） | `FAILED`：「单据金额 999.0000 与库存流水净额 100.0000 不一致（单据被改过？），补出来的凭证与流水对不上，请人核」，不落凭证 |
| ⑤ | 再点一次（幂等） | `repaired 0 / skipped 2` |

跨期联动（M133 口径对多行族同样生效）：把 ④ 的金额改回 100 → force 关账 2026-12 → rebook →
`PZ20270101-013` 四行、日期 **2027-01-01**、`carriedForward 1`、备注「原期间 2026-12 已关账，跨期记入 2027-01（原单号 M134V-SR-2）」。

清理：删 3 张凭证 + 11 行分录 + 3 条流水 + 3 张单据 → 反关账 2026-12 回 `OPEN` → 台账 `docCount 220 / reconciled=true`，与执行前逐字一致。

### 8.4 反向验证

把两条模板临时压成两行（销售退货只出成本两行、委外只出 1405/2202）→ 用例 **1 / 5 / 6 三例实红**
（行数与科目都不对），用例 2/3/4 保持绿（它们只关心成本两行、拒绝路径），证明断言锁的正是「多行」。

### 8.5 既有用例的连带修正

`StockGapRebookTemplateTest#notRegisteredFamiliesStayUnrepairable`（M132 立的「刻意不登记」守卫）
被本里程碑正当地推翻了，改写为 `docLinesFamiliesRegisteredButNeedDoc`：断言两族已登记多行模板、
`COST_ADJUST` 仍不登记，并**只造流水不造单据** → `repaired 0 / failed 2`、原因含「查不到」（锁住「不凭空补」）。

### 8.6 浏览器回归

新增 `e2e/m134-multiline-rebook.mjs`（自造数自清理可重跑：两张退货单，一张金额一致、一张被改成 999 →
页面点「一键重记账」→ 断言结果条含凭证号、「按单据金额补多行」、「不一致」+`999` → psql 复核四行科目金额与凭证日期 →
修平后该行从台账消失 → 清理后账平）**18 断言全绿、0 异常**。
`e2e/m133-carry-forward.mjs`（14 断言）与 `e2e/m131-stock-gap-rebook.mjs`（14 断言）复跑全绿。

> 顺带修掉两个 e2e 脚本的 id 精度隐患：`9134000000000000201` 这类 19 位 id 在 JS 里被舍入成 `…000`，
> M134 脚本因此两条流水撞主键；M133 脚本虽然自洽跑绿，但脚本写的 id 早已不是设计的 id。全部改字符串常量（AGENTS 坑 238）。
