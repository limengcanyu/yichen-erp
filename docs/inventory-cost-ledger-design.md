# M40 存货成本明细账与结存估值

> 状态：设计待确认（2026-12-21）
> 迁移：**无**——不建表、不加列，下一个可用版本号仍为 V50
> 对标：SAP `MB51` / `MB5B` / `MB5L`、用友 U8「存货核算-明细账 / 收发存汇总」、金蝶「材料成本明细账」、Odoo `stock.move` + `stock.valuation.layer`

---

## 1 为什么做

### 1.1 现在的三处空白

存货成本这条链，ERP 侧能「算」但不能「查」：

| 已有的东西 | 能回答的问题 | 回答不了的 |
|---|---|---|
| `inv_stock`（物料 × 仓库 × 批次，一份移动加权 `cost_price`） | 现在这批货值多少钱 | 这批为什么是这个价 |
| `inv_transaction`（`quantity` 正入负出、`cost_amount` 正数、`balance_qty`） | 某天动过哪些货 | 每一笔的结存金额是多少 |
| `inv_stock_daily`（物料 × 日期，`stock_value`） | 某物料某天值多少钱（跨仓合计） | 钱在哪几个仓库/批次上，质检与冻结占多少 |
| `turnover` 报表（顺带返回 `stockQty` / `stockValue`） | 哪些物料转得慢 | 数量金额式明细、与总账对账 |
| 资产负债表「存货」行 = 1405 余额 | 存货一共多少钱 | **这 5 万由哪些物料构成** |

三处空白，都是财务/审计的第一问：

1. **逐笔成本明细账不存在**。采购入库 10 元/件、MES 完工入库 12 元/件、成本重估调了 300 元，台账单价变成 11.4——但没有任何界面能让人一笔一笔看回去。SAP 里这是 `MB51`，用友里是「存货核算-明细账」，本项目一个 `inv_transaction` 查询接口都只按单据维度，没有「物料 + 区间」的账页形态。
2. **存货估值没有明细，也没有与总账对账**。资产负债表存货是 1405 一个总数，`unmapped[]` 机制只提示「哪个科目没配行」，但答不了「1405 内部构成」。财务月末要把 1405 和仓库账对上，现在只能手工导流水算。
3. **`balance_qty` 语义混乱，没人敢当结存列用**（见 §6-C2），所以明细账的「结存」列必须自己累加——这也解释了为什么至今没做，因为一动手就会踩这个坑。

### 1.2 与 MES 的边界

MES 负责**算成本**（材料 V28 / 完工 V29 / 人工 V30 / 制造费用 V31 → 通过 `cost-adjust` 回写 ERP 调整入库金额）。M40 负责**把已经算出来的成本摊开给人看**。**MES 零改动**。

---

## 2 对标与取舍

| 本设计 | SAP | 用友 U8 | 金蝶 K3 | Odoo |
|---|---|---|---|---|
| 成本明细账 `cost-ledger` | `MB51`（物料凭证清单）/ `MB5B`（库存收发存） | 存货核算 → 明细账 | 材料成本明细账 | `stock.move` + `stock.valuation.layer` 逐笔 |
| 结存估值表 `valuation` | `MB5L`（库存价值清单）/ `MC.9` | 存货核算 → 收发存汇总 | 库存收发存 | Inventory Valuation 报表 |
| 与总账对账 | `MB5L` vs `FS10N`（存货科目） | 存货与总账对账 | 总账对账 | `stock_landed_costs` 手工核 |

**刻意不对齐的部分**：

- **不做标准成本 / 计划成本 + 差异分摊**（SAP 的 5 种 `bewertungsklasse`、物料分类账 `ML`、用友的「计划价法 + 差异率」）。本项目只做**实际成本（移动加权）+ 与总账对账**——中小离散制造 90% 用实际成本，标准成本要先有 `base_material.std_cost` 主数据与差异科目，属于独立一轮（M41+）。
- **不做存货跌价准备**（1603），要期末逐物料测可变现净值，先有库龄。
- **不做成本还原/卷积**（材料 → 半成品 → 成品的成本逐层还原），要 BOM 成本滚加，MES 侧已按单层算，ERP 不重复。

---

## 3 范围

### 做

1. **成本明细账**：`GET /api/v1/reports/inventory/cost-ledger` —— 单物料（可加仓库/批次）在区间内的数量金额式账页：期初 → 逐笔 → 期末，每笔带结存数量与结存金额。
2. **结存估值表**：`GET /api/v1/reports/inventory/valuation` —— 截至 `asOf` 按「物料 × 仓库 × 批次」的结存数量（非限制/质检/冻结分列）、成本单价、结存金额，合计与 1405 科目余额对账。
3. **一个前端页** `/report/inventory-cost`，两个 tab（结存估值 / 成本明细账），复用权限 `report:analysis`。

### 不做（明确）

- 标准成本 / 计划成本、差异科目与期末差异分摊
- 存货跌价准备（1603）、可变现净值
- 存货库龄分析（按批次入库日分档，与 M38 应收账龄不是一回事）
- 成本还原 / BOM 成本卷积
- 出库已结转部分的成本追溯（M21-C 暂缓过的那条）
- 多币种 / 汇率折算
- 按仓库分账（台账按仓库存，但 1405 是账套级一个科目，不分账）
- 把流水写成会计凭证（流水与凭证没有一一对应，见 §6-C6）

---

## 4 数据模型

**不建表、不加列、不写迁移。**

| 数据 | 来源 | 说明 |
|---|---|---|
| 数量与金额 | `inv_transaction` 逐笔回放 | `quantity` 定方向，`cost_amount` 定金额 |
| 物料/仓库/批次名称 | `base_material` / `base_warehouse` / `batch_no` 原文 | 按 id 批量回填，不做 join |
| 1405 总账余额 | `FinanceService.subjectBalance(null, asOf)` 过滤 `code='1405'` 的 `balance` | report 已依赖 finance |
| 期初 1405 | `fin_voucher`(`biz_type='OPENING'`, `voucher_date<=asOf`) 的 1405 分录净额 | 单独查，不进 `subjectBalance` 差额计算 |

**为什么不加 `balance_amount` 列**：历史行回填只能靠「按当前口径重算」，而移动加权的历史单价不可精确复现（舍入已经发生）。回放是唯一与台账同源的方式，且单物料区间流水量级在千行以内，回放成本可忽略。

**为什么不用 `inv_stock_daily`**：它是「物料 × 日期」的跨仓汇总，没有仓库维度、没有三状态、且只存金额总额。用它做 asOf 估值会答不出「钱在哪几个仓库」，也无法分非限制/质检/冻结。本设计统一走流水回放。

---

## 5 接口契约

### 5.1 成本明细账

```
GET /api/v1/reports/inventory/cost-ledger
  materialId  必填
  warehouseId 可选
  batchNo     可选（不传=该物料所有批次合并成一条账页）
  from        可选，默认 to-89
  to          可选，默认今天
权限：report:analysis
```

```jsonc
{
  "materialId": 1, "materialCode": "MAT-001", "materialName": "钢板", "unit": "件",
  "from": "2026-09-24", "to": "2026-12-21",
  "warehouseId": null, "warehouseName": null, "batchNo": null,
  "openingQty": 100.0000, "openingAmount": 1000.0000,
  "lines": [{
    "transId": 1, "transTime": "2026-11-02T09:12:33",
    "docNo": "RK20261102-001", "transType": "PUR_IN", "transTypeName": "采购入库",
    "bizType": "PURCHASE_RECEIVE", "bizNo": "RK20261102-001",
    "quantity": 50.0000, "absQty": 50.0000, "direction": "IN",
    "unitCost": 10.0000, "costAmount": 500.0000,
    "balanceQty": 150.0000, "balanceAmount": 1500.0000,
    "stockStatus": "UNRESTRICTED", "qualityStatus": "QUALIFIED", "remark": null
  }],
  "closingQty": 150.0000, "closingAmount": 1500.0000,
  "stockQty": 150.0000, "stockAmount": 1500.0000,
  "qtyDiff": 0.0000, "amountDiff": 0.0000
}
```

- `quantity` 带符号（出库为负），`absQty` 是绝对值，`direction` 取 `IN` / `OUT` / `ADJUST`（`quantity=0` 的成本重估行）。
- `unitCost` = `|costAmount| / |quantity|`，`quantity=0` 时为 `null`。
- `stockQty` / `stockAmount` 是同维度 `inv_stock` 的实时结存，`qtyDiff` / `amountDiff` 是 `closing − stock`，**不平只报告不报错**。

### 5.2 结存估值表

```
GET /api/v1/reports/inventory/valuation
  asOf        可选，默认今天
  warehouseId 可选
  materialId  可选（查单个物料）
权限：report:analysis
```

```jsonc
{
  "asOf": "2026-12-21",
  "rows": [{
    "materialId": 1, "materialCode": "MAT-001", "materialName": "钢板", "unit": "件",
    "warehouseId": 2, "warehouseName": "原料仓", "batchNo": "DEFAULT",
    "qty": 100.0000, "qcQty": 10.0000, "blockedQty": 0.0000, "totalQty": 110.0000,
    "unitCost": 10.0000, "amount": 1100.0000
  }],
  "materialCount": 8, "lineCount": 12,
  "totalQty": 350.0000, "totalAmount": 8600.0000,
  "bookedAmount": 8600.0000, "unbookedAmount": 0.0000,
  "glAmount": 8600.0000, "openingGlAmount": 0.0000,
  "variance": 0.0000, "bookedVariance": 0.0000, "balanced": true
}
```

对账恒等式（两段，见 C11）：

```
variance       = glAmount − openingGlAmount − totalAmount      // 全口径，含未记账业务
bookedVariance = glAmount − openingGlAmount − bookedAmount     // 真正要对账的差异
unbookedAmount = totalAmount − bookedAmount
```

- `glAmount`：1405 截至 `asOf` 的总账余额（只算 POSTED 凭证）
- `openingGlAmount`：`OPENING` 期初凭证里 1405 的净额（截至 `asOf` 已经发生的）
- `totalAmount`：流水回放出来的结存金额合计
- `bookedAmount`：其中已经进总账的部分（采购入库 / 销售出库 / 成本重估）
- `unbookedAmount`：MES 完工入库 / 领料出库、盘点盈亏、手工库存修正 —— 只改库存不改 1405
- `bookedVariance` 不为 0 时 `balanced=false`，**照实返回，不抛异常**

排除 `totalQty=0` 的行（已发完的批次台账行还在，留一个 0 行没意义）。

---

## 6 口径（最容易被改坏的 11 条）

**C1 金额方向靠 `quantity` 符号；「是否进总账」才用 `trans_type` 白名单。**
`quantity > 0` → 加 `cost_amount`；`quantity < 0` → 减 `cost_amount`；`quantity == 0` → 按 `cost_amount` 原样加（成本重估的差额可正可负）。**方向不许写白名单**——新增一种入库类型不需要回来改报表，漏改就是静默少算。

但「这笔业务有没有进 1405」必须用白名单 `BOOKED_TRANS_TYPES = PUR_IN / SALE_OUT / COST_ADJ`。它描述的不是流水属性，而是**系统当前的记账契约**（只有采购入库、销售出库、成本重估三处自动记账）。这是有意留下的「改记账范围时必须回来改这里」的点：宁可让它显眼，也不要让它静默把未记账业务算成已记账。

**C2 `balance_qty` 有三种语义，明细账一律自己累加。**
- `increase` / `decrease` 写的是**该 stock_status 的结存**（`statusQty(stock, status)`）
- `adjustQty`（盘点）写的是**非限制库存**（`stock.getQuantity()`）
- `adjustCost`（成本重估）写的是**三状态总量**（`totalQty`）

同一个字段三种意思。拿它当「结存数量」列，只要有一笔盘点或成本重估就对不上。结存数量与金额必须从期初开始逐笔累加。

**C3 估值与明细账共用同一套回放，不读 `inv_stock` 实时表。**
如果 `asOf=今天` 读实时台账、`asOf=昨天` 走回放，同一个物料会出现「今天查 1500、明天查昨天也 1500 但构成不同」的两种口径。全部走回放，实时台账只用于**对账**（`stockQty` / `stockAmount`）。

**C4 `variance` 是三元，少一项就永远不平。**
任何录过 `OPENING` 期初余额的账套，1405 上有一笔流水解释不了的金额（期初余额是凭证，不是库存变动）。只算 `glAmount − totalAmount` 会让所有正规账套都显示「不平」。三元恒等式见 §5.2。

**C5 不平照实返回，不抛异常。**
`balanced=false` 的三种正常成因：录了期初 1405 但仓库没建期初库存、有人用手工凭证直接动 1405、舍入。报表的职责是让人看见差异，不是替人决定差异算不算错误（与 M35-A 资产负债表同一条）。

**C6 流水与凭证没有一一对应，估值表的对账是「金额对账」不是「单据对账」。**
采购入库一张单据一张凭证，但 MES 完工入库、成本重估、盘点盘盈盘的凭证口径各不相同（重估是 1405 + 5001，盘盈盘亏走 `OTHER_IN` 不记账）。所以不能指望「每一行流水都能找到一张凭证」，只能比总额。

**C7 区间是半开区间 `[from 00:00, to+1 00:00)`。**
与 M36 现金流量表、`turnover` 报表的区间口径一致。用 `<= to 23:59:59` 会漏掉 23:59:59.5 那一笔（`trans_time` 是 `TIMESTAMP` 带小数秒）。

**C8 成本重估行的 `unitCost` 是 `null`，不是 0。**
`quantity=0` 除不出单价。显示 0 会让用户以为「0 元入库」，`null` 前端渲染成 `-`，才对得上「这条只是调金额、没动物量」。

**C9 单表条件取行 + 按 id 批量回填，不做 join。**
租户拦截器会给 join 的每张表拼 `tenant_id`，同名列直接歧义报错（M29 踩过）。所有名称字段（物料名、仓库名）都是「先取流水 → 收集 id → 一次 `selectBatchIds`/`in` 回填」，不做 N+1。

**C10 `trans_time` 可空，时间口径一律 `COALESCE(trans_time, created_time)`。**
`trans_time` 是 V6 补的列（`ALTER TABLE ... ADD COLUMN trans_time TIMESTAMP`，**没有 `NOT NULL`、没有默认值**），V6 之前的行会是 NULL，而 `NULL < asOf+1` 求值为 NULL → **该笔流水被静默漏掉**，表现为「结存数量对不上但找不到原因」。写入侧自 `writeTransaction` 起都会 set，但报表不能依赖上游永远正确。排序同理用 `COALESCE(trans_time, created_time), id`，否则 NULL 行会被排到最前或最后。

**C11 对账必须拆「已记账业务」与「未记账业务」，否则报表永远是「不平 N 千」。**
`totalAmount` 里含 MES 完工入库 / 领料出库、盘点盈亏、手工库存修正的金额，这些业务**只改库存不改 1405**（`OpenApiWriteService`、`InvCheckService` 里没有任何记账调用）。若直接 `glAmount − openingGl − totalAmount`，正规账套也会长期显示「不平几千」，财务看不出哪一笔是真问题。所以拆四段：
- `bookedAmount`：白名单内业务的净额
- `unbookedAmount = totalAmount − bookedAmount`：还没进总账的部分，单列提示，**不参与判定**
- `bookedVariance = glAmount − openingGlAmount − bookedAmount`：**真正要对账的差异**，`balanced` 以它判定
- `variance` 仍返回全口径，用于「哪天给生产补了记账，这个数就该缩到 0」的进度观察

状态转移流水（`QC_TO_UN` / `UN_TO_QC` 等六个）是成对的 ±`quantity`，按 C1 的符号规则会自动抵消，**不需要另设排除清单**——真机核过：`SUM(SIGNED_AMOUNT)` 全表 = 分组后加总 = 报表 `totalAmount`，三个数完全相等。

---

## 7 自审

### Q1 为什么不加 `balance_amount` 列，让查询变简单？

历史行回填不可靠：移动加权每一步都做了 4 位舍入，从当前单价往回推不回去；成本重估又会改单价但不改历史流水的 `cost_amount`（差额写在一条 `quantity=0` 的新行上）。只有回放能自洽。回放成本可接受：单物料 90 天通常几十到几千行，估值表一次 `GROUP BY` 就出。

### Q2 估值表要不要支持历史 `asOf`？台账没有历史版本。

要，且正是因为台账没有历史版本，才必须走流水回放（C3）。`asOf` 传今天也走回放，结果应当与台账一致——不一致就是 C5 说的差异，要显示出来。

### Q3 期初 1405 怎么取？

`fin_voucher` 里 `biz_type='OPENING'` 且 `voucher_date <= asOf` 的凭证，取 1405 分录（借 − 贷）。`biz_id=0` 是账套级哨兵（M34），一个账套一辈子一张，所以不用按期间筛。若有人录了多期期初（理论上被 `uk_fin_voucher_biz` 挡住），这里求和仍然正确。

### Q4 成本重估的流水会不会让结存数量算错？

不会。`adjustCost` 写 `quantity=0`，累加数量时不变，金额按 `cost_amount` 加（C1 的第三条分支）。

### Q5 出库流水的 `cost_amount` 是正数还是负数？

正数。`writeTransaction` 里 cost 一律不取负，方向靠 `quantity` 的符号表达。所以累加时必须按 `quantity` 定符号，直接 `SUM(cost_amount)` 是错的。

### Q6 `INV_TRANSFER` 会产生一正一负两条流水，会不会重复计金额？

不会。转出 `quantity=-N` 计 `-amount`、转入 `quantity=+N` 计 `+amount`，净额 0，结存金额不变。两条都显示在明细账里是有意的——要能查「这批货从哪个仓来的」。

### Q7 作废/逻辑删除的流水要不要排除？

要，`deleted=false`。表上有 `status` 列（默认 `ENABLED`）但代码里没有任何地方写别的值，本设计**不过滤 `status`**——过滤一个永远只有一种值的列只会制造「为什么查不到」的困惑。将来真出现作废语义再加。

### Q8 性能会不会有问题？要不要加索引？

实测结论（2026-12-21）：**不加索引，本模块零迁移**。

- 现有索引 `idx_inv_trans_material (tenant_id, material_id, created_time)` 建在 `created_time` 上，而报表按 `trans_time` 过滤/排序——`trans_time` 没有索引（V6 补列时没建）。
- 明细账：走 `(tenant_id, material_id)` 前缀定位单物料，再在内存/回表过滤时间。单物料 90 天实测几十到几百行，够用。
- 估值表：`trans_time < asOf` 本来就是「全物料聚合」，`GROUP BY material_id, warehouse_id, batch_no` 必然全表扫，索引帮不上忙。
- 真机现状：`inv_transaction` 共 **203 行**（2026-12-05 ~ 2026-12-21），远未到需要索引的规模。等流水上到十万级、明细账出现可感知慢查询时再补 `(tenant_id, material_id, trans_time)`，届时是一次独立迁移。

### Q9 已发完的批次（`qty=0`）要不要出现在估值表里？

不出现。台账行会因为 `costPrice` 保留最后值而一直存在，全列出来是一屏 0 行。但**明细账里要能看到它**（查得到「这批货怎么发完的」）。

### Q10 物料选择在前端用下拉还是远程搜索？

远程搜索（`materials?keyword=`），物料上千时下拉不可用。选中后把 `materialId`、`code`、`name`、`unit` 一起带上，明细账标题直接显示物料名——不让财务看着一个 id 猜是哪个料。

### Q11 要不要新增权限码？

不新增，复用 `report:analysis`（M35-A 复用 `fin:report` 的同一条理由：报表是同一个岗位在看，多一个权限码只是多一次授权动作）。菜单入口挂在「经营分析」组下。

### Q12 明细账要不要显示「结存单价」？

要，`balanceAmount / balanceQty`，`balanceQty=0` 时为 `null`。这是财务核对「单价有没有跳变」最直接的一列——成本重估发生后，这一列会在重估行之后发生变化，但该行自己的 `unitCost` 是 `null`（C8）。

### Q13 与 `turnover` 报表的 `stockQty` / `stockValue` 什么关系？

`turnover` 的是**当前**跨仓汇总、只含非限制数量；估值表是**指定日期**、按仓库与批次展开、含三状态。两者口径不同，不互相替代。估值表上一行「1405 对账」是 `turnover` 给不了的。

### Q14 为什么不做「存货库龄」？

库龄要按批次入库日分档（SAP 的 `MC46` / 库龄报表），属于另一套分析（周转已有周转天数）。M40 只解决「账查不清」，不扩到「货放多久」。

---

## 8 前端

`/report/inventory-cost` → `views/report/InventoryCost.vue`，两个 tab。

**Tab 1 结存估值**
- 顶部：`asOf` 日期（默认今天）、仓库筛选、「导出 CSV」按钮
- 汇总卡：物料数 / 行数 / 结存数量 / 结存金额 / 1405 余额 / 差异（差异非 0 时红字 + tooltip 解释三元恒等式）
- 表格：物料编码 / 名称 / 规格 / 仓库 / 批次 / 非限制 / 质检 / 冻结 / 合计 / 成本单价 / 结存金额；按金额降序
- 点物料行 → 跳到 Tab 2 并把该物料带过去

**Tab 2 成本明细账**
- 顶部：物料远程搜索（必选）、仓库、批次、日期区间（默认近 90 天）
- 汇总卡：期初数量 / 期初金额 / 期末数量 / 期末金额 / 台账对比（不一致时红字）
- 表格：日期 / 单号 / 类型 / 业务单号 / 入库 / 出库 / 单价 / 金额 / 结存数量 / 结存金额 / 状态 / 备注。
  期初行与期末行用 `<el-table>` 的 `summary-method` 或首尾固定行呈现，不混进明细数据。

路由与菜单：`router/index.ts` 加 `report/inventory-cost`；`layout/Index.vue` 的 `menus` 在「经营分析」段加一项（**两处都要改**，只加路由侧边栏没入口，见 AGENTS.md 那条坑）。

---

## 9 交付记录

**2026-12-21 交付（M40）。零迁移、MES 零改动。**

### 9.1 文件

新增（后端 7 + 测试 1 + 前端 1）：

| 文件 | 说明 |
|---|---|
| `yichen-erp-report/dto/CostLedgerLine.java` | 明细账一行（含结存列） |
| `yichen-erp-report/dto/CostLedgerResponse.java` | 明细账响应 + 期初期末 + 台账对账 |
| `yichen-erp-report/dto/ValuationRow.java` | 估值一行（物料 × 仓库 × 批次） |
| `yichen-erp-report/dto/ValuationResponse.java` | 估值响应 + 两段对账 |
| `yichen-erp-report/mapper/InventoryCostMapper.java` | 三个 `@Select`（期初 / 区间流水 / 结存聚合）+ `SIGNED_AMOUNT` / `BOOKED_TRANS_TYPES` |
| `yichen-erp-report/service/InventoryCostService.java` | 回放、对账、类型中文名 |
| `yichen-erp-report/controller/InventoryCostController.java` | 两个 GET |
| `yichen-erp-admin/test/.../InventoryCostLedgerTest.java` | 14 例 |
| `yichen-erp-ui/views/report/InventoryCost.vue` | 两 tab 页面 |

修改：`yichen-erp-ui/src/api/report.ts`（+4 interface、+2 方法）、`router/index.ts`、`views/layout/Index.vue`（菜单「存货成本」，图标 `Box`）。

### 9.2 与设计的偏离（3 处，均已回写进 §5/§6）

1. **对账从一段拆成两段（新增 C11）**：设计时只有 `variance = gl − 期初 − totalAmount`。真机一跑就显示 `−4837.04`，而其中 3940.84 是「MES 完工入库 / 领料出库、盘点、库存修正只改库存不改 1405」造成的——这是系统现状而不是数据错误。直接报「不平 4837」财务用不了，于是拆出 `bookedAmount / unbookedAmount / bookedVariance`，`balanced` 改用 `bookedVariance` 判定，`variance` 仍返回供观察进展。
2. **`selectValuation` 去掉 `HAVING total_qty <> 0`**：原本想让 SQL 直接滤掉已发完批次。真机发现 `totalAmount` 是全量、`bookedAmount` 只算表格行时，两者口径错位 146 元（已发完批次里「只出了货、没入库」的测试流水）。改成「SQL 返回全部组，行集在 Java 里过滤，汇总一律全量」。
3. **`TRANS_TYPE_NAMES` 从 12 条扩到 24 条**：原以为成本重估的 `trans_type` 是 `ADJUSTED`（沿用测试写法），实际写入值是 `COST_ADJ`（`InvCostAdjustService:127`），真机明细账会显示原始码。同批补了 `MES_OUT`（实际值，原来登记的是 `MES_ISSUE`）、`TRANSFER_IN/OUT`、六个状态转移。`ADJUSTED` 保留兼容历史行。

### 9.3 测试

`InventoryCostLedgerTest` **14 例全绿**（期初回放、出入库逐笔结存、成本重估 0 数量行、批次过滤、半开区间、成本重估单价为 null、估值与总账对账、台账对账、asOf 历史、未记账拆分、零数量批次进汇总、大区间上限、空库、越界日期）。

回归 **35 例全绿**：`CostAdjustTest`(15) / `StockDailySnapshotTest`(3) / `BatchOutboundTest`(10) / `CoreBusinessFlowTest`(6) / `ContextLoadTest`(1)。

累计后端测试 **335 例 / 46 个测试类**。

### 9.4 真机验收（2026-12-21，库内 203 笔流水 / 28 个结存行 / 9 个物料）

| 指标 | 值 |
|---|---|
| 结存数量 / 金额 | 741.00 / **66,031.1788** |
| 已记账业务（PUR_IN + SALE_OUT + COST_ADJ） | **62,090.3352** |
| 未记账业务（MES 生产 + 盘点 + 修正） | **3,940.8436** |
| 1405 库存商品余额 | **61,194.1352** |
| 全口径差异 `variance` | **−4,837.0436** |
| 真正对账差异 `bookedVariance` | **−896.2000** |

`−896.2` 完整分解（三处「流水 vs 凭证」金额不一致）：

- 采购入库流水 63,044.8 vs `PURCHASE_RECEIVE` 凭证 62,005.3 → **+1,039.5**
- 销售出库流水 −1,069.9648 vs `SALES_DELIVERY` 凭证 −807.4648 → **−262.5**
- 成本重估流水 +115.5 vs `COST_ADJUST` 凭证 −3.7 → **+119.2**
- 合计 −1,039.5 + 262.5 − 119.2 = **−896.2** ✓

恒等式三次核过：`SUM(SIGNED_AMOUNT)` 全表 = 按组求和 = 报表 `totalAmount` = 66,031.1788；`unbookedAmount = totalAmount − bookedAmount` = 3,940.8436。

明细账（MAT-E2E1 / 主仓库 / 2026-09-22~12-21，34 行）：期初 0 → 期末 140 / ¥61,459.50 → 台账结存 ¥61,459.50 → **账页 vs 台账 一致**。类型列全部中文（采购入库 / 其他出库 / 盘盈 / 盘亏 / 调拨出库 / 销售出库 / 完工入库 / 领料出库 / 非限制转质检 …）。

![结存估值](images/m40-valuation.png)

![成本明细账](images/m40-ledger.png)

### 9.5 浏览器回归

`m40-check.mjs`（Playwright + 系统 Edge，headless）**20 项全绿**：侧边栏入口、双 tab、6 个汇总块数字逐一核对、两条提示条（不平 / 未记账）、表格 28 行、最右列在可视区内、点行切 tab 带物料、明细账 6 个汇总块、账页 vs 台账显示「一致」、1 分内不弹「不一致」警告、34 行流水、类型列无原始码、无 console/page/接口错误。

回归中查出并修掉两个前端缺陷：

1. **账面差 0.004 元被判定为「账实不符」**：阈值写的是 `0.0001`，而结存金额与成本单价都是 4 位小数，多批次「入库取整 + 出库累加」会留下厘级尾差；界面上 `money()` 只显示两位 → 弹出「金额差 ¥0.00」的警告条。阈值改为 **0.01（1 分钱）**。
2. **估值表最右「结存金额」列被挤出可视区**（与 M39 折旧弹窗同款问题）：11 列定宽合计 1106px > 可用宽度。逐列收窄（编码 112→118、名称 min 150、规格 88、仓库 104、批次 112、三状态 88/78/78、合计 88、单价 104、金额 118），并给 5 个文本列加 `show-overflow-tooltip`——`MES-E2E-001` 在 112px 里会折成两行，省略号 + 悬浮全称更易读。

### 9.6 已知缝隙

1. **生产业务的存货成本没闭环**：MES 完工入库 / 领料出库、盘点盈亏、手工库存修正只改库存不改 1405，真机上累计 **3,940.84** 元（占结存 6.0%）。这不是报表缺陷，是记账范围缺口——要补得给生产领料/完工记账（借 5001 / 贷 1405 等），属独立里程碑。补之前 `unbookedAmount` 会一直挂着这份差额；补之后 `BOOKED_TRANS_TYPES` 必须同步加类型，`variance` 应当收敛到接近 0。
2. **`amountDiff` 的 1 分钱容差**：4 位单价的舍入会留下厘级尾差（真机 MAT-E2E1 为 0.004），报表按「1 分内视为一致」处理，不回写数据。
3. **不追已结转到销售成本的批次**：已出库并结转的物料，其历史成本变动不回改已出的凭证（M40 §3「不做」）。
4. **`OTHER_IN` 190 件 / 1,320 元 这类历史流水与台账 `costPrice` 的差异**（真机 MAT-001 `amountDiff = −1,000.00`）由账页自己暴露，M40 只报不修。
