# 批次管理设计（M16–M18）

> 目标：让库存真正按批次记，并把「状态转移 / 质检放行」从「唯一一行 DEFAULT」扩展成「按批搬量」。
> 对标 SAP 的批次管理（`MCH1` / `MCHA` / `MCHB`，移动类型 101 带批次、321/343 按批次转状态）、Oracle 的 Lot/Serial 控制、用友金蝶的「批号管理」。只对齐中小离散制造需要的核心：**入库带批、出库按批、台账按批、状态转移按批**；不做批次特性值、批次派生、批次有效期预警（列入 M18 备选）。

## 1. 为什么现在做，以及为什么不能直接做「批次状态转移」

M14 把库存拆成非限制 / 质检 / 冻结三列，M15 让 MES 判定后自动放行。两次实现里 `InventoryService` 都写死了 `BATCH_DEFAULT`：

- `getOrCreateStock(materialId, warehouseId)` 固定 `batch_no = 'DEFAULT'`
- `increase` / `decrease` / `getStock` / `transferStatus` / `writeTransaction` 全部写死 `DEFAULT`
- 采购入库（`PurchaseReceiveService:215`）、销售出库（`SalesDeliveryService:220`）、调拨（`InvTransferService:154/157`）、库存调整（`InventoryController:105/108`）、开放平台（`OpenApiWriteService:85/89`）都没有批次入参

所以「给状态转移单加批次字段」这一条路走不通：**全库每个物料仓只有一行 `DEFAULT`**，加了字段也只能填 `DEFAULT`，等于给一个永远一行的表做无用功。必须先让库存真的分批发。

好消息是底层不用改：

- `inv_stock` 的唯一索引是 `uk_inv_stock (tenant_id, material_id, warehouse_id, batch_no) WHERE deleted = FALSE`（V5），多批次本来就允许
- `inv_transaction.batch_no`、`inv_stock_daily` 的口径都不用动：`StockDailyService.totalsOf` 是按「行数量 × 行成本」累加，多批次行天然汇总正确
- `InvStockMapper.moveStatusQty` 第 3 个参数就是 `batchNo`，只是调用方传了常量

## 2. 成本口径的变化（必须先说清）

现在：`inv_stock` 每个「物料 + 仓库」一行，`cost_price` 是这个仓的移动加权成本。

批次化后：每个「物料 + 仓库 + 批次」一行，`cost_price` 变成**批次内的移动加权**。这不引入新表，但有三个必然结果：

1. **同一次入库的不同批次可以不同价**——这才是批次的意义（同一物料两批采购价不同，出库按哪批取哪批的成本）
2. **物料层面的总成本 = Σ(批数量 × 批成本)**，`totalsOf` 已经是这个算法，日结/周转/库存金额报表不用改
3. **`getStock(materialId, warehouseId)` 的语义要收窄**：它现在返回「这个仓唯一那行」，批次化后必须明确「返回 `DEFAULT` 批」。所有需要跨批汇总的地方改走 `sumByMaterial`（已有 `totalsOf` 的实现方式），不要再假设单行

## 3. 分期与范围

### M16-A｜入库带批 + 台账按批（本次做）

- V29：`purchase_receive_item` 加 `batch_no VARCHAR(64)`（可空，空 = `DEFAULT`）
- `InventoryService.increase` 加带 `batchNo` 的重载（旧签名委托 `DEFAULT`，零行为变化）；`getStock(materialId, warehouseId, batchNo)` 新增，旧版固定查 `DEFAULT`
- `writeTransaction` 内部透传批次，流水 `batch_no` 记真实批次（现在恒为 `DEFAULT`）
- 采购入库审核按明细批次入库；重复批次行合并（同一单据同物料同批次多行 → 累加，避免撞唯一索引）
- 开放平台 `StockWriteRequest` 加 `batchNo`（可选），`inbound` 透传；ERP 侧与 MES 侧 DTO 同步（两仓契约字段必须一一对应）
- 台账页加「批次」列 + 批次关键词筛选；入库明细行加批次输入框
- **出库保持 `DEFAULT`**，但 `decrease` 在「`DEFAULT` 不足而其它批次有量」时报可操作的错：`可用 3，需要 5（另有批次 B20261201 结存 20，请指定批次）`——不能静默扣 `DEFAULT` 然后报「库存不足」

### M16-B｜出库按批（下一步）

- V30：`sales_delivery_item` 加 `batch_no`；领料出库（MES `outbound` 调用点）加批次
- `decrease(..., batchNo)` 重载：指定批次只扣该批；未指定时按「`DEFAULT` 优先，其次按入库时间最早」兜底（不做完整 FEFO，只做 FIFO）
- 前端出库明细行的批次选择器：给物料 + 仓库，列出有可用量的批次与数量

### M16-C｜调拨按批 + 批次追溯（更后期）

- 调拨单明细带批次（同批转仓，禁止跨批合并）
- 批次追溯报表：按批次查入库来源（采购单/工单）与出库去向（销售单/领料单）
- 效期与临期预警（需要 `base_material` 加 `shelf_life_days`，`inv_stock` 加 `production_date/expiry_date`）

### 不做项（明确划掉）

- 批次特性值 / 批次分类（SAP `MCH1` 的 class 体系）
- 批次派生与批次继承（父批 → 子批）
- 序列号管理（SAP serial number，与批次是两套维度）
- 自动批次确定策略（SAP 的 batch determination，按规则自动选批）

## 4. 关键实现约定

1. **`DEFAULT` 是「未指定批次」的桶，不是「批次管理没启用」的标记**。同一个物料允许同时存在 `DEFAULT` 与真实批次行（历史数据 + 新数据共存），查询时必须能一起呈现。`batchNo` 为 null/空串时一律归一成 `DEFAULT`，不要留 null——唯一索引对 null 是分开的，会造出重复行
2. **`getOrCreateStock` 必须按批次取行**：`(material, warehouse, batch)` 三键查，查不到再插。查的时候必须带 `batch_no` 条件，否则会拿到别的批次行去 `updateById`
3. **流水余额 `balance_qty` 记本批次本状态的余量**，不是跨批总量——批次化后两者不再相等
4. **状态转移（M15 放行）按批搬**：`transferStatus` 加 `batchNo` 重载；放行接口从最近一条 `MES_IN` 流水取 `batch_no`（而不是取 `DEFAULT`），再按该批次搬。这样「整批放行」在批次化后语义自动正确
5. **未指定批次的旧调用点行为不变**：8 个调用点全部走旧签名 → `DEFAULT`，M16-A 不改变任何既有单据的结果，只是新增能力

## 5. 测试计划（M16-A）

新增 `BatchStockTest`（继承 `PostgresIntegrationTest`）：

| 用例 | 断言 |
|------|------|
| 同物料两批次入库 | `inv_stock` 两行，各自数量与批次成本；物料总数量与总金额 = 两者之和 |
| 采购入库带批次审核 | 明细 `batch_no=B1` → 台账出现 `B1` 行；流水 `batch_no=B1` |
| 同单据同物料同批次两行 | 合并成一行，不撞 `uk_inv_stock` |
| 出库 `DEFAULT` 不足、其它批次有量 | 抛 30001，文案含「另有批次 B1 结存 X，请指定批次」 |
| 批次移动加权 | 同批两次不同价入库 → 该批 `cost_price` 为加权值；另一批成本不受影响 |
| 日结跨批汇总 | `inv_stock_daily.value` = Σ(批数量 × 批成本) |
| 开放平台入库带 `batchNo` | 台账落对应批次行；幂等重放不重复建行 |
| 质检放行按批 | 入库 `batchNo=B1` + `UNQUALIFIED` → 放行后 `B1` 行 `qc_qty=0 / quantity+=X`，不碰其它批次 |

## 6. 验收口径（M16-A）

1. `mvn -q clean package` 全绿（88 → 约 96）
2. 真机：采购入库单两行同物料、批次 `B1` / `B2`，审核后台账两行、流水两行带批；出库不指定批次时 `DEFAULT` 有量正常扣，`DEFAULT` 无量时给「请指定批次」的提示
3. 浏览器：台账「批次」列显示 `DEFAULT` 与真实批次；按批次筛选命中；入库明细批次输入框可填可空
4. 既有 88 个用例全绿 = 零回归（这是本次最重要的验收线，因为动的是所有库存写入口）

## 7. 风险

- **成本口径变化是语义级改动**：批次化后同一物料的库存金额不再由单一 `cost_price` 决定。任何「取 `getStock(...).getCostPrice()` 当物料成本」的地方都会变成「取 DEFAULT 批的成本」。开工前先 grep 一遍 `getCostPrice()` 的消费方（退料单价反查、调拨成本、销售成本、MES 回写定价），逐个确认是否应改成「按流水批次」或「按物料加权」
- **批次行爆炸**：每批一行，`inv_stock` 行数会明显上升。台账分页与按物料聚合的 SQL 要确认走索引（`uk_inv_stock` 前缀是 `tenant_id, material_id, warehouse_id`，按物料查没问题）
- **MES 侧契约**：`StockWriteRequest` 加 `batchNo` 必须两边同时改，否则 Jackson 静默丢弃、签名通过、数据丢失（`AGENTS.md` 已有同类踩坑）
- **回退成本**：M16-A 只加列与重载，旧路径行为不变，可以只回退前端或只回退 MES 调用方

## 8. 实施记录（M16-A 已交付，2026-12-17）

实际落地的与第 4–6 章的差异，以本节为准：

- **测试计划落地成 8 个用例**（`BatchStockTest`）：入库带批建行且流水记批次 / 多批次共存互不串量与成本 / 采购入库明细带批 / 批次归一与超长 10001 / 状态转移只动目标批次 / 转移超批次余量 30001 点名批次 / 未指定批次出库提示其它批次 / 质检放行按入库批次定位。计划里的「同单据同物料同批次两行合并」与「日结跨批汇总」由唯一索引与既有 `StockDailyService` 天然保证，未单独立用例（口径已在第 4 章论证）
- **第 7 章点名的 `getCostPrice()` 消费方已逐个核过**：`InventoryService` 自己（移动加权、调整）、`StockDailyService`（按行数量×行成本累加，天然按批）、`InvCheckService` / `InvTransferService`（两参 `getStock` = DEFAULT 桶，属 M16-B 的出库侧）、`OpenApiWriteService`（已改为「批内成本优先、无则退回 DEFAULT」）。结论：**没有需要改成「按流水批次取价」的地方**，退料单价反查走的是 `inv_transaction` 的 `biz_no`，与批次无关
- **额外做的两处**（计划外但必需）：状态转移的 `fillDisplay`「源状态现有」改为按明细批次取（否则展示 DEFAULT 桶、提交后 30001）；`getStock` 的 `selectOne` 补 `LIMIT 1` + `orderByAsc(id)`，防历史重复行导致成本随机跳变
- **风险第 1 条已被本次实测确认**：成本口径确实是语义级改动——同一物料不同批次的 `cost_price` 现在各自移动加权（实测 6.5 与 9.0 并存），任何「拿 DEFAULT 桶成本当物料成本」的地方在多批次场景下都会失真，M16-B 做调拨/销售成本时要按明细批次取价
- **风险第 2 条（批次行爆炸）暂未观测到问题**：按物料查走 `uk_inv_stock` 前缀索引，台账分页与按物料聚合均未变慢（开发库量级不足以下结论，留待真实数据）
- **风险第 3 条（MES 契约）按约定两仓同步改了**，ERP `StockWriteRequest.batchNo` ↔ MES `StockWriteRequest.batchNo`，`WorkOrderCompletedHandler` 把 `productBatchNo` 真正传过去
- **新发现的限制（计划未覆盖）**：调拨 / 盘点 / 销售出库 / MES 领料仍不带批次，`DEFAULT` 桶无货时会 30001（文案点名其它批次），即**多批次物料暂时无法走这些路径**。这不是可接受的中间态，M16-B 必须紧接着做，期间不建议在采购入库里填批次做长期业务
