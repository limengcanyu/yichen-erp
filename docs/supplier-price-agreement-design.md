# M136 供应商价格协议（供应商 × 物料 + 生效区间）与采购下单取价

> 目标：采购下单不再「每条明细从 0 手敲价」，而是按「供应商协议价 > 物料参考进价」自动带价并记录价格来源，
> 同时在下单页给出该物料的**最近成交价**作为参考（只提示、不落价）。
> 销售侧 M135 已解决同一问题（`docs/customer-price-agreement-design.md`），本期把采购侧补齐，形成对称的取价链。

## 1 现状证据（读代码确认，2027-01-01）

| 事实 | 证据 |
|------|------|
| 没有供应商价格主数据 | `grep -riE "price_list|pricelist|价格表|价格协议|supplier_price" --include=*.java --include=*.sql --include=*.vue` 在 `pur_*` / `purchase_*` / 前端 0 命中（M135 之前全仓也只有销售侧，现已存在 `sal_price_agreement`） |
| 物料只有两个全局参考价 | `BaseMaterial:22 purchasePrice`、`:23 salePrice`，无供应商维度 |
| 采购订单行价格必填且无校验值域 | `PurchaseOrderService.validateRequest:557`「`price == null \|\| price < 0` → 明细单价不能为负数」；`saveItems:580` 直接 `item.setPrice(req.getPrice())` |
| 前端采购下单每条行从 0 起手敲 | `PurchaseOrder.vue:443` `addItem` → `{ materialId: undefined, quantity: 1, price: 0 }`；`:201` 价格 `el-input-number` 无 `@change`、无取价请求 |
| 采购行的「价」至今没有来源标记 | `purchase_order_item` 列：`price/amount/received_qty/delivery_date/row_status`，无 `price_source`（`\d purchase_order_item`） |
| 已有「采购价格趋势」报表（按月） | `AnalysisController:119 /api/v1/reports/analysis/purchase-price`；`AnalysisService` 取 `purchase_receive_item.price`、按 `purchase_receive.receive_date` 归月，产 `avg/min/max` |
| 已有单次询价/比价（M49） | `pur_quotation` + `PurchaseQuotationService.convert` + `PurchaseOrderService.assignSourceQuotation` —— 这是**一次性**比价，不是长期协议价 |
| 开放平台只有采购订单**查询** | `OpenApiController:187 @GetMapping("/purchase/orders")`，无创单接口 → 本期不影响任何对外契约 |
| 入库单终点状态是 `APPROVED` | `PurchaseReceiveService:296 receive.setStatus("APPROVED")`（过账入库、写流水、回写订单行已收） |

**结论**：合同价（年度/季度框架价）目前只能记在 Excel 里，每次采购都要人工回查；而「最近买过多少钱」虽然报表里有，下单时看不见。

## 2 对标

| 系统 | 对象 | 本项目的取舍 |
|------|------|--------------|
| SAP MM | 采购信息记录（`EINA`/`EINE`，ME11 维护）：供应商 + 物料 + 采购组织 + 有效期 + 条件价；数量级（scales）为可选维度 | 取「供应商 + 物料 + 有效期 + 单价」，**不做采购组织/工厂**（单体多租户无此维度），**不做数量级**（见 D1） |
| Odoo | `product.supplierinfo`：供应商 + 产品 + 最小起订量 + 价格 + 有效期 + 供应商货号 | 取「价格 + 有效期」；最小起订量本期不做（MRP 已有 `minOrderQty` 在物料主数据上） |
| 用友 | 供应商价格本（按供应商 + 存货 + 生效日期，含含税/不含税价） | 取不含税单价（本项目全线不含税，税额在发票侧算） |
| 金蝶 | 采购价目表（供应商 + 物料 + 币别 + 生效期间） | 不做多币别（本项目单币种） |

## 3 设计决策

**D1 只做「供应商 × 物料 + 有效期 + 单一价」，不做数量阶梯。**
销售侧之所以要阶梯（M135），是因为同一客户「买 1 件」和「买 100 件」谈的是两个价；采购侧的年度框架价通常是一个价，量价差异靠 M49 的询价/比价解决（一次性、有报价单可追溯）。少一层阶梯就少一组「档位重叠」判定，也与 SAP 信息记录的默认形态一致。

**D2 有效期可空，NULL = 不限。** `valid_from`/`valid_to` 都可为 NULL；取价按**单据日期**（采购订单 `order_date`）判定落在区间内。

**D3 取价链：协议 > 物料参考进价 > NONE。**
协议命中（`status='ENABLED'` 且日期在区间内）→ `source=AGREEMENT`；否则 `purchasePrice > 0` → `source=MATERIAL`；否则 `source=NONE`、价 0。**价为 0 不阻断开单**（与 M135 一致，坑 60 的反面：0 元不是「这笔业务没意义」，草稿期看不到真实价也不该拦住录入）。

**D4 唯一键 `(tenant_id, supplier_id, material_id, COALESCE(valid_from, DATE '1900-01-01')) WHERE deleted = FALSE`，不含 `status`。**
同一供应商同一物料同一生效起点只允许一条；停用行仍占键（沿用坑 240 口径）。

**D5 冲突校验放在应用层，且必须把 `DISABLED` 行算进来。**
判据：同一（供应商, 物料）下两条协议**生效区间相交** → 抛 `30002`，文案点名「已有 X ~ Y（状态 S），请改有效期或停用后替换」。
- 首尾相接（`valid_to=2026-12-31` vs `valid_from=2027-01-01`）**算不相交**；
- NULL 端点当 ±∞；
- 停用行仍占唯一键 → 必须一起查，否则用户拿到的是数据库 `DuplicateKeyException` 原文（这是 M135 反向验证实红过的那条）。

**D6 单据行加三列 `price_source` / `agreement_id` / `agreement_price`。** 手工改价**不拦**（采购议价是常态），但留协议价快照，事后能回答「本来该是多少、谁改的」。

**D7 「最近成交价」只提示、不进取价链。**
下单页展示该物料最近 3 条已审核入库行的「日期 / 单价 / 数量 / 供应商」，另给近 90 天加权均价。
- 口径与既有「采购价格趋势」报表一致：取 `purchase_receive_item.price`、按 `purchase_receive.receive_date`（**不用订单价，订单价未必成交**）；
- 只认 `purchase_receive.status='APPROVED'`、`deleted=FALSE`，与报表口径对齐；
- **不拿它当默认价**：最近一笔常是急单价或试单价，直接写进新单会把异常价扩散成基线。它是「让人看见」的信息，不是「替人决策」的输入。

**D8 改协议不影响历史单据。** 已保存的订单行金额是既成事实。

**D9 开放平台本期不变。** `OpenApiController` 只有 `GET /purchase/orders`，没有创单入口；将来要开放下单，价格仍由请求显式给出（`D6` 的 `MANUAL` 语义）。

**D10 权限：管理用新增 `purchase:price`（MENU `/purchase/price-agreements`），取价接口复用采购组公共码 `biz:purchase`。** 与 M135 的 `sales:price` + `biz:sales` 对称，避免给「能开单的人」额外授权。

**D11 不做审批、D12 不做历史单据重算、D13 不做供应商分级价/多币种/框架协议总量控制。**

## 4 影响面

**迁移 `V103__purchase_price_agreement.sql`**
- 建 `pur_price_agreement`：`id, tenant_id, doc_no, status, supplier_id, material_id, price, valid_from, valid_to, version, 审计四列, deleted, remark`（继承 `BaseEntity`，坑 15 要求 DDL 含全部映射列）
- 唯一索引 `uk_pur_price_agreement`（D4 口径）+ 查询索引 `(tenant_id, supplier_id, material_id)`
- `purchase_order_item` 加 `price_source VARCHAR(16)` / `agreement_id BIGINT` / `agreement_price DECIMAL(18,4)`
- 权限 `purchase:price`：**一行一条 `INSERT ... VALUES`**，id 用 `(SELECT COALESCE(MAX(id),0)+1 FROM sys_permission)` 动态取（坑 48/56；当前 `MAX(id)=213`，不写死）；ADMIN 授权 `NOT EXISTS` 幂等

**后端（purchase 模块，7 个新文件 + 2 处改）**
- 新增 `entity/PurchasePriceAgreement`、`mapper/PurchasePriceAgreementMapper`（`selectMatch`：`WHERE status='ENABLED' AND (valid_from IS NULL OR valid_from <= #{date}) AND (valid_to IS NULL OR valid_to >= #{date}) ORDER BY valid_from DESC NULLS LAST LIMIT 1`；`selectOverlapping`）、`dto/PurchasePriceAgreementRequest`、`dto/PurchasePriceQuoteView`（含 `lastDeals` 列表）、`service/PurchasePriceResolver`、`service/PurchasePriceAgreementService`（`page/detail/quote/create/update/setStatus/delete` + `assertNoOverlap` + `fillNames` + `recentDeals`）、`controller/PurchasePriceAgreementController`
- 改 `PurchaseOrderService`：注入 `PurchasePriceResolver`；`validateRequest` 允许 `price` 为空（**仅显式负数报错**）；`saveItems` 取价并写三列
- 改 `PurchaseOrderItem`：加三列字段

**前端**
- `api/purchase.ts` 追加类型与 6 个函数
- 新页面 `views/purchase/PriceAgreement.vue`（toolbar + 有效期说明 alert + 列表 + 编辑弹窗 + 启停/删除）
- `PurchaseOrder.vue`：物料/数量变动走 `quotePrice`；`priceTouched` 标记 + 按行竞态序号（坑 241）；提交时未改价的行**不传 `price`**；新增「来源」列（协议价/参考价/—）；价格单元格下方给「最近成交」轻提示（最近一笔 + 近 90 天均价）
- 路由 `router/index.ts` + 侧栏 `views/layout/Index.vue`（坑 49 三处）

**不做**：`openapi`（D9）、`report`（价格趋势报表已存在，不重复建）

## 5 测试计划（`PurchasePriceAgreementTest`，IT + 真实 PG）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 协议命中：协议价 12、物料参考进价 15 | quote 价 12 / `AGREEMENT` |
| 2 | 无协议、参考进价 15 | 价 15 / `MATERIAL` |
| 3 | 无协议、参考进价 0 | 价 0 / `NONE`（开单不报错） |
| 4 | `valid_from=2027-03-01`，单据日期 2027-02-28 | 不命中，回落 `MATERIAL` |
| 5 | `valid_to=2026-12-31`，单据日期 2027-01-01 | 不命中 |
| 6 | `status=DISABLED` | 不命中（但仍占唯一键，重建同起点被拒） |
| 7 | 区间重叠（同供应商同物料） | 保存抛 `30002`，文案含区间与状态 |
| 8 | 首尾相接（`valid_to=2026-12-31` vs `valid_from=2027-01-01`） | 保存通过 |
| 9 | 两端都 NULL 的两条 | 第二条被拒（区间相交，提示改有效期） |
| 10 | 订单行不传 `price` | 落协议价；`price_source=AGREEMENT`、`agreement_id` 有值 |
| 11 | 订单行手工传价 20（协议 12） | 落 20、`price_source=MANUAL`、`agreement_price=12` |
| 12 | 最近成交价：造两张 APPROVED 入库单（15 / 18） | `lastDeals` 倒序含两笔，`avg90d` = 加权均价 |
| 13 | 最近成交价忽略草稿入库单 | 草稿不入 `lastDeals` |
| 14 | 改协议价后回读旧订单行 | 金额不变（D8） |

**反向验证（2027-01-01 实测，三条都按预期实红）**
- `assertNoOverlap` 开头加 `if (true) { return; }` → **3 例红**：`overlapRejected`（期望 `BusinessException`，什么都没抛）、`bothUnboundedRejected` 与 `disabledNotMatchedButKeyOccupied`（抛的是 `DuplicateKeyException` 原文）。正好证了「应用层校验漏了就会让用户看数据库报错」——两端都不限与停用占键这两种，库层唯一索引能挡住，但文案对用户毫无意义。
- 取价 SQL 去掉 `status='ENABLED'` → **1 例红**：`disabledNotMatchedButKeyOccupied`（`expected: <MATERIAL> but was: <AGREEMENT>`，停用协议被当成有效价）。
- 最近成交去掉 `!"APPROVED".equals(status)` → **1 例红**：`draftReceiveIgnored`（`expected: <1> but was: <2>`，草稿入库的 99 元进了提示与均价）。

**回归**：`PurchasePriceAgreementTest` 14/14 绿；`PurchaseOrderService` 的改动只碰「价可空 + 写三列」，既有采购链路（下单/转单/入库）行为不变，`e2e/m136` 从页面侧再验一遍。

**回归（防带坏既有）**：`PurchaseOrderTest`、`PurchaseReceiveTest`、`PurchaseQuotationTest`、`PurchaseRequisitionTest`、`PurchaseReturnTest`、`OpenApiPurchaseTest`（若存在）与 `PurchasePriceAgreementTest` 批量跑。

## 6 真机验收判据（18080 + 15432）

1. 造供应商 `M136V-S1`、物料 `M136V-M1`（`purchase_price=15`）+ 协议（价 12、`valid_from=2027-01-01`）
2. `/purchase/price-agreements/quote?supplierId&materialId&date=2027-01-01` → `price 12 / AGREEMENT`
3. 换供应商 → 回落 `MATERIAL 15`；换到无参考进价的物料 → `NONE 0`
4. 页面下单：选供应商 + 物料 → 单价自动 12、来源 tag「协议价」、下方「最近成交」提示；改成 20 → 保存后 `price_source=MANUAL`、`agreement_price=12`
5. 再造一条区间重叠的协议 → 保存被拒，文案点名冲突区间
6. 停用该协议 → 取价回落 `MATERIAL`；重建同起点 → 被 30002 拦（应用层先于唯一索引）
7. 造两张 APPROVED 采购入库单 → 下单页「最近成交」显示两笔且倒序
8. 清理：删协议、单据（先删行再删头）、入库单与其流水/凭证、客户物料；`SELECT count(*)` 与验收前一致

**实测记录（2027-01-01，18080 + `yichen-postgres`，用真机供应商 `SUP-001` / 物料 `MAT-001`（参考进价 3.2））**
- ① 建协议 `2.5` 元 / `valid_from=2027-01-01` → `code=0`；`quote?date=2027-01-05` → `2.5 / AGREEMENT`，`materialPrice 3.2`
- ② 再建 `2027-06-01 ~ 2027-12-31` 的 `2.8` → `30002`「已有一条生效区间重叠的协议（2027-01-01 ~ 不限，状态 ENABLED）」
- ③ 下单不传价（数量 10）→ `PO20270101-001` 合计 25；`purchase_order_item` 落 `2.5000 / AGREEMENT / agreement_price 2.5000`
- ④ 下单手填 3.1（数量 5）→ `price_source=MANUAL`、`price 3.1`、`agreement_price 2.5000`
- ⑤ 停用协议 → `quote` 回落 `MATERIAL 3.2`；同起点重建 → `30002` 且点名「状态 DISABLED」；`status=FOO` → `10001`
- ⑥ 最近成交不用另造：真机已有两笔 APPROVED 入库（`2026-12-17 9.0 / 2026-12-16 0.5`），`lastDeals` 倒序、`avg90d=4.75`（加权）
- ⑦ 清理：2 张草稿单 + 1 条协议 → `pur_price_agreement` 与 `M136V-%` 订单均回 0，与验收前一致
- 真机注意：`purchase_order_item` 三列已在 V103 建好，实体加字段前后都能启动（列存在、实体缺字段只会不写）；直插业务数据仍须 `tenant_id=1`

## 7 风险

| 风险 | 应对 |
|------|------|
| 采购价含税/不含税口径混淆 | 本期只存不含税单价（与全线一致），字段名与页面标签都写「不含税单价」 |
| 「最近成交价」被当成默认价乱填 | D7 明确只提示；e2e 断言「单价仍取协议价/参考进价」 |
| 协议表与报价单语义混淆 | 页面顶部 alert 写明「长期框架价，一次性询价请用采购报价单」 |
| 采购订单已有多处「转单」入口（请购转单、报价转单）会绕过取价 | 两条转单路径都显式带价（请购单行有价、报价单行有价），`saveItems` 只在 `price == null` 时取价，不覆盖 |

## 8 不做清单

- 数量阶梯价 / 供应商分级价 / 客户-供应商双维度价（D1/D13）
- 多币种、含税价、税额计算（单币种、不含税，税额在发票侧）
- 协议审批流（D11）
- 历史单据价格重算（D12）
- 框架协议「总量/金额上限」控制与超量告警
- 开放平台采购下单接口（D9）
- 供应商货号（`supplierItemCode`）映射 —— 单列为候选
