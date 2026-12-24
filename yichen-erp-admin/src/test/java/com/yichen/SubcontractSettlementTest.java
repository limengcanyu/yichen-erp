package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.service.SubcontractService;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.report.dto.SubcontractSettlementLine;
import com.yichen.report.dto.SubcontractSettlementResponse;
import com.yichen.report.dto.SubcontractSettlementRow;
import com.yichen.report.service.SubcontractSettlementService;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M62 委外加工费结算（设计见 {@code docs/subcontract-settlement-design.md} §3 D1–D12、§6）。
 *
 * <p>两条贯穿全类的断言：
 * <ol>
 *   <li><b>已付</b>只认核销流水重放，不认 {@code fin_payable.settled_amount}——把 settled_amount 改成假值，
 *       报表必须不变（坑 63 的回归位）；</li>
 *   <li>「应计」= Σ 收货单 {@code processing_amount}，口径与委外单详情 {@code accruedProcessingAmount} 一致。</li>
 * </ol>
 */
class SubcontractSettlementTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER_A = 993101L;   // 账期 45 天
    private static final Long SUPPLIER_B = 993102L;   // 无账期 → 30 天
    private static final Long WAREHOUSE = 993103L;
    private static final Long FG = 993104L;
    private static final Long COMP = 993105L;
    private static final Long USER = 993199L;

    @Autowired private SubcontractService subcontractService;
    @Autowired private SubcontractSettlementService settlementService;
    @Autowired private ArapService arapService;
    @Autowired private AgingService agingService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("report:analysis"),
                new SimpleGrantedAuthority("purchase:subcontract"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 应付产生与到期日

    @Test
    @DisplayName("收货生成应付并写到期日：收货日 + 供应商账期（无账期回 30 天）")
    void receiveWritesDueDate() {
        LocalDate day = LocalDate.now().minusDays(10);
        Long idA = approvedSub(SUPPLIER_A, "5", "10", "1", day);
        issue(idA, "5", day);
        receive(idA, "5", day);

        Long payableA = payableIdOfReceipt(receiptIdOf(idA));
        assertEquals(0, new BigDecimal("50").compareTo(payableAmount(payableA)), "5 件 × 10.00 加工费");
        assertEquals("SUBCONTRACT_RECEIPT", jdbc.queryForObject(
                "SELECT biz_type FROM fin_payable WHERE id = ?", String.class, payableA));
        assertEquals(day.plusDays(45), jdbc.queryForObject(
                "SELECT due_date FROM fin_payable WHERE id = ?", java.sql.Date.class, payableA).toLocalDate(),
                "供应商 A 账期 45 天，M62 前这张应付的 due_date 是 NULL");

        Long idB = approvedSub(SUPPLIER_B, "3", "10", "1", day);
        issue(idB, "3", day);
        receive(idB, "3", day);
        Long payableB = payableIdOfReceipt(receiptIdOf(idB));
        assertEquals(day.plusDays(30), jdbc.queryForObject(
                "SELECT due_date FROM fin_payable WHERE id = ?", java.sql.Date.class, payableB).toLocalDate(),
                "供应商 B 没配账期 → 缺省 30 天");
    }

    @Test
    @DisplayName("应计只算加工费：收货单总额含料钱，不能整单累加")
    void accruedCountsProcessingOnly() {
        Long id = approvedSub(SUPPLIER_A, "10", "10", "1", LocalDate.now().minusDays(5));
        issue(id, "10", LocalDate.now().minusDays(5));
        receive(id, "10", LocalDate.now().minusDays(5));   // 加工费 100 + 料钱 100 = 总额 200

        SubcontractView view = subcontractService.detail(id);
        assertEquals(0, new BigDecimal("100").compareTo(view.getAccruedProcessingAmount()),
                "应计 = 100，不是 200");
        assertEquals(0, new BigDecimal("100").compareTo(view.getUnpaidProcessingAmount()), "一分未付");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getSettledProcessingAmount()));
        assertNotNull(view.getPayableNos(), "详情要给出应付单号，用户才能去核销");
        assertNotNull(view.getEarliestDueDate());

        SubcontractSettlementResponse resp = settlementService.summary(null, null, false);
        assertEquals(0, new BigDecimal("100").compareTo(resp.getTotal().getAccruedAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(resp.getTotal().getUnpaidAmount()));
    }

    // ------------------------------------------------------------ 已付 / 未付（重放）

    @Test
    @DisplayName("全额核销后未付归零、不再计入 onlyUnpaid")
    void fullSettlementClearsUnpaid() {
        Long id = approvedSub(SUPPLIER_A, "5", "10", "1", LocalDate.now().minusDays(3));
        issue(id, "5", LocalDate.now().minusDays(3));
        receive(id, "5", LocalDate.now().minusDays(3));
        Long payableId = payableIdOfReceipt(receiptIdOf(id));
        settle(payableId, "50", LocalDate.now());

        SubcontractSettlementRow row = singleRow(null);
        assertEquals(0, new BigDecimal("50").compareTo(row.getAccruedAmount()));
        assertEquals(0, new BigDecimal("50").compareTo(row.getSettledAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getUnpaidAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getOverdueAmount()));

        assertTrue(settlementService.summary(null, null, true).getRows().isEmpty(),
                "只看未付时，已结清的供应商不该出现");
    }

    @Test
    @DisplayName("部分核销 → 未付 = 差额，逾期天数按到期日算")
    void partialSettlementIsOverdue() {
        LocalDate receiptDay = LocalDate.now().minusDays(60);   // 到期日 = 收货日 + 45 = 今天前 15 天
        Long id = approvedSub(SUPPLIER_A, "5", "10", "1", receiptDay);
        issue(id, "5", receiptDay);
        receive(id, "5", receiptDay);
        settle(payableIdOfReceipt(receiptIdOf(id)), "20", LocalDate.now().minusDays(20));

        SubcontractSettlementRow row = singleRow(null);
        assertEquals(0, new BigDecimal("50").compareTo(row.getAccruedAmount()));
        assertEquals(0, new BigDecimal("20").compareTo(row.getSettledAmount()));
        assertEquals(0, new BigDecimal("30").compareTo(row.getUnpaidAmount()));
        assertEquals(0, new BigDecimal("30").compareTo(row.getOverdueAmount()), "逾期部分就是剩下的 30");
        assertEquals(15, row.getMaxOverdueDays(), "到期日 = 收货日+45，距今 15 天");
        assertEquals(receiptDay.plusDays(45), row.getEarliestDueDate());
    }

    @Test
    @DisplayName("到期日当天不算逾期：overdueDays=0，逾期金额 0")
    void dueTodayIsNotOverdue() {
        LocalDate receiptDay = LocalDate.now().minusDays(45);
        Long id = approvedSub(SUPPLIER_A, "2", "10", "1", receiptDay);
        issue(id, "2", receiptDay);
        receive(id, "2", receiptDay);

        SubcontractSettlementRow row = singleRow(null);
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getOverdueAmount()));
        assertEquals(0, row.getMaxOverdueDays());

        List<SubcontractSettlementLine> lines = settlementService.lines(SUPPLIER_A, null);
        assertEquals(1, lines.size());
        assertEquals(0, lines.get(0).getOverdueDays(), "当天到期是 0 天，不是 1 天");
        assertFalse(lines.get(0).isEstimatedDue(), "M62 起新应付都写了 due_date，不该走推算");
    }

    @Test
    @DisplayName("核销作废后未付回到全额（作废日期 > asOf 时该笔仍算已付）")
    void reversedSettlementRestoresUnpaid() {
        LocalDate receiptDay = LocalDate.now().minusDays(5);
        Long id = approvedSub(SUPPLIER_A, "5", "10", "1", receiptDay);
        issue(id, "5", receiptDay);
        receive(id, "5", receiptDay);
        Long payableId = payableIdOfReceipt(receiptIdOf(id));
        settle(payableId, "50", LocalDate.now());
        assertEquals(0, BigDecimal.ZERO.compareTo(singleRow(null).getUnpaidAmount()));

        arapService.reverseSettlement(settlementIdOf(payableId));
        assertEquals(0, new BigDecimal("50").compareTo(singleRow(null).getUnpaidAmount()),
                "作废（今天）后，今天再看必须是未付全额");
        assertEquals(0, BigDecimal.ZERO.compareTo(singleRow(null).getSettledAmount()));
    }

    @Test
    @DisplayName("时点重放：核销在今天，查昨天 → 已付 0；假 settled_amount 骗不了报表")
    void asOfReplaysSettlementAndIgnoresSettledAmount() {
        LocalDate receiptDay = LocalDate.now().minusDays(5);
        Long id = approvedSub(SUPPLIER_A, "5", "10", "1", receiptDay);
        issue(id, "5", receiptDay);
        receive(id, "5", receiptDay);
        Long payableId = payableIdOfReceipt(receiptIdOf(id));
        settle(payableId, "50", LocalDate.now());

        SubcontractSettlementRow yesterday = singleRow(LocalDate.now().minusDays(1));
        assertEquals(0, BigDecimal.ZERO.compareTo(yesterday.getSettledAmount()), "昨天还没核销");
        assertEquals(0, new BigDecimal("50").compareTo(yesterday.getUnpaidAmount()));

        // 把当前值改成 0：报表必须仍按流水算出 50（坑 63）
        jdbc.update("UPDATE fin_payable SET settled_amount = 0 WHERE id = ?", payableId);
        assertEquals(0, new BigDecimal("50").compareTo(singleRow(null).getSettledAmount()),
                "已付只认核销流水重放，不读 settled_amount");
    }

    // ------------------------------------------------------------ 到期日推算

    @Test
    @DisplayName("应付 due_date 为空（M60 历史数据）→ 按收货日 + 账期推算并标 estimatedDue")
    void nullDueDateIsEstimated() {
        LocalDate receiptDay = LocalDate.now().minusDays(10);
        Long id = approvedSub(SUPPLIER_A, "4", "10", "1", receiptDay);
        issue(id, "4", receiptDay);
        receive(id, "4", receiptDay);
        jdbc.update("UPDATE fin_payable SET due_date = NULL WHERE biz_id = ?", receiptIdOf(id));

        List<SubcontractSettlementLine> lines = settlementService.lines(SUPPLIER_A, null);
        assertEquals(1, lines.size());
        SubcontractSettlementLine line = lines.get(0);
        assertTrue(line.isEstimatedDue());
        assertEquals(receiptDay.plusDays(45), line.getDueDate());
        assertEquals(0, new BigDecimal("40").compareTo(line.getUnpaidAmount()));
    }

    // ------------------------------------------------------------ 体检三项

    @Test
    @DisplayName("体检三项：有加工费没挂应付 / 应付找不到收货单 / 应付金额与加工费不等")
    void checkDetectsThreeKindOfProblems() {
        LocalDate day = LocalDate.now().minusDays(5);
        // ① 收货单被摘掉应付
        Long missing = approvedSub(SUPPLIER_A, "3", "10", "1", day);
        issue(missing, "3", day);
        receive(missing, "3", day);
        jdbc.update("UPDATE pur_subcontract_receipt SET payable_id = NULL WHERE subcontract_id = ?", missing);

        // ② 收货单被逻辑删除，应付留着
        Long orphan = approvedSub(SUPPLIER_B, "2", "10", "1", day);
        issue(orphan, "2", day);
        receive(orphan, "2", day);
        jdbc.update("UPDATE pur_subcontract_receipt SET deleted = TRUE WHERE id = ?", receiptIdOf(orphan));

        // ③ 应付金额被改
        Long mismatch = approvedSub(SUPPLIER_B, "2", "10", "1", day);
        issue(mismatch, "2", day);
        receive(mismatch, "2", day);
        Long payableId = payableIdOfReceipt(receiptIdOf(mismatch));
        jdbc.update("UPDATE fin_payable SET amount = amount + 10 WHERE id = ?", payableId);

        SubcontractSettlementResponse resp = settlementService.summary(null, null, false);
        assertFalse(resp.getCheck().isHealthy());
        assertEquals(1, resp.getCheck().getReceiptWithoutPayableCount());
        assertEquals(1, resp.getCheck().getPayableWithoutReceiptCount());
        assertEquals(1, resp.getCheck().getAmountMismatchCount());
        assertTrue(resp.getCheck().getReceiptWithoutPayable().get(0).startsWith("SCR"));
        assertTrue(resp.getCheck().getAmountMismatch().get(0).contains("应付 ¥"),
                "金额不等的文案要把两边金额都给出来，用户才知道差多少");
    }

    @Test
    @DisplayName("干净数据体检为绿：不能因为「有单没料/没付」误报")
    void healthyWhenDataIsClean() {
        Long id = approvedSub(SUPPLIER_A, "2", "10", "1", LocalDate.now().minusDays(2));
        issue(id, "2", LocalDate.now().minusDays(2));
        receive(id, "2", LocalDate.now().minusDays(2));
        assertTrue(settlementService.summary(null, null, false).getCheck().isHealthy());
    }

    // ------------------------------------------------------------ 交叉校验 / 边界

    @Test
    @DisplayName("与 AgingService 应付账龄交叉校验：委外部分未付一致（防两套口径漂移）")
    void matchesAgingDetail() {
        LocalDate day = LocalDate.now().minusDays(5);
        Long id = approvedSub(SUPPLIER_A, "6", "10", "1", day);
        issue(id, "6", day);
        receive(id, "6", day);
        settle(payableIdOfReceipt(receiptIdOf(id)), "25", LocalDate.now());

        BigDecimal mine = singleRow(null).getUnpaidAmount();
        BigDecimal aging = agingService.detail(AgingService.TYPE_PAYABLE, SUPPLIER_A, LocalDate.now(),
                        AgingService.BASIS_DUE_DATE).stream()
                .filter(r -> "SUBCONTRACT_RECEIPT".equals(r.getBizType()))
                .map(AgingDetailRow::getOutstanding)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(0, mine.compareTo(aging), "本报表未付 " + mine + " ≠ 账龄表 " + aging);
        assertEquals(0, new BigDecimal("35").compareTo(mine));
    }

    @Test
    @DisplayName("加工费为 0 的收货单：明细照列、不生成应付、不计入应计")
    void zeroProcessingReceiptHasNoPayable() {
        Long id = approvedSub(SUPPLIER_A, "5", "0", "1", LocalDate.now().minusDays(2));
        issue(id, "5", LocalDate.now().minusDays(2));
        receive(id, "5", LocalDate.now().minusDays(2));

        assertNull(payableIdOfReceipt(receiptIdOf(id)), "加工费 0 不该生成应付（坑 60）");
        SubcontractSettlementLine line = settlementService.lines(SUPPLIER_A, null).get(0);
        assertFalse(line.isMissingPayable(), "本来就没有应付，不是「漏挂」");
        assertEquals(0, BigDecimal.ZERO.compareTo(line.getProcessingAmount()));

        SubcontractSettlementResponse resp = settlementService.summary(null, null, false);
        assertTrue(resp.getCheck().isHealthy(), "0 加工费不能算体检问题");
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getTotal().getAccruedAmount()));
        assertEquals(0, resp.getTotal().getDocCount(), "没有加工费的收货单不计入收货单数");
    }

    @Test
    @DisplayName("未逾期也给最早到期日：这一列不该等到逾期才出现（真机整列空白）")
    void earliestDueDateVisibleBeforeDue() {
        LocalDate day = LocalDate.now().minusDays(5);
        Long id = approvedSub(SUPPLIER_A, "5", "10", "1", day);
        issue(id, "5", day);
        receive(id, "5", day);

        SubcontractSettlementRow row = singleRow(null);
        assertEquals(day.plusDays(45), row.getEarliestDueDate(), "收货日 + 45 天，与是否逾期无关");
        assertEquals(0, row.getMaxOverdueDays());
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getOverdueAmount()));
    }

    @Test
    @DisplayName("全是 0 加工费的供应商不占一行（真机 SCR202612-007 这种免费返工）")
    void zeroProcessingSupplierProducesNoRow() {
        LocalDate day = LocalDate.now().minusDays(2);
        Long id = approvedSub(SUPPLIER_B, "5", "0", "1", day);
        issue(id, "5", day);
        receive(id, "5", day);

        SubcontractSettlementResponse resp = settlementService.summary(null, null, false);
        assertTrue(resp.getRows().isEmpty(), "没有加工费的供应商不该出现在结算表里");
        assertEquals(0, resp.getTotal().getSupplierCount());
        assertEquals(1, settlementService.lines(SUPPLIER_B, null).size(), "明细仍可下钻到那张 0 加工费的收货单");
    }

    @Test
    @DisplayName("边界：未来截止日抛 10001；空账套返回空 rows 且体检为绿")
    void futureDateRejectedAndEmptyIsHealthy() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> settlementService.summary(LocalDate.now().plusDays(1), null, false));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("截止日"));

        SubcontractSettlementResponse empty = settlementService.summary(null, null, false);
        assertTrue(empty.getRows().isEmpty());
        assertTrue(empty.getCheck().isHealthy(), "一张单都没有 ≠ 账不健康");
        assertEquals(0, BigDecimal.ZERO.compareTo(empty.getTotal().getUnpaidAmount()));
    }

    // ------------------------------------------------------------ 造数

    private SubcontractSettlementRow singleRow(LocalDate asOf) {
        SubcontractSettlementResponse resp = settlementService.summary(asOf, null, false);
        assertEquals(1, resp.getRows().size(), "本用例只造了一个供应商，应恰好一行");
        return resp.getRows().get(0);
    }

    private void settle(Long payableId, String amount, LocalDate date) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setSettleDate(date);
        req.setMethod("BANK");
        req.setRemark("M62 测试付款");
        arapService.settle("PAY", payableId, req);
    }

    private Long settlementIdOf(Long payableId) {
        return jdbc.queryForObject("SELECT id FROM fin_settlement WHERE target_id = ? AND settle_type = 'PAY' "
                + "ORDER BY id DESC LIMIT 1", Long.class, payableId);
    }

    private BigDecimal payableAmount(Long payableId) {
        return jdbc.queryForObject("SELECT amount FROM fin_payable WHERE id = ?", BigDecimal.class, payableId);
    }

    private Long payableIdOfReceipt(Long receiptId) {
        return jdbc.queryForObject("SELECT payable_id FROM pur_subcontract_receipt WHERE id = ?",
                Long.class, receiptId);
    }

    private Long receiptIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_receipt WHERE subcontract_id = ? "
                + "ORDER BY id DESC LIMIT 1", Long.class, subcontractId);
    }

    private Long createDraft(Long supplierId, String qty, String unitPrice, String qtyPerUnit, LocalDate date) {
        SubcontractSaveRequest req = new SubcontractSaveRequest();
        req.setSupplierId(supplierId);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(date);
        req.setRemark("M62 测试");
        SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
        item.setMaterialId(FG);
        item.setQuantity(new BigDecimal(qty));
        item.setUnitPrice(new BigDecimal(unitPrice));
        SubcontractSaveRequest.Component c = new SubcontractSaveRequest.Component();
        c.setMaterialId(COMP);
        c.setQtyPerUnit(new BigDecimal(qtyPerUnit));
        item.setComponents(List.of(c));
        req.setItems(List.of(item));
        return subcontractService.create(req);
    }

    private Long approvedSub(Long supplierId, String qty, String unitPrice, String qtyPerUnit, LocalDate date) {
        Long id = createDraft(supplierId, qty, unitPrice, qtyPerUnit, date);
        subcontractService.submit(id);
        assertEquals(SubcontractService.STATUS_APPROVED, subcontractService.detail(id).getStatus());
        return id;
    }

    private void issue(Long id, String qty, LocalDate date) {
        SubcontractIssueRequest req = new SubcontractIssueRequest();
        req.setIssueDate(date);
        SubcontractIssueRequest.Line line = new SubcontractIssueRequest.Line();
        line.setComponentId(componentIdOf(id));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        subcontractService.issue(id, req);
    }

    private void receive(Long id, String qty, LocalDate date) {
        SubcontractReceiptRequest req = new SubcontractReceiptRequest();
        req.setReceiptDate(date);
        SubcontractReceiptRequest.Line line = new SubcontractReceiptRequest.Line();
        line.setItemId(itemIdOf(id));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        subcontractService.receive(id, req);
    }

    private Long itemIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_item WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private Long componentIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_component WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private void seedBaseData() {
        supplier(SUPPLIER_A, "SC-S-A", "结算供应商A", 45);
        supplier(SUPPLIER_B, "SC-S-B", "结算供应商B", null);
        material(FG, "SCS-FG", "结算测试成品");
        material(COMP, "SCS-COMP", "结算测试组件");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SCS-WH");
            wh.setName("结算测试仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        BigDecimal onHand = jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                + "WHERE material_id = ? AND deleted = FALSE", BigDecimal.class, COMP);
        if (onHand == null || onHand.compareTo(new BigDecimal("1000")) < 0) {
            inventoryService.increase(COMP, WAREHOUSE, (String) null, new BigDecimal("1000"),
                    new BigDecimal("10"), "OTHER_IN", "SEED", 993000L, "SEED-M62");
        }
    }

    private void supplier(Long id, String code, String name, Integer creditDays) {
        if (supplierMapper.selectById(id) != null) {
            return;
        }
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setCreditDays(creditDays);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        supplierMapper.insert(s);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setDeleted(false);
        materialMapper.insert(m);
    }
}
