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
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心业务链路：采购订单状态机 → 入库审核 → 库存(移动加权平均) → 凭证(借贷平衡/幂等) → 应付。
 *
 * 只走真实 Service（不起 MockMvc），因为要证明的是"业务规则串起来是对的"，
 * 而不是"接口能通"——接口层已有 e2e shell 脚本覆盖。
 * 测试库凭证表由本类独占，@BeforeEach 直接清空。
 */
@SpringBootTest
@ActiveProfiles("test")
class CoreBusinessFlowTest {

    private static final Long SUPPLIER = 880001L;
    private static final Long MATERIAL = 880002L;
    private static final Long WAREHOUSE = 880003L;

    @Autowired private PurchaseOrderService orderService;
    @Autowired private PurchaseReceiveService receiveService;
    @Autowired private InventoryService inventoryService;
    @Autowired private FinanceService financeService;

    @Autowired private PurchaseOrderMapper orderMapper;
    @Autowired private PurchaseOrderItemMapper orderItemMapper;
    @Autowired private PurchaseReceiveMapper receiveMapper;
    @Autowired private InvTransactionMapper transactionMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        // 凭证/应付只有本类使用，直接清空
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM fin_payable");
        jdbc.update("DELETE FROM purchase_receive_item WHERE receive_id IN "
                + "(SELECT id FROM purchase_receive WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_receive WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order_item WHERE order_id IN "
                + "(SELECT id FROM purchase_order WHERE supplier_id = ?)", SUPPLIER);
        jdbc.update("DELETE FROM purchase_order WHERE supplier_id = ?", SUPPLIER);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);

        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------- A. 采购订单状态机 ----------------

    @Test
    @DisplayName("状态机：DRAFT→SUBMITTED→REJECTED→DRAFT→SUBMITTED→APPROVED→CLOSED，非法流转一律 30002")
    void purchaseOrderStateMachine() {
        PurchaseOrder order = newOrder("10", "10");
        assertEquals("DRAFT", order.getStatus());
        assertTrue(order.getDocNo().matches("^PO\\d{8}-\\d{3,}$"), "单号规则：PO+日期+流水，实际 " + order.getDocNo());

        // 草稿直接审核 → 非法
        assertBizError(ErrorCode.INVALID_DOC_STATUS, () -> orderService.approve(order.getId()));
        assertEquals("DRAFT", reloadOrder(order.getId()).getStatus(), "非法流转不能改状态");

        orderService.submit(order.getId());
        assertEquals("SUBMITTED", reloadOrder(order.getId()).getStatus());

        orderService.reject(order.getId());
        PurchaseOrder rejected = reloadOrder(order.getId());
        assertEquals("REJECTED", rejected.getStatus());
        assertNotNull(rejected.getAuditTime(), "驳回要留审核时间");

        orderService.reopenToDraft(order.getId());
        PurchaseOrder reopened = reloadOrder(order.getId());
        assertEquals("DRAFT", reopened.getStatus());
        assertNull(reopened.getAuditorId(), "回草稿要清空审核人");
        assertNull(reopened.getAuditTime(), "回草稿要清空审核时间");

        orderService.submit(order.getId());
        orderService.approve(order.getId());
        PurchaseOrder approved = reloadOrder(order.getId());
        assertEquals("APPROVED", approved.getStatus());
        assertNotNull(approved.getAuditTime());

        orderService.close(order.getId());
        assertEquals("CLOSED", reloadOrder(order.getId()).getStatus());

        // 非草稿不能删
        assertBizError(ErrorCode.INVALID_DOC_STATUS, () -> orderService.delete(order.getId()));
        // 草稿可以删
        PurchaseOrder draft = newOrder("1", "1");
        orderService.delete(draft.getId());
        assertNull(orderMapper.selectById(draft.getId()), "草稿应可删除");
    }

    // ---------------- B. 库存增减 ----------------

    @Test
    @DisplayName("未审核订单不能生成入库单，审核后库存按移动加权平均累加")
    void receiveIncreasesStockWithWeightedAverageCost() {
        PurchaseOrder draft = newOrder("10", "10");
        assertBizError(ErrorCode.INVALID_DOC_STATUS, () -> newReceive(draft.getId(), "5"));

        PurchaseOrder first = approvedOrder("10", "10");
        PurchaseReceive r1 = newReceive(first.getId(), "10");
        receiveService.approve(r1.getId());

        InvStock stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertDecimal("10", stock.getQuantity());
        assertDecimal("10", stock.getCostPrice());
        assertEquals("10", firstOrderItem(first.getId()).getReceivedQty().stripTrailingZeros().toPlainString());

        List<InvTransaction> txs = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getMaterialId, MATERIAL)
                .eq(InvTransaction::getTransType, "PUR_IN"));
        assertEquals(1, txs.size(), "入库生成一条库存流水");
        assertEquals(reloadReceive(r1.getId()).getDocNo(), txs.get(0).getBizNo(), "流水要能按入库单号反查");

        // 第二批：10@20 → 成本 (10*10 + 10*20)/20 = 15
        PurchaseOrder second = approvedOrder("10", "20");
        PurchaseReceive r2 = newReceive(second.getId(), "10");
        receiveService.approve(r2.getId());

        stock = inventoryService.getStock(MATERIAL, WAREHOUSE);
        assertDecimal("20", stock.getQuantity());
        assertDecimal("15", stock.getCostPrice());
    }

    @Test
    @DisplayName("超收双保险：两张草稿各 6 对订单 10，先审先得，第二张审核被拒且库存只加 6")
    void overReceiveGuardedAtApproveTime() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive a = newReceive(order.getId(), "6");
        PurchaseReceive b = newReceive(order.getId(), "6");

        receiveService.approve(a.getId());
        assertBizError(ErrorCode.PARAM_ERROR, () -> receiveService.approve(b.getId()));

        assertDecimal("6", inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity());
        assertDecimal("6", firstOrderItem(order.getId()).getReceivedQty());
        assertEquals("DRAFT", reloadReceive(b.getId()).getStatus(), "被拒的入库单保持草稿，可改数量后重提");
    }

    @Test
    @DisplayName("出库：正常扣减；超过可用量抛 30001 且库存不变")
    void decreaseStockGuardsAvailability() {
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10"), new BigDecimal("5"),
                "PUR_IN", "TEST", 1L, "TEST-IN");

        BigDecimal left = inventoryService.decrease(MATERIAL, WAREHOUSE, new BigDecimal("4"),
                "SAL_OUT", "TEST", 2L, "TEST-OUT");
        assertDecimal("6", left);

        assertBizError(ErrorCode.STOCK_NOT_ENOUGH, () -> inventoryService.decrease(MATERIAL, WAREHOUSE,
                new BigDecimal("100"), "SAL_OUT", "TEST", 3L, "TEST-OUT-2"));
        assertDecimal("6", inventoryService.getStock(MATERIAL, WAREHOUSE).getQuantity());

        Map<String, Object> out = jdbc.queryForMap(
                "SELECT quantity, cost_amount FROM inv_transaction WHERE biz_no = 'TEST-OUT'");
        assertDecimal("-4", (BigDecimal) out.get("QUANTITY"));
        assertDecimal("20", (BigDecimal) out.get("COST_AMOUNT"));
    }

    // ---------------- C. 凭证借贷平衡 ----------------

    @Test
    @DisplayName("入库自动记账：借贷平衡、科目正确、幂等、应付联动")
    void receivePostsBalancedVoucherOnce() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive receive = newReceive(order.getId(), "10");
        receiveService.approve(receive.getId());

        List<Map<String, Object>> vouchers = jdbc.queryForList(
                "SELECT * FROM fin_voucher WHERE biz_type = 'PURCHASE_RECEIVE' AND biz_id = ?", receive.getId());
        assertEquals(1, vouchers.size(), "一张入库单只记一张凭证");
        Map<String, Object> voucher = vouchers.get(0);
        assertDecimal("100", (BigDecimal) voucher.get("TOTAL_DEBIT"));
        assertDecimal("100", (BigDecimal) voucher.get("TOTAL_CREDIT"));
        assertEquals("POSTED", voucher.get("STATUS"));

        Object voucherId = voucher.get("ID");
        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line "
                        + "WHERE voucher_id = ? ORDER BY line_no", voucherId);
        assertEquals(2, lines.size(), "借 1405 / 贷 2202 两条分录");
        assertEquals("1405", lines.get(0).get("SUBJECT_CODE"));
        assertDecimal("100", (BigDecimal) lines.get(0).get("DEBIT_AMOUNT"));
        assertEquals("2202", lines.get(1).get("SUBJECT_CODE"));
        assertDecimal("100", (BigDecimal) lines.get(1).get("CREDIT_AMOUNT"));

        // 幂等：同业务单据再记一次，返回同一张
        VoucherPostRequest same = voucherRequest("PURCHASE_RECEIVE", receive.getId(), "100", "100");
        assertEquals(((Number) voucherId).longValue(), financeService.post(same).getId(), "幂等应返回原凭证");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM fin_voucher", Integer.class));

        // 应付：金额与账期
        Map<String, Object> payable = jdbc.queryForMap(
                "SELECT * FROM fin_payable WHERE biz_type = 'PURCHASE_RECEIVE' AND biz_id = ?", receive.getId());
        assertDecimal("100", (BigDecimal) payable.get("AMOUNT"));
        assertEquals("OPEN", payable.get("STATUS"));

        // 不平账：借 100 贷 90 → 30003
        assertBizError(ErrorCode.VOUCHER_NOT_BALANCE,
                () -> financeService.post(voucherRequest("TEST_UNBALANCED", 999L, "100", "90")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM fin_voucher", Integer.class), "不平账不落库");
    }

    // ---------------- helpers ----------------

    private PurchaseOrder newOrder(String qty, String price) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(SUPPLIER);
        req.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        return orderService.create(req);
    }

    private PurchaseOrder approvedOrder(String qty, String price) {
        PurchaseOrder order = newOrder(qty, price);
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return reloadOrder(order.getId());
    }

    private PurchaseReceive newReceive(Long orderId, String qty) {
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(orderId);
        req.setWarehouseId(WAREHOUSE);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(firstOrderItem(orderId).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return receiveService.create(req);
    }

    private VoucherPostRequest voucherRequest(String bizType, Long bizId, String debit, String credit) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizId);
        req.setVoucherDate(LocalDate.now());
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSubjectCode("1405");
        d.setDebitAmount(new BigDecimal(debit));
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSubjectCode("2202");
        c.setCreditAmount(new BigDecimal(credit));
        req.setLines(List.of(d, c));
        return req;
    }

    private PurchaseOrderItem firstOrderItem(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getOrderId, orderId)
                        .orderByAsc(PurchaseOrderItem::getId))
                .get(0);
    }

    private PurchaseOrder reloadOrder(Long id) {
        return orderMapper.selectById(id);
    }

    private PurchaseReceive reloadReceive(Long id) {
        return receiveMapper.selectById(id);
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("CORE-TEST-SUP");
            supplier.setName("核心链路测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("CORE-TEST-MAT");
            material.setName("核心链路测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("CORE-TEST-WH");
            warehouse.setName("核心链路测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    private void assertBizError(ErrorCode expected, Runnable action) {
        BusinessException e = assertThrows(BusinessException.class, action::run);
        assertEquals(expected.getCode(), e.getCode(), "错误码不符：" + e.getMessage());
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertNotNull(actual, "金额/数量不应为空");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }

    @Test
    @DisplayName("M12-I 入库单列表回填来源采购订单号，可按订单号筛选，查不到返回空页")
    void receiveListShowsSourceOrder() {
        PurchaseOrder order = approvedOrder("10", "10");
        PurchaseReceive receive = newReceive(order.getId(), "4");

        List<PurchaseReceive> rows = receiveService.page(1, 20, null, null, null).getRecords();
        PurchaseReceive hit = rows.stream().filter(r -> r.getId().equals(receive.getId())).findFirst().orElse(null);
        assertNotNull(hit, "新建的入库单应在列表里");
        assertEquals(order.getDocNo(), hit.getOrderNo(), "列表要回填来源采购订单号");
        assertEquals(order.getDocNo(), receiveService.detail(receive.getId()).getReceive().getOrderNo(),
                "详情也要带来源订单号");

        List<Long> byOrder = receiveService.page(1, 20, null, null, order.getDocNo()).getRecords()
                .stream().map(PurchaseReceive::getId).toList();
        assertTrue(byOrder.contains(receive.getId()), "按采购订单号应筛到该入库单");

        assertTrue(receiveService.page(1, 20, null, null, "PO-不存在").getRecords().isEmpty(),
                "订单号查不到时返回空页，不能退化成不筛");
    }
}
