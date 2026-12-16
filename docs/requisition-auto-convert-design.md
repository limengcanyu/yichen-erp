# 请购单按默认供应商自动转采购订单（M12-C）设计

> 承接 M11～M12-B：MES 推来的请购单已经能一路看到「审批 → 转单 → 到货」，但**转单这一步还要人手选一次供应商**。系统单（`source_type=MES`）本来是机器决定要买什么，偏偏卡在一个人工动作上；一天推十张单，就点十次。

## 1. 对标与取舍

| 主流做法 | 说明 | 本项目取法 |
|---|---|---|
| SAP 货源清单 / 采购信息记录 + `ME59N` | 物料→供应商的优先级来源，后台批量把 PR 转 PO | 只做**物料默认供应商**一个字段（中小企业最常见的简化），不做货源清单优先级与配额 |
| Oracle 一揽子采购协议 | 按协议价与供应商自动建单 | 不做，价格仍取 PR 行价 → 物料采购价 |
| 用友/金蝶 | 存货档案「默认供应商」+ 请购单「生成采购订单」 | 同；转单按供应商**拆单** |

关键结论：**一张采购订单只能有一个供应商**，所以多物料请购必须按供应商拆成多张 PO——这也是 SAP `ME59N` 的实际行为，不能为了省事把不同供应商塞进一张单。

## 2. 数据变更（Flyway V23）

| 表 | 列 | 说明 |
|---|---|---|
| `base_material` | `default_supplier_id BIGINT` | 默认供应商；空表示未维护 |
| `pur_requisition` | `converted_order_nos VARCHAR(500)` | 拆单后的全部 PO 单号（逗号串）。`converted_order_id/no` 保留并记**首张**，兼容既有查询与旧数据 |

不回填历史数据：老 PR 的 `converted_order_nos` 为空，读取时回退到 `converted_order_no`。

## 3. 转单规则

`POST /api/v1/purchase/requisitions/{id}/convert-auto`（权限沿用 `purchase:requisition:convert`）

1. 状态必须是 `APPROVED`（与人工转单一致，未审批不许形成采购承诺）；
2. 逐行取物料的 `default_supplier_id`：
   - **任一行没有默认供应商 → 直接拒绝**，报错点名物料编码（"MAT-002 未维护默认供应商，请先维护或用「转采购订单」指定供应商"）。不静默跳过：少买比报错更难发现；
   - 供应商必须存在且启用，否则同样拒绝；
3. 按供应商分组（保持 PR 行顺序），每组调 `PurchaseOrderService.create` 生成一张 PO，行价仍按 `PR 行价 → 物料采购价 → 0`；
4. PR 置 `CONVERTED`，`converted_order_id/no` = 首张，`converted_order_nos` = 全部单号（逗号串），`convert_time` 记录；
5. 返回生成的 PO 列表，前端提示「已生成 N 张采购订单：PO…、PO…」。

幂等：PR 一旦 `CONVERTED` 再调用会因状态不是 `APPROVED` 被拒，不会重复建单。

## 4. 进度回查要跟着改（M12-A 遗留）

`requisitionProgress` 现在只按 `converted_order_id` 单张 PO 算，拆单后必须改成：

- 关联单号集合 = `converted_order_nos` 拆分（去空），为空时回退 `converted_order_no`；
- 按单号批量查 PO，入库量在**所有关联 PO** 上按物料聚合；
- 返回 `orderNo` = 全部单号（逗号串），`orderStatus` = 去重后的状态串（如 `APPROVED`）。

MES 页面本来就把 `orderNo` 当字符串显示、`receivedQty/requestedQty` 当数量显示，契约不变。

## 5. 前端

- 物料页：表单加「默认供应商」下拉（可清空），列表不展示（避免列过多，详情可见）；
- 请购单页：`APPROVED` 行在「转采购订单」旁加「按默认供应商转单」——二次确认写明「按物料默认供应商拆单，未维护默认供应商会拒绝」；成功后提示生成的单号；
- 人工「转采购订单」保持不动（指定单一供应商时仍走它，适合一次性采购）。

## 6. 测试（`PurchaseRequisitionTest` +3，共 14 例；ERP 55 → 58）

| 用例 | 断言 |
|---|---|
| 拆单 | A→供应商1、B→供应商2；生成 2 张 PO，各含对应物料；PR `CONVERTED`、`convertedOrderNos` 两个单号、首张 ID 正确 |
| 缺默认供应商 | 抛 10001 并点名物料编码；PR 仍 `APPROVED`；PO 数不变 |
| 进度聚合 | 两张 PO 分别回填部分收货 → `receivedQty` 为两者之和、`orderNo` 含两个单号 |

## 7. 验收

1. 真机：给 MAT-002 维护默认供应商 → 对一张 `APPROVED` PR 点「按默认供应商转单」→ 生成 PO 并回链；页面「采购订单」列显示单号；
2. MES「最近的推送」进度仍正确（单号串、入库量不丢）；
3. 浏览器：按钮、确认框、提示、状态变化、0 pageerror；
4. 文档：本文件、`AGENTS.md`、`README.md`、`docs/purchase-requisition-design.md` 补一节。

## 8. 不做

- 不做货源清单（多供应商优先级/配额/有效期）、不做一揽子协议价；
- 不做审批通过后**自动**触发转单（谁审批、谁决定要不要立刻下采购承诺，步调不同企业差别大；先给一键）；
- 不做请购行按行拆供应商（默认供应商是物料级，先够用）；
- 不改 MES 侧推送逻辑（PR 仍落 `SUBMITTED`，人工审批后再转单）。
