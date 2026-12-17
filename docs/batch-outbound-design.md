# 出库按批设计（M16-B）

> 前置：M16-A 已让「入库带批、台账按批、状态转移/放行按批」跑通（见 `batch-management-design.md` §8）。
> 本次把**出库侧**补齐：销售出库、MES 领料出库、调拨、盘点都能按批次动库存，未指定批次时按 FIFO 自动分配。
> 对标 SAP 的出库批次确定（`MIGO` 批次必输 / 批次确定策略 `MBC1`）、Oracle 的 lot 挑库、Odoo 的 `removal strategy = FIFO`。

## 1. 为什么这一步不能省

M16-A 之后库里已经可能出现非 `DEFAULT` 批次行，但四条出库路径仍全部扣 `DEFAULT` 桶：

| 路径 | 现状 | 后果 |
|------|------|------|
| 销售出库 `SalesDeliveryService:220` | `decrease(m,w,qty,...)` → DEFAULT | 批次货无法发货（30001） |
| MES 领料 `OpenApiWriteService` outbound | 已收 `batchNo`，但不传就走 DEFAULT | 同上 |
| 调拨 `InvTransferService:154/157` | 两参 `getStock` + 两参 `decrease`/`increase` | 同上，且成本取 DEFAULT 桶的价 |
| 盘点 `InvCheckService:110/164` | 两参 `getStock` 取账面 + `adjustQty` 无批次 | 账面读成 0，整批算成盘盈 |

也就是说：**只要有一张入库单填了真实批次，这四条路径就报「库存不足」，功能直接不可用**。这是 M16-A 明确标注的必做后续。

## 2. 分配策略（本次唯一的语义决策）

出库有两个入口形态：

1. **指定批次**：只扣该批，不足就报 30001（文案给该批余量）
2. **未指定批次**：跨批自动分配。顺序 = `DEFAULT` 优先 → 其余按 `inv_stock.created_time`（建账时间）升序 → 同时间按 `id` 升序

为什么 `DEFAULT` 优先而不是纯 FIFO：M16-A 之前的所有库存都在 `DEFAULT` 桶，先扣它能保证「老库存先出」，也避免新旧两套台账混着走时老货永远压仓。这是对 SAP「批次确定策略里把无批次库存当第一优先级」的简化。

**只做 FIFO，不做 FEFO**：效期字段（`production_date` / `expiry_date`）在 M16-C 才加，现在没有排序依据，声称 FEFO 是假的。

分配是**逐批扣减**，每批写一条 `inv_transaction`（各自成本），所以：

- 出库接口的返回值必须从「变动后余量（单批）」升级成 `IssueResult{totalQty, totalCostAmount, allocations[]}`
- 销售出库的成本结转不能再用 `lastOutCostAmount`（只取最近一条流水），必须改成「按业务单 + 物料 + 出库类型**求和**」

## 3. 数据模型（V30）

| 表 | 加列 | 说明 |
|----|------|------|
| `sales_delivery_item` | `batch_no VARCHAR(64)` | 可空；空 = FIFO 分配 |
| `inv_transfer_item` | `batch_no VARCHAR(64)` | 可空；空 = 从源仓 FIFO 分配，按分配结果逐批入目标仓 |
| `inv_check_item` | `batch_no VARCHAR(64)` | 可空；空 = `DEFAULT` 桶（盘点按批盘，必须明确批次，不猜） |

不加索引：这三张表都是按单据头 id 查明细，没有「按批次反查单据」的查询需求（追溯报表在 M16-C）。

## 4. 服务层改动

### `InventoryService`

- 新增 `issue(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo)`：
  - `batchNo` 有值 → 单批 `decrease`（沿用 30001 与批次文案）
  - `batchNo` 空 → 查该物料仓所有「非限制可用量 > 0」的行，按 §2 顺序切片扣减；累计不足抛 30001，文案写「可用 X（跨 N 批），需要 Y」
  - 返回 `IssueResult`（含每批 `batchNo / qty / unitCost / amount`）
- `decrease` 保持原语义（只扣指定批 / DEFAULT），`issue` 是它的分配层，不改既有调用点行为
- 新增 `adjustQty(..., batchNo, ...)` 重载：盘点按批修正（盘盈按盘价重算该批成本，盘亏扣批数量）
- `lastOutCostAmount` 改成按 `bizId + bizType + materialId + transType` **求和**（跨批多条流水），语义从「最近一条」变成「本单该物料的出库成本合计」——这是 M16-B 下唯一能算对的口径

### 销售出库（`SalesDeliveryService`）

- 明细带批次 → `issue(...)`；成本结转用 `IssueResult.totalCostAmount`，不再依赖 `lastOutCostAmount`

### 调拨（`InvTransferService`）

- 明细带批次 → 只转该批；空 → `issue` FIFO 分配，然后按分配结果**逐批** `increase` 到目标仓（每批成本保留，目标仓可能出现多批次行）
- 回写明细 `price` 改为「加权平均结转价」= Σ金额 / Σ数量，明细表加展示字段 `batchNos`（逗号串）说明这次到底转了哪些批

### 盘点（`InvCheckService`）

- 明细批次可空（空 = DEFAULT），账面数量、成本都按该批取；审核时 `adjustQty` 带批
- 创建时若该物料仓「该批次无台账但其它批次有量」，报错要求明确批次——不能让人对着一行 0 盘出「盘盈 100」

### 开放平台（MES 领料）

- `outbound` 已收 `batchNo`，改为走 `issue(...)`（不传 = FIFO）；响应增 `batchAllocations`（可选，列表），让 MES 能看到实际扣了哪几批
- MES 侧领料单没有批次字段，本轮**不新增**，一律 FIFO 兜底

## 5. 前端

- 销售出库明细、调拨明细、盘点明细各加「批次」列；批次用**下拉**（该物料+仓库下有量的批次 + 余量），而不是手输——手输一批不存在的批次只会换来 30001
- 下拉数据来自 `GET /inventory/stocks?materialId=&warehouseId=`（M16-A 已支持按批返回），空值选项文案「自动（FIFO）」
- 调拨/盘点明细的「批次」留空 = 自动 / DEFAULT，页面提示要说清两者的区别

## 6. 测试计划（`BatchOutboundTest`）

| 用例 | 断言 |
|------|------|
| 指定批次销售出库 | 只扣该批，其它批不动；流水 `batch_no` 正确 |
| 未指定批次跨批 FIFO | `DEFAULT` 先扣完再扣次早批次；产生多条流水；`totalCostAmount` = Σ |
| 未指定批次且所有批都不足 | 30001，文案含「跨 N 批可用 X」 |
| 调拨按批 | 源仓该批减少、目标仓出现同批次行、成本一致 |
| 调拨 FIFO 跨批 | 源仓两批各扣一部分、目标仓两批各增对应量 |
| 盘点按批 | 按批账面读数正确；盘亏扣该批；盘盈按盘价重算该批成本 |
| 盘点未指定批次而该物料已有真实批次 | 报 10001，要求明确批次 |
| 销售出库成本结转 | 跨批出库后凭证 6401 金额 = 各批数量×批成本之和 |

## 7. 风险与不做项

- **行为变化**：`issue` 的 FIFO 只影响「未指定批次」的出库，M16-A 之前的库存在 `DEFAULT` 桶会优先出，实际等价于旧行为；但一旦有真实批次且 `DEFAULT` 已空，出库会开始扣真实批次——这正是目的，不是回归
- **成本口径**：跨批出库的成本是加权平均（Σ金额/Σ数量），与「移动加权」在多批场景下不完全等价（后者是物料级），差异必须能追溯——所以明细记 `batchNos`
- **不做**：FEFO / 批次替换规则 / 出库批次锁定（拣货占用）、序列号、调拨跨批合并成一行的展示

## 8. 实施记录（2026-12-17 已交付）

**V30**（`V30__outbound_batch.sql`）：`sales_delivery_item` / `inv_transfer_item` / `inv_check_item` 各加 `batch_no VARCHAR(64)`（可空：空表示「审核时自动分配」，不是 DEFAULT）。

**服务层**

- `InventoryService.issue(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo) → IssueResult`：指定批次走单批扣减，未指定走 FIFO（`ORDER BY CASE WHEN batch_no='DEFAULT' THEN 0 ELSE 1 END, created_time, id`，且只挑 `quantity - locked_qty > 0` 的桶）；每批一条 `inv_transaction`，成本 `|cost_amount|/|quantity|` 取批成本；不足时抛 30001 并点名「跨 N 批可用 X」，整单回滚
- `IssueResult`：`totalQty` / `totalCostAmount` / `allocations[]` + `batchNos()`（逗号串）+ `averageUnitCost()`
- `outCostAmount(bizId, bizType, materialId, transType)` 取代 `lastOutCostAmount`：跨批出库有多条流水，**必须求和**，取「最近一条」会把成本按最后一批的单价结算
- `increase` 补 8 参带批重载（调拨转入用，不传质量标签）；`countBatches` / `totalStock` 供盘点守卫与「变动后结存」使用
- 销售出库：建单时 `batchNo` 空存 `null`（不能 normalize 成 DEFAULT，否则等于强制扣默认桶）；审核改走 `issue`，成本分录直接用 `totalCostAmount`，并把实际分配到的批次回写明细
- 调拨：源仓 `issue` → 按 `allocations` 逐批 `increase` 到目标仓（批次随货走、成本按源批），明细回写 `batchNos` 与加权价
- 盘点：账面按批次快照；**未指定批次而该物料在本仓有真实批次 → 10001**；审核 `adjustQty` 带批次
- 开放平台出库：改走 `issue`（MES 领料没有批次概念，靠 FIFO 兜底），响应新增 `batchNos`，`balanceQty` 改为该物料在该仓的**总量**

**前端**：销售出库 / 调拨 / 盘点三张单的明细各加「批次」下拉（数据源 `/inventory/stocks?materialId&warehouseId`，选项带余量或账面量），空值文案「自动（FIFO）」/「默认桶」；调拨「调出仓可用」键改为「仓库-物料-批次」；盘点切物料时如有真实批次弹提示、未填实盘时差异列显示「—」；三张单的详情抽屉都显示批次

**测试**：`BatchOutboundTest` 10 用例 → ERP **106 tests 全绿**

**真机（18080 + 开发库）**

- 入库 `M16B-B001 10@8`、`M16B-B002 10@10`；开放平台出库 25 件不传批次 → `batchNos=DEFAULT,M16A-B001`、流水 `DEFAULT -20 @130` + `M16A-B001 -5 @32.5`、`balanceQty=11`（总量，不是最后一批余量）
- 调拨 A（指定 `M16B-B002` 4 件）→ 目标仓出现同批次 4@10；调拨 B（不指定 8 件）→ 按 `M16A-B001 1 + M16A-B002 4 + M16B-B001 3` 分配到目标仓三个批次行，各按源批成本，明细批次串 `M16A-B001,M16A-B002,M16B-B001`、加权价 8.3125
- 盘点不指定批次 → `10001 不锈钢螺丝 M8 在该仓已按批次记账（2 个批次），盘点必须指定批次`
- 销售出库 5 件不指定批次 → 明细 `batch_no=M16B-B001`，凭证 `6401 借 40 / 1405 贷 40`（5×8）、`1122 借 100 / 6001 贷 100`
- 浏览器回归：三张单明细表均含「批次」列；销售出库批次下拉出 `DEFAULT（余 118.00）`；盘点切主仓库后下拉列出 5 个批次及账面量、选物料即提示「该物料在本仓已按批次记账」；调拨详情抽屉显示批次串；`pageerror` / `console.error` / 接口 `code≠0` 全为 0

**本轮新踩到的坑**

- **「有没有真实批次」才是盘点守卫的判据，不是「DEFAULT 行在不在」**：DEFAULT 桶被扣空后行仍在表里（余量 0），若按「`getStock == null` 才报错」判断，真机上不指定批次照样建单，账面 0、实盘 N，审核就是把整批货凭空盘盈。改成 `countBatches > 0` 就报 10001，测试也补了「DEFAULT 行存在但已扣空」这条
- **跨批出库后 `balanceQty` 不能返回「总量扣减数」**：一开始写成 `issue.getTotalQty()`，调用方看到 25 会以为结存 25。改为 `totalStock(materialId, warehouseId)`（该仓所有批次非限制之和）
- **明细的 `batchNo` 空值必须存 null 而不是 DEFAULT**：业务语义是「审核时再分配」，存成 DEFAULT 就等于把单子钉死在默认桶上，FIFO 永远不触发
- **`increase` 的带批重载要补齐 8 参版本**：调拨转入不需要质量标签，只留 11 参会让调用方被迫传 `null, null`
- **Vite dev 端口会漂**：5173 被占时自动落到 5177，浏览器回归脚本的 `BASE` 要读实际端口，别硬编码
