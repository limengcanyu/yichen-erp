# M139 客户准入门禁设计（停用生效 + 暂停发货）

> 选题来源：M138（供应商准入）交付后，销售侧是镜像缺口——`SalesOrderService:428` / `SalesQuotationService:455` 的文案同样写着「客户不存在**或未启用**」，实现同样只判 `selectById != null`（坑 250）。
> 本文档先定口径，实施后 §7 记实测。仓库根：`yichen-erp`。

## 1 现状证据（2027-01-01 实测，`yichen-postgres` / `yichen_erp`）

| 事实 | 证据 |
|------|------|
| 客户表有 `status`，但业务从没读过 | `\d base_customer` 有 `status VARCHAR(16) DEFAULT 'ENABLED'`；`grep -rn "ENABLED" yichen-erp-sales/src/main` 命中的全是**仓库状态**（`SalesDeliveryService:142`、`SalesReturnService:219`）与**价格协议自身状态**，没有一处读客户 |
| 销售侧文案承诺了「未启用」 | `SalesOrderService:428`、`SalesQuotationService:455`「客户不存在或未启用」；`SalesPriceAgreementService:165`「客户不存在: id」——三处实现都是 `customerMapper.selectById(...) == null` |
| 客户没有「停用」入口 | `CustomerService.create` 硬写 `ENABLED`、`update` 只 `setCode(null)`（`status` 会被整行回填带上）；`\d base_customer` 无任何 block 类列 |
| 现有唯一的「不许给这个客户发货」是信用 | M47 `SalesCreditService.assertAllowed`（金额维度，`CREDIT_LIMIT_EXCEEDED` 30005）+ M103 放行单（解额度，不解资质） |
| 出库闸已经在正确位置 | `SalesDeliveryService.markApproved:261` 在**扣库存之前**调 `creditService.assertAllowed(...)`，注释明确写了「拒单时库存必须未动」 |

## 2 对标

| 系统 | 对应能力 | 采纳 |
|------|----------|------|
| SAP | 客户主数据 `KNVV-LOEVM`（停用标记）+ 销售凭证冻结 `VA` 视图；「交货冻结」`LIKP-LIFSK` 分「不许建交货单 / 不许发货」两档 | 两层准入（整档停用 / 只冻结发货） |
| Oracle | Customer `Order Management` 的 `Hold`（仅停新单）与 `Inactive`（整档失效） | 同上 |
| 用友 / 金蝶 | 客户档案「停用」+ 应收预警「停止发货」 | 同上 |
| Odoo | `res.partner` 无独立发货冻结，靠销售团队的 credit limit 拦 | **不采纳**（把资质与金额混在一起正是本组件要拆开的） |

**核心判断**：信用额度回答「他还欠我多少」，准入回答「这个客户现在能不能做生意」。两者独立——欠款催收中要停发货（金额可能没超限），合同到期/资质失效要整档停用（余额可能是 0）。**M139 不碰信用，信用也不碰 M139**（D7）。

## 3 设计决策

- **D1 两层准入，正交**：`status=DISABLED` → `30009 CUSTOMER_DISABLED`（整档停用）；`blocked=true` → `30010 CUSTOMER_DELIVERY_BLOCKED`（暂停发货，**必填原因 1~200 字**）。同时命中先报停用（停用是更强的一档）。
- **D2 拦截点 = 建单 + 发货**，与 M138 **刻意不同**：
  - 新建销售单据：销售订单、销售报价单、客户价格协议（销售订单被报价转单/请购侧复用，转单同样受控）；
  - **销售出库的「审核」= 真发货**（`SalesDeliveryService.markApproved`，放在扣库存之前、与信用闸同一位置）。
  - 理由：M138 的「暂停采购」是「别再下新单」，存量收货该继续（收货是已发生义务的履行）；而「暂停发货」的业务含义恰恰是**别把货发出去**——催收、争议、合同到期都是冲着「正在履约的订单」来的。只拦建单会让暂停对已有订单完全无效，等于没做。
- **D3 放行清单**：订单/报价单的 `submit`/`approve`、销售退货（`SalesReturnService`，既有的售后闭环）、开票、收款核销、信用放行单申请——都不受准入影响。**退货不拦**的理由：客户停用后仍要能把货退回来（与 M138 放行采购退货同源）。
- **D4 查不到客户** → `10001`（与 M138 一致）。`SalesCreditService.assertAllowed` 的「查不到就放行」（坑 65）**不动**：那条是风控侧边对象，准入闸不依赖它。
- **D5 暂停必填原因**（1~200 字，空白也算没填）；恢复必须**真正清空** `block_reason / blocked_at / blocked_by` 三列（坑 61）。
- **D6 幂等**：同原因重复暂停不报错、不新增行；恢复未暂停的客户也不报错。
- **D7 与信用解耦**：暂停状态下 `CreditReleaseService` 的放行单**不会**解除发货闸（放行单只解额度）；信用超限也不会因为准入放行而变松。两套错误码、两套文案，页面提示也要分开。
- **D8 错误码**：`30009 CUSTOMER_DISABLED`、`30010 CUSTOMER_DELIVERY_BLOCKED`（`30007/30008` 已被 M138 供应商占用；文案里点名客户编码/名称与原因）。
- **D9 权限**：新增一个 BUTTON `base:customer:delivery`，四个动作（暂停/恢复/停用/启用）共用——能停就能恢复，不出半开权限。**不新增菜单/路由**，入口挂在既有 `/base/customers` 页（避开坑 49 三处同改）。
- **D10 前端复用**：M138 已给 `BaseList` 加了 `extraActions`（按行 `visible`、可选 `confirm`、`perm` 门控、操作列宽度按最多同时动作数算），本组件**只改页面，不改通用组件**。
- **D11 页面提示**：销售订单页与客户价格协议页的客户下拉标出「（已停用）/（已暂停发货）」，选中后给一行红字「保存会被拒绝」；出库页不加前端拦截，靠后端文案（文案里带下一步）。
- **D12 不做**：自动到期恢复、暂停历史台账（要定时任务/新表，本项目至今没引入调度：M103 的过期单也是建单路径顺带清理）、客户分级、黑名单共享、把 M137 的供应商评分思路搬到客户侧。

## 4 影响面

| 位置 | 改动 |
|------|------|
| 迁移 `V105__customer_admission.sql`（新增） | `base_customer` 加 `blocked / block_reason / blocked_at / blocked_by` + 5 条 `COMMENT`；`sys_permission` 加 `base:customer:delivery`（BUTTON，parent=`biz:base`，动态取号，坑 48/56）+ ADMIN 幂等授权 |
| `yichen-erp-common` | `ErrorCode` 加 `CUSTOMER_DISABLED(30009)` / `CUSTOMER_DELIVERY_BLOCKED(30010)` |
| `yichen-erp-base` | `BaseCustomer` 加 4 字段；`CustomerService` 加 `requireShippable / block / unblock / disable / enable / changeStatus`，`update` 把准入类列一律清 null（坑 251）；`BaseCustomerController` 加 4 个端点 |
| `yichen-erp-sales` | 4 处入口：`SalesOrderService.validateRequest`、`SalesQuotationService.validateRequest`、`SalesPriceAgreementService.validate` 改调 `requireShippable`；`SalesDeliveryService.markApproved` 在信用闸之前加准入闸 |
| 前端 | `api/base.ts` 客户 API 追加四动作 + `BaseData` 4 字段；`views/base/Customer.vue` 挂四个动作；`views/sales/SalesOrder.vue`、`views/sales/PriceAgreement.vue` 加下拉标注与提示行 |
| 测试 | 新增 `CustomerAdmissionTest`（14 例左右）+ 反向验证；销售侧既有测试类回归 |
| 复用 | 信用管控、放行单、退货、开票、核销、M137 报表**一行不改** |

## 5 验收判据（真机 + e2e 都要过）

1. `POST /base/customers/{id}/block` 不传原因 → `10001`；空白串同样拒；超 200 字拒。
2. 暂停后建销售订单 → `30010`（文案含客户名/编码与原因）；同物料其他客户订单仍能建。
3. 暂停后建销售报价单、客户价格协议 → 同样 `30010`。
4. **暂停前已建的出库单，审核（发货）→ `30010`，且库存未动、订单行已发数量未变**（D2 的关键判据，也是「闸放在扣库存之前」的证据）。
5. 停用后建订单 → `30009`；停用 + 暂停同时命中报 `30009`。
6. 恢复发货后四列全 null，随后建单与发货均成功。
7. 暂停后**销售退货仍可做**（D3 放行清单）；订单 `submit`/`approve` 不受影响。
8. 信用放行单不能解发货闸（D7）：暂停 + 有生效放行单，出库审核仍报 `30010`。
9. 页面：客户列表出现「暂停发货」红标签、tooltip 带原因与日期；操作列宽够（编辑/暂停发货/删除不折行）。
10. 未知客户 → `10001`（不是 30009/30010）。

## 6 反向验证计划

1. 删 `requireShippable` 的 `status` 分支 → 「停用被拒」用例红。
2. 把 `unblock` 改回 `updateById(setBlockReason(null))` → 「恢复后字段为空」用例红（锁坑 61）。
3. 删 `blocked` 分支 → 五个入口（订单/报价/价格协议/出库/停用）同时红，且**出库那条要能证明库存未动**。

## 7 实测记录

### 7.1 单元/集成测试（`CustomerAdmissionTest`，17 例全绿，约 41s）

| 用例 | 锁死的口径 |
|------|-----------|
| `blockRequiresReason` | 空 / 空白 / 201 字三种输入都 `10001`，且不落库 |
| `blockedCustomerCannotCreateOrder` | `30010`，文案含编码与原因，订单不落库 |
| `disabledCustomerCannotCreateOrder` | `30009`，文案不含「暂停发货」（两层不能混），`enable` 后可下单 |
| `unblockClearsBlockFields` | 恢复后 `blocked/reason/at/by` 四列全 `null`（坑 61），且可下单 |
| `blockRepeatedOverwritesReason` | 同原因幂等、换原因覆盖并刷新，始终只有一行 |
| `blockedCustomerCannotCreateQuotation` / `...PriceAgreement` | 询价、协议两个入口同样 `30010` |
| `blockedCustomerCannotShipDelivery` | 出库审核 `30010`，**库存未动 + 订单行 `delivered_qty` 未变 + 单据仍 `DRAFT`**（D2 关键判据） |
| `disabledCustomerCannotShipDelivery` | 出库闸也分两层：停用 `30009` 且库存未动 |
| `creditReleaseCannotBypassDeliveryBlock` | **D7**：放行单生效 → 订单 submit/approve → 暂停 → 出库仍 `30010`，金额闸的豁免不穿透资质闸 |
| `admissionGateRunsBeforeCreditGate` | 额度也超限时先报 `30010` 而不是 `30005`（闸位顺序） |
| `unknownCustomerRejected` | 查不到客户仍 `10001`（不套用坑 65） |
| `orderSubmitAndApproveAllowedAfterBlock` | 暂停不拦订单 `submit`/`approve`（D3） |
| `returnAllowedAfterBlock` | 暂停后销售退货照常建单（D3） |
| `updateNeverTouchesAdmissionColumns` | 整行回填 PUT 带 `status=ENABLED&blocked=false` 改不动准入列，常规字段照常生效（坑 251） |
| `permissionSeeded` | `base:customer:delivery` 落库且 ADMIN 已授权（坑 48） |

### 7.2 反向验证（三条，均实测变红后还原）

1. 删 `requireShippable` 的 `status` 分支 → **2 红**（`disabledCustomerCannotCreateOrder`、`disableAndBlockAreOrthogonal`）。
2. `unblock` 只 `setBlocked(false)+setBlockReason(null)`（不清 `at/by`）→ **1 红**（`unblockClearsBlockFields` 报「暂停时间必须清空」）。
3. 删 `blocked` 分支 → **7 红**：订单 / 报价单 / 价格协议 / 出库审核 / 重复暂停 / 正交 / D7 放行单，一次覆盖全部拦截点。

### 7.3 真机验收（2027-01-01，18080 跑 M139 jar + `yichen-postgres` 15432）

- Flyway `now at version v105`；`sys_permission` 落地 `id=216 / base:customer:delivery / BUTTON / parent 21 / sort_no 5`，ADMIN 授权 1 条。
- 判据 1（原因校验）：空 body `10001 暂停发货必须填写原因`、空白串同样、201 字 `10001 暂停发货原因不能超过 200 字`。
- 判据 2（暂停后建单）：`30010 客户 CUST-001 已暂停发货（原因：…），请先在客户档案恢复发货`。
- 判据 3（停用后建单）：`30009 客户 CUST-001 已停用，不能新建销售单据或发货…`。
- 判据 4（出库闸）：先建 `SO20270101-002`（3×100）审批通过 → 建 `SD20270101-001`（DRAFT）→ 暂停 → 审核返回 `30010`，实测库存 `112 → 112`（未动）、`sales_delivery.status=DRAFT`、`sales_order_item.delivered_qty=0`、`SALES_DELIVERY` 凭证 0 张。
- 判据 5（恢复后放行）：`unblock` 后四列 `f|<null>|<null>|<null>`，同一张出库单审核成功 → 库存 `112 → 109`、单据 `APPROVED`。
- 判据 6（后门）：`PUT` 带 `status=ENABLED&blocked=false` 返回 `code=0`，档案仍是 `DISABLED|true|原因保留`，`remark` 正常生效。
- 判据 7（退货放行）：暂停状态下建退货单 `XT20270101-001` 成功（D3）。
- 判据 8（两层正交）：停用 → 启用后 `blocked` 仍 `t`，建单仍 `30010`。
- 现场收口：验收造的销售链路走**既有反向路径**收口——3 件出库后建 1 件 + 2 件两张退货并审核，库存 `112 → 109 → 110 → 112`、应收 `300 → 200 → 0（SETTLED）`、凭证三张净额为 0，不做任何改库回滚（见 `AGENTS.md` 坑 256）。客户档案最终 `ENABLED / blocked=f / 三列 NULL`，`remark` 恢复为空。

### 7.4 浏览器回归 `e2e/m139-customer-admission.mjs`（17 断言全绿，0 pageerror，0 失败响应）

覆盖顺序：列表初始态 → 操作列按钮「暂停发货」（不是「暂停采购」，防共用组件串台）→ 操作列不折行（单元格 30px）→ 暂停弹框空原因被拦 → 双标签并存（启用 + 暂停发货）→ tooltip 带原因与日期 → 落库 `true|欠款催收中，暂停发货` → 销售订单页下拉标「（已暂停发货）」+ `.admission-warn` 提示行 → 恢复后标签消失且落库 `false|NULL|NULL|NULL` → 停用后只剩「启用」→ 启用复原 → 编辑弹窗整行回填提交后准入列不被带改。

反证（脚本会红）：临时去掉 `Customer.vue` 的 `block-label="暂停发货"` → 标签回落成「暂停采购」，脚本 **5 通过 / 2 红**（第 5 条断言 + tooltip 定位超时），还原后 17/0。

踩点：① 共用 `BaseList` 里「暂停采购」是写死文案，客户页直接复用会串台 → 抽成 `blockLabel` prop（坑 255）；② `GET /api/v1/base/customers/{id}` 根本没有单条详情端点，`GET` 撞 405 却被全局异常报成 `10005 系统内部错误`（坑 254）。
