package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.SurchargeRateView;
import com.yichen.finance.dto.TaxPaymentPreviewView;
import com.yichen.finance.dto.TaxPaymentView;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.VatTransferView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinTaxPayment;
import com.yichen.finance.entity.FinVatTransfer;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.finance.service.SurchargeProvisionService;
import com.yichen.finance.service.SurchargeRateService;
import com.yichen.finance.service.TaxPaymentService;
import com.yichen.finance.service.VatFilingService;
import com.yichen.finance.service.VatTransferService;
import com.yichen.framework.config.TenantContext;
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
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M149 税款缴纳（设计见 {@code docs/tax-payment-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D2/D3 月末结转把 2221-01/02 的期间净额轧差转入 2221-06，留抵时差额在借方；</li>
 *   <li>D4 结转金额取 M147 底稿，不重算；<b>结转凭证必须从底稿取数里排除</b>，否则销项被自己冲成 0；</li>
 *   <li>D5 缴纳按科目余额驱动、四项各自不超余额；四项全 0 直接拒（坑 35/60）；</li>
 *   <li>D7 反结转在 2221-06 已被缴纳时拒绝，要求先作废缴纳单；</li>
 *   <li>D8 附加税率配置单行/租户，计提页取配置作默认值、单据仍落快照。</li>
 * </ul>
 *
 * <p>造数走手工凭证（与 {@code SurchargeProvisionTest} 同款）：应纳额的口径已由 {@code VatFilingTest}
 * 锁死，这里只关心「结转/缴纳把余额搬到哪里」。
 */
class TaxPaymentTest extends PostgresIntegrationTest {

    private static final String PERIOD = YearMonth.now().toString();
    private static final AtomicLong BIZ_ID = new AtomicLong(9_149_000L);

    @Autowired private VatTransferService transferService;
    @Autowired private TaxPaymentService paymentService;
    @Autowired private SurchargeProvisionService surchargeService;
    @Autowired private SurchargeRateService rateService;
    @Autowired private VatFilingService vatFilingService;
    @Autowired private FinanceService financeService;
    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private CashFlowService cashFlowService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 结转主干

    @Test
    @DisplayName("T1 销 481 / 进 247 → 结转单应纳 234，凭证 3 行：借 2221-02、贷 2221-01、贷 2221-06")
    void transferMovesNetToUnpaid() {
        outputVat("481");
        inputVat("247");

        VatTransferView p = transferService.preview(PERIOD);
        assertMoney("481.0000", p.getOutputNet());
        assertMoney("247.0000", p.getInputNet());
        assertMoney("234.0000", p.getPayable());
        assertFalse(p.isSkipped());
        assertNull(p.getExistingDocId());

        VatTransferView doc = transferService.transfer(PERIOD, "月末结转");
        assertEquals(FinVatTransfer.STATUS_POSTED, doc.getStatus());
        assertNotNull(doc.getDocNo());
        assertNotNull(doc.getVoucherNo(), "必须出凭证");
        assertMoney("234.0000", doc.getCreditAmount(), "转入 2221-06 的额度");

        Long vid = doc.getVoucherId();
        assertEquals(3, lines(vid).size(), "销项 / 进项 / 未交增值税 三行");
        assertMoney("481.0000", line(vid, "2221-02", true), "借 销项净额（清零销项）");
        assertMoney("0", line(vid, "2221-02", false));
        assertMoney("247.0000", line(vid, "2221-01", false), "贷 进项净额（清零进项）");
        assertMoney("234.0000", line(vid, "2221-06", false), "贷 未交增值税");
        assertMoney("481.0000", debitTotal(vid));
        assertMoney("481.0000", creditTotal(vid));

        assertMoney("0", accountBalance("2221-01"), "进项期间净额归零");
        assertMoney("0", accountBalance("2221-02"), "销项期间净额归零");
        assertMoney("-234.0000", accountBalance("2221-06"), "贷方 234（负债）");
    }

    @Test
    @DisplayName("T2 结转凭证必须从申报底稿排除：结转后底稿仍是 481 / 247 / 234，不是 0")
    void filingUnchangedAfterTransfer() {
        outputVat("481");
        inputVat("247");
        transferService.transfer(PERIOD, null);

        VatFilingView vat = vatFilingService.view(PERIOD);
        assertMoney("481.0000", vat.getOutputNet(), "销项不能被自己的结转凭证冲成 0");
        assertMoney("247.0000", vat.getInputNet());
        assertMoney("234.0000", vat.getPayable());
    }

    @Test
    @DisplayName("T3 同期间重复结转 → 30002，提示已有结转单")
    void duplicateTransferRejected() {
        outputVat("100");
        VatTransferView first = transferService.transfer(PERIOD, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> transferService.transfer(PERIOD, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(first.getDocNo()), "消息要点名已有单号");
        assertEquals(1, count("SELECT COUNT(*) FROM fin_vat_transfer WHERE deleted = FALSE"));

        VatTransferView p = transferService.preview(PERIOD);
        assertEquals(first.getId(), p.getExistingDocId());
    }

    @Test
    @DisplayName("T4 留抵（进 100 无销项）→ 差额在借方：借 2221-06 100、贷 2221-01 100")
    void creditCarryForward() {
        inputVat("100");

        VatTransferView p = transferService.preview(PERIOD);
        assertMoney("-100.0000", p.getPayable(), "留抵为负");

        VatTransferView doc = transferService.transfer(PERIOD, null);
        Long vid = doc.getVoucherId();
        assertMoney("100.0000", line(vid, "2221-06", true), "留抵记 2221-06 借方");
        assertMoney("100.0000", line(vid, "2221-01", false));
        assertEquals(2, lines(vid).size(), "销项为 0 不拼行（坑 35）");
        assertMoney("100.0000", debitTotal(vid));
        assertMoney("100.0000", creditTotal(vid));
        assertMoney("100.0000", accountBalance("2221-06"), "借方余额 = 可抵扣留抵");
    }

    @Test
    @DisplayName("T5 期间零业务 → skipped + 原因，不建单不出凭证")
    void skipWhenNothingToTransfer() {
        VatTransferView p = transferService.preview(PERIOD);
        assertTrue(p.isSkipped());
        assertNotNull(p.getReason());

        VatTransferView doc = transferService.transfer(PERIOD, null);
        assertTrue(doc.isSkipped());
        assertEquals(0, count("SELECT COUNT(*) FROM fin_vat_transfer WHERE deleted = FALSE"));
    }

    // ------------------------------------------------------------ 2 反结转

    @Test
    @DisplayName("T6 反结转：红冲凭证换 bizType，2221-06 与 01/02 全部回到原样，底稿不变")
    void reverseTransfer() {
        outputVat("481");
        inputVat("247");
        VatTransferView doc = transferService.transfer(PERIOD, null);

        VatTransferView reversed = transferService.reverse(doc.getId(), "数字不对");
        assertEquals(FinVatTransfer.STATUS_REVERSED, reversed.getStatus());
        assertNotNull(reversed.getReversedVoucherNo());
        assertNotNull(reversed.getReversedDate());

        Long rvid = reversed.getReversedVoucherId();
        assertMoney("481.0000", line(rvid, "2221-02", false), "红冲改贷销项");
        assertMoney("247.0000", line(rvid, "2221-01", true), "红冲改借进项");
        assertMoney("234.0000", line(rvid, "2221-06", true), "红冲改借未交增值税");
        assertMoney("481.0000", debitTotal(rvid));
        assertMoney("481.0000", creditTotal(rvid));

        assertMoney("247.0000", accountBalance("2221-01"), "进项回到借 247");
        assertMoney("-481.0000", accountBalance("2221-02"), "销项回到贷 481");
        assertMoney("0", accountBalance("2221-06"), "未交增值税归零");
        assertMoney("234.0000", vatFilingService.view(PERIOD).getPayable());

        assertEquals(2, count("SELECT COUNT(*) FROM fin_voucher WHERE deleted = FALSE "
                + "AND biz_type IN ('VAT_TRANSFER', 'VAT_TRANSFER_REVERSAL')"),
                "反做必须换 bizType（坑 206）");
    }

    @Test
    @DisplayName("T7 反结转两次 → 30002")
    void doubleReverseRejected() {
        outputVat("100");
        VatTransferView doc = transferService.transfer(PERIOD, null);
        transferService.reverse(doc.getId(), null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> transferService.reverse(doc.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已作废"));
    }

    // ------------------------------------------------------------ 3 缴纳

    @Test
    @DisplayName("T8 缴纳 234 + 附加 28.08：凭证 5 行，贷 1002 合计 262.08，四项余额归零")
    void payVatAndSurcharge() {
        outputVat("481");
        inputVat("247");
        transferService.transfer(PERIOD, null);
        surchargeService.generate(PERIOD, null, "月末计提");

        TaxPaymentPreviewView p = paymentService.preview(PERIOD);
        assertMoney("234.0000", p.getVatBalance(), "2221-06 贷方余额");
        assertMoney("16.3800", p.getCityBalance());
        assertMoney("7.0200", p.getEduBalance());
        assertMoney("4.6800", p.getLocalEduBalance());
        assertMoney("262.0800", p.getAvailableTotal());
        assertTrue(p.isTransferred());
        assertNotNull(p.getTransferDocNo());
        assertMoney("234.0000", p.getPayableFromFiling());
        assertMoney("0", p.getPaidTotal(), "还没缴过");

        TaxPaymentView doc = paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_BANK,
                new BigDecimal("234"), new BigDecimal("16.38"), new BigDecimal("7.02"),
                new BigDecimal("4.68"), null, "银行转账");
        assertEquals(FinTaxPayment.STATUS_POSTED, doc.getStatus());
        assertMoney("262.08", doc.getTotalAmount());
        assertNotNull(doc.getVoucherNo());

        Long vid = doc.getVoucherId();
        assertEquals(5, lines(vid).size(), "四项应交 + 贷银行 = 5 行");
        assertMoney("234.0000", line(vid, "2221-06", true));
        assertMoney("16.3800", line(vid, "2221-03", true));
        assertMoney("7.0200", line(vid, "2221-04", true));
        assertMoney("4.6800", line(vid, "2221-05", true));
        assertMoney("262.0800", line(vid, "1002", false), "贷 银行存款");
        assertMoney("262.0800", debitTotal(vid));
        assertMoney("262.0800", creditTotal(vid));

        assertMoney("0", accountBalance("2221-06"));
        assertMoney("0", accountBalance("2221-03"));
        assertMoney("0", accountBalance("2221-04"));
        assertMoney("0", accountBalance("2221-05"));
        assertMoney("-262.0800", accountBalance("1002"), "贷 银行存款 262.08（贷方为负）");

        TaxPaymentPreviewView after = paymentService.preview(PERIOD);
        assertMoney("262.0800", after.getPaidTotal());
        assertMoney("0", after.getAvailableTotal(), "缴完没有可缴余额");
    }

    @Test
    @DisplayName("T9 缴纳超额 → 30002，点名科目与余额")
    void overPayRejected() {
        outputVat("100");
        transferService.transfer(PERIOD, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_BANK,
                        new BigDecimal("150"), null, null, null, null, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("2221-06"));
        assertEquals(0, count("SELECT COUNT(*) FROM fin_tax_payment WHERE deleted = FALSE"));
    }

    @Test
    @DisplayName("T10 四项全 0 → 10001，不建单不出凭证（坑 35/60）")
    void zeroPaymentRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_CASH,
                        BigDecimal.ZERO, null, BigDecimal.ZERO, null, null, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, count("SELECT COUNT(*) FROM fin_tax_payment WHERE deleted = FALSE"));
    }

    @Test
    @DisplayName("T11 只缴部分附加税（增值税为 0）→ 凭证不拼 2221-06 行，城建税剩一半")
    void paySurchargeOnly() {
        outputVat("200");
        surchargeService.generate(PERIOD, null, null);
        assertMoney("14.0000", accountBalance("2221-03").negate(), "城建 200×7% = 14");

        TaxPaymentView doc = paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_CASH,
                null, new BigDecimal("7.00"), new BigDecimal("3.00"), new BigDecimal("2.00"), null, null);
        Long vid = doc.getVoucherId();
        assertMoney("0", line(vid, "2221-06", true), "增值税 0 不拼行");
        assertEquals(4, lines(vid).size(), "三项附加 + 贷现金");
        assertMoney("12.0000", line(vid, "1001", false));
        assertMoney("12.0000", debitTotal(vid));
        assertMoney("-7.0000", accountBalance("2221-03"), "城建税还剩 7.00 未缴（14 − 7）");
        assertMoney("-3.0000", accountBalance("2221-04"), "教育费附加还剩 3.00（6 − 3）");
    }

    @Test
    @DisplayName("T12 反缴纳：红冲凭证换 bizType，余额回到缴前")
    void reversePayment() {
        outputVat("200");
        transferService.transfer(PERIOD, null);
        TaxPaymentView doc = paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_BANK,
                new BigDecimal("200"), null, null, null, null, null);
        assertMoney("0", accountBalance("2221-06"));

        TaxPaymentView reversed = paymentService.reverse(doc.getId(), "银行退回");
        assertEquals(FinTaxPayment.STATUS_REVERSED, reversed.getStatus());
        assertNotNull(reversed.getReversedVoucherNo());
        assertMoney("-200.0000", accountBalance("2221-06"), "未交增值税回到贷方 200");

        Long rvid = reversed.getReversedVoucherId();
        assertMoney("200.0000", line(rvid, "1002", true), "红冲借回银行");
        assertMoney("200.0000", line(rvid, "2221-06", false), "红冲贷回未交增值税");
        assertEquals(2, count("SELECT COUNT(*) FROM fin_voucher WHERE deleted = FALSE "
                + "AND biz_type IN ('TAX_PAYMENT', 'TAX_PAYMENT_REVERSAL')"));
    }

    @Test
    @DisplayName("T13 已缴纳后反结转 → 30002，要求先作废缴纳单")
    void cannotReverseTransferAfterPaid() {
        outputVat("234");
        VatTransferView doc = transferService.transfer(PERIOD, null);
        paymentService.pay(PERIOD, LocalDate.now(), FinTaxPayment.METHOD_BANK,
                new BigDecimal("234"), null, null, null, null, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> transferService.reverse(doc.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("税款缴纳单"), "必须提示先作废缴纳单");
        assertMoney("0", accountBalance("2221-06"), "拒绝后余额未被改动");
    }

    // ------------------------------------------------------------ 4 关账检查

    @Test
    @DisplayName("T14 关账检查 VAT_NOT_TRANSFERRED：未结转 fail，结转后 pass；结转金额变旧也要 fail")
    void periodCloseCheck() {
        outputVat("100");
        PeriodCloseCheckItemView before = check(VAT_NOT_TRANSFERRED);
        assertFalse(before.isPassed(), "有应纳却未结转");
        assertEquals(1, before.getCount());

        VatTransferView doc = transferService.transfer(PERIOD, null);
        assertTrue(check(VAT_NOT_TRANSFERRED).isPassed());

        // 结转后又补销项 → 底稿应纳变了，结转单记的还是旧数
        outputVat("50");
        PeriodCloseCheckItemView stale = check(VAT_NOT_TRANSFERRED);
        assertFalse(stale.isPassed(), "底稿 150 与结转单 100 不一致，要重转");
        assertMoney("50.0000", stale.getAmount());
        assertTrue(stale.getSummary().contains(doc.getDocNo()), "消息要点名已有结转单，方便用户去作废");
    }

    @Test
    @DisplayName("T15 零业务期间关账检查 pass")
    void periodCloseCheckPassWhenNoVat() {
        assertTrue(check(VAT_NOT_TRANSFERRED).isPassed());
    }

    // ------------------------------------------------------------ 5 税率配置

    @Test
    @DisplayName("T16 税率配置：未配置返回 7%/3%/2%，保存后生效且落计提默认值")
    void surchargeRateConfig() {
        SurchargeRateView d = rateService.view();
        assertMoney("0.070000", d.getCityRate());
        assertMoney("0.030000", d.getEduRate());
        assertMoney("0.020000", d.getLocalEduRate());
        assertFalse(d.isConfigured());

        rateService.save(new BigDecimal("0.05"), new BigDecimal("0.03"), new BigDecimal("0.02"));
        SurchargeRateView saved = rateService.view();
        assertTrue(saved.isConfigured());
        assertMoney("0.050000", saved.getCityRate());

        // 计提页取配置：应纳 200 → 城建 10.00（5%），总 20.00（10+6+4）
        outputVat("200");
        assertEquals(0, surchargeService.preview(PERIOD, null).getCityRate()
                .compareTo(new BigDecimal("0.05")), "默认值来自配置，不再是 7%");
        assertMoney("10.0000", surchargeService.preview(PERIOD, null).getCityTax());
        assertMoney("20.0000", surchargeService.preview(PERIOD, null).getTotalAmount());

        // 显式传参优先于配置
        assertMoney("14.0000", surchargeService.preview(PERIOD, new BigDecimal("0.07")).getCityTax());
    }

    @Test
    @DisplayName("T17 非法城建税率（3%）→ 10001；教育附加超 10% → 10001")
    void invalidRateRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> rateService.save(new BigDecimal("0.03"), null, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());

        BusinessException e2 = assertThrows(BusinessException.class,
                () -> rateService.save(null, new BigDecimal("0.20"), null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e2.getCode());
    }

    @Test
    @DisplayName("T18 配置按租户隔离：第二次保存走更新而不是插新行")
    void rateConfigIsSingleRow() {
        rateService.save(new BigDecimal("0.05"), null, null);
        rateService.save(new BigDecimal("0.01"), null, null);
        assertEquals(1, count("SELECT COUNT(*) FROM fin_surcharge_rate WHERE deleted = FALSE"));
        assertMoney("0.010000", rateService.view().getCityRate());
    }

    // ------------------------------------------------------------ 6 报表口径（R3 / R4 反证落点）

    @Test
    @DisplayName("T19 结转未缴：资产负债表应交税费 234 且 balanced，漏列 2221-06 会少 234 导致不平")
    void balanceSheetAfterTransfer() {
        outputVat("481");
        inputVat("247");
        transferService.transfer(PERIOD, null);

        BalanceSheetView bs = balanceSheetService.build(LocalDate.now());
        BigDecimal tax = bs.getRows().stream()
                .filter(r -> "应交税费".equals(r.getName()))
                .findFirst().orElseThrow(() -> new AssertionError("资负表没有应交税费行"))
                .getEndAmount();
        assertMoney("234.0000", tax, "结转后负债挂在 2221-06，漏列就从表里消失");
        assertTrue(bs.getBalanced(), "应交税费少 234 会让资负表不平");
        assertTrue(bs.getUnmapped().isEmpty(), "2221-06 不能落到未映射行");
    }

    @Test
    @DisplayName("T20 间接法：2202 247 + 2221-06 234 都记「经营性应付」481，「其他」为 0；漏列 06 会把它甩进其他")
    void indirectCashFlowAfterTransfer() {
        outputVat("481");
        inputVat("247");
        transferService.transfer(PERIOD, null);

        YearMonth ym = YearMonth.now();
        CashFlowIndirect v = cashFlowService.report(ym.atDay(1), ym.atEndOfMonth()).getIndirect();
        assertNotNull(v);
        assertMoney("481.0000", row(v, "AP"), "AP = 2202 的 247 + 2221-06 的 234（AP_CODES 必须含 06）");
        assertMoney("0", row(v, "OTHER"), "2221 系列与 2202 都已归好类，不该再有「其他」调节项");
        assertMoney("-481.0000", row(v, "AR"), "借 1122 481 = 应收增加");
        assertMoney("0", row(v, "OPERATING_NET"), "应收与应付同增 481，经营净额不变");
        assertTrue(v.getReconciled(), "没有现金业务时两种方法应自洽（diff=0）");
    }

    // ------------------------------------------------------------ 辅助

    private static final String VAT_NOT_TRANSFERRED = "VAT_NOT_TRANSFERRED";

    /** 销项：借 1122 / 贷 2221-02，金额即销项税额 */
    private void outputVat(String amount) {
        post(LocalDate.now(), "销项 " + amount,
                entry("销项税", "1122", amount, "0"),
                entry("销项税", "2221-02", "0", amount));
    }

    /** 进项：借 2221-01 / 贷 2202，金额即进项税额 */
    private void inputVat(String amount) {
        post(LocalDate.now(), "进项 " + amount,
                entry("进项税", "2221-01", amount, "0"),
                entry("进项税", "2202", "0", amount));
    }

    private void post(LocalDate date, String remark, VoucherPostRequest.Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.MANUAL_ADJUST.name());
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M149-" + req.getBizId());
        req.setVoucherDate(date);
        req.setRemark(remark);
        req.setLines(List.of(lines));
        financeService.post(req);
    }

    private VoucherPostRequest.Line entry(String summary, String subject, String debit, String credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subject);
        l.setDebitAmount(new BigDecimal(debit));
        l.setCreditAmount(new BigDecimal(credit));
        return l;
    }

    private List<Map<String, Object>> lines(Long voucherId) {
        return jdbc.queryForList("SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line "
                + "WHERE voucher_id = ? ORDER BY subject_code", voucherId);
    }

    private BigDecimal line(Long voucherId, String subject, boolean debit) {
        String col = debit ? "debit_amount" : "credit_amount";
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Object> row : lines(voucherId)) {
            if (subject.equals(row.get("subject_code"))) {
                sum = sum.add((BigDecimal) row.get(col));
            }
        }
        return sum;
    }

    private BigDecimal debitTotal(Long voucherId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Object> row : lines(voucherId)) {
            sum = sum.add((BigDecimal) row.get("debit_amount"));
        }
        return sum;
    }

    private BigDecimal creditTotal(Long voucherId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Object> row : lines(voucherId)) {
            sum = sum.add((BigDecimal) row.get("credit_amount"));
        }
        return sum;
    }

    /** 科目余额（借正贷负，与 subjectBalance 同口径） */
    private BigDecimal accountBalance(String subject) {
        BigDecimal v = jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0) FROM fin_voucher_line l "
                        + "JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.deleted = FALSE AND l.subject_code = ?", BigDecimal.class, subject);
        return v == null ? BigDecimal.ZERO : v;
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    /** 间接法某一行金额（key 见 {@code CashFlowIndirectRow}） */
    private BigDecimal row(CashFlowIndirect v, String key) {
        return v.getRows().stream()
                .filter(r -> key.equals(r.getKey()))
                .map(r -> r.getAmount() == null ? BigDecimal.ZERO : r.getAmount())
                .findFirst()
                .orElseThrow(() -> new AssertionError("间接法没有 " + key + " 行"));
    }

    private PeriodCloseCheckItemView check(String code) {        return checklistService.check(PERIOD).getItems().stream()
                .filter(i -> code.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("关账清单里没有 " + code));
    }

    private static void assertMoney(String expect, BigDecimal actual, String... note) {
        assertEquals(0, new BigDecimal(expect).compareTo(actual == null ? BigDecimal.ZERO : actual),
                (note.length == 0 ? "" : note[0] + "：") + "期望 " + expect + " 实际 " + actual);
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("fin:tax-payment"),
                                new SimpleGrantedAuthority("fin:tax-payment:post"),
                                new SimpleGrantedAuthority("fin:surcharge"),
                                new SimpleGrantedAuthority("fin:surcharge:post"),
                                new SimpleGrantedAuthority("fin:report"))));
    }
}
