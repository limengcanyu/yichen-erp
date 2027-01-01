package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M133 缺口重记账的跨期落账（{@code docs/stock-gap-rebook-carry-forward-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>原期间<b>未关账</b> → 凭证日期仍是业务发生日（既有行为一字不变）；</li>
 *   <li>原期间<b>已关账</b> → 记入当期，备注写明原期间与原单号，结果里 {@code carriedForward} 计数、
 *       明细 {@code carriedFrom/carriedTo} 可查；</li>
 *   <li>当期<b>也关账</b> → 不替用户决定，FAILED 并同时点出两个期间；</li>
 *   <li>VOIDED 分支（照抄原凭证）同样走跨期，因为作废日期往往比缺凭证更早。</li>
 * </ul>
 */
class StockGapRebookCarryForwardTest extends PostgresIntegrationTest {

    private static final Long MAT = 881301L;
    private static final Long WH = 881302L;
    private static final LocalDate TODAY = LocalDate.now();
    private static final long BIZ_LO = 881300L;
    private static final long BIZ_HI = 881399L;
    private static final AtomicLong TX_ID = new AtomicLong(881_300_000L);
    private static final AtomicLong PERIOD_ID = new AtomicLong(881_400_000L);

    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private VoucherGapService gapService;
    @Autowired private StockGapRebookService rebookService;
    @Autowired private FinanceService financeService;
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
        seedMaterial();
        seedWarehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 已关账 → 记当期

    @Test
    @DisplayName("1 原期间已关账：凭证落到今天、备注留原期间、结果可见 carriedForward")
    void closedPeriodCarriedToToday() {
        String docNo = "M133-CF-1";
        long bizId = 881310L;
        flow("MES_OUT", "MES_ISSUE", bizId, docNo, "-10", "30", "2026-11-30 09:00");
        closePeriod("2026-11");

        VoucherGapRow before = row(docNo);
        assertEquals(VoucherGapService.MISSING, before.getStatus());
        assertTrue(before.getRepairable(), "生产族领料仍应可修（只是落账日期要跨期）");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());
        assertEquals(0L, result.getFailed(), "已关账不该变成失败：" + result.getItems());
        assertEquals(1L, result.getCarriedForward(), "跨期张数要单独计数");
        assertTrue(result.getMessage().contains("跨期") || result.getMessage().contains("记入当期"),
                "结果文案要点出跨期：" + result.getMessage());

        StockGapRebookResult.Item item = result.getItems().get(0);
        assertEquals("2026-11", item.getCarriedFrom(), "明细要能查到原期间");
        assertEquals(FinPeriodService.periodOf(TODAY), item.getCarriedTo(), "明细要能查到落账期间");

        FinVoucher voucher = rebookedVoucher(docNo);
        assertNotNull(voucher, "跨期也要落库");
        assertEquals(TODAY, voucher.getVoucherDate(), "原期间已关账 → 落到今天，不是 11-30");
        assertTrue(voucher.getRemark() != null && voucher.getRemark().contains("2026-11"),
                "备注要写原期间，审计才追得回去：" + voucher.getRemark());
        assertTrue(voucher.getRemark().contains(docNo), "备注要带原单号：" + voucher.getRemark());
        assertAmount("30", voucherDebit(voucher));
    }

    @Test
    @DisplayName("2 原期间未关账：日期仍是业务发生日，跨期计数为 0（既有行为不变）")
    void openPeriodKeepsOriginalDate() {
        String docNo = "M133-CF-2";
        flow("MES_OUT", "MES_ISSUE", 881320L, docNo, "-10", "30", "2026-12-15 09:00");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage());
        assertEquals(0L, result.getCarriedForward(), "未关账就不该跨期");
        assertNull(result.getItems().get(0).getCarriedFrom());

        FinVoucher voucher = rebookedVoucher(docNo);
        assertNotNull(voucher);
        assertEquals(LocalDate.of(2026, 12, 15), voucher.getVoucherDate(), "未关账必须用业务发生日");
        assertFalse(voucher.getRemark() != null && voucher.getRemark().contains("跨期"), "备注不出现跨期字样");
    }

    // ---------------------------------------------------------------- VOIDED 也跨期

    @Test
    @DisplayName("3 作废凭证落在已关账期间：照抄分录但日期跨期到今天")
    void voidedInClosedPeriodCarriedToToday() {
        String docNo = "M133-CF-3";
        long bizId = 881330L;
        flow("PUR_IN", "PURCHASE_RECEIVE", bizId, docNo, "10", "100", "2026-11-20 10:00");

        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode("1405");
        debit.setSummary("采购入库");
        debit.setDebitAmount(new BigDecimal("100"));
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode("2202");
        credit.setSummary("采购入库");
        credit.setCreditAmount(new BigDecimal("100"));
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(bizId);
        req.setBizNo(docNo);
        req.setVoucherDate(LocalDate.of(2026, 11, 20));
        req.setLines(List.of(debit, credit));
        FinVoucher original = financeService.post(req);
        jdbc.update("UPDATE fin_voucher SET status = 'VOID' WHERE id = ?", original.getId());
        closePeriod("2026-11");

        VoucherGapRow before = row(docNo);
        assertEquals(VoucherGapService.VOIDED, before.getStatus());
        assertTrue(before.getRepairable());

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());
        assertEquals(1L, result.getCarriedForward(), "VOIDED 分支同样跨期：" + result.getItems());

        FinVoucher rebooked = rebookedVoucher(docNo);
        assertNotNull(rebooked);
        assertEquals(TODAY, rebooked.getVoucherDate(), "作废凭证的期间已关 → 落今天");
        assertEquals(2, lineCount(rebooked), "照抄两行，不按模板重算");
    }

    // ---------------------------------------------------------------- 当期也关 → 不替用户决定

    @Test
    @DisplayName("4 原期间与当期都关账：FAILED 并同时点出两个期间")
    void todayPeriodClosedRejected() {
        String docNo = "M133-CF-4";
        flow("MES_OUT", "MES_ISSUE", 881340L, docNo, "-10", "30", "2026-11-30 09:00");
        closePeriod("2026-11");
        String today = FinPeriodService.periodOf(TODAY);
        closePeriod(today);

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(0L, result.getRepaired(), "两个期间都关着，一张都不能落");
        assertEquals(1L, result.getFailed(), result.getItems().toString());
        String reason = result.getItems().get(0).getReason();
        assertNotNull(reason);
        assertTrue(reason.contains("2026-11") && reason.contains(today),
                "原因要同时点出原期间与当期，用户才知道反哪一个：" + reason);
        assertNull(rebookedVoucher(docNo), "失败不能留下凭证");
    }

    // ---------------------------------------------------------------- 跨期后历史时点不再标可修

    @Test
    @DisplayName("5 跨期记账后：原截止日的台账不再标可修，但仍带出重记账凭证号")
    void rebookedRowNotRepairableAtEarlierAsOf() {
        String docNo = "M133-CF-5";
        flow("MES_OUT", "MES_ISSUE", 881350L, docNo, "-10", "30", "2026-11-30 09:00");
        closePeriod("2026-11");
        assertEquals(1L, rebook(List.of(docNo)).getRepaired());

        // 原截止日（凭证落在今天之后）看：行仍是 MISSING，但已修过，不能再标「可修」
        LocalDate earlier = LocalDate.of(2026, 12, 31);
        VoucherGapRow after = row(docNo, earlier);
        assertEquals(VoucherGapService.MISSING, after.getStatus());
        assertNotNull(after.getRebookedVoucherNo(), "重记账凭证号要带出来");
        assertEquals(Boolean.FALSE, after.getRepairable(),
                "已跨期重记过就不该再给按钮（真机 M133 验收发现：曾一直标可修）");

        // 再点一次：不重复出凭证
        StockGapRebookResult again = rebook(List.of(docNo), earlier);
        assertEquals(0L, again.getRepaired(), "不能再出第二张");
        assertEquals(1L, again.getSkipped(), again.getItems().toString());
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

    /** 直插一条 CLOSED 期间：走 close() 要过整张关账清单，本用例只关心「关着」这个前提 */
    private void closePeriod(String period) {
        jdbc.update("DELETE FROM fin_period WHERE period = ?", period);
        jdbc.update("INSERT INTO fin_period (id, tenant_id, version, period, status, closed_by, closed_time, "
                        + "deleted, created_time, updated_time) "
                        + "VALUES (?, 1, 0, ?, 'CLOSED', 1, now(), FALSE, now(), now())",
                PERIOD_ID.incrementAndGet(), period);
    }

    private StockGapRebookResult rebook(List<String> docNos) {
        return rebook(docNos, TODAY);
    }

    private StockGapRebookResult rebook(List<String> docNos, LocalDate asOf) {
        StockGapRebookRequest request = new StockGapRebookRequest();
        request.setAsOf(asOf);
        request.setDocNos(docNos);
        return rebookService.rebook(request);
    }

    private VoucherGapRow row(String bizNo) {
        return row(bizNo, TODAY);
    }

    private VoucherGapRow row(String bizNo, LocalDate asOf) {
        return gapService.reconcile(asOf, null, 1000).getRows().stream()
                .filter(r -> bizNo.equals(r.getBizNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("台账里没有 " + bizNo + "（asOf=" + asOf + "）"));
    }

    private FinVoucher rebookedVoucher(String docNo) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizNo, docNo + StockGapRebookService.REBOOK_SUFFIX)
                .last("LIMIT 1"));
    }

    private int lineCount(FinVoucher voucher) {
        return jdbc.queryForObject("SELECT count(*) FROM fin_voucher_line WHERE voucher_id = ?",
                Integer.class, voucher.getId());
    }

    private BigDecimal voucherDebit(FinVoucher voucher) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(debit_amount), 0) FROM fin_voucher_line "
                + "WHERE voucher_id = ?", BigDecimal.class, voucher.getId());
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + (actual == null ? "null" : actual.toPlainString()));
    }

    private void seedMaterial() {
        if (materialMapper.selectById(MAT) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(MAT);
        material.setCode("M133-MAT");
        material.setName("跨期重记账测试料");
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
        warehouse.setCode("M133-WH");
        warehouse.setName("跨期重记账测试仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
