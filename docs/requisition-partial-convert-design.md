# M12-F 请购单部分转单（行级已转数量）

> 状态：设计已定，待开发 | 迁移：V25 | 影响：ERP（后端 + 前端），MES 仅只读字段增强

## 1. 为什么要做

现在的转单是**整单全量**：`convert` / `convertAuto` 都直接把 `pur_requisition_item.quantity` 全塞进 PO。
现实里「请购 100、先买 30」是常态（分批交期、资金分批、试产先小批量），当前只能：

- 整单转 100，再让采购把 PO 数量手工改成 30 —— PR 说买了 100，系统里没有任何地方记「其实只下了 30」；
- 或者把请购单拆成两张重开 —— 原始需求被打散，MES 按批次号回查就断了。

两者都会让「请购 → 已下采购 → 已入库」这条链在系统里失真。

## 2. 对标

| 系统 | 对应机制 | 本项目的取舍 |
|------|----------|--------------|
| SAP MM | 采购申请行有「已分配数量」，ME57/ME59N 可把申请行的**部分数量**分配给多张 PO，行未转满时申请仍开放 | **照此实现**：行级 `converted_qty`，未转满保持 APPROVED 可继续转 |
| Oracle EBS | Requisition 行 `quantity` 与 `quantity-delivered`、自动创建 PO 支持部分数量 | 同上一行，只留已转量，不做 delivered 冗余 |
| 用友 U8 / 金蝶 K3 | 请购单「部分转采购订单」，剩余量可再次转 | 一致 |
| Odoo | 无原生部分转（RFQ 手工改量），靠 `purchase.order.line` 独立 | 不采用：会丢请购与采购的数量勾稽 |

不做：按交期分批拆行（SAP 的 delivery schedule line）、行级取消剩余量（用 `close` 整单收口即可）。

## 3. 数据模型

`V25__requisition_converted_qty.sql`

```sql
ALTER TABLE pur_requisition_item ADD COLUMN converted_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
```

- 与金额同精度（`DECIMAL(18,4)`），数量同样禁止 double。
- 老数据默认 0：已 `CONVERTED` 的老单会显示「已转 0 / 请购 N」，与事实不符。迁移里补一句回填：

```sql
UPDATE pur_requisition_item i SET converted_qty = i.quantity
WHERE EXISTS (SELECT 1 FROM pur_requisition r
              WHERE r.id = i.requisition_id AND r.status IN ('CONVERTED','CLOSED') AND r.converted_order_id IS NOT NULL);
```

（`CLOSED` 只回填已转过的单，靠 `converted_order_id IS NOT NULL` 区分「转过后关闭」和「审批后直接作废」。）

- 测试 `schema.sql` 同步加列。

## 4. 后端行为

### 4.1 剩余量口径

```
remainingQty = quantity - convertedQty（convertedQty 为空按 0）
```

只有 `remainingQty > 0` 的行才可转。

### 4.2 接口

| 接口 | 变更 |
|------|------|
| `POST /purchase/requisitions/{id}/convert` | 仍支持 `?supplierId=`（不传行 = 全部剩余量，向后兼容）。新增可选 body `{supplierId, items:[{itemId, quantity}]}`，body 里的 `supplierId` 优先 |
| `POST /purchase/requisitions/{id}/convert-auto` | 新增可选 body `{items:[{itemId, quantity}]}`，不传 = 各供应商的全部剩余量 |

请求体：

```json
{ "supplierId": 123, "items": [ { "itemId": 456, "quantity": 30 } ] }
```

校验（不通过整单拒绝，不静默少买）：

- 行必须属于本单；同一 `itemId` 不能重复；
- `quantity > 0` 且 `<= remainingQty`（超量报「行 3 剩余 20，不允许转 30」）；
- 选中行全部已转满 → `没有可转的剩余数量（可能已全部转单）`（兜底：正常流转下全部转满即 `CONVERTED`，再转会先被状态机拦成「要求 APPROVED」）；
- `convert-auto` 仍要求每个被选行的物料都有默认供应商，缺则整体拒绝并点名物料编码。

### 4.3 状态机

| 情况 | 头状态 |
|------|--------|
| 转完后仍有行 `remaining > 0` | 保持 `APPROVED`（可继续转） |
| 全部行 `remaining = 0` | `CONVERTED` |

- `close` 放开范围不变（`SUBMITTED/APPROVED/CONVERTED`），部分转单后可以直接作废剩余量。
- 回链：`converted_order_id/no` 只记**首张**（兼容旧查询）；`converted_order_nos` 每次转单**追加去重**（不覆盖）；`convert_time` 更新为最近一次。

### 4.4 并发

行 `updateById` 带 `version` 乐观锁，同一行被两处同时转单时后者冲突报错，不会双倍转出。转单本身走 `@Transactional`，PO 建失败则已转量不落库。

### 4.5 开放平台回查

`RequisitionProgressView` 增两个字段（MES 可据此显示「还剩多少没下单」）：

- `convertedQty`：PR 行已转数量合计；
- `remainingQty`：`requestedQty - convertedQty`。

`receivedQty` 口径不变（关联 PO 同物料已入库量），部分转单时天然只统计已转出的部分。

## 5. 前端

`src/views/purchase/Requisition.vue`

1. 「转采购订单」弹窗改为**行级可编辑**：表格列 物料 / 请购 / 已转 / 剩余 / **本次转数量**（`el-input-number`，默认 = 剩余，最大 = 剩余，0 表示本次不转）；顶部选供应商；底部提示剩余量可下次再转。
2. 弹窗打开时取 `detail(id)` 拿行数据（列表接口没有行）。
3. 「按默认供应商转单」保持一键全转剩余；确认文案补一句「仅转剩余未转数量」。
4. 列表「转单」列继续展示 `convertedOrderNos`（多张单都看得见）；APPROVED 行表示「还可再转」。
5. 详情抽屉明细加「请购 / 已转 / 剩余」三列。

## 6. 测试（`PurchaseRequisitionTest` +4 ~ 5 例）

1. 部分转单：10 转 5 → PR 仍 APPROVED、行 `convertedQty=5`、PO 数量 5；再转 5 → PR CONVERTED、两张 PO。
2. 超量转单被拒（剩余 5 转 6），且行 `convertedQty` 不变、PO 未生成。
3. 非法行：不属于本单的 itemId 被拒。
4. `convertAuto` 部分转单：两物料两供应商各转一半 → 两张 PO、PR 仍 APPROVED；余额再自动转 → CONVERTED、共四张 PO。
5. 全部转满后再转 → 报错「没有可转的剩余数量」。
6. 迁移回填：手工造一张老 `CONVERTED` 单（converted_qty=0 不会出现在 H2 新建库）→ 跳过，改在真机验。

全量 `mvn -q clean package` 通过（61 → 65+）。

## 7. 真机验收

- `PR20261216-010`（APPROVED）转 30% → 列表仍 APPROVED、转单列出现单号、行 `convertedQty` 正确；余额再转 → CONVERTED、转单列两个单号（逗号串）。
- 开放平台 `status?docNos=` 返回 `convertedQty / remainingQty`。
- 浏览器：弹窗行级数量可改、超量被拦、转完状态流转、列表/详情列正确。

## 8. 不做

- 行级「取消剩余量」（整单 `close` 已能收口）；
- 请购量变更后与已转量的勾稽校验（`update` 只允许草稿/驳回，天然无已转量）；
- MES 页面展示 `remainingQty`（本轮只把字段放出来，页面下轮再接）。
