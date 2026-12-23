# M57 业务单据 ↔ 存货凭证缺口对账（设计稿）

> 前置：M40 结存估值 + 成本明细账（含 `bookedVariance`）、M56 记账口径三分与类型级自检。
> 本文回答 M56 明确不做、但真机已经顶到脸上的那件事：**−896.2 到底是什么**。

## 1. 现状与三个后果

真机（`yichen_erp`，asOf 2026-12-23）估值页长期显示：

| 指标 | 值 |
|---|---|
| `totalAmount` / `bookedAmount` | 66,071.0507 |
| `neutralAmount` / `unbookedAmount` | 0 / 0（M56 后已干净） |
| 1405 余额 `glAmount` | 65,174.8507 |
| `bookedVariance` | **−896.2**（`balanced=false`） |

M56 把「该不该记账」收到了一个出处，所以类型级已经能自证：所有出现过的流水类型都登记了口径、中性净额为 0、应记未记为 0。**但 −896.2 不是口径问题，是单据级缺口**，三个后果：

1. 财务看到「不平」却拿不到落点，只能手工写 SQL 查（M40/M41/M42 三轮都是这么查出来的，见 AGENTS 坑 40/47/75）；
2. 「凭证被作废、库存却没回滚」这类**真错账**与「历史单据本来没记账」混在同一个数字里，处理方式完全不同；
3. 现在的提示文案只能说「常见于期初未录、手工凭证调存货、重估不一致、舍入」——四条都是猜，不是证据。

## 2. 真机实测拆解（设计依据）

按 `(业务族, biz_id)` 归集流水与凭证（凭证侧只认 `POSTED`）：

| 类别 | 单量 | 金额 | 明细 |
|---|---|---|---|
| MISSING（流水有、凭证查不到） | 7 | **378.0** | `RK20261205-005` 315、`RK20261205-006` 210、`SD20261205-001` −262.5、`WO-M21C-0001` −3.7、`WO202612180002` −6.8、`WO202612180005` 20、`WO202612180006` 106 |
| VOIDED（凭证已作废、库存仍在） | 7 | **514.5** | `RK20261205-007/008`、`RK20261206-002`、`RK20261214-001/007/009/010` |
| ORPHAN（凭证有、流水无） | 1 | **−3.7** | 一张 `COST_ADJUST` |
| 合计 | 15 | **896.2** | 与 `bookedVariance` 逐位一致 |

三个必须写进实现的实测结论：

1. **裸 `biz_id` 对账会虚增一倍**：不区分业务族时同样的数据对出 `2,106.6213`。原因是不同单据族的 id 段会撞（MES 工单 id 与采购入库单 id 各自独立生成）。
2. **`biz_id IS NULL` 不能当缺口**：真机有一批 `MANUAL_ADJUST`（库存修正）流水 `biz_id` 为空、金额 1,214.1213，对应凭证也没有单号。若按「匹配不上 = 缺口」处理，它就是虚增的 1,214.12；正确做法是按族汇总对，并在明细里单列一行「无业务单号」。
3. **作废凭证必须单列**：7 张 `VOID` 凭证共 514.5，库存流水没回滚。这不是「历史没记账」（补账接口能补），而是「单据作废了账没冲」——两者提示语与责任人都不同。

## 3. 对标：主流 ERP 都有这张表，而且都只报不修

| 系统 | 形态 | 口径 |
|---|---|---|
| SAP | `MB51`（物料凭证清单）↔ `FB03`，配合 `F.19`/`MB5L` 的「FI/MM 冲销差异」 | 业务凭证（Material Document）与 FI 凭证靠 `AWTYP/AWKEY` 关联，差异按「有无 FI 凭证」分类 |
| Oracle EBS | Period Close Exceptions（`CMERII`）、`SLA` 的 `XLA_AE_HEADERS` 与 `XLA_DISTRIBUTION_LINKS` | 每个事件必须有其会计事件；`Unaccounted` 单独报表 |
| 用友 U8 / 金蝶 K3 | 「业务单据生成凭证检查表 / 凭证生成情况表」 | 按单据类型列「已生成 / 未生成 / 金额不一致」 |
| Odoo | `stock.move` ↔ `account.move` 的 `stock_valuation_layer_id` | 每个估值层必须有其日记账分录 |

共同点：**都是「对照表 + 只报告」**，没人自动替你补一张凭证或回滚一张已作废的单——因为自动修复会把「错账」变成「另一种错账」。

## 4. 设计决策

### D1 对账键 = `(业务族, biz_id)`，族映射单一出处

新增 `report/support/VoucherBizFamily`：

- 流水侧 `familyOf(bizType)`：`MES_WORK_ORDER / MES_ISSUE / MES_IN / MES_OUT → PRODUCTION`，其余原样（`PURCHASE_RECEIVE / PURCHASE_RETURN / SALES_DELIVERY / SALES_RETURN / INV_CHECK / MANUAL_ADJUST / COST_ADJUST`）；
- 凭证侧 `familyOf(bizType)`：`PROD_RECEIPT / PROD_ISSUE → PRODUCTION`，其余原样；
- 两侧共用一张 `Map`，**新增单据类型时只改这一处**（与 M56 的 `TransTypeScope` 同一套路）。

不用 `biz_no` 的原因：可空、可改、`BACKFILL-<id>` 这类补账凭证的单号与业务单号不同源。

### D2 `biz_id IS NULL` 走「无单号汇总」，不进单据级明细

按 `(family)` 汇总成一类 `UNKEYED`：流水金额与凭证金额各自求和后相减，只报差额、不逐单。真机这一档内部是平的（1,214.12 vs 1,214.12），所以不产生缺口；若不平则单列一行提示，不摊给任何具体单据。

### D3 只对「记账类」流水

复用 `TransTypeScope.BOOKED`：中性（调拨 / 状态转移）与期初（`OPENING_IN`）不参与——它们本来就不该有凭证（M56），放进对账会造出批量假缺口。

### D4 凭证侧三态：`POSTED` 计入，`VOID` 单列，其余单列

- `POSTED`：参与差额计算；
- `VOID`：**不参与**差额计算，单独计 `voidedAmount`（凭证作废即视为「账上没有了」，而库存还在，所以它同时进缺口）；
- 其他状态（本系统目前没有 `DRAFT` 凭证，保留分支）：单列 `otherStatusAmount`，同样计入缺口。

### D5 五类结果

| 状态 | 含义 | 是否计入缺口 |
|---|---|---|
| `MATCHED` | 流水与凭证金额一致（1 分钱内） | 否 |
| `MISSING` | 有流水、无任何凭证 | 是 |
| `VOIDED` | 有流水、凭证存在但已作废 | 是 |
| `AMOUNT_DIFF` | 两侧都有、金额不等 | 是（差额） |
| `ORPHAN` | 有凭证、无流水（如制造费用重估） | 是（凭证金额） |

`MATCHED` 默认不返回（真机 167 张单，全返回会把页面灌满），只返回计缺口的那几类 + 计数。

### D6 恒等式：`Σ各单缺口 = bookedVariance`

服务端在返回前断言 `gapAmount` 与 `valuation(asOf).bookedVariance` 相差 ≤ 0.01，不平抛 `10005` 并打印两个数字。**这是本功能的立身之本**：上面那张汇总表与下面那张单据清单必须互为证明，任一侧算错都当场炸（M56 D2 的同一条规矩）。

口径上刻意与 M56 一致：**这里有外部账（1405）要对，所以汇总一律全量**（AGENTS 坑 41/64）。

### D7 只读，不自动补救

- 不自动补记凭证：已有 `POST /finance/production/backfill`（M41）与 `POST /finance/stock-adjust/backfill`（M42），补账口径由财务决定；
- 不自动回滚库存、不自动作废单据：这属于业务纠正，必须走单据本身的作废/红冲链路；
- 不提供「一键忽略」：忽略一次就等于把真错账永久藏起来（M56 对 `unknownTypes` 也是同一立场）。

### D8 复用 M56 的自检抽屉，不新增菜单/权限/表

`GET /api/v1/reports/inventory/trans-scope` 的抽屉改成两个 tab：**类型级**（M56 已有）+ **单据级**（本功能）。零迁移、零新表、零新权限码（沿用 `report:analysis`）、零新菜单——避开 AGENTS 坑 49 的三处改动。

**不支持 `warehouseId`**：凭证不按仓库核算（M56 §8 已否决 GL 按仓库核算），带仓库过滤会让两侧口径不可比。接口只在参数里接受 `asOf` / `family` / `limit`。

## 5. 接口

```
GET /api/v1/reports/inventory/voucher-gap?asOf=2026-12-23&family=PURCHASE_RECEIVE&limit=200
```

响应 `VoucherGapResponse`：

| 字段 | 说明 |
|---|---|
| `asOf` | 截止日（含当天，`< asOf+1 00:00`） |
| `rows` | 缺口单据（`MISSING / VOIDED / AMOUNT_DIFF / ORPHAN / UNKEYED`） |
| `matchedCount` / `docCount` | 一致单量 / 参与对账的总单量 |
| `missingAmount` / `voidedAmount` / `amountDiffAmount` / `orphanAmount` / `unkeyedAmount` | 五类分项 |
| `gapAmount` | 合计缺口（= 以上五项之和） |
| `bookedVariance` | 估值表的真正差异（用于前端并排展示「两处一致」） |
| `reconciled` | `|gapAmount − bookedVariance| ≤ 0.01` |
| `note` | 口径说明 + 补账入口提示 |

行字段：`status / family / bizType / bizId / bizNo / invAmount / glAmount / diff / voucherNos / voucherStatus`。

## 6. 前端

`views/report/InventoryCost.vue` 的自检抽屉加 `el-tabs`：

- **类型级**：M56 现有内容不动；
- **单据级**：顶部三张指标（缺口合计 / 与估值差异是否一致 / 作废未回滚金额）+ 缺口表（状态标签色：`MISSING` 橙、`VOIDED` 红、`AMOUNT_DIFF` 橙、`ORPHAN` 蓝、`UNKEYED` 灰）+ `note`。

金额列统一走全局 `money()`；「差额」列用 `diffText` 式表述（M55 坑 80：不把负号糊在金额上）。

## 7. 测试计划（`VoucherGapTest`，10 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 采购入库 + 对应凭证 | `MATCHED`，`rows` 空，`gapAmount=0`，`reconciled=true` |
| 2 | 只有流水、无凭证 | `MISSING`，`diff = invAmount`，且 `gapAmount = bookedVariance` |
| 3 | 凭证 `VOID` | `VOIDED`，`voidedAmount=invAmount`，`rows` 里带状态 |
| 4 | 只有凭证、无流水 | `ORPHAN`，`orphanAmount = glAmount` |
| 5 | 两侧金额不等 | `AMOUNT_DIFF`，`diff = inv − gl` |
| 6 | 调拨一对腿 + 期初流水 | 两者都不出现在 `rows`（不属于 BOOKED） |
| 7 | `biz_id` 为空的手工修正 | 归 `UNKEYED` 一行，两侧相等时不算缺口 |
| 8 | 同一工单一次领料 + 一次入库 | `PRODUCTION` 族内两张凭证（`PROD_ISSUE`/`PROD_RECEIPT`）与流水对得上 |
| 9 | 跨族 id 撞（工单 id 与采购单 id 相同） | 仍各对各的，不互相抵消（锁 D1） |
| 10 | `asOf` 早于凭证日期 | 该单落 `MISSING`（截止日之后的不算），`asOf` 之后不含 |

## 8. 不做清单（8 条）

1. **不自动补账 / 不自动作废**（见 D7）；
2. **按仓库 / 批次核算凭证**：凭证无仓库维度，做不到，也不该为了对账改总账结构；
3. **按物料拆缺口**：凭证行没有 `material_id`，只能到单据级；
4. **跨期差异（期初/结转类凭证）**：`OPENING`/`PERIOD_CLOSING` 不在族映射里，直接不参与；
5. **单据列表页标红**：要在 purchase/sales 页面塞对账逻辑，跨模块耦合收益比低，先看报表；
6. **差异趋势 / 历史快照表**：每天要不要背这个数没人说得清，先不做；
7. **导出 Excel**：与 M56 同一立场，页面能看够用；
8. **把 `MATCHED` 也返回**：167 张单会灌满页面，只给计数。

## 9. 自审（Q1–Q10）

**Q1：为什么不能就用 M56 的类型级？**
A：类型级回答「这类流水该不该记账」，回答不了「这一张单记了没有」。真机 892.5 里有 514.5 属于「凭证作废、库存没回滚」——类型级看起来一切正常。

**Q2：`bookedVariance` 与 `gapAmount` 会不会天然相等，导致 D6 的断言没意义？**
A：不会。两侧算法完全不同：`bookedVariance` 是「1405 余额 − 流水白名单回放」，`gapAmount` 是「逐单比对流水与凭证」。它们相等只可能是因为数据本身自洽。若哪天有人在流水侧多算一类、或在凭证侧漏算一个状态，两个数字立刻分叉。这正是想要的（M52「不倒挤」同理，坑 73）。

**Q3：`UNKEYED` 会不会掩盖真缺口？**
A：会掩盖「无单号单据内部的不平」，但不会掩盖跨类缺口——它自己一行，差额非 0 时照样计入 `gapAmount` 并显示。之所以不拆细：没有单号就无法指认责任人，拆出来也只能看到一团。

**Q4：`VOID` 凭证算缺口，是否与「已作废」的语义冲突？**
A：不冲突。作废的是凭证，不是库存。库存流水还在 → 账实不符 → 必须报。真正该做的是走单据作废/红冲把库存回滚，然后这个缺口自然消失。

**Q5：`limit` 截断后 `gapAmount` 还准吗？**
A：准。汇总按全量算（SQL 聚合），`rows` 只截明细并回 `truncated=true`。这与 M56「过滤只影响展示、汇总一律全量」是同一条（坑 41）。

**Q6：为什么不支持按仓库过滤？**
A：凭证不按仓库核算。按仓库过滤后流水侧只剩一半、凭证侧不变，比出来的数没有意义，且会被误读成「这个仓库差这么多」。宁可报「不支持」。

**Q7：`AMOUNT_DIFF` 会不会大量出现？**
A：正常不应该。真机 15 张缺口单里 0 张属于这一类。它存在是为了兜住「凭证金额被手工改过」——这类问题以前只能靠人工对。

**Q8：性能？**
A：两条 SQL（流水按族+单号聚合、凭证按族+单号聚合）各扫一次时间范围，真机 219 条流水 / 39 张存货凭证是毫秒级。`asOf` 必须走 `COALESCE(trans_time, created_time)` 与 `voucher_date`，都有索引。

**Q9：M56 §8 说「不做单据级缺口对账」，是不是自相矛盾？**
A：M56 那次是**为了避免范围膨胀**主动推迟，并写明「本期只做到类型级」。现在类型级已经干净、−896.2 成为唯一的未解释数字，它自然升级为下一件事。设计上完全复用 M56 的口径常量，不推翻任何决定。

**Q10：真机这 15 张单要不要顺手处理掉？**
A：不要。它们是**真机历史数据**，处理方式各有不同（补账 / 作废回滚 / 手工凭证），属于业务决定。本功能的价值是先把它们指出来，验收时以「清单与 −896.2 对得上」为准，不改数据。

## 10. 交付记录

### 10.1 改动文件

| 文件 | 改动 |
|---|---|
| `yichen-erp-report/.../support/VoucherBizFamily.java` | **新增**。族常量（`PRODUCTION`/`COST_ADJUST`/`NO_DOC`）、`ALIASES`（`MES_WORK_ORDER`/`MES_ISSUE`/`PROD_RECEIPT`/`PROD_ISSUE → PRODUCTION`）、`LABELS`、`KEYED_BY_DOC`（`MANUAL_ADJUST`/`COST_ADJUST` 不逐单）、`familyOf`/`labelOf`/`hasNoDoc`/`keyedByDoc`。**族的唯一出处**，流水侧与凭证侧都调它 |
| `yichen-erp-report/.../dto/VoucherGapRow.java` | **新增**。明细行：status/statusName/family/familyName/bizType/bizId/bizNo/invAmount/glAmount/`diff = gl − inv`/voucherNos/voucherStatus/invLineCount |
| `yichen-erp-report/.../dto/VoucherGapBucket.java` | **新增**。分档汇总：status/docCount/invAmount/glAmount/diff，**全量算、不随明细截断** |
| `yichen-erp-report/.../dto/VoucherGapResponse.java` | **新增**。asOf/family/rows/buckets/docCount/matchedCount/mismatchedCount/gapAmount/bookedVariance（按族过滤时为 null）/reconciled/truncated/note |
| `yichen-erp-report/.../service/VoucherGapService.java` | **新增**。`reconcile(asOf, family, limit)`；归族用 `InvAcc`/`GlAcc` **累加器**；六类状态分类；无单号族按族汇总；`Σ缺口 vs bookedVariance` 恒等式断言（差超 1 分钱抛 `10005` 并打前 5 名分档）；明细按 `\|diff\|` 降序、截断只影响明细 |
| `yichen-erp-report/.../mapper/InventoryCostMapper.java` | **改**。加 `STOCK_SUBJECT_SQL = "'1403','1405'"`（与 `StockOpeningGlAdapter.STOCK_SUBJECTS` 同口径，测试断言锁死）、`selectInvDocAgg(toTime)`（按 `biz_type,biz_id` 分组，`BOOL_OR(trans_type='COST_ADJ') AS cost_adj`）、`selectVoucherDocAgg(asOf)`（join `fin_voucher_line`，只取存货科目、排除 `biz_type='OPENING'`、`voucher_date <= asOf`、`STRING_AGG(DISTINCT v.doc_no)`、POSTED/VOID 分列），以及 `InvDocAggRow`/`VoucherDocAggRow` |
| `yichen-erp-report/.../controller/InventoryCostController.java` | **改**。`GET /api/v1/reports/inventory/voucher-gap`（`report:analysis`，零新权限码） |
| `yichen-erp-admin/src/test/java/com/yichen/VoucherGapTest.java` | **新增**。16 例（见 10.3） |
| `yichen-erp-ui/src/api/report.ts` | **改**。`VoucherGapRow`/`VoucherGapBucket`/`VoucherGapResponse` 类型 + `voucherGapReport()` |
| `yichen-erp-ui/src/views/report/InventoryCost.vue` | **改**。自检抽屉改 `el-tabs`：`按类型`（M56 内容原样）+ `按单据`（截止日、业务族下拉、三张指标卡、分档表、缺口明细表、口径说明）；切页签才请求（`onScopeTab`），打开抽屉默认只查类型级 |
| `docs/voucher-gap-reconcile-design.md` | **新增**。本设计稿 |
| `yichen-drama/e2e/m57-check.mjs` | **新增**。浏览器回归 28 项 |

### 10.2 真机验收（`asOf=2026-12-23`）

| 指标 | 值 |
|---|---|
| `gapAmount` / `bookedVariance` | −896.2 / −896.2，`reconciled = true` |
| 参与对账 | 161 张单：一致 149 / 有差异 11（+1 张无单号族行） |
| `MISSING` | 3 张：`RK20261205-005` 315、`SD20261205-001` −262.5、`RK20261205-006` 210（合计 262.5，与分解表一致） |
| `VOIDED` | 7 张各 73.5（合计 514.5） |
| `UNKEYED` | 2 行：成本重估 115.5 / −3.7（差 −119.2）、库存修正 1,214.1213 / 1,214.1213（差 0） |
| `MATCHED` | 149 张，库存与凭证各 63,964.4294 |

交叉核对：`MISSING 262.5 + VOIDED 514.5 + UNKEYED 119.2 = 896.2`，与估值页 `bookedVariance` 逐位相同。**这 15 张历史单据不在报表里自动处理**（D7）：补账走 `/finance/stock-adjust/backfill`、作废回滚走单据作废/红冲，两条链各自独立。

### 10.3 测试（`VoucherGapTest` 16 例）

一致 / `MISSING` / `VOIDED` / `ORPHAN` / `AMOUNT_DIFF` / 调拨与期初不进对账 / 无业务单号族汇总 / `MANUAL_ADJUST` 的 `BACKFILL-<id>` 凭证仍归同一行 / 0 金额缺凭证不报 / 生产成本重估归 `COST_ADJUST` / 生产族两侧不同名（`MES_IN` vs `PROD_RECEIPT`）仍归一张单 / 跨族撞号各对各的 / `asOf` 截断（流水早于 asOf、凭证晚于 asOf → `MISSING`）/ 按族过滤时 `bookedVariance=null` 且不比对 / `limit` 只砍明细 / `STOCK_SUBJECT_SQL` 与 finance 侧一致。

相邻回归：`TransScopeTest` 12 例、`InventoryCostLedgerTest` 14 例全绿。

### 10.4 实现期修正的三处（已写进 AGENTS 坑 83–85）

1. **归族必须累加不能 `put` 覆盖**——首版让同一工单的 `MES_OUT`/`MES_IN` 互相覆盖，造出「inv=100 gl=200」。
2. **`max(boolean)` 在 PostgreSQL 不存在**——`MAX(CASE WHEN ... THEN TRUE ELSE FALSE END)` 报错，改 `BOOL_OR`。
3. **成本重估必须单独成组**——流水挂工单、凭证挂重估单，`biz_id` 永不相交，混在一起会同时造出「缺凭证 + 无库存流水」一对假缺口（真机 −3.7）。

