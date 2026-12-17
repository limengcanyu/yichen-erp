# 采购到开票追溯设计（M12-K-A）

## 1. 缺口

M12-H/I/J 把「请购 → 采购订单 → 入库 → 销售出库」的单据链路都接上了，但采购闭环的最后一环是断的：

- **发票页只显示 `sourceNo`**（= 应付/应收的业务单号，进项时是入库单号 `RK…`），采购员拿到一张发票要判断"这是哪张采购订单的"，得先查入库单再查订单，两步手工。
- **采购订单页看不到开票情况**。`fin_payable.invoiced_amount` 一直在累加（开票/作废都会维护），但只有应付页能看到；采购员盯 PO 时无法回答"这张单开票了没、开完了没"。

对标 SAP：采购订单的 **PO History（EKBE）** 一行行列出收货、发票校验（IR）凭证。本次只做 SME 需要的读侧视图，不做发票校验的三单匹配（那是独立的大组件）。

## 2. 链路事实（写代码前核对过）

```
purchase_order ──id──> purchase_receive.order_id
purchase_receive ──审核──> fin_payable (biz_type='PURCHASE_RECEIVE', biz_id=入库单id, biz_no=入库单号)
fin_payable ──id──> fin_invoice.target_id (invoice_type='INPUT')
fin_payable.invoiced_amount ← 开票累加 / 作废回退（已实现，且用 version 乐观锁防并发）
```

所以「发票 → 采购订单」是两跳：`target_id → payable.biz_id → receive.order_id`。「订单开票进度」也是两跳：`order.id → receive.id 集合 → payable.invoiced_amount 合计`。

## 3. 模块边界怎么处理

`purchase` 单向依赖 `finance`（既有事实：`PurchaseReceiveService` 审核时调 `FinanceService`/`ArapService` 生成凭证与应付），所以：

- **purchase 读 finance 数据**：直接注入 finance 的只读服务，合法。
- **finance 读 purchase 数据**：反向依赖不允许，用 SPI。接口放 `yichen-erp-common` 的 `com.yichen.common.spi`，purchase 提供实现，finance 用 `ObjectProvider` 可选注入（单独跑 finance 相关测试时缺失也不崩，退化为不带订单号）。

```java
public interface PurchaseOrderTrace {
    /** 入库单 id → 采购订单号（未关联订单的入库单不出现在结果里） */
    Map<Long, String> orderNoByReceiveIds(Collection<Long> receiveIds);
    /** 按采购订单号（模糊）→ 该订单所有入库单 id；查不到返回空集 */
    Set<Long> receiveIdsByOrderNo(String orderNo);
}
```

## 4. 后端改动

### 4.1 finance：发票列表回填与筛选

- `FinInvoice` 加展示字段 `@TableField(exist=false) purchaseOrderNo`。
- `InvoiceService.page` 加 6 参重载（原签名委托，传 null）：`page(..., String purchaseOrderNo)`。
  - 只有 `invoiceType=INPUT` 且传了 `purchaseOrderNo` 才走两跳：`trace.receiveIdsByOrderNo()` → 空则**返回空页**（不退化成不筛）；否则 `in(targetId, payableIdByReceiveIds)`。
  - 回填：本页 INPUT 发票的 `targetId` 一次 `selectBatchIds` 拿 payable，取 `biz_id`，再一次性 `orderNoByReceiveIds` 填 `purchaseOrderNo`。两次批量查询，无 N+1。

### 4.2 finance：只读金额汇总（给 purchase 用）

```java
@Service
public class InvoiceQueryService {
    /** 入库单 id → 该应付已开票金额（PURCHASE_RECEIVE），一次查询 */
    Map<Long, BigDecimal> invoicedAmountByReceiveIds(Collection<Long> receiveIds);
    /** 入库单 id → 应付金额合计（= 入库金额），一次查询 */
    Map<Long, BigDecimal> payableAmountByReceiveIds(Collection<Long> receiveIds);
}
```

### 4.3 purchase：订单开票进度

- `PurchaseOrder` 加展示字段：`receivedAmount`（已入库金额）、`invoicedAmount`（已开票金额）、`invoiceStatus`。
- 口径：
  | invoiceStatus | 条件 |
  |---|---|
  | `NOT_INVOICED` | 已入库金额 = 0 或 已开票 = 0（未开票） |
  | `PARTIAL` | 0 < 已开票 < 已入库 |
  | `INVOICED` | 已开票 ≥ 已入库 且 已入库 > 0 |
- 分母用**已入库金额**而不是订单总额：开票依据是应付（入库产生的），没收的货本来就不该开票。这样"部分收货 + 已全额开票"显示为 INVOICED，符合直觉。
- `page` 加 `invoiceStatus` 筛选：两跳（先按订单算状态集合，命中为空直接返回空页），与 M12-I/J 同构。
- `detail` 同样回填三个字段。

## 5. 前端

| 页面 | 改动 |
|---|---|
| 财务 · 发票 | 进项列表加「采购订单」列（点击跳 `/purchase/orders?keyword=`）；工具栏加「来源采购订单」输入（仅 `invoiceType=INPUT` 时显示）；详情抽屉补描述项；CSV 加列 |
| 采购 · 订单 | 加「已开票」列（金额 + 状态标签：未开票/部分开票/已开票）；工具栏加「开票状态」下拉；CSV 加两列 |

发票页的「已开票金额」和应付页的 `invoicedAmount` 是同一个数，不新增口径。

## 6. 测试（`PurchaseInvoiceTraceTest`）

1. 建 PO（2 行）→ 审核 → 全量入库审核 → 生成应付
2. 断言采购订单列表：`receivedAmount>0`、`invoicedAmount=0`、`invoiceStatus=NOT_INVOICED`
3. 建进项发票（部分金额）→ 开票 → 断言 PO 变 `PARTIAL`、`invoicedAmount` 等于发票金额
4. 发票列表：断言 `purchaseOrderNo` 回填正确；按订单号筛到 1 条；按不存在的订单号筛返回 0 条（空页，不是全量）
5. 再开一张补足金额 → PO 变 `INVOICED`
6. 作废第二张 → PO 回到 `PARTIAL`（额度回退链路已有，这里顺带覆盖）
7. 按 `invoiceStatus=PARTIAL` 筛选命中该订单；`invoiceStatus=INVOICED` 命中空

## 7. 不做（明确划界）

- **行级已开票数量**：需要给发票加明细行（现在发票只有总额），属于"发票校验 / 三单匹配"范畴，等真有大额分批开票需求再做。
- 三单匹配（PO 价 × 入库量 × 发票额 差异处理）、发票税额与价税分离：需税务集成一起做。
- 开票超期提醒、供应商对账单：独立组件。
