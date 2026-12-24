# M73 存货跌价准备与可变现净值（NRV）

> 对标：SAP `F-02` 手工计提 / `CKMLCP` 期末结算 + 物料评估；Oracle EBS「成本调整」；用友「存货跌价准备」模块；金蝶「存货跌价准备」按物料计提；Odoo 无内置跌价（用库存估值调整）。
> 本项目只对齐中小企业核心流程：**按物料单项计提 + 期末倒挤差额 + 一张期间一张单**，不做类别合并计提、不做逐笔销售结转、不做减值测试报告。

---

## 1. 现状核实（全部为实测事实，不是假设）

| # | 事实 | 出处 |
|---|---|---|
| 1 | 全仓**零跌价实现**：`grep -rn "跌价\|impair\|provision\|可变现\|NRV"` 在 `.java/.vue/.ts/.sql` 无命中（只命中 `e2e/node_modules` 类型声明） | 实测 |
| 2 | `fin_account` 真机 **49 行**，**没有 1471 存货跌价准备，也没有 6702 资产减值损失** | `SELECT code FROM fin_account` |
| 3 | 资负表「存货」行 = `List.of("1403","1405","1406","1408","5001","5002","5101")`，**不含 1471** | `BalanceSheetService:66` |
| 4 | 备抵科目机制**已有先例且无需特判**：1602/1702 贷方余额在 `subjectBalance` 里是负数，与主体科目相加即净值 | `BalanceSheetService:68-69`（M39 C7 注释） |
| 5 | `BalanceSheetService.unmapped()` 会把**没进 ROWS 的科目**列进「未映射」提示——新科目不加行会被用户看见 | `BalanceSheetService:50,158,238` |
| 6 | 间接法营运资本清单 `INVENTORY_CODES = List.of("1403","1405","1406","5001","5002")`，**不含 1408/5101/1471** | `CashFlowIndirectService:59` |
| 7 | 估值表成本口径 = **流水累计净额** `SUM(CASE WHEN quantity>0 THEN cost_amount ELSE -cost_amount END)`，按 `(material, warehouse, batch)` 分组、**刻意不加 HAVING** | `InventoryCostMapper.selectValuation:117-152` |
| 8 | 台账口径 `inv_stock.quantity × cost_price` 是**另一条路**（M72 库龄用），两条路真机差约 −896.2 | 坑 40 / 75 |
| 9 | `FinanceService.post` 幂等：同 `(bizType, bizId)` 已有凭证**直接返回**，不抛异常（坑 52 根源） | `FinanceService:134-138` |
| 10 | `FinanceService.post` 对非 `PERIOD_CLOSED_EXEMPT` 的 bizType **自动校验期间未关账**（抛 30004） | `FinanceService:145` |
| 11 | `FinPeriodService.requireOpen(LocalDate)` 是独立可用的期间守卫 | `FinPeriodService:59` |
| 12 | finance 模块**不依赖 inventory 模块**，已有直查 `inv_transaction` 的先例（M41 `ProductionBackfillMapper`、M42 `StockAdjustBackfillMapper`） | 注释原文「finance 不依赖 inventory」 |
| 13 | `base_material` 有 `category` / `sale_price` / `purchase_price` / `unit` | `BaseMaterial` |
| 14 | 销售出库行有实际成交价 `sales_delivery_item.price` | `SalesDeliveryItem:25` |
| 15 | `sys_permission` 真机 **127 条，MAX(id)=184**；财务权限前缀是 `fin:`（`fin:asset`、`fin:period:close`…），**不是** `finance:` | 实测 |
| 16 | 关账检查是 SPI：`PeriodCloseCheck` 接口 + `ALL_CODES` 全集（**9 项**），实现类 11 个分散在 finance/report/sales/purchase/inventory | `PeriodCloseCheck.java` |
| 17 | bizType 常量**没有集中枚举**，散在各 Service 的 `FinanceService.BIZ_TYPE_*` 常量段（`PERIOD_CLOSING`/`OPENING`/`YEAR_CLOSING`/`ASSET_ACQUISITION`/`ASSET_DEPRECIATION`/`ASSET_DISPOSAL`） | `FinanceService:51-93` |
| 18 | 下一迁移号 **V72**（真机 Flyway 已在 `v71`） | `flyway_schema_history` |
| 19 | `SubjectBalanceRow` 的余额字段叫 **`balance`**（不是 `closing`），另有 `openingBalance/debitTotal/creditTotal` | `SubjectBalanceRow:12-20` |
| 20 | **`FinanceService.post` 不校验「凭证日期不得晚于今天」**——明天、下月都能过账。所以「不能对未结束的月份计提」只能由 M73 自己守 | `FinanceService:130-148` 全文无日期上限判断 |
| 21 | `FinPeriodService.requireOpen` 语义：`fin_period` 里**没有该期间的行时放行**（未开账 = 未关账），只有 `status='CLOSED'` 才拦 | `FinPeriodService:59-66` |
| 22 | 真机 `fin_period` 只有 **2026-11、2026-12 两行，都是 OPEN**；物料 **16 个，只有 1 个有 `sale_price`>0，14 个有 `purchase_price`>0** | 实测 SQL |
| 23 | `sales_delivery` 有 `delivery_date`(date)、`status`（真机 28 APPROVED / 4 DRAFT），行有 `price` | `\d sales_delivery` |

**结论**：M73 是纯新增，唯一要动的既有代码是 4 处口径清单（资负表行、间接法清单、关账检查全集、bizType 常量），全部是「加一个编码」的加法，没有改造。

**事实 22 是本次设计最重要的一条输入**：如果估计售价只认 `base_material.sale_price`，真机 16 个物料里 **15 个会被跳过**，功能上线第一天就「什么都提不出来」，验收必然拿不到数据；而如果错误地把 `sale_price=0` 当 NRV=0，那 15 个物料会**全额计提**，一次性把真机 75,188 元存货全打进减值损失。两个方向都不可接受 —— 所以 D5 必须是**多级取价链**，不能只认主数据。

---

## 2. 做什么 / 不做什么

### 做

1. **V72 迁移**：新增科目 `1471 存货跌价准备`（ASSET，贷方备抵）、`6702 资产减值损失`（EXPENSE）；新增表 `fin_inventory_impairment`（计提单头）、`fin_inventory_impairment_item`（计提单行）；权限 `fin:impairment`、`fin:impairment:post`。
2. **按期间生成计提单**：取期末时点结存（流水口径），逐物料算 `账面成本 / NRV / 应计提`，落一张 `DRAFT` 单。
3. **行内可改 NRV 四项参数**（估计售价、单位销售费用、单位相关税费、单位至完工成本），改完实时重算该行与单据汇总。
4. **记账**：按 `delta = 应有余额 − 1471 贷方余额` 出**一张**凭证（计提 `借 6702 / 贷 1471`，转回反向），delta 为 0 不出凭证。
5. **总览接口**：账面成本、NRV、应计提、已计提、差额、待处理物料（售价未维护 / 期末无结存）。
6. **口径同步 4 处**：资负表存货行加 1471、间接法 `INVENTORY_CODES` 加 1471、关账检查加 `IMPAIRMENT_NOT_PROVISIONED` 并进 `ALL_CODES`、`FinanceService` 加 `BIZ_TYPE_INVENTORY_IMPAIRMENT`。
7. **前端**：`views/finance/Impairment.vue` 一页（期间 + 总览卡 + 明细表 + 生成/记账/作废）。

### 不做（明确记录，避免后续重复讨论）

| 不做 | 理由 |
|---|---|
| 按物料类别 / 全库合并计提 | 单项计提是准则默认，也是用友/金蝶默认；合并口径会让「一个赚一个亏互相抵消」，看不出谁该清库存 |
| 逐笔销售结转跌价准备（SAP 价差逻辑） | 见 D8，期末倒挤在数学上等价，只差损益行项；中小企业不值得为行项引入逐笔凭证 |
| 接 M30 审批流 | 财务内部单据，不涉及外部往来；先单据+记账跑通，需要时再按坑 55「四处同批」加 |
| 减值测试报告 / 可收回金额现值折现 | 准则对「资产组」的要求，中小存货跌价用 NRV 即可 |
| 按批次 / 仓库计提 | 跌价面对「存货项目」= 物料，跨仓跨批合并才正确（同物料在两个仓跌价结论必须一致） |
| Excel 导出 / 图表 / 定时任务 / MES 侧页面 | 与 M69/M70/M71/M72 同一取舍 |
| 历史时点反算（任意 asOf 重算折旧链） | 同 M72 D10，只支持期末日 |
| 与 1405 的差异自动调平 | 差额要人看（见 D1 与 §7 Q3），系统不替财务抹平 |

---

## 3. 决策

### D1 账面成本用「流水累计净额」，不用台账 `quantity × cost_price`

跌价准备是**备抵总账**，它的对立面必须是**总账里的存货金额**。总账存货 = 1405+1403+1406+1408（+5001/5002/5101 在制品），而它与「流水累计净额」同源（M40 估值表 `totalAmount` 就是拿它对 1405 对账的）。

若用 `inv_stock.quantity × cost_price`，真机两者已差约 −896.2（坑 40/75：MES 完工/领料、盘点/修正等历史未记账业务 + 调拨成对 ±）。用台账口径会造出「计提了一个总账里不存在的账面价值」的假差额，且差额永久对不平。

**落实**：新增 `ImpairmentMapper.selectStockByMaterial(asOfDate)`，SQL 复刻 `selectValuation` 的金额表达式，但**只按 `material_id` 分组**（去掉 warehouse/batch 维度），且 **不加 HAVING**（期末已发完的物料 `total_qty=0` 也要返回，由 Java 判定 `qty<=0` 跳过——坑 47 的教训：取数层提前过滤会让 Java 侧计数成死代码）。

### D2 数量取全桶，另给非限制量

跌价面对**全部存货**（含 UNRESTRICTED / QC / BLOCKED），所以 `qty = SUM(quantity)`（全部状态）。
但财务还要知道「能动用的有多少」，所以另取 `unrestricted_qty`（`stock_status IS NULL OR = 'UNRESTRICTED'`）单列展示，**不参与计提计算**。

### D3 单项计提，不互相抵消

`应计提(物料) = max(0, cost_amount − nrv_amount)`，逐物料取 max 后汇总。
不允许「A 物料赚、B 物料亏，净额为 0 就不用提」——那会让该清的库存被盈利物料掩盖。

### D4 NRV 单价按「减法四项」，不做百分比

```
nrv_price   = estimated_price − selling_expense − tax_amount − further_cost
nrv_amount  = nrv_price × qty
```

四项都是**单位（每件）金额**，不是「率」。理由：比率要指定分母（售价？成本？），而销售费用率的分母在不同企业口径不同，一旦写死就是争议源。财务直接填「每件大约要花多少销售费用/税费/还要投多少加工费」更贴近实操，也更好解释。
`nrv_price` 允许为负（极端滞销品），此时 `nrv_amount` 为负 → 应计提 = 全额成本 + 那部分，仍取 `max(0, ...)` 保证不出现「负的应计提」。

### D5 估计售价走**四级取价链**，且**任何一级都取不到时必须跳过并计数**（本里程碑最重要的守卫）

按下列顺序取 `estimated_price`，命中即止，并记 `price_source`：

| 级 | 来源 | `price_source` | 适用 |
|---|---|---|---|
| 1 | 行内手工填（`DRAFT` 下可改） | `MANUAL` | 财务明确知道残值/清仓价 |
| 2 | `base_material.sale_price > 0` | `SALE_PRICE` | 主数据维护了标准售价 |
| 3 | 近 12 个月**实际销售加权平均成交单价**：`Σ(sales_delivery_item.amount) / Σ(quantity)`，条件是 `sales_delivery.status='APPROVED'`、`deleted=FALSE`、`delivery_date >= asOf − 12 月`、`price > 0` | `DEAL_AVG` | 有真实销售但没维护标准售价（中小企业主流情况） |
| 4 | 该物料**最近一次**已审核出库成交价（不限时间） | `DEAL_LAST` | 老物料，近 12 月没卖过 |
| — | 四级全部取不到 | `null` | → **跳过**，进 `skipped`，原因 `NO_SALE_PRICE` |

**为什么必须分级**：事实 22 —— 真机 16 个物料只有 1 个有 `sale_price`。只认主数据 = 15 个全跳过（功能空转）；把 0 当 NRV = 15 个全额计提（利润凭空蒸发 7.5 万）。加权均价照顾「有销售无主数据」的主流情况，`DEAL_LAST` 兜住「很久没卖」。

**为什么用加权均价而不是「最近一次」**：最近一次常是尾单/促销/样品价（真机就有 0 元赠品单的先例，坑 60），单笔失真；加权均价用 `Σ金额 / Σ数量` 算，天然忽略 0 元行为（0 元行 `amount=0` 但 `quantity>0` 会拉低均价，所以 SQL 里要 `price > 0` 过滤，不是 `amount > 0`）。

**跳过的三条硬规则（不变）**：
1. 取不到价 → 不进计提行，进 `skipped` 清单（物料编码/名称/结存成本/原因）。
2. 单据头 `skipped_count`，前端黄色提示条列出被跳过物料。
3. 全部被跳过（`itemCount==0 && skippedCount>0`）→ 抛 10001「没有可计提的物料：全部物料都取不到估计售价（主数据售价为空且无销售记录）」，不落空单。

`price_source` 进明细行并在前端显示成小标签（`主数据售价` / `近12月均价` / `最近成交` / `手工`），**财务必须看得见这个价从哪来** —— 一个 100 元的估计价来自「主数据」还是「去年一笔尾单」，跌价结论的可信度完全不同。

### D6 已有余额读 1471 贷方余额，delta 决定方向

```
previous_provision = −balance(1471, as_of)                     // 用 subjectBalance 的 balance 字段，贷方余额取负号变正
required_provision = Σ max(0, cost − nrv)                      // 应有余额
delta = required_provision − previous_provision
```

- `delta > 0` → 计提：`借 6702 / 贷 1471`，金额 `delta`，摘要「计提存货跌价准备 yyyy-MM」
- `delta < 0` → 转回：`借 1471 / 贷 6702`，金额 `|delta|`，摘要「转回存货跌价准备 yyyy-MM」
- `delta == 0` → **不出凭证**，单据直接置 `POSTED` 并记 `voucher_id = null`（坑 45：0 金额不要塞给 `FinanceService.post`，它会被「每条分录必须有且仅有一个正数金额」拒掉）

`previous_provision` 在**生成 DRAFT 时**快照进单据头（`previous_provision` 列），避免「生成后、记账前有人手工调了 1471」导致 delta 与凭证不符——记账时**重新算一次**并与快照比对，不一致抛 10001「期间内 1471 余额已变动（快照 X / 实取 Y），请重新生成」。

### D7 一张期间一张有效单，靠部分唯一索引

`CREATE UNIQUE INDEX uk_fin_impairment_period ON fin_inventory_impairment(tenant_id, period) WHERE deleted = FALSE AND status <> 'CLOSED'`

- 已 `POSTED` 的期间**不能再生成**（要改只能先作废→但那会让 1471 挂账 → 所以规则是：`POSTED` 后该期间锁死，调整走下期）。
- 生成接口语义：该期间已有 `DRAFT` → **重算覆盖**（删旧行、插新行、更新头汇总）；没有 → 新建；已有 `POSTED` → 抛 30002「该期间已记账，调整请在下期处理」。

### D8 销售时不单独结转跌价准备（**明确记为准则差异**）

准则（CAS 1 第 19 条 / IAS 2.34）要求：已计提跌价的存货销售时，同时结转跌价准备、冲减营业成本。

本系统：**不逐笔结转**，靠下期「按剩余结存重算应有余额」自动释放。数学上：
- 物料卖光 → 下期 `cost_amount = 0` → `required = 0` → `delta = − previous` → 全额转回 ✓ 1471 不挂账
- 物料卖一半 → 下期应有余额按剩下一半算，delta 自动含「已售部分该释放的准备」 ✓

**差异只有一个行项**：释放时贷记 **6702 资产减值损失**，而准则要求贷记 **6401 主营业务成本**。**净利润完全相同**，只是利润表里「资产减值损失」和「营业成本」两行的分布不同。

为什么不逐笔结转：需要在每次出库时按「该物料准备余额 / 结存数量」比例分摊，而结存数量与准备余额在期间内会被多次操作改动，比例随时漂移；中小企业财务对「主营成本少 300 块而减值损失多 300 块」不敏感，但对「每张出库单都多一条分录、且金额算不准」极其敏感。**SAP 用价差（price difference）处理这件事，本质也是把差异归集到期末，不是逐笔。**

前端在页面底部有一行小字说明这件事，不藏。

### D9 状态机

```
DRAFT ──post──> POSTED     （写 voucher_id/no，锁死）
  └────close──> CLOSED     （作废，仅 DRAFT；行保留但 deleted=true）
```

- `POSTED` 不允许改行、不允许删、不允许再 post（幂等：已 POSTED 直接返回既有单）。
- `CLOSED` 释放期间，可重新生成。

### D10 期间守卫前置到生成，且**只允许对已结束的期间计提**

`generate` 时依次校验：
1. `period` 格式合法（`yyyy-MM`）；
2. `as_of_date = 该期间最后一天`；
3. **`as_of_date <= 今天`**，否则抛 10001「yyyy-MM 尚未结束，不能计提跌价准备（期末账面价值尚未确定）」；
4. `finPeriodService.requireOpen(asOfDate)`，已关账抛 30004。

**第 3 条是本系统唯一的守卫**：事实 20 已确认 `FinanceService.post` 不校验「凭证日期不得晚于今天」，它允许过账到未来日期。所以如果不在 `generate` 拦，用户可以给 2027-06 计提一张跌价凭证并过账，而那时存货根本还没发生。

**第 3 条的实务含义**：月中不能对本月的期末计提。真机当前 12-24，只能对 **2026-11** 计提（真机 2026-11 状态 OPEN，可验收）；12 月的计提要等到 1 月。这与会计实务一致（月结在次月做），前端期间选择器默认选「上一个已结束月份」。

守卫放 `generate`（入口）而不是 `post`（出口）的理由：`post` 时已经落了一张 DRAFT 单 + N 行明细，用户看到「记账失败」还得回去删单；**入口规则就该在入口挡**。

### D11 资负表：1471 加进「存货」行

`new RowDef(ASSET, CURRENT, "存货", List.of("1403","1405","1406","1408","5001","5002","5101","1471"), false)`

靠 1602/1702 同款机制自动抵减（贷方余额为负），**不写特判**。
加进 ROWS 同时解决「未映射」提示（事实 5）。

### D12 间接法：1471 加进 `INVENTORY_CODES`

计提跌价是**无现金凭证**（借 6702 贷 1471），若 1471 不在清单里，它会掉进「其他」行——「其他」行是给「账没分类清楚」的科目兜底的，而 1471 的分类是明确的（存货类营运资本，经营活动）。加进 `INVENTORY_CODES` 后：
- 计提期间：存货类科目（1405… + 1471 贷方负数）合计下降 = 经营现金流的加回项 ✓
- 转回期间：反向 ✓

**注意**：`INVENTORY_CODES` 目前**不含 1408/5101**（事实 6），这是 M52 时期的既有缺口，**本里程碑不顺手补**——补它会让历史期间的间接法数字变化，属于「改口径」而不是「加功能」。记入 §8 遗留项。

### D13 关账检查加 `IMPAIRMENT_NOT_PROVISIONED`（WARN）

判据：`期末存货结存金额 > 0` 且 `该期间没有 POSTED 的计提单` → WARN，提示「本期存货有结存但未计提跌价准备（如确认无需计提可忽略）」。

- 为什么 WARN 不是 BLOCK：确实可能有「全部物料都涨价」的月份，强制 BLOCK 会逼财务造一张 0 金额单。
- **同时必须加进 `PeriodCloseCheck.ALL_CODES`**（事实 16）：不加进去，`PeriodCloseChecklistService` 会把「系统缺少检查项」当异常报出来，而这个检查项永远不出现，用户看到的是「全绿」——假的绿（坑 55 同族：新增一种「注册表驱动」的东西，注册表本身也要登记）。

### D14 权限

- `fin:impairment`：页面 + 生成/改行/作废/查总览
- `fin:impairment:post`：记账（与 `fin:asset:depreciate` 同级别的「会动总账」的动作单独授权）

迁移里**动态取号**：`(SELECT COALESCE(MAX(id),0) FROM sys_permission) + ROW_NUMBER() OVER (ORDER BY ...)`，**一行一条 INSERT**（坑 48 + 坑 56）。
角色授权：给 ADMIN（`sys_role.id=1`）授权，`NOT EXISTS` 幂等。

### D15 金额精度与判零

- 一律 `NUMERIC(18,4)` / `BigDecimal`，`RoundingMode.HALF_UP` 保留 4 位。
- `cost_price = cost_amount / qty`（qty>0 才除，4 位）。
- `delta.signum() == 0` 不出凭证（D6）。
- 行 `impairment_amount` 一律 `max(0, ...)`，不出现负数行。

### D16 分组键是 `material_id`，不是 `material_code`

物料编码允许改，`material_id` 是稳定键。行的唯一索引 `(tenant_id, impairment_id, material_id)`。
展示用的 `material_code/name/unit/category` 在生成时**快照进行**（历史单据不能因为主数据改名而变化——与坑 58 的「展示字段」不同：这里是快照，不是回填）。

### D17 `estimated_price` 覆盖的持久化

行内改的四项（`estimated_price/selling_expense/tax_amount/further_cost`）在 `DRAFT` 状态下可改，改完立即重算 `nrv_price/nrv_amount/impairment_amount` 与该行贡献的汇总。
**但「重算整单」（`generate` 重跑）会覆盖手工值**——这是刻意的：重算意味着「重新取一次结存」，此时手工参数是否还有效无法判断。
前端在「重新生成」按钮上加确认弹窗，文案写明「手工填写的估计售价/费用会被重置」。

---

## 4. 数据与接口

### 4.1 V72 迁移

```sql
-- 科目（动态取号，不写死 id）
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, version, deleted)
VALUES ((SELECT COALESCE(MAX(id),0)+1 FROM fin_account), 0, '1471', '存货跌价准备', 'ASSET', 'ENABLED', FALSE, 0, FALSE);
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, version, deleted)
VALUES ((SELECT COALESCE(MAX(id),0)+1 FROM fin_account), 0, '6702', '资产减值损失', 'EXPENSE', 'ENABLED', FALSE, 0, FALSE);
```

> 两条必须分开写（一条语句插两行 + 同一个子查询取号 = 同号撞主键，坑 56）。

两张表结构见 §3 D7/D16 与下列字段清单：

`fin_inventory_impairment`：`doc_no / period(yyyy-MM) / as_of_date / status / total_cost_amount / total_nrv_amount / required_provision / previous_provision / delta_amount / item_count / skipped_count / voucher_id / voucher_no / posted_by / posted_time / remark` + `BaseEntity` 全套。

`fin_inventory_impairment_item`：`impairment_id / material_id / material_code / material_name / unit / category / qty / unrestricted_qty / cost_amount / cost_price / estimated_price / price_source / selling_expense / tax_amount / further_cost / nrv_price / nrv_amount / impairment_amount / remark` + `BaseEntity` 全套。

单据号：`IP + yyyyMMdd + 4 位流水`，取号必须走「含已删行」的自定义 `@Select`（坑 17）。

### 4.2 取数 SQL（`ImpairmentMapper`）

```sql
-- 期末结存（按物料，流水口径；不加 HAVING）
SELECT t.material_id,
       COALESCE(SUM(t.quantity), 0) AS qty,
       COALESCE(SUM(CASE WHEN t.stock_status IS NULL OR t.stock_status = 'UNRESTRICTED'
                         THEN t.quantity ELSE 0 END), 0) AS unrestricted_qty,
       COALESCE(SUM(CASE WHEN t.quantity > 0 THEN COALESCE(t.cost_amount,0)
                         WHEN t.quantity < 0 THEN -COALESCE(t.cost_amount,0)
                         ELSE COALESCE(t.cost_amount,0) END), 0) AS cost_amount
FROM inv_transaction t
WHERE t.deleted = FALSE
  AND COALESCE(t.trans_time, t.created_time) < #{toTime}   -- 开区间上界
GROUP BY t.material_id
```

物料主数据 + 取价链（finance 不依赖 base/sales 模块，直查表，同 fact 12）：

```sql
SELECT m.id AS material_id, m.code, m.name, m.unit, m.category, m.sale_price,
  -- 三级：近 12 月加权均价，**扣掉已退货量**（退货不回减 amount 是坑 51 的口径，这里必须自己算净额）
  (SELECT CASE WHEN SUM(di.quantity - COALESCE(di.returned_qty,0)) > 0
               THEN (SUM(di.amount) - SUM(COALESCE(di.returned_qty,0) * di.price))
                    / SUM(di.quantity - COALESCE(di.returned_qty,0)) END
     FROM sales_delivery_item di JOIN sales_delivery d ON d.id = di.delivery_id
    WHERE di.material_id = m.id AND di.deleted = FALSE AND d.deleted = FALSE
      AND d.status = 'APPROVED' AND di.price > 0
      AND d.delivery_date >= #{from12m} AND d.delivery_date < #{toDate}) AS avg_price,
  -- 四级：最近一次成交价（不限时间）
  (SELECT di.price FROM sales_delivery_item di JOIN sales_delivery d ON d.id = di.delivery_id
    WHERE di.material_id = m.id AND di.deleted = FALSE AND d.deleted = FALSE
      AND d.status = 'APPROVED' AND di.price > 0 AND d.delivery_date < #{toDate}
    ORDER BY d.delivery_date DESC, di.id DESC LIMIT 1) AS last_price
FROM base_material m
WHERE m.deleted = FALSE
```

`toDate = as_of_date + 1 天`（历史时点取价，防止把期末之后的价格算进期末）。`from12m = as_of_date - 12 月`。

### 4.3 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/v1/finance/impairment/generate?period=2026-12` | `fin:impairment` | 生成/重算 DRAFT |
| GET | `/api/v1/finance/impairment/overview?period=2026-12` | `fin:impairment` | 总览（含待处理清单） |
| GET | `/api/v1/finance/impairment/list` | `fin:impairment` | 单据列表（period/status 筛选 + 分页） |
| GET | `/api/v1/finance/impairment/{id}` | `fin:impairment` | 详情 + 行 |
| PUT | `/api/v1/finance/impairment/{id}/item/{itemId}` | `fin:impairment` | 改四项参数（仅 DRAFT） |
| POST | `/api/v1/finance/impairment/{id}/post` | `fin:impairment:post` | 记账 |
| POST | `/api/v1/finance/impairment/{id}/close` | `fin:impairment` | 作废（仅 DRAFT） |

### 4.4 凭证

`bizType = "INVENTORY_IMPAIRMENT"`，`bizId = 单据 id`，`bizNo = doc_no`，`voucherDate = as_of_date`。

`delta > 0`：
```
借 6702 资产减值损失   delta
贷 1471 存货跌价准备   delta
```
`delta < 0`：借贷反过来，金额 `|delta|`。

**两条分录都必须 `signum() > 0`**（坑 35）。

---

## 5. 前端（`views/finance/Impairment.vue`）

- 顶部：期间选择（`el-date-picker type="month"`，**默认「上一个已结束月份」**——D10 只允许对已结束期间计提）+ 按钮组「生成/重新生成」「记账」「作废」
- 三张指标卡：`账面成本` / `可变现净值` / `应计提（含已有余额与差额）`
- 黄色提示条：`skipped_count > 0` 时列出被跳过物料，文案「有 N 个物料取不到估计售价（主数据售价为空且无销售记录），未参与计提，请补主数据或行内手工填写」
- 明细表 11 列（定宽总和守 **1180px**，按坑 43/59 预算）：
  | 列 | 宽 |
  |---|---|
  | 物料编码 | 130 |
  | 物料名称 | 160 |
  | 单位 | 56 |
  | 结存数量 | 88 |
  | 账面成本 | 110 |
  | 单位成本 | 96 |
  | 估计售价（含来源小字） | 116 |
  | NRV 单价 | 100 |
  | NRV 金额 | 110 |
  | 应计提 | 110 |
  | 备注 | 104 |
  合计 1180。
- 「估计售价」列在 DRAFT 下是 `el-input-number`，失焦即调 `PUT item` 并刷新汇总；POSTED/CLOSED 显示文本。
- **价格来源不单独占列**，做在「估计售价」单元格内的小字（`主数据售价` / `近12月均价` / `最近成交` / `手工`），`DEAL_LAST` 加 tooltip「取自历史最后一次已审核出库，可能已过时」。理由：再加一列会挤掉备注（坑 59：列不够先问能不能合并）。
- 行内其余三项（销售费用/税费/至完工成本）收在**行展开**里（`el-table` 的 `type="expand"`），避免再加 3 列。
- 底部小字：D8 的准则差异说明 + 「合计口径：全部物料（含质检/冻结），非限制量仅展示」。

---

## 6. 测试口径（`InventoryImpairmentTest`，预计 25 例）

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | 取不到价的物料全跳过 | `itemCount=0`、抛 10001、不落单 |
| 2 | 部分物料取不到价 | `skippedCount=1`、`itemCount=N-1`、总览 `skipped` 里有编码 |
| 3 | 取价优先级：主数据 > 均价 > 最近成交 | 三种都造，断言各自 `priceSource` |
| 4 | 主数据无售价、近 12 月有成交 | 走 `DEAL_AVG`，单价 = Σ金额/Σ数量 |
| 5 | 主数据无售价、近 12 月无成交、历史有成交 | 走 `DEAL_LAST`，单价 = 最近一次 |
| 6 | 0 元赠品行不污染均价 | 造一条 `price=0`，均价不被拉低 |
| 7 | 期末之后的成交价不算进来 | 造 asOf 之后的出库，均价/最近价都不变 |
| 8 | 单一物料跌价 | `impairment = cost − qty×nrvPrice`，4 位精度 |
| 9 | 单一物料 NRV > 成本 | 应计提 0，不出现负行 |
| 10 | 两项物料一亏一赚 | **不允许互相抵消**（亏的全额提） |
| 11 | 首次计提出凭证 | 借 6702 / 贷 1471，金额 = 应计提 |
| 12 | 二次计提差额方向 | 应计提下降 → 借 1471 / 贷 6702 |
| 13 | delta = 0 不出凭证 | `voucherId=null`、`status=POSTED` |
| 14 | 已 POSTED 再 generate | 抛 30002 |
| 15 | 已 POSTED 再 post | 幂等返回既有单，不重复凭证 |
| 16 | DRAFT 改售价重算 | 行 `nrvPrice` 变、头 `deltaAmount` 同步变、`priceSource=MANUAL` |
| 17 | generate 覆盖手工值 | D17 语义（改回自动来源） |
| 18 | 期间已关账 generate | 抛 30004 |
| 19 | as-of 晚于今天 generate | 抛 10001（本月未结束不能计提） |
| 20 | 一张期间一张有效单 | 唯一索引 + 重算覆盖 |
| 21 | 作废后重新生成 | CLOSED 释放期间 |
| 22 | 物料卖光 → 全额转回 | `delta = −previous`、1471 归零 |
| 23 | 资负表存货行含 1471 | 存货行金额 = 原值 − 1471 |
| 24 | 间接法 1471 不进「其他」行 | 计提期经营活动净额不受「其他」影响 |
| 25 | 关账检查项出现且能通过 | `IMPAIRMENT_NOT_PROVISIONED` 在 `ALL_CODES` 里、POSTED 后转 OK |

必跑回归：`BalanceSheetTest`、`CashFlowIndirectTest`、`PeriodCloseChecklistTest`、`FixedAssetTest`（同类「备抵科目 + 期末凭证」路径）。

---

## 7. 自审

**Q1：为什么不用「期末结存数量 × 主数据成本价」算账面成本？**
主数据的 `purchase_price` 是**计划价/参考价**，不是实际成本；实际成本在流水里（先进先出/移动平均由 inv 模块负责）。用主数据价会造出与 1405 无关的第二个存货金额。—— 见 D1。

**Q2：`SUM(SIGNED_AMOUNT)` 与 `inv_stock.quantity × cost_price` 差 896 那部分，会不会让跌价计提失真？**
不会失真，但会对不上「库龄报表的金额」。差别在于：估值/总账口径认为「有 896 的业务没记账」（`unbookedAmount`），台账口径认为「货已经在库里了」。跌价的对立面是**总账**，所以必须跟总账走。这个差在 M40 的估值表里已经有专门的 `unbookedAmount` 列解释，跌价页面用同一句话引导用户去看估值表，不重复造第三个数字。

**Q3：那如果流水口径的存货金额是 0（全部业务都未记账），是不是就不用计提？**
是——账面价值为 0 就无从跌价。但这说明「记账链路有缺口」，不是跌价的问题。§4.4 的总览接口在 `total_cost_amount == 0 && qty > 0` 时给黄色提示「流水口径账面成本为 0，请先检查未记账流水（见存货估值表）」。

**Q4：`1471` 是贷方科目，但 `fin_account` 没有「方向」列，怎么保证余额取号正确？**
`subjectBalance` 是按「借贷轧差」算余额的（借 − 贷），资产类贷方余额天然是负数。所以 `previous_provision = −balance` 一处取负即可，不需要方向列。

**Q5：转回要不要设上限？**
准则规定「转回后账面价值不得超过原成本」，而 `required = Σ max(0, cost − nrv)` 天然 ≤ `cost` 合计，`delta` 下限是 `−previous`（把准备全放掉），不会出现「准备为负」或「账面低于 NRV 又高于成本」。—— 数学上已闭合，不需要额外守卫。

**Q6：能不能对「同一个物料在两个仓」分别计提？**
不能。跌价是存货项目的属性，不是仓库的属性。同物料在主仓库按 100 元算、在备仓按 90 元算，会造出「同一个东西两个价」的荒谬结论。—— 见 D1/D16 的 `material_id` 分组。

**Q7：`generate` 重算要不要保留用户已填的 `estimated_price`？**
不保留（D17），但要在 UI 上明确告知。若保留，会出现「用户上个月手工填了 5 元，这个月货换了一批，仍然按 5 元算」——静默错误比重新填更糟。

**Q8：为什么关账检查用 WARN 不用 BLOCK？**
见 D13。另外：如果 BLOCK，测试用例 20 就必须造一张真实计提单才能关账，会让所有历史的『关账』用例（`FinPeriodTest` 等）全部变红——**给已有流程加硬拦，等于给过去所有测试加前置条件**。

**Q9：`skipped` 清单要不要落库？**
不落独立表。落进单据头的 `skipped_count` + 总览接口实时算（生成时也算一次存 JSON？——**不存 JSON**，本项目没有 JSON 列的先例，且总览是实时查询，重算成本 = 一条 SQL）。详情页的 skipped 清单每次实时查（成本可接受：物料表几百行）。**代价**：POSTED 后如果补了售价，详情页的 skipped 清单会变空——这是对的（问题解决了），但 `skipped_count` 仍是历史快照。前端在 POSTED 状态下只展示 `skipped_count` 数字、不展示清单，避免两处不一致。

**Q10：`as_of_date` 用期间末还是期末结账日？**
期间末（`yyyy-MM` 的最后一天）。企业月结通常在次月初做，但账面价值的时点必须是期末，否则跨期。—— 与 M72 `asOf` 只允许今天的取舍不同：M72 是**查询**报表（要看当前），M73 是**记账单据**（必须锚在期末）。

**Q11：为什么 `1471` 不放「其他流动资产」或单开一行？**
备抵科目必须与被备抵科目**同行抵减**才是「净额列示」（准则要求存货按净额列示）。单开一行会让资产合计虚高、且用户要自己做减法。—— 与 1602 在「固定资产」行内抵减完全一致（事实 4）。

**Q12：`FinanceService.PERIOD_CLOSED_EXEMPT` 要不要加这个新 bizType？**
**不加**。那个集合只允许 `PERIOD_CLOSING`（结转损益必须能往已关账期间写，因为它就是关账动作本身）。跌价计提必须在开放期间做，加了就等于允许往已关账月份补凭证，破坏关账的意义。（D10 已经把守卫前置到 generate。）

**Q13：如果 1471 已有人工录入的余额（期初余额录入里填了 1471 期初），D6 会怎样？**
`previous_provision` 会读到那个余额，`delta` 自然是「补到应有余额」，这是正确行为——期初录入的跌价准备就是这个期间开始时的已有准备。**不需要特判**，M34 期初余额本来就支持任意科目。

**Q14：为什么主数据售价排在「历史成交均价」前面？历史价不是更真实吗？**
准则要的 NRV 是「**估计**售价」，是**前瞻**（管理层对未来能卖多少钱的判断），不是历史。主数据 `sale_price` 就是企业对外声明的定价，语义上正好是「估计售价」。历史成交价只反映过去，价格下行时它偏高（少提跌价）、价格上行时偏低（多提跌价），所以只能作为「没有声明价时」的代理。—— 顺序是「声明 → 近 12 月 → 最近一次 → 放弃」，可信度递减，且每一级都在 `price_source` 里如实标出，财务看得见。

**Q15：加权均价要不要按退货扣减？**
要（见 §4.2 SQL 已扣）。退货在 M44 是 `returned_qty` **增量**、不回减 `amount`（坑 51 的口径），如果直接 `SUM(amount)/SUM(quantity)`，一单卖了 100 卖 50 元、退了 90 件，均价还是 50 元 —— 完全失真。所以分子分母都要扣：`(Σamount − Σ returned_qty×price) / Σ(quantity − returned_qty)`，分母 ≤ 0 时返回 NULL 让取价链继续往下走。

**Q16：`DEAL_LAST` 不限时间，会不会取到三年前的价？**
会。但加时间上限的代价是「很久没卖的呆滞品直接无价可用」——而呆滞品恰恰是最需要计提跌价的。两害相权：**让它有个（可能过时的）价，并如实标注来源为「最近成交」，比让它提不出来更好**。前端在 `DEAL_LAST` 标签上加 tooltip「该价取自历史最后一次已审核出库，可能已过时，建议核对或手工填写」。**不做时间窗**，因为找不到有依据的窗口长度（12 月？24 月？都是拍脑袋），拍一个数字反而会让人以为它是准则要求。

**Q17：`generate` 每次都全量重取结存，几百个物料会不会慢？**
两条 SQL + 一次主数据查，都是单表/双表聚合，真机 16 物料 317 条流水是毫秒级；十万级流水的企业级量级也只是一次索引扫描（`inv_transaction` 有 `material_id` 索引）。**不做增量**：增量要维护「期末快照 + 增删改流水」的同步，复杂度远超收益，且一旦漂移就是错账。

**Q18：`subjectBalance` 不剔除结转凭证（坑 67），读 1471 余额会不会被带偏？**
不会，1471 是**例外情形**：期末结转损益只动 6 开头科目与 4103，年度结转只动 4103/4104，都不碰 1471。**已核验 `subjectBalance(null, asOf)` 的余额方向**：1471 的 `category='ASSET'` → `balance = Σ借 − Σ贷` → 贷方余额为负 → `previous_provision = −balance` 一步取负即正（`FinanceService:259-268`）。所以直接调 `subjectBalance(null, asOf)` 取 `balance`，**不另写 SQL**。

---

## 8. 影响面与遗留

| 文件 | 改动 |
|---|---|
| `BalanceSheetService` | 存货行 `List.of(...)` 末尾加 `"1471"`（D11） |
| `CashFlowIndirectService` | `INVENTORY_CODES` 加 `"1471"`（D12） |
| `PeriodCloseCheck` | 加常量 `IMPAIRMENT_NOT_PROVISIONED` + 进 `ALL_CODES`（D13） |
| `FinanceService` | 加 `BIZ_TYPE_INVENTORY_IMPAIRMENT` 常量（D6） |
| `AGENTS.md` | M73 进度段 + 新坑（按 128 起续号） |

**遗留（记录不做，不静默）**：`INVENTORY_CODES` 缺 `1408`/`5101` 是 M52 既有缺口（D12 末尾）；补它需要单独一个「改口径」里程碑，因为它会改变历史期间间接法数字。

---

## 9. 交付记录

| 步骤 | 状态 | 证据 |
|---|---|---|
| 设计文档 | **完成** | 本文件，D1–D17 + Q1–Q18；起草期实测推翻两个会翻车的假设（见 D5 四级取价链、D10 日期守卫前置） |
| V72 迁移 | **完成** | 科目 1471/6702 + `fin_inventory_impairment` / `fin_inventory_impairment_item` + 权限 `fin:impairment`（MENU）/`fin:impairment:post`（BUTTON）+ ADMIN 授权；全部动态取号、一行一条 INSERT（坑 48/56）；真机 Flyway 已执行 |
| 后端 | **完成** | `InventoryImpairmentService`（generate/overview/detail/list/updateItem/post/close）+ `ImpairmentMapper`（一条取数 SQL）+ 5 DTO + Controller + `ImpairmentNotProvisionedCheck`（WARN，order 90）；既有代码改 5 处：`FinanceService` bizType、`BalanceSheetService` 存货行加 1471、`CashFlowIndirectService.INVENTORY_CODES` 加 1471、`PeriodCloseCheck` 常量 + ALL_CODES |
| 测试 25 例 | **完成** | `InventoryImpairmentTest` 25 例全绿（87s）：取价链 7 / 计提计算 3 / 记账 3 / 状态与期间守卫 9 / 对外口径 3 |
| 前端 | **完成** | `views/finance/Impairment.vue`（四张指标卡 + 跳过清单 + 明细表 + 改价弹窗 + 历史单据抽屉）、`api/finance.ts` 7 个函数、`router/index.ts`、`views/layout/Index.vue` 菜单（坑 49 三处齐改）；`vue-tsc` 与 `vite build` 均通过 |
| 真机验收 | **完成** | 可计提期间 2026-11（OPEN；2026-12 未结束，按 D10 不可计提）。造数 IMP-E2E1（200 件/2000 元/售价 8）+ IMP-E2E2（50 件/500 元/无价无成交）→ 预演 2000/1600/400/跳过 1 → 生成 IP20261224001 → 改价 5/0.5/0.5 得 NRV 4、应计提 1200 → 重算覆盖回 400 → 记账 PZ20261224-107（借 6702 400 / 贷 1471 400，**凭证日期 2026-11-30**）→ 幂等再 post 返回同凭证 → 已记账再 generate 得 30002 → 资负表 11-30 存货行 **33.6065 = 433.6065 − 400** 且 `balanced=true` → 间接法「存货的减少」**400**、「其他」为空、`diff=0` → 关账检查项 `IMPAIRMENT_NOT_PROVISIONED` 出现在第 10 项。验收后造数已逻辑删除，账回到 433.6065 |
| 浏览器回归 | **完成** | `e2e/m73-impairment.mjs` **35 OK / 0 FAIL**；5 张截图 `m73-01-overview` … `m73-05-history-drawer` |
| 文档同步 | **完成** | `AGENTS.md` 加 M73 段 + 坑 128~130；`e2e/README.md` 登记 m73 |
| 提交推送 / CI | **完成** | 见仓库提交记录 |

### 真机验收的关键数字（可复核）

| 口径 | 数值 | 说明 |
|---|---|---|
| 期末账面成本 | 2,000.00 | 流水 `quantity>0` 取 `cost_amount`、`quantity<0` 取负，累计净额 |
| 可变现净值 | 1,600.00 | 200 件 × 主数据售价 8 |
| 应有余额 | 400.00 | `max(0, 2000 − 1600)`，只有 IMP-E2E1 一行 |
| 跳过物料 | 1 个 | IMP-E2E2：`sale_price=0`、无成交 → 四级取价链全空（**不是 NRV=0**） |
| 凭证 | 借 6702 400 / 贷 1471 400 | `voucher_date = 2026-11-30`（期末日，不是录入日） |
| 11-30 存货行 | 33.6065 | 1405 余额 433.6065 − 1471 备抵 400 |

**一处口径差异**（不是 bug，说明清楚）：真机 9-01 有期初库存凭证（1405 = 433.6065），但 `inv_transaction` 在 11-30 之前没有任何行，所以关账检查项按「流水口径」判「期末无存货结余」而 PASS——这与跌价页面同口径（D1 明确要求），差的那部分属于 M54 期初流水缺口，由 `OPENING_STOCK_MISMATCH` / `UNBOOKED_STOCK` 报。
