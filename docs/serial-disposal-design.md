# M70 设计：序列号处置单（报废 / 让步接收）

> 目标：给「检验判了不合格」的件一条**正规出口**。M69 之后，`FAILED` 件的所有出库路径都被 `30006` 拦住，唯一出路是「先在档案页手工解冻、再走采购退货或手工其他出库」——解冻是临时放行动作，用它来办报废/让步，等于把「处置」和「放行」混成一个动作，事后审计看不出这批货到底怎么处理的。
>
> 对标：SAP QM 的 usage decision（使用决策）+ 后续「报废/让步/退货」三种后续动作的简化版；只做中小离散制造真正会走的三种结局中的两种单据化，退货沿用既有采购退货单。

## 1. 现状核实

| # | 事实 | 出处 |
|---|------|------|
| 1 | M69 之后 `FAILED` 件**自动冻结**，`assertSerialOutbound` 对 `FROZEN` 一律 `30006`，覆盖销售出库、委外发料、采购退货、调拨、手工其他出库 | `SerialService.assertReleasable`、`InventoryService.assertSerialOutbound:799` |
| 2 | 守卫签名只有 `(materialId, batch)`，**拿不到业务类型**——想按「报废/退货」放行，必须把 `trans_type` 传进来 | 同上，调用点 3 处：`decrease:273`、`decreaseAtCost:306`、`doDecrease:354` |
| 3 | 「报废」目前唯一实现是手工其他出库 `OTHER_OUT` + `MANUAL_ADJUST`，与「库存修正减」共用同一类型，事后分不清是修正还是报废 | `InventoryController.adjust:168/182` |
| 4 | 采购退货出库走 `decreaseAtCostForLine(..., "PUR_RET", "PURCHASE_RETURN", ...)`，按原入库价回冲 | `PurchaseReturnService:372` |
| 5 | 序列号状态只有 `ACTIVE` / `FROZEN` 两个值，`changeStatus` 白名单写死这两个 | `SerialService.changeStatus:163` |
| 6 | `ensure` 对已存在的档案**什么都不做**（并发靠唯一索引兜底），所以已报废的号再次入库会保持原状态 | `SerialService.ensure:91` |
| 7 | 记账出口 `StockAdjustVoucherPort` 已支持任意 `bizType`：盘亏 → 借 6602 / 贷 1405，`amount` 恒正、方向只由 `increase` 决定 | `StockAdjustVoucherPoster` |
| 8 | 库存三张单据（盘点/调拨/状态转移）已接 M30 审批，回调在 `InventoryApprovalCallback`（`bizTypes()` + 两个 switch） | `InventoryApprovalCallback` |
| 9 | 流水记账口径唯一出处 `TransTypeScope`：`BOOKED_SQL` 字面量 + `LABELS` 中文名 | `TransTypeScope` |
| 10 | 权限最大 id = 181；`inv:*` 单据权限四段式（`inv:check` / `:edit` / `:delete` / `:audit`） | `sys_permission` 真库 |

## 2. 范围

**做**：一张 `inv_serial_disposal`（序列号处置单）+ 明细，两种处置方式：

| 处置方式 | 含义 | 审核时动作 |
|----------|------|-----------|
| `SCRAP` | 报废 | 逐件出库（`SERIAL_SCRAP`，按结存成本）→ 记一张凭证（借 6602 管理费用 / 贷 1405）→ 档案置 `SCRAPPED` |
| `CONCEDE` | 让步接收 | 不动库存；档案 `FROZEN → ACTIVE`，`status_reason` 写「让步接收：<原因>（<单号>）」，`inspection_status` **保持 FAILED** |

**不做**：退货处置（走既有采购退货单，只放开守卫）、不合格品专用库存桶、检验单/抽样、报废残值拆分、MES 侧处置入口、批次级处置。

## 3. 决策

**D1 单据归属 inventory 模块，表前缀 `inv_`。** 处置要动库存（报废出库 + 记账），`inventory` 已依赖 `base`（可读序列号档案），反向不行。base 模块只加「状态枚举 + 放行参数」，不感知单据。

**D2 退货不进处置单，改成「守卫对 `PUR_RET` 放行 `FAILED` 件」。** 理由：采购退货单本身是正规单据（有来源收货行、有可退量校验、有审批、有金额冲减、有退货原因白名单），留痕已经足够；再要求先建一张处置单，等于让用户为同一件事办两道手续。副作用（可接受）：退货出库不再需要「解冻原因」，代价是 `status_reason` 里看不到「谁批准退货」——但退货单上有单据号、审批记录和 `return_reason`，追溯链没断。

**D3 只接受 `inspection_status = FAILED` 的件。** 判了不合格才有「处置」这回事；合格件的正常毁损走既有手工其他出库。**不要求当前 `status = FROZEN`**：人可能已经手工解冻（应急放行过），此时处置仍是它的终局，不该逼人先冻回去。

**D4 报废用专用流水类型 `SERIAL_SCRAP`，只由处置单产生。** `OTHER_OUT` 继续拦 `FROZEN` 件——否则「库存修正减」就成了绕过处置的后门。新类型要同批登记四处：`TransTypeScope.BOOKED_SQL` + `LABELS`、前端 `Stock.vue` / `Batch.vue` 的字典（坑 61）、`serialSourceOf`（返回 `MANUAL`，报废不建档）。因为是全新类型、历史无数据，**白名单与记账同批上线不存在「先补账」的顺序问题**（坑 47 的前提是有历史数据）。

**D5 报废记账：借 6602 管理费用 / 贷 1405，不建 1901 待处理财产损溢。** 与盘亏同口径（复用 `StockAdjustVoucherPort`，`bizType=INV_SERIAL_DISPOSAL`、`bizId=处置单 id`、`label="报废"`）。中小企业实务里报废损失进管理费用足够；两段式（1901 → 核销审批）的前提是系统有核销单和核销流程，本系统没有。**整单成本为 0 时不记凭证**（无成本价的件、期初未定价的件，坑 45 同款）：库存照减、档案照置 `SCRAPPED`，只是没有金额可记。

**D6 序列号新增状态 `SCRAPPED`（终态）。** 审核时对档案的写入走**独立的 `LambdaUpdateWrapper`**，不复用 `changeStatus`——后者的原因校验、`ACTIVE/FROZEN` 白名单都是为「人在页面上点一下」设计的，机器调用（且要写 `SCRAPPED`）套进去只会互相打架；`updateById` 跳 null 也写不了「清空 `status_reason`」（坑 16/61）。影响三处：
- `assertReleasable`：`SCRAPPED` 报 `30006`（复用码，文案「已报废（处置单 X），不能出库」——`30006` + `SERIAL_FROZEN` 常量的名字不完美，但新增一个 `30007` 只会让「不能出库」这族判断多一个分支，文档里点明）；
- `changeStatus`：`SCRAPPED` 拒绝任何手工变更（「已报废的件不能再冻结/解冻」）；
- `ensure`：**已报废的号再次入库 → 重置为 `ACTIVE` + `NONE`、清 `status_reason`**（新一次生命周期）。处置痕迹在单据里，不靠档案字段承载。

**D7 处置单接审批（M30）。** 报废是资产减损动作，必须有人批。四处同批改（坑 55）：`ApprovalBizType.INV_SERIAL_DISPOSAL` + `ALL`、`ApprovalSupport.AUDIT_PERMISSION` / `BIZ_TYPE_NAME`、`InventoryApprovalCallback.bizTypes()` + 两个 switch。未配规则时「审核即过账」，与盘点单一致。

**审批金额（规则按金额分档要用）取「当前结存成本价 × 件数」估算**，提交时算一次、只喂给规则匹配，不落库；真正的记账金额以审核时逐件出库产生的 `cost_amount` 为准（两者可能因同月其他入库而不同）。`CONCEDE` 不动库存，估算金额恒为 0——规则页对让步接收只能配「无金额门槛」的流程，这是它本来的性质。

**D8 报废不另查库存量。** 逐件走 `decreaseTx`，可用量不足由它的既有校验报 `30001`（含批次/序列号提示），处置单不重复实现一遍——重复的校验迟早与出库口径漂移（坑 114 的教训）。

**D9 `CONCEDE` 不改 `inspection_status`。** 让步接收是「明知不合格但决定用」，结论是历史事实（与 M69 例 10「解冻后结论仍 FAILED」同一条规矩）。

**D10 守卫按 `trans_type` 放行：`SERIAL_SCRAP` 与 `PUR_RET` 对 `FROZEN` 件放行，其余仍拦。** 放行范围最小化：销售出库、委外发料、调拨、盘亏、手工其他出库一个都不放开。

**D11 一张单一种处置方式、可多件、同一仓库、原因必填。** 报废与让步都是「这批货为什么不留了」的责任说明，必填（≤200 字）； 混着报废和让步的单一经审核没人说得清哪件怎么处理的；跨仓报废要拆单（与采购退货「按供应商/仓库拆单」同款）。

**D12 状态机 `DRAFT → SUBMITTED → APPROVED` / `REJECTED`；删除只允许 `DRAFT` / `REJECTED`。** 已审核的单必须留痕（坑 18）。`APPROVED` 不可逆：报废库存已出、凭证已记。

**D13 同一件不允许两张在途处置单。** 建单时校验「该序列号存在 `DRAFT` / `SUBMITTED` 的处置明细」→ `10001`。并发窗口不额外上锁：即使两张都建出来，第二张审核时库存已被扣走，`decreaseTx` 报 `30001`（`CONCEDE` 侧重复执行是幂等的——都是置 `ACTIVE`）。这是「宁可让并发打到下游校验，也不在应用层假装有锁」的既有口径（坑 52）。

## 4. 迁移 `V70__serial_disposal.sql`

```sql
CREATE TABLE inv_serial_disposal (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    doc_no            VARCHAR(32)  NOT NULL,
    disposal_type     VARCHAR(16)  NOT NULL,   -- SCRAP / CONCEDE
    warehouse_id      BIGINT       NOT NULL,
    reason            VARCHAR(200) NOT NULL,   -- 处置原因（必填）
    status            VARCHAR(16)  NOT NULL,   -- DRAFT / SUBMITTED / APPROVED / REJECTED
    remark            VARCHAR(200),
    auditor_id        BIGINT,
    audit_time        TIMESTAMP,
    version           INT          NOT NULL DEFAULT 0,
    deleted           BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by        BIGINT, created_time TIMESTAMP,
    updated_by        BIGINT, updated_time TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_serial_disposal_doc_no ON inv_serial_disposal (tenant_id, doc_no) WHERE deleted = FALSE;

CREATE TABLE inv_serial_disposal_item (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT      NOT NULL,
    disposal_id  BIGINT      NOT NULL,
    doc_no       VARCHAR(32),            -- 继承 BaseEntity 的列，明细填父单号（坑 15：DDL 少一列就 500）
    status       VARCHAR(16),            -- 同上，明细不使用
    material_id  BIGINT      NOT NULL,
    serial_id    BIGINT      NOT NULL,   -- base_serial.id，审核时按 id 改档案
    serial_no    VARCHAR(64) NOT NULL,   -- 冗余展示（档案被删也要能看出处置了什么）
    cost_amount  DECIMAL(18,4),
    remark       VARCHAR(200),
    version      INT         NOT NULL DEFAULT 0,
    deleted      BOOLEAN     NOT NULL DEFAULT FALSE,
    created_by   BIGINT, created_time TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_serial_disposal_item
    ON inv_serial_disposal_item (tenant_id, disposal_id, material_id, serial_no) WHERE deleted = FALSE;
CREATE INDEX idx_inv_serial_disposal_item_serial ON inv_serial_disposal_item (tenant_id, serial_no);

COMMENT ON COLUMN inv_serial_disposal.disposal_type IS '处置方式：SCRAP 报废（出库+记账）/ CONCEDE 让步接收（放行，结论不变）';
COMMENT ON COLUMN inv_serial_disposal_item.cost_amount IS '审核时回填：报废出库的 cost_amount（正数），让步接收为 NULL';
```

权限种子（**动态取号，不写死 id**，坑 48/56；一行一条 `INSERT`）：

| code | 名称 | 用途 |
|------|------|------|
| `inv:disposal` | 序列号处置 | 菜单 + 列表/详情 |
| `inv:disposal:edit` | 处置单维护 | 建单/改单/删除 |
| `inv:disposal:audit` | 处置单审核 | 审核/驳回 |

三行权限 + 给 ADMIN（`sys_role.id=1`）授权（`MAX(id) + ROW_NUMBER()` + `NOT EXISTS` 幂等）。**不需要 `:delete` 单独码**——删除与 `:edit` 同权限（比四段式少一个码，减少授权面；盘点/调拨的 `:delete` 是历史包袱，不照抄）。

## 5. 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/inventory/serial-disposals` | 分页：`keyword`（单号）、`status`、`disposalType` |
| GET | `/api/v1/inventory/serial-disposals/{id}` | 详情（含明细 + 物料名 + 序列号 + 审批轨迹由前端另查） |
| POST | `/api/v1/inventory/serial-disposals` | 建单 `{disposalType, warehouseId, reason, remark, items:[{serialId}]}`；服务端按 `serialId` 查档案回填 `material_id` / `serial_no`，并校验 `inspection_status=FAILED`（前端传的号与物料一律不信） |
| PUT | `/api/v1/inventory/serial-disposals/{id}` | 改单（仅 DRAFT；整单替换明细） |
| POST | `/api/v1/inventory/serial-disposals/{id}/approve` | 审核（命中规则 → SUBMITTED；否则过账） |
| POST | `/api/v1/inventory/serial-disposals/{id}/reject` | 驳回（`ApprovalActionRequest` 同款） |
| DELETE | `/api/v1/inventory/serial-disposals/{id}` | 删除（仅 DRAFT / REJECTED） |
| GET | `/api/v1/inventory/serial-disposals/failed-serials` | 可选件清单：`keyword` 模糊号、`materialId`、`warehouseId`，只出 `inspection_status=FAILED` 且**在库 > 0** 且**无在途处置单** |

错误码：结论非法/原因缺失/非不合格件/在途重复/已报废件变更状态 → `10001`；单据状态不符 → `30002`；库存不足 → `30001`（下游）；已报废件出库或盘亏 → `30006`（文案按动作分流：「已报废，不能出库」/「已报废，不能盘亏」，坑 18 的同款要求）。

## 6. 测试（`SerialDisposalTest`，16 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 报废：建单 → 审核 | 库存归零、流水 `SERIAL_SCRAP` 一条、档案 `status=SCRAPPED`、`status_reason` 含单号 |
| 2 | 报废凭证 | 借 6602 / 贷 1405，金额 = 流水 `cost_amount`；`biz_type=INV_SERIAL_DISPOSAL`、`biz_id=单 id` |
| 3 | 报废后该号再出库 | `30006`，文案含「已报废」与处置单号 |
| 4 | 报废后手工冻结/解冻 | `10001`「已报废的件不能再变更状态」 |
| 5 | 让步接收：审核 | 库存不变、档案 `ACTIVE`、`inspection_status` 仍 `FAILED`、`status_reason` 含单号 |
| 6 | 让步接收后可正常销售出库 | 出库成功（证明放行生效） |
| 7 | 非不合格件建单 | `10001` |
| 8 | 同一件两张在途处置单 | 第二张 `10001` |
| 9 | 单据仓库里没有这件（件在别的仓） | 审核报到 `30001`（由 `decreaseTx` 的可用量校验给出，建单不预判——同一号可能跨仓有量） |
| 10 | 报废件不在库（先出库） | `30001` |
| 11 | 重复审核同一张单 | `30002`，库存与凭证都不多一条 |
| 12 | 审批驳回 | `REJECTED`，库存与档案都不动 |
| 13 | 未配规则时审核即过账 | 与例 1 同结果（老链路） |
| 14 | 让步接收后再判 FAILED | 再次冻结（结论可再判，与 M69 例 14 一致） |
| 15 | 已报废的号再次入库 | 档案重置 `ACTIVE` + `NONE`、`status_reason` 清空、可正常出库 |
| 16 | 采购退货出库 `FROZEN` 件 | 成功（`PUR_RET` 放行），退货后档案仍 `FROZEN`、库存归零 |

必跑既有回归：`SerialInspectionTest`(14)、`SerialFreezeTest`(14)、`SerialNumberTest`(20)、`PurchaseReturnTest`(16)、`InvCheckTest`、`StockAdjustTest`、`InventoryCostTest`（白名单加了新类型，对账用例必跑）、`OpenApiSerialQueryTest`(4)。

## 7. 自审

- **Q1 为什么不把「报废」做成 `OTHER_OUT` 的一个原因码？** `OTHER_OUT` 同时承担「库存修正减」，把它放开给 `FROZEN` 件，等于任何有 `inv:stock:adjust` 权限的人都能绕过处置单报损——这正是要堵的后门。专用类型让「谁能报废」收敛到 `inv:disposal:audit`。
- **Q2 `CONCEDE` 与 M69 的「解冻」重复吗？** 不重复，是两条路线：解冻是**临时**放行（档案页、原因自由文本、无单号无审批）；让步接收是**终局**处置（单据、审批、单号留痕）。小额急事仍可解冻，成批/正式场景走处置单。
- **Q3 报废为什么不走「先解冻再其他出库」？** 因为那正是现状的丑陋之处：解冻原因写「报废」，出库类型还是 `OTHER_OUT`，报表里看不出一件被报废了。专用类型 + 单据才能让「报废数量/金额」可统计。
- **Q4 `SCRAPPED` 件再次入库自动重置，会不会掩盖「同一个号被报废又回来」？** 会丢掉档案上的一行痕迹，但处置单与流水都留着（`SERIAL_SCRAP` 一条 + 入库一条），追溯查得到。反过来若坚持不允许重置，退货返工件就永远进不了库——真实业务更痛。
- **Q5 报废金额取结存成本，会不会与实际处置费用（运费、拆解）对不上？** 会。处置费用属于费用报销/采购，不进这张单。本单只回答「这件货多少钱从存货里出去了」。
- **Q6 处置单要不要支持「部分件报废、部分件让步」？** 不支持（D11）。真要混，建两张单——比在一张单里给每行配一个处置方式简单得多，也避免「同一张单审核时一半出库一半不出库」这种难得要命的事务语义。
- **Q7 为什么 `failed-serials` 要排除「有在途处置单」的件？** 否则用户会对着同一件重复建单，直到审核时才被 `30001`/`10001` 教育。这是列表层的提前提示，不是校验（校验仍在建单处）。
- **Q8 报废出库后 `inv_stock` 里会不会留下 0 数量行？** 会（与所有出库一致，`decreaseTx` 保留行、数量归零）。`options`/`selectAvailableForIssue` 都按 `quantity > 0` 过滤，不影响选择器；库存在库列表按「仅看在库」筛。

## 8. 影响面

| 面 | 影响 |
|----|------|
| 序列号档案 | 新增 `SCRAPPED` 状态与前端 tag 映射（灰/深灰）；`changeStatus`、`assertReleasable`、`ensure` 三处分支 |
| 库存守卫 | `assertSerialOutbound` 加 `transType` 参数（3 个调用点），`assertReleasable` 加放行重载与 `SCRAPPED` 判断 |
| 报表 | `TransTypeScope` 加 `SERIAL_SCRAP`（`BOOKED`），明细账/估值/自检三个出口自动认；不登记会让新流水被算成「未记账」（坑 40/82） |
| 审批 | `ApprovalBizType.ALL` 加一项 → 规则页下拉自动出现；前端 `BIZ_ROUTES` 加 `/inventory/disposals`（待办箱跳转） |
| 前端 | 新页面 `views/inventory/Disposal.vue`（`Serial.vue` 对 `SCRAPPED` 件隐藏「冻结/解冻」「判定」按钮）、`api/inventory.ts` 加 8 个函数、路由 + 手写侧栏菜单（坑 49）、`Stock.vue`/`Batch.vue` 字典加 `SERIAL_SCRAP`、`Serial.vue` 状态 tag 加 `SCRAPPED` |
| 追溯 | 流水 `biz_type=INV_SERIAL_DISPOSAL`、`biz_no=CZ…`；`Batch.vue` / `Serial.vue` 的追溯行若按 `bizType` 给中文名或跳转，要补这一项（坑 58：展示字段的出口清单含追溯） |
| MES | 无改动。领料/发料走 `MES_OUT`，仍被 `30006` 拦——要动不合格件必须先处置 |
| 开放平台 | 无改动（处置单不对外开放） |

## 9. 交付记录

**交付结论（2026-12-24）**：M70 全链交付。`SerialDisposalTest` 17 例（设计 16 例 + 候选清单 1 例）一次全绿；必跑回归 7 类 **114 例全绿**；真机 8 场景 + 浏览器回归 **28 OK / 0 FAIL**。

| 面 | 交付物 |
|----|--------|
| 迁移 | `V70__serial_disposal.sql`：`inv_serial_disposal` / `inv_serial_disposal_item`、`uk_inv_serial_disposal_doc_no`、3 个权限码（`inv:disposal` / `:edit` / `:audit`，`MAX(id)+ROW_NUMBER()` 动态取号 + ADMIN 幂等授权） |
| 后端 | `InvSerialDisposal` / `InvSerialDisposalItem`、2 个 mapper、`SerialDisposalRequest` / `SerialDisposalResponse` / `SerialDisposalCandidate`、`SerialDisposalService`（建单/改单/删单/审核/驳回/候选/报废过账/让步放行/单号 `SD`+yyyyMMdd+3 位）、`SerialDisposalController`（8 接口） |
| 守卫 | `InventoryService`：`TRANS_SERIAL_SCRAP` / `TRANS_PUR_RET`、`assertSerialOutbound` 三参重载（`allowFrozen = SERIAL_SCRAP || PUR_RET`）、盘亏文案改「盘亏」 |
| 档案 | `SerialService`：`STATUS_SCRAPPED`、`resetScrapped`（入库遇报废件重置为 ACTIVE+NONE）、`changeStatus` 拒改报废件、`assertReleasable` 四参重载 |
| 审批与报表 | `ApprovalBizType.INV_SERIAL_DISPOSAL` + `ALL`、`ApprovalSupport`（`inv:disposal:audit` / 「序列号处置单」）、`InventoryApprovalCallback`（第 4 类 + 两个 switch）、`TransTypeScope`（`SERIAL_SCRAP` 进 `BOOKED` + 中文名）、`SerialTraceService`（`SERIAL_SCRAP` → 「已报废」，不再与普通出库混同） |
| 测试 | `SerialDisposalTest` 17 例（id 段 883xxx）；`SerialFreezeTest` 例 6 按 D2 新语义改写 |
| 前端 | `views/inventory/Disposal.vue`（列表/建单/改单/审核/驳回/删除/详情 + 审批轨迹 + 不合格件候选抽屉）、`api/inventory.ts` 8 个函数、路由 + 手写侧栏菜单（坑 49）、`workflow.ts` 的 `BIZ_ROUTES`、`Serial.vue` 报废件 tag 与按钮隐藏、`inventoryTrans.ts` 加 `SERIAL_SCRAP` |
| 回归 | `e2e/m70-serial-disposal.mjs` + 4 张截图 |

**实测偏离（3 处，均已落地）**

1. **`biz_type` 用 `INV_SERIAL_DISPOSAL` 而不是设计稿里的 `SERIAL_DISPOSAL`**：`ApprovalBizType` 里库存六类单据统一是 `INV_*` 前缀（`INV_CHECK` / `INV_TRANSFER` / `INV_STATUS` 等），改名与既有族保持一致，免得审批规则页出现两种前缀风格。本文档 §3 D5 / D7、§6、§8 的表述已同步更正。
2. **`SerialFreezeTest.frozenBlocksPurchaseReturn` 按 D2 语义反向改写**：原用例断言「冻结件退货被 30006 拦」，M70 把 `PUR_RET` 加进放行清单后必然 RED。改成「退货放行、库存归零、档案仍 `FROZEN` 且 `inspection_status` 仍 `FAILED`」，DisplayName 改为「放行（M70 起退供应商=正规出口；改前是 30006）」。这条不是修 bug，是设计变更后同步契约。
3. **故障排查两处口径**：首次 RED 是断言写错（拿单头 `reason` 去比检验说明，实际该比 `inspectionNote`）；查凭证时用了 `fin_voucher.amount`，真列名是 `total_debit` / `total_credit`（分录金额在 `fin_voucher_line.debit_amount` / `credit_amount`）。

**真机 8 场景（`SN2026-M68-NEW` / `SN-M67-P001` / `SN-M67-P002`，yichen_erp 真库）**

| # | 场景 | 结果 |
|---|------|------|
| 1 | 判 `SN2026-M68-NEW` 不合格 | `code=0`，档案 `FROZEN` + `inspection_status=FAILED`，原因前缀「检验不合格：」 |
| 2 | 查候选（`warehouseId=1`） | 只出这一件，带物料编码/名称、所在仓「主仓库」、在库 1、检验说明 |
| 3 | 建报废单 | `SD20261224-001` / DRAFT / `SCRAP` / 主仓库 / 1 件 |
| 4 | 审核报废单 | APPROVED；`inv_stock` 该批次 → 0；档案 `SCRAPPED`、原因「报废：外观划伤不可修复（SD20261224-001）」；流水 `SERIAL_SCRAP` `-1` / `88`；凭证 `PZ20261224-106` 借 6602 `88` / 贷 1405 `88` |
| 5 | 对已报废件再建单 | `10001 序列号 SN2026-M68-NEW 已报废` |
| 6 | 让步接收单（MES成品仓 / `SN-M67-P001`）审核 | `SD20261224-002` APPROVED；库存**仍为 1**；档案 `ACTIVE` + `inspection_status=FAILED`、原因「让步接收：尺寸超差但可装配于非关键部位（SD20261224-002）」 |
| 7 | 同一件建第二张单（在途占用） | `10001 序列号 SN-M67-P002 已在处置单 SD20261224-003 中，等那张单审完再处理`；候选清单隐藏该件；删掉草稿后候选恢复 |
| 8 | 通用 `POST /base/serials/{id}/status` 改报废件 | `10001 已报废，不能再改冻结状态`（终态不可涂改） |

**浏览器回归（`node e2e/m70-serial-disposal.mjs`，28 OK / 0 FAIL）**：侧栏「库存管理 → 序列号处置」入口可达；列表列齐（单号/方式/仓库/原因/状态/制单/审核）且两张真机单方式标签与状态正确；详情抽屉显示明细序列号、结存成本 ¥88.00 与报废原因；新建「让步接收」时候选抽屉明确「只列不合格、仍在库、未被占用」，只出现 `SN-M67-P001`/`SN-M67-P002`、不含已报废件；空原因保存被拦（提示「处置原因不能为空」）且弹窗不关；填原因后保存成功、列表出现草稿、删除有二次确认并生效；序列号档案里报废件显示「已报废」且「判定」「冻结/解冻」按钮均消失。

**现场还原**：验收留下的业务痕迹按惯例保留——`SN2026-M68-NEW` 报废（库存 0、档案 SCRAPPED、凭证 `PZ20261224-106`）、`SN-M67-P001` 让步接收（ACTIVE + FAILED）；占位用的 `SN-M67-P002` 已解冻并把检验结论还原为 `NONE`、`status_reason` 清空，草稿单 `SD20261224-003` 已删除。

