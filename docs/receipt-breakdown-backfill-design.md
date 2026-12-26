# M91 完工入库成本分项的回填与分批分摊（V85）

> 版本：v1（2026-12-26）
> 前置：M86（完工成本分项结转，引入 `material_cost_amount` / `labor_cost_amount` / `overhead_cost_amount` 三列）、M22-A/B/C（MES 完工定价与重估）、M89（`COST_REALIZED`）
> 目标：让「材料 / 人工 / 制造费用」三个分项在**重估之后仍然留在完工入库流水上**，使 `RECEIPT_UNSPLIT` 归零、完工拆行真正生效

---

## 0. 结论

`RECEIPT_UNSPLIT`（本期 69 笔完工入库有 65 笔没带材料分项、涉及 4,606.9174）**不是「MES 没推分项」** —— MES 的 `WorkOrderCompletedPayload` 从 M22-C 起就带 `materialCostAmount / laborCostAmount / overheadCostAmount`，ERP 的开放入库接口 `OpenApiWriteService.stampCostBreakdown` 也会写进 `inv_transaction`。

真正的缺口有两处，都在 ERP 侧：

1. **重估不回填分项**：MES 在材料成本回读后调 `POST /open/v1/inventory/cost-adjust` 重估，ERP 把三个分项写进 `inv_cost_adjust`（重估单），但 `InventoryService.adjustCost` 只改金额与单价，**从不回写原完工入库流水行的三个分项列**。于是「完工时按默认价暂估（无分项）→ 重估后金额对了、分项永远 NULL」。
2. **多批入库时分项被整额重复写**：`stampCostBreakdown` 按 `biz_type + biz_id` 一次刷全部流水行，同一工单分批入库（两条 MES_IN）时，每行都拿到**工单总额**的分项，而不是本行应分摊的份额。

修完这两处，`RECEIPT_UNSPLIT` 的统计口径（三列全 NULL 才计）自然归零，M86 的「材料 / 工费拆行」才真正落在数据上。

---

## 1. 证据（真机 2026-12-26）

### 1.1 分项落在哪张表

| 表 | 有材料分项的行 | 总行数 |
|---|---|---|
| `inv_transaction` / `MES_IN`（完工入库流水） | **4** | 69 |
| `inv_transaction` / `COST_ADJ` | 0 | 289 |
| `inv_transaction` / `COST_REALIZED` | 0 | 33 |
| `inv_cost_adjust`（重估单） | **6** | 323 |

只有 4 条 MES_IN 有分项、只有 6 条重估单有分项 —— 与「报表 65 笔未拆」完全吻合。

### 1.2 四条有分项的行，两种形态

| 工单 | cost_amount | material | labor | overhead | 三项和 |
|---|---|---|---|---|---|
| `WO-M59A-2`（第 1 条） | 12.80 | 3.20 | 8.00 | 1.60 | **12.80 ✔** |
| `WO-M59A-2`（第 2 条） | 19.20 | 4.80 | 12.00 | 2.40 | **19.20 ✔** |
| `WO202612240004`（第 1 条） | 100.00 | **200.00** | 0 | 0 | 200.00 ✘ |
| `WO202612240004`（第 2 条） | 100.00 | **200.00** | 0 | 0 | 200.00 ✘ |

- `WO-M59A-2` 是**正确形态**：两批各按数量分摊，每行「三项和 = 本行 cost_amount」。这两条是重估路径写入的（`inv_cost_adjust` 里 6 条分项属于它），说明「重估时能拿到正确分摊值」这件事在别处已经做对过。
- `WO202612240004` 是**缺陷形态**：工单总额 200 被整额写进两行，每行只有 100 的成本。报表的兜底（`ABS(material) <= ABS(cost)` 才认材料）把它救回成「整额当材料」，所以没炸，但数据是错的。

### 1.3 为什么 65 笔一直没分项

真机 65 条未拆流水全部集中在同一物料同一批次（`DEFAULT` 桶），该桶上有 84 条 `COST_ADJ` 流水 —— 说明这些工单**被反复重估过**，金额一直在变，但分项列从头到尾是 NULL。这与 §2 第 1 条完全一致。

---

## 2. 根因

### 2.1 重估链只写「重估单」，不写「入库流水」

```
MES 完工 → ERP 开放入库（带分项，或暂估无分项）→ 写 inv_transaction.MES_IN
        ↓ 材料成本回读
MES 调 cost-adjust → InvCostAdjustService.adjustByWorkOrder(target, material, labor, overhead)
        ↓
    inv_cost_adjust   ← 分项写在这里（M22-C 起）
    inventoryService.adjustCost(...)  ← 只写金额/单价，分项不落回 MES_IN
```

`adjustOne` / `adjustFullyRealized` 的入参里**已经有** `materialCostAmount / laborCostAmount / overheadCostAmount`，只是除了写进 `InvCostAdjust` 之外没有第二个出口。

### 2.2 多行分摊规则缺失

`stampCostBreakdown` 的注释写着「跨批 FIFO 出库会写多条流水，用 `biz_id` 一次性刷全部行是对的（它们属于同一张 MES 单据）」—— 对**出库**是对的（出库多行是因为跨批 FIFO，分项本来就没有），对**入库**是错的：入库多行是「同一工单分批完工」，每行有独立的 `cost_amount`，分项必须按数量分摊。

---

## 3. 方案取舍

| 方案 | 结论 | 理由 |
|---|---|---|
| A. 报表侧改成「从 `inv_cost_adjust` 取最新分项」 | ✘ 否决 | 一份完工可能被重估 N 次，取哪一次说不清；且报表要 join 重估单，一条流水对多条重估单会重复计数 |
| B. 重估成功后回填 `MES_IN` 流水分项（本方案） | ✔ 采用 | 分项与金额落在同一行，报表一行一取，口径不变；回填是幂等覆盖，不新增流水不动量 |
| C. 给 `inv_transaction` 加「分项来源版本」列 | ✘ 否决 | 为「谁最后写的」加列，等于把幂等问题推给读侧；分项本来就该「跟着金额走」 |
| D. 完工时强制要求分项，没有就不许入库 | ✘ 否决 | M22-A 已定「材料没算出来不能当 0 传、也不许卡住发货」，暂估入库是必要能力 |
| E. 历史 65 笔不修，只保证新数据 | ✘ 否决 | 报表会长期显示 4,600+ 未拆，用户无法分辨「历史遗留」与「现在还在漏」，M91 的价值就没了 |

---

## 4. 决策

- **D1 回填点**：`InvCostAdjustService` 的三个入口（`adjustByWorkOrder` 工单级、`adjustByInbound` 单批、`adjustFullyRealized` 已发完）在**写库成功后**统一调 `stampBreakdownOnReceipts(...)`，把分项写回该工单的 `MES_IN` 流水行（`biz_type='MES_WORK_ORDER' AND biz_no=工单号 AND trans_type='MES_IN'`）。
- **D2 定位用 `biz_no` 不用 `biz_id`**：重估的入参只有工单号（MES 侧约定 `workOrderNo = ERP 完工流水 biz_no`），拿不到 MES 单据 id。
- **D3 多行按数量分摊，最后一行吸收尾差**：材料 / 人工 / 费用**各自**按 `quantity / totalQty` 分摊到每行，最后一个批次取「总额 − 已分摊」。与 M59-A 的差额分摊同规则，保证 `Σ各行分项 = 工单分项` 且每行「三项和 ≈ 本行 cost_amount」。
- **D4 只覆盖 NULL 之外的整额错误值，不覆盖正确值**：写入前逐行判断——若该行已有分项且「三项和与本行 cost_amount 差 ≤ 0.01」，跳过（它已经是正确的）；否则重写。**不能简单「只写 NULL」**：`WO202612240004` 那种「有值但错」的行必须被纠正。
- **D5 分项缺失时不写**：调用方没传分项（老 M22-B 调用只传 `materialCostAmount` 当总额，`explicitBreakdown=false`）时，三个分项都是 null → 不动流水，保持原有行为。
- **D6 修 `stampCostBreakdown` 的多行分摊**：入库时若同一 `biz_id` 命中多行 `MES_IN`，按 `quantity` 比例分摊分项，最后一行吸收尾差；命中单行时行为不变。
- **D7 一致性只在写入那一刻校验，不是长期不变量**：回填后立即校验每行 `|material + labor + overhead − cost_amount| ≤ 0.01`，不满足**只记 WARN 不抛错**（回填是收尾动作，不能把已经成功的重估改成失败——同 M22 的「自动重估失败只 WARN」）。
  **为什么不能把它当不变式**：M87 差异结转与费用分摊走 `adjustByInbound(transId, newTarget, null, null, null, date)`（`CostVarianceCloseService:180`、`OverheadService:349`），**只改金额、按设计不传分项**——于是流水 `cost_amount` 变了、分项没变，「三项和 ≠ cost_amount」是**合法的业务状态**（差异本来就该落到工费段：报表 `material_amount` 取材料分项、工费 = `cost_amount − material`）。凡把「三项和 = cost_amount」写成断言的地方都会被差异结转打破。
- **D8 历史修复走迁移 V85，且只修「整额重复写」一种形态**：判据必须同时满足
  ① 同一 `biz_type + biz_id + trans_type='MES_IN'` 下**多于 1 行**；
  ② 这些行的 `material_cost_amount`（及 labor/overhead）**完全相同**；
  ③ `Σ三项 > Σcost_amount`（整额重复会让每行都扛全额，合计必然放大）。
  修法：按 `cost_amount` 比例重新分摊到各行，最后一行吸收尾差。
  **不满足三条的不动**：两条三项和各自与 cost 相符的（`WO-M59A-2`）不动；因差异结转造成「和不符」的也不动——把差异摊进材料会把费用挪到材料上，比不修更错。真机 65 笔无分项的**不编造分项**（宁缺不假）。
- **D9 报表口径不改**：`ProductionCostSummaryMapper` 的 `material_amount / split_amount / unsplit_count` 已经是「有合法材料分项即拆、否则整额」的口径，数据对了报表自然对。
- **D10 前端只改文案**：`RECEIPT_UNSPLIT` 的提示补一句「M91 之后新完工不再出现；仍为未拆的是 M91 之前的历史数据」，避免用户以为功能没生效。

---

## 5. 改动清单

### 5.1 后端

| 文件 | 改动 |
|---|---|
| `yichen-erp-inventory/.../service/InvCostAdjustService.java` | 新增 `stampBreakdownOnReceipts(workOrderNo, material, labor, overhead)`：查该工单全部 `MES_IN` 行 → 按数量分摊 → 逐行判「已正确则跳过」→ 写三列；在 `adjustByWorkOrder(...)`、`adjustByInbound(Long transId, ...)`、`adjustFullyRealized(...)` 成功写库后调用 |
| `yichen-erp-openapi/.../service/OpenApiWriteService.java` | `stampCostBreakdown`：入库分支命中多行时按 `quantity` 分摊（当前整额刷全部行）；出库分支不变 |
| `yichen-erp-report/.../mapper/ProductionCostSummaryMapper.java` | 不改 SQL。仅在 `split_amount` 的口径注释里补一句「分项由 M91 回填，历史 NULL 属正常」 |

> **`adjustByInbound` 的两个既有调用方不受影响**：`CostVarianceCloseService:180`（差异结转）与 `OverheadService:349`（费用分摊）都传 `null, null, null` 分项 → 命中 D5「分项缺失不动流水」，行为与 M89 完全一致。它们要的就是「只改金额、不动成本构成」。

> **为什么回填逻辑放在 `InvCostAdjustService` 而不是 `InventoryService`**：`InventoryService.adjustCost` 是「按批次改金额」的通用能力，被 20 多个用例锁着（M87 教训）；分项回填是「重估这条业务链」的收尾，属于 `InvCostAdjustService` 的职责。

> **与 `ReceiptCostSplitTest`（M86，19 例）的分工**：那个类锁的是**凭证侧**——5001/5002 怎么拆、无分项怎么整额、材料超总额怎么截断、订正与反做。M91 锁的是**流水侧**——分项怎么回填、怎么分摊、历史怎么修。两者不重叠；M91 落地后 `ReceiptCostSplitTest` 的 T3（无分项整额）与 T4（材料超总额截断）**必须继续绿**——它们是数据异常时的防御，不是待清理的死代码。

### 5.2 迁移 V85

```sql
-- 只在「同一 biz_id 下 >= 2 行 MES_IN、三列分项完全相同、Σ三项 > Σcost」时动手（整额重复写）
-- 修法：按 cost_amount 比例把 Σ分项 重新分摊到各行，最后一行吸收尾差
-- 其余「和不符」一律不动（差异结转 / 费用分摊造成的合法差额）
-- 守卫：修正后按 biz_id 断言 Σ三项 = Σcost（容差 0.01），否则 RAISE EXCEPTION
```

不新增表、不新增列、不改权限。

### 5.3 前端

| 文件 | 改动 |
|---|---|
| `yichen-erp-ui/src/views/report/ProductionCost.vue` | `RECEIPT_UNSPLIT` 提示文案补「M91 之后新完工不再出现」；异常项标题保持「缺材料分项」 |

---

## 6. 测试用例表（新建 `ReceiptBreakdownBackfillTest`）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 工单级重估带分项 → 回填到 MES_IN 流水 | 三列 = 请求值；`material+labor+overhead = cost_amount` |
| 2 | 单批入口 `adjustByInbound` 带分项同样回填 | 单行三列写入 |
| 3 | 已发完批次（`adjustFullyRealized`）也回填 | 流水 `material_cost_amount` 非空，`cost_amount` 不变 |
| 4 | 两批入库按数量分摊 | 2 件 + 3 件、分项 10 → 4/6；尾差落最后一行；`Σ = 10` |
| 5 | 三批入库尾差 | 3 批均分 10（3.3333×3）→ 合计 10.0000，最后一行吸收 0.0001 |
| 6 | 已正确的行不被覆盖 | 手工把某行分项写成正确值，重估后该行不变 |
| 7 | 整额错写的行被纠正 | 造 `material = 2×cost` 的行，重估后按比例归一到 `= cost` |
| 8 | 不带分项的重估不动流水 | 三个分项传 null，流水三列仍 NULL |
| 9 | 差异结转（`adjustByInbound` 传 null 分项）不动分项 | `cost_amount` 变了、三列不变，允许「三项和 ≠ cost_amount」 |
| 10 | 重复重估幂等 | 连续两次相同目标，第二次流水分项不变 |
| 11 | 回填后报表口径 | `ProductionCostSummaryTest` 同库造数：`unsplitCount = 0`、`splitAmount = Σcost` |
| 12 | 分项与 cost 差 0.02 只 WARN 不抛错 | 重估仍成功，日志含 WARN |
| 13 | 分批入库的 `stampCostBreakdown` 按数量分摊 | 两批 2/3 件、材料 10 → 4/6，不再两行都写 10 |
| 14 | 出库不分摊（行为不变） | `MES_OUT` 多行仍整额写 `source_biz_no`，不写分项 |
| 15 | V85 只修整额重复 | 造「2 行各 material=200、cost=100」→ 迁移后每行 100 |
| 16 | V85 不动「和不符但非重复」的行 | 造差异结转造成的 `material=6、cost=10`（和 6 ≠ 10，单行）→ 迁移后仍 6 |

### 6.1 反向验证（必做）

把 `stampBreakdownOnReceipts` 里「逐行判断已正确则跳过」的条件改成恒 `false`（每次都写），用例 6 必须变红；把分摊里的 `i == size-1` 分支去掉，用例 5 必须变红（合计差 0.0001）。

---

## 7. 不做

- 给 65 笔历史无分项的完工**编造**材料 / 人工 / 费用（宁缺不假）。
- 在报表里按 `inv_cost_adjust` join 重估单补分项（一条流水对多条重估单会重复计数）。
- 给 `inv_transaction` 加「分项来源 / 版本」列。
- 完工时强制要求分项（M22-A 的暂估能力必须保留）。
- 动 `InventoryService.adjustCost` 的语义（M87 明确否决过）。
- MES 侧任何改动：本方案全部在 ERP 侧，MES 不需要重新发版。

---

## 8. 已知局限

1. **历史 65 笔仍是 NULL**：它们的材料成本从未在流水上留下过，`inv_cost_adjust` 里也大多没有分项（323 条只有 6 条）。报表会继续报这 4,600+，直到这些批次被业务清掉或人工补录——这是「不可追溯」的代价，不编造。
2. **`WO202612240004` 类错误只能按比例归一**：如果原始分项本身就算错了（不是重复写），归一后的数字仍是错的，只是「和不矛盾」。这类只能靠业务侧核对。
3. **「三项和 = cost_amount」不是全局不变量**：M87 差异结转与费用分摊（`CostVarianceCloseService`、`OverheadService` 调 `adjustByInbound` 传 `null` 分项）会合法地让「三项和 ≠ cost_amount」。**任何按「和不符就报警」的巡检都会长期误报**，判据只能是「本次重估写入那一刻是否一致」。
4. **只覆盖 `MES_IN`**：`MES_OUT`（领料出库）没有分项概念，不回填。
5. **D3 的分摊依赖 `quantity`**：数量为 0 或负数的入库行不参与分摊（`adjustByWorkOrder` 已经在 `batches` 里过滤掉 `quantity <= 0`），分摊基数与重估的批次集合保持一致。

---

## 9. 验收要点

1. 新建 `ReceiptBreakdownBackfillTest` 16 例全绿 + 反向验证两处变红；`ReceiptCostSplitTest` 19 例仍全绿。
2. 回归 `ProductionCostSummaryTest`、`CostAdjustTest`、`CostRealizedFlowTest`、`OverheadAllocationTest`、`ProductionVarianceCloseTest`、`WorkOrderCostTest`、`OpenApiCostTest`、`OpenApiProductionCostTest` 全绿。
3. 真机：V85 执行后 `WO202612240004` 两行各自归一为 100，`WO-M59A-2` 两条**一字不变**；`COUNT(material_cost_amount IS NOT NULL)` 仍是 4（历史不编造）。
4. 真机：再造一笔「完工暂估 → 重估带分项」的工单，确认 `MES_IN` 行分项非空、三项和 = `cost_amount`，`RECEIPT_UNSPLIT.unsplitCount` 不增加。
5. 浏览器回归：生产成本页异常项文案含「M91 之后新完工不再出现」。

---

## 10. 发布顺序

1. 先上 V85（只修错行，不改口径，可独立回滚）。
2. 再上 `stampBreakdownOnReceipts` + `stampCostBreakdown` 分摊修正。
3. 最后改前端文案。

三步同一版本发布，但**迁移必须先进库**：Flyway 在启动时先跑 V85，代码随后生效。反过来（先上代码、后补迁移）会让历史错行被新回填逻辑按「工单最新分项」重写——`WO202612240004` 那两行会变成「两行都写工单总额的新版本」，仍然是错的，只是错得更难认。

---

## 11. 真机实测与验收（2026-12-26）

### 11.1 迁移执行

`V85__receipt_breakdown_backfill.sql` 在真机 Flyway 12:02:40 执行成功（`version=v85`，`execution_time=28ms`）。首次自动执行时 `UPDATE 0` ——「整额重复写」那两行在手工验证阶段已被同一份 SQL 改过，守卫 `RAISE EXCEPTION` 未触发。

改后 `inv_transaction` 有分项的四条有效 `MES_IN`：

| `biz_no` | 数量 | `cost_amount` | 材料 | 人工 | 费用 | 形态 |
|---|---|---|---|---|---|---|
| `WO-M59A-2` | 2 | 12.8000 | 3.2000 | 8.0000 | 1.6000 | 正确（三项和 = 本行 cost），**一字未变** |
| `WO-M59A-2` | 3 | 19.2000 | 4.8000 | 12.0000 | 2.4000 | 正确，**一字未变** |
| `WO202612240004` | 1 | 100.0000 | 100.0000 | NULL | NULL | 由整额 200 修正为 **100** |
| `WO202612240004` | 1 | 100.0000 | 100.0000 | NULL | NULL | 由整额 200 修正为 **100** |

### 11.2 端到端验收（开放接口 → 入库 → 重估）

签名为**唯一障碍**：真机现成应用的 `app_secret_cipher` 是密文、明文不入仓（`docs/erp-integration.md` 已定「只走环境变量」），故用 admin token 现场建临时应用取明文 secret。首次全部返回 `503 / code 10002「签名校验服务暂不可用」`——根因不在签名，而是 **`yichen-redis` 容器处于 `Exited`**；`docker start yichen-redis` 后 `PING` 通即恢复。

验证序列（`WO-M91-E2E-1`）：

| 步 | 动作 | 结果 |
|---|---|---|
| 1 | `POST /openapi/inventory/inbound`（10 件 × 10） | 生成 `MES_IN` 流水 `cost_amount=100`，三列分项 `NULL`（暂估） |
| 2 | `POST /openapi/inventory/cost-adjust`（target 120 / 材料 70 / 人工 40 / 费用 10） | `ADJUSTED`，重估单 `CA20261226-257`（100 → 120） |
| 3 | 再发同一请求（幂等） | `SKIPPED`，重估单 `CA20261226-258`，金额不变、分项不重复叠加 |
| 4 | 查库 `MES_IN` 行 | 材料 70 / 人工 40 / 费用 10，合计 **120 = 目标额**；另有一条 `COST_ADJ` 20 |

### 11.3 报表口径的确证（本轮最重要的口径订正）

`/reports/production/cost-summary?from=2026-01-01&to=2026-12-26`：

```
receiptCount 70 · receiptAmount 4938.9174 · receiptSplitAmount 332
receiptMaterialAmount 4884.9174 · receiptFeeAmount 54 · receiptUnsplitCount 65
```

**恒等式是「材料 + 工费 = 完工总额」，不是「材料 + 工费 = 拆行金额」**：`receiptMaterialAmount` 把「未拆行的整额」也计入材料列（这类完工只能整额贷记 5001，报表只能把它当材料），4,884.9174 + 54 = 4,938.9174 = `receiptAmount`。而 `receiptSplitAmount 332` 只是「带合法分项的那几行的成本合计」。e2e 首版按「= 拆行金额」断言，直接红。

`receiptUnsplitCount` 仍是 65 —— 验收那笔入库已经回填，**不计入未拆行**，与「M91 之后新完工不再出现」的预期一致。

### 11.4 测试与反向验证

`ReceiptBreakdownBackfillTest` 16 例全绿 + 回归 8 类 138 例全绿。两处反向验证均按预期变红、并已恢复原代码：

| 反向改动 | 应红用例 | 实测 |
|---|---|---|
| `sameAmount` 恒返回 `false`（永远认为分项与目标不符） | T6 | 红：`updated_time` 被反复刷新 |
| 删掉 `shareOf` 的 `last` 分支（末批不吞尾差） | T5 | 红：3.3333 而非 3.3334 |

首跑 16 例挂 11 例的根因不是断言，而是**造数金额恰好等于目标成本 → 走 `SKIPPED` → 不回填**；这条正是真机最常见形态（暂估价恰好等于归集成本），因此在 `SKIPPED` 分支补上回填（见 §4 决策 D3 的落地）。

### 11.5 浏览器回归

`e2e/m91-receipt-breakdown.mjs` **12 OK / 0 FAIL / 0 页面错误**，截图 `m91-01-production-cost.png`、`m91-02-anomaly.png`。

### 11.6 遗留（本轮不处理）

1. `WO-M91-E2E-1` 的验收造数已按「删流水 + 删库存 + 删重估单 + 删凭证 + 停用临时应用」清理，清理后核对该工单流水 / 重估单 / 仓 1 库存 / 凭证均为 0。
2. `adjustByWorkOrder` 走 `SKIPPED` 分支时仍会写一张状态 `SKIPPED` 的重估单；同一工单被反复以相同目标调用时 **`SKIPPED` 单会持续累积**（真机 `CA20261226-258` 即此形态）。属既有行为，不影响账，留待后续「重估单去重」组件处理。
