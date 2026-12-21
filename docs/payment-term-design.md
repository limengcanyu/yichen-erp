# M38 往来账期与到期日（Payment Term）设计

> 目标：让应收应付的 `due_date` 有真实业务依据，从而让已存在的账龄表（`/report/analysis` 的「应收应付账龄」页签）真正算得出逾期。
>
> 交付形态：V48 加 4 列 + 生成应收应付时按账期算到期日 + 往来方/订单表单 + 测试。**不新建账龄表**（已有）。

---

## 1. 背景：账龄表早就有了，但算不出逾期

### 1.1 现状盘点（先查再说，避免重复造）

| 组件 | 位置 | 状态 |
|---|---|---|
| 账龄服务 | `AnalysisService.aging(type, asOf)` | 已实现：只取 `status IN (OPEN, PARTIAL)`，按 `amount − settled_amount` 算未结，按 `dueDate` 分 5 档 |
| 账龄接口 | `GET /api/v1/reports/aging?type=AR\|AP&asOf=` | 已实现，权限 `report:analysis` |
| 账龄页面 | `/report/analysis` 的「应收应付账龄」页签（`Analysis.vue`） | 已实现：4 张汇总卡 + 客户/供应商矩阵 + 合计行 |
| 真机数据 | 应收 4 客户 13 张单 1110.00；应付 4 供应商 19 张单 61715.30 | **全部落在「未到期」档**，三档逾期恒为 0 |

所以 M38 不是「做账龄表」，而是修它**算不准**的根因。

### 1.2 根因：到期日是硬编码的

```java
// SalesDeliveryService:340
arReq.setDueDate(delivery.getDeliveryDate() == null ? null
        : delivery.getDeliveryDate().plusDays(30));      // ← 写死 30

// PurchaseReceiveService:327
apReq.setDueDate(receive.getReceiveDate() == null ? null
        : receive.getReceiveDate().plusDays(30));        // ← 写死 30
```

三条后果：

1. **客户真实账期无法表达**：月结 30 天 / 到货 60 天 / 预付款 / 现结，全都记成「+30 天」。给客户开的对账单上写的付款条件是 60 天，系统里是 30 天——对账时解释不了。
2. **账龄表永远是「全未到期」**：真机 1110.00 与 61715.30 全落在未到期，`d1To30 / d31To60 / d61To90 / over90` 四档恒为 0。一张只显示「未结总额」的账龄表，等于没做。
3. **`base_customer` 有 `credit_limit`（信用额度）却没有账期**：额度管「能欠多少」，账期管「能欠多久」，缺一半。

---

## 2. 决策

### C1 账期就是一个整数天数，不建付款条件表

`base_customer.credit_days INT NOT NULL DEFAULT 30`、`base_supplier.credit_days INT NOT NULL DEFAULT 30`。

SAP 的付款条件是 `T052`（`ZTAG1` 基准日 + 多期 `ZTAGG` 分期 + 现金折扣），Odoo 是 `account.payment.term` + `account.payment.term.line`（支持 30/60/90 分期与 2/10 net 30 折扣）。**中小企业核心流程不需要分期与折扣**——需要的是「这个客户多少天付款」。一个整数满足 95% 场景，将来真要接 SAP，`credit_days` 直接映射 `T052-ZTAG1`。

**`NOT NULL DEFAULT 30` 保证迁移后行为与现状完全一致**（现在硬编码就是 30）：不主动改数据，一张已存在的客户照样是 30 天账期。PG 11+ 的 `ADD COLUMN ... DEFAULT` 是快速默认值，不重写表。

### C2 订单可覆盖账期

`sales_order.payment_days INT`、`purchase_order.payment_days INT`，**可空**（`NULL` = 用往来方账期）。

为什么需要：同一客户旺季缩账期、单笔大单单独谈 45 天，是真实存在的。SAP 里就是 `VBAK-ZTERM` / `EKKO-ZTERM`（订单级付款条件覆盖客户/供应商主数据）。

`Integer` 而非 `int` 就是要保住「未覆盖」这个语义。

### C3 到期日在应收/应付**生成时**算一次，写入 `due_date` 做快照

**不在账龄查询时实时算。** 理由：账龄是审计口径。客户今天改账期，不该把上个月已经发给对方的对账单全部改写——财务没法解释「上周看是逾期 10 天，这周看是未到期」。

这条与 M24-F 的「请购行 `delivery_date` 落库、转订单继承」同一思路：**业务口径在单据上定格，报表只读快照**。

### C4 解析优先级：订单 → 往来方 → 30，且 `0` 是合法值

```
days = order.paymentDays != null ? order.paymentDays : (partner.creditDays != null ? partner.creditDays : 30)
dueDate = bizDate + days
```

- `creditDays = 0` 表示**现结 / 货到付款**，`dueDate = 业务日`，账龄当天就落 1-30 档。这是有意义的合法值，不能当「未设置」。
- `creditDays` 是 `NOT NULL DEFAULT 30`，所以「未设置」在数据层不存在——与 M24-D 安全库存「`NOT NULL DEFAULT 0` 有意不留空语义」同一思路。
- 校验范围 `0 <= days <= 365`，越界 `10001`。上限 365 是防手滑输 3000。

### C5 账期解析放 sales / purchase，**不进 finance**

依赖方向：`sales` / `purchase` 依赖 `base` 与 `finance`，而 `finance` 只依赖 `common` + `framework`（不依赖 `base`，拿不到客户表）。

所以：
- `SalesDeliveryService` / `PurchaseReceiveService` 各自解析出 `dueDate`，传进现有的 `ArapCreateRequest.setDueDate()`
- **`ArapService` / `ArapCreateRequest` 零改动**

两个 Service 已经注入了 `orderMapper`（拿订单 `paymentDays`）和 `BaseWarehouseMapper`（说明 base 依赖已通），加 `BaseCustomerMapper` / `BaseSupplierMapper` 零成本。

### C6 历史数据不重算

已有 18 张应收 + 24 张应付的 `due_date = 业务日 + 30`，**迁移不动**。写清：新单按新账期，历史单保留原到期日。要更正只能作废重建（本期不做）。

### C7 账龄表代码零改动，只改前端说明文案

`AnalysisService.aging` 已经按 `due_date` 分档，`due_date` 有真值后自动出真数。唯一要改的是 `Analysis.vue` 底部那句「未设置到期日的单据归入"未到期"」——现在有账期概念了，这句话会误导人以为系统没算到期日。

### C8 业务日期为空则 `due_date` 也为空

保持现有兜底：`bizDate == null` → `dueDate = null` → 账龄归「未到期」。这条路径只在极端数据异常时出现，不额外处理。

---

## 3. 改动清单

| # | 文件 | 改动 |
|---|---|---|
| 1 | `V48__payment_term.sql` | 4 列：`base_customer.credit_days`、`base_supplier.credit_days`（`NOT NULL DEFAULT 30`）、`sales_order.payment_days`、`purchase_order.payment_days`（可空） |
| 2 | `BaseCustomer.java` / `BaseSupplier.java` | +`creditDays` |
| 3 | `SalesOrder.java` / `PurchaseOrder.java` | +`paymentDays` |
| 4 | `SalesOrderRequest.java` / `PurchaseOrderRequest.java` | +`paymentDays` |
| 5 | `SalesDeliveryService.java` | 注入 `BaseCustomerMapper`；`plusDays(30)` → `paymentTermDays(order, customer)`；新增私有方法 |
| 6 | `PurchaseReceiveService.java` | 注入 `BaseSupplierMapper`；同上 |
| 7 | `BaseCustomerService` / `BaseSupplierService` | 保存时校验 `0..365` |
| 8 | `SalesOrderService.update/create` / `PurchaseOrderService.update/create` | 透传校验 `paymentDays` |
| 9 | `Customer.vue` / `Supplier.vue` | 表单 + 列表加「账期(天)」 |
| 10 | `SalesOrder.vue` / `PurchaseOrder.vue` | 表单加「账期(天)（留空用客户/供应商账期）」 |
| 11 | `Analysis.vue` | 说明文案改 |
| 12 | `PaymentTermTest.java` | 8 例 |
| 13 | 本文档 + `AGENTS.md` + `docs/progress-log.md` | 文档三件套 |

---

## 4. 接口

**不新增任何接口、不新增权限。** 账期是主数据字段，走既有客户/供应商/订单的增改接口。

`GET /api/v1/reports/aging` 契约不变。

---

## 5. 实现要点

1. `paymentTermDays` 私有方法放各自 Service：
```java
private int paymentTermDays(Integer orderDays, Integer partnerDays) {
    if (orderDays != null) return orderDays;
    return partnerDays == null ? 30 : partnerDays;
}
```
两个模块各一份（不共享到 common——只有一个整数默认值，抽公共反而多一跳依赖）。

2. 订单/往来方可能已被软删，`selectById` 返回 `null` → 退到 30，**不能 500**。

3. `dueDate` 计算仍判空业务日期（出库日/入库日理论上必填，但不赌）。

4. `Customer.vue` 的 `creditDays` **不能带 `price: true`**（那是金额千分位格式化，天数带会显示成 `30.00`）。用 `type: 'number'` + `width: 90`。

---

## 6. 自审

**Q1 为什么不建付款条件表（T052）？**
A：分期与现金折扣是大型企业的采购谈判工具，中小企业用不上；建表就要建维护页、就要处理「分期多行怎么摊到 `due_date`」，复杂度与收益不成比例。已否决。

**Q2 `credit_days = 0` 与「未设置」会混吗？**
A：不会。列是 `NOT NULL DEFAULT 30`，「未设置」在数据层不存在。0 = 现结，语义明确。与 M24-D 安全库存同一处理。

**Q3 客户改账期会影响历史未结单吗？**
A：不会。`due_date` 在应收生成时定格。**这是刻意设计**——见 C3。

**Q4 订单改了 `paymentDays`，已生成的应收会变吗？**
A：不会。同理，且订单审核后状态机本就不允许随意改。

**Q5 出库单没关联订单（直接出库 / 补发 / 样品）怎么办？**
A：`delivery.getOrderId() == null` → 跳过订单级，直接用客户账期。合法路径。

**Q6 一个出库单会不会涉及多个订单？**
A：不会。`sales_delivery.order_id` 在单据头上，一单对一单。采购入库同理。

**Q7 校验放哪几层？**
A：主数据保存（`BaseCustomerService` / `BaseSupplierService`）与订单保存（两个 `OrderService`）各校一次。生成应收应付时**不再 clamp**——值是保存时校验过的，这里再兜会掩盖数据问题。

**Q8 账龄分档要不要加 91-180 / 180+？**
A：不改。现有 5 档（未到期 / 1-30 / 31-60 / 61-90 / >90）与用友、金蝶默认列一致，SAP 标准账龄也是这个序列。加了表格会超宽，真要细分只改 `addBucket` 一处。

**Q9 迁移会给既有客户回填吗？**
A：会，靠 `DEFAULT 30` 自动生效，且与当前硬编码行为一致——**迁移后不做任何操作，系统表现与迁移前完全相同**。

**Q10 影响 MES 吗？**
A：不影响。MES 不读 `due_date`，不读账期。

**Q11 为什么 `payment_days` 可空而不是 `NOT NULL DEFAULT 30`？**
A：因为「订单级未覆盖」与「订单级显式指定 30」行为上一样、语义上要分开：前者要跟随客户账期变化（客户从 30 改 60，新单自动 60），后者要钉死 30。可空才能保住这个区分。

**Q12 `SalesOrder` 已有 `deliveryDate`（交货日期），会不会与 `paymentDays` 混？**
A：不会。`deliveryDate` 是「什么时候交货」，`paymentDays` 是「交货后多少天付款」，两者正交。账龄取「出库日 + `paymentDays`」，不取 `deliveryDate`——因为应收从**实际出库**那天起算，不是从承诺交货那天。

---

## 7. 测试计划（`PaymentTermTest`，8 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 客户账期 60，出库审核 | 应收 `due_date = 出库日 + 60` |
| 2 | 客户账期 0（现结） | `due_date = 出库日` |
| 3 | 订单 `paymentDays=45` 覆盖客户 60 | `due_date = 出库日 + 45` |
| 4 | 客户记录查不到（软删/不存在） | 退到 30，不 500 |
| 5 | 供应商账期 90，入库审核 | 应付 `due_date = 入库日 + 90` |
| 6 | 采购订单 `paymentDays` 覆盖供应商账期 | 生效 |
| 7 | 客户账期 400（越界）保存 | `10001` |
| 8 | 账龄分档联动：60 天账期 + `asOf = 出库日 + 90` | 落 `d31To60`，`over90` 不含它 |

第 8 例是本设计的验收锚点：**证明账期改动能一路传到账龄表的分档上**。

---

## 8. 不做

- 付款条件主数据表（分期 30/60/90、现金折扣 2/10 net 30）——C1
- 预付款 / 预付冲抵应收
- 到期日的人工单据级调整（改 `due_date` 不改账期）
- 信用额度超限拦截下单（`credit_limit` 已有字段但未参与校验，属独立组件）
- 历史 `due_date` 重算
- 账龄分档细化

---

## 9. 交付记录

### 9.1 改了哪些文件（16 处 + 1 张截图）

**迁移（1）**
- `yichen-erp-admin/src/main/resources/db/migration/V48__payment_term.sql`（新增）——`base_customer.credit_days`、`base_supplier.credit_days`、`sales_order.payment_days`、`purchase_order.payment_days`，四列均带 `COMMENT ON COLUMN`。

**基础资料（4）**
- `BaseCustomer` / `BaseSupplier`：+`private Integer creditDays`
- `BaseCustomerController` / `BaseSupplierController`：+`validateCreditDays(Integer)`（0~365，越界 `10001`）；`create` 走既有 `validate(...)`，`update` **单独调用**（update 不走 `validate`，因为它先 `setCode(null)`，code 非空校验会失败）

**销售（4）**
- `SalesOrder`：+`paymentDays`；`SalesOrderRequest`：+`paymentDays`
- `SalesOrderService`：`create` 透传；`update` 末尾补 `LambdaUpdateWrapper` 显式 `set(paymentDays, ...)`（`updateById` 跳 null 的坑，清空账期必须走这条）；`validatePaymentDays`
- `SalesDeliveryService`：注入 `customerMapper`，`dueDate = deliveryDate.plusDays(paymentTermDays(orderId, customerId))`，私有 `paymentTermDays` 按「订单 → 客户 → 30」逐层回退，任一层查不到都不抛异常

**采购（4）**
- `PurchaseOrder`：+`paymentDays`；`PurchaseOrderRequest`：+`paymentDays`
- `PurchaseOrderService`：同构，显式 `set` 补在既有 `deliveryDate` 清空逻辑之后
- `PurchaseReceiveService`：注入 `supplierMapper`，同构

**测试（1）**
- `PaymentTermTest`（新增，9 例）

**前端（6）**
- `api/sales.ts` / `api/purchase.ts`：`SalesOrder` / `PurchaseOrder` +`paymentDays?`
- `views/base/Customer.vue` / `Supplier.vue`：列表加「账期(天)」列（`0` 显示「现结」）、表单加 `creditDays`（`precision: 0`）、`emptyForm` 默认 30
- `views/sales/SalesOrder.vue` / `purchase/PurchaseOrder.vue`：基本信息第二行加「账期(天)」+「到期日」说明（`.hint`）；后者原本没有 `<style scoped>` 块，本次追加
- `views/report/Analysis.vue`：账龄说明文案改成账期口径

**验证脚本（1）**
- `yichen-drama/e2e/m38-check.mjs`（新增，18 项断言）

**截图（1）**
- `docs/images/m38-aging.png`——应付账龄页：鑫达五金厂「逾期 1-30 天 ¥200.00 / 90 天以上 ¥300.00」，合计行同步，顶部「已逾期 ¥500.00」

### 9.2 测试结果

`PaymentTermTest` **9 例一次全绿（42.91s）**。九例覆盖：客户账期 60、客户账期 0（现结）、订单 45 覆盖客户 60、订单留空跟随客户（改客户账期为 90 后再验一次「活的」）、客户软删退 30、供应商账期 90、采购订单 15 覆盖供应商 90、账期 400/-1 越界报 `10001`、**账龄联动锚点**（60 天账期 + 出库日 2026-04-01 + asOf 2026-07-15 → 逾期 45 天落 `d31To60`，且 `d61To90` 必须为 0）。

关联回归（M38 动了 sales/purchase 生成应收应付的路径）**6 类 33 例全绿**：`SalesTraceabilityTest` 1、`InvoiceVerificationTest` 4、`PurchaseInTransitTest` 3、`PurchaseInTransitDatedTest` 6、`SettlementVoucherTest` 10，加 `PaymentTermTest` 9。全量升到 **44 个测试类 304 例**。

**一次环境故障（非代码）**：首轮 5 类一起跑时 `PurchaseInTransitTest` 3 例报 `An I/O error occurred while sending to the backend` / `CannotGetJdbcConnection`，`SettlementVoucherTest` 10 例报 Spring 上下文加载失败（底层同样是 `SQL State 08006`）——**测试容器 PG 被 OOM 杀**（本机同跑 mall / cloud / MES / ERP 四套栈，Docker 总内存 15.6GB）。清理残容器后单类串行重跑全过。

### 9.3 真机验收（关键链路 8 项）

环境：Flyway v47→**v48**（`Successfully applied 1 migration ... now at version v48`），后端重启后 `/actuator/health` 200。为不动「2026 已年结 + 12 月已关账结转」的终态，验收单据日期刻意落在 **2026-09**（`OPEN` 期间）。

| 项 | 操作 | 结果 |
|---|---|---|
| 1 | `CUST-001` 账期 30 → 60 | 成功 |
| 2 | 同一接口传 `creditDays=400` | `{"code":10001,"message":"账期天数必须在 0~365 之间"}`，库里仍是 60 |
| 3 | 销售订单 A（不覆盖账期）+ 出库 + 审核，出库日 2026-09-01 | 应收 `YS20261221-001 \| 300.0000 \| due 2026-10-31`（= +60 ✓） |
| 4 | 销售订单 B（`paymentDays=45`）+ 出库 + 审核 | 应收 `YS20261221-002 \| 200.0000 \| due 2026-10-16`（= +45 ✓） |
| 5 | 供应商 `SUP-001` 账期 30 → 90 | 成功 |
| 6 | 采购订单 C（不覆盖）+ 入库 + 审核，入库日 2026-09-01 | 应付 `YF20261221-002 \| 200.0000 \| due 2026-11-30`（= +90 ✓） |
| 7 | 采购订单 D（`paymentDays=20`）+ 入库 + 审核 | 应付 `YF20261221-003 \| 300.0000 \| due 2026-09-21`（= +20 ✓） |
| 8 | 账龄表 `asOf=2026-12-21` | **四档首次出真数**，见下 |

应收账龄（`GET /api/v1/reports/aging?type=AR&asOf=2026-12-21`）：
`total 1610.0 / notDue 1110.0 / d1To30 0 / d31To60 300.0 / d61To90 200.0 / over90 0 / count 15`；华东贸易一行「合计 550.0 / 未到期 50.0 / 31-60 **300.0** / 61-90 **200.0**」——订单 A 逾期 51 天落 31-60、订单 B 逾期 66 天落 61-90，与预期逐档对上。

应付账龄（`type=AP`）：
`total 62215.3 / notDue 61715.3 / d1To30 200.0 / d31To60 0 / d61To90 0 / over90 300.0`；鑫达五金厂「1-30 **200.0** / 90 天以上 **300.0**」——订单 C 逾期 21 天、订单 D 逾期 91 天，同样对上。

**这是本组件的验收锚点**：改造前所有金额恒落「未到期」，四档永远为 0；改造后能按每个往来方的真实账期分档，且同一往来方可以同时出现在不同档。

### 9.4 浏览器回归（`e2e/m38-check.mjs`，18 项全 OK）

| 断言 | 结果 |
|---|---|
| 客户列表有「账期(天)」列 | OK |
| 华东贸易账期显示 60 | OK（行内容 `CUST-001 华东贸易有限公司 … ¥ 50,000.00 60 启用`） |
| 客户表单有「账期(天)」且回填 60 | OK（整数不带小数，见 §9.5） |
| 供应商列表有「账期(天)」列、鑫达五金显示 90 | OK |
| 销售订单表单有「账期(天)」 | OK |
| 销售订单有到期日说明 | OK（`出库日 + 客户账期 天，出库审核时写入应收`） |
| 账期留空提示「用客户账期」 | OK（placeholder `留空用客户账期，0=现结`） |
| 采购订单表单有「账期(天)」+ 到期日说明 | OK（`入库日 + 供应商账期 天`） |
| 应收账龄 31-60 有 300、61-90 有 200 | OK |
| 账龄说明改成账期口径 | OK |
| 应付账龄 1-30 有 200、90 天以上有 300 | OK |
| 无 `.el-message--error`、无 `pageerror` / `console.error` | OK |

### 9.5 回归中发现并修掉的一个显示缺陷

首轮回归里「客户表单账期回填」判 FAIL，实值是 `60.00`——`BaseList.vue` 的 `el-input-number` 默认 `:precision="f.precision ?? 2"`，账期是**整数天数**，显示成两位小数不专业。已给四处输入统一加整数精度：`Customer.vue` / `Supplier.vue` 的 `formFields` 加 `precision: 0`；`SalesOrder.vue` / `PurchaseOrder.vue` 的 `el-input-number` 加 `:precision="0"`。改后回归重跑 18 项全 OK，`vue-tsc --noEmit` 0 错误。

（这一条值得记：**通用列表组件的 number 字段默认按 2 位小数渲染**，任何「天数 / 件数 / 次数」类整数字段都要显式 `precision: 0`。）

### 9.6 没做（同 §8）

付款条件主数据表（SAP `T052` 式分期与 2-10 net 30 折扣）、预付款/预付冲抵应收、到期日的人工单据级调整、信用额度超限拦截下单、历史 `due_date` 重算、账龄分档细化到 91-180 / 180+。
