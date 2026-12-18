# 成本差异凭证（M21-C）设计

> 前置：M22-A/B/C 已让**存货金额**准确（工单材料 + 人工 + 费用入账、成本重估、分项留痕）。
> 本文解决它们的尾巴：**存货账动了，总账没动**。

## 1. 问题

M22-B 起的成本重估单（`inv_cost_adjust`，单号 `CA…`）只改两处：`inv_stock` 的金额与 `inv_transaction` 的 `COST_ADJ` 流水。
财务侧的 `fin_voucher` 一条都没有。于是：

- **存货分类账与总账分叉**：`1405 库存商品` 的凭证余额 = 历次采购入库 − 销售出库，不含任何重估；而存货台账（`inv_stock`）已按重估后的金额。月结时两边必然差一个「累计重估差额」，且查不出是哪张单造成的。
- **已实现差异没有出口**：重估时只调整「还在手」的部分（M22-B 口径），已出库部分被刻意不追溯。但**这部分差异不是不存在**——货已经卖了，成本却按旧价结转，销售成本被低估/高估，损益表错。它需要一个科目落下来。

## 2. 目标与非目标

**目标**

1. 每张 `ADJUSTED` 的 CA 单生成一张借贷平衡的记账凭证，让总账 `1405` 与存货台账同步；
2. 已出库部分的差异单独记进销售成本（`6401`），不再悄悄丢掉；
3. 幂等：同一张 CA 单重复调用只记一次账（复用 `FinanceService.post` 的 `biz_type + biz_id` 唯一）；
4. 不影响 `SKIPPED` 单（差额 < 0.01 本来就没动账，不该有凭证）。

**非目标（留给后续）**

- **材料价差**（MES 领料成本 vs ERP 出库成本，进 `1404 材料成本差异`）：需要知道「标准/目标单价」与「实际出库单价」两个口径，等 M21-C-2；
- 期间结账、差异按数量分摊到多条出库明细、差异还原（SAP 的 `MR22` 期末重估 + `KKS1` 差异结算）；
- 成本中心 / 制造费用归集凭证（M22-C 的费用已经进成品成本，不再单独归集）；
- 凭证模板可配置（现在硬编码，科目级配置是给多行业用的，中小企业不需要）。

## 3. 口径

### 3.1 一张 CA 单拆成两段差额

CA 单已有三个数：`quantity`（本单入库量）、`revaluedQty`（在手量）、`diff_amount`（在手差额）。
本文再加两个：

```
realizedQty       = quantity − revaluedQty                        （本单已离开库存的数量）
realizedDiffAmount = (newPrice − oldPrice) × realizedQty          （已实现差异）
totalDiff          = diff_amount + realizedDiffAmount             （本单造成的全部差额）
```

`realizedQty` 的构成不细分（可能已销售、调拨、报废），因为它只影响「进不进存货」，不影响进哪个损益科目——统一进 `6401 主营业务成本`。
真要拆分需要销售/调拨/报废各自回写，属期间结账范畴，不做。

### 3.2 会计分录

设 `Δs = diff_amount`（在手差额）、`Δr = realizedDiffAmount`（已实现差额），两者可正可负。

一句话：**存货（1405）与销售成本（6401）按各自差额调方向，对方科目一律是「5001 生产成本差异」的反向净额**。

- `Δs > 0`（成本调高）：借 1405 `Δs`；`Δs < 0`：贷 1405 `|Δs|`；
- `Δr > 0`：借 6401 `Δr`；`Δr < 0`：贷 6401 `|Δr|`；
- 5001 记一笔反向合计 `|Δs + Δr|`：合计 > 0 贷 5001，合计 < 0 借 5001。

以「入库 2 件、已出 1 件、新单价高 3 元」为例：Δs = 3、Δr = 3 → 借 1405 3、借 6401 3、贷 5001 6，共三行；若两者都为 0 则不出凭证。
成本超支（实际 > 原入账）记 5001 借方，节约记贷方——与用友/金蝶「生产成本—成本差异」、SAP 生产差异科目（PRD）的方向一致。

分录摘要：`成本重估-CA20261218-004`；凭证 `biz_type = COST_ADJUST`、`biz_id = CA.id`、`biz_no = CA.doc_no`。

### 3.3 为什么另立 5001 而不是直接冲 1405

若只做「借/贷 1405，对方挂 6401」，等于把重估当成销售成本调整——但货还在库里时那是资产，不该进损益。
5001 是差异的**归集池**：月末可一次性结转到 6401（或按存销比例分摊），这一步属期间结账，本段不做，先把差异「落到有名字的科目上」。

### 3.4 已实现差异与「不追溯」不矛盾

M22-B 的「不追溯已出库部分」指的是**不改已出库那部分存货的成本**（历史出库流水与已结转的 6401 不动）。
本文不改历史流水，只是**把差额本身**记进当期 6401：货卖掉了，成本少记了 1 元，就在当期补 1 元销售成本。这是「差异进损益」，不是「重写历史出库单」。

### 3.5 幂等与失败

- 幂等：`FinanceService.post` 已有 `(biz_type, biz_id)` 唯一 + 命中直接返回，同一 CA 单不会重复记账（MES 重试、人工重复点都安全）；
- 失败即回滚：凭证生成与 CA 单落库同事务，科目缺失/停用、借贷不平衡直接抛异常，CA 单也不落——宁可让 MES 重估失败，也不要留一张「存货动了账、总账没动」的单；
- `SKIPPED`、`totalDiff = 0` 的单不生成凭证（没有金额可记）。

## 4. 改动清单

### 4.1 ERP（V35）

| 层 | 改动 |
|----|------|
| 迁移 | `fin_account` 补 `5001 生产成本差异`（EXPENSE）；`inv_cost_adjust` 加 `realized_qty`、`realized_diff_amount` |
| `common.spi` | 新接口 `CostAdjustVoucherPort`（record `CostAdjustVoucher(adjustId, docNo, workOrderNo, voucherDate, stockDiff, realizedDiff)`），只为解 `inventory → finance` 的依赖方向 |
| finance | `CostAdjustVoucherPoster implements CostAdjustVoucherPort`：按 §3.2 组分录调 `FinanceService.post` |
| inventory | `InvCostAdjustService` 计算 `realizedQty` / `realizedDiffAmount` 落单，出单后 `ObjectProvider<CostAdjustVoucherPort>` 有实现就调（缺失时跳过，便于单独跑 inventory 模块） |
| 单据/出参 | `InvCostAdjust`、`CostAdjustOutcome`、`CostAdjustResponse` 加 `realizedQty` / `realizedDiffAmount`；备注追加「已出库 N 件差 X」 |

### 4.2 前端

- 「成本重估单」详情抽屉加「已出库数量」「已实现差额」，并注明「已实现差额进销售成本，不改历史出库」；
- 凭证列表（既有页）选 `业务类型 = COST_ADJUST` 可按单号查这张凭证，无需新页面。

## 5. 测试计划

`CostAdjustTest` 增用例（不新建测试类，凭证是 CA 单的一部分）：

1. `voucherForStockOnly`：全部在手 → 凭证两行，借 1405 / 贷 5001，金额 = 差额；`biz_type = COST_ADJUST`；
2. `voucherSplitsRealized`：入库 2 件、先出库 1 件，重估 → 在手差额与已实现差额各一半，凭证三行（借 1405 / 借 6401 / 贷 5001），借贷平衡；
3. `voucherIdempotent`：同一 CA 单重复 `post` 只一条凭证、两行分录；
4. `skippedNoVoucher`：差额 < 0.01 → `SKIPPED`，`fin_voucher` 无该 biz_id；
5. `negativeDiffDirection`：新单价低于旧单价，1405 在贷方、5001 在借方（方向不能反）。

## 6. 验收标准

- 真机重估一张**未出库**的成品单 → 凭证两行，`1405` 借方 = 差额，`5001` 贷方 = 差额；
- 真机重估一张**已部分出库**的成品单 → 凭证含 `6401`，金额 = 已出库数量 × 单价差；`1405` 只按在手量；
- 同一张单重复调开放平台接口 → 凭证不增加；
- 全量测试全绿，浏览器能按 `COST_ADJUST` 查到凭证，零 pageerror。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| C-1 | CA 单自动凭证 + 已实现差异（V35） | 本文 |
| C-2 | 材料价差凭证（`1404 材料成本差异`，MES 领料成本 vs ERP 出库成本） | 待定 |
| C-3 | 期间结账：5001 结转 6401、差异按存销比例分摊 | 不做（需结账概念） |

一次只做一个分段。

## 8. 验收记录（2026-12-18）

- 测试：`CostAdjustTest` 10 → **15 例**，新增 5 例覆盖 §5 的五个点；ERP 全量 `mvn clean package` **147 tests 全绿**
- 真机（入 2 件 10 元 → 出库 1 件 → 重估到 12.6）：
  - 响应 `CA20261218-006`：`newPrice 6.3000`、`diffAmount -3.7000`、`realizedQty 1.0000`、`realizedDiffAmount -3.7000`
  - 凭证 `PZ20261218-001`（`biz_type=COST_ADJUST`、`biz_no=CA20261218-006`）：借 `5001` 7.40、贷 `1405` 3.70、贷 `6401` 3.70，借贷各 7.40
  - 台账只留在手 1 件 `6.3000`；原 `MES_IN` 流水（2 件 20.00）不动，另记 `COST_ADJ -3.70`
  - 单据备注「…（原 10，差 -3.7；已出库 1 件差 -3.7）」
- 幂等：同 key 重放 `idempotent: true`、同一 `docNo`、凭证仍 1 张 3 行
- `SKIPPED`：`CA20261218-007`（目标 = 已入账 20）无凭证、`realizedQty/realizedDiffAmount` 为 null
- 浏览器（`/tmp/pw/browser-m21c1.cjs`）：11 断言全绿（详情「已出库数量 1.00」「已实现差额 -3.70」「目标总成本 12.60」「成本构成 材料 2.60 + 人工 8.00 + 费用 2.00」、历史单两列显示 `-`），零 pageerror 零 4xx
- 科目 `5001 生产成本差异` 由 V35 插入（`id=6`，EXPENSE）
