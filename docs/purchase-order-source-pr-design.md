# 采购订单记来源请购单（M12-H）

## 1. 背景

M12-C / M12-F 之后，一张请购单可以按供应商拆成多张采购订单，也可以只转一部分。回链信息只存在请购单这一侧（`pur_requisition.converted_order_nos`），采购订单不知道自己从哪来。

由此产生三个实际问题：

1. **采购员视角断链**：在采购订单列表看 `PO20261216-018`，不知道它是 `PR20261216-016` 转来的，谈价/催货要回请购单里翻。
2. **反向查询不可用**：想知道「这张请购单到现在买了什么、买的什么价」，只能在请购单详情里看单号串，再逐个打开订单。
3. **订单备注是字符串，不是数据**：现在靠 `由请购单 PRxxx 转入` 这句备注人肉识别，改文案就断，也没法筛选。

判断：采购订单必须有自己的来源字段。这是 SAP（`EBELN` 采 orders 带 `BANFN` 采购申请号）、用友/金蝶（采购订单带「来源单据」）的通行做法，字段成本极低。

## 2. 方案

### 2.1 表结构（V26）

```sql
ALTER TABLE purchase_order ADD COLUMN source_pr_id BIGINT;
ALTER TABLE purchase_order ADD COLUMN source_pr_no VARCHAR(32);
CREATE INDEX idx_purchase_order_source_pr ON purchase_order (tenant_id, source_pr_no);
```

**id + no 都存**：`no` 用于列表展示与筛选（不用 join），`id` 用于将来点进去直接跳详情（雪花 ID 不随单号规则变化）。

**历史数据回填**：老订单的来源只写在 remark 里，用 remark 精确匹配回填，一次性补齐：

```sql
UPDATE purchase_order po
SET source_pr_id = pr.id, source_pr_no = pr.doc_no
FROM pur_requisition pr
WHERE po.deleted = FALSE AND pr.deleted = FALSE
  AND po.source_pr_no IS NULL
  AND po.remark = '由请购单 ' || pr.doc_no || ' 转入';
```

**手工创建/开放平台创建的采购订单保持为空**——没有来源就是没有，不编造。

### 2.2 写入

`PurchaseOrderService` 新增重载：

```java
public PurchaseOrder create(PurchaseOrderRequest req)                 // 委托，来源为空
public PurchaseOrder create(PurchaseOrderRequest req, Long prId, String prNo)
```

来源**不放进 `PurchaseOrderRequest`**：该 DTO 直接映射创建接口的请求体，放进去等于允许调用方伪造来源。转单在服务内部组装，走重载。

`PurchaseRequisitionService.createOrder` 调用时传 `(requisition.getId(), requisition.getDocNo())`，拆单产生的每张 PO 都指向同一张请购单（这是正确的：一个采购需求被拆给多个供应商，来源是一个）。

### 2.3 查询

`GET /purchase/orders` 增 `sourcePrNo` 参数，`like` 匹配（和 `keyword` 一致，允许只输片段）；`page(...)` 签名同步加参。

有一点刻意不做的：**不按 `prId` 过滤**。单号唯一且人类可读，筛选只暴露单号，接口少一个参数、前端少一个字段。

### 2.4 前端（采购订单页）

- 工具栏加「来源请购单」输入框（宽 180，回车/清空即查），并入 `useListQuery` 的 `filters`，刷新后可保持。
- 表格在「供应商」后加「来源请购单」列（宽 150，`show-overflow-tooltip`）：有值渲染成链接色文本，点击跳 `/purchase/requisitions?keyword=<单号>`；无值显示 `-`（muted），手工单一眼可辨。
- 导出 CSV 同步加该列（放在供应商后，位置与页面一致）。

### 2.5 开放平台

暂不改。`/open/v1/purchase/requisitions/status` 已经能按 PR 单号给出关联 PO，MES 侧已有这条链；给 PO 读接口加来源字段没有实际调用方，先不加，避免对外契约无谓扩散。

## 3. 验收

1. `mvn -q clean package` 全绿（新增测试覆盖：转单后 PO 带来源、手工单来源为空、按来源筛选命中/不命中）。
2. 真机：`PR20261216-016` 转单生成的 `PO20261216-018` 列表显示来源 `PR20261216-016`；按 `PR20261216-016` 筛出该 PO；老订单（如 `PO20261216-002`）回填后仍为空（它是手工单），`PO20261216-010/011/012` 回填出 `PR20261216-013`。
3. 浏览器：筛选框输入来源单号只命中对应订单；点来源列跳转到请购单页且关键字带过去；0 pageerror。
