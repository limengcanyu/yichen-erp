# M42 盘点盈亏与手工库存修正记账 — 设计文档

> 版本：v1（2026-12-21）
> 前置：M40 存货成本明细账（`docs/inventory-cost-ledger-design.md`）、M41 生产领料/完工记账（`docs/production-cost-voucher-design.md`）

## 1. 为什么做

M41 交付后，存货对账只剩最后一块没进总账：

```
估值报表真机（2026-12-21）：
  totalAmount      66,205.2956
  bookedAmount     62,947.2956   ← 采购入库 / 销售出库 / 成本重估 / MES 完工 / MES 领料
  unbookedAmount    3,258.0000   ← 就是本文档要解决的问题
  1405 余额        62,051.0956
  bookedVariance      −896.20    ← 真正的对账差异（与盘点无关）
```

`3,258.00` 的构成（真机 7 笔流水，逐笔核对过）：

| trans_type | 笔数 | 金额 | 业务来源 |
|---|---|---|---|
| `CHECK_IN` | 2 | +2,085.00 | 盘点盘盈（`CK20261205-003` +105、`CK20261216-001` +1,980） |
| `CHECK_OUT` | 1 | −42.00 | 盘点盘亏（`CK20261205-004`） |
| `OTHER_IN` | 2 | +1,320.00 | 手工库存修正（增） |
| `OTHER_OUT` | 2 | −105.00 | 手工库存修正（减） |
| `TRANSFER_IN/OUT` | 12 | ±169.50 | 调拨（成对，合计 0） |
| `QC_TO_UN` 等六个 | 28 | 0 | 状态转移（成对，合计 0） |

合计 `2,085 − 42 + 1,320 − 105 = 3,258.00` ✓ 与报表 `unbookedAmount` 完全一致。调拨与状态转移**金额自平**，不影响总额。

不做的后果（与 M41 同一性质，只是更小）：

1. **盘盈的货进了 1405 账面，账上却没有 1405** —— 存货账面比总账多 3,258，任何一个财务看资产负债表与存货台账对比都会问「多出来的 3,258 是什么」。
2. **盘盈盘亏没有进损益** —— 盘盈 2,042 净额本该冲减管理费用，现在既没冲减也没体现，管理费用虚高、利润被低估。
3. **手工修正完全无痕** —— `MANUAL_ADJUST` 连 `biz_no` 都没有（`biz_id`/`biz_no` 都是 null），谁改的、为什么改、改了多少钱，除了流水本身什么都查不到。

## 2. 对标

| 系统 | 盘点差异处理 | 科目路径 |
|---|---|---|
| SAP | `MI01` 建盘点凭证 → `MI04` 录入 → `MI07` 差异过账；差异自动过账到 `OBYC` 配置的差异科目 | **一步进损益**（`BSX` 库存科目 ↔ 差异科目），无中间科目 |
| Oracle EBS | `Physical Inventory` → Adjustments → `Inventory Adjustment` 事务 | 一步进「Adjustment Account」（可配置，默认费用类） |
| 用友 / 金蝶 | 盘盈盘亏单（`其他入库单`/`其他出库单`）→ 存货核算生成凭证进 `1901 待处理财产损溢` → 核销单再转 `6602 管理费用` / `6711 营业外支出` | **两段式**（先挂待处理，再核销） |
| Odoo | `stock.quant` 盘点调整 | 一步进「Inventory Adjustment」对手科目（默认费用） |

**本系统选一步进损益**，理由：

1. SAP / Oracle / Odoo 三家（也是本系统主要对标对象）都是一步进损益，两段式是国产软件为「待处理财产损溢需经审批核销」这一财务流程做的延伸；
2. 两段式的前提是**有核销单据与核销审批流**，本系统没有这张单据；只做第一段（挂 1901 不核销）会让 1901 永远挂着余额，比不做更糟；
3. 中小企业盘点差异的成因绝大多数是「收发错、记账漏、自然损耗」，准则允许直接计入管理费用。

**升级路径**：将来要做两段式，只需把 `StockAdjustVoucherPoster` 的对方科目从 `6602` 换成 `1901`，再加一张「待处理财产损溢核销单」把它转到 `6602/6711`；流水、幂等键、补账接口都不用动。

## 3. 范围

### 3.1 做

| 业务 | trans_type | biz_type（流水） | 幂等键 | 分录 |
|---|---|---|---|---|
| 盘点盘盈 | `CHECK_IN` | `INV_CHECK` | 盘点单 id | 借 1405 / 贷 6602 |
| 盘点盘亏 | `CHECK_OUT` | `INV_CHECK` | 盘点单 id | 借 6602 / 贷 1405 |
| 手工修正（增） | `OTHER_IN` | `MANUAL_ADJUST` | 流水 id | 借 1405 / 贷 6602 |
| 手工修正（减） | `OTHER_OUT` | `MANUAL_ADJUST` | 流水 id | 借 6602 / 贷 1405 |

- 记账时机：**业务动作同事务**（盘点审核 `InvCheckService.markApproved`、手工修正 `InventoryController.adjust`）；
- 历史流水补账：`POST /api/v1/finance/stock-adjust/backfill`（权限复用 `fin:period`，与 M41 一致）；
- M40 报表白名单加上述 4 个类型，`unbookedAmount` 归 0。

### 3.2 不做（明确）

- **调拨（`TRANSFER_IN/OUT`）与状态转移（六个 `*_TO_*`）不记账**：金额成对自平（真机 ±169.5 合计 0），记了只是多出一堆金额相同、方向相反的凭证，对总账零贡献。它们留在白名单外，但**也不会让 `unbookedAmount` 变正**，因为合计恒为 0；
- **待处理财产损溢 `1901` 两段式**（见 §2 升级路径）；
- **盘亏的责任认定与赔偿**（其他应收款 1221 分摊）—— 需要人员/部门主数据与责任判定流程，不做；
- **手工修正改成正式单据**（`inv_adjust` 表 + 单号 + 审批）：本文档只解决「记账」，`MANUAL_ADJUST` 无单号这件事**在 §6 C6 里如实记录为已知缺口**；
- **按物料类别配置不同对方科目**（SAP 的 `OBYC` 多科目映射）：中小企业一套 6602 够用；
- **盘点差异的税前扣除/税会差异**。

## 4. 会计口径

### 4.1 科目

| 科目 | 用途 | 现状 |
|---|---|---|
| `1405 库存商品` | 存货 | 已有 |
| `6602 管理费用` | 盘点盈亏与库存修正的对方科目 | 已有（M39 折旧在用） |

不新增科目，不加迁移里的科目种子。`1901 待处理财产损溢` **刻意不建**。

### 4.2 分录

盘盈（`quantity > 0`）：

```
借  1405 库存商品      金额
    贷  6602 管理费用      金额
```

盘亏（`quantity < 0`）：

```
借  6602 管理费用      金额
    贷  1405 库存商品      金额
```

**同一张盘点单内既有盘盈又有盘亏时按净额出一条凭证**：一条 1405（净盈则借、净亏则贷）+ 一条 6602（反方向）。净额为 0 时不生成凭证、不占幂等键（C3）。

净额合并的理由：`FinanceService.post` 允许同一科目多行，但同一张盘点单的 1405 借贷两行在账页上无信息量（同一仓库、同一天、同一张单），净额更易读；而损益侧两条都进 6602，净额不丢信息。

### 4.3 与 M41 的科目分工

| 业务 | 借方 | 贷方 | 为什么 |
|---|---|---|---|
| 生产领料 | 5001 生产成本 | 1405 | 材料投入在制品 |
| 生产完工 | 1405 | 5001 | 在制品转成品 |
| 盘点盘盈 | 1405 | 6602 | 存货多了，冲减管理费用（准则口径：盘盈冲减管理费用） |
| 盘点盘亏 | 6602 | 1405 | 存货少了，计入管理费用（定额内损耗） |
| 库存修正增 | 1405 | 6602 | 同盘盈 |
| 库存修正减 | 6602 | 1405 | 同盘亏 |
| 成本重估 | 1405 / 6401 | 6401 / 5002 | 单价变动，差额进成本或差异 |

**盘亏一律进 6602，不分摊到 6711 营业外支出**：非正常损失（火灾、被盗、管理不善造成的毁损）由 M20 生产报废单与将来的「存货报废单」处理，盘点差异按定额内损耗定性。这条规则要写进页面提示，否则财务会问「为什么盘亏不进营业外支出」。

## 5. 实现

### 5.1 依赖方向

与 M41 同一模式：

```
yichen-erp-common/.../spi/StockAdjustVoucherPort.java   接口 + record StockAdjustVoucher
yichen-erp-finance/.../service/StockAdjustVoucherPoster.java   实现（1405 ↔ 6602）
yichen-erp-inventory（InvCheckService / InventoryController）
        注入 ObjectProvider<StockAdjustVoucherPort>，finance 未装则跳过（不 500）
```

`inventory` 不能反向依赖 `finance`，所以端口放 `common.spi`。

**刻意不与 M41 的 `ProductionVoucherPort` 合并**：两个 poster 的科目不同（5001 vs 6602）、演化方向不同（生产将来要拆人工与制造费用，盘点是固定科目）。共用一个 record 会让「label 是完工入库还是盘盈」这种语义混进同一个类型里。重复的是约 30 行拼分录的代码，换来的是两个业务的科目口径互不牵连。

### 5.2 端口契约

```java
public interface StockAdjustVoucherPort {
    void post(StockAdjustVoucher v);
}

/** @param increase true=存货增加（盘盈/修正增）；false=存货减少 */
public record StockAdjustVoucher(
        String bizType,        // INV_CHECK / MANUAL_ADJUST
        Long bizId,            // 盘点单 id / 流水 id
        String bizNo,          // CK20261216-001 / null
        LocalDate voucherDate,
        BigDecimal amount,     // 恒为正数
        boolean increase,
        String label) {}       // 盘盈 / 盘亏 / 库存修正增 / 库存修正减
```

**`amount` 恒为正数 + `increase` 布尔**，是 M41 坑 44 的直接产物：任何「带符号净额 + poster 内部再判方向」的组合都会翻两次。方向只由 `increase` 决定。

### 5.3 幂等键

| 业务 | bizType | bizId | 说明 |
|---|---|---|---|
| 盘点 | `INV_CHECK` | `inv_check.id` | 一张盘点单一张凭证（同单多行按净额合并） |
| 手工修正 | `MANUAL_ADJUST` | `inv_transaction.id` | 一笔修正一张凭证 |

**手工修正为什么用流水 id**：`InventoryController.adjust` 的流水 `biz_id`/`biz_no` 都是 null（见 §1），拿不到业务单据。一笔手工修正恰好写一条流水（`increase`/`decrease` 各一条），流水 id 是唯一且稳定的，天然满足「一笔一张凭证」。

**实现前提**：`InventoryService.increase/decrease/adjustQty` 现在返回 `BigDecimal`（结存数量 / 单价），拿不到流水 id。需要新增三个返回流水的方法：

```java
public InvTransaction increaseTx(...)   // 与 increase 同参数，返回插入的流水
public InvTransaction decreaseTx(...)
public InvTransaction adjustQtyTx(...)
```

原方法改为委托 `xxxTx(...)` 并保持返回语义不变（`increase` 仍返回结存数量、`decrease` 仍返回结存数量、`adjustQty` 仍返回原值）——**不改任何既有调用方的行为**。

### 5.4 调用位置

| 入口 | 位置 | 时机 |
|---|---|---|
| 盘点审核 | `InvCheckService.markApproved(id)` 循环结束、`check.setStatus("APPROVED")` 之前 | 与台账修正同事务 |
| 手工修正 | `InventoryController.adjust(req)` 调完 `increase/decrease` 之后 | 同事务（controller 方法加 `@Transactional`） |

盘点按**净额**聚合：循环里累加 `signedAmount += diff > 0 ? |amount| : -|amount|`，循环结束按净额符号决定 `increase`。逐行记账会产生 N 张凭证（一张盘点单 20 行就是 20 张），账页无法阅读。

### 5.5 金额为 0

`amount.signum() == 0` 时**不生成凭证、不占幂等键**（M41 C5 同款）：

- 盘点：账实相符的行本来就不写流水；同单净额为 0 时整单不记账；
- 手工修正：`price` 缺失（物料无成本价）时金额为 0，库存照常变动。

补账时 0 金额单独计 `skippedZeroAmount`（M41 坑 45）。

### 5.6 会计期间

与既有业务一致：`voucherDate = LocalDate.now()`，`FinanceService.post` 的关账守卫会拦（`30004`），异常向上抛 → 整单回滚（盘点单仍 `DRAFT`、流水 0 条）。

### 5.7 历史流水补账

`POST /api/v1/finance/stock-adjust/backfill`，权限复用 `fin:period`：

- 盘点：`WHERE biz_type='INV_CHECK' AND biz_id IS NOT NULL GROUP BY biz_id`，金额 `SUM(CASE WHEN quantity>0 THEN cost_amount ELSE -cost_amount END)`；
- 手工修正：`WHERE biz_type='MANUAL_ADJUST' AND biz_id IS NULL GROUP BY id`（每笔一行）；
- 凭证日期取 `MIN(COALESCE(trans_time, created_time))::date`（回填到业务发生日，不是补账日）；
- 单条失败不影响其余；已关账期间计 `skippedPeriodClosed`，**不自动反关账**（M37/M41 同款）；
- 复用 M41 的 `BackfillResult`（含 `skippedZeroAmount`），不新建 DTO。

## 6. 口径（改代码前必须逐条过）

| 编号 | 口径 | 违反后果 |
|---|---|---|
| C1 | **盘盈贷 6602、盘亏借 6602**，一步进损益，不建 1901 | 建 1901 不核销 → 1901 永挂余额，比不做更糟 |
| C2 | **同一盘点单按净额出一条凭证** | 逐行记账 → 一张 20 行盘点单 20 张凭证 |
| C3 | **金额 0 不生成凭证、不占幂等键** | 生成 0 金额凭证被 `post` 拒；占用幂等键后补账永远补不上 |
| C4 | **调拨与状态转移不记账** | 记了只是成对反向凭证，对总账零贡献（合计恒 0） |
| C5 | **白名单加 `CHECK_IN/CHECK_OUT/OTHER_IN/OTHER_OUT`** | 白名单漏加 → 补了账反而变成「不平」（坑 40） |
| C6 | **手工修正用流水 id 当 bizId**（`MANUAL_ADJUST` 无单据） | 用别的键会撞幂等，或重复记账 |
| C7 | **`amount` 恒正 + `increase` 布尔** | 与 M41 坑 44 同款：方向翻两次 |
| C8 | **记账与台账修正同事务** | 记账失败但库存已改 → 又回到「账实不符」 |
| C9 | **补账用 `abs()` + 方向布尔**，不能传净额 | 同 C7 |
| C10 | **验收判据：`unbookedAmount → 0`，`bookedVariance` 仍 −896.2** | 变了说明取数口径错 |

## 7. 自审

| 问题 | 结论 |
|---|---|
| Q1 盘盈为什么不进「营业外收入」？ | 准则口径：存货盘盈**冲减管理费用**，不进营业外收入（营业外收入是非日常活动利得）。SAP/Oracle 的差异科目也默认费用类。 |
| Q2 盘亏为什么不进「营业外支出」？ | 定额内损耗进管理费用；非正常损失（火灾/被盗/管理不善）进营业外支出，但那是「存货报废」业务（M20 生产报废已有），不是盘点差异。见 §4.3 末段。 |
| Q3 同一盘点单既盈又亏，净额合并会不会丢失信息？ | 不会。明细在 `inv_check_item`（`diff_qty` 逐行），账页在 `inv_transaction`（逐行流水）。凭证只看「这张单对 1405 和 6602 的净影响」，合并是正确的会计表达。 |
| Q4 盘点单审核后又作废/重开怎么办？ | 盘点单没有「反审核」，只有 `delete`（仅 `DRAFT`）。已审核单不能删 → 凭证不会悬空。若将来加反审核，必须同时冲销凭证（M39 坑 34 同类问题）。 |
| Q5 一张盘点单跨多个仓库怎么办？ | 现在 `InvCheck` 是单仓库（`check.getWarehouseId()`），不存在跨仓。将来支持多仓时必须改为「按仓库各出一张凭证」。 |
| Q6 手工修正用流水 id 做幂等键，流水被逻辑删除后重跑补账会重复吗？ | 不会。`biz_id` 仍指向同一个流水 id，`uk_fin_voucher_biz` 拦住。但**流水被删而凭证仍在**（库存流水无删除入口，`inv_transaction` 只有 `deleted` 逻辑位）→ 概率为 0，不做守卫。 |
| Q7 补账会不会把已经记账的又记一遍？ | 不会，`post` 靠 `(biz_type, biz_id)` 幂等，重复调返回 `existed`。 |
| Q8 6602 的 `category` 是 EXPENSE，盘点净盈会让它出现贷方余额，利润表怎么显示？ | 利润表按「本期借贷净额」取，`amount` 会是负数（费用减少），年结时随损益一起结平。这正是盘盈冲减费用的正确表达，不需要特判。 |
| Q9 期末结转损益（M33）会不会漏掉 6602 的贷方余额？ | 不会。M33 结转的是 `category IN (INCOME, EXPENSE)` 的**累计余额**，贷方余额结转时借 6602，正确处理。 |
| Q10 盘点差异金额按哪个价算？ | `inv_check_item.price`（盘点时快照的单价），流水 `cost_amount = |diff| × price`。补账取流水已存的 `cost_amount`，不重算——**重算会让补出来的金额与流水对不上**。 |
| Q11 补账接口和 M41 的 `/finance/production/backfill` 要不要合并成一个？ | 不合并。两个接口的筛选条件（`trans_type` 集合、`biz_id` 是否为空）不同，合并后参数会变成「传业务类型」，反而更难用。共用 `BackfillResult` 已足够。 |
| Q12 前端要不要做盘点单/修正页的「凭证号」列？ | 不做。盘点列表已有 8 列，加列会挤出可视区（坑 38/43）；凭证号在凭证列表按 `biz_type=INV_CHECK` + 单号能查到。**只在存货成本页把文案从「盘点盈亏、手工库存修正只改库存」改成「已全部记账」**。 |
| Q13 `unbookedAmount` 归 0 之后，存货成本页的「未进总账」提示条会怎样？ | 提示条是 `v-if="unbookedAmount !== 0"`，自动消失。但 `variance`（全口径）仍等于 `bookedVariance`（−896.2），「账面不平」提示条仍在——这是对的，那 896.2 是采购/销售/重估的历史差，与本里程碑无关。 |
| Q14 关账期间做盘点会怎样？ | `post` 抛 `30004` → 整个 `markApproved` 回滚：盘点单仍 `DRAFT`、`inv_transaction` 0 条、库存未改。测试要锁死这条。 |
| Q15 盘点单审核通过但没有差异（账实相符）会生成凭证吗？ | 不会。所有行 `diff_qty = 0` → 循环里 `continue` → 净额 0 → C3 跳过。 |

## 8. 前端

只改 `yichen-erp-ui/src/views/report/InventoryCost.vue` 一处文案：

- 「未进总账」提示条的描述从「盘点盈亏、手工库存修正目前只改库存不改 1405……生产领料 / 完工入库自 M41 起已记账」改为「**采购入库、销售出库、成本重估、生产领料/完工、盘点盈亏与库存修正均已记账**；调拨与状态转移金额成对自平，不需要凭证」。
- 提示条的 `v-if` 不动（`unbookedAmount !== 0`），真机归 0 后自然不显示——**因此这段文案在真机上暂时看不见**，它的作用是「将来又有新业务类型未记账时」能说清当前口径。
- 为了让 M42 的成果在页面上**可见**，另加一处常显文案：「已记账 / 未记账」卡片的副标题由「未进总账 ¥ X」改为「未进总账 ¥ X（全部已记账）」，X 为 0 时带上括号说明（真机截图 `docs/images/m42-valuation.png`）。

盘点页与手工修正页不加任何字段（Q12）。

## 9. 交付记录

### 9.1 改动文件

| 类型 | 文件 | 说明 |
|------|------|------|
| 新增 | `yichen-erp-common/.../spi/StockAdjustVoucherPort.java` | 接口 + record `StockAdjustVoucher(bizType, bizId, bizNo, voucherDate, amount, increase, label)`，**amount 恒正，方向只由 increase 决定** |
| 新增 | `yichen-erp-finance/.../service/StockAdjustVoucherPoster.java` | 一步进损益：增 借 1405 贷 6602，减反向；金额 0 直接 return；关账抛 `30004` |
| 新增 | `yichen-erp-finance/.../mapper/StockAdjustBackfillMapper.java` | 两段 UNION ALL：盘点按 `biz_id` 聚合、手工修正按流水 `id` 聚合 |
| 新增 | `yichen-erp-finance/.../service/StockAdjustBackfillService.java` | 逐条提交，`existed / posted / skippedZeroAmount / skippedPeriodClosed / failed` 分开计 |
| 新增 | `yichen-erp-finance/.../controller/StockAdjustVoucherController.java` | `POST /api/v1/finance/stock-adjust/backfill`，权限 `fin:period` |
| 改 | `yichen-erp-inventory/.../service/InventoryService.java` | `writeTransaction` 两个重载返回 `InvTransaction`（原来是 id）；`increase/decrease/adjustQty` 抽出 `doXxx` + `XxxOutcome`，新增 `increaseTx / decreaseTx / adjustQtyTx`；原方法签名与返回语义不变 |
| 改 | `yichen-erp-inventory/.../controller/InventoryController.java` | `adjust` 加 `@Transactional`，改用 `increaseTx/decreaseTx` 取流水，新增 `postManualAdjustVoucher` |
| 改 | `yichen-erp-inventory/.../service/InvCheckService.java` | `markApproved` 用 `adjustQtyTx` 取流水、按 `quantity` 符号累加**单据净额**，循环后 `postCheckVoucher`（净额 0 跳过） |
| 改 | `yichen-erp-report/.../mapper/InventoryCostMapper.java` | `BOOKED_TRANS_TYPES` 加 `CHECK_IN / CHECK_OUT / OTHER_IN / OTHER_OUT`，注释改为「六类记账 + 调拨/转移不记」 |
| 改 | `yichen-erp-report/.../service/InventoryCostService.java` | `OTHER_IN / OTHER_OUT` 中文名由「其他入库/其他出库」改为「库存修正增/减」（这两个类型目前只由手工修正写入） |
| 改 | `yichen-erp-ui/src/views/report/InventoryCost.vue` | 提示条文案改口径 + 「未进总账」常显「（全部已记账）」 |
| 新增 | `yichen-erp-admin/src/test/java/com/yichen/StockAdjustVoucherTest.java` | 15 例 |
| 改 | `yichen-erp-admin/src/test/java/com/yichen/InventoryCostLedgerTest.java` | 2 例的「非白名单」造数类型由 `CHECK_IN` 换成 `TRANSFER_IN` |
| 归档 | `docs/images/m42-valuation.png`、`m42-ledger.png`、`m42-check.png` | 浏览器回归截图 |

无 DDL 变更（M42 不动表结构，V50 仍是最后一个迁移）。

### 9.2 真机验收（2026-12-21）

**第一步：只改白名单、不补账 → 报表反而更不平（实证坑 40）**

| 指标 | M41 结束时 | M42 白名单扩容后（补账前） | 补账后 |
|------|-----------|--------------------------|--------|
| totalAmount | 66,205.2956 | 66,205.2956 | 66,205.2956 |
| bookedAmount | 62,947.2956 | **66,205.2956** | 66,205.2956 |
| unbookedAmount | 3,258.0000 | **0.0000** | 0.0000 |
| glAmount | 62,051.0956 | 62,051.0956 | **65,309.0956** |
| bookedVariance | −896.2000 | **−4,154.2000** | **−896.2000** |

差额 3,258.0000 恰好等于原先的 `unbookedAmount`：这 7 笔流水被算进「已记账」，而 1405 没多一分钱。
**铁律**：给某类业务补记账时，白名单与补账必须同批上线，顺序是「先补账、再改白名单」或「同一发布里先跑补账」。

**第二步：补账 7 张**

`POST /finance/stock-adjust/backfill` → `total 7 / posted 7 / existed 0 / skippedZeroAmount 0 / skippedPeriodClosed 0 / failed 0`。

| 凭证 | 类型 | 金额 | 凭证日期 | 方向 |
|------|------|------|---------|------|
| PZ20261221-141 | INV_CHECK | 105.0000 | 2026-12-05 | 借 1405 / 贷 6602 |
| PZ20261221-142 | INV_CHECK | 42.0000 | 2026-12-05 | 借 6602 / 贷 1405 |
| PZ20261221-143 | MANUAL_ADJUST | 52.5000 | 2026-12-05 | 借 6602 / 贷 1405 |
| PZ20261221-144 | MANUAL_ADJUST | 1,050.0000 | 2026-12-05 | 借 1405 / 贷 6602 |
| PZ20261221-145 | MANUAL_ADJUST | 52.5000 | 2026-12-14 | 借 6602 / 贷 1405 |
| PZ20261221-146 | INV_CHECK | 1,980.0000 | 2026-12-16 | 借 1405 / 贷 6602 |
| PZ20261221-147 | MANUAL_ADJUST | 270.0000 | 2026-12-16 | 借 1405 / 贷 6602 |

凭证日期全部落在**业务发生日**（12-05 / 12-14 / 12-16），不是补账日 12-21 ✓。

**第三步：线上端到端（不经过补账）**

先反年结、反关账 2026-12（12 月原本已关账），再造数：

1. 盘点单 `CK20261221-001`（MES 原料仓）：MAT-001 账 113 → 实盘 116（+3 @13.2787 = +39.8361）、MAT-002 账 150 → 实盘 148（−2 @6.2 = −12.4000），**净额 +27.4361**
   → 审核后生成 **1 张**凭证 `PZ20261221-148`：借 1405 27.4361 / 贷 6602 27.4361（净额合并生效，没有拆成两张）
2. 手工修正增 MAT-002 +2 @6.2 → `PZ20261221-149`：借 1405 12.4000 / 贷 6602 12.4000，`biz_no` 为空（手工修正无单号，如实记录）
3. 手工修正减 MAT-001 −1 → `PZ20261221-150`：借 6602 13.2787 / 贷 1405 13.2787

**第四步：重新关账 / 结转 / 年结**

- 关账 2026-12：164 张凭证，借贷各 89,087.0253（原 154 张 / 85,481.9105；新增 10 张 = 7 补账 + 3 线上）
- 反结转旧凭证 `PZ20261221-139` → 重结转 `PZ20261221-151`：借方合计 12,328.7648（6 行）
  - 6602 从「贷 975.0000」变「借 2,309.5574」：本期盘盈冲减费用 3,444.8361、盘亏与修正减 160.2787，净贷 3,284.5574 − 原贷 975 = 借 2,309.5574 ✓
- 年结 `PZ20261221-152`：7,109.6470（= 4103 结转额）

**第五步：报表**

- 资产负债表：资产 **82,738.1530** = 负债 89,847.8 + 权益 **−7,109.6470**，`diff 0`、`balanced true`、`unmapped []`
- 结存估值终值：`totalQty 759.00 / totalAmount 66,231.8530 / bookedAmount 66,231.8530 / unbookedAmount 0.00 / glAmount 65,335.6530 / bookedVariance −896.2000`
- `unbookedAmount` 归 0 ✓，`bookedVariance` 在补账与三笔线上业务前后**纹丝不动**（−896.2）✓ —— 这就是 M42 的验收判据

### 9.3 三个真问题

1. **补账 SQL 的 `HAVING SUM(...) <> 0` 让 `skippedZeroAmount` 变成死代码**：第一版 mapper 两段都带 `HAVING`，净额为 0 的单元（物料无成本价）在 SQL 层就被滤掉，`StockAdjustBackfillService` 里那段计数永远走不到。测试 `backfillSkipsZeroAmount` 断言 `skippedZeroAmount = 1` 时拿到 0 才暴露。**修法：去掉 `HAVING`，让 0 金额单元进结果、由 Java 侧计数**（顺带把 `total` 也校正过来）。这正是 M41 坑 45 的反面——「0 金额要单列计数」不能只在 Java 侧做，取数层不能先把它丢掉。
2. **白名单与补账不能分开发布**（见 9.2 第一步，−896.2 → −4,154.2 → −896.2）。已写进 AGENTS.md 坑 47。
3. **`OTHER_IN / OTHER_OUT` 在账页显示「其他入库 / 其他出库」，与盘点混淆**：查过写入点，这两个类型目前**只**由 `InventoryController.adjust`（手工修正）写入，所以直接改名为「库存修正增 / 减」，不再留给「未来可能有别的来源」的空泛名字。

### 9.4 因口径变更修正的既有测试

`InventoryCostLedgerTest` 有两个用例原本拿 `CHECK_IN` 造「进了库存但不进总账」的数据（M40 时代盘点确实不记账），M42 之后 `CHECK_IN` 进了白名单，两个用例分别失败于「期望 1000 实际 1400」「期望 −400 实际 0」。改用 `TRANSFER_IN`（`bizType=TRANSFER`）——M42 之后**唯一仍然不记账的入库类流水**。断言与用例语义不变，只换造数类型，并在注释里写明「M41 后 MES_IN、M42 后 CHECK_IN/OTHER_IN 都已进白名单，这里只能用调拨」。

### 9.5 浏览器回归

`yichen-drama/e2e/m42-check.mjs`（由 `m41-check.mjs` 改造），**23/23 全绿**，0 控制台错误、0 接口错误。关键断言：

- 汇总卡：结存金额 ¥66,231.85、已记账同值、**未进总账 ¥0.00（全部已记账）**、1405 余额 ¥65,335.65、真正差异 −896.20
- 「还没进总账」提示条**已消失**（`unbookedAmount === 0`），「账面不平」提示条仍在
- 估值表 30 行、最右「结存金额」列在可视区内（x=1353 w=118）
- 点行进明细账：MAT-E2E1、账页 vs 台账「一致」、34 行流水、类型列全部中文名
- 类型名实测：`采购入库 / 库存修正减 / 库存修正增 / 销售出库 / 盘盈` —— 无「其他入库/其他出库」残留
- 盘点台账能查到 `CK20261221-001` 且状态「已审核」

截图：`docs/images/m42-valuation.png`、`docs/images/m42-ledger.png`、`docs/images/m42-check.png`。

### 9.6 没做（刻意）

- 调拨与状态转移记账（金额成对自平，合计恒 0）
- `1901 待处理财产损溢` 两段式（没有核销单与核销审批流，只挂科目不核销比不做更糟）
- 盘亏责任认定与赔偿分摊（1221 其他应收款）、盘点差异的税会差异两套台账
- 手工库存修正改造成正式单据（仍无单号，凭证 `biz_no` 为空如实记录）
- 按物料类别/仓库配置多套对方科目（现在固定 6602 管理费用）
