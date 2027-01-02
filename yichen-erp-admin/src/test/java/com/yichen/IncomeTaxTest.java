package com.yichen;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.IncomeTaxPreviewView;
import com.yichen.finance.dto.IncomeTaxView;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.ProfitStatementRow;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.TaxPaymentPreviewView;
import com.yichen.finance.dto.TaxPaymentView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinIncomeTax;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.IncomeTaxService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.finance.service.ProfitStatementService;
import com.yichen.finance.service.TaxPaymentService;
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
 * M150 企业所得税季度预缴（设计见 {@code docs/income-tax-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D1 基数取利润表「三、利润总额」本年累计，不自己算收入减成本；</li>
 *   <li>D3 应纳税额 = max(0, 利润) × 税率，四舍五入到分；亏损不预缴不出凭证；</li>
 *   <li>D4 本次应预缴 = 年累计应纳 − 本年已预缴（<b>累计口径</b>，同季第二季度预览必须按累计减，
 *       而不是「本季利润 × 税率」——这一条是 R1 的反向验证点）；</li>
 *   <li>D5 税率随单快照，改税率不影响已出单据；</li>
 *   <li>D6 凭证借 6801 / 贷 2221-07，0 金额不拼行（坑 35）；</li>
 *   <li>D7 缴纳复用 fin_tax_payment 第五项，2221-07 超额要按税种给对应提示；</li>
 *   <li>D8 反做换 bizType 红冲（坑 206），作废日期单独存列（坑 63）；</li>
 *   <li>D9 关账检查只在季末月判，非季末月直接 pass。</li>
 * </ul>
 *
 * <p>造数走手工凭证：借 1002 银行 / 贷 6001 主营业务收入（利润总额 = 收入，无成本），
 * 与 {@code ProfitStatementTest} 同款；利润表口径本身已被该类锁死，这里只关心所得税的算式与落点。
 */
class IncomeTaxTest extends PostgresIntegrationTest {

    /** 当前期间（2027-01，Q1 季初月；季末月 = 2027-03） */
    private static final String PERIOD = YearMonth.now().toString();
    private static final String QUARTER_END_PERIOD = YearMonth.now().withMonth(3).toString();
    private static final String NEXT_QUARTER_PERIOD = YearMonth.now().plusMonths(3).toString();
    private static final AtomicLong BIZ_ID = new AtomicLong(9_150_000L);

    @Autowired private IncomeTaxService incomeTaxService;
    @Autowired private TaxPaymentService paymentService;
    @Autowired private ProfitStatementService profitStatementService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private FinanceService financeService;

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

    // ------------------------------------------------------------ 1 预览算式

    @Test
    @DisplayName("T1 利润总额 1971.92 × 25% = 应纳 492.98，本次 492.98（无已预缴）")
    void previewComputesFromYtdProfit() {
        profit("1971.92");

        IncomeTaxPreviewView p = incomeTaxService.preview(PERIOD, null);
        assertEquals(QUARTER_END_PERIOD, p.getPeriod(), "入参任意月要规范化到季末月");
        assertTrue(p.getQuarter().endsWith("Q1"));
        assertMoney("1971.92", p.getYearProfit());
        assertMoney("1971.92", p.getTaxableProfit());
        assertMoney("0.250000", p.getTaxRate());
        assertMoney("492.98", p.getTaxAmount());
        assertMoney("0", p.getProvisionedBefore());
        assertMoney("492.98", p.getCurrentAmount());
        assertMoney("0", p.getPayableBalance(), "2221-07 还没记账");
        assertFalse(p.isSkipped());
        assertNull(p.getExistingDocId());
    }

    @Test
    @DisplayName("T2 亏损不预缴：利润 -500 → 税基 0、skipped，generate 不落库不出凭证")
    void lossMakesSkipped() {
        expense("500");

        IncomeTaxPreviewView p = incomeTaxService.preview(PERIOD, null);
        assertMoney("-500", p.getYearProfit());
        assertMoney("0", p.getTaxableProfit());
        assertTrue(p.isSkipped());
        assertTrue(p.getReason().contains("亏损"), p.getReason());
        assertMoney("0", p.getCurrentAmount());

        IncomeTaxView doc = incomeTaxService.generate(PERIOD, null, null);
        assertNull(doc.getId(), "skipped 不建单");
        assertMoney("0", doc.getCurrentAmount());
        assertEquals(0, count("SELECT COUNT(*) FROM fin_income_tax WHERE deleted = FALSE"));
        assertEquals(0, count("SELECT COUNT(*) FROM fin_voucher_line WHERE subject_code = '6801'"));
    }

    // ------------------------------------------------------------ 2 计提与凭证

    @Test
    @DisplayName("T3 计提：IT 单 + 凭证 2 行（借 6801 / 贷 2221-07），利润表净利润 1478.94")
    void generatePostsVoucher() {
        profit("1971.92");

        IncomeTaxView doc = incomeTaxService.generate(PERIOD, null, "Q1 预缴");
        assertEquals(FinIncomeTax.STATUS_POSTED, doc.getStatus());
        assertTrue(doc.getDocNo().startsWith("IT"), doc.getDocNo());
        assertEquals(QUARTER_END_PERIOD, doc.getPeriod());
        assertNotNull(doc.getVoucherNo(), "必须出凭证");
        assertMoney("492.98", doc.getCurrentAmount());
        assertMoney("1971.92", doc.getYearProfit());

        Long vid = doc.getVoucherId();
        assertEquals(2, lines(vid).size(), "6801 / 2221-07 两行");
        assertMoney("492.98", line(vid, "6801", true), "借 所得税费用");
        assertMoney("492.98", line(vid, "2221-07", false), "贷 应交企业所得税");
        assertMoney("492.98", debitTotal(vid));
        assertMoney("492.98", creditTotal(vid));
        assertEquals(VoucherBizType.INCOME_TAX_PROVISION.name(), bizType(vid));

        // 利润表：所得税费用与净利润立刻跟着变（这是 6801 的第一条记账来源）
        ProfitStatementView ps = profitStatementService.build(
                LocalDate.now().withDayOfYear(1), LocalDate.now(), false);
        assertMoney("492.98", rowOf(ps, "INCOME_TAX"));
        assertMoney("1478.94", rowOf(ps, "NET_PROFIT"));
        assertMoney("1971.92", rowOf(ps, "TOTAL_PROFIT"));
    }

    @Test
    @DisplayName("T4 R1 反证：下一季度预览按「累计应纳 − 已预缴」= 0，不是再缴一遍 492.98")
    void nextQuarterUsesCumulativeMinusProvisioned() {
        profit("1971.92");
        incomeTaxService.generate(PERIOD, null, null);

        // 2027-04（Q2）：本年利润仍是 1971.92（本年累计），已预缴 492.98 → 本次 0
        IncomeTaxPreviewView q2 = incomeTaxService.preview(NEXT_QUARTER_PERIOD, null);
        assertTrue(q2.getQuarter().endsWith("Q2"));
        assertMoney("1971.92", q2.getYearProfit(), "仍是本年累计，不是本季利润");
        assertMoney("492.98", q2.getTaxAmount());
        assertMoney("492.98", q2.getProvisionedBefore(), "Q1 已预缴要减掉");
        assertMoney("0", q2.getCurrentAmount());
        assertTrue(q2.isSkipped());
        assertTrue(q2.getReason().contains("已预缴"), q2.getReason());

        IncomeTaxView skip = incomeTaxService.generate(NEXT_QUARTER_PERIOD, null, null);
        assertNull(skip.getId(), "已缴足不建单");
        assertEquals(1, count("SELECT COUNT(*) FROM fin_income_tax WHERE deleted = FALSE"), "仍只有 Q1 一张");
    }

    @Test
    @DisplayName("T5 同季度第二张被拒：30002 点名已有单号")
    void sameQuarterTwiceRejected() {
        profit("1000");
        IncomeTaxView first = incomeTaxService.generate(PERIOD, null, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> incomeTaxService.generate(PERIOD, null, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(first.getDocNo()), e.getMessage());
    }

    @Test
    @DisplayName("T13 台账按「所属期间」查：季初月 2027-01 也能查到本季度单（单据存季末月，坑 58 同族）")
    void listNormalizesPeriodToQuarterEnd() {
        profit("1000");
        IncomeTaxView doc = incomeTaxService.generate(PERIOD, null, null);
        assertEquals(QUARTER_END_PERIOD, doc.getPeriod(), "单据落库是季末月");

        // 页面默认「本月」= 季初月：不归一化就会显示「还没有做过所得税预缴」而实际有单
        IPage<IncomeTaxView> byApplyMonth = incomeTaxService.list(PERIOD, null, 1, 20);
        assertEquals(1, byApplyMonth.getTotal(), "季初月必须能看到本季度单");
        assertEquals(doc.getDocNo(), byApplyMonth.getRecords().get(0).getDocNo());

        IPage<IncomeTaxView> byQuarterEnd = incomeTaxService.list(QUARTER_END_PERIOD, null, 1, 20);
        assertEquals(1, byQuarterEnd.getTotal(), "季末月同一口径");

        IPage<IncomeTaxView> other = incomeTaxService.list(NEXT_QUARTER_PERIOD, null, 1, 20);
        assertEquals(0, other.getTotal(), "别的季度查不到本季度单");
    }

    // ------------------------------------------------------------ 3 反做

    @Test
    @DisplayName("T6 反做：红冲凭证 2 行借贷互换、换 bizType、6801 归零，重复作废 30002")
    void reversePostsOppositeVoucher() {
        profit("1971.92");
        IncomeTaxView doc = incomeTaxService.generate(PERIOD, null, null);

        IncomeTaxView reversed = incomeTaxService.reverse(doc.getId(), "算错了");
        assertEquals(FinIncomeTax.STATUS_REVERSED, reversed.getStatus());
        assertNotNull(reversed.getReversedVoucherNo());
        assertNotNull(reversed.getReversedDate());
        assertTrue(reversed.getRemark().contains("作废：算错了"));

        Long rv = reversed.getReversedVoucherId();
        assertEquals(2, lines(rv).size());
        assertMoney("492.98", line(rv, "6801", false), "贷 所得税费用（冲回）");
        assertMoney("492.98", line(rv, "2221-07", true), "借 应交企业所得税");
        assertEquals(VoucherBizType.INCOME_TAX_PROVISION_REVERSAL.name(), bizType(rv));

        assertMoney("0", accountBalance("6801"));
        assertMoney("0", accountBalance("2221-07"));
        // 利润表回到「所得税费用 0、净利润 = 利润总额」
        ProfitStatementView ps = profitStatementService.build(
                LocalDate.now().withDayOfYear(1), LocalDate.now(), false);
        assertMoney("0", rowOf(ps, "INCOME_TAX"));
        assertMoney("1971.92", rowOf(ps, "NET_PROFIT"));

        BusinessException e = assertThrows(BusinessException.class,
                () -> incomeTaxService.reverse(doc.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已作废"), e.getMessage());
    }

    // ------------------------------------------------------------ 4 关账检查

    @Test
    @DisplayName("T7 关账检查只在季末月判：非季末 pass，季末月未计提 WARN 492.98")
    void checkOnlyAtQuarterEnd() {
        profit("1971.92");

        // 2027-02 不是季末月 → 不适用
        PeriodCloseCheckItemView feb = check("INCOME_TAX_NOT_PROVISIONED", YearMonth.now().plusMonths(1).toString());
        assertTrue(feb.isPassed(), "非季末月不该红");

        // 2027-03 季末月 → 未预缴，WARN + 金额
        PeriodCloseCheckItemView mar = check("INCOME_TAX_NOT_PROVISIONED", QUARTER_END_PERIOD);
        assertFalse(mar.isPassed());
        assertEquals("WARN", mar.getSeverity());
        assertMoney("492.98", mar.getAmount());
        assertTrue(mar.getSummary().contains("未预缴企业所得税"), mar.getSummary());
    }

    @Test
    @DisplayName("T8 已预缴则季末月 pass；作废后重新变红（判据是「应纳额对不对」）")
    void checkPassesAfterProvision() {
        profit("1971.92");
        IncomeTaxView doc = incomeTaxService.generate(PERIOD, null, null);

        PeriodCloseCheckItemView ok = check("INCOME_TAX_NOT_PROVISIONED", QUARTER_END_PERIOD);
        assertTrue(ok.isPassed(), "已预缴应放行");

        incomeTaxService.reverse(doc.getId(), null);
        PeriodCloseCheckItemView again = check("INCOME_TAX_NOT_PROVISIONED", QUARTER_END_PERIOD);
        assertFalse(again.isPassed(), "作废后又欠着了");
    }

    // ------------------------------------------------------------ 5 税率

    @Test
    @DisplayName("T9 税率随单快照：小微 5% 出单后，下季度预览退回快照 5%；非法率 10001")
    void rateSnapshotAndOverride() {
        profit("1971.92");

        IncomeTaxPreviewView at5 = incomeTaxService.preview(PERIOD, new BigDecimal("0.05"));
        assertMoney("98.60", at5.getTaxAmount(), "1971.92 × 5% = 98.596 → 98.60");

        IncomeTaxView doc = incomeTaxService.generate(PERIOD, new BigDecimal("0.05"), null);
        assertMoney("0.050000", doc.getTaxRate());

        // 不传税率时退回「最近一张有效单的快照」，不是猛退回 25%
        IncomeTaxPreviewView next = incomeTaxService.preview(NEXT_QUARTER_PERIOD, null);
        assertMoney("0.050000", next.getTaxRate());
        assertMoney("98.60", next.getTaxAmount());

        BusinessException e = assertThrows(BusinessException.class,
                () -> incomeTaxService.preview(PERIOD, new BigDecimal("1.5")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("所得税率"), e.getMessage());
    }

    // ------------------------------------------------------------ 6 缴纳第五项

    @Test
    @DisplayName("T10 缴纳第五项：2221-07 余额进「可缴合计」，缴清后凭证 2 行、余额归 0")
    void paymentClearsPayable() {
        profit("1971.92");
        incomeTaxService.generate(PERIOD, null, null);

        TaxPaymentPreviewView p = paymentService.preview(PERIOD);
        assertMoney("492.98", p.getIncomeTaxBalance());
        assertMoney("492.98", p.getAvailableTotal(), "可缴合计要含所得税");

        TaxPaymentView paid = paymentService.pay(PERIOD, LocalDate.now(), "BANK",
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("492.98"), "Q1 所得税");
        assertMoney("492.98", paid.getIncomeTaxAmount());
        assertMoney("492.98", paid.getTotalAmount());
        assertMoney("0", paid.getVatAmount());

        Long vid = paid.getVoucherId();
        assertEquals(2, lines(vid).size(), "只缴所得税 → 2221-07 + 1002 两行");
        assertMoney("492.98", line(vid, "2221-07", true), "借 应交企业所得税");
        assertMoney("492.98", line(vid, "1002", false), "贷 银行存款");
        assertEquals(VoucherBizType.TAX_PAYMENT.name(), bizType(vid));

        assertMoney("0", accountBalance("2221-07"), "缴清");
        assertMoney("492.98", paymentService.preview(PERIOD).getPaidIncomeTax());
        assertMoney("0", paymentService.preview(PERIOD).getIncomeTaxBalance());
    }

    @Test
    @DisplayName("T11 所得税超额被拒：30002 且提示去做季度预缴（不提示月末结转）")
    void paymentExceedingRejected() {
        profit("1971.92");
        incomeTaxService.generate(PERIOD, null, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> paymentService.pay(PERIOD, LocalDate.now(), "BANK",
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        new BigDecimal("500"), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("应交企业所得税"), e.getMessage());
        assertTrue(e.getMessage().contains("季度预缴"), e.getMessage());
        assertFalse(e.getMessage().contains("月末结转"), "所得税不该提示做增值税结转：" + e.getMessage());
    }

    // ------------------------------------------------------------ 7 报表联动

    @Test
    @DisplayName("T12 资负表应交税费含 2221-07 且仍平衡；间接法能认出这个应交科目")
    void balanceSheetIncludesPayable() {
        profit("1971.92");
        incomeTaxService.generate(PERIOD, null, null);

        BalanceSheetView bs = balanceSheetService.build(LocalDate.now());
        assertTrue(Boolean.TRUE.equals(bs.getBalanced()), "交了所得税也要平衡：" + bs.getDiff());
        BigDecimal taxes = BigDecimal.ZERO;
        for (BalanceSheetRow r : bs.getRows()) {
            if ("应交税费".equals(r.getName())) {
                taxes = taxes.add(r.getEndAmount() == null ? BigDecimal.ZERO : r.getEndAmount());
            }
        }
        assertMoney("492.98", taxes);
    }

    // ------------------------------------------------------------ 工具

    /** 造利润：借 1002 银行 / 贷 6001 主营业务收入（利润总额 = 收入，无成本） */
    private void profit(String amount) {
        post(LocalDate.now(), "收入 " + amount,
                entry("收入", "1002", amount, "0"),
                entry("收入", "6001", "0", amount));
    }

    /** 造亏损：借 6602 管理费用 / 贷 1002 银行 */
    private void expense(String amount) {
        post(LocalDate.now(), "费用 " + amount,
                entry("费用", "6602", amount, "0"),
                entry("费用", "1002", "0", amount));
    }

    private void post(LocalDate date, String remark, VoucherPostRequest.Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.MANUAL_ADJUST.name());
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M150-" + req.getBizId());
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

    private PeriodCloseCheckItemView check(String code, String period) {
        return checklistService.check(period).getItems().stream()
                .filter(i -> code.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("关账清单里没有 " + code));
    }

    private BigDecimal rowOf(ProfitStatementView ps, String key) {
        for (ProfitStatementRow r : ps.getRows()) {
            if (key.equals(r.getKey())) {
                return r.getCurrent();
            }
        }
        throw new AssertionError("利润表没有行 " + key);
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

    private String bizType(Long voucherId) {
        return jdbc.queryForObject("SELECT biz_type FROM fin_voucher WHERE id = ?", String.class, voucherId);
    }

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

    private static void assertMoney(String expect, BigDecimal actual, String... note) {
        BigDecimal a = actual == null ? BigDecimal.ZERO : actual;
        assertEquals(0, new BigDecimal(expect).compareTo(a),
                (note.length == 0 ? "" : note[0] + "：") + "期望 " + expect + " 实际 " + actual);
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("fin:income-tax"),
                                new SimpleGrantedAuthority("fin:income-tax:post"),
                                new SimpleGrantedAuthority("fin:tax-payment"),
                                new SimpleGrantedAuthority("fin:tax-payment:post"),
                                new SimpleGrantedAuthority("fin:report"))));
    }
}
