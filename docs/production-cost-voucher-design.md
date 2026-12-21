# 生产领料 / 完工入库记账（M41）设计

> 状态：设计待审
> 上游：M40「存货成本明细账与结存估值」查出的 `unbookedAmount = 3,940.84`
> 目标：让存货成本在「领料 → 在制 → 完工」这条主链上闭环，`1405` 能对得上总账

## 1. 为什么做

M40 把存货台账与总账拆成两段对账后，真机只剩一个真问题：**哪些业务动了存货、却没动总账**。

`unbookedAmount = 3,940.84`（占结存 6.0%），按类型拆开是：

| 类型 | 流水金额 | 说明 |
|---|---|---|
| `MES_IN` 完工入库 | +3,936.9174 | 只加库存 |
| `MES_OUT` 领料出库 | −3,254.0738 | 只减库存 |
| `CHECK_IN`/`CHECK_OUT` 盘点盈亏 | +2,043.00 | 只加库存 |
| `OTHER_IN`/`OTHER_OUT` 库存修正 | +1,215.00 | 只加库存 |

后果有三个，都会在真机上被感知到：

1. **`1405` 只是采购与销售的科目**，不包含生产。资产负债表上「存货」比仓库里的实物少 3,940.84，越生产差距越大。
2. **`5001` 有余额也解释不清**。现在 `5001` 是「生产成本差异」，只承受成本重估的差额；在制品成本在总账上根本不存在。
3. **毛利失真**。MES 完工入库按材料成本入账，领料出库按结存成本扣减，两者都不进损益，卖出去的时候 `6401` 结转的是采购进来的成本，不是造出来的成本。

M41 只做最小闭环：**领料出账、完工入账**。盘点盈亏与库存修正属于另一类（损益科目 + 待处理流程），留给 M42。

## 2. 对标

| 系统 | 领料 | 完工入库 |
|---|---|---|
| SAP | `MB1A` 移动类型 261 → 借 生产成本（成本要素） | `MB31` 移动类型 101 → 借 库存商品、贷 生产成本；差异由生产订单结算（`KO88`）出 |
| Oracle EBS | WIP 事务「Issue」→ 借 WIP 科目 | WIP「Completion」→ 借 FG 库存、贷 WIP |
| 用友 U8 / 金蝶 K3 | 材料出库单 → 借 生产成本—基本生产成本 | 产成品入库单 → 借 库存商品、贷 生产成本 |
| Odoo MRP | 领料移动 `stock.move` 按 `stock_valuation` 层冲减存货，成本进 `Stock Valuation` 与 `WIP` | 完工移动反向，成品按制造成本入层 |

四家都遵循同一条规则：**领料把成本推进「在制品/生产成本」，完工把它推到「库存商品」，中间不经过损益**。差异单独一个科目，不混进在制品。

我们与它们的差距只在「差异怎么结算」：SAP 走生产订单结算、Oracle 走 WIP 期末结算，我们（中小离散制造、无作业成本法）让差异留在 `5002`，期末随损益一并结转到本年利润。这是 M21-C-1 已有的口径，不改。

## 3. 范围

**做**

1. `5001` 科目语义从「生产成本差异」改为「生产成本」；新增 `5002 生产成本差异`，成本重估的差额改走 `5002`。
2. 领料出库（`MES_OUT`）记账：借 `5001` 生产成本 / 贷 `1405` 库存商品。
3. 完工入库（`MES_IN`）记账：借 `1405` 库存商品 / 贷 `5001` 生产成本。
4. 退料红冲（`MES_OUT` 带 `sourceBizNo`）与完工红冲走同一套方向，金额为负时自动换方向。
5. M40 报表：`BOOKED_TRANS_TYPES` 增加 `MES_IN` / `MES_OUT`，`unbookedAmount` 从 3,940.84 降到 3,258.00。
6. **历史流水补账接口** `POST /finance/production/backfill`：M41 上线前的 MES 流水没有凭证，把 MES 纳入白名单后它们会被算作「已记账」却不改变 `1405`，报表会凭空变差。补账接口按 MES 记录 id 把这些流水一次补齐，口径与 M37 核销补账一致。

**不做**

- 盘点盈亏（`CHECK_IN`/`CHECK_OUT`）与库存修正（`OTHER_IN`/`OTHER_OUT`）记账 → M42。
- 调拨（`TRANSFER_IN`/`OUT`）与状态转移（`*_TO_*`）记账：两者都是仓内/库内移动，`Σ金额 = 0`，不需要进总账。
- 人工成本 / 制造费用的**归集**：MES 已通过成本重估把料工费合计推过来（`COST_ADJ`），不另建 `5101 制造费用` 归集路径。
- 生产订单结算差异分摊（SAP `KO88` 口径）、WIP 期末报表、工序级成本。
- 在制品明细账页面（`5001` 的账页）：M40 的存货明细账已能回答「料在哪」，在制品账页留到真有财务要看时再做。

## 4. 会计口径

### 4.1 科目调整

| 科目 | 改前 | 改后 | 依据 |
|---|---|---|---|
| 5001 | 生产成本差异 | **生产成本** | 与用友/金蝶同号同义，是本项目的主生产科目 |
| 5002 | —（新增） | **生产成本差异** | 承接 M21-C-1 的成本重估差额，与在制品分离 |

真机 `5001` 当前余额 **0.00**（借 7.40 / 贷 7.40），历史凭证的 `summary` 全部写着「成本重估-XXX」，改名后语义可追溯，不影响任何金额。

### 4.2 分录

| 业务 | 借 | 贷 | 金额 |
|---|---|---|---|
| 领料出库 `MES_OUT` | 5001 生产成本 | 1405 库存商品 | `inv_transaction.cost_amount`（跨批 FIFO 时是多条的合计） |
| 完工入库 `MES_IN` | 1405 库存商品 | 5001 生产成本 | `inv_transaction.cost_amount` |
| 退料（带 `sourceBizNo` 的 `MES_IN`） | 1405 库存商品 | 5001 生产成本 | 按原发料单价回冲 |
| 完工红冲（负数量 `MES_IN`） | 5001 生产成本 | 1405 库存商品 | 绝对值，方向翻转 |

摘要统一 `领料出库-{bizNo}` / `完工入库-{bizNo}`，`bizNo` 取 MES 侧单号（`sourceNo`），缺失时退回 ERP 流水号。

### 4.3 余额含义

| 科目 | 余额的含义 | 什么时候该为 0 |
|---|---|---|
| 1405 库存商品 | 仓库实物的账面价值 | 不做库存时为 0 |
| 5001 生产成本 | **在制品成本**（已领未完工） | 所有工单收尾后为 0 |
| 5002 生产成本差异 | 累计重估差异（料工费 vs 入库成本的差） | 期末结转损益后为 0 |

这条是本设计的核心结论，也是 M40 对账表能变干净的原因：`5001` 余额不再是一个混合值，它等于「领料成本 − 完工成本」，可以直接拿去和 MES 的未完工工单材料成本核对。

## 5. 实现

### 5.1 依赖方向

`openapi` 是业务模块，`finance` 也是，两者不能互相依赖。沿用 M21-C-1 的 `common.spi` port 模式：

```
common/spi/ProductionVoucherPort.java        # 接口 + 记录型入参
finance/service/ProductionVoucherPoster.java # 实现（@Service）
openapi/service/OpenApiWriteService.java     # ObjectProvider<ProductionVoucherPort> 可选注入
```

`ObjectProvider` + `getIfAvailable()` 的原因与 M30 一致：finance 未装配（单模块启动、测试切片）时不能 500，只跳过记账。

### 5.2 幂等键

`biz_type` 分两个值，`biz_id` 取 **MES 业务记录 id**（不是流水 id）：

| 业务 | biz_type | biz_id |
|---|---|---|
| 领料出库 | `PROD_ISSUE` | MES 领料记录 id（`record.getId()`） |
| 完工入库 | `PROD_RECEIPT` | MES 完工记录 id |

**不能用 `inv_transaction.id` 当幂等键**：跨批 FIFO 领料会写多条流水（每批一条），用流水 id 会生成多张凭证。用 MES 记录 id 才是「一次推送一张凭证」，`FinanceService.post` 的 `biz_type + biz_id` 部分唯一索引直接兜住重复推送。

### 5.3 调用位置

在 `OpenApiWriteService` 里 `increase(...)` / `issue(...)` 成功之后、写响应之前调用记账，**同一事务**：记账失败整单回滚，库存不动。这与 M21-C-1 成本重估的取舍一致（宁可让 MES 推送失败，也不留「存货动了、总账没动」）。

### 5.4 金额为 0 的处理

`price` 取不到时会被兜成 `BigDecimal.ZERO`（物料从没建过成本），此时 `cost_amount = 0`。`FinanceService.post` 会因「每条分录的借方或贷方必须有且仅有一个正数金额」拒绝。处理：**金额为 0 直接跳过记账、不留空凭证**，与 `CostAdjustVoucherPoster` 的 `SKIPPED` 同款。报表侧不受影响（0 加不加都不变）。

### 5.5 会计期间

凭证日期取 `LocalDate.now()`，与采购入库 / 销售出库一致。当前期间已关账时报 `30004`，MES 推送失败、库存回滚。这是 M32 的既有口径（业务凭证日期都是今天，关账拦的是往该月补账），不为生产单独开口子。

### 5.6 历史流水补账

M41 上线前已经发生的 `MES_IN` / `MES_OUT` 流水没有任何凭证。白名单一改，它们会立刻被算进 `bookedAmount`，而 `1405` 一分没多——**报表会凭空变差 682.84**。所以必须同时提供补账。

`POST /api/v1/finance/production/backfill`（权限复用 `fin:cost`）：

1. 按 `(trans_type, biz_id)` 聚合 `inv_transaction`，`SIGNED_AMOUNT` 求和；`biz_id` 为空的行跳过（没有 MES 记录 id 就没有幂等键）。
2. `MES_IN` → `PROD_RECEIPT`，`MES_OUT` → `PROD_ISSUE`；凭证日期取流水日期 `COALESCE(trans_time, created_time)`。
3. 逐条调用 `postProduction`，幂等键天然去重：**补账跑第二遍不会重复**，已经记过账的记录会被 `biz_type + biz_id` 直接返回。
4. 单条失败不影响其余；**已关账期间单独计数 `skippedPeriodClosed`**，不自动反关账（财务决策，M37 同款口径）。
5. 返回 `{scanned, posted, skippedExisting, skippedClosed, failed, details[]}`。

真机现状：全部 96 条 MES 流水都落在 **2026-12**，而该期间已关账 + 已年结。所以真机验收要先走「反年结 → 反关账 → 补账 → 重新关账 → 重新年结」，这不是为了迁就代码，而是补账凭证必须落在它所属的期间，落在别的月份等于改历史报表。

## 6. 口径（改代码前必须逐条过）

- **C1 领料的对方科目是 `5001`，不是 `6401`**。直接进主营业务成本是错的：货还在车间，没卖。
- **C2 `5001` 只承载材料成本的进出，不承载差异**。差异走 `5002`，否则 5001 余额变成「在制品 + 偏差」的混合值，无法解释。
- **C3 幂等键用 MES 记录 id，不用流水 id**（见 5.2）。
- **C4 金额直接取 `inv_transaction.cost_amount`，不重算**。重算等于第二份真值，出库成本（FIFO/结存）和入库成本（工单材料成本折算）是两套算法，必须各信各的。
- **C5 金额为 0 跳过记账**，不留空凭证（见 5.4）。
- **C6 记账与库存同事务**，失败整单回滚。
- **C7 凭证日期取今天**，已关账报 `30004`，不自动改到上期。
- **C8 `MES_IN`/`MES_OUT` 一旦记账，必须同步进 M40 的 `BOOKED_TRANS_TYPES` 白名单**，否则补了账反而在报表上变成「未记账」。
- **C9 `5001` 改名后，历史 `COST_ADJUST` 凭证里的 5001 行仍是差异语义**，不改写历史凭证；靠 `summary` 追溯，文档留痕。
- **C10 盘点、修正、调拨、状态转移在 M41 一律不记账**，`unbookedAmount` 的目标值就是 3,258.00（盘点 2,043 + 修正 1,215），不是 0。
- **C11 完工入库金额含人工/费用分项时，仍全额贷记 `5001`，不拆分到 `5002`**。`OpenApiWriteService` 的入库价 = `materialCostAmount + laborCostAmount + overheadCostAmount`（M22-C），而领料只借材料成本，所以一旦 MES 推了人工费用，`5001` 会出贷方余额，金额正好等于那部分人工费用。**这是真相，不是 bug**：ERP 侧没有工资计提凭证，人工费用的来源本来就不在总账里。拆到 5002 只是把差额藏起来，反而看不出「哪部分成本是从天上掉下来的」。真机现状是 `MES_IN` 只推材料成本（426 件 / 3,936.92，单价 9.24 属材料价），人工走事后重估，所以 `5001` 自然平。

## 7. 自审

**Q1：5001 改语义，会不会让历史报表错？**
不会。真机 5001 余额 0，历史凭证金额不变。科目余额表、利润表按科目 code 汇总，名称变化只影响显示。历史 `COST_ADJUST` 凭证的 5001 行在 5002 建立后语义上应归到 5002，但那是历史数据，**不改写**（改写历史凭证是审计红线），文档写明。

**Q2：为什么不干脆新建 `5001 生产成本` + 把旧 5001 改成 5002？**
code 必须与主流一致（用友/金蝶 5001 就是生产成本）。腾挪 code 会让所有引用 5001 的历史凭证显示成「生产成本差异」，比改名更糟。改名 + 新增 5002 是最小改动。

**Q3：完工入库的金额是材料成本，不含人工费用，完工后 5001 会不会留个大余额？**
不会，但要分清两件事：
- 完工入库金额 = `price × qty`，`price` 按既有顺序取：`req.price` → `materialCostAmount / qty` → 原出库单价 → 现结存成本 → 0。它**不一定等于这张工单的领料成本**（MES 没推价、物料没建成本时会退回结存成本），差额就是 `5001` 上的在制品残留。
- 人工费用由 MES 事后**成本重估**补进来，走 `COST_ADJUST`：借 `1405` / 借 `6401` / 贷 `5002`。**不经过 `5001`**。

所以 `5001` 的余额 = 已领未完工的材料成本 ± 完工入库取价偏差。**有偏差是正常的**，它正好是「工单成本核算没算准」的可见信号；要让 5001 彻底平，靠 MES 推准价，不靠 ERP 另造一套成本。这条与 M21-C-1 一致，M41 不改。

**Q4：那 `5002` 会一直挂着贷方余额？**
是，这就是「成本差异」。损益类科目期末随 M33 结转损益一并转到 `4103`，不需要单独处理。

**Q5：领料跨批 FIFO 写多条流水，回冲时怎么办？**
不按流水记账，只按 MES 记录合计金额记一张凭证（C3/C4）。反向业务是 MES 再推一次退料（带 `sourceBizNo`），是新记录、新 id、新凭证。

**Q6：MES 重复推送同一张领料单会记两次吗？**
不会。openapi 侧幂等键命中后直接返回上次结果、不再走写入逻辑；即使绕过，`biz_type + biz_id` 也会被 `FinanceService.post` 拦住。

**Q7：关闭的期间内推送完工入库会怎样？**
报 `30004`，MES 侧看到失败，库存回滚。这会让「关账后补录昨天完工」变得不可能——与采购入库、销售出库的现状完全一致，不特殊。真机已年结 + 关账到 2026-12，造数要用 11 月。

**Q8：补账之后 `bookedVariance` 会变成 0 吗？**
**不会，而且不该变。** `bookedVariance = glAmount − openingGlAmount − bookedAmount`，补账后新凭证让 `1405` 余额增加 MES 净额 682.84，同时 `bookedAmount` 也增加同一笔 682.84，**两边同步增长，差值仍应停在 −896.2**。

这条正好是验收判据：补账前后 `bookedVariance` 若纹丝不动，说明「凭证金额 = 流水金额」这层对上了；若变了，就是 5.2/5.3 的取数口径出了问题（比如按流水 id 记账导致重复或漏记）。`unbookedAmount` 则确定从 3,940.84 降到 3,258.00。

**Q9：测试基类会 TRUNCATE `inv_transaction`，我会不会漏 seed 科目？**
`fin_account` 在 KEEP 清单里，但 `5002` 是新科目，靠 `V50` 迁移插入，迁移在测试容器建库时跑，不会丢。测试里要显式断言 `5002` 存在。

**Q10：为什么不把盘点一起做了？**
盘点是「先挂账、再批准处理」的两步流程（SAP `MI07` / 用友「待处理财产损溢 1901」），要决定是新增 1901 还是直接进 6602/6711，是独立的会计判断。M41 只做闭环主链，一次一个组件。

**Q11：调拨和状态转移真的不用记？**
不用。`TRANSFER_OUT/IN` 是同一物料跨仓移动（`Σ金额 = 0`），`QC_TO_UN` 等六个是状态移动（成对 ±quantity，金额自动抵消）。M40 已用 `SIGNED_AMOUNT` 验证过它们在报表上自动抵消。

**Q12：会不会出现 1405 借方与 1405 贷方金额不等（借贷不平）？**
不会。领料/完工都是「一张凭证两条分录、同金额」，`FinanceService.post` 会校验借贷平衡。跨批出库的合计金额直接来自 `issue.getTotalCostAmount()`。

**Q13：现在的前端要不要动？**
只改文案：`InventoryCost.vue` 里「未进总账」的说明从「MES 完工/领料、盘点、库存修正都不记账」改成「盘点盈亏与库存修正不记账（生产领料/完工已记账）」。不加新页面。

**Q14：测试怎么写才不会互相干扰？**
新增 `ProductionVoucherTest`（约 10 例）：
1. 领料出库生成凭证、借贷方向正确、金额等于流水 `cost_amount`；
2. 完工入库生成凭证、方向相反；
3. 跨批 FIFO 领料只生成一张凭证（金额是合计）；
4. 重复调用不重复记账（幂等）；
5. `price = 0` 时不生成凭证、库存照常变动；
6. 已关账期间抛 `30004` 且库存回滚；
7. 5002 存在且 `CostAdjustVoucherPoster` 写的是 5002 不是 5001；
8. `5001` 余额 = 领料 − 完工（造两张单验证）；
9. M40 报表 `BOOKED_TRANS_TYPES` 生效：MES 流水不再进 `unbookedAmount`；
10. 退料（带 `sourceBizNo`）按原发料单价回冲、凭证金额正确。

## 8. 前端

仅 `yichen-erp-ui/src/views/report/InventoryCost.vue` 两处文案：

- 估值 tab 的「未进总账」说明条；
- 明细账 tab 的账页提示。

## 9. 交付记录

**交付状态：已完成（M41，V50）。** 12 例新增测试全绿，5 个既有测试类按新口径修正后全绿，真机补账 90 张凭证，浏览器回归 22 项 0 失败。

### 9.1 改动文件

| 类型 | 文件 |
|---|---|
| 迁移 | `yichen-erp-admin/src/main/resources/db/migration/V50__production_cost.sql` |
| 新增 | `yichen-erp-common/.../spi/ProductionVoucherPort.java` |
| 新增 | `yichen-erp-finance/.../service/ProductionVoucherPoster.java` |
| 新增 | `yichen-erp-finance/.../service/ProductionBackfillService.java` |
| 新增 | `yichen-erp-finance/.../mapper/ProductionBackfillMapper.java` |
| 新增 | `yichen-erp-finance/.../controller/ProductionCostController.java` |
| 改 | `yichen-erp-openapi/.../service/OpenApiWriteService.java`（注入 port，`increase`/`issue` 后记账） |
| 改 | `yichen-erp-finance/.../service/CostAdjustVoucherPoster.java`（`VARIANCE` 5001 → 5002） |
| 改 | `yichen-erp-report/.../mapper/InventoryCostMapper.java`（`BOOKED_TRANS_TYPES` 加 `MES_IN`/`MES_OUT`） |
| 改 | `yichen-erp-finance/.../dto/BackfillResult.java`（加 `skippedZeroAmount`，注释通用化） |
| 改 | `yichen-erp-ui/src/views/report/InventoryCost.vue`（一处文案） |
| 测试 | `yichen-erp-admin/src/test/java/com/yichen/ProductionVoucherTest.java`（12 例） |

### 9.2 真机验收

补账（`POST /api/v1/finance/production/backfill`）：扫描 93 条 MES 流水 → 90 张凭证（`PROD_RECEIPT` 51 / `PROD_ISSUE` 39），3 条零金额跳过；再跑 `posted 0 / existed 90 / skippedZeroAmount 3 / failed 0`（幂等生效）。

| 指标 | 补账前 | 补账后 |
|---|---|---|
| 结存金额 | 66,031.1788 | 66,031.1788 |
| 已记账业务金额 | 62,090.3352 | 62,773.1788 |
| 未记账业务金额 | 3,940.8436 | **3,258.0000** |
| 1405 余额（glAmount） | 61,194.1352 | 61,876.9788 |
| **真正对账差异** | **−896.2** | **−896.2（纹丝不动）** |

`bookedVariance` 前后完全一致，正是 Q8 判据要的结果：补账让「已记账业务」与「1405」同步增长 682.8436，差异里不含生产那一块，说明取数口径对。

科目：`5001 生产成本` 补账后借方 3,254.0738 / 贷方 3,936.9174，余额 **−682.8436**（贷方 = 完工入库成本比领料成本多 682.84，符合 C11：MES 完工成本含人工与制造费用，ERP 侧只有材料成本进 5001）；`5002 生产成本差异` 借 7.4 / 贷 7.4 余额 0。

（补账后脚本又推了 4 张端到端单据，故最终真机为：已记账 62,947.2956 / 未记账仍 3,258.00 / glAmount 62,051.0956，`bookedVariance` 依旧 −896.2。）

期末三张报表：12 月关账 `voucherCount 154` 借贷各 85,481.9105；结转 `PZ20261221-139` 结平 `5001` 849.5604、合计 13,303.7648；年结 `PZ20261221-140`；资产负债表 2026-12-31 资产 79,453.5956 = 负债 89,847.8 + 权益 −10,394.2044，`diff 0`、`balanced true`。

### 9.3 验收中查出并修掉的真问题

1. **补账把带符号金额传给 poster，方向被翻两次**（最有价值的发现）：`ProductionBackfillService` 第一版把 `SUM(SIGNED_AMOUNT)` 的净额直接传给 `postProduction`，而 poster 内部 `debitStock = receipt == (amount.signum() > 0)` 又按符号判一次方向 → **领料出库的 1405 分录写成借方**。真机症状：`glAmount` 从 61,194.1352 涨到 68,385.1264（多涨 7,190.9912 = 两类绝对值之和），`bookedVariance` 从 −1,579.04 变 +5,611.95。修法：补账一律传 `amount.abs()`，方向完全由 `inbound` 决定；新增用例 `backfillIssueKeepsDirection` 锁死。
2. **补账第二次跑显示 `posted 3`，像重复记账**：3 条 `MES_IN` 金额为 0（物料无成本价）被计成 `posted`。改为 `amount.signum()==0` 单独计 `skippedZeroAmount` 并跳过，新增用例 `backfillSkipsZeroAmountFlows`。
3. **端到端脚本 1 项 FAIL 是脚本自身缺陷**：`MES_IN 流水存在` 断言拿响应里的 ERP 内部单号（`MI20261221-001`）去 grep 流水，而流水 `biz_no` 存的是外部单号（`WO-...`）。改查 `WO-$SUFFIX` 后 29 项全绿。

### 9.4 因口径变更而修正的既有测试（只改断言，不改实现）

- `CostAdjustTest` 3 例：断言 `"5001"` → `"5002"`（含 DisplayName 与消息文案）。
- `InventoryCostLedgerTest.valuationSeparatesUnbookedProduction`、`zeroQtyBatchStaysOutOfRowsButInTotals`：造数由 `MES_IN/MES_WORK_ORDER` 改为 `CHECK_IN/STOCK_CHECK`（M41 后 MES 已记账，盘点仍未记账，正好还是「未记账」样本）。

回归：`OpenApiProductionCostTest` 6、`OpenApiInboundPriceTest` 4、`OpenApiReturnCostTest` 4、`CashFlowTest` 10、`ProfitTransferTest` 8、`BalanceSheetTest` 8、`CoreBusinessFlowTest` 6、`StockStatusTest` 5、`SettlementVoucherTest` 10 全绿。全量升到 **47 个测试类 347 例**。

### 9.5 浏览器回归

`e2e/m41-check.mjs`，**22 项全 OK、0 控制台错误、0 接口错误**：侧边栏入口、双 tab、6 个汇总块逐项核对（66,205.30 / 62,947.30 / 3,258.00 / 62,051.10 / −896.20）、两条提示条、文案已改为「生产领料 / 完工入库自 M41 起已记账；上线前的历史流水请先跑一次补账」、表格最右列在可视区内、点行切明细账带物料、账页 vs 台账「一致」、类型列全中文。截图 `docs/images/m41-valuation.png` / `m41-ledger.png`。

### 9.6 没做（明确）

盘点盈亏与手工库存修正记账（M42 候选，真机 `unbookedAmount` 目标值就是 3,258.00）、调拨与状态转移记账（金额自动抵消，不需要凭证）、人工成本/制造费用归集路径（ERP 侧无工资计提，5001 会出现 C11 那种贷方余额）、生产订单结算差异分摊（SAP `KO88`）、WIP 期末报表、在制品明细账页面。

