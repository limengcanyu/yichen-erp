package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.SupplierPerformanceResponse;
import com.yichen.report.dto.SupplierPerformanceRow;
import com.yichen.report.service.SupplierPerformanceService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M137 供应商绩效评分卡（见 docs/supplier-performance-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 只有「填了承诺交期且期间内有入库」的订单行才进准时率分母；无交期单列、未收单列；</li>
 *   <li>② 一行只判一次：首批准时就算准时，后续批次晚到不改判；</li>
 *   <li>③ 首批准时但至今收不齐且交期已过 → 仍算逾期（PARTIAL_LATE）；</li>
 *   <li>④ 价格偏差基准价：订单行快照优先，为空回查协议表，都没有则单列不进分母；</li>
 *   <li>⑤ 退货率按金额；</li>
 *   <li>⑥ 缺失维度按剩余权重归一（不当 0 分），样本不足要标出来。</li>
 * </ul>
 */
class SupplierPerformanceTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 885401L;
    private static final Long MATERIAL = 885402L;

    @Autowired private SupplierPerformanceService service;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    private final LocalDate today = LocalDate.now();
    private LocalDate from;
    private LocalDate to;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        from = today.minusDays(30);
        to = today;
        supplier(SUPPLIER, "M137-S1", "M137 绩效供应商");
        material(MATERIAL, "M137-M1", "M137 绩效物料");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------- ① 准时 / ② 逾期 / ③ 拆批

    @Test
    @DisplayName("准时：承诺交期前到货 → 准时率 100%，无逾期明细")
    void onTime() {
        Long orderId = order("PO-M137-1", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), null);
        receive(orderId, 910001L, today.minusDays(5), itemId, "10", "100");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getDueRows());
        assertEquals(1, row.getOnTimeRows());
        assertEquals(0, row.getLateRows());
        assertEquals(0, row.getOnTimeRate().compareTo(BigDecimal.ONE));
        assertTrue(row.getLateItems().isEmpty());
    }

    @Test
    @DisplayName("逾期：承诺 10 天前、5 天前才到 → 计逾期，明细差 5 天")
    void late() {
        Long orderId = order("PO-M137-2", today.minusDays(20));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(10), null);
        receive(orderId, 910002L, today.minusDays(5), itemId, "10", "100");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getLateRows());
        assertEquals(0, row.getOnTimeRows());
        assertEquals(0, row.getOnTimeRate().compareTo(BigDecimal.ZERO));
        assertEquals(1, row.getLateItems().size());
        assertEquals(5, row.getLateItems().get(0).getDaysLate());
        assertEquals("LATE", row.getLateItems().get(0).getReason());
        assertEquals("PO-M137-2", row.getLateItems().get(0).getOrderDocNo(), "明细带订单号，页面不用再查（坑 58）");
        assertEquals("M137-M1", row.getLateItems().get(0).getMaterialCode(),
                "明细也要带物料编码/名称——抽屉里只给 id 用户认不出（坑 58 的同类）");
    }

    @Test
    @DisplayName("拆批：首批准时、第二批晚到 → 仍只算准时一次（一行只判一次）")
    void splitShipmentJudgedOnce() {
        Long orderId = order("PO-M137-3", today.minusDays(20));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(10), null);
        receive(orderId, 910003L, today.minusDays(12), itemId, "4", "40");
        receive(orderId, 910004L, today.minusDays(2), itemId, "6", "60");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getDueRows(), "两批到货只算一行");
        assertEquals(1, row.getOnTimeRows(), "首批准时就算准时");
        assertEquals(0, row.getLateRows(), "第二批晚到不改判（否则拆批越多越好看）");
    }

    @Test
    @DisplayName("收不齐且交期已过：首批准时但只收 6/10 → 仍算逾期 PARTIAL_LATE")
    void partialShortLate() {
        Long orderId = order("PO-M137-4", today.minusDays(20));
        Long itemId = orderItem(orderId, "10", "6", today.minusDays(5), null);
        receive(orderId, 910005L, today.minusDays(8), itemId, "6", "60");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getDueRows());
        assertEquals(0, row.getOnTimeRows());
        assertEquals(1, row.getLateRows());
        assertEquals(1, row.getPartialLateRows());
        assertEquals("PARTIAL_LATE", row.getLateItems().get(0).getReason());
        assertEquals(5, row.getLateItems().get(0).getDaysLate(), "差天数按今天 − 交期算");
    }

    // ---------------- ① 分母：无交期 / 未收

    @Test
    @DisplayName("无承诺交期：入库了但没填交期 → 单列 noDueRows，不进准时率分母")
    void noDueDateNotCounted() {
        Long orderId = order("PO-M137-5", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", null, null);
        receive(orderId, 910006L, today.minusDays(5), itemId, "10", "100");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getNoDueRows());
        assertEquals(0, row.getDueRows());
        assertNull(row.getOnTimeRate(), "分母为 0 时准时率是 null，不是 0");
        assertTrue(row.getMissingDims().contains("DELIVERY"));
    }

    @Test
    @DisplayName("一笔未收：交期落在区间内、无入库 → 只计 openRows，不算逾期也不进分母")
    void openNotCountedAsLate() {
        Long orderId = order("PO-M137-6", today.minusDays(10));
        orderItem(orderId, "10", "0", today.minusDays(3), null);

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getOpenRows());
        assertEquals(0, row.getDueRows());
        assertEquals(0, row.getLateRows());
        assertEquals(1, run().getTotalOpenRows());
    }

    // ---------------- ④ 价格偏差

    @Test
    @DisplayName("价格偏差：协议 10、入库 11 → 偏差率 10%、价格分 80")
    void priceDeviation() {
        agreement(SUPPLIER, MATERIAL, "10");
        Long orderId = order("PO-M137-7", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), null);
        receive(orderId, 910007L, today.minusDays(5), itemId, "10", "110");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getComparedRows());
        assertEquals(0, row.getNoAgreementRows());
        assertEquals(0, new BigDecimal("0.1000").compareTo(row.getDeviationRate()));
        assertEquals(0, new BigDecimal("80.0").compareTo(row.getPriceScore()));
        assertEquals(1, row.getDeviationItems().size());
        assertEquals("AGREEMENT_TABLE", row.getDeviationItems().get(0).getBaseSource());
        assertEquals("M137-M1", row.getDeviationItems().get(0).getMaterialCode());
    }

    @Test
    @DisplayName("快照优先：订单行 agreement_price 10、协议表现在是 9 → 用快照 10 比，偏差 10%")
    void snapshotTakesPrecedence() {
        agreement(SUPPLIER, MATERIAL, "9");
        Long orderId = order("PO-M137-8", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), new BigDecimal("10"));
        receive(orderId, 910008L, today.minusDays(5), itemId, "10", "110");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals("AGREEMENT_SNAPSHOT", row.getDeviationItems().get(0).getBaseSource(),
                "下单时的协议价才是这单该比的基准，协议表后来的新价不能拿来回溯（D8）");
        assertEquals(0, new BigDecimal("0.1000").compareTo(row.getDeviationRate()));
    }

    @Test
    @DisplayName("无协议：快照为空且协议表无命中 → 单列 noAgreementRows，不进偏差分母")
    void noAgreementNotCounted() {
        Long orderId = order("PO-M137-9", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), null);
        receive(orderId, 910009L, today.minusDays(5), itemId, "10", "110");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(1, row.getNoAgreementRows());
        assertEquals(0, row.getComparedRows());
        assertNull(row.getPriceScore());
        assertTrue(row.getMissingDims().contains("PRICE"));
    }

    // ---------------- ⑤ 退货 / ⑥ 评分

    @Test
    @DisplayName("退货率：入库 1000、退货 50 → 5%，退货分 75")
    void returnRate() {
        Long orderId = order("PO-M137-10", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), null);
        receive(orderId, 910010L, today.minusDays(5), itemId, "10", "1000");
        purchaseReturn(SUPPLIER, today.minusDays(2), "50");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(0, new BigDecimal("0.0500").compareTo(row.getReturnRate()),
                "returnRate=" + row.getReturnRate() + " receipt=" + row.getReceiptAmount()
                        + " return=" + row.getReturnAmount());
        assertEquals(0, new BigDecimal("75.0").compareTo(row.getReturnScore()));
        assertEquals(0, new BigDecimal("1000").compareTo(row.getReceiptAmount()));
    }

    @Test
    @DisplayName("缺失维度按剩余权重归一：只有交付 100 → 综合 100，不是 40")
    void missingDimsRenormalized() {
        Long orderId = order("PO-M137-11", today.minusDays(10));
        Long itemId = orderItem(orderId, "10", "10", today.minusDays(3), null);
        receive(orderId, 910011L, today.minusDays(5), itemId, "10", "100");

        SupplierPerformanceRow row = rowOf(run(), SUPPLIER);
        assertEquals(0, new BigDecimal("100.0").compareTo(row.getTotalScore()),
                "只有交付维度可用时，综合分 = 交付分，不因缺两个维度被打成 40 分");
        assertEquals(List.of("PRICE"), row.getMissingDims(),
                "有入库就有退货率分母（0%），缺的只有价格基准——不是「缺两个维度」");
        assertEquals("A", row.getGrade());
    }

    @Test
    @DisplayName("样本不足：有效入库行 2 → sampleWarning=true，汇总计数一致")
    void sampleWarning() {
        Long orderId = order("PO-M137-12", today.minusDays(10));
        Long item1 = orderItem(orderId, "5", "5", today.minusDays(3), null);
        Long item2 = orderItem(orderId, "5", "5", today.minusDays(3), null);
        receive(orderId, 910012L, today.minusDays(5), item1, "5", "50");
        receive(orderId, 910013L, today.minusDays(5), item2, "5", "50");

        SupplierPerformanceResponse resp = run();
        SupplierPerformanceRow row = rowOf(resp, SUPPLIER);
        assertTrue(row.getSampleWarning());
        assertEquals(1, resp.getSampleWarningCount());
        assertEquals(2, row.getDueRows());
        assertEquals(0, new BigDecimal("100").compareTo(resp.getTotalReceiptAmount()));
    }

    @Test
    @DisplayName("截止日晚于今天按今天算（不做未来区间）；起始晚于截止 → 10001")
    void periodGuards() {
        SupplierPerformanceResponse resp = service.performance(today.minusDays(10), today.plusDays(10), SUPPLIER);
        assertEquals(today, resp.getTo(), "右端点 cap 到今天");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.performance(today, today.minusDays(5), SUPPLIER));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ---------------- 造数与读取

    private SupplierPerformanceResponse run() {
        return service.performance(from, to, SUPPLIER);
    }

    private SupplierPerformanceRow rowOf(SupplierPerformanceResponse resp, Long supplierId) {
        return resp.getRows().stream().filter(r -> supplierId.equals(r.getSupplierId())).findFirst()
                .orElseThrow(() -> new AssertionError("结果里没有供应商 " + supplierId));
    }

    private void supplier(Long id, String code, String name) {
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        supplierMapper.insert(s);
    }

    private void material(Long id, String code, String name) {
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        m.setPurchasePrice(BigDecimal.ZERO);
        m.setSafetyStock(BigDecimal.ZERO);
        m.setMinOrderQty(BigDecimal.ZERO);
        m.setOrderMultiple(BigDecimal.ZERO);
        m.setMinProductionQty(BigDecimal.ZERO);
        m.setProductionRounding(BigDecimal.ZERO);
        materialMapper.insert(m);
    }

    private Long order(String docNo, LocalDate orderDate) {
        long id = IDS.incrementAndGet();
        jdbc.update("INSERT INTO purchase_order (id, tenant_id, doc_no, supplier_id, order_date, total_amount, "
                + "status, deleted, created_time) VALUES (?, 1, ?, ?, ?, 0, 'APPROVED', FALSE, NOW())",
                id, docNo, SUPPLIER, orderDate);
        return id;
    }

    private Long orderItem(Long orderId, String qty, String receivedQty, LocalDate deliveryDate, BigDecimal snapshot) {
        long id = IDS.incrementAndGet();
        jdbc.update("INSERT INTO purchase_order_item (id, tenant_id, order_id, material_id, quantity, price, amount, "
                        + "received_qty, delivery_date, row_status, agreement_price, deleted, created_time) "
                        + "VALUES (?, 1, ?, ?, ?, 10, 0, ?, ?, 'NORMAL', ?, FALSE, NOW())",
                id, orderId, MATERIAL, new BigDecimal(qty), new BigDecimal(receivedQty), deliveryDate, snapshot);
        return id;
    }

    private void receive(Long orderId, Long receiveId, LocalDate date, Long orderItemId, String qty, String amount) {
        jdbc.update("INSERT INTO purchase_receive (id, tenant_id, order_id, supplier_id, warehouse_id, receive_date, "
                        + "total_qty, status, deleted, created_time) VALUES (?, 1, ?, ?, 1, ?, ?, 'APPROVED', FALSE, NOW())",
                receiveId, orderId, SUPPLIER, date, new BigDecimal(qty));
        jdbc.update("INSERT INTO purchase_receive_item (id, tenant_id, receive_id, order_item_id, material_id, "
                        + "quantity, price, amount, row_status, status, deleted, created_time) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, 'NORMAL', 'ENABLED', FALSE, NOW())",
                receiveId + 5000, receiveId, orderItemId, MATERIAL, new BigDecimal(qty),
                new BigDecimal(amount).divide(new BigDecimal(qty), 4, RoundingMode.HALF_UP), new BigDecimal(amount));
    }

    private void agreement(Long supplierId, Long materialId, String price) {
        jdbc.update("INSERT INTO pur_price_agreement (id, tenant_id, status, supplier_id, material_id, price, "
                        + "deleted, created_time) VALUES (?, 1, 'ENABLED', ?, ?, ?, FALSE, NOW())",
                IDS.incrementAndGet(), supplierId, materialId, new BigDecimal(price));
    }

    private void purchaseReturn(Long supplierId, LocalDate date, String amount) {
        jdbc.update("INSERT INTO purchase_return (id, tenant_id, supplier_id, warehouse_id, return_date, "
                        + "total_qty, total_amount, status, deleted, created_time) "
                        + "VALUES (?, 1, ?, 1, ?, 0, ?, 'APPROVED', FALSE, NOW())",
                IDS.incrementAndGet(), supplierId, date, new BigDecimal(amount));
    }

    private static final java.util.concurrent.atomic.AtomicLong IDS =
            new java.util.concurrent.atomic.AtomicLong(8870000000000000000L);
}
