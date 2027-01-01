package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.StockGapRebookRequest;
import com.yichen.report.dto.StockGapRebookResult;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.service.StockGapRebookService;
import com.yichen.report.service.VoucherGapService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M134 缺口重记账的多行族（{@code docs/stock-gap-rebook-multiline-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>销售退货凭证是<b>四行</b>（借 1405/贷 6401 成本回冲 + 借 6001/贷 1122 收入冲减），两组各自平衡；</li>
 *   <li>委外收货是<b>三行</b>（借 1405 合计 / 贷 1408 组件 / 贷 2202 加工费）；</li>
 *   <li>金额一律取自<b>单据侧</b>（流水侧拆不出这几组），且必须与流水净额一致，不一致就拒绝；</li>
 *   <li>0 金额的行不加（坑 35），单据状态不在允许集合里就拒绝（给废单补账等于造假账）。</li>
 * </ul>
 */
class StockGapRebookMultiLineTest extends PostgresIntegrationTest {

    private static final Long MAT = 882301L;
    private static final Long WH = 882302L;
    private static final long BIZ_LO = 882300L;
    private static final long BIZ_HI = 882399L;
    private static final AtomicLong TX_ID = new AtomicLong(882_300_000L);

    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private VoucherGapService gapService;
    @Autowired private StockGapRebookService rebookService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM fin_voucher_line WHERE voucher_id IN "
                + "(SELECT id FROM fin_voucher WHERE biz_id BETWEEN -? AND ?)", BIZ_HI, BIZ_HI);
        jdbc.update("DELETE FROM fin_voucher WHERE biz_id BETWEEN -? AND ?", BIZ_HI, BIZ_HI);
        jdbc.update("DELETE FROM sales_return WHERE id BETWEEN ? AND ?", BIZ_LO, BIZ_HI);
        jdbc.update("DELETE FROM pur_subcontract_receipt WHERE id BETWEEN ? AND ?", BIZ_LO, BIZ_HI);
        seedMaterial();
        seedWarehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 销售退货四行

    @Test
    @DisplayName("1 销售退货：四行（成本回冲 + 收入冲减），金额全取单据")
    void salesReturnFourLines() {
        String docNo = "M134-SR-1";
        long bizId = 882310L;
        flow("SALE_RET", "SALES_RETURN", bizId, docNo, "10", "100", "2026-12-20 10:00");
        salesReturn(bizId, docNo, "APPROVED", "2026-12-20", "100", "300");

        VoucherGapRow row = row(docNo);
        assertEquals(VoucherGapService.MISSING, row.getStatus());
        assertEquals(Boolean.TRUE, row.getRepairable(), "多行族登记后应可修");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());
        assertEquals(0L, result.getFailed(), String.valueOf(result.getItems()));

        FinVoucher voucher = rebookedVoucher(docNo);
        assertNotNull(voucher);
        assertEquals(LocalDate.of(2026, 12, 20), voucher.getVoucherDate(), "未关账 → 单据业务日期");
        assertEquals("SALES_RETURN", voucher.getBizType());

        List<Map<String, Object>> lines = lines(voucher.getId());
        assertEquals(4, lines.size(), "销售退货必须是四行：" + lines);
        assertLine(lines, "1405", "100", null);   // 成本回冲：存货回来
        assertLine(lines, "6401", null, "100");   // 冲减主营业务成本
        assertLine(lines, "6001", "300", null);   // 收入冲减
        assertLine(lines, "1122", null, "300");   // 冲减应收
        assertAmount("400", voucherDebit(voucher.getId()), "借方合计 = 100 + 300");
    }

    @Test
    @DisplayName("2 销售退货：收入为 0 时整组不出，只留成本两行")
    void salesReturnSkipsZeroGroup() {
        String docNo = "M134-SR-2";
        long bizId = 882320L;
        flow("SALE_RET", "SALES_RETURN", bizId, docNo, "10", "100", "2026-12-21 10:00");
        salesReturn(bizId, docNo, "APPROVED", "2026-12-21", "100", "0");

        assertEquals(1L, rebook(List.of(docNo)).getRepaired());

        List<Map<String, Object>> lines = lines(rebookedVoucher(docNo).getId());
        assertEquals(2, lines.size(), "收入为 0 就不出收入两行：" + lines);
        assertLine(lines, "1405", "100", null);
        assertLine(lines, "6401", null, "100");
    }

    @Test
    @DisplayName("3 销售退货：单据金额与流水净额不一致 → 拒绝，且点出两个金额")
    void salesReturnAmountMismatchRejected() {
        String docNo = "M134-SR-3";
        long bizId = 882330L;
        flow("SALE_RET", "SALES_RETURN", bizId, docNo, "10", "100", "2026-12-22 10:00");
        // 单据被改过：成本写成 999，与流水净额 100 对不上
        salesReturn(bizId, docNo, "APPROVED", "2026-12-22", "999", "300");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(0L, result.getRepaired(), "对不上就不该补");
        assertEquals(1L, result.getFailed(), String.valueOf(result.getItems()));
        String reason = result.getItems().get(0).getReason();
        assertTrue(reason.contains("999"), "原因要点出单据金额：" + reason);
        assertTrue(reason.contains("100"), "原因要点出流水净额：" + reason);
        assertNull(rebookedVoucher(docNo), "拒绝时不能落凭证");
    }

    @Test
    @DisplayName("4 销售退货：单据未审核 → 拒绝（给未审核单据补账等于造假账）")
    void salesReturnNotApprovedRejected() {
        String docNo = "M134-SR-4";
        long bizId = 882340L;
        flow("SALE_RET", "SALES_RETURN", bizId, docNo, "10", "100", "2026-12-23 10:00");
        salesReturn(bizId, docNo, "SUBMITTED", "2026-12-23", "100", "300");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(0L, result.getRepaired());
        assertEquals(1L, result.getFailed());
        String reason = result.getItems().get(0).getReason();
        assertTrue(reason.contains("SUBMITTED") && reason.contains("APPROVED"),
                "原因要点出当前状态与允许状态：" + reason);
        assertNull(rebookedVoucher(docNo));
    }

    // ---------------------------------------------------------------- 委外收货三行

    @Test
    @DisplayName("5 委外收货：三行（借 1405 合计 / 贷 1408 组件 / 贷 2202 加工费）")
    void subcontractReceiptThreeLines() {
        String docNo = "M134-VR-1";
        long bizId = 882350L;
        flow("SUBCON_IN", "PURCHASE_SUBCONTRACT_RECEIPT", bizId, docNo, "10", "500", "2026-12-18 10:00");
        subcontractReceipt(bizId, docNo, "POSTED", "2026-12-18", "350", "150", "500");

        assertEquals(Boolean.TRUE, row(docNo).getRepairable());

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());

        FinVoucher voucher = rebookedVoucher(docNo);
        assertEquals(LocalDate.of(2026, 12, 18), voucher.getVoucherDate());
        List<Map<String, Object>> lines = lines(voucher.getId());
        assertEquals(3, lines.size(), "委外收货必须是三行：" + lines);
        assertLine(lines, "1405", "500", null);  // 成品入库（带料钱）
        assertLine(lines, "1408", null, "350");  // 组件成本回冲
        assertLine(lines, "2202", null, "150");  // 加工费才是欠供应商的
        assertAmount("500", voucherDebit(voucher.getId()), "借方合计 = 组件 + 加工费");
    }

    @Test
    @DisplayName("6 委外收货：加工费为 0 时不出 2202 行（坑 35：0 金额分录会被 post 拒掉）")
    void subcontractZeroProcessingTwoLines() {
        String docNo = "M134-VR-2";
        long bizId = 882360L;
        flow("SUBCON_IN", "PURCHASE_SUBCONTRACT_RECEIPT", bizId, docNo, "10", "350", "2026-12-19 10:00");
        subcontractReceipt(bizId, docNo, "POSTED", "2026-12-19", "350", "0", "350");

        assertEquals(1L, rebook(List.of(docNo)).getRepaired());

        List<Map<String, Object>> lines = lines(rebookedVoucher(docNo).getId());
        assertEquals(2, lines.size(), "加工费为 0 就不出 2202：" + lines);
        assertLine(lines, "1405", "350", null);
        assertLine(lines, "1408", null, "350");
    }

    // ---------------------------------------------------------------- 辅助

    private void flow(String transType, String bizType, long bizId, String bizNo, String qty, String cost,
                      String transTime) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, version, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, deleted, "
                        + "trans_time, created_time) "
                        + "VALUES (?, 1, 0, ?, ?, 'DEFAULT', ?, ?, ?, ?, ?, ?, 0, FALSE, ?::timestamp, ?::timestamp)",
                TX_ID.incrementAndGet(), MAT, WH, transType, bizType, bizId, bizNo,
                new BigDecimal(qty), new BigDecimal(cost), transTime, transTime);
    }

    /** 单据 id 必须等于流水 biz_id：重记账就是按台账的 biz_id 回查单据 */
    private void salesReturn(long id, String docNo, String status, String date, String cost, String amount) {
        jdbc.update("INSERT INTO sales_return (id, tenant_id, version, doc_no, status, customer_id, warehouse_id, "
                        + "delivery_id, return_date, total_qty, total_amount, total_cost, deleted, "
                        + "created_time, updated_time) "
                        + "VALUES (?, 1, 0, ?, ?, 1, ?, 1, ?::date, 10, ?, ?, FALSE, now(), now())",
                id, docNo, status, WH, date, new BigDecimal(amount), new BigDecimal(cost));
    }

    private void subcontractReceipt(long id, String docNo, String status, String date,
                                    String component, String processing, String total) {
        jdbc.update("INSERT INTO pur_subcontract_receipt (id, tenant_id, version, doc_no, subcontract_id, "
                        + "receipt_date, status, component_cost_amount, processing_amount, total_amount, deleted, "
                        + "created_time, updated_time) "
                        + "VALUES (?, 1, 0, ?, 1, ?::date, ?, ?, ?, ?, FALSE, now(), now())",
                id, docNo, date, status, new BigDecimal(component), new BigDecimal(processing),
                new BigDecimal(total));
    }

    private StockGapRebookResult rebook(List<String> docNos) {
        StockGapRebookRequest request = new StockGapRebookRequest();
        request.setAsOf(LocalDate.now());
        request.setDocNos(docNos);
        return rebookService.rebook(request);
    }

    private VoucherGapRow row(String bizNo) {
        return gapService.reconcile(LocalDate.now(), null, 1000).getRows().stream()
                .filter(r -> bizNo.equals(r.getBizNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("台账里没有 " + bizNo));
    }

    private FinVoucher rebookedVoucher(String docNo) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizNo, docNo + StockGapRebookService.REBOOK_SUFFIX)
                .last("LIMIT 1"));
    }

    private List<Map<String, Object>> lines(Long voucherId) {
        return jdbc.queryForList("SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line "
                + "WHERE voucher_id = ? ORDER BY id", voucherId);
    }

    /** 断言某科目的借贷金额（{@code null} 表示该侧应为 0） */
    private void assertLine(List<Map<String, Object>> lines, String subject, String debit, String credit) {
        Map<String, Object> line = lines.stream()
                .filter(l -> subject.equals(l.get("subject_code")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有科目 " + subject + "：" + lines));
        assertAmount(debit == null ? "0" : debit, (BigDecimal) line.get("debit_amount"), subject + " 借方");
        assertAmount(credit == null ? "0" : credit, (BigDecimal) line.get("credit_amount"), subject + " 贷方");
    }

    private BigDecimal voucherDebit(Long voucherId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(debit_amount), 0) FROM fin_voucher_line "
                + "WHERE voucher_id = ?", BigDecimal.class, voucherId);
    }

    private void assertAmount(String expected, BigDecimal actual, String what) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                what + " 期望 " + expected + "，实际 " + (actual == null ? "null" : actual.toPlainString()));
    }

    private void seedMaterial() {
        if (materialMapper.selectById(MAT) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(MAT);
        material.setCode("M134-MAT");
        material.setName("多行重记账测试料");
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private void seedWarehouse() {
        if (warehouseMapper.selectById(WH) != null) {
            return;
        }
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(WH);
        warehouse.setCode("M134-WH");
        warehouse.setName("多行重记账测试仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
