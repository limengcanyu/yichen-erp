# 库存状态维度（M14）：非限制 / 质检 / 冻结

> 对标 SAP 库存类型（MARD 表的 LABST / INSME / SPEME）与移动类型 321/322/343/344；
> 参照 Odoo 的 QC Location、用友与金蝶的「库存状态」。只做中小离散制造真正会用到的三种状态。

## 1. 为什么做

现在 ERP 的账上只有「数量」一个维度：MES 完工回写已经能带 `qualityStatus`（`QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED`），但结论**只落在 `inv_transaction.quality_status` 这行流水上**，`inv_stock.quantity` 照常增加。

后果很直接：**一批被判不合格的成品，账上是可用库存，销售出库、领料、调拨全都能拿它去用**。真实工厂里不合格品要隔离，等评审（让步接收 / 返工 / 报废），这段时间它不能参与可用量。

SAP 的做法是给库存分类型：非限制使用（Unrestricted，LABST）、质检库存（Quality Inspection，INSME）、冻结库存（Blocked，SPEME）。三者数量分开记，可用量只算非限制，转移靠移动类型 321/322/343/344 走单据留痕。这就是本次要补的能力。

## 2. 范围

**本次做**
1. 库存台账增加「质检」「冻结」两个数量维度，`quantity` 语义收窄为**非限制使用库存**
2. 入库按质量结论自动落维度：`UNQUALIFIED` → 质检库存；`QUALIFIED / CONCESSION / UNINSPECTED` → 非限制库存
3. 可用量口径：出库、安全库存预警、锁定、周转、可开单量一律只看非限制库存
4. **库存状态转移单**：质检 ↔ 非限制 ↔ 冻结 六向白名单，单据留痕、审核生效、写镜像流水
5. 库存台账页展示三状态数量并可按状态筛选；库存流水页展示该笔落在哪个状态
6. 日结快照增加质检 / 冻结数量列，周转率仍以非限制口径为准（口径变化写进报表说明）

**本次不做（明确留在后续）**
- 报废（SAP 551）与报废原因树：报废涉及成本与损益科目，应和财务一起设计
- 特殊库存（寄售、客户库存、供应商寄存、项目库存）：中小企业基本不用
- 批次维度的状态：现在台账只有 `batchNo=DEFAULT` 单一批次，批次化本身是另一件事
- 来料检验（采购入库 → 质检库存 → 判定）：ERP 侧没有收货质检流程，先按采购入库直接非限制
- 冻结库存的「部分冻结 / 按原因分类」：只做全量冻结

## 3. 数据模型（V28）

### 3.1 为什么是「列」而不是「行」

两种建法：

| 方案 | 做法 | 问题 |
|------|------|------|
| A 行式 | `inv_stock` 一行一个状态，唯一索引加 `stock_status`；Odoo 用 location 拆分就是这种 | 同一物料同仓的成本要跨状态保持同步，任一状态入库都要回刷其它状态行的 `cost_price`，漏一次就价格漂移；现有 20 多处按「物料+仓」查台账的代码全部要改 |
| B 列式 | 一行一个「物料+仓+批次」，加 `qc_qty` / `blocked_qty` 两列 | 状态数量固定三列，将来加状态要改表 |

**SAP 自己就是 B**：`MARD`（物料库存）每个「物料+工厂+存储位置」一行，LABST / INSME / SPEME 各是一个数量字段，价格在 `MBEW` 里全局一份。列式天然保证成本唯一，也不用动现有台账查询。三状态是中小工厂的上限，加状态的代价可以接受。所以选 B。

### 3.2 变更

```sql
ALTER TABLE inv_stock ADD COLUMN qc_qty      DECIMAL(18,4) DEFAULT 0;  -- 质检库存（SAP INSME）
ALTER TABLE inv_stock ADD COLUMN blocked_qty DECIMAL(18,4) DEFAULT 0;  -- 冻结库存（SAP SPEME）
COMMENT ON COLUMN inv_stock.quantity IS '非限制使用库存（可用量，SAP LABST）';

ALTER TABLE inv_transaction ADD COLUMN stock_status VARCHAR(16) DEFAULT 'UNRESTRICTED';
COMMENT ON COLUMN inv_transaction.stock_status IS '本笔变动落入的库存状态：UNRESTRICTED / QC / BLOCKED';
-- 存量流水全部是旧口径（入账即可用），默认值即正确回填

ALTER TABLE inv_stock_daily ADD COLUMN qc_qty      DECIMAL(18,4) DEFAULT 0;
ALTER TABLE inv_stock_daily ADD COLUMN blocked_qty DECIMAL(18,4) DEFAULT 0;
```

新表（状态转移单，与盘点/调拨同构）：

```sql
CREATE TABLE inv_status_transfer (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32) NOT NULL,          -- ST+yyyyMMdd+4位序号
    status VARCHAR(16) DEFAULT 'DRAFT',   -- DRAFT / APPROVED
    from_status VARCHAR(16) NOT NULL,     -- 源状态
    to_status   VARCHAR(16) NOT NULL,     -- 目标状态
    approve_by BIGINT, approve_time TIMESTAMP,
    version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE TABLE inv_status_transfer_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
    transfer_id BIGINT NOT NULL, line_no INT,
    material_id BIGINT NOT NULL, warehouse_id BIGINT NOT NULL,
    quantity DECIMAL(18,4) NOT NULL,      -- 正数
    status VARCHAR(16) DEFAULT 'NORMAL',  -- 行状态，与其它明细表一致
    version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
```

状态枚举统一：`UNRESTRICTED` / `QC` / `BLOCKED`。**朝对 SAP 的中文名**：非限制使用 / 质检库存 / 冻结库存。

### 3.3 允许的方向（白名单）

| 方向 | SAP 移动类型 | 典型场景 |
|------|--------------|----------|
| QC → UNRESTRICTED | 321 | 质检判定合格，放行可用（**最常用**） |
| QC → BLOCKED | —（SAP 用 350/551 报废或转冻结） | 判定不合格，隔离待处理 |
| BLOCKED → UNRESTRICTED | 344 | 让步接收（评审通过，或客户同意使用） |
| BLOCKED → QC | — | 复检 |
| UNRESTRICTED → QC | 322 | 客户退货待检、库存抽查待检 |
| UNRESTRICTED → BLOCKED | 343 | 库存冻结（质量事故、盘点疑点） |

同状态之间（QC→QC）直接拒绝（`30002` + 「源状态与目标状态相同」）。方向不在上表内的组合一律拒绝，不开放「随便改」。

## 4. 服务层改造

### 4.1 入库落哪个维度

`InventoryService.increase(..., QualityTag qualityTag)` 在写台账时推导：

```
UNQUALIFIED          → qc_qty      += quantity
其余（含未传）        → quantity    += quantity
```

移动加权成本仍按「该物料+仓」统一重算，**分子分母都用总量（quantity + qc_qty + blocked_qty）**——SAP 里质检库存同样计价，成本不会被隔离掉。

新增重载 `increase(..., QualityTag, String stockStatus)` 给状态转移与后续手工入库用；不传 `stockStatus` 时按上面的规则推导，保证现有调用点（采购入库、销售退货、盘盈、开放平台入库）行为不变（它们传的 `qualityTag` 为空，落非限制）。

### 4.2 出库只看非限制

`decrease` 的可用量判断保持 `quantity - locked_qty`，**不看 `qc_qty` / `blocked_qty`**。质检/冻结库存想动，只能走状态转移单先转到非限制。报错文案要说清去哪了：

> 库存不足：可用 40，需要 50（另有质检库存 10、冻结库存 5 不可用）

### 4.3 其它口径

- `adjustQty`（盘点）：默认修正非限制数量；盘点行暂不支持指定状态，见「不做项」——若将来要盘质检库存，给盘点明细加状态字段
- `getStock` / 熔断回查：不变
- 安全库存与 `warned` 判断：只看 `quantity`（非限制）
- 周转率与 `inv_stock_daily`：快照多记两列，周转仍以非限制为分子分母，报表页脚注一句口径

### 4.4 状态转移单服务

`InvStatusTransferService`：
- `create(req)`：校验方向白名单、至少一行、数量 > 0 且 ≤ 源状态现有数量（创建时校验一次，审核时再校验一次——两张草稿排队时先审先得）
- `approve(id)`：状态必须 `DRAFT`；逐行「源状态列扣减 + 目标状态列增加」，写两条流水（`-qty` 源状态、`+qty` 目标状态，`bizType=STATUS_TRANSFER`，`bizId=单据 id`，`transType` 按方向给 `QC_TO_UN` / `UN_TO_QC` / `QC_TO_BLOCK` / `BLOCK_TO_UN` / `UN_TO_BLOCK` / `BLOCK_TO_QC`），成本单价不变（只搬数量，不重算成本）
- `delete(id)`：仅 `DRAFT` 可删（沿用单据约定）
- 并发：源状态列扣减用条件更新 `UPDATE inv_stock SET 列 = 列 - qty WHERE id=? AND 列 >= qty`，更新 0 行即库存不足回滚

权限（实际落库，与 V28 一致）：菜单 `inv:status`（id 122，parent=70 库存管理）+ 按钮 `inv:status:edit`（123，新建/编辑）、`inv:status:delete`（124）、`inv:status:audit`（125）。种子 id 是查真库 `max(id)=121` 之后顺延的，别照抄设计稿里的旧编号。

## 5. 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/inventory/stock-transfers` | 分页，支持 `status` / `keyword`(单号) |
| GET | `/api/v1/inventory/stock-transfers/{id}` | 详情（含明细） |
| POST | `/api/v1/inventory/stock-transfers` | 新建草稿 |
| POST | `/api/v1/inventory/stock-transfers/{id}/approve` | 审核生效 |
| DELETE | `/api/v1/inventory/stock-transfers/{id}` | 删除草稿 |

库存台账接口 `GET /api/v1/inventory/stocks` 返回体新增 `qcQty` / `blockedQty`（实体字段自动带出，无需改接口签名）；新增可选查询参数 `stockStatus=ALL|UNRESTRICTED_ONLY|HAS_QC|HAS_BLOCKED`（默认 ALL，`HAS_QC` 只返回质检库存 > 0 的行）。

## 6. 前端

1. **库存台账页**（`views/inventory/Stock.vue`）：加「质检」「冻结」两列（0 显示 `-`）；工具栏加「库存状态」下拉；行操作加「状态转移」按钮（带出物料/仓库/源状态/现有数量）
2. **新页「库存状态转移」**（`views/inventory/StatusTransfer.vue`，与盘点/调拨同构）：列表（单号 / 方向 / 行数 / 状态 / 创建人）+ 新建弹窗（选方向 → 加行：物料 / 仓库 / 数量，显示该行源状态可用量）+ 详情抽屉 + 审核/删除
3. **库存流水页**：加「库存状态」列（非限制显示 `-`，质检/冻结显示标签）
4. 菜单：库存管理下加「库存状态转移」（路由 `/inventory/status-transfers`），权限码 **`inv:status`**（与 controller `@PreAuthorize` 一致；不另设 `:view`，项目里菜单权限就是「能看」）

### 6.1 落地后的实现差异（写回设计稿，避免下次照旧稿改）

- `inv_status_transfer_item` 除业务列外必须补齐 `BaseEntity` 全列：`doc_no`、`row_status`、`status`、`version`、`deleted`。初次建表只写了 `status`，实体字段 `rowStatus` 映射成 `row_status`、`BaseEntity.docNo` 映射成 `doc_no`，测试直接 `column "row_status"/"doc_no" does not exist`（与 V10 补 `status`、V20 补 `sys_org.doc_no` 同源）。
- 库存台账列名从「可用数量」改成「可用量」（表头 tooltip 标注「非限制使用库存 SAP LABST」）；「库存金额」按三状态总量 × 成本单价，质检/冻结同样是本企业存货，不能只在非限制口径里算。
- 行操作按钮文案「状态转移」压成「转移」，11 列在 1500px 视口下才不会被 fixed 操作列盖住（侧面说明：新增列要先算总宽）。
- 状态转移页支持从台账带参进入（`?materialId=&warehouseId=`），自动打开新建弹窗并预填一行；雪花 ID 是字符串，`Number()` 会丢精度，直接透传。
- 台账「来源数量」按「物料 + 仓库」跨批次累加后再显示，否则多批次时只显示最后一行。

## 7. 测试（`StockStatusTest`，目标 5 个用例）

1. 不合格品完工入库 → `quantity` 不变、`qc_qty` 增加，流水 `stock_status=QC`，成本按总量重算正确
2. 合格品入库 → 只增 `quantity`；同一物料再入不合格品后，均价 = 总金额 / 总量
3. 出库从质检库存扣 → 抛 30001，报错文案含「另有质检库存」
4. 状态转移：QC→UNRESTRICTED 审核后两边数量对调、写两条流水；数量超过源状态现有量 → 30001；同状态方向 → 30002
5. 并发：预置 `qc_qty=5`，开两张各 4 的草稿，先审第一张成功、第二张条件更新失败回滚

## 8. 真机与浏览器验收

- 真机：MES 完工回写 `UNQUALIFIED` → ERP 入库落在质检库存（台账页可见「质检 2」、流水「质检库存」标签）→ 走状态转移单 QC→非限制 → 销售出库可拿这 2 台
- 浏览器：台账三列与筛选、状态转移页新建/审核/详情、流水状态列，全部断言 `pageerror` / `console.error` / 接口 `code≠0` 为 0
- MES 侧**零改动**（`qualityStatus` 已经在投递载荷里），只更新 MES AGENTS 的待办状态
