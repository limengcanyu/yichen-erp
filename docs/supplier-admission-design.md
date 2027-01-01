# M138 供应商准入门禁设计（停用生效 + 暂停采购）

> 状态：设计已定稿，待开发。对标 SAP MM 的「供应商停用标记 / Blocked for purchasing」（`MM06` 采购冻结、`XK01` 删除标记）、Odoo `res.partner` 的 `purchase_warn`/`active`、用友「供应商冻结」、金蝶「供应商禁用」。只做「能不能下这张采购单」这一件事，不做审批流、不做自动分级。

## 1 现状证据（2027-01-01 实测，`yichen-postgres` / `yichen_erp`）

| 事实 | 证据 |
|------|------|
| 采购单据**文案承诺了校验，代码没做** | `PurchaseOrderService:541`、`PurchaseQuotationService:599`、`PurchasePriceAgreementService:190`、`PurchaseRequisitionService:456` 的报错文案都写「供应商不存在**或未启用**」，实现统一是 `supplierMapper.selectById(...) == null` —— 只判「在不在」，`status` 一个字都没读 |
| 供应商只有「启用/停用」两态，且**没有任何写入停用的入口** | `base_supplier` 只有 `status VARCHAR(16) DEFAULT 'ENABLED'`（`\d base_supplier`）；`SupplierService.create/insertAfterBatchCheck` 硬写 `ENABLED`，全模块 `setStatus` 只有这两处 + 三个 ImportSpec → 用户既不能停用，也没有「暂停采购」这一层 |
| 供应商档案页只有编辑/删除 | `views/base/Supplier.vue` 只挂 `BaseList`（通用组件的操作列固定为「编辑 / 删除」，`BaseList.vue` 操作列写死 140px） |
| 供应商被 4 个模块 14 处引用 | `BaseSupplierMapper` 出现在 base(3) / purchase(7) / openapi(1) / report(3)；`purchase` 侧 6 处是「单据要选供应商」的入口，正是准入该拦的地方 |
| 退货不该拦 | `PurchaseReturnService:204` 文案是「供应商不存在」（没有「未启用」），语义上退货是**既有入库的闭环**，供应商被暂停后仍必须能退 |
| M137 已有绩效分，但**本期不自动联动** | `docs/supplier-performance-design.md` D12 明确「不做分级/黑名单」；M137 是实时算的口径，若拿它自动拦截下单，分数会随区间与在途批次浮动 → 用户遇到「昨天能下单今天不能」且说不出原因 |

## 2 对标

| 系统 | 对象 | 本组件对齐到 |
|------|------|--------------|
| SAP MM | `LFA1-LOEVM`（删除标记）/ `LFM1-SPERR`（采购冻结，Blocked for purchasing） | 拆成**两层**：整档 `status=DISABLED`（近似删除标记）+ 采购维度 `blocked`（近似 SPERR）。两者都只拦「采购单据」，但文案与错误码分开 |
| SAP | 采购冻结**不阻断既有采购订单的收货与发票** | 拦截点只在「单据保存」，`submit/approve/收货/退货` 一律放行（D2/D3） |
| Odoo | `res.partner.active=false` 后不能再选；`purchase_warn` 只提示 | 停用=不可选（后端硬拦），暂停=硬拦但**原因必填**并回显在报错里 |
| 用友 / 金蝶 | 供应商「冻结 / 禁用」，冻结后不能新增采购单据 | 同 |

## 3 设计决策

- **D1 两层准入，语义不同、都拦采购单据**：
  - `status = 'DISABLED'`：整档停用（不再合作、档案保留）。错误码 **30007**，文案「供应商 XXX 已停用，不能用于采购单据」。
  - `blocked = true`：**仅采购维度**暂停（质量事故、欠款、临时停止），档案仍可用于查询与历史追溯。错误码 **30008**，文案「供应商 XXX 已暂停采购（原因：…），请先在供应商档案恢复」。
  - 两者正交：停用的供应商也可以再被暂停；恢复各自独立。
- **D2 拦截点 = 采购单据的「保存」**，共 6 处入口，全部改成同一个 `SupplierService.requirePurchasable(id)`：
  1. `PurchaseOrderService.validateRequest`（新建/编辑草稿）
  2. `PurchaseRequisitionService.createOrder`（请购转采购订单，走的是内部建单而不是公开保存接口）
  3. `PurchaseQuotationService.create/update`（询价单保存）
  4. `PurchasePriceAgreementService.create/update`（给暂停供应商谈新价没有意义）
  5. `SubcontractService.create`（委外单同样向该供应商采购）
  6. 开放接口建委外单（复用 5 的入口，不另写一套）
- **D3 明确放行**：`submit / approve / close`、采购入库与收货、采购退货、应收应付与凭证、M137 绩效报表。理由：这些是**存量单据的履行与追溯**；把「暂停」做成「在途单据立刻作废」，实际结果是用户不敢点暂停按钮（与坑 18「作废与删除是两个层次」同源）。
- **D4 「查不到」仍然拒绝，不放行**：本组件与坑 65（风控类校验查不到就放行）**不是一类**。坑 65 说的是「客户的账期主数据查不到 → 退回 30 天默认值」；这里供应商 id 是单据必填外键，查不到就是脏数据，必须 10001 拒绝。既有文案「供应商不存在」保留，只把「或未启用」从文案里兑现。
- **D5 暂停必须给原因（1~200 字），恢复必须真清空**：
  - 落四个字段：`blocked / block_reason / blocked_at / blocked_by`。
  - 恢复时用 `LambdaUpdateWrapper` 显式 `set(..., null)`，并显式补 `updated_time / updated_by`（坑 16/61 的 `updateById` 跳 null + 坑 37 的 `update(entity, wrapper)` 不触发 `MetaObjectHandler`）。**不能**写成 `supplier.setBlockReason(null); updateById(...)`。
- **D6 幂等**：重复暂停 = 用新原因覆盖并刷新 `blocked_at/by`（不报错，便于「改一下原因」）；已恢复再恢复 = 无变化直接返回。停用/启用同理，重复点不报错。
- **D7 不自动联动 M137 分数**：`blocked` 只能人工置位。理由见 §1 末行：自动拦截会让「能不能下单」取决于报表区间，用户无法解释也无法自救。将来若要做「分数低于 X 自动暂停」，必须落成**建议清单 + 人工确认**，不能直连。
- **D8 新增两个业务错误码**：`SUPPLIER_DISABLED(30007)`、`SUPPLIER_BLOCKED(30008)`（30001~30006 已占）。不塞进 `30002 INVALID_DOC_STATUS`，因为这不是单据状态问题。
- **D9 权限只加一个 BUTTON**：`base:supplier:status`（「停用/暂停采购」），挂在 `biz:base` 菜单下，动态取号 + ADMIN 幂等授权（坑 48/56 写死 id 会撞号段且静默 0 行）。两个动作共用一个码，避免「能停用不能恢复」这种半开权限。
- **D10 前端复用通用列表，不另写页面**：`BaseList.vue` 加可选 `extraActions`（数组，每项 `label/type/perm/handler`），供应商页传两个动作；状态列在原「启用/停用」标签后追加「暂停采购」红标签（tooltip 显示原因 + 时间）。操作列宽度按动作数计算（坑 59：定宽列要算总和，140px 只够两个按钮）。
- **D11 采购入口给可见提示，后端仍硬拦**：采购订单页、价格协议页选中「不可采购」供应商时显示 `el-alert`（含原因），**不**禁用保存按钮——提示交给用户，拦截由后端做（前端拦不住开放接口）。
- **D12 不做**：暂停自动到期（`blocked_until`）、暂停历史表（本期靠 `blocked_at/by + updated_*` 追溯）、绩效分自动分级、供应商门户与配额、多组织差异化冻结（无多组织）。

## 4 影响面

| 位置 | 改动 |
|------|------|
| 迁移 `V104__supplier_admission.sql`（新增） | `base_supplier` 加 4 列 + `COMMENT`；`sys_permission` 加 `base:supplier:status`（BUTTON，parent=`biz:base`，动态取号）+ ADMIN 幂等授权 |
| `yichen-erp-common` | `ErrorCode` 加 `SUPPLIER_DISABLED(30007)` / `SUPPLIER_BLOCKED(30008)` |
| `yichen-erp-base` | `BaseSupplier` 加 4 字段；`SupplierService` 加 `requirePurchasable/block/unblock/disable/enable`；`BaseSupplierController` 加 4 个端点（`POST /{id}/block`、`/unblock`、`/disable`、`/enable`） |
| `yichen-erp-purchase` | 4 处入口改调 `requirePurchasable`（`PurchaseOrderService`、`PurchaseQuotationService`、`PurchasePriceAgreementService`、`SubcontractService`）。**请购转单不另加校验**：`PurchaseRequisitionService.createOrder` 末尾就是 `purchaseOrderService.create(...)`，准入由 PO 服务统一把关（实测依此实现，见 §7.2） |
| 前端 | `api/base.ts` 加 4 个函数 + 类型 4 字段；`BaseList.vue` 加 `extraActions`；`views/base/Supplier.vue` 挂两个动作；`views/purchase/%` 订单页与协议页加不可采购提示 |
| 测试 | 新增 `SupplierAdmissionTest`（12 例左右）+ 反向验证 |
| 复用 | 退货 / 收货 / 审批链 / M137 报表**一行不改** |

## 5 验收判据（真机 + e2e 都要过）

1. `POST /base/suppliers/{id}/block` 不传原因 → `10001 暂停采购必须填写原因`；传 `""` 同样拒。
2. 暂停后建采购订单 → `30008`，文案含供应商名与原因；启用的同物料订单仍能正常建。
3. 停用后建采购订单 → `30007`（与 30008 文案可区分）。
4. 暂停后走请购转采购订单 / 报价单 / 价格协议 / 委外单 → 同样 `30008`（4 条入口逐个验，不能只验 PO）。
5. 暂停**之前**已提交的采购订单：审核 / 收货 / 退货全部照常；暂停后对既有单据退货成功（D3）。
6. `POST /{id}/unblock` 之后重查供应商：`blocked=false`、`block_reason/blocked_at/blocked_by` **全为 null**（坑 61 的验证点），再建单成功。
7. 页面：供应商列表出现「暂停采购」红标签、tooltip 带原因；「暂停采购/恢复采购」按钮按权限显隐。
8. 报表不受影响：M137 供应商绩效对已暂停供应商仍返回历史数据。

（8 条判据的真机与 e2e 实测结果见 §7。）

## 6 测试与反向验证计划

- 正向 **14 例**（`SupplierAdmissionTest`）：原因必填 / 超长、暂停后建 PO `30008`（含编码与原因）、停用后 `30007`（文案不含「暂停采购」）、恢复后四列全 null 且可下单、重复暂停覆盖原因且只有一行、报价单 / 价格协议 / 委外单 / 请购转单四处 `30008`、已批准订单暂停后仍可收货、暂停后仍可退货、停用与暂停正交（同时命中先报 30007）、未知供应商 `10001`、权限种子落库且 ADMIN 已授权。
- 反向验证（**已逐条实测变红后恢复**）：
  1. 删掉 `requirePurchasable` 的 `status` 分支 → `disabledSupplierCannotCreateOrder`：`Expected BusinessException to be thrown, but nothing was thrown`（1 红）。
  2. 把 `unblock` 改回 `updateById(setBlockReason(null))` → `unblockClearsBlockFields`：`原因必须清空 ==> expected: <null> but was: <来料不合格待整改>`（1 红，坑 61 的教科书长相）。
  3. 删掉 `blocked` 分支 → **7 红**：`blockedSupplierCannotCreateOrder / ...Quotation / ...PriceAgreement / ...Subcontract / ...ConvertRequisition` + `blockRepeatedOverwritesReason` + `disableAndBlockAreOrthogonal`。这一条同时证明了 D2 的四个直连入口与「请购转单经 PO」这条间接链路**走的是同一道闸**。
  4. 请购侧原本还写过一份重复校验，实测「回滚 PR 校验」**不红**——因为 `createOrder` 已经把请求交给 PO 服务、PO 服务先拦住了。据此删掉 PR 里的重复校验与不再使用的 `BaseSupplierMapper` 字段（一个校验只留一处，反向验证才有隔离性）。

## 7 实测记录（2027-01-01）

### 7.1 真机（`yichen-postgres` / `yichen_erp`，后端 18080 跑 M138 jar）

Flyway `Migrating schema "public" to version "104 - supplier admission"` → `now at version v104`；`base_supplier` 实到 4 列（`blocked` 默认 false、`block_reason` 200、`blocked_at`、`blocked_by`）；`sys_permission` 新增 `id=215 / base:supplier:status / BUTTON / parent_id=21 / sort_no=4`（`MAX(id)` 由 214 → 215，动态取号按坑 48 落下），ADMIN 授权行 1 条。逐条（造 `M138-T1` 供应商 + `MAT-001`，验完已删）：

| 判据 | 实测 |
|------|------|
| 空原因暂停 | `10001 暂停采购必须填写原因` |
| 正常暂停 | `code=0`；档案 `blocked=true, blockReason=来料连续不合格，待整改, blockedAt=2027-01-01T13:27:11, blockedBy=2128696174616510466` |
| 暂停后建 PO | `30008 供应商 M138-T1 已暂停采购（原因：来料连续不合格，待整改），请先在供应商档案恢复采购` |
| 恢复采购 | `blocked=false`，`blockReason/blockedAt/blockedBy` 三个都是 `None`；随后建单 `code=0`（`PO20270101-001`） |
| 停用后建 PO | `30007 供应商 M138-T1 已停用，不能用于采购单据；如需继续合作请先在供应商档案启用` |
| 停用 + 暂停同时命中 | 报 `30007`（停用优先，与 D5 一致） |
| 编辑档案后门（`PUT` 带 `status=ENABLED&blocked=true`） | 返回 `code=0`，但档案仍是 `DISABLED / blocked=false`——六列清 null 生效，改状态只能走专用端点 |
| 未知供应商 | `10001 供应商不存在: 999999999999999999` |

验完清理：草稿订单与测试供应商均已逻辑删除（`deleted=true`），`base_supplier` 里 `M138-T1` 只剩一行墓碑。

### 7.2 e2e（`e2e/m138-supplier-admission.mjs`，16 断言全绿）

覆盖：列表两档标签初始态 → 操作列宽度够（删除按钮与单元格同高 30px，三按钮不折行，坑 59）→ 暂停弹框、空原因被 `inputValidator` 拦下 → 暂停后「启用 + 暂停采购」双标签并存 → tooltip 带原因与日期 → 落库 `true|来料连续不合格，待整改` → 采购订单页下拉标「（已暂停采购）」且选中后出现 `.admission-warn` 提示 → 恢复后标签消失、按钮回到「暂停采购」、落库 `false|NULL|NULL` → 停用后只剩「启用」按钮 → 启用复原 → 编辑弹窗整行回填提交后 `blocked/block_reason` 不被带改、只 `remark` 生效 → 无 pageerror / 无 `code≠0` 响应。

**踩点**：行内文本断言会被同名按钮骗——「暂停采购」既是标签也是操作按钮，`row.innerText().includes('暂停采购')` 在未暂停的行上也为真（第一次跑 6 红全是它）。断言标签态要限定 `.el-tag`。

