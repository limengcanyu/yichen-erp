# M54 库存期初单（数量 + 成本，与总账存货科目勾稽）

> 状态：设计已自审，待实现 · 迁移 V61 · 页面「库存期初」（库存 → 期初库存）

## 1. 现状与缺口

M34 把「期初余额」做成一张 `biz_type='OPENING'` 的凭证，解决了**金额账**的起点；它在 §7「不做」里明确把两块留给后续：

| 缺口 | 为什么必须单独一个组件 |
|------|------------------------|
| **没有期初库存数量** | 新账套上线第一张销售出库单/生产领料单直接报 `30001 库存不足`——**这是阻塞性的**。现在唯一能造库存的入口是 M42 的「手工库存修正」（`OTHER_IN` + `MANUAL_ADJUST`，单物料单条、还会记一张 借 1405/贷 6602 的凭证），它既不能批量、语义上也不是「期初」 |
| **库存金额与总账存货科目脱钩** | 期初凭证里 `1405` 多少、仓库里实际有多少钱，两边各录一遍，没有任何校验。主流软件（用友/金蝶）要求「库存期初 = 存货核算期初 = 总账存货科目期初」三项对平才能启用账套，本项目连「不平」都看不出来 |
| **明细账/估值表会把期初混成业务** | 手工修正走 `OTHER_IN`，在成本明细账里显示成「其他入库」，和真实业务混在一起；用户看不出「6 万是上手带来的还是本月买的」 |

**动手前发现的 M53 连带缺陷**：`InventoryCostService` 的存货科目写死成 `SUBJECT_STOCK = "1405"`，`glBalance()` 与 `openingGlBalance()` 两处都只认 1405。M53 补了 `1403 原材料` 之后，只要期初把原材料记在 1403，估值表的 `glAmount` 就漏一块、`bookedVariance` 立刻显示「不平」，而差异恰好等于 1403 余额（与 AGENTS.md 坑 66「把存货当成一个科目」同源）。本组件一并修掉。

## 2. 方案取舍

| 方案 | 做法 | 评价 |
|------|------|------|
| A. 新建 `inv_opening` / `inv_opening_item` 表 | 单据头 + 明细 | 库存真值在 `inv_stock`（数量）与 `inv_transaction`（明细），建了表还得**双写**这两处；且估值表、明细账、MRP 供给、批次查询每一处都要记得「再加一张期初表」，漏一处就少一块库存——M34 选 B 的同一理由 |
| B. **复用 `inv_transaction`**（`trans_type='OPENING_IN'`、`biz_type='STOCK_OPENING'`、`biz_no='期初-YYYY-MM'`） | 一次录入 = 一批流水，`inv_stock` 照常累加 | 所有既有读路径（库存汇总、批次查询、明细账、估值、MRP 供给）**不改一行就自动包含期初**；「重建」靠 `biz_type + biz_no` 找齐旧流水。**采用** |
| C. 继续用手工修正（`OTHER_IN`） | 用户逐条录 | 不能批量、会记凭证（期初金额进 6602 损益 → **期初直接吃掉利润**）、明细账分不清期初与业务 |

## 3. 口径决策

**D1 不建表**，期初库存 = 一批 `inv_transaction`，靠 `biz_type='STOCK_OPENING'` + `biz_no='期初-yyyy-MM'` 识别；`inv_stock` 由既有的 `inventoryService.increase(...)` 累加（含 `uk_inv_stock` 冲突处理、批次默认 `DEFAULT`、移动加权单价）。**一个账套只有一张期初单**，重复保存 = 全量重建（与 M34 期初凭证同语义）。

**D2 期初单不出凭证。** 期初库存的对方科目不可能是固定的：可能是实收资本、股东投入、其他应付款、上年结转——这只能由用户在**期初凭证**里决定（M34 已经这么做）。若期初单自己记「借 1405 / 贷 6602」，等于把期初金额当损益，直接污染利润表。
**推论（关键，坑 40/47 的正面应用）**：`OPENING_IN` **绝对不进** `InventoryCostMapper.BOOKED_TRANS_TYPES`。因为 `selectOpening` 与 `selectValuation` 都不过滤流水类型，期初流水天然落进「期初结存金额」；而 `bookedAmount` 只统计白名单，`openingGlBalance` 又把期初凭证里的存货金额扣掉——三者恰好相抵，对账恒等式不需要改一行。**加进白名单就会双计**（期初既进 `bookedAmount`、又被 `openingGlAmount` 扣一次）。

**D3 对账粒度是「总额」，不做物料→科目映射。** 期初单只回答「库存这一堆值多少钱」，总账只回答「存货科目一共多少」，两边比总额：`Σ期初单金额` 对 `期初凭证 1403 + 1405 借方净额`。**不做**「原材料→1403、成品→1405」的自动映射：真机 `base_material.category` 是自由文本（实测只有「原材料」「耗材」，还有大量空值），硬编码映射必然漏，漏了还会让用户以为是系统错了。

**D4 期初日期 = 启用期间首日 − 1 天**，直接复用 `OpeningBalanceService.openingDateOf(period)` 的语义（`yyyy-MM`、不允许未来月份）。流水 `trans_time` 也写这一天，保证成本明细账按时间排序时它在所有业务之前。

**D5 单价可空**：填了就用；空则取 `base_material.purchase_price`；再空按 0。金额 = 数量 × 单价，`HALF_UP` 4 位。单价写进 `inv_stock.cost_price` 与流水 `cost_amount`，**移动加权从期初单价起算**——这是期初单最实质的价值：第一张出库单的成本率不再是 0。

**D6 批次**：行里可填，空则 `DEFAULT`（与 `InventoryService.BATCH_DEFAULT` 一致，超过 64 字符拒绝）。同一 `(materialId, warehouseId, batchNo)` 在一张期初单里只能出现一次（净额合并由用户自己做——数量口径不存在「借/贷」两边）。

**D7 重建守卫**：只有「期初日期之后没有任何其他库存流水」才允许重建/覆盖。有则拒绝（`30002`，文案点名「已有 N 笔业务流水，期初不能重建」）。理由：期初是**数量起点**，一旦被后续出库消耗过，反向扣减会凭空造出负库存或把批次数量搞乱。重建 = 逻辑删旧流水 + 按旧流水反向扣减库存（同一事务），再落新流水。

**D8 明细唯一键 `(materialId, warehouseId, batchNo)`**，与 `uk_inv_stock` 对齐——否则同一物料同仓同批次两行会累加成一个夸张的单价值。

**D9 修 M53 遗留**：`InventoryCostService` 的存货科目从单值 `1405` 改成集合 `{1403, 1405}`，`glBalance()` 求和、`openingGlBalance()` 求和，`SUBJECT_STOCK` 常量改为 `STOCK_SUBJECTS`。真机 1403 余额当前为 0，所以改完 `diff` 不变；一旦用了 1403，`diff` 从「莫名不平」变成「平」。

**D10 权限 `inv:opening`**，菜单/路由/权限种子**三处同批**（坑 49：侧栏菜单真值在 `views/layout/Index.vue` 的手写 `menus` 数组，不是从 `sys_permission` 渲染）。

**D11 跨模块走 SPI，不反向依赖。** `StockOpeningService` 住在 `yichen-erp-inventory`，而它要的两样东西都在 finance：「启用期间 → 期初日期」的换算、以及「期初凭证里存货科目净额」。按项目铁律（业务模块之间不互相依赖），落地成：
- `common/util/OpeningPeriod.java`：`openingDate(yyyy-MM)`（格式校验 + 不允许未来月份），**单一来源**——`OpeningBalanceService.openingDateOf` 改为委托它（坑 61：同一口径写两份，早晚一边改了另一边漏改）；
- `common/spi/StockOpeningGlPort.java`：`BigDecimal openingStockAmount(LocalDate asOf)`，finance 侧 `StockOpeningGlAdapter` 实现（读 `biz_type='OPENING'` 凭证的 1403+1405 净额，无凭证返 0）；
- inventory 侧注入 `ObjectProvider<StockOpeningGlPort>`，用 `orderedStream().findFirst()`（坑 53：`getIfAvailable()` 在多实现时会炸），拿不到就把 `glStockAmount` / `difference` 置 null，前端显示「总账侧不可用」。

**D12 日结快照必须单独补一条「期初日」的。** 既有两条路径都不能直接用：
- `StockDailyService.capture(date, materialId)` 写的是**该物料当前台账值**，拿它写历史日期等于把今天的数搬到过去；
- `backfill(from, to)` 按 **`created_time`** 回放，而期初流水的 `created_time` 是今天、`trans_time` 才是期初日——回放出来是「期初日没数量、今天凭空多一堆」。

落地：期初单落库后，对每个涉及的物料调 `capture(openingDate, materialId)`。**此刻台账值就等于期初值**（D7 保证期初日之后没有任何业务），所以写进历史日期是对的；重建时同样刷新一次。`doIncrease` 内部那次 `capture(LocalDate.now())` 保留不动——今天的结存确实包含期初，语义没错。

## 4. 迁移 V61

不建表，只补权限种子（照 V59/V60 范式）：`inv:opening`（菜单+BUTTON 合一，与 `fin:opening` 同构）+ ADMIN 角色绑定，动态取号 + `WHERE NOT EXISTS` 幂等，一行一条 `INSERT`。

## 5. 后端改动

| 文件 | 改动 |
|------|------|
| `inventory/dto/StockOpeningRequest.java` | 新增：`period`（yyyy-MM）+ `List<Line> lines`（`materialId` / `warehouseId` / `batchNo` / `quantity` / `price`） |
| `inventory/dto/StockOpeningView.java` | 新增：`exists` / `period` / `openingDate` / `lineCount` / `totalQty` / `totalAmount` / `laterTxCount` / `glStockAmount`（期初凭证 1403+1405 净额）/ `difference`（`totalAmount − glStockAmount`）/ `lines[]` |
| `inventory/service/StockOpeningService.java` | 新增：`view()`、`save(req)`（校验 D5/D6/D8 → 守卫 D7 → 删旧+反向扣减 → `increase` 落新流水）、`STOCK_OPENING` 常量 |
| `inventory/controller/InventoryController.java` | 新增 `GET /inventory/stocks/opening`、`POST /inventory/stocks/opening`（`hasAuthority('inv:opening')`） |
| `report/service/InventoryCostService.java` | `SUBJECT_STOCK` → `STOCK_SUBJECTS = Set.of("1403","1405")`；`glBalance` / `openingGlBalance` 两处求和（D9） |
| `common/util/OpeningPeriod.java` | 新增：启用期间 → 期初日期（D11）；`OpeningBalanceService.openingDateOf` 改为委托 |
| `common/spi/StockOpeningGlPort.java` | 新增：`openingStockAmount(asOf)`（D11） |
| `finance/service/StockOpeningGlAdapter.java` | 新增：实现上条，读 `OPENING` 凭证 1403+1405 净额 |
| `finance/service/OpeningBalanceService.java` | `openingDateOf` 改为委托 `OpeningPeriod`（行为不变） |

## 6. 前端改动

| 文件 | 改动 |
|------|------|
| `api/inventory.ts` | 新增 `StockOpening` / `StockOpeningLine` / `StockOpeningPayload` 与 `getStockOpening()` / `saveStockOpening()` |
| `views/inventory/Opening.vue` | 新增页面：未录入态 = 启用期间 + 明细表格（物料选择器 / 仓库 / 批次 / 数量 / 单价 / 金额只读）+ 合计行 + 与总账勾稽条（一致绿、不一致黄并给差额）；已录入态 = 只读 + 「重建期初」（有业务流水时按钮禁用并给原因） |
| `router/index.ts` | 新增 `inventory/opening`（`meta.permission='inv:opening'`，title「期初库存」） |
| `views/layout/Index.vue` | `menus` 数组库存分组加「期初库存」（坑 49） |

## 7. 测试计划（`StockOpeningTest`，13 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 批量录 3 行（2 物料 / 2 批次） | 3 条 `OPENING_IN` 流水、`biz_type='STOCK_OPENING'`、`biz_no='期初-2026-12'`；`inv_stock` 数量与 `cost_price` 正确；`totalAmount = Σ 数量×单价` |
| 2 | 期初单不出凭证 | 期初单落库前后 `fin_voucher` 计数不变 |
| 3 | 单价为空 | 取 `base_material.purchase_price`；物料也没价则 0，且金额为 0 的行仍落流水（数量要进库存） |
| 4 | 同物料同仓同批次两行 | `10001` |
| 5 | 数量 0 或负 | `10001` |
| 6 | 期初日后已有业务流水 → 重建 | `30002`，文案含笔数；旧流水仍在 |
| 7 | 无后续业务 → 重建 | 旧流水 `deleted=true`、库存被反向扣减再按新值落回；库里只有一套有效期初流水 |
| 8 | 与总账勾稽一致 | 期初凭证 1405=6000 / 1403=4000，期初单合计 10000 → `glStockAmount=10000`、`difference=0` |
| 9 | 勾稽不一致 | 期初单 10000、凭证 8000 → `difference=2000`、`exists=true`（只提示不阻塞） |
| 10 | D9：1403 进对账 | 期初凭证只记 1403 4000 → `openingGlAmount=4000`、估值表 `bookedVariance=0`（改之前是 −4000） |
| 11 | `OPENING_IN` 不在白名单 | 估值表 `bookedAmount` 不含期初金额；`totalAmount` 含期初 |
| 12 | 成本明细账 | 启用期间查询，首行是「期初结存」= 期初数量与金额（不是 `OTHER_IN` 那样混在业务行里） |
| 13 | 日结快照 | 期初单落库后 `inv_stock_daily` 有 `openingDate` 那天、数量金额 = 期初值；重建后仍是一条且为新值 |

回归：`InventoryCostLedgerTest`、`StockAdjustVoucherTest`、`ValuationTest`（若存在）、`OpeningBalanceTest`。

## 8. 自审

| # | 问题 | 结论 |
|---|------|------|
| Q1 | 期初流水会不会被当成「本期入库」？ | 不会。`trans_time` = 期初日（启用期间首日 − 1 天），明细账按 `[from, to)` 查，选启用期间时它落在区间外、进「期初结存」 |
| Q2 | 出库成本从哪来？ | `inv_stock.cost_price` 由期初单价初始化，移动加权从此起算（D5） |
| Q3 | 重建反向扣减会不会造负库存？ | 会不会——所以 D7 先拦「期初日之后有任何流水就拒绝」，扣减只在库存仍等于期初值时发生 |
| Q4 | 和 M42 手工修正并存，用户会不会混用？ | 会。文档与页面文案写明「期初必须走期初单；手工修正是给已启用账套的差错更正」，且手工修正会记凭证、期初单不会——两者在明细账里的 `trans_type` 也不同 |
| Q5 | 质量状态（QC/冻结）的期初怎么办？ | 不处理，期初一律 `UNRESTRICTED`；写进 §9 不做 |
| Q6 | 勾稽不一致是阻塞还是提示？ | 提示。允许先录库存后期初凭证，也允许分次调整；硬拦会让「只想先跑起来」的用户卡住（D3） |
| Q7 | D9 改完历史会不会突然「不平」？ | 不会。真机 1403 余额 0，`glAmount` 不变；将来记了 1403 才会变得「更平」 |
| Q8 | 为什么不给 `(biz_type, biz_no)` 加唯一索引防并发双份？ | 一张期初单有 N 行流水，唯一索引必须含 `material_id` 才不冲突，那就挡不住「两次保存各写一份不同物料」。期初录入是单人一次性操作，用「先删后插 + 事务」即可；真要做强制，需要单据头表（§9 不做） |
| Q9 | 幂等语义？ | 全量重建（同 M34 期初凭证），不提供「追加一行」 |
| Q10 | 单行 `price` 与台账 `cost_price` 不一致时以谁为准？ | 以期初单为准（就是初始成本），后续移动加权自动修正 |
| Q11 | 为什么不在 inventory 里直接读 `fin_voucher`？ | 业务模块不互相依赖（§3 依赖方向）。走 SPI 后 finance 侧改口径（比如将来 1403 也要拆明细科目）只改一个 adapter |
| Q12 | `OPENING_IN` 会不会被 M42 的补账接口 `stock-adjust/backfill` 捡去补凭证？ | 不会。补账只认 `CHECK_IN/CHECK_OUT/OTHER_IN/OTHER_OUT` 四个类型（`StockAdjustVoucherPoster`），`OPENING_IN` 不在其中；这也正是 D2「期初不出凭证」能成立的前提 |
| Q13 | 期初日之后做「日结回补」会不会覆盖期初快照？ | 不会。`backfill` 是幂等语义「已存在的 (物料, 日期) 不覆盖」，只补缺失的天（D12） |
| Q14 | 期初流水的 `doc_no` 怎么生成？ | 不生成，留空。库存流水单号是给业务单据追溯用的，期初靠 `biz_no='期初-yyyy-MM'` 定位；这也避免和 `MI/MO` 单号生成器抢号（坑 17） |

## 9. 不做

- **期初往来明细**（应收/应付按客户/供应商，账龄表需要）——独立组件（M34 §7 同款结论）
- **期初固定资产卡片**（M39 的资产期初）
- **期初在制品 / 工序级期初**
- **物料 → 存货科目的自动映射**（D3）
- **QC / 冻结状态的数量期初**
- **期初单审批流**（与 `OPENING` 一样不进 M30 的 8 类单据）
- **期初单头表 / 并发强制唯一**
- **多账套 / 多币种期初**
- **期初单导入 Excel**

## 10. 交付记录（2026-12-22）

### 10.1 落地文件

| 文件 | 变更 |
|------|------|
| `db/migration/V61__stock_opening.sql` | 新增：`inv:opening`（MENU，parent=`inv:manage`，sort_no 9）+ `inv:opening:write`（BUTTON），动态取号 + ADMIN 授权幂等 |
| `common/OpeningPeriod.java` | 新增：`openingDate(period)` / `requireValid(period)`，把 M34 `OpeningBalanceService` 里的「期间格式校验 + 未来月份拒绝 + 首日减一天」搬成单一来源 |
| `common/spi/StockOpeningGlPort.java` | 新增：`openingStockAmount(LocalDate asOf)` |
| `finance/service/StockOpeningGlAdapter.java` | 新增：`STOCK_SUBJECTS = {1403,1405}`（public static，作单一来源），按 `bizType=OPENING + status=POSTED + voucherDate<=asOf` 求「借−贷」 |
| `finance/service/OpeningBalanceService.java` | `openingDateOf` 改为委托 `OpeningPeriod`（行为不变） |
| `report/service/InventoryCostService.java` | 存货科目从单科目 `1405` 改成集合 `{1403,1405}`（`glBalance` / `openingGlBalance` 两处）；`TRANS_TYPE_NAMES` 补 `OPENING_IN → 期初入库` |
| `report/mapper/InventoryCostMapper.java` | `selectValuation` 增加 `opening_amount` 列；新增常量 `OPENING_TRANS_TYPE`（**不进 `BOOKED_TRANS_TYPES`**） |
| `report/dto/ValuationResponse.java` | 新增 `openingInvAmount`（结存里属于期初的部分） |
| `inventory/dto/StockOpeningRequest.java` / `StockOpeningView.java` | 新增：请求（period + lines）与视图（含 `laterTxCount` / `glStockAmount` / `difference`） |
| `inventory/service/StockOpeningService.java` | 新增：`view()` / `save()`，`OPENING_IN` 流水 + 台账累加 + 期初日校正 + 日结补一条 + 重建守卫 |
| `inventory/service/StockDailyService.java` | 新增 `clearSnapshots(date, materialIds, keep)`：清掉 `increaseTx` 顺手写的「今天」快照 |
| `inventory/controller/InventoryController.java` | 新增 `GET/POST /api/v1/inventory/stocks/opening`（`inv:opening` / `inv:opening:write`） |
| `ui/src/api/inventory.ts` | 新增 `StockOpeningView` / `StockOpeningLine` / `getStockOpening` / `saveStockOpening` |
| `ui/src/views/inventory/Opening.vue` | 新增页面（只读视图 + 编辑态 + 差额提示 + 重建禁用） |
| `ui/src/router/index.ts` / `views/layout/Index.vue` | 新增路由与手写侧栏菜单项（坑 49 三处同批） |
| `test/StockOpeningTest.java` | 新增 16 例 |

### 10.2 实现期修正（与原设计的偏差）

1. **D3 的对账恒等式必须两侧都扣期初**（原设计只写了「扣期初凭证」）。真机实测：期初流水会进 `totalAmount`（`selectValuation` 不按类型过滤），若只在总账侧扣 `openingGlBalance`，`variance` 会凭空多出期初金额（1500），报表从 −896.2 变成 −2396.2。落地是把「期初库存金额」也做成 `selectValuation` 的一列并单列 `openingInvAmount`，`variance` / `unbookedAmount` 都按「本期业务净额 = totalAmount − openingInvAmount」算。真机验收后 `variance` 与 `bookedVariance` 仍是 −896.2，与加期初之前完全一致。
2. **D12 的日结快照需要反向清理**。`increaseTx` 内部会 `capture(now())`，期初落库后快照表会同时有「期初日」和「今天」两条，中间全空。新增 `StockDailyService.clearSnapshots`，把「今天」那条删掉（安全性由 D7 守卫保证：期初日之后没有该物料的业务）。
3. **D7 的守卫粒度必须按物料，不能数全库**。第一版 `countLaterTransactions` 只按 `transTime > openingDate` 统计，真机首次保存直接返回 `laterTxCount = 219`（全库历史业务），前端「重建期初」按钮对任何账套永久禁用。改成按「期初涉及的物料」限定后真机为 0，并补了用例 `otherMaterialBusinessDoesNotBlockRebuild`。

### 10.3 真机验收数据（2026-12-22）

用测试物料 `M54-QC-MAT`（采购价 10）+ 测试仓 `M54-QC-WH` 灌两行（`QC-B1` 100@10、空批次 50 单价留空）：

| 断言 | 结果 |
|------|------|
| 期初视图 | `period=2026-12`、`openingDate=2026-11-30`、`lineCount=2`、`totalQty=150`、`totalAmount=1500` |
| 单价留空回退 | 第二行取 `purchase_price=10`，金额 500 ✓ |
| 批次留空 | 落成 `DEFAULT` ✓ |
| `laterTxCount` | 0（按物料限定后） |
| 台账 `inv_stock` | `DEFAULT 50@10` + `QC-B1 100@10` |
| 流水 | 2 条 `OPENING_IN / STOCK_OPENING / 期初-2026-12`，`trans_time=2026-11-30 00:00:00` |
| 日结快照 | 只有 `2026-11-30 150 / 1500` 一条（「今天」那条已清） |
| 成本明细账 | 两行均显示「期初入库」，余额 100/1000 → 150/1500 |
| 期初单凭证 | 0 张（`STOCK_OPENING` 与 `OPENING` 都为 0） |
| 估值表（期初后） | `totalAmount` 66071.05 → **67571.05**、`bookedAmount` **66071.05 不变**、`openingInvAmount=1500`、`unbookedAmount=0`、`variance=bookedVariance=**−896.2**`（与加期初前完全一致） |
| 清理后 | 回到 `totalAmount 66071.0507` / `variance −896.2`，`exists=false` |

### 10.4 测试

`StockOpeningTest` 16 例全绿（批量 3 行落库 / 不出凭证 / 单价回退采购价 / 单价与采购价都空按 0 / 明细重复 / 数量与单价非法 / 批次超长 / 有后续业务拒重建 / **别的物料业务不阻止重建** / 无业务可重建 / 差额为 0 / 差额报出 / 1403 进对账 / `OPENING_IN` 不进 booked / 明细账中文名 / 期初日快照）。

受本次改动影响按 8 类 84 例回归（`StockOpeningTest` 16 + `InventoryCostLedgerTest` 14 + `StockAdjustVoucherTest` 15 + `StockDailySnapshotTest` 3 + `ProductionVoucherTest` 12 + `CostAdjustTest` 15 + `OpenApiCostTest` 4 + `OpenApiProductionCostTest` 6），全绿。

### 10.5 浏览器回归

`yichen-drama/e2e/m54-check.mjs` 30 项全绿：侧栏入口（坑 49）、顶部说明含「不出凭证」与 1403/1405、只读视图 5 个数字、差额警示条（真机无期初凭证 → 相差 1,500.00）、明细 2 行且空批次显示 DEFAULT、重建按钮可用、编辑态回填（批次/数量/单价读 `inputValue`，`innerText` 看不到）、增删行、原值重存后仍 1,500.00、无 pageerror / console error / 接口非 0。
