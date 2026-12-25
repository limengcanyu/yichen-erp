# M76 生产成本月结与在制品对账（纯查询）

> 所属里程碑：M76（ERP）
> 上游：M40（存货成本明细账）、M41（生产领料/完工记账）、M51（损益判据）、M58（关账检查）、
> M59-A（工单成本表）、M59-B（制造费用归集与分配）、M74（明细账与总账）
> 对标：SAP CO 的「生产订单期末结算 + WIP 报表（KKAO/WIP）」，用友 U8「生产成本明细账 + 在产品盘点」，
> 金蝶 K/3「生产成本结转表」，Odoo「manufacturing cost analysis」

## 1. 问题

M59 把「料工费归集 + 制造费用分配」做完了，M59-A 给了**按工单**看的成本表。但财务每月真正要回答的是
**按期间**看的三件事，现在一件都答不出来：

1. **本期生产成本怎么流动的**：材料投入多少 → 工费归集多少 → 制造费用分配多少 → 完工转出多少 → 期末还剩多少在制。
2. **这套流水与总账对不对得上**：`5001 生产成本` / `5002 生产成本差异` / `5101 制造费用` 三个科目的
   总账余额，与「按流水算出来应该记多少」差在哪里、差在哪一类。
3. **哪里不对**：在制为负、完工没带分项、工费没归集、分配与归集不等、差异没处理。

### 1.1 真机现状（2026-12-25 实测，这是设计的起点而不是假设）

| 科目 | 借方 | 贷方 | 净额（借−贷） | 行数 |
|---|---|---|---|---|
| 5001 生产成本 | 4,606.9174 | 4,838.9174 | **−232.0000** | 105 |
| 5002 生产成本差异 | 8,000.0000 | 7,999.9929 | 0.0071 | 59 |
| 5101 制造费用 | 8,000.0000 | 8,000.0000 | 0.0000 | 2 |

三条都是真问题：

- **5001 是贷方余额 −232**。5001 在资产负债表里被算进「存货」（`BalanceSheetService` 第 69 行），
  负余额等于**把存货合计往下拉**。原因有两条，都能从数据里看出来：
  - 完工入库凭证一律「借 1405 总额 / **贷 5001 全额**」（`ProductionVoucherPoster` 只认总额，
    不看分项），而领料只借记材料金额 —— **人工与制造费用从来没有借记过 5001**；
  - 完工流水合计 4,838.9174 > 领料流水合计 3,749.9570，差 1,088.96 就是「MES 按附加率估出来的工费」。
- **5002 恰好平在 0.0071** 是巧合，不是机制：制造费用分配借 8,000、成本重估贷 8,000，
  两者金额相等所以互相抵消。一旦重估金额与分配额不等（例如分配后 MES 又补报工时重估），
  5002 就会留残额，而**全仓没有任何代码处理 5002 的期末余额**（`grep '"5002"'` 只有写入侧）。
- **5001 的「应记」与「实记」还差 856.96**：流水口径是领料 3,749.96 − 完工 4,838.92 = −1,088.96，
  总账口径是 −232。差额来自 `COST_ADJ` 重估改写了 `inv_transaction.cost_amount`，而当时的凭证已经按旧金额记过账。

### 1.2 为什么现在必须做这张表

上一个里程碑 M74 已经把「明细账 / 总账」铺开，用户第一次能在界面上逐笔核对 5001 的分录。
但**「这笔 5001 是贷方余额，到底是记账错了还是业务本该如此」在页面上无法回答** ——
明细账只显示凭证，不显示「按流水应该记多少」。没有对账视图，这个负余额只能靠人肉查 SQL。

## 2. 范围

### 2.1 做

1. **期间成本流动视图**：材料投入 / 工费归集 / 制造费用分配 / 完工转出 / 期末在制，按期间 + 累计双列。
2. **三个成本科目的「应记 vs 实记」对账**：每科目一行，列出应记方向与金额、实记余额、差额、差额归因。
3. **异常清单**：在制为负、完工未带分项、工费归集为 0 却有完工、分配 ≠ 归集、5002 有余额未处理。
4. 前端页面 + 侧栏入口，复用既有权限码。

### 2.2 不做（明确写出来，避免范围蔓延）

- **不修记账**：完工凭证按分项拆行、5002 期末分摊、工费真实来源（工资分配）都不在本里程碑，
  本里程碑只**把账说清楚**。理由见 D12。
- 不做标准成本 / 成本中心 / 作业类型（SAP CO 那套），本项目是实际成本法。
- 不做按工单的明细钻取（M59-A 已有工单成本表，再加会两张表两个数字 —— 坑 62）。
- 不做多栏式 / 数量金额式明细账（M74 已明确不做）。
- 不做 Excel 导出、图表、定时推送、邮件。
- 不做期间反算历史或"如果当时怎样"的模拟。
- **不新增迁移、不新增表**。

## 3. 决策

| 编号 | 决策 | 理由 |
|---|---|---|
| D1 | **纯查询，零迁移零写操作** | 三个科目的余额本来就都在 `fin_voucher_line` 里，流水都在 `inv_transaction` / `fin_overhead_*` / `inv_overhead_allocation` 里，再造一张台账就是第二份真相（坑 62 / 坑 78） |
| D2 | 「材料投入」取 `inv_transaction` 的 `trans_type='MES_OUT' AND biz_type='MES_ISSUE'`，按 `trans_time` 落期间，金额取 `cost_amount` | 这是 M41 记账的同一个数据源（`ProductionVoucherPoster` 的金额来源），口径同源才可能对平 |
| D3 | 「完工转出」取 `trans_type='MES_IN' AND biz_type='MES_WORK_ORDER'` **且 `source_biz_no IS NULL`**，同期间口径；`source_biz_no` 非空的同类型流水另列为「退料入库」并冲减材料投入 | M59-A 的 D3 就是用 `source_biz_no` 区分完工与退料的（MES 退料带原领料单号）。不加这个过滤会把退料算成完工，真机 `MES_IN` 里两类混在一起，金额直接错 |
| D4 | 「工费归集」取 `fin_overhead_period`（`POSTED`）× `fin_overhead_item`，按 `period` | 归集单是唯一的归集事实源（M59-B D4） |
| D5 | 「制造费用分配」取 `inv_overhead_allocation`（`APPLIED`）的 `total_amount` | 分配批次是唯一的分配事实源（M59-B D7） |
| D6 | **「期末在制」直接取总账 5001+5002+5101 的期末余额**（**排除 `PERIOD_CLOSING` 结转凭证**），不由流水递推 | 递推要定「首期期初」，而本项目 5001 从未有过期初余额录入（M34 只做资产负债表科目），递推出来是假精确。总账余额是权威。**排除结转的理由**：M51 之前结转损益的范围写的是 `category IN ('INCOME','EXPENSE')`，5 开头的成本类也被结转过（真机 5001 被搬走 2,330.16，账面 −232.00，扣掉结转才是 −1,081.56）。用它当在制是假数字，所以这一列自己查 `fin_voucher_line`，不用 `FinanceService.subjectBalance`（与坑 67 同款处理） |
| D7 | 「应记」按**科目**算累计额，不减期初：`5001 应记 = Σ材料投入 − Σ完工转出`；`5002 应记 = Σ分配 − Σ完工成本重估`；`5101 应记 = Σ归集 − Σ分配`。**`完工成本重估` 只算挂在 `MES_IN` 完工入库流水上的 `COST_ADJ`**（凭证是「借 1405 / 贷 5002」），不是全部 `COST_ADJ`——混算会把 M22-B 的存货单价重估也扣进 5002，真机多出 902.14 的假差额 | 三个科目在真机都以 0 为起点（M41 上线后才开始记），累计口径无需期初；将来若有期初，差额会自然显示为「期初未纳入」，比悄悄吃掉好 |
| D8 | **差额必须归因，不能只显示一个数**。四类归因：① `COST_ADJ 重估改写流水`（流水金额被改写，凭证仍按旧值）② `未记账流水`（不在 `BOOKED_TRANS_TYPES`，或被 `backfill` 漏掉）③ `期初余额/手工凭证`（`OPENING` 凭证或手工记账进了 5 开头）④ `MES 估算工费`（完工额 > 材料投入，差额既无归集也无分配对应，是 MES 按附加率估出来的） | 只显示「差 856.96」用户无法处理；归因决定「去补账、去改口径、还是本来就该差」（对照坑 73：diff≠0 是信号，要给出原因清单） |
| D9 | 异常项全部是**提示**，不阻断任何操作 | 这是查询页，没有「关账」动作可阻 |
| D10 | 权限复用 `report:analysis`，路由挂 `/report/production-cost`（后端接口 `/api/v1/reports/production/cost-summary`，跟工单成本同一前缀），侧栏加到「报表分析」组下 | 坑 49：新权限码要改路由 + 手写侧栏 + 角色授权三处；`period-close` 页已经这么干过 |
| D11 | 期间默认「本月」，右端点按自然月末；后端不拒绝未来期间（查询而已），但页面提示「该期间未结束，数据会继续变化」 | 与 M51 的「截止日不能晚于今天」区分：那条是给损益表定死的入口规则，这里是纯查询，拒绝未来期间没有意义（坑 70：入口规则不要写进服务层） |
| D12 | **本里程碑只出报表，不改记账** | 改完工凭证的分项拆行会改变「未来所有完工入库」的总账形态，属于账务口径变更，必须单独一个里程碑、单独一份设计、单独的补账与回归。混在一起会让「这张表准不准」和「记账该不该改」两个问题互相污染 |
| D13 | 「期末在制」给两个数：**总账口径**（权威）与**流水口径**（材料 + 归集 − 完工），并显示两者差额 | 这正是 D8 归因的输入：差额就是「账实不符」的部分 |
| D14 | 金额四位小数、`BigDecimal`；页面展示两位（`money()`），表内保留四位供核对 | 与 M74 明细账一致 |
| D15 | 「完工未带分项」的判据是 `material_cost_amount IS NULL AND labor_cost_amount IS NULL AND overhead_cost_amount IS NULL`，只统计 `MES_IN` | 三列全空 = MES 没推分项（真机 65/69）。只空一两列的是部分推送，单独计数 |
| D16 | **流水口径在制 = `M − R + O − V`**，不是把四个科目余额直接相加 | 三个科目的应记分别是 `M−R`（5001）、`A−V`（5002）、`O−A`（5101），相加后 `A` 正负抵消得 `M−R+O−V`。写错这一处会让「分配额」被算两遍，真机上就是 8,000 的假差额 |

## 4. 算法与接口

### 4.1 取数（5 条 SQL，全部只读）

```sql
-- 1) 材料投入 / 完工转出 / 退料入库（按 trans_time 落期间）
--    kind: material(领料) / receipt(完工) / material_return(退料，source_biz_no 非空)
SELECT CASE WHEN trans_type = 'MES_OUT' THEN 'material'
            WHEN source_biz_no IS NULL   THEN 'receipt'
            ELSE 'material_return' END AS kind,
       COUNT(*)               AS tx_count,
       SUM(quantity)          AS qty,
       SUM(cost_amount)       AS amount,
       COUNT(*) FILTER (WHERE material_cost_amount IS NULL
                          AND labor_cost_amount IS NULL
                          AND overhead_cost_amount IS NULL) AS unsplit_count
FROM inv_transaction
WHERE deleted = FALSE
  AND ((trans_type = 'MES_OUT' AND biz_type = 'MES_ISSUE')
    OR (trans_type = 'MES_IN'  AND biz_type = 'MES_WORK_ORDER'))
  AND trans_time >= #{from} AND trans_time < #{to}
GROUP BY kind;

-- 2) 重估差额（COST_ADJ，按 trans_time 落期间）
SELECT COUNT(*) AS tx_count, SUM(cost_amount) AS amount
FROM inv_transaction
WHERE deleted = FALSE AND trans_type = 'COST_ADJ'
  AND trans_time >= #{from} AND trans_time < #{to};

-- 3) 工费归集（按 period，POSTED）
SELECT p.period, COUNT(i.id) AS item_count, SUM(i.amount) AS amount
FROM fin_overhead_period p
LEFT JOIN fin_overhead_item i ON i.period_id = p.id AND i.deleted = FALSE
WHERE p.deleted = FALSE AND p.status = 'POSTED' AND p.period = #{period}
GROUP BY p.period;

-- 4) 制造费用分配（按 period，APPLIED）
SELECT COUNT(*) AS batch_count, SUM(total_amount) AS amount,
       SUM(excluded_count) AS excluded_count
FROM fin_overhead_allocation
WHERE deleted = FALSE AND status = 'APPLIED' AND period = #{period};

-- 5) 三个科目的总账余额
--    余额自己查（排除结转，见 D6）：SELECT SUM(l.debit_amount - l.credit_amount)
--      FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id
--     WHERE v.status='POSTED' AND v.deleted=FALSE AND l.subject_code=#{code}
--       AND v.biz_type <> 'PERIOD_CLOSING'
--    另可取同口径的借/贷发生额（作为差额证据返回给页面）
```

### 4.2 计算

```
本期：
  材料投入 M = Σ MES_OUT/MES_ISSUE.amount − Σ 退料入库.amount   (退料冲减投入)
  完工转出 R = Σ MES_IN/MES_WORK_ORDER.amount
  工费归集 O = Σ fin_overhead_item.amount            (POSTED)
  费用分配 A = Σ inv_overhead_allocation.total_amount (APPLIED)
  重估差额 V = Σ COST_ADJ.amount                      (贷 5002 的部分)

期末在制：
  流水口径 W_flow = M − R + O − V            ← 推导见 D16（A 在两个科目里互抵）
  总账口径 W_gl   = balance(5001) + balance(5002) + balance(5101)   (asOf = 期末最后一天)
  差额           = W_gl − W_flow

科目对账（累计，截至期末）：
  5001: 应记 = ΣM − ΣR                实记 = balance(5001)
  5002: 应记 = ΣA − ΣV                实记 = balance(5002)
  5101: 应记 = ΣO − ΣA                实记 = balance(5101)
```

### 4.3 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/reports/production/cost-summary?period=yyyy-MM` | `report:analysis` | 一次返回期间流动 + 三科目对账 + 异常清单 |

返回体 `ProductionCostSummaryView`：

```
period, from, to, partial(期间未结束),
material{amount, qty, txCount},
materialReturn{amount, qty, txCount},
receipt{amount, qty, txCount, unsplitCount},
overheadCollected{itemCount, amount},
overheadAllocated{batchCount, amount, excludedCount},
revaluation{txCount, amount},
wipGl, wipFlow, wipDiff,
accounts[ {code, name, shouldAmount, actualAmount, diff, cause} ],
anomalies[ {code, level, message, amount} ]
```

### 4.4 异常判定

| 编码 | 级别 | 判据 | 真机会不会报 |
|---|---|---|---|
| `WIP_NEGATIVE` | WARN | `wipGl < 0` | **会**（−232） |
| `WIP_MISMATCH` | WARN | `|wipDiff| >= 0.01`（坑 42：阈值按界面精度） | **会**（−232 vs −1,088.96） |
| `RECEIPT_UNSPLIT` | INFO | `unsplitCount > 0` | **会**（65/69） |
| `OVERHEAD_NOT_COLLECTED` | INFO | `O == 0` 且本期有完工 | 不会（本期归集 8,000） |
| `ALLOC_NE_COLLECT` | WARN | `|A − O| >= 0.01` | 不会（8,000 = 8,000） |
| `VARIANCE_UNSETTLED` | INFO | `|balance(5002)| >= 0.01` | 不会（0.0071 < 0.01） |

## 5. 前端

新页 `/report/production-cost`（`views/report/ProductionCost.vue`）：

1. **期间选择**：`el-date-picker type="month"` + 快捷「本月 / 上月」（**不要**带右端点晚于今天的问题 —— 这是月粒度，
   不涉及坑 68；但仍要在 `partial=true` 时显示黄色提示「该期间未结束」）。
2. **顶部卡片**：材料投入 / 完工转出 / 工费归集 / 期末在制（总账）四张，在制为负时卡片数字标红。
3. **成本流动表**（5 行）：科目口径、本期发生、累计发生、说明。
4. **科目对账表**（3 行）：科目 / 应记 / 实记 / 差额 / 归因。差额非 0 的行标黄，归因列给一句话。
5. **异常清单**：表格，`level` 底色（WARN 黄、INFO 灰）。

`vue-tsc` + `vite build` 必须过。

## 6. 测试口径（`ProductionCostSummaryTest`，16 例）

| 编号 | 用例 |
|---|---|
| T1 | 干净期间：只有领料 + 完工，且金额相等 → `wipFlow = 0`、无 `WIP_NEGATIVE` |
| T2 | 完工 > 领料（工费估算）→ `wipFlow < 0`、报 `WIP_NEGATIVE` |
| T3 | 归集 + 分配相等 → `5101` 应记 0、`ALLOC_NE_COLLECT` 不报 |
| T4 | 分配 ≠ 归集 → 报 `ALLOC_NE_COLLECT`，差额金额正确 |
| T5 | `COST_ADJ` 有差额 → `5002` 应记 = A − V，符号正确 |
| T6 | `wipDiff` 超过 0.01 报 `WIP_MISMATCH`，小于 0.01 不报（坑 42 边界） |
| T7 | 完工流水三列全 NULL → `unsplitCount` 计入；只空两列 → 不计入（D15） |
| T8 | 期间边界：月末最后一秒的流水算本期，下月 1 日 0 点不算（D2 的 `[from, to)`） |
| T9 | `period` 非法（`2026-13`、`abc`）→ `10001` |
| T10 | 未来期间 → 正常返回 + `partial=true`，不报错（D11） |
| T11 | 已关账期间 → 照常返回（纯查询不看关账状态） |
| T12 | 无任何流水的空期间 → 全 0，不抛异常（`null` 求和兜底） |
| T13 | 红冲/负数金额（退货入库）→ 计入本期且符号正确 |
| T14 | 三科目应记与实记都平 → 对账表三行差额全 0、`cause` 为空 |
| T15 | `MES_IN` + `source_biz_no` 非空（退料）→ 不计入完工转出，冲减材料投入；`unsplitCount` 也不计它（D3） |
| T16 | 退料后材料投入转负（退料多于领料）→ 金额为负但不报错，页面按负数展示 |
| T17 | 余额与发生额按 `voucher_date <= 期末日` 截断：6 月有一张借 5001 的凭证，查 5 月必须全 0（开发中真机踩到：漏截止 → 任何期间都返回全量余额） |

## 7. 自审

- **Q1 这张表和 M59-A 工单成本表会不会给出两个数字？**
  会，但回答的是不同问题：工单成本表按工单横切、只算成品成本；本表按期间纵切、还算在制与对账。
  两张表的「完工金额」同源（`MES_IN`），所以在同一期间上「完工金额」必然一致，可以互相验证。
  设计里不引入任何新的金额定义。
- **Q2 为什么不直接把 5001 的贷方余额「修掉」？**
  D12：修法有三条互斥路线（完工按分项拆行 / 工费走 5101 归集 / 放弃 MES 虚拟工费改由用户录），
  每条都改变未来所有完工入库的账务形态，且都需要处理历史 69 条完工。先出报表把口径钉死，再单选一条。
- **Q3 `WIP_MISMATCH` 会不会长期红着？**
  真机会（856.96）。这不是 bug 而是待处理事项，与坑 73 的 `diff` 同性质：报表的价值就是把「账实不符」摆出来。
  差额归因会指向 `COST_ADJ 重估改写流水`，因为真机 66 条重估流水确实改写过领料/完工的 `cost_amount`。
- **Q4 「应记」减不减期初？**
  D7 不减。三个科目在真机都是 M41 之后从 0 开始记的；若将来录了期初，差额会显示成「期初未纳入」，
  比自动抵消好 —— 但如果真录了期初，这条口径要回来改（写进 D7 的注释）。
- **Q5 「材料投入」为什么不按工单聚合？**
  M59-A 的 Q12 已经踩过：领料流水的 `biz_no` 是领料单号，与工单号不同源，真机 44 个领料 biz_no
  只有 6 个能和完工 biz_no 对上。本表刻意只做**期间总额**，不做工单维度。
- **Q6 期间取 `trans_time` 还是 `created_time`？**
  `trans_time`。`created_time` 是补账时写入的时间（真机大量 `BACKFILL-*`），拿它分期会把 9 月的业务算进 12 月。
- **Q7 与关账检查 `OVERHEAD_UNALLOCATED` 重复吗？**
  不重复：那条只判「5101 期末余额 ≠ 0」，本表给的是完整流动与归因。本表**不新增检查项**。
- **Q8 前端会不会挤列？**
  科目对账表 5 列（科目 160 / 应记 130 / 实记 130 / 差额 110 / 归因 自适应），成本流动表 4 列，都不宽。
  按坑 38/43 先算总和再定宽，归因列给 `show-overflow-tooltip`。
- **Q9 权限用 `report:analysis` 合适吗？**
  `period-close` 页与账龄表都复用它（坑 62 的落地方式）。新权限码要改三处（坑 49），不值得。
- **Q10 会不会有人拿「总账口径在制」当存货数？**
  资产负债表「存货」行已经包含 5001/5002/5101（`BalanceSheetService` 第 69 行），本表的 `wipGl` 与它同口径，
  页面上要写一句「本表在制 = 资负表存货行里的成本类部分，不含 1405/1403/1406/1408/1471」。
- **Q11 空期间 / 全靠手工凭证的账套会怎样？**
  `wipFlow = 0`、`wipGl` 可能非 0（手工记了 5001）→ 报 `WIP_MISMATCH` 且归因「期初余额/手工凭证」。
  T12 覆盖空期间，T14 覆盖全平。
- **Q12 需要缓存吗？**
  不需要。单期间 5 条聚合 SQL，真机 655 行凭证 / 300 行流水，毫秒级。

## 8. 影响面

- **新增文件**：`docs/production-cost-summary-design.md`（本文）、`ProductionCostSummaryController` /
  `ProductionCostSummaryService` / `ProductionCostSummaryMapper` / 3 个 DTO、`ProductionCostSummaryTest`、
  `views/report/ProductionCost.vue`、`api/report.ts` 追加、`e2e/m76-production-cost.mjs`。
- **改动文件**：`router/index.ts`（1 行）、`views/layout/Index.vue`（侧栏 1 项）。
- **不动**：任何记账逻辑、任何表结构、任何既有报表取数。
- **回归**：本表只读，理论上零影响；收尾按 `docs/regression-baseline.md` 跑「相邻批」——
  `ProductionCostSummaryTest` + `WorkOrderCostTest` + `LedgerTest` + `BalanceSheetTest` + `ChartOfAccountsTest`。

## 9. 交付记录

### 9.1 后端（report 模块，纯查询，无迁移）

| 文件 | 内容 |
|------|------|
| `dto/ProductionCostFlowView` | 成本流动 13 字段（材料/退料/完工/无分项笔数/归集/分配/完工重估） |
| `dto/ProductionCostAccountView` | 科目对账行 + `voucherDebit` / `voucherCredit`（凭证侧证据） |
| `dto/ProductionCostAnomalyView` | 异常项 code / level / message / amount |
| `dto/ProductionCostSummaryView` | 汇总（period/from/to/partial/两口径在制/三科目/异常） |
| `mapper/ProductionCostSummaryMapper` | 9 条 `@Select`，余额与发生额**一律带 `voucher_date <= toDate`** |
| `service/ProductionCostSummaryService` | 口径实现 + 归因文案 + 6 类异常 |
| `controller/ProductionCostSummaryController` | `GET /api/v1/reports/production/cost-summary?period=yyyy-MM`，权限 `report:analysis` |

接口与设计稿的差别：路径从 `/api/v1/report/production-cost/summary` 收敛到既有 report 前缀下（`WorkOrderCost` 同前缀），设计稿 §4.3 已同步。

### 9.2 开发中由真机数据推翻的两处口径

1. **「实记」不能用 `FinanceService.subjectBalance`**。它不排除 `PERIOD_CLOSING`，而 5001 里恰好有 9 行历史结转（借 2,374.56 / 贷 44.40）。含结转得 −232.00，排除后才是 −1,081.5604 → 改为本模块自查凭证行 + `biz_type <> 'PERIOD_CLOSING'`。
2. **`COST_ADJ` 混了两类，5002 的差额不是「分配写错」**。5002 凭证侧贷方是 7,999.9929（`COST_ADJUST`），而流水侧完工重估只有 7,097.8529 → 差 902.14。第一反应是「按 `biz_id` 是否指向 MES_IN 拆开算」，实测 **66/66 笔 `COST_ADJ` 的 `biz_id` 都指向 MES_IN 完工流水**（连 `biz_no` 是 `MI20261214-001` 领料单号的也如此），流水侧根本无法再拆两类，所以 `selectReceiptRevaluation` 的过滤保留（语义正确、结果等于全集），把差额归因写成数据驱动的一句：「重估流水合计 7097.85（66 笔）与凭证贷 5002 的金额不同步」。结论：**这 902.14 属于记账侧问题，报表只报不改**。

3. **余额查询漏了期间上界（开发后段才发现）**。`selectCostBalance` / `selectDebitCredit` 最初只过滤 `status='POSTED'` 与 `PERIOD_CLOSING`，没写 `voucher_date <= toDate`，于是查 2026-11 也返回 12 月的 −1,081.55 —— 页面「数字很稳」，实际是把所有期间当成同一个期末。修法：两条 `@Select` 都加上界，补用例 T17。

### 9.3 验收（2026-12-25，真机 period=2026-12）

- 在制：总账 −1,081.5533 / 流水 −186.8133 / 差 −894.7400；`partial=true`（12 月未结）
- 5001 应记 −1,088.9604、实记 −1,081.5604、差 7.40；5002 应记 902.1471、实记 0.0071、差 −902.14；5101 平
- 7.40 + (−902.14) = −894.74，与在制差额自洽
- 异常 3 条：`WIP_NEGATIVE`(WARN) / `WIP_MISMATCH`(WARN) / `RECEIPT_UNSPLIT`(INFO 65/69)；`RECEIPT_UNSPLIT` 的 `amount` 留 `null`（它说的是笔数不是金额，页面「金额」列显示 `-`）
- 切到 2026-11（全库无 11 月凭证）：三个在制数字与三科目全 0、无异常、无 `partial` 提示 —— 这一条是 T17 的真机对应物
- 回归脚本 `e2e/m76-production-cost.mjs` 36 项全通过，截图 `e2e/m76-01-production-cost.png`、`e2e/m76-02-empty-period.png`
- 单测 `ProductionCostSummaryTest` 17 例全绿；相邻 5 类（`WorkOrderCostTest` / `CostAdjustTest` / `ProfitStatementTest` / `LedgerTest` / 本类）74 例全绿

### 9.4 留给后续里程碑

- 5001 贷方余额的**修法**（完工按分项拆行 / 工费走 5101 归集 / 放弃 MES 虚拟工费）按 D12 留待后续
- 5002 与重估流水差 902.14 的成因只报不改（属记账侧）
- `OVERHEAD_NOT_COLLECTED` / `VARIANCE_UNSETTLED` 两类异常已实现但真机当前不触发，等 2027 年 1 月首月无归集单时才会看到

（待后端/测试/前端/真机验收后填写）
