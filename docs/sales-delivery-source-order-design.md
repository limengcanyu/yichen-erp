# 销售出库单可回溯销售订单（M12-J）

## 1. 背景

M12-H / M12-I 把采购侧「请购单 → 采购订单 → 入库单」在三个列表页上打通了。销售侧是同一个问题、同一个形状：

- `sales_delivery.order_id` 从建表就有，审核时靠它把 `delivered_qty` 回写到 `sales_order_item`；
- 但 `GET /sales/deliveries` 的列表只显示出库单号/日期/客户/仓库/数量/状态，**看不出这批货是哪张销售订单出的**；
- 再往下一环（发票）反而是通的：`fin_invoice.source_no` 记了来源出库单号，发票列表「来源单据」列已经在显示。

所以缺口正好夹在中间：**销售订单 ←→ 出库单这一段看不到**，链条只剩两头。

## 2. 方案（与 M12-I 完全同构，零迁移）

### 2.1 后端

- `SalesDelivery` 加展示字段 `@TableField(exist = false) private String orderNo`。
- `SalesDeliveryService.page(pageNum, pageSize, keyword, status, orderNo)`：
  - 保留 4 参重载委托 5 参（不破坏调用方）；
  - `orderNo` 有值时两跳：先 `like` 查 `sales_order` 拿 id 集合，**命中为空直接返回空页**；
  - 分页后一次 `selectBatchIds` 批量回填 `orderNo`，不做 N+1。
- `detail(id)` 同样回填，详情抽屉能直接看到来源订单。
- 控制器加 `@RequestParam(required = false) String orderNo`。

### 2.2 前端（销售出库页）

- 工具栏加「来源销售订单」输入（宽 180，回车/清空即查）。
- 「出库单号」后加「销售订单」列（宽 150）：有值成链接跳 `/sales/orders?keyword=<单号>`，无值 `-`。
- 详情抽屉描述项补「销售订单」。

### 2.3 不做的事

- **不加冗余列**：理由与 M12-I 一致（1:1 关系 + `order_id` 已在）。
- **不改发票侧**：`source_no` 已有且页面已展示，无缺口。
- **不做一单多出库的合并展示**：一张销售订单分多批出库是正常业务，列表按出库单平铺即可，需要聚合时看销售订单详情的「已发/未发」。

## 3. 验收

1. `mvn -q clean package` 全绿：新增 `SalesTraceabilityTest`——建销售订单 → 审核 → 分批出库，断言列表/详情回填订单号、按订单号筛到、不存在单号返回空页。
2. 真机：真库现有出库单列表出现来源订单号；按某张销售订单筛只出它的出库单。
3. 浏览器：列存在、筛选生效、点来源跳销售订单页并筛到、0 pageerror。
