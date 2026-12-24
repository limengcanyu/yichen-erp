# 存货库龄与呆滞分析（M72）设计

> 目标：回答两个中小企业每月都要问的问题——「库里这些货分别躺了多久」和「哪些货已经不动了、压了多少钱」。
> 对标 SAP `MC46`（库存库龄）/ `MB5B`（历史库存）与 Odoo `stock.quant` 的 aging 视图；只做非限制库存的当前时点库龄，不追批次属性（生产日期/有效期）维度。

## 1. 现状核实

1. **全仓没有任何库龄实现**：`grep -rn "库龄\|inventoryAge\|stockAge"` 在 Java / Vue / TS 里零命中。
2. **已有「库存周转」报表**（`/api/v1/reports/analysis/inventory-turnover`，`AnalysisService.turnover`）：口径是「期间出库成本 ÷ 期间平均库存金额」（分母优先用 `inv_stock_daily` 日结快照，无快照回退当前库存），附带 `slowMovingCount` = 周转率 < 1 的物料数。**它是期间口径、回答「卖得快不快」；本报表是时点口径、回答「躺了多久」**。两者正交，都保留（见 D14）。
3. `inv_stock`（当前结存）**没有入库日期字段**，也没有批次维表——`inv_batch` 这张表不存在（`\d inv_batch` → 无此关系；前端 `Batch.vue` 是 `inv_stock` 的批次视图）。**库龄只能靠流水回放**。
4. `inv_stock` 一行 = 一个 `(tenant, material, warehouse, batch_no)` 键（`uk_inv_stock`），**一行里并排四个桶**：`quantity`（非限制）/ `qc_qty`（质检）/ `blocked_qty`（冻结）/ `locked_qty`（锁定）。实测存在 `quantity = 0 而 qc_qty <> 0` 的「纯质检库存行」。
5. `inv_transaction.stock_status` 是流水上的桶标记（实测三值：`UNRESTRICTED` 299 条 / `QC` 17 条 / `BLOCKED` 1 条）。**状态转移是成对两条流水**：如 `UN_TO_QC` 一条 `UNRESTRICTED −12`、一条 `QC +12`，同一 `biz_no`。
6. `inv_transaction` 有 `trans_time`（业务时间）、`quantity`（入正出负）、`cost_amount`、`batch_no`、`warehouse_id`、`biz_no`、`stock_status`。`COST_ADJ`（成本重估）的 `quantity` 恒为 0（实测 66 条全 0），只改成本不动数量。
7. `TransTypeScope` 已是「流水类型唯一出处」：`BOOKED_SQL` / `NEUTRAL_SQL` 两个白名单 + 中文名 `LABELS`（M56 / M70 后含 `SERIAL_SCRAP`、`OPENING_IN`、六种状态转移）。
8. 真机数据量：`inv_transaction` 317 条（未删）、`inv_stock` 52 行（39 行 `quantity > 0`）、14 个物料。全量内存回放毫无压力。
9. **真机已存在一处回放差额**：`MAT-001 标准纸箱 / DEFAULT / 主仓库` 台账 `quantity = 116`，而 `stock_status='UNRESTRICTED'` 流水累计只有 `16`，差 **100**。来源是历史「期初/修正直改台账」那一批动作没有对应流水（`M22C1-REFILL` 那笔 100 的 `MES_IN` 与之无法一一对应）。**这类差额必须单列，不能悄悄抹平**（AGENTS.md 坑 40/75 同族）。
10. `inv_stock.cost_price` 是当前加权平均单价，M40 估值表与周转率都用 `quantity × cost_price` 算金额——本报表金额沿用同一算式，才能与估值表、1405 科目对得上。
11. 报表族权限统一是 `report:analysis`（`/report/analysis`、`/report/inventory-cost`、`/report/work-order-cost`、`/report/subcontract`、`/report/serial-trace` 都在用）。
12. 报表页共 5 个（`Analysis.vue` / `InventoryCost.vue` / `WorkOrderCost.vue` / `SubcontractLedger.vue` / `SerialTrace.vue`），路由在 `router/index.ts`、**侧栏菜单真值在 `views/layout/Index.vue` 手写 `menus` 数组**（坑 49）。

## 2. 范围

**做**
- 一张「存货库龄」报表：明细按 `(物料, 仓库, 批次)` 一行，给出 FIFO 分层后的库龄、分档、数量、单价、金额、最后动销日、呆滞标记。
- 六档分档（0-30 / 31-60 / 61-90 / 91-180 / 180 以上 / 无入库日期）的**金额与数量汇总**。
- 两套合计（台账全量做对账、筛选后做页面自证）+ 一个回放差额（数据健康度），见 D7。
- 筛选：仓库、物料关键字、分档、呆滞标记（正常 / 慢动销 / 呆滞 / 未知）、按金额或库龄排序。

**不做（明确划出边界）**
- 历史时点库龄（`asOf` 传过去日期）——`inv_stock_daily` 只有「数量 + 金额」，没有批次构成，重放不出可信分档（见 D12）。
- 批次属性维度（生产日期 / 有效期 / 保质期预警）——系统里这些字段不存在（`inv_stock` 无 `prod_date` / `expire_date`）。
- 质检桶、冻结桶、锁定量的库龄——只统计非限制库存，其余三个桶只做只读展示（D6）。
- 呆滞处理动作（报废/降价/调拨建议）——只出报表，不改任何业务数据，与 M71 同一原则。
- Excel 导出、图表、定时推送、邮件、MES 侧页面。
- 按物料类别/客户/供应商分组、ABC 分类。
- 与周转率报表合并（D14）。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | 库龄用 **FIFO 分层**：按 `(material, warehouse, batch)` 键，把 `stock_status='UNRESTRICTED'` 且 `quantity <> 0` 的流水按 `(trans_time, id)` 升序回放，入库量入队、出库量从**队首**扣减；队列里剩下的每一段就是一层，层龄 = `asOf − 层入库时间` | 加权平均给不出「分布」，只有 FIFO 能回答「这堆货里多少是三个月前进的」。SAP 的库龄分层、Odoo 的 FIFO 估值都是这个思路。本系统出库成本用加权平均，但**库龄分层与成本计价是两件事**（D3 用当前单价算金额，避免两套口径打架） |
| D2 | 层合计必须**恒等于台账数量**：回放少于台账 → 补一层「无入库日期」（`NO_DATE`）；回放多于台账 → 从最早层开始裁掉超出量 | 「合计 = 台账」这个不变量让用户能直接拿页面金额跟估值表对账；差额本身用 `reconQty` 字段暴露，不隐藏 |
| D3 | 金额一律 `层数量 × inv_stock.cost_price`（同键单一单价），**不用流水里的历史 `cost_amount`** | 用历史成本会让「层金额合计」与「台账金额」差出一个永远说不清的数（加权平均 vs 逐批实际）；改用当前单价后 `Σ层金额 == Σ台账金额` 严格成立，与 M40 估值表、1405 科目天然对得上（坑 42 的教训：容差与口径要先说清楚） |
| D4 | 六档固定：`0-30` / `31-60` / `61-90` / `91-180` / `180+` / `NO_DATE`；不配置化 | 与 SAP `MC46` 的常见分档一致，覆盖「一个月内 / 一季度内 / 半年内 / 超过半年 / 超一年」；中小企业不需要自定义分档（对标原则：只对齐核心流程，不追配置化） |
| D5 | 呆滞判定在**行级**（按物料+仓库键，不按层），四种：`lastOutDate` = 该键最后一笔**消耗类**出库日期；`idleDays = asOf − lastOutDate`（从未消耗过则取最老层库龄）；`idleDays ≥ 180` → `DEAD`，`≥ 90` → `SLOW`，否则 `NORMAL`；**该键所有层都是 `NO_DATE`（没有任何时间信息）时 `idleDays = null`、`idleTag = UNKNOWN`** | 「层」是历史快照，说不清「这批料最近动没动」；呆滞是物料级的经营判断。两个阈值固定，不做配置。`UNKNOWN` 必须单独一档：把「不知道」混进 `NORMAL` 会让呆滞金额偏小，混进 `DEAD` 会误伤 |
| D6 | 只统计 `quantity > 0` 的行；`qc_qty` / `blocked_qty` / `locked_qty` 在行上与汇总里**只读展示**，不进库龄、不进金额 | 质检/冻结库存不是可动库存，SAP 库龄分析同样只覆盖非限制库存；但完全不给这三个数，用户会怀疑「怎么比我账上少」 |
| D7 | 汇总给**两套**，并先给两个词定死：**「范围」= 仓库 + 物料关键字**，**「视图」= 分档 + 呆滞 + 排序 + 分页**。<br>`ledgerTotalQty/Amount`：当前**范围**全集（不随视图变化，对账用）；`filteredQty/Amount`：当前**范围 + 视图**（页面自证用）。分档汇总随视图。**`filteredQty` 是「命中行的整行数量」，不等于档位数量**——一行跨档时它比 `buckets[].qty` 大（D16），前端两个数字必须分开标注 | 台账全量要跟估值表/1405 对账（坑 64：要与外部账对 → 全量）；分档汇总回答「我眼前这批料各档多少」（页面自证 → 跟筛选）。「范围 vs 视图」这个分界必须在设计里写死，否则「选了仓库以后总额变了」会被当成 bug——仓库改的是**范围**，不是视图 |
| D8 | 明细一行 = 一个 `(material, warehouse, batch)` 键，**不按层拆行**；层只在「库龄天数」列以「最老层 ~ 最新层」区间 + 悬浮明细呈现。**一行的层可以落在多个档位**，所以六档的 `qty` 之和 == `filteredQty`（数量不重复），但 `rowCount` 之和 **≥ 行数**（一行会被多档各计一次） | 按层拆行会让同一个批次出现多行、数量重复计数，用户无法对账；但只给一个「最老层库龄」又会漏掉「一半老一半新」，所以给区间。**`rowCount` 不守恒是设计使然，不是 bug**——不写清这一点，测试会照「之和 == 行数」写，写出来必挂 |
| D9 | 分页只作用于明细；**分档汇总与两套合计都在全量上算** | 坑 41 的翻版：汇总绝不能只算当前页 |
| D10 | 回放前先取 `inv_stock`（`quantity > 0`）得到键集合，再按这些键取流水；流水条数超过 20 万条时抛 `10001` 并提示用仓库/物料筛选缩小范围 | 避免把全库流水一把拉进内存；20 万条 × 每条约 200 字节 ≈ 40MB，属于安全区。真机 317 条，留足两个数量级余量 |
| D11 | 分档汇总里除了六档，额外给 `qcQty` / `blockedQty` / `lockedQty` 三个只读合计 | 与 D6 呼应：让用户看到「我账上的 1300 件里，1000 件是非限制、200 件质检、100 件冻结」，而不是只看到 1000 然后怀疑丢数 |
| D12 | `asOf` **只允许今天**（不传 = 今天），传过去或未来日期一律 `10001` | `inv_stock` 只有当前值。假装能算历史时点会得到「用今天的分层去套历史结存」的假数——比不做更糟。历史时点库龄需要「按日快照 + 批次构成」，列为不做（§2） |
| D13 | 页面 `report/stock-aging`，权限**复用 `report:analysis`** | 复用既有权**限码**就避开了「改权限种子 + 改角色授权 + 改路由 + 改手写侧栏」四处（坑 49/62 的合并经验）；但**路由与侧栏菜单仍要各加一行**（这两处躲不掉） |
| D14 | 与周转率报表**并存、不合并、不互相引用** | 一个是期间口径（出库成本/平均库存），一个是时点口径（分层库龄）；让一个字段承载两个口径必然出错（坑 71）。两张报表交叉验证反而是好事：周转率低 + 库龄 180+ 金额大 = 确认呆滞 |
| D15 | 消耗类出库白名单：`SALE_OUT`、`MES_OUT`、`SUBCON_OUT`、`PUR_RET`、`PUR_RETURN`、`SERIAL_SCRAP`、`CHECK_OUT`、`OTHER_OUT`。**调拨（`TRANSFER_*`）与状态转移（六种 `*_TO_*`）不算消耗** | 「动销」= 货真的被用掉或卖掉；把货从一个仓搬到另一个仓、从非限制挪到质检，都不是需求发生。误把调拨当动销，会让「呆滞料」被内部搬仓洗白 |
| D16 | `bucket` 筛选是**行级**的（保留「该行在该档有金额」的整行），**不把行内其他档的金额裁掉**；因此筛了某档之后，`filteredQty/Amount`（整行口径）**大于** `buckets[该档].qty/amount`（档位口径） | 裁金额等于在同一接口里再算一遍「分档后的部分金额」，字段会翻倍、口径会打架。行级筛选 + 明细不裁剪，语义最简单：用户看到的是「哪些批次里有一段躺了 180 天以上」，行内金额仍是整行的钱。两个口径同时存在于同一响应里，**必须靠字段名 + 前端文案区分**，否则用户会拿「筛选合计」去核对「档位合计」然后报 bug |

## 4. 算法与接口

### 4.1 FIFO 回放（`StockAgingCalculator`，纯函数、无 Spring 依赖，单测直接喂数据）

对每个键 `(materialId, warehouseId, batchNo)`：

```
layers = 空队列（FIFO）
overIssuedQty = 0
for tx in 该键流水（stock_status='UNRESTRICTED'，quantity<>0，deleted=false，trans_time<=asOf，按 trans_time, id 升序）:
    if tx.quantity > 0:
        layers.push({time: tx.transTime, qty: tx.quantity, bizNo: tx.bizNo})
    else:
        need = -tx.quantity
        while need > 0 and layers 非空:
            head = layers.peek()
            take = min(head.qty, need)
            head.qty -= take
            need -= take
            if head.qty == 0: layers.poll()
        if need > 0: overIssuedQty += need        // 先出后入 / 负库存，属数据异常
replayedQty = Σ layers.qty
reconQty = stockQty − replayedQty                 // stockQty 来自 inv_stock.quantity
if reconQty > 0: layers.push({time: null, qty: reconQty, bizNo: null})   // NO_DATE 层
if reconQty < 0: 从最早层开始裁掉 −reconQty       // 保证 Σ层 == 台账
```

层龄：`ageDays = time == null ? null : ChronoUnit.DAYS.between(time.toLocalDate(), asOf)`；档位由 `ageDays` 映射（`null` → `NO_DATE`）。

**`overIssuedQty` 只在「台账 `quantity > 0` 的键」上统计**：出超到负库存的键本身不进明细（§D6），若它后来又有入库、净量为正，才出行并把那段「队列为空时出的量」记在 `overIssuedQty` 上——它解释的是「这一行里有一段量找不到来源」，不是全库的负库存总量（后者属于库存负结存检查，是另一张报表的事）。

行级派生：`oldestAgeDays`（最早层）、`newestAgeDays`（最新层）、`weightedAgeDays`（按量加权）。
**`weightedAgeDays` 只在「有时间层」上加权**（`NO_DATE` 层跳过），所以它回答的是「已知那部分平均躺了多久」；主列展示用 `oldestAgeDays`（最保守），`weightedAgeDays` 只用于 `sort=age` 排序——把 `NO_DATE` 当 0 天参与加权会把一整行的平均库龄压低，这正是最不该出现的误读。

### 4.2 取数（`StockAgingMapper`，三条查询）

1. `selectStockKeys`：`inv_stock` 里 `quantity > 0` 且（按需）`warehouse_id` / 物料关键字过滤，返回 `materialId, warehouseId, batchNo, quantity, costPrice, qcQty, blockedQty, lockedQty`。
2. `selectTransactions`：`inv_transaction` 里 `stock_status='UNRESTRICTED' AND quantity <> 0 AND deleted=FALSE AND trans_time <= #{asOf}`，按 `material_id, warehouse_id, batch_no` 分组回 Java。
3. `selectLastOutByKey`：消耗类出库的 `MAX(trans_time)`，`GROUP BY material_id, warehouse_id, batch_no`——`trans_type IN (D15 白名单 SQL 字面量)`。

**流水查询用「物料 + 仓库」两级 `IN` 过滤，不在 SQL 里拼三元组**：`(material_id, warehouse_id, batch_no) IN ((…),(…))` 要 `<foreach>` 拼两层嵌套，参数一多就是巨大 SQL、还容易踩 PG 的类型推断（坑 123）。改成 `material_id IN (按键集合的物料) AND warehouse_id IN (按键集合的仓库)`，SQL 简单、结果**只会多不会少**（物料×仓库的笛卡尔积多出来的组合在 Java 分组时没有对应 `inv_stock` 行，自然被丢弃），不影响正确性。批次不加过滤——同一物料同一仓不同批次本来就是明细粒度。

三条查询都受 D10 的 20 万条上限约束：**执行第 2、3 条之前先用 `count(*)` 同条件估量**，超限即抛 `10001`，绝不先把数据拉回来再判断。

**租户与 CTE**：三条查询都不用 CTE；若后续加 `WITH`，必须按坑 122 用 `InterceptorIgnoreHelper` 包住、`tenant_id` 自写。可空串参数（如 `keyword`、`bucket`）**必须写 `#{keyword,jdbcType=VARCHAR}`**（坑 123）。

### 4.3 DTO

`StockAgingRow`：`materialId, materialCode, materialName, unit, warehouseId, warehouseName, batchNo, stockQty, costPrice, amount, qcQty, blockedQty, lockedQty, oldestAgeDays, newestAgeDays, weightedAgeDays, oldestBucket, layerCount, ageDetail（层数组：入库时间/数量/库龄/档位/来源单号，**只带最近 20 层**，超出靠 `layerCount` 告知总数）, lastOutDate, idleDays, idleTag（`NORMAL/SLOW/DEAD/UNKNOWN`）, reconQty, overIssuedQty, hasNoDateLayer`

`ageDetail` 只回 20 层：同一批次被反复入库（真机 `MAT-001` 的 `MES_IN` 有 66 条）时层数会膨胀，全量返回会把响应体顶到几 MB——而这 20 层已经覆盖「最近怎么进的」这个实际问法。

`AgingBucket`：`bucket, qty, amount, rowCount`

金额与单价一律 `BigDecimal`，`amount` 保留 4 位、按 `HALF_UP`（与 M40 估值表、成本台账一致）；数量 4 位。**全链路不出现 `double`**（AGENTS.md 核心原则 3）。

`StockAgingResponse`：`asOf, pageNum, pageSize, total, rows, buckets: List<AgingBucket>, ledgerTotalQty, ledgerTotalAmount, filteredQty, filteredAmount, reconQty, overIssuedQty, qcQty, blockedQty, lockedQty, slowQty, slowAmount, deadQty, deadAmount, unknownQty, unknownAmount, slowRowCount, deadRowCount, unknownRowCount, txCount, txLimitExceeded`

`txLimitExceeded`（流水超 20 万条时**直接拒绝**，不是截断返回）与 `txCount`（实际回放条数）用于解释「为什么查不动」。叫 `truncated` 会被理解成「给你一部分」，实际是「一条都不给、请你缩范围」。

### 4.4 接口

| # | 方法 | 路径 | 入参 | 出参 |
|---|------|------|------|------|
| 1 | GET | `/api/v1/reports/stock/aging` | `warehouseId`、`keyword`（物料编码/名称）、`bucket`、`idleTag`（`NORMAL/SLOW/DEAD/UNKNOWN`）、`sort`（`amount` = 金额倒序（默认）/ `age` = `weightedAgeDays` 倒序）、`pageNum`、`pageSize` | `StockAgingResponse` |

单接口出全部（明细 + 六档汇总 + 两套合计 + 回放差额）：库龄是一次内存回放算出来的，拆成两个接口会回放两遍。

错误码：`10001`（`asOf` 非今天、`bucket` 非法、`idleTag` 非法、流水超过上限）；`10003` 由 `@PreAuthorize` 抛。`pageNum/pageSize` 非法 → clamp（默认 20、上限 200）。

排序必须**带兜底键**：`amount` 倒序后追加 `materialCode` 升序、再 `batchNo` 升序。金额相同的行（无成本物料全是 0）不兜底会让分页抖动——同样的请求翻两页，能看到同一行两次、另一行一次也看不到。

## 5. 前端

| 面 | 内容 |
|----|------|
| 新页面 | `views/report/StockAging.vue`：筛选条 + 六档卡片 + 明细表 + 分页 |
| 筛选条 | 仓库（`warehouseApi`）+ 物料关键字 + 分档下拉 + 呆滞下拉（正常 / 慢动销 / 呆滞 / 未知）+ 查询 |
| 六档卡片 | 每张显示「档位 / 金额 / 件数 / 行数」，点击卡片 = 把该档写进 `bucket` 筛选并重查（卡片既是汇总也是快捷筛选）。**卡片上的数字只读 `buckets[]`，绝不读 `filteredQty/Amount`**：筛了档之后后者是整行口径、比卡片数字大（D16），读错就会变成「点一下卡片，数字自己涨了」 |
| 顶部三个数字 | ① 台账合计（对账口径：只随「仓库 + 关键字」变，不随分档/呆滞变）② 本次筛选合计 ③ 回放差额（非 0 时黄色提示：「台账与流水累计不一致，差额已归入『无入库日期』档」，并给出正负方向含义：正 = 台账多（多为历史直改台账）、负 = 流水多（多为先出后入） |
| 口径说明 | 页面底部一行小字：「金额 = 当前加权平均单价 × 结存数量，仅含非限制库存；库龄为 FIFO 分层估算，不对应逐批实际成本」 |
| 明细表 | 物料 / 仓库 / 批次 / 结存量 / 单价 / 金额 / 库龄（最老~最新，悬浮出层明细）/ 最老档位 / 最后动销 / 停用天数 / 标记（正常 / 慢动销 / 呆滞 / 未知） |
| 列宽预算 | 视口 1560、侧栏 232 → 约 1300px：物料 190 / 仓库 120 / 批次 130 / 结存量 90 / 单价 90 / 金额 110 / 库龄 130 / 档位 90 / 最后动销 100 / 停用天数 80 / 标记 80 = **1210px**，余量 90px（坑 43/59：加列前先算总和） |
| 数字类型 | 后端 `long` / `BigDecimal` 序列化策略不统一，卡片与分页一律 `Number(v || 0)` 再运算（坑 124） |
| 空态 | 「当前没有非限制库存」/「该筛选条件下没有记录」——不用 `el-empty` 英文默认文案 |
| 档位中文 | `0-30 天` / `31-60 天` / `61-90 天` / `91-180 天` / `180 天以上` / `无入库日期` |

## 6. 测试口径（`StockAgingTest`，22 例）

| # | 用例 | 断言要点 |
|---|------|---------|
| 1 | `singleLayer` | 一笔入库 100、无出库 → 1 层，`oldestAgeDays = newestAgeDays`，数量 100，`reconQty = 0` |
| 2 | `fifoConsumesOldest` | 入 100（10 天前）+ 入 50（2 天前），出 120 → 剩 30 全在「2 天前」层，最老库龄 = 2 |
| 3 | `fifoExactConsume` | 出 100 恰好耗尽首层 → 只剩第二层，层数 1 |
| 4 | `fifoOverIssue` | 入 100 → 出 150（队列空，`overIssuedQty = 50`）→ 再入 100：台账净 50、层剩 50、`overIssuedQty = 50`，不以异常抛出 |
| 5 | `bucketsDistribute` | 四层分别 10/45/100/200 天 → 落在 `0-30`/`31-60`/`91-180`/`180+` 四档，金额各自正确 |
| 6 | `reconPositiveFillsNoDate` | 台账比回放多 100（模拟直改台账）→ 出现 `NO_DATE` 层，`reconQty = 100`，层合计 == 台账 |
| 7 | `reconNegativeTrimsOldest` | 回放比台账多 → 从最早层裁掉，`reconQty < 0`，层合计 == 台账 |
| 8 | `qcBucketExcluded` | 同键 `qc_qty = 40` → 不进层、不进金额，行上 `qcQty = 40`，汇总 `qcQty` 含它 |
| 9 | `transferPairNeutral` | A 仓转出 4、B 仓转入 4：A 仓层减 4、B 仓层加 4，两仓合计金额不变 |
| 10 | `statusTransferOutConsumesFifo` | `UN_TO_QC` 的 `UNRESTRICTED −12` 按 FIFO 从最老层扣减；`QC` 桶那条不参与 |
| 11 | `idleDaysFromLastOut` | 最后一笔 `SALE_OUT` 在 100 天前 → `idleDays = 100`、`idleTag = SLOW` |
| 12 | `deadOver180` | 200 天无消耗 → `DEAD`；`slowAmount`/`deadAmount` 汇总正确 |
| 13 | `transferIsNotConsumption` | 只有 200 天前的 `TRANSFER_OUT` → `idleTag` 仍是 `DEAD`（调拨不算动销，D15） |
| 14 | `ledgerTotalMatchesLedger` | `ledgerTotalAmount` == `Σ(inv_stock.quantity × cost_price)`（同一算式、同一范围）。**不与 M40 估值表的 `totalAmount` 直接比**：那张表是「流水累计净额」口径（含 `OPENING_IN`），与「台账单价 × 数量」本是两条路（坑 40/75），要对比时必须显式扣期初 |
| 15 | `filterDoesNotChangeLedgerTotal` | 造两行（一行只有 `180+` 层、一行只有 `0-30` 层），加 `bucket=180+` 后 `filteredAmount` 只剩前者、`ledgerTotalAmount` 不变 |
| 16 | `bucketSummaryOverAllRows` | 造 25 行、`pageSize = 20`、**不筛分档**：六档 `qty` 之和 == `filteredQty`；`rowCount` 之和 **≥ 25** 且每档 `rowCount ≤ 25`（跨档行会被多档各计一次，D8）；汇总不按当前页（D9） |
| 17 | `asOfMustBeToday` | 传昨天 → `10001`；传未来 → `10001`；不传 → `asOf` 为今天 |
| 18 | `warehouseFilter` | 只传 `warehouseId` → 只回该仓的行；`ledgerTotalAmount` 是该仓范围的合计（仓库属于 D7 的「范围」，改了它变数是**正确**的） |
| 19 | `emptyStock` | 库里没有 `quantity > 0` → 0 行、所有合计为 0，不抛 |
| 20 | `zeroQtyRowIgnored` | `quantity = 0` 但 `qc_qty > 0` 的行不出现在明细里 |
| 21 | `zeroCostPrice` | `cost_price = 0` → 金额 0、档位照常，不报错（坑 45 同源：0 值不要变成异常） |
| 22 | `noDateOnlyIsUnknown` | 台账有量、流水全被 `stock_status <> 'UNRESTRICTED'` 滤掉 → 整行落 `NO_DATE`、`idleTag = UNKNOWN`、`idleDays` 为 null，`unknownAmount` 计入 |

**必跑回归**：`InventoryCostLedgerTest`(14)、`StockOpeningTest`、`StockDailySnapshotTest`、`StockStatusTest`、`SerialTraceReportTest`(20)。
- 前三个锁「结存金额 / 期初 / 日结快照」口径——库龄与它们同源取数（`inv_stock.quantity × cost_price`）；
- `StockStatusTest` 锁三桶语义，本报表完全建立在 `stock_status='UNRESTRICTED'` 上，桶语义一改它就错；
- `SerialTraceReportTest` 共用 `TransTypeScope`（D15 要往里加常量）。

## 7. 自审

| # | 自查 | 结论 |
|---|------|------|
| Q1 | 「层合计 = 台账」这个不变量会不会在某些场景被破坏？ | 只有两个入口能破坏：`reconQty > 0` 补 NO_DATE 层、`reconQty < 0` 裁最早层。两个入口都在计算器里，单测例 6/7 直接断言。第三处风险是「同一键有多行 `inv_stock`」（理论上被 `uk_inv_stock` 挡住），计算前先按键 `SUM(quantity)` 汇总，重复行不会导致层翻倍 |
| Q2 | 金额用当前单价，那「老层」的价值是不是失真？ | 是，但这是**刻意的**：库龄报表回答「这些货值多少钱、躺了多久」，不是「这批货当初花了多少钱」。用历史成本算会让合计与 1405 差一个永远说不清的数（D3）。设计文档必须在页面上写一句口径说明，避免财务拿它当「存货跌价准备」的依据 |
| Q3 | 调拨算不算动销？ | 不算（D15）。反例很具体：仓库搬迁时把呆滞料从主仓搬到备仓，若算动销，呆滞料会被「搬没了」。例 13 锁死 |
| Q4 | 状态转移（`UN_TO_QC`）算不算动销？ | 也不算（不在 D15 白名单）。但它**要从 FIFO 队列里扣减**——货确实离开了非限制库存（例 10）。这两件事必须分开：扣减是「数量口径」，动销是「需求口径」 |
| Q5 | 分档汇总跟筛选、台账全量不跟筛选——会不会让人以为是 bug？ | 这是坑 64 的判据两侧。为避免误解，前端把两个数字放在不同位置并各带一句说明（「台账合计（对账用，不随筛选）」/「本次筛选合计」），字段名也分开（`ledgerTotal*` vs `filtered*`） |
| Q6 | 流水超过 20 万条直接报错，用户会不会觉得"查不了"？ | 会给 `txCount` 与实际上限，并提示「按仓库或物料缩小范围」。真机 317 条，正常中小企业一年也就几万条；真有百万级流水的客户，需要的是「按批次预聚合的库龄快照表」而不是实时回放——那是另一个量级的工程，写进不做清单 |
| Q7 | `asOf` 只允许今天，需求上够吗？ | 够。用户真正要的是「现在库里躺了多久」，历史时点属于审计追溯（SAP 也要单独的 `MB5B`）。硬拒绝比给个假数好（D12） |
| Q8 | 明细「一行一键、库龄给区间」会不会看不出分布？ | 区间 + 悬浮层明细能覆盖 90% 场景；真要逐层看，悬浮里每层都有「入库时间/数量/库龄/档位」。如果用户后续要求「按层拆行」，那是新增一个视图、不是改这个视图（D8） |
| Q9 | 有没有可能某个键的流水全被 `stock_status <> 'UNRESTRICTED'` 过滤掉，但台账 `quantity > 0`？ | 会——历史数据里可能有 `stock_status` 为 NULL 的旧流水（真机当前 NULL = 0 条，但迁移前的老库可能有）。这种键会整段落进 `NO_DATE` 层，`reconQty` 等于全部结存。这正是差额机制存在的意义：**它不会算错金额，只是诚实地说「不知道这批什么时候进的」** |
| Q10 | 22 例够不够？有没有漏掉的边界？ | 补两个已在表内但值得点明的：例 1（单层）与例 3（恰好耗尽）是 FIFO 最易写错的两处（`>=` vs `>`）；例 19（空库）与例 20（纯质检行）保证「没有库存」和「只有质检库存」都不崩。缺「同一物料多仓库」的用例（例 9 覆盖了调拨两仓），可接受 |
| Q11 | 六档 `rowCount` 之和为什么允许 ≠ 行数？这个「不守恒」会不会被误判成 bug？ | 会，所以 D8 与例 16 都写明了。一行 300 件里 100 件躺了 200 天、200 件是昨天进的，这一行同时属于 `180+` 和 `0-30` 两档——「行数」这一维本来就不该守恒。**守恒的是数量与金额**，这两条例 16 严格断言 |
| Q12 | `ageDetail` 只回 20 层，用户会不会觉得「层数少了」？ | `layerCount` 给总数，前端悬浮里写「共 N 层，显示最近 20 层」。反过来若全量返回，`MAT-001` 这种被反复入库的物料单行就有 66 层，一页 20 行 = 1300 层，响应体几 MB、表格悬浮卡顿——为了「全看到」牺牲「打得开」不值得 |

## 8. 影响面

| 面 | 变化 |
|----|------|
| 新增文件 | `report/dto/StockAgingRow.java`、`AgingBucket.java`、`AgingLayer.java`、`StockAgingResponse.java`；`report/support/StockAgingCalculator.java`（纯函数）；`report/mapper/StockAgingMapper.java`；`report/service/StockAgingService.java`；`report/controller/StockAgingController.java`；`yichen-erp-admin/src/test/java/com/yichen/StockAgingTest.java`；`yichen-erp-ui/src/views/report/StockAging.vue`；`e2e/m72-stock-aging.mjs` |
| 修改文件 | `router/index.ts`（+1 路由）、`views/layout/Index.vue`（+1 菜单）、`api/report.ts`（+1 函数 + 类型，该文件已承载报表接口）、`report/support/TransTypeScope.java`（新增 `CONSUME_SQL` 常量 + `isConsume` 判断，**不动 `BOOKED_SQL` / `NEUTRAL_SQL`**） |
| 数据库 | **无迁移**：纯读，不建表。既有 `idx_inv_trans_material` 是 `(tenant_id, material_id, created_time)`，本报表按 `trans_time` 过滤/排序、走内存回放，20 万条内无需新索引；**若将来单客户流水上百万，需要补 `(tenant_id, stock_status, trans_time)` 部分索引并改成预聚合快照**，届时另开一个里程碑做迁移 |
| 既有报表 | 只读复用 `TransTypeScope`（D15 白名单新增一个常量，不改既有白名单）；不动周转率、不动估值 |
| 权限 | 复用 `report:analysis`，**不新增权限码**（D13） |
| 风险 | ① 回放口径与用户直觉不符（金额用当前单价）→ 页面上写清；② 差额被误读成 bug → 用黄色提示 + 文案解释；③ 流水量大的客户首次打开慢 → `txCount` + 上限守卫 |

## 9. 交付记录

| 项 | 内容 | 证据 |
|----|------|------|
| 迁移 | **无**（纯读报表，不需要新表 / 新列 / 新权限） | 真机 Flyway 仍停在 `v71` |
| 后端 | `report/support/TransTypeScope`（+`CONSUME_SQL`/`CONSUME_TYPES`/`isConsume`）、`report/support/StockAgingCalculator`（纯函数 FIFO 回放，与 Spring 无关，单测可直接喂流水）、`report/mapper/StockAgingMapper`（`selectStockKeys`/`countTransactions`/`selectTransactions`/`selectLastOut`）、`report/service/StockAgingService`、`report/controller/StockAgingController`（`GET /api/v1/reports/stock/aging`，`report:analysis`）、4 个 DTO（`AgingLayer`/`AgingBucket`/`StockAgingRow`/`StockAgingResponse`） | `mvn -o install -pl yichen-erp-report` 通过 |
| 后端自审发现并修掉 | ① 分档汇总原本读 `ageDetail`，而 `ageDetail` 只带最近 20 层 → 层数 > 20 的老物料会让「六档之和 = filteredQty」破掉。改为行内另存 `bucketQtyMap`（`@JsonIgnore`，完整层的档位汇总），汇总与 `bucket=NO_DATE` 筛选都改读它（例 5/16/22 锁死）② `stock_status` 用 `COALESCE(...,'UNRESTRICTED')` 而不是等值判断：历史流水该列为 NULL 时会把整段结存推进「无入库日期」档（数量对、库龄全丢） | 设计 §4.1/§4.2 |
| 测试 | `StockAgingTest` **22 例**（FIFO 回放 4、档位与差额 3、桶与状态转移 2、调拨 1、呆滞 3、两套合计与分页 3、边界 5、仓库筛选 1） | `Tests run: 22, Failures: 0, Errors: 0`；首次跑挂 2 例全是**断言写错**（`overIssuedQty` 应 50 写成 100、`TRANSFER_IN` 昨天应为 1 天写成 0），实现一行未改 |
| 必跑回归 | `InventoryCostLedgerTest`(14) + `StockDailySnapshotTest`(3) + `StockStatusTest`(5) + `StockOpeningTest`(16) + `SerialTraceReportTest`(20) | 合计 **58 例全绿**；`StockStatusTest` 是本报表的地基（桶语义一改就错），`SerialTraceReportTest` 与 `TransTypeScope` 共用 |
| 前端 | `views/report/StockAging.vue`（筛选条 + 三张指标卡 + 六档卡片 + 11 列明细 + 分页 + 口径小字；库龄列悬浮出分层明细）、`api/report.ts` 加 4 接口类型 + `stockAging()`、`router/index.ts` 与 `views/layout/Index.vue` 各加一行（坑 49 三处同改，图标 `Clock` 必须 import，坑 13） | `npx vue-tsc --noEmit` 无输出、`npx vite build` 15.70s 通过 |
| 真机验收（9 场景） | ① 全量 37 行 / 1028 件 / 75,188.0581，`txCount` 227 ② 六档之和 = 台账数量 ③ `bucket=180+` 时 `filtered` 缩小而 `ledgerTotal` 不变 ④ `idleTag=DEAD` ⑤ `sort=age` 降序 ⑥ `asOf=昨天` → `10001 库龄只支持当前时点` ⑦ 空库 0 行但六档齐全 ⑧ `warehouseId` 只回该仓 ⑨ 关键字按物料编码/名称 | `curl` 逐条核对，见下 |
| 真机天然素材 | `MAT-001 / MES 原料仓 / DEFAULT`：台账 116，流水里**出库先于入库**（`CK20261216-001` 之前有领料）→ `overIssuedQty = 100` 被单独计数而非静默抹平，7 层合计 87+20+1+3+1+3+1 = **116 = 台账**，「层合计 = 台账」不变量在真实脏数据上成立 | 造数前的首轮 `curl` 输出 |
| 老库龄造数 | 为验「180+ / DEAD / NO_DATE」三条路径，真机临时造 2 个结存键（`AGING-E2E-OLD` 10 件 @200 天前入库、`AGING-E2E-NODATE` 50 件无流水）+ 1 条流水，验完**立即删除**并复核回到 37 行 / 1028 件 | 造数后：39 行 / 1088 件 / 75,488.06，`180+` 10 件 50.00、`NO_DATE` 50 件 250.00、`DEAD` 1 行 |
| 浏览器回归 | `e2e/m72-stock-aging.mjs` | **23 OK / 0 FAIL**；四张截图 `m72-01-overview.png`、`m72-02-bucket-filter.png`、`m72-03-dead.png`、`m72-04-layer-popover.png`、`m72-05-empty.png` |
| 回归中修掉的 3 处 | ① 每行的库龄悬浮层里还有一张子表，`el-popover` 默认预渲染 → 20 行页面 DOM 里挂 **21 张 table**，按 `.el-table__body-wrapper` 取行会数到 86。修：popover 加 `:persistent="false"`（懒渲染）+ 主表加 `class="aging-table"` 作为回归锚点 ② 固定 `waitForTimeout(1800)` 在 dev 冷编译下读到 `data = null`（卡片 0 张、合计 0.00）——假失败。修：`waitForFunction` 等六张卡片出现 ③ 列宽两次重调：`2026-12-14` 在 100px 里折行（→116px，从批次列借 16px）、`180 天以上`/`无入库日期` 在 90px 里折行（→110px，从结存量与库龄各借 10px），总宽保持 1210px | 截图前后对比 |
| 文档同步 | 本文档 §9、`AGENTS.md`（M72 进度段 + 踩坑 125/126/127）、`e2e/README.md` 一行 | 同批提交 |

**验收口径结论**：`ledgerTotal*` 只随「仓库 + 关键字」变（对账），`filtered*` 随视图变（页面自证），六档 `qty` 之和恒等于 `filteredQty`、`rowCount` 之和 ≥ 明细行数——三条在单测（例 15/16）与真机造数后都成立。

