# M59 生产成本核算：料工费归集 + 制造费用期末分配

> 所属里程碑：M59（ERP）
> 上游：M22-A/B/C（MES 完工成本定价与重估）、M40（存货成本明细账）、M41（生产领料/完工记账）、M51（损益判据修正）、M58（关账前检查清单）
> 对标：SAP CO（成本中心 + 作业类型 + overhead 附加费）、用友 U8「成本管理-制造费用分配」、金蝶 K/3「生产成本-制造费用归集与分配」、Odoo MRP「work center cost」
> 交付分两批：**M59-A 工单成本台账与报表** → **M59-B 制造费用归集与期末分配**

## 1. 问题

M22 把成品的入库单价做到了「材料 + 人工 + 制造费用」，但制造费用一直是 **MES 用附加率虚拟出来的**（`yichen.mes.cost.overhead-rate`，基数是人工成本），ERP 侧没有任何与之对应的账务动作。三个后果：

1. **5101 制造费用是死科目**：V60 种子里的注释写着「月末结转 5001，余额应为 0」，但全仓没有任何代码写过这个科目（`grep '"5101"'` 只有科目种子、资产负债表行定义和一个测试）。用户真把车间水电、折旧记进 5101，它会一直挂到年底，而资产负债表把它算进「存货」（`BalanceSheetService` 第 66 行）。
2. **成本不可解释**：完工入库只存一个 `cost_amount` 总额，材料/人工/费用的分项只写进了流水的 `remark` 文本（`"工单成本归集 材料 3.2 + 人工 8 + 费用 0.4"`）。想回答「这个月哪个工单的费用占比异常」，只能一条条看备注。
3. **车间费用被当成期间费用**：车间管理工资、设备折旧、水电记在 6602/1601 等科目，直接进了利润表，没有资本化进存货——毛利被系统性高估，与「制造成本」口径不符。

## 2. 现状核实（动手前先确认，避免重复造）

| 已有什么 | 位置 | 结论 |
|---|---|---|
| 完工入库成本 = 材料+人工+费用，按总额÷数量定价 | `OpenApiWriteService.sumWorkOrderCost` | 总额已入账，**分项只进 remark** |
| 完工入库请求已带 `materialCostAmount/laborCostAmount/overheadCostAmount/laborMinutes` | `StockWriteRequest` | 字段齐全，**ERP 侧把 labor/overhead 丢掉了**（只用于加总） |
| 成本重估（只调金额不调数量）支持分项留痕、支持已出库部分差额进销售成本 | `InvCostAdjustService.adjustByWorkOrder` + M21-C-1 `realizedDiff` | 分配结果**可以直接复用这条链路落到单价** |
| 重估幂等键 `CA:{工单}:{金额}` | `InvCostAdjustService` | 同一工单不同金额可多次重估，天然支持「分配 → 反分配」 |
| 5101 科目存在且被算进存货 | V60、`BalanceSheetService` | 缺归集与结转 |
| MES 费用口径 = 人工 × 附加率 | `WorkOrderOverheadCalculator` | 与 ERP 分配**会重复计入**，必须互斥 |
| 完工入库与退料入库**在 ERP 侧长得一样**：都是 `MES_IN` + `MES_WORK_ORDER` | `OpenApiWriteService` 第 128 行 | 退料只在请求里带 `sourceBizNo`，而 `inv_transaction` **根本没存这一列** → 现在无法把退料从「完工入库」里摘出来 |

所以 M59 不是从零造成本核算，而是补齐两段：**分项结构化落库 + 财务口径的费用归集与分配**。

## 3. 口径（锁死）

| 编号 | 决策 | 理由 |
|---|---|---|
| D1 | 料工费分项**加到 `inv_transaction` 四个列**（`material_cost_amount` / `labor_cost_amount` / `overhead_cost_amount` / `labor_minutes`，全可空；V63 之前的历史流水为 NULL，报表按 `-` 显示），**不新建工单成本表** | 完工入库流水是唯一事实源；另建表要双向同步，重估、退货、红冲每条链路都得跟着写，迟早两套数字（坑 62、坑 78）。落库方式：`increase(...)` 没有这四个入参，入库后按 `bizType+bizId+transType` 回填（与现有 `remark` 回填同一处） |
| D2 | 「工单成本表」是**查询**，不是台账：按 `biz_no`（工单号）聚合 `MES_IN` 的四个分项 + 数量 + 单位成本，再累加该工单的 `COST_ADJ` 差额；分项之和与 `cost_amount` 的四舍五入尾差单列 `roundingDiff` | 与 D1 配套；报表永远等于流水之和，不会对不上 |
| D3 | 工单成本表**只统计 `MES_IN` 且 `source_biz_no IS NULL`（完工入库）**；退料入库（MES 退料会带 `sourceBizNo`=原领料单号）以 `source_biz_no IS NOT NULL` 识别，单列「退料量/退料金额」，不冲减入库量 | 与 M44 口径一致：累计量是事实、冲减量单列（坑 51）。**必须新增 `source_biz_no` 列**：MES 退料 handler 确实传了这个字段（`MaterialReturnHandler:69`），只是 ERP 一直没落库——不加列就分不出退料，报表会把退料算成「完工」（Q10） |
| D4 | 制造费用归集 = **归集单**（一张单一个期间 + 若干明细行：费用科目 / 金额 / 摘要），过账 `借 5101 / 贷 明细科目`，凭证 `biz_type='OVERHEAD_COLLECT'`、`biz_id=归集单 id` | 不给凭证加成本中心辅助核算维度——那要改 20+ 个 poster 和所有报表分组；归集单是月末一次性、可审计、可红冲（Q1） |
| D5 | 分配标准三选一：**直接材料成本（默认）/ 完工入库数量 / 报工工时**；同一期内只允许一种，存在分配明细后不可改 | 工时来自 MES 推送的 `laborMinutes`（D1 已落库），不需要额外集成 |
| D6 | 分配基数只取**本期完工入库且 `overhead_cost_amount` 为空或 0** 的工单；已含 MES 附加费的工单**排除并计入 `excludedCount/excludedQty`**，页面明示 | 两边都算一次就是重复计费；硬拒会把已经用附加率跑了半年的账套卡死，排除+提示更实用（Q3） |
| D7 | 分配凭证 **`借 5002 生产成本差异 / 贷 5101 制造费用`**，`biz_type='OVERHEAD_ALLOC'`、`biz_id=分配批次 id`；明细落 `fin_overhead_allocation*` | **对方科目必须是 5002，不是 5001**：成本重估凭证（`CostAdjustVoucherPoster`）的分录是 `借 1405 / 借 6401 / 贷 5002`，差额的对方科目就是 5002。分配记 5001 会让 5001 挂借方、5002 挂贷方，两个科目各自留残额（虽然合计不影响资产，科目层面是脏的） |
| D8 | 分摊**落到入库流水粒度**：调新的 `adjustByInbound(transId, 原目标 + 该批分摊额, …)`，`adjustByWorkOrder` 改为「查最新流水后委托」；已出库部分差额由 M21-C-1 自动进销售成本 | 一个工单可能分批入库（3 批 × 100 件），按工单分摊再压到最后一张入库单上会让该批单位成本虚高、前两批虚低。按流水分摊，每批单价各自正确 |
| D9 | 反分配 = 对每条明细按**该批原目标金额**重估（`CA:{工单}:{原金额}`）+ 红字分配凭证；归集单保持 `POSTED` 可重新分配 | 不物理删明细；重估是「设成目标值」不是「加差额」，所以能精确回到分配前（Q5） |
| D10 | 重估凭证日期**不能用 `LocalDate.now()`（现状）**：给 `CostAdjustVoucher` 增 `voucherDate` 字段，分配时传「分配期间最后一天」，且不超过今天 | 给 11 月补分配时，凭证若落 12 月，就成了「5002 借在 12 月、5101 贷在 11 月」的跨期错配（坑：日期不能晚于今天，M51） |
| D11 | 归集单与分配都要求**期间未关账**；已关账期间拒绝（`30004`） | 与 M32/M58 同口径 |
| D12 | 新增 M58 检查项 `OVERHEAD_UNALLOCATED`（WARN，级别 85，finance 实现）：本期 5101 余额 ≠ 0 时报「本期制造费用未分配/未结转」 | M58 的 SPI 就是为这种「章节间衔接」设计的，零新菜单 |
| D13 | **零新权限码**：归集/分配用 `fin:period`（财务主管动作），报表用 `report:analysis` | 坑 49：加权限码要改路由 + 手写侧栏 + 角色授权三处 |
| D14 | 金额一律 `BigDecimal` 四位；分摊按「基数 × 比例」算，**最后一条明细取剩余**吸收尾差；断言 `Σ分摊 = 总额` | 坑 36（总额÷期数的尾差）同款，分费用也会差 1 分 |
| D15 | 归集单明细科目**必须是 6 开头**（管理费用/销售费用/财务费用等），且同一期间一张归集单（保存=全量替换明细） | 车间费用先记 6 开头、月末重分类进 5101，是用友/金蝶的标准做法；限定 6 开头就挡住了「5101 转 5101」「拿 1405/1602 直接转」这类错配 |
| D16 | 分配金额 = **归集单合计**；试算接口同时返回 5101 的本期余额 `glBalance`，两者不等时提示（不自动取小） | 用户若绕过归集单手工记了 5101，差额要让他看见（M58 的 `OVERHEAD_UNALLOCATED` 也会报余额），而不是被系统悄悄吞掉 |
| D17 | 分摊基数（目标金额的起点）取 **`流水 cost_amount + 该流水已生效 COST_ADJ 差额累计`**，不是裸 `cost_amount`；反分配回到这个基数 | 工单可能已被 MES 补报工时重估过（材料/人工补齐）。裸 `cost_amount` 当起点会把已有重估抹掉——M22-C 设计文档 §9 记过同款坑（「重估目标必须含人工与费用」） |
| D18 | 同一期间**只允许一次 `APPLIED` 的分配**，再分必须先反分配 | 多次累加分配会让 `glBalance` 与分配总额越走越远，也说不清「哪次分的」；反分配成本很低（可逆） |

## 4. 数据模型（V63）

```sql
-- 1) 完工入库流水补分项（D1）
ALTER TABLE inv_transaction ADD COLUMN material_cost_amount DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN labor_cost_amount    DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN overhead_cost_amount DECIMAL(18,4);
ALTER TABLE inv_transaction ADD COLUMN labor_minutes        INTEGER;
COMMENT ON COLUMN inv_transaction.material_cost_amount IS '完工入库成本-材料分项（MES 推送，可空：历史行为 NULL）';

-- 1b) 退料识别与开放平台溯源（D3）：MES 退料传原领料单号，此前没落库
ALTER TABLE inv_transaction ADD COLUMN source_biz_no VARCHAR(64);
COMMENT ON COLUMN inv_transaction.source_biz_no IS '来源业务单号：MES 退料=原领料单号（非空即退料）；完工入库为空';
CREATE INDEX idx_inv_transaction_source ON inv_transaction (source_biz_no);

-- 2) 制造费用归集单（D4/D15）：一个期间一张，保存=全量替换明细
CREATE TABLE fin_overhead_period (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL,
    doc_no        VARCHAR(32) NOT NULL,
    period        VARCHAR(7) NOT NULL,           -- yyyy-MM，与 fin_period.period 同类型
    status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',  -- DRAFT/POSTED/REVERSED
    total_amount  DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_no    VARCHAR(32),
    voucher_id    BIGINT,
    remark        VARCHAR(500),
    version       INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted       BOOLEAN DEFAULT FALSE
);
CREATE UNIQUE INDEX uk_fin_overhead_period ON fin_overhead_period (tenant_id, period) WHERE deleted = FALSE;
CREATE UNIQUE INDEX uk_fin_overhead_period_doc ON fin_overhead_period (doc_no);

CREATE TABLE fin_overhead_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, period_id BIGINT NOT NULL,
    line_no INT NOT NULL,
    subject_code VARCHAR(32) NOT NULL, subject_name VARCHAR(100) NOT NULL,
    amount DECIMAL(18,4) NOT NULL,
    summary VARCHAR(200),
    version INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE
);
CREATE INDEX idx_fin_overhead_item_period ON fin_overhead_item (period_id);

-- 3) 分配批次（D7/D8/D16）
CREATE TABLE fin_overhead_allocation (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32) NOT NULL,
    period VARCHAR(7) NOT NULL,
    collect_id BIGINT NOT NULL,                  -- 归集单
    base_type VARCHAR(16) NOT NULL,              -- MATERIAL/QTY/LABOR_MINUTES
    base_total DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    excluded_count INT NOT NULL DEFAULT 0,       -- 已含 MES 附加费被排除的入库单数
    excluded_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'APPLIED', -- APPLIED/REVERSED
    voucher_no VARCHAR(32), voucher_id BIGINT,
    remark VARCHAR(500),
    version INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE
);
CREATE UNIQUE INDEX uk_fin_overhead_alloc_doc ON fin_overhead_allocation (doc_no);
CREATE INDEX idx_fin_overhead_alloc_period ON fin_overhead_allocation (tenant_id, period);

-- 4) 分配明细：**入库流水粒度**（D8），一个工单分几批就有几行
CREATE TABLE fin_overhead_allocation_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL,
    allocation_id BIGINT NOT NULL, line_no INT NOT NULL,
    trans_id BIGINT NOT NULL,                    -- inv_transaction.id（入库流水）
    work_order_no VARCHAR(64) NOT NULL,
    material_id BIGINT NOT NULL, material_name VARCHAR(100),
    quantity DECIMAL(18,4) NOT NULL,
    base_value DECIMAL(18,4) NOT NULL DEFAULT 0,
    share_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    old_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    new_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    adjust_doc_no VARCHAR(32),                   -- 重估单号
    status VARCHAR(16) NOT NULL DEFAULT 'APPLIED', -- APPLIED/REVERSED
    remark VARCHAR(500),
    version INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE
);
CREATE INDEX idx_fin_overhead_alloc_line ON fin_overhead_allocation_line (allocation_id);
CREATE INDEX idx_fin_overhead_alloc_line_wo ON fin_overhead_allocation_line (work_order_no);
```

`trans_id` 是这套设计的支点：重估按流水走（D8），反分配也按流水回退（D9），不再有「工单分几批、费用压在哪一批」的问题。

## 5. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/reports/production/work-order-cost` | `report:analysis` | 工单成本表（period / keyword / onlyAbnormal 分页） |
| GET | `/api/v1/finance/overhead/period?period=` | `fin:period` | 取某期归集单（明细 + `glBalance` 5101 余额 + 可分配入库单数） |
| POST | `/api/v1/finance/overhead/period` | `fin:period` | 保存归集单（草稿，全量替换明细；明细科目必须 6 开头） |
| POST | `/api/v1/finance/overhead/period/{id}/post` | `fin:period` | 过账 → `借 5101 / 贷 明细科目` |
| POST | `/api/v1/finance/overhead/period/{id}/reverse` | `fin:period` | 红冲（有分配时拒绝 `30002`） |
| POST | `/api/v1/finance/overhead/allocation/preview` | `fin:period` | 试算：返回每条入库单的基数/分摊额 + `excludedCount/excludedAmount` + `glBalance`（不落库） |
| POST | `/api/v1/finance/overhead/allocation` | `fin:period` | 应用：落批次+明细 → 逐流水重估 → `借 5002 / 贷 5101` |
| POST | `/api/v1/finance/overhead/allocation/{id}/reverse` | `fin:period` | 反分配：逐流水回退重估 + 红字凭证 |

响应要点：
- `preview` / `allocation`：`baseTotal / shareTotal / excludedCount / excludedAmount / glBalance / glDiff`（`glDiff = glBalance − 归集单合计`，正常 0；`glBalance` 按「借方为正」取 5101 本期余额）。
- `work-order-cost`：`materialCost / laborCost / overheadCost / adjustAmount / actualCost / unitCost / abnormal / batches[]`；`abnormal = (料+工+费) == 0 && quantity > 0`。
- `period`：`canPost / canAllocate / allocationId / allocationStatus`，供页面按状态禁用按钮。

## 6. 前端

- **经营分析 → 工单成本**（新页 `views/report/WorkOrderCost.vue`，路由 `/report/work-order-cost`，权限沿用 `report:analysis`；**新增一个菜单项就要改三处**：`router/index.ts`、`views/layout/Index.vue` 手写 `menus`、以及本页，坑 49）：
  - 筛选：期间、关键字（工单号/物料）、只看异常；
  - 表格列：工单号 / 物料 / 数量 / 材料 / 人工 / 费用 / 重估调整 / 实际成本 / 单位成本 / 状态，`abnormal` 行标黄；
  - 行展开：该工单的分批入库（数量、单位成本、重估次数），点「重估记录」抽屉列出 `inv_cost_adjust`（旧单价 → 新单价、差额、`realizedQty`）。
- **财务管理 → 制造费用**（新页 `views/finance/Overhead.vue`，路由 `/finance/overhead`，权限 `fin:period`；同样三处）：
  - 上半区归集单：期间选择 → 明细表（科目 remote 搜索 + 金额 + 摘要，可增删行）→ 保存 / 过账 / 红冲；过账后显示凭证号与 5101 余额 `glBalance`；
  - 下半区分配：份额标准单选（材料成本 / 数量 / 工时）→ 试算表（入库单、工单、基数、分摊额）→ 应用分配 → 反分配；顶部信息条显示「排除 N 张已含附加费的入库单 ¥X」「5101 余额与本单合计差额 ¥Y」，差额非 0 用黄色警告条（不是红色报错）。
  - 配色沿用 tokens/theme，不写死色值。

## 7. 测试计划（M59-A 9 例 + M59-B 18 例，实际落地）

**M59-A `WorkOrderCostTest`（8 例）**
1. 一张工单完工入库：四个分项落库，报表四项之和与 `cost_amount` 一致
2. 同一工单分批入库两张：报表按工单聚合数量与金额，`batches[]` 两行
3. 退料（`source_biz_no` 非空）单列「退料量/退料金额」，不冲减入库量
4. 重估后 `adjustAmount` 进入实际成本、`unitCost` 用实际成本 ÷ 数量
5. 料工费全 0（MES 未归集）→ `abnormal=true`
6. 期间过滤按 `trans_time`（跨期流水不串）
7. 关键字匹配工单号 / 物料编码
8. V63 之前的历史流水（四列为 NULL）报表不报错、显示 `-`

**M59-B `OverheadAllocationTest`（14 例）**
1. 归集单保存草稿：全量替换明细；同期间再存仍是一张；明细科目非 6 开头拒绝（`10001`）
2. 过账：`借 5101 / 贷 6602`、金额一致、`voucher_no` 回填、状态 `POSTED`
3. 重复过账拒绝（`30002`）；已关账期间过账拒绝（`30004`）
4. 试算按材料成本：比例正确、**Σ分摊 = 总额**（最后一条吸收尾差）
5. 试算按数量、按工时各一例
6. 应用分配：每条入库流水各自重估，单价 = 该批（原目标+分摊）÷ 该批数量；分配凭证 `借 5002 / 贷 5101`
7. 分批入库的同一工单（两批 100/100）：两行明细分摊额按比例、两批单价各自正确
8. 已含 MES 附加费的入库单被排除：`excludedCount / excludedAmount` 正确、不参与分摊
9. 已出库部分：`realizedDiff` 进 6401（断言重估单 `realized_qty`、`realized_diff_amount` 与凭证行）
10. 反分配：每条流水单价回到分配前、红字凭证、明细 `REVERSED`
11. 反分配后重新分配：允许，金额正确；已有 `COST_ADJ` 的流水按 D17 起点计算，不抹掉旧重估
12. 有分配时归集单红冲被拒（`30002`）
13. 重估凭证日期 = 分配期间最后一天（给历史期间补分配，不落今天）
14. 期末 5101 = 0、5002 = 0；M58 检查项 `OVERHEAD_UNALLOCATED` 分配前未通过、分配后通过

回归：`ProductionVoucherTest`、`InventoryCostLedgerTest`、`FixedAssetTest`、`PeriodCloseChecklistTest`、`BalanceSheetTest`、`ProfitStatementTest`（5101 计入存货的口径不变）、`CostAdjustTest`（`adjustByWorkOrder` 委托改造后行为不变）。

测试隔离：新表 `inv_overhead_*` 由 `PostgresIntegrationTest` 按 `pg_tables` 全量遍历 TRUNCATE（KEEP 清单之外自动清），无需手工登记（早先「必须加进 TRUNCATE 清单」的说法已过时）。

## 8. 不做清单（8 条）

1. **成本中心主数据 + 凭证辅助核算维度**——要改所有 poster 与报表分组，收益在中小企业不明显。
2. **作业类型 / 期间费率（SAP KP26）**——与本项目「实时按单归集」冲突。
3. **标准成本法与价格/用量差异分析**。
4. **在制品约当产量、完工百分比**。
5. **工序级成本**（M21-C 已暂缓）。
6. **分步法/品种法的多品种联产品与副产品**。
7. **差异按存销比例自动结转**——已出库部分由 M21-C-1 的 `realizedDiff` 直接处理，不再造第二套。
8. **归集单 Excel 导入导出、归集模板**。

## 9. 自审

**Q1 为什么不给凭证加成本中心维度，而是做归集单？**
加了维度就要回答「哪些科目必填、空值怎么摊、报表怎么分组、历史凭证怎么补」，牵连 `FinanceService.post` 的所有调用方与 5 张报表；归集单把这些收敛成「月末一张单 + 一次过账」，可审计可红冲，是中小企业实际做法（用友也是先做「制造费用归集」再分配）。

**Q2 为什么工单成本不建表？**
建表就要在完工入库、重估、退货、红冲四处同步写，任何一处漏写就是「报表与流水对不上」（坑 62 两套账龄、坑 78 期初往来都是这个坑）。加列后报表是纯查询，永远自洽。

**Q3 MES 附加率与 ERP 分配重复计费怎么办？**
D6 用「排除已含费用的工单」而非硬拒：已经用附加率跑过的账套仍能对**新工单**启用 ERP 分配；页面把排除的数量与金额摆在明面上，剩余未分配额不为 0 时给黄色提示而不是报错。真要彻底切到 ERP 分配，把 `yichen.mes.cost.overhead-rate` 置 0 即可，不需要改代码。

**Q4 分批入库的工单怎么分摊？**
初稿犯过一次错：按工单聚合计分摊额、再调 `adjustByWorkOrder`（它只取该工单最新一张入库单），三批各 100 件时费用会全压在最后一批上，那批单价虚高、前两批虚低。改法是让明细**落到入库流水粒度**（`trans_id`），重估也按流水（`adjustByInbound`），每批各自按数量/金额比例分摊，单价自然正确。`adjustByWorkOrder` 保留「最新一张」的旧语义给 MES 手工重估用，行为不变。

**Q5 分配错了怎么退？**
D9：反分配按「原目标金额」再重估一次，单价精确回到分配前（重估是「设成目标值」而不是「加差额」，所以可逆）；红字凭证冲掉 `借 5002 / 贷 5101`；归集单保持 `POSTED`，可重新分配。

**Q6 5101 余额不为 0 财务怎么知道？**
M58 的检查项 `OVERHEAD_UNALLOCATED` 在关账前报出来，与「未审单据」「存货缺口」同级（WARN，可填原因放行）。

**Q7 为什么分配凭证是 `借 5002 / 贷 5101`，不是 5001、也不是直接冲 1405？**
初稿写的是 5001，读 `CostAdjustVoucherPoster` 才发现重估的对方科目是 **5002 生产成本差异**（分录 `借 1405 / 借 6401 / 贷 5002`）。分配记 5001 会让 5001 挂借方、5002 挂贷方，两个科目各自留残额。记 5002 才能与重估贷方对冲，期末两科目同时归零（测试 14 锁死）。不直接冲 1405 是因为 5101 是「已发生、待分配」的费用池，先 5101→5002、再由重估 5002→1405/6401，两段各自可查，出问题能定位到「分配错了」还是「重估错了」。

**Q8 尾差怎么保证不掉 1 分钱？**
D14：前 N-1 条明细按比例 `setScale(4, HALF_UP)`，最后一个 = 总额 − 已分，断言 `Σ分摊 = 总额`（测试用例 4 锁死）。

**Q9 分配之后 5101 与 5002 真的会归零吗？**
会，但只在「归集单合计 = 5101 本期借方」且「分配覆盖全部可分配入库单」时。若有工单因已含 MES 附加费被排除，5101 会留一部分余额——这时页面显示 `glDiff` 与排除金额，M58 的检查项把它作为 WARN 摆到关账前，不会静默留下一笔说不清的费用。

**Q10 为什么能确定「退料」就是 `source_biz_no` 非空？**
初稿写的是「退料走 inbound、单列统计」，动手前核对 MES 才发现两边流水**完全同形**（都是 `MES_IN` + `MES_WORK_ORDER`），ERP 连 `sourceBizNo` 都没存。查 MES 的两个 handler：`WorkOrderCompletedHandler` 只设 `externalNo`，`MaterialReturnHandler` 额外设 `sourceBizNo`（原领料单号）。所以「非空即退料」是可靠的，而且这列本来就该有（开放平台写接口的溯源位，用户口径里明确要保留）。历史流水没有这列值，一律视为完工入库——历史期已关账，不影响本期分配。

**Q11 为什么分摊起点不是流水上的 `cost_amount`？**
因为工单可能已被重估过（MES 补报工时会再推一次成本，ERP 侧生成 `COST_ADJ` 差额流水）。若分配只拿原始 `cost_amount` 算新目标，这次重估带来的金额会被静默抹掉。起点必须是「`cost_amount` + 该流水已生效 `COST_ADJ` 差额累计」，反分配也回到这个值（D17）。

**Q12 工单成本表的「材料」为什么不按领料流水汇总？**
领料流水（`MES_OUT`）的 `biz_no` 是**领料单号**，不是工单号，按工单聚合根本对不上；材料成本本来就由 MES 按工单归集后随完工入库推送（M22-A）。ERP 若自己再汇总一遍就是第二个口径，两边数字必然不同（坑 54：同一个数字在两种口径下必须分开算，别顺手复用）。所以报表只认入库流水上的分项，领料流水不进这张表。

## 10. 交付记录

### 10.1 M59-A 工单成本台账与报表

**已交付（2026-12-24）**：
- `V63__production_cost_breakdown.sql`：`inv_transaction` 加 `material_cost_amount / labor_cost_amount / overhead_cost_amount / labor_minutes / source_biz_no` + 两个索引 + 列注释。
- `OpenApiWriteService.stampCostBreakdown(...)`：入库写完后按 `biz_type + biz_id + trans_type` 回填分项；`StockWriteRequest` 补 `laborMinutes`（此前 MES 一直在推，ERP 侧没字段，被 Jackson 静默丢弃）。
- report 模块三件套：`WorkOrderCostMapper`（分页 / count / 退料汇总 / 重估汇总 / 分批明细）、`WorkOrderCostService`、`WorkOrderCostController`（`GET /api/v1/reports/production/work-order-cost` 与 `.../{workOrderNo}/batches`，权限沿用 `report:analysis`）。
- 前端 `/report/work-order-cost`（`WorkOrderCost.vue`）+ 路由 + 侧栏手写菜单三处（坑 49）+ `api/report.ts` 两个方法。
- 测试 `WorkOrderCostTest` 9 例；浏览器回归 `yichen-drama/e2e/m59a-check.mjs` 26 项。

**与设计的偏差（都是真机/测试逼出来的，不是偷懒）**：
1. **D8 提前落地**：设计把「分摊落到入库流水粒度」放在 M59-B，但真机第一次重估就暴露——`adjustByWorkOrder` 只改「最新一张入库流水」，两批 2 + 3 件、目标 40 元时得到 `12.8 + 40 = 52.8`，与「工单成本 = 40」直接矛盾。本次直接把 `adjustByWorkOrder` 改成「差额按各批数量比例分摊、最后一批吸收尾差、每批一张调整单」，M59-B 只需再补「费用分摊调用它」。
2. **D17 的取数口径改了实现方式**：起点不能读 `inv_cost_adjust.trans_id`——那一列存的是**调整流水自己的 id**，拿去匹配入库流水 id 永远匹配不上（真机 CA-001 就是这样被漏掉，第二次重估把总额又抬了一遍）。改成按 `COST_ADJ` 流水 `biz_id` 分组取已生效差额。
3. **`abnormal`（暂估）判据保留「料工费全 0 且有数量」**，V63 之前的老工单也会命中：它们的四列全 NULL，与「MES 推了但三项都是 0」在库里无法区分。页面文案明说这一点，不做假区分；`componentMissing` 仍单独标「-」，不显示成 `¥0.00`。
4. **列宽再踩坑 59**：14 列定宽合计 1582px > 可用 1250px，最后一列被挤出可视区。修法是「能合并就合并」——`退料数量` + `退料金额` 合成 `退料 / 金额`，`最后入库` 整列删掉（时间在分批抽屉里本来就有），其余各列各收 4~10px。

### 10.2 M59-B 制造费用归集与分配

**落地范围**：V64 建四张 `inv_overhead_*` 表（期间归集单 + 明细、分配批次 + 分摊明细）；`inventory` 侧 `OverheadService` 做归集/过账/红冲/试算/应用分配/反分配，`finance` 侧 `OverheadVoucherAdapter` 出两张凭证（归集：借 `5101` / 贷明细 6 开头科目；分配：借 `5002` / 贷 `5101`），期间关账检查新增 `OVERHEAD_UNALLOCATED`（WARN，order 85）。前端新增 `/finance/overhead`（财务管理 → 制造费用），零新权限码（沿用 `fin:period`）。

**与设计稿的三处刻意偏差**（实施时踩到才定，理由都记在案）：

| 项 | 设计稿 | 实际 | 理由 |
|---|---|---|---|
| 表名 / 模块归属 | `fin_overhead_*`，放 finance | `inv_overhead_*`，放 inventory | 归集与分配本质是库存成本的重估动作，与 M22 成本重估同一族；`inventory` 的反向依赖用 `common.spi.OverheadVoucherPort` 解，`finance` 实现 `OverheadVoucherAdapter`（与 M54 `StockOpeningGlPort` 同范式） |
| 反分配（D9） | 出一张红字分配凭证 | 直接冲销原分配凭证（`status=VOID`） | 与 M45 核销作废同做法；报表只统计 `POSTED`，`VOID` 天然不计入，也不会让「一期间一张分配凭证」的部分唯一索引撞车 |
| 已全部出库的批次 | 未覆盖 | 新增 `adjustFullyRealized` | 批次在手量为 0 时 `adjustByInbound` 会抛「无法重估」，但车间费用已经真实发生，只能把差额全额记 `realizedDiffAmount` 进 `6401`，并手工补一条 `quantity=0 / cost_amount=差额 / biz_id=入库流水 id` 的 `COST_ADJ` 流水，否则重复分配会叠账（坑 90 同源） |

**实现期修掉的两个真 bug**：
1. `InvCostAdjustService.adjustOne` 的新旧金额起点取 `inbound.getCostAmount()`，而 `adjustByInbound` 传的差额是相对「当前金额（= 入账金额 + 已生效 `COST_ADJ`）」算的，反分配时 `oldAmount + delta` 会把金额算成负数、最终差额只剩 −15（应为 −25），成本回不到原值。改为新增 `currentAmount` 参数，起点一律用「当前金额」，价格也按当前金额反推。
2. `view()` 的 `glDiff` 原本写成 `5101 账面余额 − 归集单合计`，已分配的期间永远显示 −8,000 的假差额。改为与「还挂在 5101 上的金额」比：`stillOnSubject = (已过账 ? 归集合计 : 0) − (已分配 ? 分配金额 : 0)`，`glDiff = glBalance − stillOnSubject`；前端文案同步为「账面 − 还挂在 5101 上的金额，正常 0」。

### 10.3 测试与回归

- `WorkOrderCostTest` 9 例：分项落库与聚合、分批聚合成一行 + 行展开、退料单列、老流水无分项、期间按 `trans_time` 过滤、暂估标记异常、分项为 0 的工时也落库、单批重估计入实际成本、**分批重估按数量分摊**（旧实现会翻成 60.8 的那条）。
- 回归：`WorkOrderCostTest` + `CostAdjustTest` 24 例全绿（重估语义改动会影响的就这两类）。
- `OverheadAllocationTest` 18 例：明细保存即替换、非 6 开头科目拒绝、过账出凭证、重复过账拒绝、已关账期间拒绝、已过账不可再编辑、按材料成本/数量/工时三种标准试算、无基数拒绝、应用分配逐条重估、一期间只允许一次 APPLIED、含 MES 附加费的入库单排除、反分配恢复原成本、反分配后重算基数、既有 `COST_ADJ` 计入起点、已发完批次差额进 `6401`、关账检查「未分配」先 WARN 后通过。
- 回归：`CostAdjustTest(15) + WorkOrderCostTest(9) + OpenApiCostTest(4)`、`InventoryCostLedgerTest(14) + OpenApiProductionCostTest(6) + StockOpeningTest(16) + PeriodCloseChecklistTest(15)` 两批全绿。
- 浏览器回归：`yichen-drama/e2e/m59a-check.mjs` 26 项全 OK（侧栏入口 / 首屏取数 / 12 列渲染 / 指标卡合计 / 行展开抽屉 / 只看异常参数 / 关键字参数 / 无页面异常）。

### 10.4 真机验收

真机（`yichen-postgres` + 后端 18080，2026-12 期间）用开放平台签名接口造数：
- `WO-M59A-2`：两批入库 2 件 @6.4 + 3 件 @6.4（材料 3.2/4.8、人工 8/12、费用 1.6/2.4、工时 120/180 分），随后重估到 40。
- 结果：报表一行，`材料 8 / 人工 20 / 费用 4 / 工时 180 分`，重估 2 张共 `+8`，**实际成本 40.00、单位成本 8.0000**；批次台账 `M59A2-A 2×8=16`、`M59A2-B 3×8=24`，合计 40，与工单总额一致。
**M59-B（制造费用归集 → 分配，2026-12 期间）**：
- 归集单 `OH202612-001`：6602 车间水电 5,800 + 6601 车间管理人员工资 2,200 = 8,000，过账凭证 `PZ20261224-008`（借 5101 8,000 / 贷 6602 5,800 + 6601 2,200），`glBalance 8,000 / glDiff 0`。
- 试算：`MATERIAL` 报「基数为 0」（真机 58 张完工入库多数没有分项材料成本），改 `QTY` → 58 行、基数合计 468、分摊合计恰 8,000（尾差被最后一条吸收）。
- 应用分配 `OA202612-001`，凭证 `PZ20261224-067`（借 5002 8,000 / 贷 5101 8,000），58 张调整单 `CA20261224-006..063`；分配后 `glBalance 0 / glDiff 0`。首行 `MI20261214-001`：数量 10、基数 10、分摊 170.94、原目标 125 → 新目标 295.94。
- 当期口径：可分配 58 张、已排除 2 张（含 MES 附加费，合计 ¥4.00）。
- 浏览器回归：`yichen-drama/e2e/m59b-check.mjs` 31 项全 OK（含二级菜单展开、归集明细读输入框值、分摊标准回填、金额输入框不出省略号）。
- 首版验收留下的 `WO-M59A-1`（旧实现只调最后一批，总额 60.8）已连同其 5 条流水 / 3 张重估单 / 7 张凭证一并清理还原，真机只保留口径正确的一组。

### 10.5 刻意保留

- MES 推来的附加费与 ERP 归集单两条来源**不做合并**：含 MES 附加费的入库单直接排除在分摊之外（否则同一笔费用计两次），页面上明示张数与金额。
- 分摊粒度停在「入库流水」：一张入库单多行也不拆到工单工序，工序级成本见 §8。
- 成本中心 / 部门辅助核算、标准成本与差异分析、约当产量、工序级成本、联产品分品种、Excel 导入导出：见 §8「不做清单」。
