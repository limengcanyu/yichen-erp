# M65 序列号管理（单件追踪）

> 状态：设计待确认（2026-12-24）。目标：让「一台一台管」的物料（整机、模具、电机、返修件）能被追踪到
> 「这一件从哪个供应商/哪张工单来、用在哪个客户身上、现在在哪」，同时**不动库存数量与成本的任何一行代码**。

## 1. 问题

批次管理（M16-C / V31）已经把「同一物料、不同批」分开了：`inv_stock` 唯一键是
`(tenant_id, material_id, warehouse_id, batch_no)`，`base_batch` 是批次档案，FEFO/效期/冻结都基于它。
但批次仍然是**数量桶**，解决不了单件问题：

1. **卖了哪一台说不清**：整机、模具这类物料，客户报修时问「我这台是哪天做的、当时装的是哪批电机」，
   系统只能答「这个物料本月出库 20 台」，答不出「这台」。批次粒度是「一批 20 台」，单件序列号才是一台。
2. **质量追溯断在单件**：采购入库 100 个电机，其中 3 个是次品。批次管理只能说「这一批 100 个」，
   无法把「次品 3 个」精确锁死、也无法在出货后只召回这 3 台。
3. **保修/寿命管理没有载体**：序列号是保修期、维修记录、设备台账（MES 设备）的天然主键，
   现在只能用 `remark` 写字符串，查不了、算不了。

## 2. 现状核实（写设计前先查过，避免重复造）

| 事实 | 位置 | 结论 |
|------|------|------|
| `inv_stock` 唯一键含 `batch_no` | V5 `uk_inv_stock ON (tenant_id, material_id, warehouse_id, batch_no)` | **序列号可以直接用「qty=1 的批次桶」表达**，库存维度零改动 |
| `inv_transaction` 有 `batch_no` + `biz_type/biz_id/biz_no` | V5 | 追溯链的数据源已在流水里，不需要新建关系表 |
| 批次档案 + 效期 + FEFO + 冻结 | V31 `base_batch`、`BatchQueryService`、`BatchMasterTest` | 序列号档案可以照这个范式建（`base_serial`），但**属性不同**（见 D2） |
| 入库统一走 `InventoryService.increase(...BatchInfo...)`，会自动 `ensureBatch` 建档 | `InventoryService:128` | 序列号入库可复用「首次出现即建档」的做法 |
| 出库有 5 个入口 | `SalesDeliveryService:281`、`OpenApiWriteService:144`（MES 完工/领料）、`SubcontractService:331`（委外发料）、`InvTransferService:202`（调拨）、盘点/状态转移/其它出库 | 序列号校验**必须放在 `InventoryService.issue/decrease` 入口**，不能逐个单据改 |
| 跨批自动分配（未指定批次时按 DEFAULT 优先 → 建账最早） | `InventoryService.issue:324` | 序列号物料必须禁止这条路（否则出了货却不知道出的哪一台） |
| `base_material` 没有「追踪方式」字段 | `BaseMaterial` | 需加 `tracking`（SAP `MARC-XCHPF` / `MARC-SERNP`，Odoo `product.template.tracking`） |
| MES 全仓无序列号概念 | `grep serial yichen-mes` 无命中 | 本期 MES 只透传（开放接口加字段），不做工序级绑定 |
| 开放写接口 `StockWriteRequest` 已有 `batchNo` | `openapi/dto/StockWriteRequest` | 加 `serialNos` 是同一层的扩展，不影响签名/幂等 |

## 3. 设计决策

### D1 序列号 = 「qty 恒为 1 的批次桶」：复用 `batch_no`，不加库存维度

`base_serial.serial_no` 就是该件在 `inv_stock` / `inv_transaction` 里的 `batch_no`。入库一台 SN-A 就是
`increase(materialId, warehouseId, "SN-A", 1, price, ...)`；出库一台就是 `issue(..., "SN-A", 1, ...)`（走 `issue` 是为了拿到该件的成本）。

- **收益**：库存增减、成本移动加权、FIFO/FEFO、三状态转移、盘点、调拨、日结快照、成本明细账、存货估值、
  账龄/周转/开放接口——**一行代码都不用改**，因为它们全都按 `batch_no` 分桶。
- **代价**：`inv_stock` 里序列号物料会有很多行（每个在库序列号一行）。这是单件追踪的固有成本，
  不是设计缺陷；批次物料只有几个桶、序列号物料每件一个桶，两者在同一张表里共存正是 Odoo `stock.lot` 的做法。
- **不做第二种表达**（如 `inv_serial_stock` 独立表）：那会让「可用量」出现两个来源，必然对不上（坑 62）。

### D2 `base_serial` 只存固有属性，状态与位置一律派生

| 存（固有属性，写入后基本不变） | 不存（从事实派生） |
|------|------|
| `material_id`、`serial_no` | 当前仓库 → `inv_stock.warehouse_id` |
| `batch_no`（父批次，**一期只读**：入库时单据不写，留给二期装配/批次归组手工维护） | 是否在库 → `inv_stock.quantity > 0` 且 `status=UNRESTRICTED` |
| `production_date`、`warranty_end` | 已出货/已报废 → `inv_transaction` 最后一条流水的方向 |
| `inspection_status`（NONE/PENDING/PASSED/FAILED） | 卖给哪个客户 / 用在哪张工单 → 流水 `biz_type + biz_id` 反查单据 |
| `source_type/source_doc_no`（首次建档来源） | 成本 → `inv_stock.cost_price` |
| `status`（仅 ACTIVE/FROZEN，冻结是**人为决定**不是事实） | |

理由：坑 63 的教训——「当前状态字段 + 历史事实」并存时，两者一定会漂移（谁忘了更新谁就是 bug）。
序列号的「在哪、在不在库、卖给谁」全部是库存事实，只能有一个来源。

### D3 `base_material.tracking`：NONE / LOT / SERIAL，默认 NONE

- `NONE`：不按批、不管序列号，落 `DEFAULT` 桶（既有行为，**绝大多数物料**）。
- `LOT`：按批管理（既有 `base_batch` 行为，本期只是把「隐式的按批」变成显式声明，校验不变）。
- `SERIAL`：单件管理。**强制**：入库/出库必须逐件指定序列号（单据行 `quantity` = 序列号个数，库存层每次调用 `quantity=1`，见 D4/D5）。

向下兼容：已有物料 `tracking` 全部落 `NONE`，而它们的库存可能在 `batch_no <> 'DEFAULT'` 的桶里
（历史上按批收过货）。**不追溯、不阻断**：`tracking` 只约束「新建单据」，不改历史数据。
若给一个已有批次库存的物料改成 `SERIAL`，出库时选不到序列号档案就是用户自己要处理的乱账——文档写明，
不做自动迁移（迁移需要人决定「这批里哪几个是哪个序列号」）。

### D4 校验落点：`InventoryService.doIncrease`（所有入库的唯一最终实现）

`doIncrease` 已被 `increase` / `increaseTx` 全部委托（含期初单、盘点增益、调拨转入、委外收货、MES 完工入库），
所以序列号的硬约束只写在这一个方法里，**按物料属性驱动**，与单据类型无关：

| 约束 | 实现位置 | 触发条件 |
|------|----------|----------|
| 数量必须 = 1（一件一桶，不存在「半个 SN」） | `doIncrease` 开头 | 物料 `tracking=SERIAL` |
| 桶名不能是 `DEFAULT`（必须就是序列号） | `doIncrease` 开头 | 同上 |
| 该序列号桶在**任一仓库**已有量 → 拒绝（重复入库同一个件） | `doIncrease` 取到 `stock` 之后 | 同上 |
| 首次出现即建档 `base_serial`（`source_type=PURCHASE/PRODUCTION/ADJUST`） | `doIncrease` 内 `serialService.ensure` | 同上 |
| 出库必须指定具体序列号，禁止「未指定批次 → 跨批自动分配」 | `issue(...)` / `decrease(...)` 入口 | `tracking=SERIAL` |

「在任一仓库已有量才拒」这条是给退货留的口子：客户退回 `SN-001` 时该桶量为 0（已出库），
入库照常通过、档案不重复建，只把数量加回去。

放这一层的原因：出库有 5 个入口（销售/委外/MES/调拨/盘点），逐个改必然漏一个；而所有入口最终都走
`InventoryService`。真机历史上「漏一处」的代价见坑 65。

### D5 单据行带 `serial_nos`，服务端展开成 N 次 qty=1 的调用

七个带序列号的入口（采购入库、采购退货、销售出库、销售退货、委外发料/收货、MES 开放接口、其它出入库）
各加一列 `serial_nos TEXT`（逗号分隔，前端可粘贴批量录入；**用 TEXT 不用 VARCHAR(500)**——100 台整机就是 100×~12 字符，500 远远不够）：

- 服务端解析后**逐号调用** `increase/decrease(materialId, warehouseId, serialNo, 1, ...)`，
  并在事务内累积「实际出入的桶」。单据行的 `batch_no` 回写为 `serial_nos` 的逗号串——
  与既有「跨批出库回写 `issue.batchNos()`」的语义一致（这行动了哪几个桶）；
  `inv_stock` 的桶**永远单值**（既有测试断言 `batch_no NOT LIKE '%,%'` 继续成立）。
- 数量由序列号个数决定，前端传的 `quantity` 若与个数不等直接 10001（不许前端定数量）。
- 调拨 / 盘点 / 状态转移 / 期初**不加列**：它们的行本来就有 `batch_no`，序列号物料就是「这一行是一个序列号」。
  代价是序列号物料的期初与盘点要**逐件一行**（100 台整机 = 100 行），前端提供「批量粘贴序列号 → 自动展开成多行」。
  这是单件追踪的必要成本，且盘点按件盘本来才准（盘亏能定位到哪一台）。

### D6 入库时的序列号可「即输即建」，不强制先建档

与 `base_batch.ensureBatch` 同范式：收货时输入 `SN-001` 就自动建 `base_serial`（`source_type=PURCHASE`）。
理由：要求仓库先建档再收货，实际作业一定变成「先乱输再补档」。

### D7 追溯：正查/反查都从 `inv_transaction` 出发，不建关系表

- **正查（料 → 客户）**：序列号 → `inv_transaction where batch_no=? and trans_type in (PUR_IN, PROD_RECEIPT)` 拿到
  来源单据 → 若来源是工单，按 `biz_id` 找该工单的领料流水（`PROD_ISSUE`）拿到所有用料批次/序列号 →
  成品的序列号出库流水（`SALE_OUT`）→ 销售出库单 → 客户。
- **反查（客户 → 料）**：反过来走同一条链。
- 为什么够用：`inv_transaction` 已经有 `biz_type/biz_id/biz_no`，工单的领料与完工共用同一个 `biz_id`；
  这是 M41 记账时就设计好的（生产凭证也按它取数）。
- **不做**「投入产出配比精确到件」（一台成品对应哪几个原材料序列号）：那需要 MES 报工级绑定，
  一期只给「同工单范围内」的关联，并在页面写明口径。

### D8 前端四个落点

1. **物料表单**：`tracking` 三选一（不追踪 / 按批次 / 按序列号），列表加一列标签（与 `base:batch` 的档案页并列）。
2. **序列号档案页** `/base/serials`：列表（物料、序列号、父批次、检验状态、位置、数量、建档来源与时间）
   + 追溯抽屉（正查 / 反查两条时间线，缺环显示「未关联」而不是空白，见 Q6）。
3. **单据行**：六个带 `serial_nos` 的行编辑（采购入库/采购退货/销售出库/销售退货/委外发料/其它出库），
   `tracking=SERIAL` 时出现「粘贴序列号（每行一个）」文本域，前端解析成列表提交；`tracking=LOT` 仍是批次输入框。
4. **期初 / 盘点 / 调拨**：序列号物料「批量粘贴序列号 → 自动展开成多行（每行 1 件、批次=序列号）」，
   避免用户手点 100 行；批次物料不变。

### D9 单号/编码

序列号由**用户/供应商**给（`SN-2026-0001`），系统不生成；只校验格式（≤64、非空、不含逗号与空格）。
需要系统生成序列号的场景（自制整机）留给二期（那时才需要「序列号规则」配置）。

### D10 不做审批、不做条码

序列号是主数据+流水绑定，不需要审批链；条码/二维码打印不在本期（需要标签模板与打印机适配）。

## 4. 表结构与迁移（V67）

```sql
-- 1) 物料追踪方式（SAP MARC-XCHPF / MARC-SERNP；Odoo product.template.tracking）
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS tracking VARCHAR(8) NOT NULL DEFAULT 'NONE';
COMMENT ON COLUMN base_material.tracking IS 'NONE 不追踪 / LOT 按批次 / SERIAL 按序列号（单件）';

-- 2) 序列号档案：只存固有属性；位置/在库/客户一律从 inv_stock + inv_transaction 派生
CREATE TABLE IF NOT EXISTS base_serial (
    id                BIGINT       PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    doc_no            VARCHAR(64),
    material_id       BIGINT       NOT NULL,
    serial_no         VARCHAR(64)  NOT NULL,
    batch_no          VARCHAR(64),              -- 父批次（SAP 序列号可挂批次下），可空
    production_date   DATE,
    warranty_end      DATE,                     -- 保修到期（客户报修时按此判断）
    inspection_status VARCHAR(16)  DEFAULT 'NONE',
    source_type       VARCHAR(16),              -- PURCHASE / PRODUCTION / ADJUST / MANUAL
    source_doc_no     VARCHAR(64),
    status            VARCHAR(16)  DEFAULT 'ACTIVE',   -- ACTIVE / FROZEN（人为冻结）
    version           INTEGER      DEFAULT 0,
    created_by        BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN      DEFAULT FALSE,
    remark            VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_base_serial
    ON base_serial (tenant_id, material_id, serial_no) WHERE deleted = false;
CREATE INDEX IF NOT EXISTS idx_base_serial_batch ON base_serial (tenant_id, material_id, batch_no);

-- 3) 权限：序列号档案（菜单 /base/serials、编辑、删除），父节点 biz:base（真机 id 21，不是 biz:manage）
--   id 动态取号（坑 48/56：一行一条 INSERT，不写死 id，不用「一条语句插多行 + 同一个 MAX+1」）
```

## 5. 实现清单

**base 模块（档案 CRUD + 建档，不碰别的模块）**
- `BaseMaterial` + `tracking`；`MaterialController` 的保存/更新带上它（可空则视为 NONE）
- 新 `BaseSerial` 实体、`BaseSerialMapper`、`SerialService`（`ensure` 建档、`page` 列表、按物料查在库序列号给单据选择器）、
  `SerialController`（`GET /base/serials`、`GET /base/serials/{id}`、`GET /base/serials/options?materialId=&warehouseId=`）
- 列表页的「当前位置 / 是否在库」用一条 `@Select` 裸查询 `inv_stock` 取数量（见 Q3 修正：base 不能反向依赖 inventory，只能裸 SQL）

**report 模块（追溯，跨模块聚合天然属于报表）**
- `SerialTraceService.trace(materialId, serialNo)`：正查/反查两条链，输出 `List<TraceNode{stage, docType, docNo, partnerName, quantity, occurredAt, missing}>`
- `GET /api/v1/reports/serial/trace?serialNo=&materialId=`，权限复用 `report:analysis`
- **不放 base**：追溯要 join 销售出库单（客户名）、采购入库单（供应商名）、工单，base 依赖 sales/purchase 会违反依赖方向

**inventory 模块（唯一的校验落点）**
- `InventoryService.doIncrease`：`SERIAL` 物料 ⇒ 数量必须 = 1、批次必须非 DEFAULT、该序列号在任一仓库有量则拒、首次出现建档
- `InventoryService.issue/decrease`：`SERIAL` 物料禁止空批次、禁止跨批自动分配
- 新增 `SerialGuard`：`:materialId → tracking`（请求级 Map 缓存，不用全局缓存——物料改了追踪方式要立刻生效）
  直接注入 `SerialService`（inventory 早已依赖 base，见 Q3 修正）

**单据模块（只加列 + 解析，不加业务判断）**
- `purchase`：`purchase_receive_item.serial_nos`、`purchase_return_item.serial_nos`、`pur_subcontract_issue_item.serial_nos`
- `sales`：`sales_delivery_item.serial_nos`、`sales_return_item.serial_nos`
- 其它出入库 / 期初 / 盘点 / 调拨：**不加列**（行已有 `batch_no`，序列号就是桶名）
- `openapi`：`StockWriteRequest.serialNos`（MES 侧本期不传，见 §7 第 8 条）
- 统一解析工具 `SerialNos.parse/join`（去空白、拒逗号、去重、≤64 字符、非空）

**前端**
- 物料表单/列表：`tracking` 三选一 + 列表标签
- `views/base/SerialList.vue`：档案列表（含位置/在库派生列）+ 追溯抽屉
- 采购入库 / 采购退货 / 销售出库 / 销售退货 / 委外发料 / 其它出入库 六个行编辑：`tracking=SERIAL` 时出现序列号粘贴框（多行文本 → 自动拆成序列号列表）
- 期初 / 盘点页：序列号物料「批量粘贴 → 展开成多行」
- 路由 + 手写侧栏菜单（坑 49 三处）

## 6. 测试用例（`SerialNumberTest`，20 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 物料设 `tracking=SERIAL` 保存/回读 | 值正确 |
| 2 | 采购入库给 2 个序列号、数量 2 | 生成 2 个桶各 1 件；`base_serial` 自动建档 2 条 |
| 3 | 采购入库序列号物料不给序列号 | 10001 拒绝，提示「按序列号管理，必须逐件指定」 |
| 4 | 采购入库数量 2 但只给 1 个序列号 | 10001 数量与序列号个数不一致 |
| 5 | 同一物料重复序列号二次入库 | 30002 已存在（该序列号仍有库存） |
| 6 | 不同物料使用同一序列号字符串 | 允许（唯一键是物料+序列号） |
| 7 | 销售出库选序列号 | 扣对应桶；其余序列号不受影响 |
| 8 | 销售出库选一个不在库的序列号 | 30001 库存不足/序列号不在库 |
| 9 | 序列号物料不指定序列号出库 | 10001 拒绝（禁止跨批自动分配） |
| 10 | 序列号物料数量 1.5 | 10001 必须整数 |
| 11 | 追溯正查：采购 SN-001 → 领料进工单 → 成品 SN-F1 → 卖给客户 C | 链路四段齐全、单据号正确 |
| 12 | 追溯反查：客户 C 的成品 SN-F1 → 用料 SN-001 | 与 11 对称 |
| 13 | LOT 物料行为不变 | 仍走 `base_batch`，不产生 `base_serial` |
| 14 | NONE 物料行为不变 | 仍落 `DEFAULT` 桶 |
| 15 | 调拨序列号桶到另一仓 | `inv_stock.warehouse_id` 变、序列号档案位置派生正确 |
| 16 | 盘点盘亏整个序列号桶 | 派生为「已出库」/数量 0，档案仍在 |
| 17 | MES 领料出库（开放接口）带 serialNos | 扣对应桶；幂等键重复提交不重复扣 |
| 18 | 委外发料带 serialNos | 同上；委外收货成品的序列号建档 |
| 19 | 销售退货：把已卖的 SN 退回入库 | 桶回补、档案不重建、来源仍是原采购/生产 |
| 20 | 采购退货：按序列号退给供应商 | 扣该桶；再入库同一 SN 可被拒（仍有余量）或放行（已清零） |

## 7. 不做（明确排除，避免下期重复讨论）

1. **MES 报工/工序级序列号绑定**（哪道工序装了哪个件）：需要 MES 侧改造与报工行结构，一期只做「同工单关联」。**（M66 已补一半）** MES 侧的「完工逐台采号 → `WO_COMPLETED` 带 `serialNos` → ERP 建 N 个 `qty=1` 桶 + `base_serial(PRODUCTION)`」已落地，见 `yichen-mes/docs/serial-production-design.md`；仍**没做**的是工序级绑定（哪个号是哪道工序装上/产出的）。
2. **序列号条码/二维码打印与扫码枪录入**：需要标签模板与打印适配。
3. **系统生成序列号规则**（前缀+流水，如 `YC-2026-000001`）：本期由人工/供应商提供。
4. **保修管理**（保内/保外判定、维修工单联动）：本期只存 `warranty_end` 字段，不建流程。
5. **序列号合并/拆分**（一套设备拆成部件、部件组装成设备）：需要「序列号 BOM」，属装配管理。
6. **按序列号冻结/召回**：本期有 `status=FROZEN` 的档案级冻结，但不做「一键召回某批序列号」。
7. **历史批次库存自动迁移成序列号档案**：需要人决定「哪一批里哪几个是哪些序列号」，不自动做（D3）。
8. **MES 侧序列号录入**：~~开放接口 `StockWriteRequest` 本期就加 `serialNos` 字段，但 MES 前端/报工不改~~ **M66 已补**：MES 完工按 `md_material.tracking=SERIAL` 强制逐台采号（`wo_order_serial` 留痕），`WO_COMPLETED`/`StockWriteRequest` 带 `serialNos`，ERP 侧建桶与建档。**仍未接入**的是 MES 的**领料出库**（发料时指定出哪个号）——那一段目前仍由 ERP 侧按 10001 拒绝，MES 领料不做序列号选择。
9. **委外工序中的半成品序列号（在供应商处的件）**：委外发料/收货按整件进出，在供应商处期间序列号的位置显示「委外中」由流水派生，不做台账。

## 8. 自审（Q1–Q8）

- **Q1 序列号真的能用「批次桶」承载吗？会不会把 `batch_no` 语义搞混？** 能。`batch_no` 的语义从 V5 起就是「同一物料、同一仓库下的一个可分桶」，批次是「一批多件」，序列号是「一件一桶」，本质同一个东西——Odoo 的 `stock.lot` 就是一张表同时装 lot 与 serial，靠 `product.tracking` 区分。真正要防的是「序列号桶里 quantity > 1」，这由 D4 的入口校验挡住。
- **Q2 为什么不在 `inv_stock` 加 `serial_no` 列？** 加列就要改唯一键、改所有按批次的查询、改成本与报表；而序列号与批次是**互斥的两种追踪方式**（一个物料只能是其一），同一列承载两种语义没有歧义。SAP 里批次与序列号是两张表（MCH1 / 序列号），但它的库存是「批次 + 序列号」双层结构，我们没这个复杂度。
- **Q3 `inventory` 模块怎么读 `base_material.tracking` 而不违反「业务模块不互相依赖」？** ~~选裸 SQL / SPI~~ **实测修正（M65 开发时核对了 pom）**：`yichen-erp-inventory` 从 M16 批次起就已 `dependency` 于 `yichen-erp-base`（批次档案 `BatchService` 就是这么用的），所以 inventory 直接 `@Inject SerialService` 即可，**不需要 SPI、也不需要裸 SQL**。真正受限的是反方向：base 里的 `SerialService` 要展示「在库数量/在哪个仓」，只能对 `inv_stock` 写 `@Select` 裸查询——base 不能依赖 inventory，否则 Maven 循环。**结论：单向依赖（inventory → base）用注入，反向只读标量用裸 SQL。**
- **Q4 `serial_nos` 存行内 TEXT 还是建子表？** 建子表（7 个入口 7 张）能索引、能 join，但每个模块各一套 CRUD；行内 TEXT（逗号分隔）只需一列 + 服务端 `split`，且序列号本来就是「附件信息」不参与任何计算。选 TEXT，但**必须**在服务端统一解析（`SerialNos.parse/join`），并禁止用户输入逗号（D9）——这跟坑 17「靠 remark 传数据」不同：那是把语义塞进自由文本，这里是一个有固定格式的结构化列。
- **Q5 出库时「序列号不在库」和「库存不足」用一个错误码吗？** 用 30001（库存不足），消息里点名序列号。理由：对用户来说都是「这件出不了」，分开两个码会让前端要写两套提示。
- **Q6 追溯链会不会因为「工单没走 MES」而断？** 会，且要知道断在哪。ERP 侧只认 `inv_transaction.biz_id`：工单的领料与完工都带同一个 `biz_id`（M41 生产凭证同源）。若某工单的料是手工「其它出库」领的，链就断在「没有工单关联」——页面必须显示「该段缺失：未关联工单」而不是静默空着（与坑 79 同源：字段的第一来源要自知）。
- **Q7 序列号物料还能用 FEFO / 跨批分配吗？** 不能，D4 直接禁止。FEFO 是「一批里挑最早过期的」，序列号物料每桶 1 件，挑法就是「按效期挑件」，价值有限但语义混乱；等二期要做「先到期先出、逐件指定」时再放开（那时是 `issue` 的候选集从批次换成序列号）。
- **Q8 会不会影响既有的存货估值与对账？** 不会。序列号桶就是普通批次桶，`totalAmount`/`bookedVariance`/1405 余额全都照旧（坑 40 的白名单与它无关）。唯一的变化是 `inv_stock` 行数变多——估值报表按物料汇总，不受影响。

## 9. 影响面

| 既有能力 | 影响 | 处理 |
|----------|------|------|
| 库存增减 / 成本 / 估值 / 日结 | 无（序列号只是桶名） | `InventoryCostLedgerTest` 14 + `StockOpeningTest` 16 必跑 |
| 采购入库 / 销售出库 / 委外 / MES 开放接口 | 行内多一个字段 + 走入口校验 | `PurchaseTest`、`SalesDeliveryTest`、`SubcontractTest` 21、`OpenApiCostTest` 必跑 |
| 采购退货 / 销售退货（M43 / M44） | 行内多 `serial_nos`；退货成本仍按原出库成本回冲（不受影响） | `PurchaseReturnTest` 16 + `SalesReturnTest` 17 必跑 |
| 盘点 / 调拨 / 状态转移 | 无代码改动（批次列已存在），行为随桶自动正确 | `InventoryAdvanceTest` / `BatchStockTest` 必跑 |
| 批次档案 / FEFO | 无（LOT 行为不变） | `BatchMasterTest` 必跑 |
| 物料页 | 多一个「追踪方式」 | 前端类型检查 |

## 10. 交付记录（M65，2026-12-24）

### 10.1 落地形态与设计的一致性

| 设计点 | 落地 | 偏差 |
|--------|------|------|
| D1 序列号 = qty 恒 1 的批次桶 | 一致 | 无 |
| D2 `base_serial` 只存固有属性 | 一致（`source_type` 记录首次入库来源，位置/在库/卖给谁全部派生） | 多存一个 `source_type`（追溯时不必回查第一条流水，且它是「件的出生地」这种固有事实） |
| D3 `base_material.tracking` | 一致 | 无 |
| D4 校验落 `doIncrease` / `issue` / `doDecrease` | 一致 | 无 |
| D5 七个入口各加 `serial_nos TEXT` | 一致 | 委外收货表真名是 `pur_subcontract_receipt_item`（设计里写成 `pur_subcontract_receipt`） |
| D6 即输即建 | 一致（`SerialService.ensure` 幂等建档） | 无 |
| D7 追溯全从 `inv_transaction` 派生、服务放 report 模块 | 一致 | 无 |
| D8 前端四落点 | 多做三处（见 10.3） | 见下 |
| D9 编码 | 一致（序列号 ≤64 字符，禁逗号） | 无 |
| D10 不做审批/条码 | 一致 | 无 |

**Q3 修正**：设计时担心「inventory 读 `base_material.tracking` 要走 SPI」，实测 `yichen-erp-inventory` 从 M16 批次起就已依赖 `yichen-erp-base`，直接注入 `SerialService` 即可；反向（base 展示在库数量）只能对 `inv_stock` 写裸 `@Select`，否则 Maven 循环依赖。已回改 §5 与 §8。

### 10.2 后端交付

- 迁移 `V67__serial_number.sql`：`base_material.tracking`、`base_serial`（`uk_base_serial(tenant_id, material_id, serial_no)`）、六张单据行 `serial_nos TEXT`、三条权限（动态取号，父节点 `biz:base`）。
- `common`：`SerialNos`（解析/拼接/长度上限，逗号·分号·换行·制表·顿号都认）。
- `base`：`BaseSerial` / `SerialService`（`ensure` 建档、字段派生、删除守卫）/ `BaseSerialController`（`/api/v1/base/serials` 分页、登记/编辑/冻结/删除、按物料列在库号）/ `SerialStockFact`。
- `inventory`：`doIncrease`/`issue`/`decreaseAtCost` 三道守卫；`increaseForLine`/`issueForLine`/`decreaseAtCostForLine` 四个便捷入口（逐号 qty=1 调用后合并结果）；`serialSourceOf` 把入库流水映射成「件的出生来源」。
- 七个入库/出库入口全部接上：采购入库、采购退货、销售出库、销售退货、委外发料、委外收货、开放接口入库/出库；其它出入库（`InventoryController.adjust`）在有号时逐号、无号时保持原口径。
- `report`：`SerialTraceService` 正查（件 → 事件链）与反查（客户 → 件），状态派生 `IN_STOCK/SOLD/CONSUMED/SCRAPPED/UNKNOWN`，中文流水名复用 `TransTypeScope.labelOf`。

### 10.3 前端交付（比设计多三处）

1. `components/SerialNosEditor.vue`：按钮 + 弹窗 + textarea 批量粘贴，实时数「当前 N 个 / 与数量是否一致」。**不做成表格里的输入框**：一行 100 台整机时序列号串 1200+ 字符，单元格输入框既撑不开也贴不进多行。
2. 六个单据页把「批次」列改成「批次 / 序列号」，同格上下两行（坑 59：单独加列会把生产日期/失效日期挤出可视区）。
3. **设计里没写、实现时补的**：库存期初页与盘点页的「批量加序列号」（选物料 + 仓库 + 粘贴一列号 → 展开成 N 行，每行数量 1）。这两页的序列号按「逐件一行」录入，100 台就是 100 行，不提供批量粘贴等于不可用。

### 10.4 真机验证（2026-12-24，库 `yichen_erp`）

| 步骤 | 期望 | 实测 |
|------|------|------|
| 物料 `SN-TEST-01` 设 tracking=SERIAL，采购 3 台审核后入库带 `SN2026-A001/A002/A003` | 三件各自成桶、单价 100 | `inv_stock` 三行各 1.0000 @100，`base_serial` 三条 `source_type=PURCHASE` |
| 销售出库不填序列号 | 拒绝，说清是序列号问题 | `10001 物料「序列号测试整机」按序列号管理，必须逐件指定序列号` |
| 出库填一个不存在的号 | 拒绝，且不能指路到「批次」 | `30001 库存不足：可用 0，需要 1（该序列号在本仓无可用量，可能已出库或在其它仓；同物料其它在库号：SN2026-A001、SN2026-A002、SN2026-A003）` |
| 出库指定 `SN2026-A002` | 成功，且只有该桶归零 | `SD20261224-003` 审核通过；`SN2026-A002` 0.0000，A001/A003 仍各 1 |
| 追溯 `SN2026-A002` | 状态「已售出」、两条事件带供应商/客户名 | `status=SOLD`、`PUR_IN 采购入库（分析测试供应商）` + `SALE_OUT 销售出库（华东贸易有限公司）` |
| 序列号档案列表 | 在库数量与所在仓正确 | A001/A003 在库 1（主仓库）、A002 在库 0 |

### 10.5 明确不做（同 §7，九条）

MES 侧录入、条码打印、系统自动生成序列号、保修流程、序列号 BOM 拆合、一键召回、历史批次自动迁移、委外在场件台账、FEFO 逐件选号。

### 10.6 回归结果（2026-12-24）

- 后端全量：**725 例 / 71 类，0 失败 0 错误**（BUILD SUCCESS）。首轮全量 725 例中 3 例红，全部是「与 M65 无关的历史脆弱断言」，逐条记进 AGENTS.md 坑 107/108：
  - `QuotationTest.expiredCannotSubmit`、`PurchaseQuotationTest.pageFilters` 把「到期→今天多少天」写死成 12（写用例那天是 12-22，跑到 12-24 变 14）→ 改成 `ChronoUnit.DAYS.between(到期日, LocalDate.now())` 现算。
  - `ChartOfAccountsTest.seedAccountsComplete` 断言 48 个科目，V65 委外加了 `1408 委外加工物资` 后是 49（ASSET 17→18），M60 那轮没跑到这个类 → 改 49/18，并把失败消息改成打印实际科目清单。
- 浏览器回归：`yichen-drama/e2e/m65-check.mjs` **19 项全过**（侧栏入口、档案两个 tab、登记弹窗、物料页追踪方式列、入库「填号」→ 粘贴 3 号 → 行内「3 个号」、出库明细列与「填号」、期初批量加号统计 2 行、盘点批量加号、无接口/前端异常）。
- **e2e 抓到一个真缺陷**：`SerialNosEditor` 的「当前 N 个」盯着已确认的 `modelValue` 而不是弹窗里的 `text`，粘贴 100 行时计数器一直显示 `当前 0 个`——等于这个实时提示形同虚设。改成 `draftCount`（弹窗打开时算 `text`，关闭时算 `modelValue`）。
- 假号出库的提示文案按 tracking 分流（`InventoryService.batchHint`）：SERIAL 输出「该序列号在本仓无可用量，可能已出库或在其它仓；同物料其它在库号：…」，不再让用户去填一个不存在的「批次」。

## 9. M66 对接交付记录（2026-12-24）

MES 侧完工采号已联通，ERP 侧本轮**生产代码零改动**（`StockWriteRequest.serialNos` 与 `increaseForLine` 在 M65 就绪），只补了 3 例开放接口测试 `OpenApiSerialInboundTest`：带号建 N 个 `qty=1` 桶 + `base_serial`（`source_type=PRODUCTION`、`source_doc_no=工单号`）、`SERIAL` 物料不带号 10001 拒绝、`NONE` 物料传号忽略。

真机核对（`WO202612240001` 三台 / `WO202612240002` 两台）：`base_serial` 落 `SN2026-M66-A~E`、`inv_stock` 五桶各 `1.0000`、来源单号与工单一致；成本价 `0`（工单成本未归集，走暂估，与 M41 口径一致）。

第三张单 `WO202612240003`（plan 2，物料成本价 100）走同一链路，落 `SN2026-M66-F/G`、两桶各 `1.0000` 且 `cost_price=100.0000`、`base_serial` 两行 `PRODUCTION / WO202612240003`、MES 回写 `finished_inbound_no=MI20261224-007`——这张才有非零成本，验证了「成本随入库进库存单价」这一段不是只在 0 成本下成立。
