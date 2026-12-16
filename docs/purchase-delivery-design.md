# 采购交期与到货逾期提醒（M12-D）设计

> 现状：采购订单有「订单日期」，没有「预计到货日」。结果是谁也不知道哪张单该到了、哪批料已经超期——净需求算出要买，买完就断线，只能靠人记。这一刀把「买的东西什么时候到」变成系统里可查、可筛、可提醒的字段。

## 1. 对标与取舍

| 主流做法 | 说明 | 本项目取法 |
|---|---|---|
| SAP PO 交货日期 `EINDT` | **行级**字段（每个项目行各有交货日期），头表汇总最早日期 | 行级 `purchase_order_item.delivery_date` + 头级冗余 `purchase_order.delivery_date`（最早行，供列表筛选/排序） |
| 物料主数据采购提前期 | SAP 物料主数据 MRP2 视图的「计划交货时间」；用友/金蝶存货档案「采购提前期」 | 物料档案 `lead_time_days`（天），下单时据此推算交期 |
| 逾期到货报表 | SAP `ME2M/ME2L` 按交货日期选择；金蝶「采购订单执行情况表」 | 订单页「到货状态」筛选 + `GET /purchase/orders/delivery-alerts` 接口（工作台卡片后续复用） |

不做：批次级交期、供应商确认（ASN/送货通知）、发运计划、提前期按供应商差异化（SAP 有按供应商-物料的采购信息记录提前期，属于后续）。

## 2. 数据变更（Flyway V24）

| 表 | 列 | 说明 |
|---|---|---|
| `base_material` | `lead_time_days INT DEFAULT 0` | 采购提前期（天）；0 = 未维护，交期不自动推算 |
| `purchase_order_item` | `delivery_date DATE` | 行级预计到货日（SAP `EINDT`） |
| `purchase_order` | `delivery_date DATE` | 头级冗余：取明细最早交期，列表筛选/排序用 |

## 3. 交期怎么来

建单/改单时，逐行：

1. 请求里填了 `deliveryDate` → 用它；
2. 没填，且物料 `lead_time_days > 0` → `订单日期 + lead_time_days`；
3. 都没有 → 留空（无交期的单不参与逾期统计，也不造假数据）。

头 `delivery_date` = 明细里最早的非空交期（都空则 null）。改单时重算。

`PurchaseOrderRequest.Item` 增加 `deliveryDate`，`PurchaseOrderRequest` 不加头级交期——交期本质是行级承诺，头级只做冗余。

## 4. 逾期口径

只有**已审批且未收货完结**的单才算「该到了」：

| 状态 | 判定 |
|---|---|
| `OVERDUE` 逾期未到 | 头 `status = APPROVED` 且 `delivery_date < 今天` 且存在行 `received_qty < quantity` |
| `DUE_SOON` 即将到期 | 头 `status = APPROVED` 且 `delivery_date` 在今天 ~ 今天+N 天（默认 7）且存在未收完行 |

- 草稿/待审批/已驳回/已关闭不算：还没形成采购承诺，或已经不打算要了；
- 全部收完的多行单不算：交期再早也不是问题；
- 逾期天数字段 `overdueDays` 由后端算（今天 − 交期），前端不重复算。

## 5. 接口

1. `GET /api/v1/purchase/orders?deliveryStatus=OVERDUE|DUE_SOON`（权限同列表 `purchase:order`）
   列表行补充两个展示字段（`@TableField(exist=false)`）：`overdueDays`（仅逾期为正数）与 `openQty`（未收数量合计）。
2. `GET /api/v1/purchase/orders/delivery-alerts?days=7`（`purchase:order`）
   返回行级提醒列表 `DeliveryAlertView`：`orderId / orderNo / supplierName / deliveryDate / alertStatus / daysDiff / materialId / materialCode / materialName / quantity / receivedQty / openQty`，按交期升序。工作台卡片与将来的「催货清单」都吃这一个接口。

## 6. 前端

- 物料表单：加「采购提前期（天）」数字字段；
- 采购订单列表：筛选加「到货状态」（逾期未到 / 7 日内到期）；列表加「交期」列，逾期行显示红色「逾期 N 天」，未逾期显示日期；「未收数量」进详情；
- 建单/改单明细行：加「交期」日期选择（可空，占位提示「留空按提前期推算」）；
- 详情抽屉明细表：加「交期」「未收」两列。

## 7. 测试（新增 `PurchaseDeliveryTest` 3 例；ERP 58 → 61）

| 用例 | 断言 |
|---|---|
| 交期回填 | 物料提前期 5 + 订单日 2026-12-16 → 行与头 `delivery_date = 2026-12-21`；显式传 2026-12-18 时以显式为准；头取最早 |
| 逾期筛选 | 交期昨天的 APPROVED 单未收 → `deliveryStatus=OVERDUE` 命中且 `overdueDays=1`；行收满后不再命中；交期 3 天后的单进 `DUE_SOON` |
| 提醒接口 | `delivery-alerts?days=7` 返回逾期行与未收数量 `openQty`，不返回已收满行和 DRAFT 单 |

## 8. 验收

1. 真机：给 MAT-002 设提前期 7 → 建单见交期自动算出；改一张已审批单交期为昨天 → 列表「逾期未到」筛出、行显示逾期天数；
2. `delivery-alerts` 回真实行数据；
3. 浏览器：筛选项、列、行标签、0 pageerror；
4. 文档：本文件、`AGENTS.md`、`README.md`、`docs/progress-log.md`。

## 9. 不做

- 不做供应商确认/ASN/送货通知单；
- 不做按供应商的差异提前期（等采购信息记录）；
- 不做逾期自动催货邮件/消息（工作台卡片先让人看见，通知渠道后续接）；
- 不改 MES 侧（净需求仍只看结存与在途，不按交期分段）。
