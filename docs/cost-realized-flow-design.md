# 成本差异结转流水口径（M89 / V84）

> 状态：设计待确认 · 版本：v1 · 迁移版本 **V84** · 对标：SAP 材料价格变更（MR21/MR22，必出物料凭证）与差异结算（KKS1/CO88，只出 FI 凭证）的分离；Odoo `stock.valuation.layer` 与 `account.move` 的一对一关系
>
> 前置：M88 库存台账核对与修复（`docs/stock-ledger-reconcile-design.md`，V83）
> 关联：M21-C-1 成本重估记账（`docs/cost-variance-voucher-design.md`）、M40 存货估值、M56 记账范围、M76 生产成本汇总、M87 差异结转

---

## 0. 结论速览

M88 修完台账后，`Σ台账 − Σ回放` 仍差 **−752.1393**，不是 0。这一笔不是「台账缺载体」，而是**回放口径把一条不该进存货的流水算进了存货**：

`InvCostAdjustService.adjustFullyRealized`（「批次已全部发出」的成本重估）写了一条 `COST_ADJ` 存货流水，金额 = **已实现差额**。而它的凭证是 `借 6401 主营业务成本 / 贷 5002 生产成本差异`——**1405 一分没动**。回放按 `SIGNED_AMOUNT` 把 `quantity = 0` 的行按 `+cost_amount` 累加，于是：

- 回放比台账多出这一笔（台账侧没有载体，也不该有）；
- 回放比总账多出同一笔（总账侧没有 1405 分录）。

真机 33 条、合计 **752.1369**。剔除后台账 **74,852.4817** vs 回放 **74,852.4841**，差 **0.0024**（4 位舍入），三本账对齐。

**修法**：新增「只进损益、不动存货」的流水类型 `COST_REALIZED`，并在 `TransTypeScope` 里加第四桶 `FIN_ONLY`；`adjustFullyRealized` 改写新类型；历史 33 条迁过去。改完 `SIGNED_AMOUNT` 对这类流水返回 0——一处常量，所有出口同时正确。

**这不是「结转尾差处理」**。M88 §14.3 当初把它写成「已发完批次的成本尾差处理」是误判：尾差是「成本算不准」，这里的钱早就准确记进损益了，错的是它被同时记成了存货。

---

## 1. 现象与证据

### 1.1 M88 的残留

M88 的纠正工具把能修的 2 行修完、落定 `RC202612-002` 后，`Σ台账 − Σ回放 = −752.1393`（设计文档 §14.2）。当时的解释是「5 行已发完批次数量为 0、台账没有金额载体，改不动」，并把它们挂成 `fixable=false`。

这个解释只对了一半：台账「改不动」是对的，但**不该改**——台账是对的，回放是错的。

### 1.2 那 33 条流水的画像

```sql
SELECT COUNT(*), SUM(cost_amount) FROM inv_transaction
WHERE deleted = FALSE AND trans_type = 'COST_ADJ' AND quantity = 0
  AND remark LIKE '已全部出库批次的重估差额%';
-- 33 条 / 752.1369
```

抽查 5 个批次（`M16A-B002` 等）的完整流水：

| 批次 | 流水 | 数量 | 金额 | 带符号 |
|---|---|---|---|---|
| M16A-B002 | `MES_IN`（WO-M16A） | 4 | 36.0000 | +36.0000 |
| M16A-B002 | `TRANSFER_OUT` / `TRANSFER_IN` | ∓4 | 36.0000 | −36 / +36 |
| M16A-B002 | `COST_ADJ`（已全部出库重估） | 0 | 68.3761 | **+68.3761** |
| M16A-B002 | `COST_ADJ` 正负各一（反做/重做） | 0 | ∓9.4572 | 净 0 |
| M16A-B002 | `COST_ADJ` 正负各一（反做/重做） | 0 | ∓8.5151 | 净 0 |

净额 68.3761 = 这条批次在回放里「凭空多出来的存货」。台账侧该批次 `quantity = 0 / qc = 0 / blocked = 0`，金额恒 0（`0 × cost_price`）。

### 1.3 三本账实测（2026-12-26，M88 落定后）

| 口径 | 金额 | 说明 |
|---|---|---|
| 台账 `Σ(qty+qc+blocked)×cost_price` | **74,852.4817** | `inv_stock` 物化值 |
| 回放 `ΣSIGNED_AMOUNT`（含只进损益） | 75,604.6210 | 现值口径 |
| 回放（剔除只进损益） | **74,852.4841** | 剔 752.1369 |
| 总账 1405+1403 借−贷 | 74,462.7841 | 凭证侧 |

| 对比 | 现差 | 剔除后 |
|---|---|---|
| 台账 − 回放 | −752.1393 | **−0.0024**（舍入） |
| 回放 − 总账 | 1,141.8369 | 389.7000 |

**台账与回放剔除后差 0.0024**，低于 0.01 容差——这坐实了「回放的错就是这一笔，台账本来就是对的」。

剩余 **389.7000**（回放 − 总账）是另一笔独立差异，不在本设计范围，见 §12。

---

## 2. 根因

### 2.1 两条重估路径的对照

成本重估有两条写路径，都在 `InvCostAdjustService`：

| | `adjustOne` / `adjustByInbound`（还有在手） | `adjustFullyRealized`（批次已发完） |
|---|---|---|
| 触发 | `onHand > 0` | `onHand == 0` |
| 台账 | `InventoryService.adjustCost` 改 `cost_price` | **完全不动** |
| 写的流水 | `COST_ADJ`，数量 0，金额 = **在库差额** | `COST_ADJ`，数量 0，金额 = **已实现差额** |
| 凭证 | 借 1405 在库差额 / 借 6401 已实现差额 / 贷 5002 合计 | **借 6401 已实现差额 / 贷 5002 已实现差额** |
| 流水金额与 1405 变动 | **一致** ✔ | **不一致** ✘（1405 变动为 0） |

`adjustCost` 注释里那句「只改台账单价、只写一条 `COST_ADJ` 流水，不动数量」是对的：它的 `cost_amount` 恰好等于台账金额的变动量，回放加它正好还原台账。

`adjustFullyRealized` 抄了同一个流水形状，但语义相反：它的钱**从没进过存货**，是「货已经卖掉了，当初按旧价结转的销售成本少记了」。这笔钱从 6401 借、5002 贷，与 1405 无关。

### 2.2 为什么会写成 `COST_ADJ`

只有一处理由：`effectiveAdjustments` 靠 `COST_ADJ` 流水的 `biz_id` 反查「这条入库流水已经被调过多少」。`adjustFullyRealized` 的调整单 `trans_id` 传了 `null`（`buildEntity(..., BigDecimal.ZERO, null, "ADJUSTED", ...)`），没法从 `inv_cost_adjust` 定位到入库流水，只能借流水当索引表。

**用存货流水当成本台账的索引，是这次口径错的源头。** 它在 `adjustOne` 那条路径上碰巧是安全的（因为流水金额本身有存货含义），在 `adjustFullyRealized` 上就暴露了。

### 2.3 旁证：一处注释已经写错

`ProductionCostSummaryMapper.selectReceiptRevaluation` 的注释说：

> 挂在 `MES_IN` 完工流水上的 `COST_ADJ` —— 凭证是「借 1405 / 贷 5002」，属于 5002 的贷方，必须扣

这句对 `adjustOne` 成立，对 `adjustFullyRealized` **不成立**（它没有 1405 行）。代码按「金额全算 5002 贷方」取数，金额是对的（两类的 5002 方向确实都是贷），但「借 1405」这半句是错的——**口径注释与真实分录不一致的地方，往往就藏着 bug**。

---

## 3. 方案取舍

### A. 删掉这条流水，`effectiveAdjustments` 改从 `inv_cost_adjust` 取数

`adjustFullyRealized` 不再写 `inv_transaction`，改为给 `inv_cost_adjust` 补一列 `inbound_trans_id` 直接定位入库流水。

- 优点：`inv_transaction` 恢复「只记真实存货移动」的纯粹语义，最干净。
- 缺点：`inv_cost_adjust.trans_id` 这一列的历史语义已经乱过一轮（M87 发现它存的是「调整流水自己的 id」，`effectiveAdjustments` 又用 `flowToInbound` 映射回来），再叠一列会让「这列到底指谁」三度纠缠；且四处按 `COST_ADJ` 聚合的成本口径（工单成本、制造费用分摊、差异结转、生产成本汇总）都要从「查流水」改成「查单据」，改动面大、回归面广；审计链上还会丢掉「这一刻发生过一次成本调整」的流水痕迹。
- 判定：**不选**。风险与收益不匹配。

### B. 新增类型 `COST_REALIZED` + 第四桶 `FIN_ONLY`

`adjustFullyRealized` 改写新类型；`TransTypeScope` 加一桶「只出 FI 凭证、不动存货」。

- 优点：**改一处常量就全局生效**。回放的所有出口都走 `SIGNED_AMOUNT`（SQL）或同一段 Java 分支，把 `COST_REALIZED` 判成 0 之后，估值表、明细账、M88 核对、库龄同时正确。单号、金额、审计链全保留。
- 缺点：多一个类型概念；四处按 `COST_ADJ` 取数的成本口径要同批改成「认两个类型」（漏一处就会让反做/重复分配算错）。

### C. 给 `inv_transaction` 加 `affects_stock` 布尔列

- 优点：不引入新类型，语义显式，将来其它「只出 FI 不出物料凭证」的场景有位置放。
- 缺点：**每一处读流水的地方都要加过滤**（现有 SQL 十几条），漏一处就出现「两套口径」；而 `SIGNED_AMOUNT` 这个唯一收敛点反而用不上它（布尔列仍需在表达式里写 CASE）。比 B 更散、更容易漏。

### D. 让凭证贷 1405（把差额当「出库成本少结转」补记）

即：`借 6401 / 贷 1405`，把 1405 里虚挂的钱冲出去。

- 听起来"更符合直觉"，但站不住：1405 台账侧压根没有这笔金额（数量 0），贷了 1405 会让**总账比台账少**，从「回放多 752」变成「总账少 752」，问题只是换了方向。
- 而且 6401 已经在 `adjustFullyRealized` 里借过了（那笔凭证就是借 6401），再贷 1405 等于把同一笔成本算两次。
- 判定：**不选**。

### E. 什么都不做，M88 挂 `fixable=false` 就完了

- 代价：`Σ台账 − Σ回放` 永久差 752，M40 的 `bookedVariance` 永久失真，任何一次「存货对账」都要人工解释这笔钱是什么。工具的价值就是让人不必解释。

### 结论

**选 B。**

---

## 4. 决策

| 编号 | 决策 | 理由 |
|---|---|---|
| **D1** | 新增流水类型 `COST_REALIZED`，中文名「**成本差异结转**」 | 与 `COST_ADJ`（成本重估）区分：前者只进损益，后者动存货 |
| **D2** | `TransTypeScope` 加第四桶 `FIN_ONLY`（只出 FI 凭证、不动存货） | 三桶不够用了。把它塞进 `BOOKED` 会让 `bookedAmount` 虚高；塞进 `UNBOOKED` 会天天报「有 752 没记账」（而它明明有凭证） |
| **D3** | `SIGNED_AMOUNT` 对 `COST_REALIZED` 返回 **0** | 唯一收敛点。改这里，估值表 / 明细账 SQL / M88 核对 / 库龄同时正确 |
| **D4** | `bookedAmount` 与 `unbookedAmount` 都不含它；`selectInvDocAgg`（M57 缺口对账）也不含 | 凭证侧它没有 1405 行，放进来会造出「缺凭证 / 无库存流水」一对假缺口（M57 已踩过同类） |
| **D5** | `adjustFullyRealized` **只换类型名，`trans_id` 保持为 null** | **补 `trans_id` 会双算**（这是本设计自审时推翻的第一版）：`effectiveAdjustments` 对「`trans_id` 非空且 `realized_diff_amount ≠ 0`」的单据会**额外**补加一次，而这条流水的 `cost_amount` 本身已是全额。补了就是「流水一次 + 单据一次」。`adjustOne` 之所以能补，是因为它的流水只记「在库差额」、单据补「已实现差额」，两者不重叠 |
| **D6** | `effectiveAdjustments` 认 `IN ('COST_ADJ','COST_REALIZED')` | 与 D5 配套；不认就会重复重估（把上一轮差额漏掉）。三份副本都要改（见 §6.1 副本警告） |
| **D7** | 四处按 `COST_ADJ` 取数的成本口径同批改成认两个类型：`ProductionCostSummaryMapper.selectReceiptRevaluation(+Before)`、`WorkOrderCostMapper`、`CostVarianceCloseService`、`OverheadService` | 它们的业务含义是「这条入库流水被重估过多少」，两类都要算；漏一处 = 反做/重复分配算错 |
| **D8** | 迁移**只改 `trans_type`，不删行、不改金额** | 保留审计链；`CostAdjustVoucherPoster` 靠 `biz_id` 幂等，改类型不影响已有凭证 |
| **D9** | 迁移判据**双条件**，且迁移前后各跑一次断言 | 单靠 remark 文案太脆（文案改过一次），单靠关联又可能误伤 `adjustOne` 写的 0 金额行 |
| **D10** | 明细账/流水列表**照常列出**该行，金额列显示 0，`direction` 标 `ADJUST`，备注保留原文 | 它是真实的成本事件（有凭证），藏起来反而让人查不到；但结存不能被它推动 |
| **D11** | 5002 口径**不变**（`selectReceiptRevaluation` 继续把它算进 5002 贷方） | 凭证确实贷 5002，口径本来就对，只是类型名要认全 |
| **D12** | 不引入 `affects_stock` 列，不新建表，不新建页面/权限 | 复用「记账范围自检」tab，加第四桶展示 |

---

## 5. 数据模型与口径表

### 5.1 四桶

| 桶 | 含义 | 进结存 | 算「已记账」 | 算「未记账」 | 有 FI 凭证 |
|---|---|---|---|---|---|
| `BOOKED` | 已记账，1405 有对应分录 | ✔ | ✔ | ✘ | ✔ |
| `NEUTRAL` | 中性，成对出现净额恒 0 | ✔（实时抵消） | ✘ | ✘ | ✘ |
| **`FIN_ONLY`** | **只进损益，不动存货** | **✘** | **✘** | **✘** | **✔（不含 1405）** |
| `UNBOOKED` | 应记未记（含未登记类型） | ✔ | ✘ | ✔ | ✘ |

`OPENING_IN` 仍是特例：进结存、不算已记账、不算未记账、单独成列（M54，坑 75）。

> **「自检页显示真实金额」与「不进结存」是两件事**（本设计实施时补的修正）。`SIGNED_AMOUNT` 归零是为了不影响结存；但「记账范围自检」页要回答的是「这一类流水本期实际发生了多少钱」，若也用归零后的表达式，`COST_REALIZED` 会显示 0，自检对它失去可观测性。因此 `InventoryCostMapper` 里拆成两个常量：
>
> - `SCOPE_AMOUNT` —— 未归零（自检页用）；
> - `SIGNED_AMOUNT` = `CASE WHEN trans_type = 'COST_REALIZED' THEN 0 ELSE (SCOPE_AMOUNT) END` —— 进结存的所有地方用。
>
> 由此**恒等式不把 `finOnly` 算进去**：`booked + neutral + unbooked = 本期业务金额`，`finOnly` 单列展示。设计 v1 写的「四桶之和 = 全量」是错的（`finOnly` 不进结存，加进去必然不平）。

### 5.2 类型归属（新增一行）

| 类型 | 中文名 | 桶 |
|---|---|---|
| `COST_ADJ` | 成本重估 | BOOKED |
| **`COST_REALIZED`** | **成本差异结转** | **FIN_ONLY** |
| `PUR_IN` / `PUR_RET` / `SALE_OUT` / `SALE_RET` / `MES_IN` / `MES_OUT` / `CHECK_IN` / `CHECK_OUT` / `OTHER_IN` / `OTHER_OUT` / `SUBCON_OUT` / `SUBCON_IN` / `SUBCON_RET` / `SERIAL_SCRAP` | （既有） | BOOKED |
| `TRANSFER_IN` / `TRANSFER_OUT` + 六个状态转移 | （既有） | NEUTRAL |
| `OPENING_IN` | 期初入库 | 特例 |

### 5.3 新类型的凭证形状（不变，只记一次）

```
借 6401 主营业务成本      已实现差额
  贷 5002 生产成本差异            已实现差额
```

差额为负时借贷互换。**永远没有 1405 行**——这正是它必须 `FIN_ONLY` 的原因。

---

## 6. 改动清单

### 6.1 后端

| 文件 | 改动 |
|---|---|
| `yichen-erp-report/.../support/TransTypeScope.java` | 加 `FIN_ONLY` / `FIN_ONLY_SQL` / `FIN_ONLY_TYPES`；`scopeOf` 认新桶；`LABELS` 加「成本差异结转」 |
| `yichen-erp-report/.../mapper/InventoryCostMapper.java` | 拆成两个常量：`SCOPE_AMOUNT`（未归零，自检页用）+ `SIGNED_AMOUNT = CASE WHEN trans_type='COST_REALIZED' THEN 0 ELSE (SCOPE_AMOUNT) END`（进结存的所有地方用）。`selectTransScope` 改用 `SCOPE_AMOUNT`。**其余 SQL 不用改**：`unbooked_amount` 等列都乘 `SIGNED_AMOUNT`，已是 0；`selectInvDocAgg` 用 `BOOKED_SQL`，新类型天然不在内 |
| `yichen-erp-report/.../service/InventoryCostService.java` | 明细账行：`FIN_ONLY` 类型 `signedAmount = 0`（与 D3 对齐），`direction = ADJUST`；估值 response 的 `note` 文案「口径三分」→「口径四分」 |
| `yichen-erp-report/.../service/TransScopeService.java` | **必改**：`switch (scope)` 目前只有 `BOOKED`/`NEUTRAL`/`default→unbooked` 三支，加 `FIN_ONLY` 后新桶会掉进 `default` 被算成「未记账」→ 显式加一支并累加 `finOnlyAmount` |
| `yichen-erp-report/.../dto/TransScopeResponse.java` | 加 `finOnlyAmount`（第四桶） |
| `yichen-erp-inventory/.../mapper/InvLedgerReconcileMapper.java` | **必改**：它有一份自己的 `SIGNED_AMOUNT` 副本（M88 写的，注释已声明「要与 M40 同口径」）。不改则 M88 核对工具继续把那 752 当差异 |
| `yichen-erp-finance/.../mapper/ImpairmentMapper.java` | **必改**：`selectMaterialStock` 内联了同一份 `CASE WHEN quantity > 0 ...` 表达式（M73 存货跌价准备）。不改则跌价准备的「期末结存成本」虚高 752 |
| `yichen-erp-report/.../mapper/ProductionCostSummaryMapper.java` | 两处 `trans_type = 'COST_ADJ'` → `IN ('COST_ADJ','COST_REALIZED')` |
| `yichen-erp-report/.../mapper/WorkOrderCostMapper.java` | 同上（重估差额汇总） |
| `yichen-erp-inventory/.../service/InvCostAdjustService.java` | `adjustFullyRealized`：`transType = "COST_REALIZED"`（`trans_id` 不动，见 D5）；`effectiveAdjustments` 认两个类型 |
| `yichen-erp-inventory/.../service/CostVarianceCloseService.java` | `effectiveAdjustments` 同款改造（它有一份自己的副本，取自 `COST_ADJ` 流水） |
| `yichen-erp-inventory/.../service/OverheadService.java` | 同上 |

> **`SIGNED_AMOUNT` 有三份副本**（模块依赖方向决定不能直接复用：`TransTypeScope` 在 report，而 inventory/finance 不依赖 report）：
> ① `InventoryCostMapper`（M40 主口径）、② `InvLedgerReconcileMapper`（M88 台账核对）、③ `ImpairmentMapper`（M73 跌价准备）。
> **三处必须同批改**，并加一条「同一笔 `COST_REALIZED` 在三个出口都算 0」的用例（用例 15）。三份里漏一份，就会出现「估值表对了、台账核对还报差」或「跌价准备的成本虚高」这类只在一个页面上看得见的错。

> **副本警告**：`effectiveAdjustments` 这段逻辑在三个类里各有一份（`InvCostAdjustService` / `CostVarianceCloseService` / `OverheadService`）。这是既有的重复，本轮**不合并**（合并要动三处调用约定，风险大于收益），但三处必须同批改，且各有一个用例断言「反做后金额回到原值」。

> **落地时追加的一条（`InvCostAdjustService` 内部两个入口）**：重估有「单批」（`adjustByInbound`）与「工单级」（`adjustByWorkOrder`）两个入口，只有前者判断了「批次在手量 0 → 走 `adjustFullyRealized`」。本轮把这条判断抽成 `onHandOf` 并在 `adjustByWorkOrder` 的循环里补上分流——否则工单级重估遇到「批次已全部发出」会直接抛「该批次当前在手量 0，无法重估成本」，整次重估回滚，M89 的 `COST_REALIZED` 从工单入口永远走不到（新增用例首跑 13 例里 11 例 error 才暴露）。同时把工单级的返回 `newTotal` 从 `currentTotal + bookedDiffTotal` 改成 `currentTotal + diff`（= 目标额），混合场景下才不会返回「小于目标额的重估后总额」。

### 6.2 迁移 V84

```sql
-- V84__cost_realized_flow.sql
-- 只做一件事：把「只进损益」的 COST_ADJ 迁成 COST_REALIZED
UPDATE inv_transaction t SET trans_type = 'COST_REALIZED'
WHERE t.deleted = FALSE
  AND t.trans_type = 'COST_ADJ'
  AND t.quantity = 0
  -- 判据一：文案（只有 adjustFullyRealized 用这句话）
  AND t.remark LIKE '已全部出库批次的重估差额%'
  -- 判据二：能对上一条 trans_id 为空、diff_amount 为 0、realized_diff_amount 等于流水金额的重估单
  --         （两个条件同时成立才迁，单靠文案太脆、单靠金额会误伤 adjustOne 写的 0 金额行）
  AND EXISTS (
    SELECT 1 FROM inv_cost_adjust a
    WHERE a.deleted = FALSE
      AND a.trans_id IS NULL
      AND COALESCE(a.diff_amount, 0) = 0
      AND a.realized_diff_amount = t.cost_amount
      AND a.material_id = t.material_id
      AND a.warehouse_id = t.warehouse_id
      AND COALESCE(NULLIF(TRIM(a.batch_no), ''), 'DEFAULT')
        = COALESCE(NULLIF(TRIM(t.batch_no), ''), 'DEFAULT')
  );

-- 守卫：没迁干净的不能悄悄放过
DO $$
DECLARE left_over INT;
BEGIN
  SELECT COUNT(*) INTO left_over FROM inv_transaction
  WHERE deleted = FALSE AND trans_type = 'COST_ADJ' AND quantity = 0
    AND remark LIKE '已全部出库批次的重估差额%';
  IF left_over > 0 THEN
    RAISE EXCEPTION 'V84: 仍有 % 条只进损益的重估流水未迁移', left_over;
  END IF;
END $$;

COMMENT ON COLUMN inv_transaction.trans_type IS
  '移动类型；COST_ADJ=成本重估(动存货)，COST_REALIZED=成本差异结转(只进损益，不动存货)';
```

**判据已用真机数据预演过**：把上面 `UPDATE` 的 `WHERE` 原样套成 `SELECT COUNT(*)` 跑一遍，**33 / 33 全部命中**（无一漏、无一误伤）。这一步必须在写迁移前做完——判据写错时 `UPDATE` 会静默只改一部分，而 Flyway 照样记 `success`（坑 48）。

**迁移不做的事**：不回写 `inv_cost_adjust.trans_id`（D5 已说明补了会双算）。历史 33 条的 `trans_id` 保持 null，`effectiveAdjustments` 靠新类型的 `biz_id` 认账，与迁移前**金额完全一致**——这一点由用例 8 锁死。

**为什么必须有守卫**：迁移写错时 Flyway 默认记 `success`（坑 48 就是这么静默过去的，四条 INSERT 一条没插还报成功）。守卫让「迁不完」当场 `RAISE EXCEPTION` 中止，而不是等报表对不上再回头查。

**为什么只改类型、其他一律不动**：`adjustFullyRealized` 的调整单金额（`realized_diff_amount`）、凭证（`biz_id` 幂等键）、备注全部保持原样，迁移是**纯粹的分类重命名**。任何一处「顺手修」都会让「修前 → 修后」的数字无法逐分对账（§10.2 那张表就是干这个用的）。

### 6.3 前端

| 文件 | 改动 |
|---|---|
| `yichen-erp-ui/src/api/report.ts` | `TransScopeResponse` 加 `finOnlyAmount`（行级 `TransScopeRow` 不用加，它已有 `scope` 字段） |
| `yichen-erp-ui/src/views/report/InventoryCost.vue` | 「类型」tab：四张合计卡（已记账 / 中性 / **只进损益** / 未记账）+ 自检提示；`scope` 标签字典加 `FIN_ONLY`；移动类型名走接口的 `transTypeName`，无需再写一份 |
| `yichen-erp-ui/src/utils/inventoryTrans.ts` | **唯一移动类型字典**（M56 起已由两处收敛到这里）：加 `COST_REALIZED: '成本差异结转'`。**只改这一处**，明细账/流水页自动跟上 |
| `yichen-erp-ui/src/views/report/ProductionCost.vue` | 修一句错文案：「完工成本重估（挂完工入库流水的 `COST_ADJ`）：借 1405 / 贷 5002」→ 应区分「在库部分借 1405 / 已实现部分借 6401」（§2.3 那半句错的就写在这里） |

> 检查点：`src/utils/inventoryTrans.ts` 是 M56 收敛后的唯一来源，改它即可；**不新增页面、不新增权限码**。

---

## 7. 测试用例表（`CostRealizedFlowTest`，计划 15 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 批次发完后重估 → 落的流水是 `COST_REALIZED` | `trans_type = 'COST_REALIZED'`、`quantity = 0`、`cost_amount = 差额` |
| 2 | 该流水不进结存估值 | 估值表 `amount` 不含它；`totalAmount` 前后不变 |
| 3 | 该流水不算「已记账」也不算「未记账」 | `bookedAmount` / `unbookedAmount` 均不变；`finOnlyAmount` = 差额；自检行的 `scope = FIN_ONLY`（`TransScopeService` 的 `switch` 有显式分支，没掉进 `default`） |
| 4 | 凭证仍是「借 6401 / 贷 5002」且无 1405 行 | 凭证行科目集合 = {6401, 5002}，1405 不出现 |
| 5 | 明细账列出该行但结存金额不变 | 行金额 0、`balanceAmount` 与不含该行的累计一致 |
| 6 | `TransTypeScope.scopeOf("COST_REALIZED") = FIN_ONLY`，且没有中文名缺失 | `labelOf` 非空（坑 39） |
| 7 | 自检页四桶各归各位，且「只进损益」显示**真实金额** | `scopeOf` 四桶分类正确；恒等式仍是 `booked + neutral + unbooked = 本期业务金额`（**不含 finOnly**——它不进结存）；`finOnlyAmount` = 造数金额（`selectTransScope` 用 `SCOPE_AMOUNT`，不是归零后的） |
| 8 | **重复重估不会双算**（D5 的核心守卫） | 批次发完 → 重估到 T1（落 `COST_REALIZED`、`trans_id` 为 null）→ 再重估到 T2：断言第二条流水金额 = **T2 − T1**（不是 T2），且两条 `inv_cost_adjust` 的 `realized_diff_amount` 之和 = T2 − 原金额 |
| 9 | 批次部分发出 → 走 `adjustOne`，流水仍是 `COST_ADJ`，金额 = 在库差额 | `trans_type = 'COST_ADJ'`，估值随台账同步变 |
| 10 | 同一工单两批、一批在手一批已发完 → 两条路径各落各的类型 | 一批 `COST_ADJ`、一批 `COST_REALIZED`，5002 合计 = 两次差额之和 |
| 11 | `ProductionCostSummary` 的 5002 应记额两类都算 | 只有 `COST_REALIZED` 时 `receiptRevaluation` 仍取到该金额（D7/D11） |
| 12 | `CostVarianceClose` 的 `effectiveAdjustments` 认新类型 | 反做结转后金额回到反做前 |
| 13 | `OverheadService` 的 `effectiveAdjustments` 认新类型 | 反分配后金额回到分配前 |
| 14 | M88 核对：只有 `COST_REALIZED` 差异时不报 `AMOUNT_ONLY` | `preview` 行数不含该批次（因为回放已是 0，与台账一致） |
| 15 | **三份 `SIGNED_AMOUNT` 副本口径一致** | 造一笔 `COST_REALIZED`，分别取估值表 `amount`、M88 回放、跌价准备 `costAmount`：三处都不含它（差值都等于造数前的基线） |

> 用例 8/12/13 是「改一处漏一处」的直接守卫；用例 15 是「一份表达式散落三个 mapper」的直接守卫。两者都必须存在——这类错误不会让任何一个单测变红，只会让某个页面上的数字悄悄不对。

---

## 8. 不做清单

1. **不删流水、不删调整单**：审计链完整，`inv_cost_adjust` 的每一张单都要能追到流水。
2. **不合并三处 `effectiveAdjustments` 副本**：重复是既成事实，合并要改三处调用约定，风险大于收益。留到下一次动这块时统一（届时配 SPI）。
3. **不改 5002 的计算口径**：它本来就对（两类都贷 5002），只改类型名认全（D11）。
4. **不做 `affects_stock` 布尔列**（方案 C）。
5. **不改 `adjustCost` 的语义**：`COST_ADJ` 仍然只记「在库差额」，这是正确的。
6. **不动 1405 的凭证**：不给这类差额补「贷 1405」（方案 D 已否）。
7. **不新建页面/菜单/权限码**：挂既有「类型」tab。
8. **不处理剩余 389.70**：那是另一笔（§12），不混在本轮。
9. **不追溯已关账期间**：迁移只改流水类型，不改凭证日期，不影响期间状态。

---

## 9. 已知局限

1. **`COST_REALIZED` 的凭证在 `fin_voucher` 里 `biz_type = 'COST_ADJUST'`**（沿用 `CostAdjustVoucherPoster.BIZ_TYPE`），与 `COST_ADJ` 的凭证同类型。这是有意的：它们都是「成本重估单」的凭证，靠 `biz_id` 区分单据。副作用是「按凭证类型统计成本调整」时两类混在一起——需要时按 `fin_voucher_line` 里有没有 1405 行区分。
2. **四桶之后「三桶之和 = 全量」这个旧口径不再成立**。任何外部脚本/文档里写「三桶」的地方都要改成四桶，本轮只改代码与本文档，历史设计文档（M56）不动（它是历史记录）。
3. **`effectiveAdjustments` 仍靠流水做索引**（只换了类型名）。真正的解耦（方案 A）留到将来，代价已在本文件 §3 说明。
4. **迁移只处理文案匹配到的历史行**。若历史上有手工改过 remark 的行，第 3 步守卫会报错中止——这是**期望行为**（宁可停下来人看，也不静默漏迁）。
5. **`switch (scope)` 的 `default` 分支是静默陷阱**：加第四桶时若只改 `TransTypeScope` 不改 `TransScopeService`，新桶会掉进 `unbooked`，报表说「有 752 未记账」，而它明明有凭证。这类「用 `default` 兜底枚举」的写法在加枚举值时会静默走错分支，比编译错误更难发现——本轮已把它列为必改项（§6.1）和用例 3 的断言。

---

## 10. 验收要点

### 10.1 单元/集成（Testcontainers + 真实 PG18）

`CostRealizedFlowTest` 15 例全绿；回归 `CostAdjustTest`(15)、`ProductionCostSummaryTest`(17)、`ProductionVarianceCloseTest`(18)、`OverheadAllocationTest`(18)、`InventoryCostLedgerTest`、`VoucherGapTest`、`TransScopeTest`、`LedgerReconcileTest`(16)、`ReceiptCostSplitTest`(19)、`ImpairmentTest`（存货跌价准备）。

### 10.2 真机（预期数字，修前 → 修后）

| 指标 | 修前 | 预期修后 |
|---|---|---|
| `inv_transaction` 中 `COST_ADJ` 且 remark 匹配的条数 | 33 | **0** |
| `COST_REALIZED` 条数 | 0 | **33**（= 迁移时点匹配到的条数） |
| `COST_REALIZED` 金额合计 | — | **752.1369** |
| 台账 `Σ(qty+qc+blocked)×cost_price` | 74,852.4817 | 74,852.4817（不变） |
| 回放 `ΣSIGNED_AMOUNT` | 75,604.6210 | **74,852.4841** |
| 台账 − 回放 | −752.1393 | **−0.0024**（容差内） |
| 总账 1405+1403 | 74,462.7841 | 74,462.7841（不变） |
| `fin_voucher` 张数 / 1405 借方净额 | （验收时先取修前值） | **逐分不变** |

> 最后一行是硬约束：本轮**不出凭证、不改凭证**。若真机上 `fin_voucher` 有变化，说明改错了地方，立即回滚。

### 10.3 浏览器回归

`e2e/m89-cost-realized.mjs`，约 18 项：

1. 「存货成本 → 类型」tab 出现第四张卡「只进损益」；
2. 该卡金额 = 752.1369（真机）；
3. 四桶之和 + 期初 = 全量（页面自检提示为绿）；
4. 明细账按 `MAT-001 / 主仓库 / M16A-B002` 查，能看到「成本差异结转」行、金额 0.0000、逐行 `balanceAmount` 不被它推动；
5. 「台账核对」tab（M88）的差异行数从 5 降到 **0**（那 5 个已发完批次不再有差异）；
6. 「类型」tab 里 `COST_REALIZED` 行的中文名显示「成本差异结转」，不是原始码。

### 10.4 文档同步

`docs/progress-log.md` 记 M89；`AGENTS.md` 补三条坑：

1. **「只出 FI 凭证、不动存货」的业务不要写存货流水**；非写不可时必须单独成桶，且 `SIGNED_AMOUNT` 要返回 0——否则估值表、明细账、台账核对三处会同时把它算成「存货增加」，而凭证里根本没有 1405 行，三本账永远差这一截（真机 752.1369）。
2. **`SIGNED_AMOUNT` 与 `effectiveAdjustments` 都是「多份副本」结构**：前者三份（`InventoryCostMapper` / `InvLedgerReconcileMapper` / `ImpairmentMapper`），后者三份（`InvCostAdjustService` / `CostVarianceCloseService` / `OverheadService`）。改一处必须 grep 全仓，并靠用例 12/13/15 兜住。另记：`adjustFullyRealized` 这类「流水记全额、单据记同额」的组合，**给单据补 `trans_id` 会双算**（流水一次 + 单据一次）；`adjustOne` 能补是因为流水只记在库差额。
3. **`switch (枚举字符串)` 用 `default` 兜底时，新增枚举值会静默走错分支**：加第四桶时 `TransScopeService` 的 `default -> unbooked` 会把「只进损益」算成「未记账」。加枚举值前先 grep 所有 `switch` 与 `default`。

---

## 11. 迁移与发布顺序

1. **先迁数据、再发代码？还是同批？** → **同批，且数据迁移在同一个 Flyway 版本里**。理由：若只迁数据不发代码，`effectiveAdjustments` 只认 `COST_ADJ`，会漏掉这 33 条 → 重复重估算错（坑 47 的同类：白名单与补账必须同批）。若只发代码不迁数据，老数据继续污染回放，报表看不出改善。
2. 单批上线后立即跑 §10.2 的六个数字，任一不符就回滚（Flyway 回滚 = 反向 UPDATE + 重新打包）。
3. 发布后 24 小时内若 MES 侧有新的「已发完批次重估」，落的就是 `COST_REALIZED`，可直接在真机验证。

---

## 12. 后续（不在本轮）

| 候选 | 金额 | 说明 |
|---|---|---|
| **M90 回放 vs 总账 389.70** | 389.7000 | 台账=回放之后剩下的唯一差。优先查：① 凭证 `status = 'VOID'` 但库存未回滚（M57 真机记录过 7 张 514.5）；② 期初凭证与 `OPENING_IN` 的对齐；③ 手工改过凭证 |
| MES 完工流水料/工/费分项缺失 | 4,806.92 | `RECEIPT_UNSPLIT`，M86 之后仍有一批历史流水未拆 |
| 5002 残额 −866.4684 | — | M87 结转后仍为负，与 389.70 相关但不等，需先看清 5002 的借贷构成 |
