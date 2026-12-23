package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.dto.SalesReturnableLineView;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesReturnService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M44 销售退货单（见 docs/sales-return-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 必须引用原出库行；售价服务端强制取原出库单价（前端传了也覆盖）；</li>
 *   <li>② 可退量 = 出库数量 − 已退数量，建单与审核各校验一次（先审先得）；</li>
 *   <li>③ <b>不回减</b>订单行 delivered_qty（承诺达成率与 MRP 的真值），改为出库校验认 returned_qty，退回的货可补发；</li>
 *   <li>④ 冲减原出库单那一行应收，可冲减 = 金额 − 已核销 − 已开票；</li>
 *   <li>⑤ 库存按原出库行的实际成本回冲（不是当前结存均价）；</li>
 *   <li>⑤-a 跨批出库的退货按原流水批次比例摊回，不造「拼接批次」；</li>
 *   <li>⑥ 凭证四行：借 1405 / 贷 6401（成本）+ 借 6001 / 贷 1122（收入），两组各自平衡；</li>
 *   <li>⑦ SALE_RET 已进 BOOKED_TRANS_TYPES；</li>
 *   <li>⑧ 库存、应收、凭证、已退量四者同事务，关账 30004 整单回滚。</li>
 * </ul>
 */
class SalesReturnTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884101L;
    private static final Long OTHER_CUSTOMER = 884102L;
    private static final Long MATERIAL = 884103L;
    private static final Long WAREHOUSE = 884104L;
    private static final Long OTHER_WAREHOUSE = 884105L;

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesReturnService returnService;
    @Autowired private ArapService arapService;
    @Autowired private FinPeriodService periodService;
    @Autowired private InventoryService inventoryService;

    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L, "sales:return");
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- 主链路 ----------------

    @Test
    @DisplayName("全链路：出库 10 退 3 → 库存 93、应收 70、已退 3、订单已发仍 10、凭证四行（成本 15 / 收入 30）")
    void fullChainReturn() {
        stock("5");
        Fixture f = fixture("10", "10");   // 售价 10，出库成本 5

        assertDecimal("100", receivableAmount(f.receivableId), "出库生成应收 100");

        var ret = ret(f, "3");
        returnService.approve(ret.getId());

        var done = returnService.detail(ret.getId()).getOrder();
        assertEquals("APPROVED", done.getStatus());
        assertDecimal("3", done.getTotalQty(), "退货数量");
        assertDecimal("30", done.getTotalAmount(), "退货金额 = 3 × 10（售价）");
        assertDecimal("15", done.getTotalCost(), "退货成本 = 3 × 5（原出库成本）");

        assertDecimal("93", stockQty(), "库存 100 − 10 + 3");
        assertDecimal("3", deliveryReturnedQty(f.deliveryItemId), "出库行已退数量累加");
        assertDecimal("10", orderDeliveredQty(f.orderItemId), "订单行已发数量不减（承诺达成率真值）");
        assertDecimal("70", receivableAmount(f.receivableId), "应收冲减到 70，不生成负向应收");

        Map<String, Object> voucher = oneVoucher("SALES_RETURN");
        assertEquals(ret.getDocNo(), voucher.get("biz_no"), "凭证 biz_no 用退货单号");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "15.0000",        // 借 库存商品
                        "6401", "-15.0000",       // 贷 主营业务成本
                        "6001", "30.0000",        // 借 主营业务收入
                        "1122", "-30.0000"));     // 贷 应收账款
    }

    @Test
    @DisplayName("退货单价只能来自出库行：订单改价后再退，仍按原出库价算金额（口径①）")
    void priceAlwaysInheritedFromDeliveryLine() {
        stock("5");
        Fixture f = fixture("10", "10");
        jdbc.update("UPDATE sales_delivery_item SET price = 12, amount = 120 WHERE id = ?", f.deliveryItemId);

        var ret = ret(f, "5");
        returnService.approve(ret.getId());

        var done = returnService.detail(ret.getId()).getOrder();
        assertDecimal("60", done.getTotalAmount(), "服务端取出库行当前单价 12 × 5；前端不参与定价");
        assertDecimal("95", stockQty(), "库存 100 − 10 + 5");
    }

    @Test
    @DisplayName("跨批出库的退货按原批比例摊回：不造拼接批次，两批各回一部分（口径⑤-a）")
    void restoreSpreadsAcrossOriginalBatches() {
        // 改备两个批次：M44-A 30@5、M44-B 70@6
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        inventoryService.increase(MATERIAL, WAREHOUSE, "M44-A", new BigDecimal("30"), new BigDecimal("5"),
                "PUR_IN", "M44-TEST", 1L, "M44-INIT-A");
        inventoryService.increase(MATERIAL, WAREHOUSE, "M44-B", new BigDecimal("70"), new BigDecimal("6"),
                "PUR_IN", "M44-TEST", 1L, "M44-INIT-B");

        // 订单 50：出库不指定批次 → FIFO 扣 A 30 + B 20（成本 150 + 120 = 270）
        Fixture f = fixture("50", "10");

        var ret = ret(f, "20");
        returnService.approve(ret.getId());

        assertDecimal("12", batchQty("M44-A"), "A 批：30 全出后按 20/50 比例回 12");
        assertDecimal("58", batchQty("M44-B"), "B 批：70 − 20 + 8");
        assertDecimal("70", stockQty(), "总库存 100 − 50 + 20");
        assertEquals(0, countRows("SELECT COUNT(*) FROM inv_stock WHERE material_id = ? AND batch_no LIKE '%,%'",
                MATERIAL), "绝不能造出「拼接批次号」的假批次");

        // 成本 270 × 20/50 = 108（A 12×5 + B 8×6 = 60 + 48）
        var done = returnService.detail(ret.getId()).getOrder();
        assertDecimal("108", done.getTotalCost(), "按原批成本回冲 108");
        assertDecimal("108", saleRetTransactionCost(), "SALE_RET 流水金额合计与行成本一致");
    }

    // ---------------- 守卫 ----------------

    @Test
    @DisplayName("超可退被拒：退 11 > 10，报错点名可退数量，且不落半张单（口径②）")
    void rejectOverReturnable() {
        stock("5");
        Fixture f = fixture("10", "10");

        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "11"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("可退 10"), e.getMessage());
        assertEquals(0, countRows("SELECT COUNT(*) FROM sales_return WHERE deleted = FALSE"), "整单回滚，不留草稿");
    }

    @Test
    @DisplayName("两次退货累计不能超：先退 6，再退 5 被拒（可退只剩 4）")
    void secondReturnRespectsRemaining() {
        stock("5");
        Fixture f = fixture("10", "10");
        var first = ret(f, "6");
        returnService.approve(first.getId());

        List<SalesReturnableLineView> lines = returnService.returnableLines(f.deliveryId, null);
        assertEquals(1, lines.size(), "仍有一条可退行");
        assertDecimal("4", lines.get(0).getReturnableQty(), "可退 4");

        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "5"));
        assertTrue(e.getMessage().contains("可退 4"), e.getMessage());
    }

    @Test
    @DisplayName("同一张单重复出现同一条出库行被拒（应合并数量）")
    void duplicateDeliveryItemRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        SalesReturnCreateRequest req = request(f.deliveryId, "3");
        req.getItems().get(0).setDeliveryItemId(f.deliveryItemId);
        SalesReturnCreateRequest.Item second = new SalesReturnCreateRequest.Item();
        second.setDeliveryItemId(f.deliveryItemId);
        second.setQuantity(new BigDecimal("2"));
        req.getItems().add(second);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("不能重复出现同一条出库行"), e.getMessage());
    }

    @Test
    @DisplayName("跨客户退货被拒：出库单不属于该客户，必须按客户拆单（口径①）")
    void crossCustomerRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        SalesReturnCreateRequest req = request(f.deliveryId, "3");
        req.getItems().get(0).setDeliveryItemId(f.deliveryItemId);
        req.setCustomerId(OTHER_CUSTOMER);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("不属于该客户"), e.getMessage());
    }

    @Test
    @DisplayName("仓库与来源出库单不一致被拒：跨仓请先调拨回原仓")
    void warehouseMismatchRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        SalesReturnCreateRequest req = request(f.deliveryId, "3");
        req.getItems().get(0).setDeliveryItemId(f.deliveryItemId);
        req.setWarehouseId(OTHER_WAREHOUSE);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("出库仓与退回仓不一致"), e.getMessage());
    }

    @Test
    @DisplayName("未审核的出库单不能退货（还没扣库存，退它没意义）")
    void draftDeliveryRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        jdbc.update("UPDATE sales_delivery SET status = 'DRAFT' WHERE id = ?", f.deliveryId);

        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "3"));
        assertTrue(e.getMessage().contains("只能对已审核的销售出库单退货"), e.getMessage());
    }

    @Test
    @DisplayName("应收已全额核销：可冲减 0，报 30002 并点名已核销金额（口径④）")
    void settledReceivableRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        arapService.settle("RECEIVE", f.receivableId, settle("100"));

        var ret = ret(f, "3");
        BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已核销 100"), e.getMessage());
        assertTrue(e.getMessage().contains("可冲减金额只剩 0"), e.getMessage());

        // 整单回滚：库存、流水、已退数量、凭证都没动
        assertDecimal("90", stockQty(), "库存未回增");
        assertDecimal("0", deliveryReturnedQty(f.deliveryItemId), "已退数量仍 0");
        assertEquals(0, countVouchers(), "未出凭证");
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT status FROM sales_return WHERE id = ?", String.class, ret.getId()), "单仍草稿");
    }

    @Test
    @DisplayName("应收已开票：可冲减 = 金额 − 已开票，超了报 30002（提示先红冲发票）")
    void invoicedReceivableRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        // 开票金额由发票服务累加；守卫读的就是这一列
        jdbc.update("UPDATE fin_receivable SET invoiced_amount = 80 WHERE id = ?", f.receivableId);

        var ret = ret(f, "3");   // 需冲 30，但可冲减只剩 20
        BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已开票 80"), e.getMessage());
        assertDecimal("90", stockQty(), "库存未回增");
    }

    @Test
    @DisplayName("回冲按原出库成本，不按当前结存均价（口径⑤）")
    void stockReturnedAtOriginalCost() {
        stock("5");
        Fixture f = fixture("10", "10");
        // 出库后结存价被重估成 8（模拟期间成本变动），退货仍必须按原出库成本 5 回入
        jdbc.update("UPDATE inv_stock SET cost_price = 8 WHERE material_id = ? AND warehouse_id = ?",
                MATERIAL, WAREHOUSE);

        var ret = ret(f, "10");
        returnService.approve(ret.getId());

        // 结存 90 × 8 + 回入 10 × 5 = 770 → 均价 7.7
        assertDecimal("7.7", stockCostPrice(), "回入按原成本 5，均价 (90×8 + 10×5) / 100 = 7.7");
        assertDecimal("50", saleRetTransactionCost(), "SALE_RET 流水按原成本 10 × 5 = 50");
        assertDecimal("100", stockQty(), "库存回到 100");
    }

    @Test
    @DisplayName("期间已关账：报 30004，库存/应收/凭证/已退量全回滚，单仍草稿（口径⑧）")
    void closedPeriodRollsBack() {
        stock("5");
        Fixture f = fixture("10", "10");
        var ret = ret(f, "3");
        String period = LocalDate.now().toString().substring(0, 7);
        // M58 起关账前跑检查清单：退货单仍是草稿，属真实例外，按放行口径关账
        periodService.close(period, "销售退货测试关账", true, "退货测试造数，单据本就停在草稿");
        try {
            BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
            assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
            assertDecimal("90", stockQty(), "库存未回增");
            assertDecimal("100", receivableAmount(f.receivableId), "应收未冲减");
            assertDecimal("0", deliveryReturnedQty(f.deliveryItemId), "已退数量仍 0");
            assertEquals(0, countVouchers());
            assertEquals("DRAFT", jdbc.queryForObject(
                    "SELECT status FROM sales_return WHERE id = ?", String.class, ret.getId()));
        } finally {
            periodService.reopen(period, "测试还原");
        }
    }

    @Test
    @DisplayName("金额 0：库存照回、不出凭证、不冲应收（口径⑥ 的反面）")
    void zeroRevenueSkipsVoucher() {
        // 0 价且 0 成本：出库既不确认收入也不结转成本 → 没有应收行
        stock("0");
        Fixture f = fixture("10", "0");
        assertNull(f.receivableId, "0 金额出库不生成应收");

        var ret = ret(f, "10");
        returnService.approve(ret.getId());

        assertDecimal("100", stockQty(), "库存照回");
        assertDecimal("10", deliveryReturnedQty(f.deliveryItemId), "已退数量仍要累加");
        assertEquals(0, countVouchers(), "0 收入 0 成本不记账");
    }

    // ---------------- 删除与后续业务 ----------------

    @Test
    @DisplayName("删除守卫：草稿可删；已审核只能作废或反向出库")
    void deleteOnlyDraftOrRejected() {
        stock("5");
        Fixture f = fixture("10", "10");
        var draft = ret(f, "2");
        returnService.deleteReturn(draft.getId());
        assertEquals(0, countRows("SELECT COUNT(*) FROM sales_return WHERE deleted = FALSE"), "草稿删除成功");
        assertEquals(0, countRows("SELECT COUNT(*) FROM sales_return_item WHERE deleted = FALSE"), "明细一并删除");

        var approved = ret(f, "2");
        returnService.approve(approved.getId());
        BusinessException e = assertThrows(BusinessException.class,
                () -> returnService.deleteReturn(approved.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已审核的退货请做作废或反向出库"), e.getMessage());

        // 作废不回滚已发生的库存/应收（坑 18）：出库 10 后回增的 2 件仍留着
        returnService.close(approved.getId());
        assertEquals("CLOSED", returnService.detail(approved.getId()).getOrder().getStatus());
        assertDecimal("92", stockQty(), "作废不回滚库存（100 − 10 + 2）");
    }

    @Test
    @DisplayName("退货后可以补发：delivered_qty 不减，出库校验认已退数量（口径③）")
    void deliveredQtyNotReducedButCanReship() {
        stock("5");
        Fixture f = fixture("10", "10");
        var ret = ret(f, "4");
        returnService.approve(ret.getId());

        assertDecimal("10", orderDeliveredQty(f.orderItemId), "已发数量不因退货而回减");
        assertDecimal("94", stockQty(), "库存 100 − 10 + 4");

        // 再出 4 件：可发 = 10 − 10 + 4 = 4，不该被超发校验拦住
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(f.orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item line = new DeliveryRequest.Item();
        line.setOrderItemId(f.orderItemId);
        line.setQuantity(new BigDecimal("4"));
        req.setItems(List.of(line));
        SalesDelivery again = deliveryService.create(req);
        deliveryService.approve(again.getId());

        assertDecimal("14", orderDeliveredQty(f.orderItemId), "补发后已发 14");
        assertDecimal("90", stockQty(), "库存回到 90");

        // 再出 1 件就该被拦（可发 = 10 − 14 + 4 = 0）
        DeliveryRequest over = new DeliveryRequest();
        over.setOrderId(f.orderId);
        over.setWarehouseId(WAREHOUSE);
        over.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item overLine = new DeliveryRequest.Item();
        overLine.setOrderItemId(f.orderItemId);
        overLine.setQuantity(BigDecimal.ONE);
        over.setItems(List.of(overLine));
        BusinessException e = assertThrows(BusinessException.class, () -> deliveryService.create(over));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("可发 0"), e.getMessage());
    }

    @Test
    @DisplayName("未提交的单不能驳回：DRAFT 驳回报 30002")
    void rejectOnDraftNotAllowed() {
        stock("5");
        Fixture f = fixture("10", "10");
        var ret = ret(f, "2");
        BusinessException e = assertThrows(BusinessException.class,
                () -> returnService.reject(ret.getId(), "不合格"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    // ---------------- helpers ----------------

    private record Fixture(Long orderId, Long orderItemId, Long deliveryId, Long deliveryItemId,
                           Long receivableId) {}

    /** 备料：默认批次 100 件 @price（每个用例自己决定成本，出库行成本就是它） */
    private void stock(String price) {
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("100"), new BigDecimal(price),
                "PUR_IN", "M44-TEST", 1L, "M44-INIT");
    }

    /**
     * 造一条已审核的「销售订单 → 出库单」链路，退货用例都挂在它上面。
     *
     * @param orderQty 订单数量（= 本次出库数量）
     * @param price    售价
     */
    private Fixture fixture(String orderQty, String price) {
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(orderQty));
        item.setPrice(new BigDecimal(price));
        orderReq.setItems(List.of(item));
        SalesOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                Long.class, order.getId());

        DeliveryRequest deliveryReq = new DeliveryRequest();
        deliveryReq.setOrderId(order.getId());
        deliveryReq.setWarehouseId(WAREHOUSE);
        deliveryReq.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item line = new DeliveryRequest.Item();
        line.setOrderItemId(orderItemId);
        line.setQuantity(new BigDecimal(orderQty));
        deliveryReq.setItems(List.of(line));
        SalesDelivery delivery = deliveryService.create(deliveryReq);
        deliveryService.approve(delivery.getId());

        Long deliveryItemId = jdbc.queryForObject(
                "SELECT id FROM sales_delivery_item WHERE delivery_id = ? ORDER BY id LIMIT 1",
                Long.class, delivery.getId());
        Long receivableId = jdbc.query(
                "SELECT id FROM fin_receivable WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ? ORDER BY id LIMIT 1",
                rs -> rs.next() ? rs.getLong(1) : null, delivery.getId());
        return new Fixture(order.getId(), orderItemId, delivery.getId(), deliveryItemId, receivableId);
    }

    private com.yichen.sales.entity.SalesReturn ret(Fixture f, String qty) {
        SalesReturnCreateRequest req = request(f.deliveryId, qty);
        req.getItems().get(0).setDeliveryItemId(f.deliveryItemId);
        return returnService.create(req);
    }

    private SalesReturnCreateRequest request(Long deliveryId, String qty) {
        SalesReturnCreateRequest req = new SalesReturnCreateRequest();
        req.setDeliveryId(deliveryId);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        SalesReturnCreateRequest.Item item = new SalesReturnCreateRequest.Item();
        item.setQuantity(new BigDecimal(qty));
        req.getItems().add(item);
        return req;
    }

    private SettleRequest settle(String amount) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setSettleDate(LocalDate.now());
        req.setMethod("BANK");
        return req;
    }

    private BigDecimal stockQty() {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ?",
                BigDecimal.class, MATERIAL);
    }

    private BigDecimal batchQty(String batchNo) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND batch_no = ?",
                BigDecimal.class, MATERIAL, batchNo);
    }

    private BigDecimal stockCostPrice() {
        return jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ? AND batch_no = 'DEFAULT'",
                BigDecimal.class, MATERIAL, WAREHOUSE);
    }

    /** SALE_RET 流水写进来的成本金额合计（正数） */
    private BigDecimal saleRetTransactionCost() {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_amount), 0) FROM inv_transaction "
                        + "WHERE material_id = ? AND trans_type = 'SALE_RET' AND deleted = FALSE",
                BigDecimal.class, MATERIAL);
    }

    private BigDecimal deliveryReturnedQty(Long deliveryItemId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(returned_qty, 0) FROM sales_delivery_item WHERE id = ?",
                BigDecimal.class, deliveryItemId);
    }

    private BigDecimal orderDeliveredQty(Long orderItemId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(delivered_qty, 0) FROM sales_order_item WHERE id = ?",
                BigDecimal.class, orderItemId);
    }

    private BigDecimal receivableAmount(Long receivableId) {
        return jdbc.queryForObject("SELECT amount FROM fin_receivable WHERE id = ?",
                BigDecimal.class, receivableId);
    }

    private int countVouchers() {
        return countRows("SELECT COUNT(*) FROM fin_voucher WHERE biz_type = 'SALES_RETURN' AND deleted = FALSE");
    }

    private int countRows(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private Map<String, Object> oneVoucher(String bizType) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, biz_id, biz_no, biz_type FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
                bizType);
        assertEquals(1, rows.size(), bizType + " 应恰好一张凭证");
        return rows.get(0);
    }

    /** 断言分录：key 是科目 code，value 是「带符号净额」（借正贷负） */
    private void assertLines(long voucherId, Map<String, String> expected) {
        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line WHERE voucher_id = ?",
                voucherId);
        assertEquals(expected.size(), lines.size(), "分录条数");
        for (Map<String, Object> line : lines) {
            String code = (String) line.get("subject_code");
            BigDecimal signed = ((BigDecimal) line.get("debit_amount"))
                    .subtract((BigDecimal) line.get("credit_amount"));
            String want = expected.get(code);
            assertNotNull(want, "出现意外科目 " + code);
            assertEquals(0, new BigDecimal(want).compareTo(signed), "科目 " + code + " 净额应为 " + want);
        }
    }

    private void assertDecimal(String want, BigDecimal actual, String message) {
        assertNotNull(actual, message + "：取不到值");
        assertEquals(0, new BigDecimal(want).compareTo(actual),
                message + "（期望 " + want + "，实际 " + actual.toPlainString() + "）");
    }

    /** 服务里用 currentUserId() 记审核人，测试必须挂上身份 */
    private void as(Long userId, String permission) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority(permission))));
    }

    private void seedBaseData() {
        customer(CUSTOMER, "SR-RET-CUS", "销售退货测试客户");
        customer(OTHER_CUSTOMER, "SR-RET-CUS2", "销售退货另一客户");
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("SR-RET-MAT");
            material.setName("销售退货测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        warehouse(WAREHOUSE, "SR-RET-WH", "销售退货测试仓");
        warehouse(OTHER_WAREHOUSE, "SR-RET-WH2", "销售退货测试仓二");
    }

    private void customer(Long id, String code, String name) {
        if (customerMapper.selectById(id) != null) {
            return;
        }
        BaseCustomer customer = new BaseCustomer();
        customer.setId(id);
        customer.setCode(code);
        customer.setName(name);
        customer.setStatus("ENABLED");
        customer.setDeleted(false);
        customerMapper.insert(customer);
    }

    private void warehouse(Long id, String code, String name) {
        if (warehouseMapper.selectById(id) != null) {
            return;
        }
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(id);
        warehouse.setCode(code);
        warehouse.setName(name);
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
