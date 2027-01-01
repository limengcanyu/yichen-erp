package com.yichen;

import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.CashFlowIndirectRow;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.RedInvoiceCreateRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.CashFlowIndirectService;
import com.yichen.finance.service.InvoiceService;
import com.yichen.framework.config.TenantContext;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M104 采购发票价差：发票金额与入库暂估额的差额进 1404 材料成本差异。
 *
 * <p>口径见 {@code docs/invoice-price-diff-design.md}：结清（开满/开超/显式 finalSettle）时
 * {@code diff = 已开票累计 − 暂估应付额}，应付额同步对齐到发票额；红冲/作废按<b>本票自己的</b>
 * {@code price_diff_amount} 反向。库存成本不重估。</p>
 */
class InvoicePriceDiffTest extends PostgresIntegrationTest {

    private static final Long PARTNER = 885001L;
    private static final Long BIZ_ID = 885002L;
    // 必须跟「今天」同月：InvoiceService.voidInvoice 有跨月作废守卫（校验 YearMonth.from(now)），
    // 写死某个固定日期会在跨月后让 voidReversesSettled 变红——那不是业务错，是测试的时间依赖
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private InvoiceService invoiceService;
    @Autowired private ArapService arapService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private CashFlowIndirectService cashFlowIndirectService;
    @Autowired private FinPayableMapper payableMapper;

    private long seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM fin_invoice_item");
        jdbc.update("DELETE FROM fin_invoice");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM fin_payable WHERE supplier_id = ?", PARTNER);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("T1 发票高于入库、一次开满：价差 +100，借 1404 / 贷 2202")
    void higherAmountSettles() {
        FinPayable ap = payable("1000");
        FinInvoice inv = issue(ap, "1100", false);

        assertEquals(0, new BigDecimal("100").compareTo(inv.getPriceDiffAmount()));
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1100").compareTo(after.getAmount()));
        assertEquals(0, new BigDecimal("1100").compareTo(after.getInvoicedAmount()));
        List<Map<String, Object>> lines = voucherLines(inv.getId(), "INVOICE_PRICE_DIFF");
        assertEquals(2, lines.size());
        assertLine(lines, "1404", "100", "DEBIT");
        assertLine(lines, "2202", "100", "CREDIT");
    }

    @Test
    @DisplayName("T2 发票低于入库、一次少开结清：价差 -100，借 2202 / 贷 1404")
    void lowerAmountSettles() {
        FinPayable ap = payable("1000");
        FinInvoice inv = issue(ap, "900", true);

        assertEquals(0, new BigDecimal("-100").compareTo(inv.getPriceDiffAmount()));
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("900").compareTo(after.getAmount()));
        List<Map<String, Object>> lines = voucherLines(inv.getId(), "INVOICE_PRICE_DIFF");
        assertLine(lines, "2202", "100", "DEBIT");
        assertLine(lines, "1404", "100", "CREDIT");
    }

    @Test
    @DisplayName("T3 金额完全一致：不记价差、不出凭证")
    void sameAmountNoVoucher() {
        FinPayable ap = payable("1000");
        FinInvoice inv = issue(ap, "1000", false);

        assertEquals(0, BigDecimal.ZERO.compareTo(inv.getPriceDiffAmount()));
        assertTrue(voucherLines(inv.getId(), "INVOICE_PRICE_DIFF").isEmpty());
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getAmount()));
    }

    @Test
    @DisplayName("T4 部分开票（未开满、未勾结清）：只累加、不出凭证")
    void partialNoSettle() {
        FinPayable ap = payable("1000");
        FinInvoice inv = issue(ap, "400", false);

        assertEquals(0, BigDecimal.ZERO.compareTo(inv.getPriceDiffAmount()));
        assertTrue(voucherLines(inv.getId(), "INVOICE_PRICE_DIFF").isEmpty());
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("400").compareTo(after.getInvoicedAmount()));
        assertEquals(0, new BigDecimal("1000").compareTo(after.getAmount()));
    }

    @Test
    @DisplayName("T5 超开超过 10% 容差：创建草稿就拒绝")
    void overToleranceRejected() {
        FinPayable ap = payable("1000");
        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("INPUT");
        req.setTargetId(ap.getId());
        req.setAmount(new BigDecimal("1200"));
        var e = assertThrows(com.yichen.common.BusinessException.class, () -> invoiceService.create(req));
        assertTrue(e.getMessage().contains("价差容差"), e.getMessage());
    }

    @Test
    @DisplayName("T6 红冲已结清发票：应付回暂估额、1404 净额归零")
    void redReversesSettled() {
        FinPayable ap = payable("1000");
        FinInvoice origin = issue(ap, "1100", false);
        FinInvoice red = invoiceService.createRed(red(origin, "1100", "价差红冲"));
        issueRed(red, "1100");

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getInvoicedAmount()));
        BigDecimal net = subjectNet("1404");
        assertEquals(0, BigDecimal.ZERO.compareTo(net));
    }

    @Test
    @DisplayName("T7 作废已结清发票：应付回暂估额、反向凭证发得出去")
    void voidReversesSettled() {
        FinPayable ap = payable("1000");
        FinInvoice inv = issue(ap, "1100", false);
        invoiceService.voidInvoice(inv.getId());

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getInvoicedAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectNet("1404")));
        assertEquals(1, voucherLines(inv.getId(), "INVOICE_PRICE_DIFF_REVERSAL").size() / 2);
    }

    @Test
    @DisplayName("T8 红冲后可重新开票并再次结清")
    void canSettleAgainAfterRed() {
        FinPayable ap = payable("1000");
        FinInvoice first = issue(ap, "1100", false);
        FinInvoice red = invoiceService.createRed(red(first, "1100", "红冲"));
        issueRed(red, "1100");
        FinInvoice again = issue(ap, "1100", false);

        assertEquals(0, new BigDecimal("100").compareTo(again.getPriceDiffAmount()));
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1100").compareTo(after.getAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(subjectNet("1404")));
    }

    @Test
    @DisplayName("T9 少开显式结清（finalSettle）：价差 = 累计差额，不是最后一票差额")
    void finalSettleAbsorbsCumulative() {
        FinPayable ap = payable("1000");
        issue(ap, "400", false);
        FinInvoice second = issue(ap, "500", true);

        assertEquals(0, new BigDecimal("-100").compareTo(second.getPriceDiffAmount()));
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("900").compareTo(after.getAmount()));
        assertEquals(0, new BigDecimal("900").compareTo(after.getInvoicedAmount()));
        assertEquals(0, new BigDecimal("-100").compareTo(subjectNet("1404")));
    }

    @Test
    @DisplayName("T10 两票开满：第一票不结清、第二票开满时价差为 0")
    void twoInvoicesFullCoverNoDiff() {
        FinPayable ap = payable("1000");
        issue(ap, "400", false);
        FinInvoice second = issue(ap, "600", false);

        assertEquals(0, BigDecimal.ZERO.compareTo(second.getPriceDiffAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectNet("1404")));
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getAmount()));
    }

    @Test
    @DisplayName("T11 资产负债表「存货」行含 1404 价差")
    void balanceSheetIncludesPriceDiff() {
        BigDecimal before = inventoryRow(balanceSheetService.build(TODAY));
        FinPayable ap = payable("1000");
        issue(ap, "1100", false);
        BigDecimal after = inventoryRow(balanceSheetService.build(TODAY));

        assertEquals(0, new BigDecimal("100").compareTo(after.subtract(before)));
    }

    @Test
    @DisplayName("T12 间接法现金流量把价差算进「存货的减少」")
    void indirectCashFlowIncludesPriceDiff() {
        BigDecimal before = inventoryChange(balanceSheetLessIndirect());
        FinPayable ap = payable("1000");
        issue(ap, "1100", false);
        BigDecimal after = inventoryChange(balanceSheetLessIndirect());

        // 存货增加 100 → 间接法「存货的减少（减：增加）」减少 100
        assertEquals(0, new BigDecimal("-100").compareTo(after.subtract(before)));
    }

    // ---------- 造数与断言 ----------

    private FinPayable payable(String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(PARTNER);
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID + (++seq));
        req.setBizNo("PR-M104");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        req.setBizDate(TODAY.minusDays(10));
        return arapService.ensurePayable(req);
    }

    private FinInvoice issue(FinPayable ap, String amount, boolean finalSettle) {
        InvoiceCreateRequest create = new InvoiceCreateRequest();
        create.setInvoiceType("INPUT");
        create.setTargetId(ap.getId());
        create.setAmount(new BigDecimal(amount));
        FinInvoice inv = invoiceService.create(create);
        InvoiceIssueRequest issueReq = new InvoiceIssueRequest();
        issueReq.setInvoiceNo("M104-" + (++seq));
        issueReq.setInvoiceDate(TODAY);
        issueReq.setFinalSettle(finalSettle);
        return invoiceService.issue(inv.getId(), issueReq);
    }

    private RedInvoiceCreateRequest red(FinInvoice origin, String amount, String remark) {
        RedInvoiceCreateRequest req = new RedInvoiceCreateRequest();
        req.setOriginalInvoiceId(origin.getId());
        req.setAmount(new BigDecimal(amount));
        req.setRemark(remark);
        return req;
    }

    private void issueRed(FinInvoice red, String amount) {
        InvoiceIssueRequest req = new InvoiceIssueRequest();
        req.setInvoiceNo("M104R-" + (++seq));
        req.setInvoiceDate(TODAY);
        invoiceService.issue(red.getId(), req);
    }

    private List<Map<String, Object>> voucherLines(Long invoiceId, String bizType) {
        return jdbc.queryForList("SELECT l.subject_code, l.debit_amount, l.credit_amount "
                + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE v.biz_type = ? AND v.biz_id = ?", bizType, invoiceId);
    }

    private void assertLine(List<Map<String, Object>> lines, String code, String amount, String side) {
        BigDecimal expect = new BigDecimal(amount);
        boolean hit = lines.stream().anyMatch(l -> code.equals(l.get("subject_code"))
                && ("DEBIT".equals(side)
                ? expect.compareTo((BigDecimal) l.get("debit_amount")) == 0
                : expect.compareTo((BigDecimal) l.get("credit_amount")) == 0));
        assertTrue(hit, code + " 应有 " + side + " " + amount + "，实际 " + lines);
    }

    private BigDecimal subjectNet(String code) {
        BigDecimal net = jdbc.queryForObject("SELECT COALESCE(SUM(debit_amount - credit_amount), 0) "
                + "FROM fin_voucher_line WHERE subject_code = ?", BigDecimal.class, code);
        return net == null ? BigDecimal.ZERO : net;
    }

    private BigDecimal inventoryRow(BalanceSheetView view) {
        assertNotNull(view.getRows());
        BalanceSheetRow row = view.getRows().stream()
                .filter(r -> "存货".equals(r.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("资产负债表中没有「存货」行"));
        return row.getEndAmount();
    }

    private CashFlowIndirect balanceSheetLessIndirect() {
        return cashFlowIndirectService.build(TODAY.withDayOfMonth(1), TODAY, BigDecimal.ZERO);
    }

    private BigDecimal inventoryChange(CashFlowIndirect view) {
        CashFlowIndirectRow row = view.getRows().stream()
                .filter(r -> "INVENTORY".equals(r.getKey()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("间接法没有存货变动行"));
        return row.getAmount();
    }
}
