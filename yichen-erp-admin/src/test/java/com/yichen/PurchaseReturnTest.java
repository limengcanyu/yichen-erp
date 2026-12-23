package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.dto.ReturnableLineView;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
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
 * M43 采购退货单（见 docs/purchase-return-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>Q1 必须引用原入库行，不能凭空退货；</li>
 *   <li>Q2 价格与批次服务端强制继承入库行（前端传了也覆盖）；</li>
 *   <li>Q3 可退数量 = 入库数量 − 已退数量，建单与审核各校验一次（先审先得）；</li>
 *   <li>Q4 只对已审核入库单退货，且供应商/仓库必须与来源一致（跨供应商拆单、跨仓先调拨）；</li>
 *   <li>Q5 冲减原入库单那一行应付，不生成负向应付；可冲减 = 金额 − 已核销 − 已开票；</li>
 *   <li>Q6 订单行已收数量回减（下限 0），订单状态不动；</li>
 *   <li>Q7 库存按原入库单价减（PUR_RET），凭证 借 2202 / 贷 1405；</li>
 *   <li>Q8 金额 0 不记账；任何一步失败整单回滚；</li>
 *   <li>Q9 只有草稿/已驳回能删；已审核的退货走反向入库。</li>
 * </ul>
 */
class PurchaseReturnTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 883201L;
    private static final Long OTHER_SUPPLIER = 883202L;
    private static final Long MATERIAL = 883203L;
    private static final Long WAREHOUSE = 883204L;
    private static final Long OTHER_WAREHOUSE = 883205L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private PurchaseReturnService returnService;
    @Autowired private ArapService arapService;
    @Autowired private FinPeriodService periodService;
    @Autowired private InventoryCostService costService;

    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L, "purchase:return");
        jdbc.update("DELETE FROM purchase_return_item");
        jdbc.update("DELETE FROM purchase_return");
        jdbc.update("DELETE FROM fin_settlement");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id IN (?, ?))", SUPPLIER, OTHER_SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id IN (?, ?)", SUPPLIER, OTHER_SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id IN (?, ?))", SUPPLIER, OTHER_SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id IN (?, ?)", SUPPLIER, OTHER_SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- 主链路 ----------------

    @Test
    @DisplayName("全链路：退 30 件 → 库存 70、应付 700、订单已收 70、入库行已退 30、凭证 借2202/贷1405 300")
    void fullChainReturn() {
        Fixture f = fixture("100", "10");
        PurchaseReturn ret = ret(f, "30");

        returnService.approve(ret.getId());

        PurchaseReturn done = returnService.detail(ret.getId()).getOrder();
        assertEquals("APPROVED", done.getStatus());
        assertEquals(0, new BigDecimal("30").compareTo(done.getTotalQty()), "退货数量");
        assertEquals(0, new BigDecimal("300").compareTo(done.getTotalAmount()), "退货金额 = 30 × 10");

        assertDecimal("70", stockQty(), "库存减 30");
        assertDecimal("30", receiveReturnedQty(f.receiveItemId), "入库行已退数量累加");
        assertDecimal("70", orderReceivedQty(f.orderItemId), "订单行已收回减到 70");
        assertDecimal("700", payableAmount(f.payableId), "应付冲减到 700，不生成负向应付");

        Map<String, Object> voucher = oneVoucher("PURCHASE_RETURN");
        assertEquals(ret.getDocNo(), voucher.get("biz_no"), "凭证 biz_no 用退货单号");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("2202", "300.0000", "1405", "-300.0000"));

        // 退货按原入库单价减，结存均价不漂（原价进原价出）
        assertDecimal("10", stockCostPrice(), "70 件 @10 结存单价仍 10");
    }

    @Test
    @DisplayName("退货单价只能来自入库行：订单改价后再退，仍按原入库价算金额（Q2）")
    void priceAlwaysInheritedFromReceiveLine() {
        Fixture f = fixture("100", "10");
        jdbc.update("UPDATE purchase_receive_item SET price = 12, amount = 1200 WHERE id = ?", f.receiveItemId);

        PurchaseReturn ret = ret(f, "20");
        returnService.approve(ret.getId());

        PurchaseReturn done = returnService.detail(ret.getId()).getOrder();
        assertEquals(0, new BigDecimal("240").compareTo(done.getTotalAmount()),
                "服务端取入库行当前单价 12 × 20；前端不参与定价");

        ValuationResponse valuation = costService.valuation(LocalDate.now(), WAREHOUSE, MATERIAL);
        assertEquals(0, BigDecimal.ZERO.compareTo(valuation.getUnbookedAmount()),
                "PUR_RET 已进 BOOKED_TRANS_TYPES：退货流水不算「未记账」");
        assertEquals(0, new BigDecimal("80").compareTo(stockQty()), "库存 100 − 20");
    }

    // ---------------- 守卫 ----------------

    @Test
    @DisplayName("超可退被拒：退 110 > 100，报错点名可退数量，且不落半张单（Q3）")
    void rejectOverReturnable() {
        Fixture f = fixture("100", "10");

        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "110"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("可退 100"), e.getMessage());
        assertEquals(0, countLive("purchase_return"), "整单回滚，不留草稿");
    }

    @Test
    @DisplayName("两次退货累计不能超：先退 60，再退 50 被拒（可退只剩 40）")
    void secondReturnRespectsRemaining() {
        Fixture f = fixture("100", "10");
        PurchaseReturn first = ret(f, "60");
        returnService.approve(first.getId());

        List<ReturnableLineView> lines = returnService.returnableLines(SUPPLIER, null);
        assertEquals(1, lines.size(), "仍有一条可退行");
        assertDecimal("40", lines.get(0).getReturnableQty(), "可退 40");

        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "50"));
        assertTrue(e.getMessage().contains("可退 40"), e.getMessage());
    }

    @Test
    @DisplayName("同一张单重复出现同一条入库行被拒（应合并数量）")
    void duplicateReceiveItemRejected() {
        Fixture f = fixture("100", "10");
        ReturnCreateRequest req = request("30");
        req.getItems().get(0).setReceiveItemId(f.receiveItemId);
        ReturnCreateRequest.Item second = new ReturnCreateRequest.Item();
        second.setReceiveItemId(f.receiveItemId);
        second.setQuantity(new BigDecimal("10"));
        req.getItems().add(second);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("不能重复出现同一条入库行"), e.getMessage());
    }

    @Test
    @DisplayName("跨供应商退货被拒：入库单不属于该供应商，必须按供应商拆单（Q4）")
    void crossSupplierRejected() {
        Fixture f = fixture("100", "10");
        ReturnCreateRequest req = request("10");
        req.getItems().get(0).setReceiveItemId(f.receiveItemId);
        req.setSupplierId(OTHER_SUPPLIER);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("不属于该供应商"), e.getMessage());
    }

    @Test
    @DisplayName("仓库与来源入库单不一致被拒：跨仓请先调拨回原仓（Q4）")
    void warehouseMismatchRejected() {
        Fixture f = fixture("100", "10");
        ReturnCreateRequest req = request("10");
        req.getItems().get(0).setReceiveItemId(f.receiveItemId);
        req.setWarehouseId(OTHER_WAREHOUSE);

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.create(req));
        assertTrue(e.getMessage().contains("入库仓与退货仓不一致"), e.getMessage());
    }

    @Test
    @DisplayName("未审核的入库单不能退货（Q4）")
    void draftReceiveRejected() {
        Fixture f = fixture("100", "10");
        jdbc.update("UPDATE purchase_receive SET status = 'DRAFT' WHERE id = ?", f.receiveId);
        BusinessException e = assertThrows(BusinessException.class, () -> ret(f, "10"));
        assertTrue(e.getMessage().contains("只能对已审核的入库单退货"), e.getMessage());
    }

    @Test
    @DisplayName("应付已全额核销：可冲减 0，报 30002 并点名已核销金额（Q5）")
    void settledPayableRejected() {
        Fixture f = fixture("100", "10");
        arapService.settle("PAY", f.payableId, settle("1000"));

        PurchaseReturn ret = ret(f, "30");
        BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已核销 1000"), e.getMessage());
        assertTrue(e.getMessage().contains("可冲减金额只剩 0"), e.getMessage());

        // 整单回滚：库存、库存流水、已退数量、凭证都没动
        assertDecimal("100", stockQty(), "库存未减");
        assertDecimal("0", receiveReturnedQty(f.receiveItemId), "已退数量仍 0");
        assertEquals(0, countRowsVoucher(), "未出凭证");
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT status FROM purchase_return WHERE id = ?", String.class, ret.getId()), "单仍草稿");
    }

    @Test
    @DisplayName("应付已开票：可冲减 = 金额 − 已开票，超了报 30002（提示先红冲发票）")
    void invoicedPayableRejected() {
        Fixture f = fixture("100", "10");
        // 开票金额由发票服务累加；这里直接置列，守卫读的就是这一列
        jdbc.update("UPDATE fin_payable SET invoiced_amount = 800 WHERE id = ?", f.payableId);

        PurchaseReturn ret = ret(f, "30");   // 需要冲 300，但可冲减只剩 200
        BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已开票 800"), e.getMessage());
        assertDecimal("100", stockQty(), "库存未减");
    }

    @Test
    @DisplayName("库存不足：报 30001 且整单回滚（应付、已退数量、订单已收都不动）")
    void stockNotEnoughRollsBack() {
        Fixture f = fixture("100", "10");
        // 入库后被别的出库拿走 95，只剩 5
        jdbc.update("UPDATE inv_stock SET quantity = 5 WHERE material_id = ? AND warehouse_id = ?",
                MATERIAL, WAREHOUSE);
        PurchaseReturn ret = ret(f, "30");

        BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), e.getCode());
        assertDecimal("1000", payableAmount(f.payableId), "应付未冲减");
        assertDecimal("0", receiveReturnedQty(f.receiveItemId), "已退数量仍 0");
        assertDecimal("100", orderReceivedQty(f.orderItemId), "订单行已收仍 100");
        assertEquals(0, countRowsVoucher());
    }

    @Test
    @DisplayName("期间已关账：报 30004，库存/应付/凭证全回滚，单仍草稿（Q8）")
    void closedPeriodRollsBack() {
        Fixture f = fixture("100", "10");
        PurchaseReturn ret = ret(f, "30");
        String period = LocalDate.now().toString().substring(0, 7);
        // M58 起关账前跑检查清单：这些用例的库里必然有「未审单据」，属真实例外，按放行口径关账
        periodService.close(period, "采购退货测试关账", true, "退货测试造数，单据本就停在草稿");
        try {
            BusinessException e = assertThrows(BusinessException.class, () -> returnService.approve(ret.getId()));
            assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
            assertDecimal("100", stockQty(), "库存未减");
            assertDecimal("1000", payableAmount(f.payableId), "应付未冲减");
            assertEquals(0, countRowsVoucher());
            assertEquals("DRAFT", jdbc.queryForObject(
                    "SELECT status FROM purchase_return WHERE id = ?", String.class, ret.getId()));
        } finally {
            periodService.reopen(period, "测试还原");
        }
    }

    @Test
    @DisplayName("金额 0：库存照减、应付不动、不出凭证（Q8）")
    void zeroAmountSkipsVoucher() {
        Fixture f = fixture("50", "0");
        PurchaseReturn ret = ret(f, "10");

        returnService.approve(ret.getId());

        assertDecimal("40", stockQty(), "库存照减");
        assertNull(f.payableId, "0 金额入库本来就没有应付行，退货也就不冲应付");
        assertEquals(0, countRowsVoucher(), "0 金额不记账");
        assertDecimal("10", receiveReturnedQty(f.receiveItemId), "已退数量仍要累加");
    }

    // ---------------- 删除与后续业务 ----------------

    @Test
    @DisplayName("删除守卫：草稿可删；已审核只能反向入库（Q9）")
    void deleteOnlyDraftOrRejected() {
        Fixture f = fixture("100", "10");
        PurchaseReturn draft = ret(f, "10");
        returnService.deleteReturn(draft.getId());
        assertEquals(0, countLive("purchase_return"), "草稿删除成功（逻辑删除）");
        assertEquals(0, countLive("purchase_return_item"), "明细一并逻辑删除");

        PurchaseReturn approved = ret(f, "10");
        returnService.approve(approved.getId());
        BusinessException e = assertThrows(BusinessException.class,
                () -> returnService.deleteReturn(approved.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已审核的退货请做反向入库"), e.getMessage());
    }

    @Test
    @DisplayName("退货后订单行可以再收货：已收回减到 70，入库 30 恢复 100")
    void orderCanReceiveAgainAfterReturn() {
        Fixture f = fixture("100", "10");
        PurchaseReturn ret = ret(f, "30");
        returnService.approve(ret.getId());
        assertDecimal("70", orderReceivedQty(f.orderItemId), "订单行已收回减到 70");

        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(f.orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(f.orderItemId);
        line.setQuantity(new BigDecimal("30"));
        req.setItems(List.of(line));
        PurchaseReceive again = receiveService.create(req);
        receiveService.approve(again.getId());

        assertDecimal("100", orderReceivedQty(f.orderItemId), "退货腾出的数量可以再收");
        assertDecimal("100", stockQty(), "库存回到 100");
    }

    @Test
    @DisplayName("未提交的单不能驳回：DRAFT 驳回报 30002")
    void rejectOnDraftNotAllowed() {
        Fixture f = fixture("100", "10");
        PurchaseReturn ret = ret(f, "10");
        BusinessException e = assertThrows(BusinessException.class,
                () -> returnService.reject(ret.getId(), "不合格"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    // ---------------- helpers ----------------

    private record Fixture(Long orderId, Long orderItemId, Long receiveId, Long receiveItemId, Long payableId) {}

    /** 造一条已审核的「采购订单 → 入库单」链路，退货用例都挂在它上面 */
    private Fixture fixture(String qty, String price) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        orderReq.setItems(List.of(item));
        PurchaseOrder order = orderService.create(orderReq);
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        PurchaseOrderItem orderItem = orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                .eq(PurchaseOrderItem::getOrderId, order.getId())
                .orderByAsc(PurchaseOrderItem::getId)).get(0);

        ReceiveRequest receiveReq = new ReceiveRequest();
        receiveReq.setOrderId(order.getId());
        receiveReq.setWarehouseId(WAREHOUSE);
        receiveReq.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item line = new ReceiveRequest.Item();
        line.setOrderItemId(orderItem.getId());
        line.setQuantity(new BigDecimal(qty));
        receiveReq.setItems(List.of(line));
        PurchaseReceive receive = receiveService.create(receiveReq);
        receiveService.approve(receive.getId());

        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receive.getId());
        FinPayable payable = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .eq(FinPayable::getBizId, receive.getId()));
        // 0 金额入库不生成应付行（ArapService.ensurePayable 拒 amount ≤ 0），退货用例要能跑这种单
        return new Fixture(order.getId(), orderItem.getId(), receive.getId(), receiveItemId,
                payable == null ? null : payable.getId());
    }

    private PurchaseReturn ret(Fixture f, String qty) {
        ReturnCreateRequest req = request(qty);
        req.getItems().get(0).setReceiveItemId(f.receiveItemId);
        return returnService.create(req);
    }

    private ReturnCreateRequest request(String qty) {
        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        req.setItems(new ArrayList<>());
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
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

    private BigDecimal stockCostPrice() {
        return jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
    }

    private BigDecimal receiveReturnedQty(Long receiveItemId) {        return jdbc.queryForObject(
                "SELECT COALESCE(returned_qty, 0) FROM purchase_receive_item WHERE id = ?",
                BigDecimal.class, receiveItemId);
    }

    private BigDecimal orderReceivedQty(Long orderItemId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(received_qty, 0) FROM purchase_order_item WHERE id = ?",
                BigDecimal.class, orderItemId);
    }

    private BigDecimal payableAmount(Long payableId) {
        return jdbc.queryForObject("SELECT amount FROM fin_payable WHERE id = ?", BigDecimal.class, payableId);
    }

    private int countLive(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE deleted = FALSE",
                Integer.class);
        return n == null ? 0 : n;
    }

    private int countRowsVoucher() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = 'PURCHASE_RETURN' AND deleted = FALSE",
                Integer.class);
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
        supplier(SUPPLIER, "PR-RET-SUP", "采购退货测试供应商");
        supplier(OTHER_SUPPLIER, "PR-RET-SUP2", "采购退货另一供应商");
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("PR-RET-MAT");
            material.setName("采购退货测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        warehouse(WAREHOUSE, "PR-RET-WH", "采购退货测试仓");
        warehouse(OTHER_WAREHOUSE, "PR-RET-WH2", "采购退货测试仓二");
    }

    private void supplier(Long id, String code, String name) {
        if (supplierMapper.selectById(id) != null) {
            return;
        }
        BaseSupplier supplier = new BaseSupplier();
        supplier.setId(id);
        supplier.setCode(code);
        supplier.setName(name);
        supplier.setStatus("ENABLED");
        supplier.setDeleted(false);
        supplierMapper.insert(supplier);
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
