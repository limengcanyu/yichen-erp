# M88 库存台账核对与修复（三本账对账）

> 状态：设计稿 v2（待用户确认后进入迁移/开发）
> 前置：M87 生产成本差异期末结转（已交付，CI `51882661669` success）
> 对标：SAP `MB5L` 库存余额表 + `MI07` 差异过账、Oracle `INV → Reconciliation`、用友「库存与存货对账」、金蝶「存货核算 → 对账」、Odoo `Stock Valuation Layers`

## 0. v2 相对 v1 的修正（先说清楚改了什么）

v1 把「金额差」设计成「改台账 + 出一张凭证（差额进 5002）」。自审时否掉了，因为**会重复记账**：

- 凭证的唯一来源是 `inv_transaction`。记账类流水（`BOOKED_TRANS_TYPES`：采购入库 / 销售出库 / 成本重估 / 生产领料完工 / 盘点修正 / 退货）**每一笔都已经产生了凭证**，所以在「全部流水都已记账」的前提下 `Σ回放金额` 与 1405 余额本来就该一致（真机差 1,656.3369 的原因就是有一批流水没记账，见 Q10）。
- `inv_stock` 是这套流水的**物化缓存**（为了查询快、为了锁数量），不是第二本账。台账金额与回放金额不等，说明**台账这一侧多出来的部分从来没有进过总账**（造数、历史 `adjustCost` 改台账而流水与凭证没跟上）。
- 此时按「差额出凭证」去补，等于给一笔**从未记账的金额**记一笔账；而 1405 那侧本来就已经按流水记过了 → 1405 被改两次，账立刻多出一截。

**v2 定案：本组件只纠正台账，不出任何凭证、不碰总账、不改流水。** 理由是「凭证以流水为准、台账向流水看齐」。真机那 100 件多出来的台账数量没有对应的流水金额支撑（金额差 +1,000.0206），抹掉它不需要也不应该动总账。

由此带来的简化：不需要财务权限、不需要期间校验、不会一次出 500 张凭证、不需要凭证反做——反做只是把台账的值写回去。

## 1. 问题

### 1.1 真机三本账互不相等（2026-12-26 实测，yichen_erp）

| 口径 | 金额 | 说明 |
|---|---|---|
| 台账 `inv_stock` | **75,852.5021** | `Σ(quantity+qc_qty+blocked_qty) × cost_price`；52 行、41 行有在手量 |
| 流水回放 `inv_transaction` | **75,604.6210** | `Σ SIGNED_AMOUNT`（入正出负） |
| 总账 `fin_voucher_line` 1405 | **73,948.2841** | 借方 81,260.3777 − 贷方 7,312.0936 |

两两之差：台账 − 回放 = **247.8811**、台账 − 总账 = **1,904.2180**、回放 − 总账 = **1,656.3369**。

这三个差**没有单一原因**，手工 SQL 也拼不出完整归因——这本身就是需求：**系统里没有任何地方能说清「哪一行、差多少、为什么」**。

### 1.2 一行「数字没有流水支撑」的库存（本组件解决的第一个具体病例）

`MAT-001 标准纸箱` 在仓库 `2132785395342073858` 的 `DEFAULT` 批次上（`inv_stock.id = 2199900000000000011`）：

- `inv_stock`：`quantity = 116`、`qc_qty = 0`、`blocked_qty = 0`、`cost_price = 18.5839` → 台账金额 **2,155.7324**
- 同键 `inv_transaction`（未删除）**有 83 条**，净额 `SUM(quantity) = 16` 件、回放金额 **1,155.7118**
- 差：**数量 +100 件、金额 +1,000.0206**
- 旁证：`created_time == updated_time`（这行台账从建库起**从未被任何业务改过**，而业务流水有 83 条）

**它不是"孤儿行"**（同键有 83 条流水），而是「台账数字与流水净额不符」——且方向是台账偏高。这类走 §4 的 `BOTH`（拆成 `QTY_ONLY` + `AMOUNT_ONLY` 两行分别审、分别修）。

**修复后单价会跳到 72.2320，这是正确结果、不是 bug**：116 件里只有 16 件有金额支撑，把金额按真实数量摊回来，单价必然是 1155.7118 / 16。页面上要在该行给出这句提示，否则用户会以为算错了。若业务上认为「单价应该在 18~22」，那说明**流水侧缺了入库金额**（那是补流水/补凭证的事），本组件只负责让台账不再是一份没有流水支撑的数字。

**一个反直觉的事实**：单这一行就 +1,000.0206，而全库「台账 − 回放」只有 +247.8811 —— 说明别处还有**反向**差异（台账偏低）。这正是「必须按行拆开看」的理由：只看合计会被正负相抵掩盖。设计阶段不手工推断分解，交给本组件的清单输出。

### 1.3 它对 M87 的直接影响（为什么必须先做 M88）

M87 的 `CostVarianceCloseService` 分摊时走 `adjustByInbound`，内部 `qty = adjustQty.min(totalQty)`：`totalQty` 取**台账在手量**、`adjustQty` 取**入库流水量**；`diff = (新单价 − 原单价) × qty`，`newStockAmount = 台账金额 + diff`。台账量与流水量不一，`diff` 就与「本该摊的金额」脱钩——真机实测 **分摊额 −866.4684 对凭证净额 −1821.5976，差 −955.1292**，被 M87 的 D16 守卫拒绝。

**结论**：M87 结不平的根因不在 M87 的算法，在台账本身不一致。M88 把台账修到与流水一致后，M87 才能结平；反过来 M88 也必须用 M87 的结转做终验。

## 2. 现状核实（动手前先确认，避免重复造）

| 已有能力 | 位置 | 能做什么 | 缺什么 |
|---|---|---|---|
| 结存回放 | `InventoryCostService.valuation()` + `InventoryCostMapper.selectValuation`（M40） | 按 (material, warehouse, batch) 给出**流水回放**的数量/金额（`amount` / `booked_amount` / `opening_amount`） | 只读、不比对台账、不做行级分类、不能修 |
| 成本明细账 | `InventoryCostService.costLedger()` | 单物料逐笔流水 + 结存 | 只到单物料，不跨全库核对 |
| 记账范围自检 | `InventoryCostMapper.selectTransScope`（M56） | 按 `trans_type` 聚合流量 | 是**类型口径**检查，不是**行级**核对 |
| 库存修正 | `InventoryService` + `StockAdjustVoucherPort`（M42） | 有单据驱动地改数量并记账 | 没有「按差异清单批量纠正台账」的入口（本组件也**不用**它的记账能力，见 §0） |
| 成本重估 | `InvCostAdjustService.adjustByInbound`（M21/M59-B/M87） | 按入库流水改目标金额 | 前提是「台账与流水一致」——正是本组件要修的东西 |
| 存货跌价准备 | M73 `1471` | 存货减值 | 与「账实不符」是两件事 |

**结论**：回放能力已存在且被 M40 真机验证过（口径见 AGENTS 坑 40/41/47/75），本组件**不重写回放**，只加三件事：① 与台账逐行比对并分类；② 差异清单可视化；③ 按清单纠正台账并留痕可反做。

## 3. 方案取舍

| 方案 | 做法 | 结论 |
|---|---|---|
| A. 只出核对报表 | 复用 `selectValuation` 与台账对比，输出差异清单 | **否决为终态**：只能看不能说清就完了，M87 照样卡死；但它必须是第一步 |
| B. 全库一键重写台账 | 按回放值直接重写所有 `quantity` / `cost_price` | **否决**：一次改 52 行无法复核；且「回放口径」有已知差（M40 坑 41、M56 白名单），拿它当唯一真理会改坏 |
| C. 核对清单 + 勾选行纠正 + 整单可反做 | 先生成核对单（预演），人看清单确认后执行；每行记录改前值 | **采用** |
| D. 「差额出凭证」式的修复（v1 方案） | 改台账 + 按差额记 1405/5002 或 1405/6602 | **否决**：重复记账，见 §0 |
| E. 直接手工改库 | DBA 跑 SQL | **否决**：无留痕、违反「业务只走服务」 |

采用 C 的另一个理由：**核对单本身就是交付物**——即使一行都不修，用户也第一次能在系统里看到「三本账差在哪几行、各差多少」。

## 4. 口径（D1–D16，另含 D2b / D5b 两条补充，共 18 条）

| 编号 | 决策 | 理由 |
|---|---|---|
| D1 | 行键 = `(material_id, warehouse_id, batch_no)`，两侧都**显式归一化** `COALESCE(NULLIF(TRIM(batch_no),''),'DEFAULT')`。**注意**：`selectValuation` 是裸 `GROUP BY t.batch_no`（不做归一化），真机当前 0 条空/空白 batch，两者结果恰好相同；本组件仍显式归一化做防御——将来若有 `batch_no = NULL` 的流水，裸分组会自成一组并与台账的 `'DEFAULT'` 行错位 | 台账列 `batch_no` 默认值就是 `'DEFAULT'`，归一化后两边键一致；同时避免「NULL 自成一组」静默丢差异 |
| D2 | **回放数量逐状态算**：`UNRESTRICTED`（含 `stock_status IS NULL`）↔ 台账 `quantity`、`QC` ↔ 台账 `qc_qty`、`BLOCKED` ↔ 台账 `blocked_qty`——与 `selectValuation` 的 `qty / qc_qty / blocked_qty` 三列**一一对应**；**总量** = 三者之和。台账另有 `locked_qty`（订单预占，是 `quantity` 的**子集**、不是额外物理量）与 `safety_qty`（安全库存，非实际量），两者**都不进核对** | 只比总量会漏掉「状态错位」：`quantity` 多 5、`blocked_qty` 少 5，总量相等却把冻结货当可发货（真机当前 `qc_qty>0` 1 行、`blocked_qty>0` 1 行，说明状态转移确实在用）。逐状态比才看得出 |
| D2b | 状态转移（`UN_TO_QC` / `QC_TO_UN` 等）在流水里是**一对 ±N**，求和恒 0，所以「逐状态比」与「总量比」是同一套流水的两个视角，不矛盾 | M56 的核心教训：分状态看流量，别只看总量 |
| D3 | **回放金额** = `SUM(SIGNED_AMOUNT)`（`quantity>0` 取正、`<0` 取负、`=0` 取原值）；**台账金额** = 台账数量 × `cost_price` | 与 M40 估值、M42 补账同口径，不新造第二份符号约定（坑 39/44） |
| D4 | **总账金额** = 1403 + 1405 借方净额（`status=POSTED`、未删除凭证），**只展示、不参与修复** | 存货从 M53 起是一组科目，只认 1405 会让 1403 静默漏掉（坑 66） |
| D5 | **分类六种**：① `QTY_ONLY` 总量不等、金额相等、且 `qc_qty`/`blocked_qty` 与回放一致；② `AMOUNT_ONLY` 总量相等、分状态一致、金额不等；③ `BOTH` 总量与金额都不等（拆两行）；④ `STATUS_MISMATCH` **分状态不等**（如 `quantity` 多 5 / `blocked_qty` 少 5，总量可能相等也可能不等）；⑤ `ORPHAN_STOCK` 台账有行、同键流水**一条都没有**；⑥ `MISSING_STOCK` 流水有、台账无行。**落库只有五种**：`BOTH` 按 D6 拆行，表里永不出现 `BOTH` | 分类决定「怎么修」；落库类型决定「修的动作」 |
| D5b | **判定优先级（自上而下，命中即停）**：`MISSING_STOCK` → `ORPHAN_STOCK` → `STATUS_MISMATCH` → `BOTH` → `QTY_ONLY` / `AMOUNT_ONLY`。`STATUS_MISMATCH` 与 `ORPHAN_STOCK` 与 `MISSING_STOCK` 都**只报告不修**（`fixable=false`） | **`STATUS_MISMATCH` 必须优先于 `BOTH`**：状态错位时「改 quantity」本身就没意义（该改的是 `blocked_qty` 或补状态转移流水），归到 `BOTH` 会让它被当成可修行误改。`BOTH` 的成立前提也是「`qc/blocked` 已一致」，否则 `AMOUNT_ONLY` 的单价公式会用错基数 |
| D6 | `BOTH` 落库时**拆成两行**（一行 `QTY_ONLY`、一行 `AMOUNT_ONLY`，同 material/warehouse/batch），各带自己的 `fixable`；**执行时同一键内必须先 `QTY_ONLY` 后 `AMOUNT_ONLY`** | 数量差与金额差的经济含义不同，拆开才能分别审、分别修；顺序不能反——`AMOUNT_ONLY` 的单价 = 回放金额 / **修完后的**台账数量，先改价再改量会把单价算在旧数量上（真机那行：先改量 116→16 再算价才得 72.2320；反过来 1155.7118 / 116 = 9.9630，单价被摊薄到零头，金额又对不上） |
| D7 | **修复只动 `inv_stock`，不出凭证、不动 `1405`、不改 `inv_transaction`** | 见 §0：凭证的唯一来源是流水，台账是缓存；给「从未记账的台账差额」补凭证 = 重复记账 |
| D8 | **`ORPHAN_STOCK` 只报告不修**（`fixable=false`）。要清掉这种行，走 M42 的手工库存修正（有单据、有留痕、有凭证） | 「同键一条流水都没有却有库存」意味着要么台账行是造数、要么写流水与写台账不在同一事务（历史事故）。归零动作本身简单，但**「该不该归零」是真业务判断**，本组件不做；真机当前**没有**这类行（§1.2 那行有 83 条流水，属 `BOTH`） |
| D9 | **`QTY_ONLY` 修复 = 只改 `quantity`**：`quantity = 回放的 UNRESTRICTED 数量`。此类行已由 D5b 保证 `qc_qty` / `blocked_qty` 与回放一致，所以「= 回放 UN 数量」与「= 回放总量 − qc − blocked」**两式等价**，不会出现改完总量还差一截（qc/blocked 不一致的行已被归入 `STATUS_MISMATCH` 不修）。`qc_qty` / `blocked_qty` 一动不动。**两道守卫**：① 新值 `< 0` → 拒绝 `SKIPPED`；② 新值 `< locked_qty` → 拒绝 `SKIPPED`、`remark` 写「改后数量 3 小于已锁定 5，会让可发量变负，请先释放锁定」 | 质检/冻结有独立业务来源（状态转移），台账差异一律由 `quantity` 承担；守卫①在正常判定下不会触发（UN 回放恒 ≥ 0），保留作并发防御；守卫②必要——`locked_qty` 是 `quantity` 的子集（`quantity − locked_qty` 即可发量，见 `InventoryService`），改小到低于它会让销售端可发量变负 |
| D10 | **`AMOUNT_ONLY` 修复 = `cost_price = 回放金额 / 台账数量`（4 位）**；台账数量为 0 → 跳过（`SKIPPED`）；算出的单价 **< 0** → 也 `SKIPPED`（`remark` 写明「回放金额为负，先查该批次是否出库多于入库」，置负单价会让后续 `adjustCost` / 结存估值全线出错） | 单价是派生物，数量为 0 或为负都无意义；这类行靠 M73 跌价准备、M42 修正或人工查流水处理 |
| D11 | **`MISSING_STOCK` 只报告不修**（`fixable=false`） | 补建台账行要凭空定数量与单价，且补出来的行没有 `created_time` 语义；这类多半是「流水写了、台账事务没提交」的历史事故，必须人先查业务事实 |
| D12 | **预演与执行同一个方法**，只由一个 `dryRun` 参数决定写不写 | M87 §9 Q6 的教训：各写一遍必然对不上 |
| D13 | 幂等 + 乐观校验：一次核对一张头单；执行前逐行比对 `inv_stock.updated_time` 与核对单里存的 `stock_updated_time`，变了就**拒绝该行**并提示刷新 | 「读出来 → 人看 → 点执行」可能隔了几分钟，期间业务可能改过同一行 |
| D14 | 反做 = 按行把 `quantity` / `cost_price` 写回 `old_qty` / `old_price`；已在此之后又被业务改过的行拒绝 | 反做不是删行、不是删流水 |
| D15 | 修复后**逐行复算**，要求该行差异归零（|差| < 0.01），任一行不归零则整单事务回滚 | 修复动作必须能自证（M87 D16 同思想） |
| D16 | **不碰「回放 vs 总账」的差**（有流水没记账），只并列展示 | 那属于 M56 记账范围自检 / M41-M42 补账的领域，本组件越界去调 1405 会把两类问题混在一起 |

**修复前后三个数字怎么变（必须写进页面说明）**：

| 量 | 修复前 | 修复后 |
|---|---|---|
| `Σ台账` | 75,852.5021 | **= Σ回放** |
| `Σ回放` | 75,604.6210 | 不变（不动流水） |
| 1405 余额 | 73,948.2841 | **不变**（不出凭证） |
| `Σ台账 − 1405` | 1,904.2180 | 变成 `Σ回放 − 1405` = **1,656.3369** |
| `Σ回放 − 1405` | 1,656.3369 | **不变**（这才是本组件不负责的那块） |

也就是说：修复会让「台账 vs 总账」的差**变小**（因为去掉了台账虚高），但**不会**让它归零——剩下那 1,656.3369 是「有流水没记账 / 记错科目」，要另走补账。

## 5. 数据模型（V83）

```sql
-- 核对单头
inv_ledger_reconcile
  id / tenant_id / doc_no(唯一, RC{yyyyMM}-NNN) / version / 审计字段 / deleted
  as_of             核对的数据截止 = 执行时刻（不接受历史时点，见 Q6）
  total_stock_amount / total_replay_amount / total_gl_amount   三个合计
  diff_stock_replay / diff_replay_gl / diff_stock_gl           两两差异
  line_count / fixable_count / unfixable_count       总行数 / 可修 / 不可修（后三类合计，明细按 diff_type 分组）
  status            PREVIEW / APPLIED / REVERSED
  remark

-- 核对行
inv_ledger_reconcile_line
  id / tenant_id / reconcile_id / version / 审计字段 / deleted
  material_id / material_code / material_name
  warehouse_id / warehouse_name / batch_no
  stock_qty / replay_qty / qty_diff
  stock_price / stock_amount / replay_amount / amount_diff
  diff_type         QTY_ONLY / AMOUNT_ONLY / STATUS_MISMATCH / ORPHAN_STOCK / MISSING_STOCK   （无 BOTH，按 D6 拆行）
  fixable           BOOLEAN
  status            PENDING / FIXED / SKIPPED
  stock_updated_time                         修复前的 inv_stock.updated_time（D13 乐观校验）
  old_qty / new_qty / old_price / new_price  改前改后（反做依据）
  remark
```

索引：`uk_inv_ledger_reconcile_doc_no`、`idx_..._reconcile(reconcile_id)`、`idx_..._material(material_id)`。

**不建**「差异常驻表」：差异是某一时刻的比对结果，落成常驻表就要维护时效；核对单本身已经是快照（`as_of` + `status`）。

**不建** 权限、菜单、路由：复用 `inv:stock:adjust` 与 `views/report/InventoryCost.vue`（避开坑 48/49）。

## 6. 接口

`@RequestMapping("/api/v1/inventory/ledger-reconcile")`，守卫 `@PreAuthorize("hasAuthority('inv:stock:adjust')")`。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/preview` | 生成核对单（落 `PREVIEW` 头 + 行），返回三合计、两两差异、差异行清单、可修行数 |
| GET | `?reconcileId=` | 查核对单详情（刷新页面仍能看到同一份清单） |
| POST | `/{id}/apply` | 执行纠正（只处理 `fixable=true` 且被选中的行；不传 `lineIds` 默认全选） |
| POST | `/{id}/rollback` | 反做 |
| GET | `/latest` | 最近一次 `APPLIED` 单（首屏显示「上次纠正于 X 时」，含差异归零情况） |

DTO：`LedgerReconcileView` / `LedgerReconcileLineView` / `ApplyRequest{lineIds}`。

## 7. 前端

挂在 `views/report/InventoryCost.vue`（存货成本页，路由 `/report/inventory-cost`）——**不新建菜单、不新建页面**。该页已有两个主 tab（`valuation` 结存估值、`ledger` 成本明细账，`el-tabs v-model="activeTab"` + `onTabChange`），**新增第三个 tab**：`label="台账核对" name="reconcile"`，API 从 `@/api/report` 导入（与现有 `valuationReport` / `costLedgerReport` 同一文件）。

tab 内容：

1. 三个合计卡片（台账 / 回放 / 总账 1405+1403）+ 两两差异（非 0 红色），旁边一句说明：**「台账向流水看齐；本 tab 只改台账，不动总账也不出凭证，所以『回放 vs 总账』的差要另走补账」**
2. 「开始核对」→ 差异清单表：物料 / 仓库 / 批次 / 台账量 / 回放量 / 量差 / 台账单价 / 台账金额 / 回放金额 / 金额差 / 差异类型 / 能否修
3. 勾选 + 「纠正选中行」→ 确认框写明「将改写 N 行台账（数量 X 行、单价 Y 行），不产生凭证、不动总账；可整单反做」
4. 已纠正时显示「反做」+ 上次纠正时间 + 纠正后复算的差异
5. **三类不可修行**（`MISSING_STOCK` / `ORPHAN_STOCK` / `STATUS_MISMATCH`）灰色 + 「需人工核查」标签、勾选框禁用，并在 `remark` 列直接给出原因（如「blocked 台账 5 / 回放 0，状态错位」）
6. `onTabChange` 里按 tab 懒加载（与现有 `activeTab.value = 'ledger'` 那套一致，不在 `onMounted` 里一次拉全部）

## 8. 测试计划（`LedgerReconcileTest`，预计 15 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | `threeBooksBalancedNoDiff` | 干净库：三合计相等、差异行 0 |
| 2 | `orphanStockDetectedNotFixed` | 造一条同键零流水的台账行 → `ORPHAN_STOCK`、**`fixable=false`**、执行时被跳过、台账不变（D8） |
| 3 | `statusMismatchReportedNotFixed` | 台账 `quantity=5, qc=0, blocked=5` / 回放 `UN=10, QC=0, BL=0`（总量都 10、金额相等）→ `STATUS_MISMATCH`、`fixable=false`、台账不变（D5④） |
| 4 | `qtyOnlyFixAlignsQuantityAndLockGuard` | ① 台账 10 / 回放 8（`qc`、`blocked` 均 0）→ `QTY_ONLY`，纠正后台账 8、**1405 不变**；② 另一行 `quantity=10, locked_qty=9` / 回放 8 → 拒绝、`SKIPPED`、台账不变、`remark` 点名「已锁定 9」（D9 守卫②） |
| 5 | `qtyFixTouchesOnlyQuantity` | 台账 `quantity=6, qc=2, blocked=2`（合计 10）/ 回放 `UN=8, QC=2, BL=2` → `QTY_ONLY`，纠正后 `quantity=8`、`qc=2`、`blocked=2`（D9：只动 quantity） |
| 6 | `amountOnlyFixRecomputesPrice` | 台账金额 100 / 回放 120、数量 10 → 单价 12.0000、金额 120、**1405 不变** |
| 7 | `amountFixSkipsZeroQtyAndNegativePrice` | ① 台账数量 0 但 `cost_price` 有值 → `SKIPPED`，不除零、不抛异常；② 回放金额为负（出库多于入库）→ `SKIPPED`、不写负单价、`remark` 指向该批次流水（D10） |
| 8 | `bothSplitIntoTwoLines` | `qc`/`blocked` 均 0 的前提下，总量与金额都不等 → 清单里是**两行**（`QTY_ONLY` + `AMOUNT_ONLY`）；执行时先改量再改价，两行都 `FIXED` |
| 9 | `missingStockReportedNotFixed` | 流水有、台账无 → `MISSING_STOCK`、`fixable=false`、执行时被跳过 |
| 10 | `previewDoesNotWrite` | 预演后：台账不变、头单 `PREVIEW`、无任何凭证新增（`fin_voucher` 行数不变） |
| 11 | `applyRecomputesToZero` | 执行后逐行复算差异 < 0.01，头单 `APPLIED` |
| 12 | `applyRejectsStaleRow` | 预演后改 `inv_stock.updated_time` → 该行被拒（`10005`）并提示刷新，整单回滚 |
| 13 | `rollbackRestores` | 反做后台账 `quantity` / `cost_price` 精确复原、头单 `REVERSED`、流水条数不变 |
| 14 | `voucherCountUnchanged` | **锁死 §0 的结论**：整轮「核对 → 纠正」前后 `fin_voucher` / `fin_voucher_line` 行数与 1405 余额完全不变 |
| 15 | `varianceCloseUnblockedAfterFix` | **终验**：造「台账量 ≠ 流水量」的完工批次 → M87 结转的 D16 守卫报「分摊额与凭证实际净额不一致」（真机 `−866.4684` vs `−1821.5976` 同款）→ 跑本组件纠正 → 结转通过、5002 归零 |

第 14 例是「不许重复记账」的守卫，第 15 例是本组件的存在理由，两例必写。

## 9. 自审（先自己挑刺）

**Q1：为什么只修台账、不出凭证？这不是「账外动手」吗？**
恰恰相反。系统里凭证的唯一来源是流水，1405 的余额一直是「已记账流水的合计」；`inv_stock` 是为了查询与锁量而物化的缓存。缓存错了要修缓存，不该去动账。给缓存差额补一笔凭证，等于把同一笔业务记两遍（v1 的错误）。用例 14 专门锁这一点。

**Q2：那台账数量改了、实物没变，不就成了新的账实不符？**
「台账 ≠ 流水」本身就是台账错了的证据：流水是业务动作的事实记录（每一笔都有单号、有凭证），台账是它的聚合。流水说 16 件就是业务做过 16 件的手续；台账写 116 是造数。纠正台账是**回归事实**，不是制造新差异。

**Q3：那真机那 100 件实物真的有吗？**
不知道，也不需要本组件判断。若实物确实有 100 件，那是「业务没做入库手续」——补入库单（采购入库 / 期初 / 盘点单），那会正常产生流水与凭证。本组件只负责让台账不再是一份**没有流水支撑**的数字。

**Q4：`ORPHAN_STOCK` 为什么不修？**
判定条件是「同键 `inv_transaction` **一条记录都没有**」——只要曾入过库就必然有流水（`writeTransaction` 与库存更新在同一事务）。所以这种行要么是造数、要么是历史事故，**「该不该归零」是真业务判断**。系统只负责准确报告，清它走 M42 手工库存修正（有单据、有凭证、有留痕）。真机当前没有这类行——§1.2 那行看着像孤儿，实际有 83 条流水。

**Q5：`BOTH` 为什么拆两行？**
数量差与金额差含义不同，拆开才能分别审、分别修、分别跳过（D6）。合成一行会让「只想改量」的人被迫连带改价。

**Q6：`as_of` 为什么不让选历史时点？**
`inv_stock` 只有当前值，没有历史版本。历史时点的「台账值」根本不存在，硬算只能用回放值代替——那就是自己跟自己比。核对永远是「此刻台账 vs 此刻流水回放」，页面写清这句。

**Q7：既然不出凭证，还需要期间校验吗？**
不需要，也不该有。本组件不写任何 `fin_*`。这也是 v2 比 v1 简单得多的原因：没有关账校验、没有凭证日期、没有凭证反做。

**Q8：会不会和 M42 库存修正重复？**
不重复，且**刻意不复用它的记账出口**。M42 是「有单据驱动的实物盘盈盘亏」（要记账，对方 6602）；本组件是「台账与流水不一致」（不记账）。两者的判定依据不同：M42 依据**盘点结果**，本组件依据**流水回放**。

**Q9：真机那 100 件修完，M87 就能结平吗？**
不一定。那行（`BOTH`，+1,000.0206）只是**已确认的一处**；「台账 − 回放」合计只有 247.8811 却含这一处 +1,000.0206，说明还有反向差异。全部 `fixable` 行纠正后 `Σ台账 = Σ回放`，M87 的 `adjustByInbound` 前提（台账量 = 入库流水量）才恢复。**验收必须真机实测，不许推断。**

**Q10：剩下 1,656.3369（回放 vs 总账）怎么办？**
不在本组件范围（D16）。它是「有流水没记账」，对应 M56 记账范围自检 + M41/M42 补账接口。本组件把这块差**准确暴露**出来（并列展示 + 不参与修复），已经是进步——以前它和「台账虚高」混在 1,904.2180 里，谁也分不清。

**Q11：`AMOUNT_ONLY` 里「台账数量为 0」为什么跳过而不是清单价？**
数量为 0 的台账行，单价对金额没有贡献（金额 = 0 × 单价 = 0），清不清都不影响任何报表；而清掉会丢掉反查线索。skip + 说明即可。

**Q12：本组件会不会让 `Σ台账` 与「1405」越修差越大？**
不会。修复只让台账向回放看齐，`Σ台账 − 1405` 从 1,904.2180 缩小到 1,656.3369（= `Σ回放 − 1405`）。用例 14 同时断言 1405 不变。

## 10. 这次不做

1. 不做「按回放值全量重写台账」而不给人看（方案 B，已否决）
2. 不修「回放 vs 总账」的差（D16 / Q10）
3. 不出任何凭证、不碰 `fin_*`、不做期间校验（§0）
4. 不做定时自动核对、不做关账时自动纠正
5. 不做历史时点核对（Q6）
6. 不给 `MISSING_STOCK` 自动补行、不给 `ORPHAN_STOCK` 自动归零、不给 `STATUS_MISMATCH` 自动改状态（D5b / D8 / D11）
7. 不改 `adjustByInbound` 的既有语义（AGENTS 坑 165）
8. 不新增权限码、菜单、路由
9. 不做批次合并/拆分、不追调拨过的批次（M87 §11 已知局限）
10. 不碰 MES 侧代码

## 11. 已知局限（必须在真机量出来）

1. **只做行级，不做科目级**：1403 与 1405 之间记串科目，本组件看不到（按 1403+1405 合计对账）。
2. **回放口径自身有既有差**：M40 坑 41、M56 白名单、M54 期初口径。这些差会被算成「金额差」并被纠正成回放值——所以真机首跑**必须先看清单再决定修哪些行**，不能盲点「全修」。
3. **`inv_transaction.balance_qty` 不可用**：该列有三种语义（M40 §1），核对一律重算、不读它。
4. **纠正本身不产生流水**：所以「纠正后的台账」与「流水回放」相等是靠写死值实现的；若之后有业务再动这一行，`adjustCost` 等仍按各自口径累加，长期可能需要再核对一次。这是「缓存型字段」的固有代价，不是缺陷。
5. **`Σ台账 = Σ回放` 不代表账实相符**：只代表「台账不再是没有流水支撑的数字」。实物与账的差要靠盘点（M42），成本口径的差要靠 M86 订正与 M87 结转，有流水没记账要靠补账（M56）。
6. **纠正不产生流水，所以成本明细账看不到它**：`costLedger` 读的是 `inv_transaction`，而本组件只改 `inv_stock`。留痕全部在核对单（`old_qty` / `new_qty` / `old_price` / `new_price` / `as_of` / `doc_no` + 审计字段）。**不能靠「补一条 `COST_ADJ` 流水」来留痕**——`COST_ADJ` 在 `BOOKED_TRANS_TYPES` 里，补它会让「已记账金额」凭空多出一笔（而凭证没有），直接破坏 M40 的对账恒等式（坑 40/47）。若将来要让明细账也可见，需要另立「不参与回放的台账调整记录」概念，本次不做。

## 12. 改动清单（预告，实施时以实际为准）

| 层 | 文件 | 说明 |
|---|---|---|
| 迁移 | `V83__ledger_reconcile.sql` | 两张表 + doc_no 唯一 + 3 个索引；**不写死权限 id、不新增权限码** |
| inventory | `entity/InvLedgerReconcile.java`、`InvLedgerReconcileLine.java` | 新实体 |
| inventory | `mapper/InvLedgerReconcileMapper.java`、`InvLedgerReconcileLineMapper.java` | 新 mapper。核对查询**自己写一份**回放 SQL（`SIGNED_AMOUNT` 口径照 `InventoryCostMapper` 抄成注解里的常量，类注释注明「与 M40 的 `selectValuation` 必须同步维护」），不跨 mapper 引 XML 片段——两个 mapper 各自可独立测试，改一边不会静默影响另一边 |
| inventory | `service/LedgerReconcileService.java` | `preview` / `view` / `apply` / `rollback` / `latest`；比对、分类、纠正、复算 |
| inventory | `controller/LedgerReconcileController.java` | 五个接口，守卫 `inv:stock:adjust` |
| inventory | `dto/LedgerReconcileView.java`、`LedgerReconcileLineView.java`、`ApplyRequest.java` | 新 DTO |
| ui | `views/report/InventoryCost.vue` | 新增第三个 tab「台账核对」（`name="reconcile"`），不新建页面/菜单 |
| ui | `api/report.ts` | 五个方法 + `LedgerReconcileView` / `LedgerReconcileLineView` 两个 interface（与现有 `valuationReport` 同文件） |
| 测试 | `LedgerReconcileTest`（15 例）+ 回归 7 类 | §8 |
| 回归 | `e2e/m88-ledger-reconcile.mjs` | 核对 → 改一行 → 复算归零 → 反做复原；断言「凭证数不变」 |
| 文档 | 本文、`progress-log.md`、`AGENTS.md`、`e2e/README.md` | |

**common / finance 模块零改动**（v2 不记账，这是相对 v1 最大的收缩）。

## 13. 验收要点

- **测试库**：15 例全绿，其中用例 14（凭证数不变）与用例 15（修完 M87 能结平）必过
- **真机**：核对单能列出 `MAT-001 / 仓库 2132785395342073858 / DEFAULT` 这组，拆成两行——`QTY_ONLY`（台账 116 vs 回放 16，差 +100）与 `AMOUNT_ONLY`（差 +1,000.0206）；纠正后该组两行差异都归零、单价 72.2320、数量 16
- **真机**：全部 `fixable` 行纠正后，`Σ台账 = Σ回放`**只在「无不可修行」时成立**（见 §14：真机有 5 行不可修，修完仍差 −752.1393）；`fin_voucher` / `fin_voucher_line` 行数与 1405 余额**逐分不变**
- **真机**：随后 M87 结转能否通过 D16 守卫，取决于上面那条是否成立——真机**不能**（见 §14.3），M87 归零需先解决「已发完批次的成本尾差」
- **浏览器**：`/report/inventory-cost` 的「台账核对」tab 完整走一遍，0 控制台错误
- **回归**：`CostAdjustTest` / `ReceiptCostSplitTest` / `OverheadAllocationTest` / `ProductionVarianceCloseTest` / `StockOpeningTest` / `StockAdjustTest` / `BalanceSheetTest` 必须绿
- **不许**：把「回放 − 总账」的差在本次纠正里抹平（用例 14 锁死）

## 14. 真机实测（2026-12-26，实施后回填）

### 14.1 核对单 `RC202612-001`：7 行差异、可修 2 行

| 项 | 台账 | 回放 | 总账 1405 |
|---|---|---|---|
| 金额 | 75,852.5021 | 75,604.6210 | 73,948.2841 |

差异 247.8811（台账 − 回放）、1,656.3369（回放 − 总账）、1,904.2180（台账 − 总账）。7 行差异：

- **`MAT-001 / DEFAULT`**：拆成 **`QTY_ONLY`（台账 116 件 vs 回放 16 件）** 与 **`AMOUNT_ONLY`（台账 2,155.7324 vs 回放 1,155.7118）** 两行，**可修**，单价改后 72.2320 —— 与 §1.2 的预测完全一致（设计里写 72.2320、实际 72.2320）。
- **5 个「已发完批次」**（`M16A-B002` / `M16B-B001` / `M16C-LATE` / `M16C-EARLY` / `M16B-B002`）：台账数量 **0**、单价 6~10、金额 0；回放净额 0、金额 68.3761 / 170.9402×4。合计 **751.5969**。全部走 D10 的 `rTotal.signum() == 0` 分支 → `fixable = false`，备注「回放金额 X 但数量为 0，先查该批次流水是否只有出库」。

### 14.2 纠正与反做（两条路径都真机验证过）

- `apply`：两行一起纠正，`quantity` 116 → 16、`cost_price` 18.5839 → 72.2320；`afterLineCount` 7 → **5**、`afterDiffStockReplay` 247.8811 → **−752.1393**。
- `rollback`：台账回到 116 / 18.5839，两行 `SKIPPED`、单 `REVERSED`，差异回到 247.8811 / 7 行 —— **完全复原**。
- 再跑一次 `preview` + `apply`（`RC202612-002`）把数据落定；`fin_voucher` 张数与 1405 借方净额全程不变。

### 14.3 §13 两条「期望」在真机不成立，原因是设计没覆盖的第三类

纠正可修行只把台账拉回「可修的那部分」；剩 5 行「已发完批次」台账侧**没有承载金额的载体**（数量为 0），改台账改不动。因此：

- `Σ台账 − Σ回放` 从 **+247.8811** 变成 **−752.1393**（不是 0）——数字变小是「收窄了可修的那部分」，符号翻转是因为剩下的差异方向相反。
- M87 的 D16 守卫要求「Σ台账 = Σ回放」，**这台库仍然结不平**（5002 停在 −866.4684）。这 5 行的本质是「入库成本没全部转出」（出库时用的是移动平均价，与该批实际入库价不同），正确处理是**成本差异结转**（M87 的 5002 摊回）或**已发完批次的尾差处理**，都在 M88 范围之外。

结论：**M88 是「让台账回到流水口径」的核对工具，不是「让 M87 结平」的前置开关**。§13 那条「终验」写得太乐观，已改为条件式。后续里程碑建议：`M89 已发完批次的成本尾差处理`（把 5 个批次合计 751.5969 的尾差按业务事实结转，而不是改台账）。
