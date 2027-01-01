# 客户价格协议（数量阶梯 + 生效区间）设计（M135）

> 目标：把「同一个客户、同一个物料，每次开单都要销售手填单价」这件事收口成主数据。
> 落一张 `sal_price_agreement`（客户 × 物料 × 数量下界 × 生效区间 × 单价），
> 销售订单/销售报价单开单时按「客户 + 物料 + 数量 + 单据日期」命中带价，并把**价格来源**留痕在行上。
> 本里程碑只读历史、不改任何既有单据金额；不做促销/返利/多币种/客户分类价。

## 1 背景与现状（读过代码确认）

现状事实：

| 事实 | 证据 |
|------|------|
| 物料只有**全局**参考价，没有「哪个客户什么价」 | `BaseMaterial.salePrice`（`yichen-erp-base`） |
| 开单时前端把参考价带出为默认值，销售可随手改 | `SalesOrder.vue:220` / `Quotation.vue:174`：`@change="row.price = defaultPrice(row.materialId)"` |
| 后端**不认价**：`price` 由请求传入，只校验非负 | `SalesOrderService.validateRequest`：「明细单价不能为负数」 |
| 报单价是**折扣前基价**，折扣在保存时折成 `unitPrice` | `SalesQuotationService.saveItems`：`unitPrice = price × (100 − rate) / 100` |
| 全仓没有价格表/价格协议/客户价主数据 | `grep 价格表\|priceList\|价格协议\|customerPrice` 在 `src` 与 `.sql` 下均 0 命中 |

所以真实业务里，同一客户复购同一物料，单价靠销售记忆或翻上一张单——「上次给他 9.8，这次填成 10」不会有任何提示，
报价单转订单时也无从核对。这是中小企业最常被投诉的一类差错。

## 2 对标口径

| 系统 | 对象 | 本里程碑对齐到什么程度 |
|------|------|----------------------|
| SAP | 条件记录（VK11）`PR00` 价格 + 数量等级 `KONM/KONH` | 取「客户 + 物料 + 数量等级」这一层，**不做**条件类型体系、不做存取顺序（access sequence）配置化 |
| Odoo | `product.pricelist`（按客户/数量阶梯/有效期） | 对齐「同一价目表按数量分段 + 有效期」，不做多价目表叠加与币种换算 |
| 用友 / 金蝶 | 销售价格政策 / 客户价格本 | 对齐「客户价格本 + 数量阶梯 + 生效日期」，不做价格审批与调价单 |

只对齐中小离散制造真正的痛点：**老客户复购价不漂移、大单自动落到阶梯价**。

## 3 设计决策

### D1 一层价格，不设分类维度

价格只按 `(客户, 物料)` 绑定，**不引入客户分类价、物料分类价、区域价、业务员价**。
理由：分类价会让取价变成「多维命中 + 优先级仲裁」，而中小企业客户数通常几十到几百，直接按客户维护完全可控；
一旦引入分类维度，就必须同时引入「客户显式价覆盖分类价」的仲裁规则和一套解释界面，收益远小于维护成本。
未来要加，是在本表上再加维度列与优先级列，不需要推翻。

### D2 阶梯只存**下界**，不存上界

`min_qty` 是这一档的起点数量，上界由「同客户同物料的下一档 `min_qty`」隐式封顶。

理由：若显式存 `[min_qty, max_qty]`，业务上习惯写「1–99 是 10 元、100 以上是 9 元」，
第二档的 `max_qty` 只能填 NULL（= +∞），于是 `[1,+∞)` 与 `[100,+∞)` **天然重叠**——
按 AGENTS 坑 24 的「区间重叠」判据（`max(a.min,b.min) < min(a.max,b.max)`）会把一组完全正确的阶梯价判成冲突。
改为只存下界后，阶梯天然单调，重叠判定降级为「**同 `min_qty` 且生效区间相交**」，判定简单且不会误杀。

真机业务表达对照：

| 业务说法 | 落库 |
|---------|------|
| 1 件起 10 元 | `min_qty=1, price=10, valid_from=2027-01-01, valid_to=NULL` |
| 100 件起 9 元 | `min_qty=100, price=9, valid_from=2027-01-01, valid_to=NULL` |
| 2027 年涨价到 11 元 | 旧行 `valid_to=2026-12-31` + 新行 `min_qty=1, price=11, valid_from=2027-01-01` |

### D3 取价优先级：协议 > 物料参考价 > 无

`PriceResolver.resolve(customerId, materialId, quantity, date)` 返回四元组
`(price, source, agreementId, agreementPrice)`：

1. 命中协议 → `source=AGREEMENT`，`price` = 协议价，`agreementId`/`agreementPrice` 一并带出
2. 未命中但有物料参考价 `salePrice > 0` → `source=MATERIAL`，`price = salePrice`
3. 都没有 → `source=NONE`，`price = 0`（前端仍可手填，不阻断开单）

命中 SQL 语义（单条查询，`ORDER BY min_qty DESC, valid_from DESC LIMIT 1`）：

```sql
customer_id = ? AND material_id = ? AND status = 'ENABLED'
AND min_qty <= ?                                   -- 数量落档
AND (valid_from IS NULL OR valid_from <= ?)         -- 单据日期
AND (valid_to   IS NULL OR valid_to   >= ?)
ORDER BY min_qty DESC, valid_from DESC NULLS LAST
```

排序第二键的存在意义：同 `min_qty` 在时间上分段时，取「生效起点更晚」的那条（更具体的当期价）。
`valid_from IS NULL` 视为 `-∞`，排序时要排在「有起点」的之后，所以取价用 `DESC NULLS LAST`。

### D4 冲突校验放应用层：同 `min_qty` 且生效区间相交 → 拒绝

唯一索引只能挡「键完全相同」，挡不住「同 `min_qty`、时间区间部分重叠」（坑 24 的老问题）。
保存时逐条与同 `(客户, 物料)` 的既有行比对，冲突条件：

```
a.min_qty == b.min_qty
AND b.valid_from <= (a.valid_to  ?? +∞)
AND a.valid_from <= (b.valid_to  ?? +∞)
```

命中即抛 `30002`，并把冲突行的 `min_qty` 与生效区间写进报错文案（用户要能一眼看出跟哪条撞了）。
`valid_to < valid_from` 直接按参数错误拒（空区间没有业务含义）。

**边界放行**：`a.valid_to = 2026-12-31`、`b.valid_from = 2027-01-01` 视为不相交（首尾相接不重叠），
与 D2 的「涨价换档」用法一致。

### D5 唯一索引只作并发兜底，且不参与 `status`

```sql
CREATE UNIQUE INDEX uk_sal_price_agreement
  ON sal_price_agreement (tenant_id, customer_id, material_id, min_qty,
                          COALESCE(valid_from, DATE '1900-01-01'))
  WHERE deleted = FALSE;
```

`status` **不进索引**：停用的那一行仍然占键。这是有意的——同一客户同物料同一档位不允许留两条互相矛盾的价，
要替换就改这一行（改价或改生效区间），要废止就停用。这条约束要在页面上说明（停用后再建同档位会被拒），
否则用户会以为「停用 = 可以重建」。

### D6 价格来源留痕在行上，且**不拦手工改价**

`sales_order_item` / `sales_quotation_item` 各加三列：

| 列 | 含义 |
|----|------|
| `price_source` | `AGREEMENT` / `MATERIAL` / `MANUAL` / `NONE`，历史行为 NULL |
| `agreement_id` | 命中的协议行 id（仅 `AGREEMENT` 有值） |
| `agreement_price` | **协议价快照**：即使销售改成了别的价，也把当时协议价留下 |

判断口径：请求里的 `price` 为空 → 服务端 `resolve` 取价并写入对应 `source`；请求里 `price` 非空 →
`source=MANUAL`，同时仍 `resolve` 一次把 `agreement_price`（有协议时）写进去，供事后回答「这单为什么没按协议价」。
**绝不因为手工价 ≠ 协议价而拒绝**——折让、清库、老客户人情价都是真实业务，拦了销售就会绕过系统。

### D7 失效/停用不影响历史单据

协议改价、停用、失效**只影响后续开单**。单据行存的是金额快照（`price`/`amount` 早已物化，坑 51 的同款原则），
任何报表都按行上的金额算，不回读协议表。

### D8 报价单：协议价填「折扣前基价」

`QuotationRequest.Item.price` 在报价单里是折扣前基价，`unitPrice = price × (100 − 折扣)/100`。
协议价命中时填 `price`（基价），折扣仍由销售单独录入，两者不互相折算——否则「9.8 的协议价 + 2% 折扣」
会被解释成两种不同金额，报价单与订单对不上。

### D9 开放接口本期不变

`yichen-erp-openapi` 目前**没有**创建销售订单/报价单的接口（`grep SalesOrderService` 在 openapi 下 0 命中），
所以本里程碑不影响任何外部契约。将来若开外部下单接口，取价规则直接复用 `PriceResolver`，
但**外部显式传价必须原样采用**（外部系统有自己的定价逻辑），这一点写进那时的新契约。

### D10 权限：一个新增码，取价接口复用销售组公共码

- 管理接口（增删改查协议）：`sales:price`（新增）
- 取价接口 `GET /sales/price-agreements/quote`：`biz:sales`（销售组菜单级公共码，开单、报价都要能调）

新增菜单按 AGENTS 坑 49 三处同改：`sys_permission` 插权限行、`router/index.ts` 加路由、
`views/layout/Index.vue` 手写 `menus` 加一项（销售管理组，`/sales/price-agreements`）。
权限种子按坑 48/56：**不写死 id**，用 `(SELECT COALESCE(MAX(id),0) FROM sys_permission) + ROW_NUMBER()` 一次取号，
一行一条 `INSERT`；角色授权用 `MAX(id) + ROW_NUMBER() OVER (ORDER BY p.id)` + `NOT EXISTS(role_id, permission_id)` 幂等。

### D11 不做审批

协议是主数据，保存即生效（与物料参考价同级别）。要留审计靠 `BaseEntity` 的 `created_by/updated_by` 与 `version`。

### D12 不做「改协议重算历史订单」

历史单据金额是已发生的商务事实，重算会改掉已出库单的收入、已开票金额与已结转成本。

## 4 影响面

### 4.1 迁移 `V102__sales_price_agreement.sql`

1. 建表 `sal_price_agreement`（继承 `BaseEntity` 全部列 + D5 唯一索引）
2. `sales_order_item` 加 `price_source` / `agreement_id` / `agreement_price`
3. `sales_quotation_item` 同上三列
4. `sys_permission` 插 `sales:price`（动态取号，一行一条 `INSERT`）
5. 给内置 ADMIN 角色授权（幂等）

建表注意（AGENTS 坑 15）：继承 `BaseEntity` 的实体，DDL 必须有 `doc_no` 之外的**全部**映射列——
`id / tenant_id / version / created_by / created_time / updated_by / updated_time / deleted`，
少一列就是运行期 `Unknown column`。

### 4.2 后端（`yichen-erp-sales`）

| 文件 | 变化 |
|------|------|
| `entity/SalesPriceAgreement.java` | 新建，`@TableName("sal_price_agreement") extends BaseEntity` |
| `mapper/SalesPriceAgreementMapper.java` | 新建；`@Select` 写取价查询（返回单条） |
| `dto/SalesPriceAgreementRequest.java` | 新建：客户/物料/`minQty`/`price`/`validFrom`/`validTo`/`status`/`remark` |
| `dto/PriceQuoteView.java` | 新建：`price / source / agreementId / agreementPrice / minQty / validFrom / validTo` |
| `service/PriceResolver.java` | 新建：D3 取价 + D4 冲突校验（`assertNoOverlap`） |
| `service/SalesPriceAgreementService.java` | 新建：分页/详情/新增/修改/启停/删除；保存前跑 D4 |
| `controller/SalesPriceAgreementController.java` | 新建：`/api/v1/sales/price-agreements` + `/quote` |
| `service/SalesOrderService.java` | `validateRequest` 允许 `price` 为空；`saveItems` 走 `PriceResolver` 并写三列 |
| `service/SalesQuotationService.java` | 同上（`price` 为空时取基价，折扣逻辑不动） |

改 `SalesOrderService` 的连带约束：`amount = quantity × price` 在 `price` 为空时不再 NPE（先解析再算），
`totalAmount` 口径不变。

### 4.3 前端

| 文件 | 变化 |
|------|------|
| `api/sales.ts` | 加 `listPriceAgreements / savePriceAgreement / deletePriceAgreement / quotePrice`（id 一律 `string`，坑见 M96/M98） |
| `views/sales/PriceAgreement.vue` | 新建：列表（客户/物料/档位/单价/生效区间/状态）+ 弹窗编辑 |
| `views/sales/SalesOrder.vue` | 选物料时改为调 `quotePrice`（带当前客户、数量、单据日期），不再用本地 `salePrice` 兜底；行上显示来源 tag（协议/参考价/手工） |
| `views/sales/Quotation.vue` | 同上（折扣列不动） |
| `router/index.ts`、`views/layout/Index.vue` | 新增路由与侧栏项（D10） |

前端注意（坑 68 的同源问题）：数量改动后要**重新取价**，但已经手工改过价的行不得被自动覆盖——
用一个 `priceTouched` 标记，触发过手工输入就不再自动回填。

### 4.4 不受影响

- 销售出库/退货：行价格来自订单行快照（`SalesDeliveryService:185`、`SalesReturnService:184`），不碰协议
- 应收、收入、成本结转：金额全部来自单据行，口径不变
- MES：不用价格，无契约变化

## 5 测试计划（`PriceAgreementTest`，IT + 真实 PG）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 阶梯命中：`min_qty=1 → 10`、`min_qty=100 → 9`，数量 50 | 价 10、`source=AGREEMENT` |
| 2 | 数量 100 落高档 | 价 9 |
| 3 | 数量 99 仍落低档 | 价 10（阶梯边界，D2 的隐式上界） |
| 4 | 生效区间：`valid_from=2027-03-01`，单据日期 2027-02-28 | 不命中，回落 `MATERIAL` |
| 5 | `valid_to` 已过 | 不命中 |
| 6 | `status=DISABLED` | 不命中（但占唯一键，重建同档位被拒） |
| 7 | 无协议、物料有 `salePrice` | `source=MATERIAL`，价 = 参考价 |
| 8 | 无协议、参考价 0 | `source=NONE`，价 0，开单不报错 |
| 9 | 冲突：同 `min_qty`、生效区间相交 | 保存抛 `30002`，文案含冲突档位 |
| 10 | 首尾相接（`valid_to=2026-12-31` vs `valid_from=2027-01-01`） | 保存通过 |
| 11 | 订单行不传 `price` | 落协议价，`price_source=AGREEMENT`、`agreement_id` 有值 |
| 12 | 订单行手工传价且与协议价不同 | 保存成功、`price_source=MANUAL`、`agreement_price` = 协议价、行 `price` = 手填价 |
| 13 | 报价单不传价 | 基价 = 协议价，折扣仍按 `unitPrice` 公式折 |
| 14 | 历史单据不受协议改价影响 | 改协议价后回读旧订单行金额不变 |

反向验证（实测记录，2027-01-01）：
- 把 `min_qty DESC` 排序改成 `ASC` → **只 1 例红**：`highTierHit` 期望 9.0000 实得 10.0000。
  原计划写「用例 1/2/3 红」不成立——`lowTierHit`（数量 50 落低档）与 `boundaryStaysLowTier`（数量 99 落低档）
  的期望值本来就是低档价，排序反了照样取到低档，所以它们**测不出排序**。真正锁住「高档优先」的只有 `highTierHit`。
- 把 D4 冲突校验（`assertNoOverlap`）整段注释掉 → **2 例红**：`overlapSameTierRejected`（什么异常都没抛）、
  `disabledNotMatchedButKeyOccupied`（抛的是数据库 `DuplicateKeyException` 原文而非 30002）。
  第二例正是 D5「`status` 不进唯一索引、停用行仍占键」的价值证明：校验若不含 DISABLED 行，用户看到的是数据库错误。

回归（防带坏既有）：`SalesOrderTest`、`QuotationTest`、`SalesReturnTest`、`SalesCreditTest`、
`OpenApiSalesItemsTest`、`SalesOrderDeliveryDateTest`；再加 `PriceAgreementTest` 本身，六类批量跑。

## 6 真机验收判据（18080 + 15432）

1. 造客户 `M135V-C1`、物料 `M135V-M1`（`sale_price=20`）；协议 `min_qty=1 → 10`、`min_qty=100 → 9`
2. `/sales/price-agreements/quote?customerId&materialId&quantity=50&date=2027-01-01` → `price 10 / AGREEMENT`
3. 数量改 120 → `price 9`；换客户 → 回落 `MATERIAL 20`
4. 页面开单：选客户+物料+数量 → 单价自动 10、来源 tag「协议价」；改成 8.5 → 保存后 `price_source=MANUAL`、`agreement_price=10`
5. 再建一条 `min_qty=1` 且时间相交 → 保存被拒，报错点名冲突档位
6. 停用 `min_qty=1` 那条 → 取价回落 `MATERIAL`；此时重建 `min_qty=1` → 被唯一索引拒（D5 的口径要在报错里说清）
7. 清理：删除协议行、造的两张单据（先删行再删头）、还原客户/物料；`SELECT count(*)` 与验收前一致

## 7 风险

| 风险 | 处置 |
|------|------|
| 停用占唯一键，用户以为能重建 | 唯一索引冲突时把 `30002` 文案写成「该客户该物料档位已有一条（可能已停用），请改这条或换档位」 |
| 阶梯与时间两维冲突判定写错方向 | 用例 9/10 成对锁死：相交必拒、首尾相接必过 |
| 前端自动回填覆盖手工价 | `priceTouched` 标记 + e2e 断言（第 4 条真机判据的人工改价路径） |
| 报价单「基价 vs 折后价」混用 | D8 + 用例 13；报价单页面列名保持「单价」= 基价 |
| 协议价被当作「真实售价」用于报表 | D7：报表一律读单据行金额，协议表只用于取价 |

## 8 不做（记入待办）

- 客户分类价 / 物料分类价 / 区域价 / 业务员价（D1）
- 多币种与汇率换算（本系统单币种人民币）
- 促销、返利、阶梯返点（与价格协议不同：返利是事后结算，属财务侧）
- 调价单与审批流（D11）
- 改协议重算历史单据（D12）
- 外部下单接口（D9，本仓暂无该接口）
