# M113 库存日快照细化到仓库维度 + 按仓库存趋势

> 目标：把「哪个仓压了多少货、周转多快」从**没有数据**变成**有据可查**。
> 一期只做**仓库维度**，不做批次维度（理由见 §6 不做清单）。

## 0. 结论

现有 `inv_stock_daily` 只存 `(tenant, material, stat_date)` —— **跨仓合计**。它回答得了「这个物料整体压了多少」，回答不了「WH01 和 MES 原料仓各压了多少」。真机 4 个仓库（WH01 主仓 / WH-E2E2 备仓 / WH-MES-E2E 成品仓 / WH-MES-RAW 原料仓）、593 条库存流水、118 行日快照，跨仓合计掩盖了仓间差异。

本期新增**仓库维度日快照** `inv_stock_daily_wh`，与既有物料级快照**并存**，两表靠一条不变量锁死：

> **任一 `(日期, 物料)` 上，仓库级数量与金额之和 == 物料级数量与金额**（`Σ_wh == daily`）。

并在其上出一个只读报表 `GET /api/v1/reports/stock/warehouse-trend`：按仓按日的期末结存、区间平均库存、周转天数。零新权限码、零写业务动作。

## 1. 证据（真机 2026-12-27）

### 1.1 现有快照的真实形状

```
inv_stock_daily  118 行，2026-01-01 ~ 2026-12-27
列：material_id / stat_date / quantity / stock_value / qc_qty / blocked_qty
唯一键：uk_inv_stock_daily (tenant_id, material_id, stat_date)
```

没有 `warehouse_id`，也没有 `batch_no`。

### 1.2 谁在消费它

| 消费点 | 用法 |
|---|---|
| `StockDailyService.capture(date, materialId)` | 每次库存变动后刷新当天结存（`InventoryService` 4 处调用） |
| `StockDailyService.backfill(from, to)` | 区间历史按流水回放（`AnalysisService.turnover` 每次查询前调用，幂等） |
| `StockDailyService.clearSnapshots(...)` | M54 库存期初落库后清掉「今天」那条假快照 |
| `AnalysisService.turnover` | 区间平均库存金额 = Σ日终金额 ÷ 天数，进而算周转天数 |

**结论：物料级快照是周转报表的分母来源，不能动它的语义。**

### 1.3 为什么不能「给老表加一列 warehouse_id」

1. **唯一键语义会崩**：加列后键变 `(tenant, warehouse, material, date)`，物料级那行要塞一个哨兵仓（0/NULL），而 `uk` 里 NULL 不参与唯一性判断，等于放开重复。
2. **历史数据无法回填**：旧快照是在「不知道仓」的年代生成的，硬塞 `warehouse_id=0` 会让报表出现一行「未指定仓」，把真实仓的数字挤到次要位置。
3. **消费点全部要改**：`turnover` 直接读该表，加列后必须补 `warehouse_id = 0` 条件，漏一处就是重复计数（坑 41/62 同款：两套口径混在一张表里）。
4. **两张表的行数不是一个量级**：物料级 118 行，仓级会到 200~300 行（4 仓 × 物料），合并后聚合查询的分组条件变成动态的。

故：**新表并存**。

### 1.4 仓库信息是齐的

```
inv_transaction  593 行，warehouse_id 为 NULL 的 0 行
base_warehouse   4 个（WH01 / WH-E2E2 / WH-MES-E2E / WH-MES-RAW）
```

回放有据可依，不需要猜仓。

## 2. 方案取舍

| 方案 | 结论 | 理由 |
|---|---|---|
| A. 新表 `inv_stock_daily_wh` + 双写 | **采纳** | 老表语义不动；两表可用不变量互相校验 |
| B. 老表加 `warehouse_id`，物料级用哨兵仓 | 否 | §1.3 四条 |
| C. 不落快照，报表实时按流水回放 | 否 | 每次查询回放全量流水，593 条尚可、真实账套几十万条直接超时；且与既有 `backfill` 思路重复 |
| D. 只落批次级，仓级由批次汇总 | 否 | 批次行数 ×10~100，且批次生命周期短、历史价值低（§6） |
| E. 定时任务每晚算快照 | 否 | 沿用既有「变动即捕获 + 查询时回补」，不引入调度依赖 |

## 3. 决策

- **D1 新表 `inv_stock_daily_wh`**，列与 `inv_stock_daily` 同构 + `warehouse_id`，唯一键 `(tenant_id, warehouse_id, material_id, stat_date)`，另建 `(tenant_id, warehouse_id, stat_date)` 查询索引。
- **D2 采集双写**：`StockDailyService.capture(date, materialId)` 在同一事务内先写物料级（行为不变）、再按仓分组写仓级。
- **D3 零结存不写行**：仓级某桶 `quantity / qc_qty / blocked_qty / stock_value` 全为 0 时不落行。理由：物料可能存在于 4 个仓但只在 1 个仓有货，其余每天留一行 0 会把表撑成 4 倍无信息量。读侧用前向填充 + 缺省 0 补齐。
- **D4 回补口径必须与既有 `backfill` 完全一致**：同一套 `created_time` 排序（`created_time, id`）、同一套 `statusOf`（空 = UNRESTRICTED）、同一套金额符号（`quantity < 0` 时 `cost_amount` 取负）。**这是本设计的头号不变量**，任何一侧改口径都必须两侧同批改，否则 `Σ_wh ≠ daily`。
- **D5 区间期初**：与物料级同规则，在 `from` 那天补一条「截至 from 零点前」的结存，供前向填充取初值。
- **D6 快照失败不影响业务**：沿用既有约定（`capture` / `backfill` 吞异常只打 warn）。快照是统计表，不能让一次分组查询失败把库存过账回滚。
- **D7 报表只读、零新权限码**：`report:analysis`（与周转、库龄、生产成汇总同一权限）。
- **D8 前端新增菜单**：`/report/stock-warehouse`，**三处都要改**（`router/index.ts` 路由 + `views/layout/Index.vue` 手写 `menus` + 页面；权限复用故无 `sys_permission` 种子，坑 49）。
- **D9 不引入定时任务、不做历史时点估值**：历史时点成本需要 FIFO 分层回放（M72 已有算法但仅限当前时点），另立组件。

## 4. 改动清单

### 4.1 迁移 V94（实施时追加 V95 存量订正）

`yichen-erp-admin/src/main/resources/db/migration/V91__stock_daily_warehouse.sql`

```sql
CREATE TABLE inv_stock_daily_wh (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    warehouse_id BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    stat_date    DATE NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 非限制结存
    qc_qty       DECIMAL(18,4) NOT NULL DEFAULT 0,
    blocked_qty  DECIMAL(18,4) NOT NULL DEFAULT 0,
    stock_value  DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 三状态共同承担成本
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_stock_daily_wh ON inv_stock_daily_wh (tenant_id, warehouse_id, material_id, stat_date);
CREATE INDEX idx_inv_stock_daily_wh_date ON inv_stock_daily_wh (tenant_id, warehouse_id, stat_date);
```

**历史数据不回填**：仓级快照从本期上线后开始积累，报表首次查询时由回补从流水回放出区间数据（与物料级行为一致——`turnover` 也是查询时才回补）。

> 实施时追加了第二个迁移 `V95__stock_daily_wh_reconcile.sql`：真机上线后发现有 103 个 `(物料, 日期)` 上「物料级有值、仓级缺失或不等」（历史 capture 没有仓分布 + 回放混源），于是把差额整日归入「未指定仓」（不编造仓库分布），保证 `Σ_wh == daily` 恒成立。V94 已执行过、不能改内容，只能加补丁版本。

### 4.2 后端

| 文件 | 改动 |
|---|---|
| `inventory/entity/InvStockDailyWh.java` | 新增实体（`@TableName("inv_stock_daily_wh")`，**不继承 `BaseEntity`**——与 `InvStockDaily` 同构，无 `version`/`deleted`） |
| `inventory/mapper/InvStockDailyWhMapper.java` | 新增 `BaseMapper` |
| `inventory/service/StockDailyService.java` | `capture` 增双写；新增 `backfillWh(from,to)`、`snapshotsWh(from,to,warehouseIds)`、私有 `upsertWh`/`totalsByWarehouse` |
| `report/service/AnalysisService.java` | 新增 `warehouseTrend(from,to,warehouseIds)` |
| `report/controller/AnalysisController.java` | 新增 `GET /reports/stock/warehouse-trend` |
| `report/dto/WarehouseTrendResponse.java` 等 | 新增 DTO（响应 + 行 + 每天一个点） |

`capture` 双写的关键实现要点：

- 一次 `inv_stock` 查询拿该物料所有仓的行（既有 `totalsOf` 已经查了同一批数据，改成一次查询算两个结果，**不多一次 DB 往返**）。
- 物料级 = Σ 所有仓（含 `warehouse_id` 为空的脏行按 0 号仓计）。
- 仓级 = 按 `warehouse_id` 分组，全 0 桶跳过。

### 4.3 报表口径（必须写进页面说明）

| 指标 | 公式 |
|---|---|
| 某仓某日结存 | 前向填充：取 `stat_date <= 该日` 的最近一条；无则 0 |
| 区间平均库存金额 | `Σ(日终金额) ÷ 天数`，天数 = `to - from + 1` |
| 周转天数 | `天数 ÷ 周转次数`，周转次数 = `销货成本 ÷ 平均库存金额`（即 `平均库存 ÷ 销货成本 × 天数`，与既有 `/reports/inventory-turnover` 同口径）；任一侧为 0 时返回 `null`（不是 0，也不是 ∞） |
| 销货成本 | 区间 `SALE_OUT` 流水 `Σ|cost_amount|`，**按流水 `warehouse_id` 归仓**（与结存侧同源） |
| 期末金额 | `to` 当天的前向填充值 |

三条口径纪律：

1. **不跨仓加总到物料级再分摊** —— 那会把仓间差异抹平，正是本期要解决的问题。
2. **`warehouse_id = 0` 的脏行走「未指定仓」单列**，不并进任何一个真实仓（否则用户按仓对账永远差一块）。
3. **平均库存与周转只算查询范围内的仓**；`warehouseIds` 为空 = 全部仓（含未指定仓）。

第四条（真机补充，见 §7.7 / §10.2）：**「分布未知」的日期真实仓必须归 0**。判据是「该日有未指定仓行、且当天没有任何真实仓行」——那天整批货的仓分布没记录、全部金额已并入未指定仓；若真实仓还沿用前一天的 carry 值，同一批货会被算两遍（真机把期末合计算成 14,679，而库存台账只有 9,102）。混合日（当天既有真实仓行、又有未指定仓行）不清零，那天的真实仓行是真的。

> 初版这条公式写反了：`销货成本 ÷ 平均库存 × 天数` 在真机算出 10,121 天（一年周转 28 次，实际只要 12.9 天）。已与既有 `turnover` 对齐：先算周转次数，再用天数除。

### 4.4 前端

`yichen-erp-ui/src/views/report/StockWarehouse.vue` + 路由 + 侧栏菜单：

- 工具栏：日期区间（默认近 30 天）+ 仓库多选（默认全选）。
- 指标卡：期初/期末金额、区间平均库存、周转天数、仓数。
- 主表：每仓一行（期末数量、期末金额、平均库存、销货成本、周转天数、占全仓比例）。
- 展开行：该仓每日结存数量与金额（前向填充后的连续序列）。
- 常驻口径条：写明「未指定仓单列」「周转天数随销货成本归仓」。

## 5. 测试用例表（`StockDailyWarehouseTest`，新建）

| # | 用例 | 断言要点 |
|---|---|---|
| T1 | capture 双写 | 物料级一行 + 仓级按仓分行；`Σ_wh == daily`（数量/金额/质检/冻结四项） |
| T2 | 多仓同物料只变目标仓 | 另一仓行不变，物料级 = 两仓之和 |
| T3 | 区间回补逐日对齐 | 5 天区间，每一天都满足 `Σ_wh == daily` |
| T4 | 历史导入库存（无流水）也有仓级行 | 只有 `inv_stock` 无流水的物料，回补后仓级行存在且等于台账 |
| T5 | 零结存桶不落行 | 物料存在于两仓、只有一仓有货 → 仓级只有一行 |
| T6 | 前向填充取最近一条 | 只在 1 日有快照，查 3 日 → 返回 1 日的值 |
| T7 | 状态分列归仓 | QC / BLOCKED 数量落在正确仓，金额归三状态共同承担 |
| T8 | 回补幂等 | 连续回补两次，行数不增；变动时写入的精确值不被覆盖 |
| T9 | 仓筛选 | 传单仓只回该仓；传空回全部（含未指定仓） |
| T10 | 平均库存金额 | `Σ日终 ÷ 天数`，与手算相符 |
| T11 | 周转天数边界 | 平均库存 0 → `null`；无销货成本 → `null`；正常值按公式（平均 100 / 成本 20 / 2 天 → 10.0 天） |
| T12 | 销货成本按流水归仓 | 两仓各出库一笔，各自销货成本只含自己那笔 |
| T13 | 跨租户不可见 | 租户 2 的快照不出现在租户 1 的报表 |
| T14 | `warehouse_id` 为空归「未指定仓」 | 两个物料分别落在真实仓与 0 号仓，各算各的；未指定仓排最后 |
| T15 | 无台账行的仓不落行 | 物料只在一个仓有台账 → 仓级只一行，不出现其余仓的 0 行 |
| T16 | 分布未知日不双计 | 第一天在真实仓、第二天整批归未指定仓 → 第二天真实仓为 0、未指定仓取当日值、**期末合计 == 物料级合计** |

### 5.1 反向验证（必做，各只红目标用例）

| 验证 | 改动 | 期望 |
|---|---|---|
| A | `capture` 去掉仓级双写 | T1 / T2 / T5 / T7 / T15 等 8 例失败 + 2 例异常 |
| B | 让前向填充失效（每日先归零再匹配当日） | T6 红：3 日期末变 0。**注意**：把 `<= 该日` 改成 `== 该日` 不够——持值变量在循环外，仍会 carry，这条反向验证会假绿 |
| C | 零结存桶改成照写 | T5 红 |
| D | 销货成本不按 `warehouse_id` 归仓（全算到 0 号仓） | T12 红 + T11 异常（取不到周转天数） |
| E | 给没有台账行的仓也写 0 行 | T1 / T5 / T15 红 |
| F | 去掉「分布未知日真实仓归 0」 | **T16 红**：期末合计翻倍 |

每条都要**先重装被改的模块**再跑 admin 测试（`mvn -o -q -DskipTests install -pl <模块>`），否则 admin 用的还是本地仓库里的旧 jar，会拿到假的绿（本轮实测踩到两次，其中一次把 A 轮的失败误当成 B 轮的结果）。

### 5.2 用例与实施差异

实施时新增两例、调整两例，原因都来自真机：

- 新增 `T16 unknownDistributionDayDoesNotDoubleCount`：真机期末合计比台账多 5,577，根因是「分布未知日 carry 双计」（§7.7）。
- `T11` 期望值从 `0.40` 改成 `10.0`：周转天数公式写反（§4.3 注）。
- `T14` 从「同一物料的两个桶」改成「两个物料各在一个仓」：同物料一部分有仓、一部分无仓在真实台账里不存在（`inv_stock.warehouse_id` 是 NOT NULL），原写法会与新加的「分布未知日归 0」规则互相干扰。
- `T4` 实际断言是「无流水物料不落仓级行、且 Σ 仍相等」：真机 `backfill` 只处理「有流水或有余额」的物料，无流水物料不写仓级行才是对的（原设计写「回补后仓级行存在」与实现不符）。

## 6. 不做

1. **批次维度快照**：批次行数 ×10~100，且批次生命周期短（食品/化工才长期在意），M72 库龄已能按 `(物料, 仓, 批次)` 看当前；历史批次趋势等真有账套提出再做。
2. **历史时点估值 / 历史时点库龄**：需要 FIFO 分层回放（M72 算法只能套当前 `inv_stock`），口径风险高，单独一期。
3. **定时任务生成快照**：沿用「变动即捕获 + 查询回补」。
4. **回填历史仓级快照到迁移里**：迁移只建表；历史由 `backfillWh` 按需生成（与物料级一致）。
5. **改 `inv_stock_daily` 任何行为**：物料级一行代码不动。
6. **按仓的成本差异 / 库位（货架）维度 / 仓库容量**：都超出「库存快照」范围。
7. **快照表的清理与归档策略**：真机量级下不必要；真实账套 3 年 × 4 仓 × 3000 物料 ≈ 1300 万行时才谈分区。

## 7. 已知局限

1. `backfill` 与 `backfillWh` 都按 `created_time` 分日（既有实现），而业务日期是 `trans_time`。补单/倒填日期的流水会归到「录入日」而不是「业务日」（坑 77 同源）。**本期不改**：改它会让物料级与仓级同时漂移，且历史数据已经按老口径落了。要改就两表同批改。
2. 前向填充在「某仓某物料从无快照」时返回 0，与「真的 0」不可区分。报表口径里已写明，不做额外标记。
3. 报表按天粒度，单日大额出入会让区间平均库存波动大——这是平均数的固有性质，不做加权。
4. `clearSnapshots`（M54 期初用）现在要同时清仓级；若只清物料级，期初重建后仓级会残留「今天」的假行。
5. **既有 `backfill` 的日终值取的是「当天第一笔流水后的结存」而不是日终**（`overwrite=false` 让同一天的第二次调用被跳过）。正常业务下被 `capture` 掩盖，只在「从未被 capture 过的历史流水」上暴露。**本期不修**：它会同时改变物料级与仓级取值，混进本期会让「物料级行为不变」这条验收前提失效。
6. **仓级与物料级「混源」**（真机抓到的第一个真缺陷）：`backfill` 原来不管物料级写没写进去，都照写仓级；物料级 `overwrite=false` 在「该日已有 capture 真值」时跳过，而仓级是新表没历史行，于是同一天出现「物料级 = 当时的台账快照、仓级 = 事后回放推算」两套数字。真机 2026-12 有 29 行对不上，其中一行仓级是 **-9**（负库存）。修法：**仓级与物料级同源同判定**——物料级本次没写进去，仓级也不写。
7. **「分布未知」与前向填充会双计**（第二个真缺陷）：历史 capture 行没有仓级对应（1 月 14 行、9 月 55 行），V95 把它们整日归入「未指定仓」；读侧若仍按仓 carry，同一批货会同时出现在「真实仓旧值」与「未指定仓当日全量」里，真机期末合计因此算成 14,679（台账只有 9,102）。修法见 §4.3 第四条。**混合日仍可能轻微双计**（同一天既有真实仓行、又有未指定仓行），历史上没有这种日子，`capture` 双写后也不会产生，故不处理。
8. **历史区间真实仓显示 0**：仓级快照从本期上线后才有，更早日期只有物料级合计。页面已写明这条限制；不做「按比例摊到各仓」这种编造。
9. **期初补的仓级行记作未指定仓**：回补的「区间首日前结存」只有物料级合计（回放不保留首日前的仓余额），补一条 `warehouse_id = 0` 的行保证 `Σ_wh == daily`；否则报表前向填充在这一天会凭空掉到 0。

## 8. 验收要点（已全部执行，结果见 §10）

1. `mvn test` 跑 `StockDailyWarehouseTest`（16 例）+ 回归 `StockDailySnapshotTest`、`StockOpeningTest`、`StockAgingTest`、`ReportExportTest`（物料级行为不变的证据）。
2. 真机：改动前先记一份 `inv_stock_daily` 快照（行数 + 逐行数值），改动后同一区间比对，物料级表**逐行一致**。
3. 真机：`Σ_wh == daily` 逐日 SQL 校验 0 差异。
4. 真机：按仓趋势报表各仓期末金额之和 == 物料级同日合计（含「未指定仓」行）。
5. 浏览器回归 `e2e/m113-stock-warehouse.mjs`：菜单可达、指标卡有数、逐日序列可展开、仓库多选生效、口径条存在、首屏请求带 `from/to`。

## 9. 发布顺序

1. 迁移 V94（建表，不写数据）→ 迁移 V95（存量订正：删掉与物料级不一致的仓级明细，把差额整日归入未指定仓）。
2. 后端 `StockDailyService` 双写 + 回补双写（此时旧功能行为不变）。
3. 报表服务与端点。
4. 前端路由 + 菜单 + 页面。
5. 真机验收（§8 的 1~4 条）+ 浏览器回归。
6. 文档同步（本文档 §10 实测、`AGENTS.md` 新坑、`progress-log.md`）→ 提交推送 → 查 CI。

> 本期的实际顺序被真机验收打断过一次：V94 上线后发现「混源」与「双计」两个真缺陷，于是追加了 V95（存量订正）与两处代码修正，再重新验收。这是正确的做法——**先让数字自洽，再谈上线**。

## 10. 真机实测与验收

### 10.1 物料级行为不变（前提验证）

改动前 `COPY ... TO STDOUT` 导出 `inv_stock_daily`（118 行）留底，全部改动完成后再导一份（127 行）逐行比对：

- 原有 118 行**逐行数值完全一致**（0 行变动）；
- 新增的 9 行全部来自「查询触发的回补」，属既有行为（`/reports/inventory-turnover` 一直如此）。

### 10.2 不变量（Σ仓 == 物料级）

真机 SQL 逐日校验，两次跑出两个结果，正好是这次修掉的两个缺陷：

| 阶段 | `wh_rows` | `mismatch` | 负库存行 | 期末合计（报表） | 物料级合计 |
|---|---|---|---|---|---|
| V94 上线后（混源未修） | 109 | **29** | 1 行（-9） | 14,679.2309 | 9,102.1856 |
| 修混源 + V95 后（双计未修） | 142 | 0 | 0 | **14,679.2309** | 9,102.1856 |
| 再修双计（最终） | 142 | 0 | 0 | **9,102.1856** | 9,102.1856 |

第三行才是可交付状态：`Σ_wh == daily` 逐日 0 差异，且报表期末合计与库存台账一致。

### 10.3 反向验证实测

每条都先 `mvn -o -q -DskipTests install -pl <模块>` 再跑 admin 测试：

| 验证 | 实测红例 |
|---|---|
| A 去掉 capture 双写 | 15 例中 8 failures + 2 errors |
| B 前向填充失效（每日归零再匹配） | T6 `forwardFillTakesLastBefore` 红（3 日期末变 0）。第一次把 `<=` 改成 `==` **没红**——持值变量在循环外，仍会 carry，说明这条反向验证必须打在「归零」而不是「比较符」上 |
| C 跳过全 0 桶 | T5 `clearOutWritesZeroRowAndStopsForwardFill` 红 |
| D 销货成本全算 0 号仓 | T12 红 + T11 异常 |
| E 给无台账仓写 0 行 | T1 / T5 / T15 红 |
| F 去掉「分布未知日归 0」 | T16 红 |

### 10.4 接口实测（2026-12-27，tenant 1）

`GET /api/v1/reports/stock/warehouse-trend?from=2026-12-01&to=2026-12-27`：

| 行 | 期末数量 | 期末金额 | 平均库存 | 销货成本 | 周转天数 |
|---|---|---|---|---|---|
| WH01 主仓库 | 0 | 0.0000 | 590.8820 | 1,366.5713 | 11.7 |
| WH-MES-RAW | 0 | 0.0000 | 236.8881 | 2,122.4745 | 3.0 |
| WH-E2E2 | 0 | 0.0000 | 59.8627 | 0 | — |
| WH-MES-E2E | 0 | 0.0000 | 47.2959 | 0 | — |
| 未指定仓 | 532 | 9,102.1856 | 4,244.0148 | 0 | — |

`totalEndValue = 9,102.1856` 与物料级 `inv_stock_daily` 当日合计一致；4 个真实仓 12 月内「整天只有未指定仓行」的日子按 §4.3 第四条归 0。

### 10.5 浏览器回归

`node e2e/m113-stock-warehouse.mjs`：**20 OK / 0 FAIL**，截图 `e2e/m113-01-overview.png`、`m113-02-trend-popover.png`、`m113-03-filtered.png`。

覆盖：侧栏入口存在（坑 49）、首屏请求带 `from=2026-12-01&to=2026-12-27` 且 `to` 不晚于今天（坑 68）、四个指标卡有数、5 行明细且未指定仓排最后、周转天数为空显示「—」、浮层展开 27 个逐日点、按仓筛选 5 → 1 行、两条口径文案存在、无 console/page/api 错误。
