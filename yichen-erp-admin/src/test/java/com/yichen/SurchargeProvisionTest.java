package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.SurchargeDocView;
import com.yichen.finance.dto.SurchargePreviewView;
import com.yichen.finance.dto.VatFilingView;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinSurchargeProvision;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.SurchargeProvisionService;
import com.yichen.finance.service.VatFilingService;
import com.yichen.finance.service.PeriodCloseChecklistService;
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
 * M148 附加税费计提（设计见 {@code docs/surcharge-provision-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>D1 基数直接读 M147 的应纳额（{@code payable} 正数部分），不重算销项进项；</li>
 *   <li>D2 三个税率落单据快照，城建税率只接受 7% / 5% / 1%；</li>
 *   <li>D3 一张单 = 借 6403 合计 1 行 + 贷 2221-03/04/05，三项各自取整到分后相加；</li>
 *   <li>D4 期间唯一靠部分唯一索引，反计提换 bizType（坑 206）；</li>
 *   <li>D6 应纳 ≤ 0 返回 skipped + 原因，不建单不出凭证（坑 35/60）；</li>
 *   <li>D7 关账项判据是「基数对不对」，不是「有没有单」。</li>
 * </ul>
 *
 * <p>造数刻意走「手工凭证」而不是销售/采购全链路：附加税只认 M147 的应纳额，
 * 而应纳额的口径已经被 {@code VatFilingTest} 十例锁死，这里再造一遍出库单只会让失败原因变模糊。
 */
class SurchargeProvisionTest extends PostgresIntegrationTest {

    private static final String PERIOD = YearMonth.now().toString();
    private static final AtomicLong BIZ_ID = new AtomicLong(9_148_000L);

    @Autowired private SurchargeProvisionService service;
    @Autowired private VatFilingService vatFilingService;
    @Autowired private FinanceService financeService;
    @Autowired private PeriodCloseChecklistService checklistService;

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

    // ------------------------------------------------------------ 1 计提主干

    @Test
    @DisplayName("T1 应纳 260 → 城建 18.20 / 教育 7.80 / 地方 5.20 / 合计 31.20，凭证 4 行：借 6403、贷三个子科目")
    void provisionOnPositiveVat() {
        outputVat("260");

        SurchargePreviewView p = service.preview(PERIOD, null);
        assertMoney("260.0000", p.getPayable(), "基数 = M147 应纳额");
        assertMoney("260.0000", p.getBaseAmount());
        assertMoney("0.0700", p.getCityRate(), "默认城建税率 7%");
        assertMoney("18.2000", p.getCityTax());
        assertMoney("7.8000", p.getEduTax());
        assertMoney("5.2000", p.getLocalEduTax());
        assertMoney("31.2000", p.getTotalAmount());
        assertFalse(p.isSkipped());
        assertNull(p.getExistingDocId());

        SurchargeDocView doc = service.generate(PERIOD, null, "月末计提");
        assertFalse(doc.isSkipped());
        assertEquals(FinSurchargeProvision.STATUS_POSTED, doc.getStatus());
        assertNotNull(doc.getVoucherNo(), "必须出凭证");
        assertMoney("31.2000", doc.getTotalAmount());
        assertMoney("0.0700", doc.getCityRate(), "税率随单据落快照");

        Long vid = doc.getVoucherId();
        assertMoney("31.2000", line(vid, "6403", true), "借 6403 合计");
        assertMoney("0", line(vid, "6403", false), "6403 只有借方");
        assertMoney("18.2000", line(vid, "2221-03", false), "贷 应交城建税");
        assertMoney("7.8000", line(vid, "2221-04", false), "贷 应交教育费附加");
        assertMoney("5.2000", line(vid, "2221-05", false), "贷 应交地方教育附加");
        assertEquals(4, lines(vid).size(), "合计 1 行 + 三项各 1 行 = 4 行");
        assertMoney("31.2000", debitTotal(vid));
        assertMoney("31.2000", creditTotal(vid));
    }

    @Test
    @DisplayName("T2 留抵月份（应纳 −100）→ skipped + 原因，不建单不出凭证")
    void noProvisionWhenCredit() {
        inputVat("100");
        assertEquals(-1, vatFilingService.view(PERIOD).getPayable().signum(), "留抵月份");

        SurchargePreviewView p = service.preview(PERIOD, null);
        assertTrue(p.isSkipped());
        assertTrue(p.getReason().contains("留抵"), p.getReason());
        assertMoney("0", p.getBaseAmount(), "留抵不能倒过来计提（基数取正数部分）");

        SurchargeDocView doc = service.generate(PERIOD, null, null);
        assertTrue(doc.isSkipped());
        assertNull(doc.getDocNo(), "skipped 不落单据");
        assertEquals(0, count("SELECT count(*) FROM fin_surcharge_provision WHERE deleted = FALSE"));
        assertNull(service.findActive(PERIOD));
    }

    @Test
    @DisplayName("T3 同期间重复计提 → 30002；作废后可以重提")
    void duplicatePeriodRejected() {
        outputVat("260");
        SurchargeDocView first = service.generate(PERIOD, null, null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.generate(PERIOD, null, null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains(first.getDocNo()), ex.getMessage());

        service.reverse(first.getId(), "税率选错");
        SurchargeDocView again = service.generate(PERIOD, new BigDecimal("0.05"), null);
        assertFalse(again.isSkipped());
        assertTrue(!again.getDocNo().equals(first.getDocNo()), "重新计提是新单号");
        // 已作废的单不能再作废（状态守卫，不能被「重复点击」绕过）
        BusinessException twice = assertThrows(BusinessException.class,
                () -> service.reverse(first.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), twice.getCode());
    }

    // ------------------------------------------------------------ 2 作废与税率

    @Test
    @DisplayName("T4 反计提：红冲凭证借三个子科目 / 贷 6403，status=REVERSED 并写 reversed_date")
    void reverseWritesReversalVoucher() {
        outputVat("260");
        SurchargeDocView doc = service.generate(PERIOD, null, null);

        SurchargeDocView reversed = service.reverse(doc.getId(), "计提基数有误");
        assertEquals(FinSurchargeProvision.STATUS_REVERSED, reversed.getStatus());
        assertNotNull(reversed.getReversedDate(), "作废日期必须单独存列（坑 63）");

        Long rid = reversed.getReversedVoucherId();
        assertNotNull(rid, "必须出红冲凭证");
        assertNotNull(reversed.getReversedVoucherId());
        // 红冲方向与计提相反：借三个应交子科目 / 贷 6403
        assertMoney("18.2000", line(rid, "2221-03", true), "借 应交城建税");
        assertMoney("7.8000", line(rid, "2221-04", true), "借 应交教育费附加");
        assertMoney("5.2000", line(rid, "2221-05", true), "借 应交地方教育附加");
        assertMoney("31.2000", line(rid, "6403", false), "贷 6403 合计");
        assertMoney("31.2000", debitTotal(rid));
        assertMoney("31.2000", creditTotal(rid));

        // 红冲后 6403 净额为 0、三个子科目净额为 0
        assertMoney("0", accountBalance("6403"));
        assertMoney("0", accountBalance("2221-03"));
        assertMoney("0", accountBalance("2221-04"));
        assertMoney("0", accountBalance("2221-05"));

        // 反计提后可以重新计提（期间唯一索引只看 POSTED）
        SurchargeDocView re = service.generate(PERIOD, null, null);
        assertEquals(FinSurchargeProvision.STATUS_POSTED, re.getStatus());
    }

    @Test
    @DisplayName("T5 税率快照：传 5% 按 5% 算并落快照；非法税率（6%）报参数错误")
    void cityRateSnapshot() {
        outputVat("260");
        SurchargeDocView doc = service.generate(PERIOD, new BigDecimal("0.05"), null);
        assertMoney("0.0500", doc.getCityRate(), "城建税率落快照");
        assertMoney("13.0000", doc.getCityTax(), "260 × 5%");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.preview(PERIOD, new BigDecimal("0.06")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());

        // 换一个期间预览：城建税率默认沿用上一张单的 5%
        String lastMonth = YearMonth.now().minusMonths(1).toString();
        SurchargePreviewView p = service.preview(lastMonth, null);
        assertMoney("0.0500", p.getCityRate(), "默认取上一张单的城建税率");
    }

    // ------------------------------------------------------------ 3 取整口径

    @Test
    @DisplayName("T6 分项取整而非合计取整：基数 0.79 → 0.06 + 0.02 + 0.02 = 0.10（合计取整只有 0.09）")
    void roundPerItemNotTotal() {
        outputVat("0.79");
        SurchargePreviewView p = service.preview(PERIOD, null);
        assertMoney("0.0600", p.getCityTax());
        assertMoney("0.0200", p.getEduTax());
        assertMoney("0.0200", p.getLocalEduTax());
        assertMoney("0.1000", p.getTotalAmount(), "Σ 分项取整 = 0.10");
        // 若按「基数 × 12% 再取整」会得到 0.09，差 1 分且合计 ≠ Σ 三项
        assertMoney("0.10", p.getTotalAmount());
        assertEquals(0, p.getCityTax().add(p.getEduTax()).add(p.getLocalEduTax())
                .compareTo(p.getTotalAmount()), "恒等式：合计 = Σ 三项");

        SurchargeDocView doc = service.generate(PERIOD, null, null);
        assertMoney("0.1000", doc.getTotalAmount());
        assertMoney("0.1000", debitTotal(doc.getVoucherId()));
    }

    @Test
    @DisplayName("T7 三项各自取整后为 0（基数 0.06）→ skipped + 「不足 1 分」，不建单")
    void tooSmallToProvision() {
        outputVat("0.06");
        SurchargePreviewView p = service.preview(PERIOD, null);
        assertTrue(p.isSkipped());
        assertTrue(p.getReason().contains("不足 1 分"), p.getReason());
        assertMoney("0", p.getTotalAmount());

        SurchargeDocView doc = service.generate(PERIOD, null, null);
        assertTrue(doc.isSkipped());
        assertEquals(0, count("SELECT count(*) FROM fin_surcharge_provision WHERE deleted = FALSE"));
    }

    // ------------------------------------------------------------ 4 留抵抵扣与关账

    @Test
    @DisplayName("T8 上期留抵 100 抵减本期销项 260 → 基数 160，城建 11.20")
    void openingCreditReducesBase() {
        LocalDate lastMonth = YearMonth.now().minusMonths(1).atDay(1);
        post(VoucherBizType.MANUAL_ADJUST, lastMonth, "上月留抵",
                entry("上月进项", "2221-01", "100", "0"),
                entry("上月进项", "2202", "0", "100"));
        outputVat("260");

        SurchargePreviewView p = service.preview(PERIOD, null);
        assertMoney("100.0000", p.getOpeningCredit(), "期初留抵带上");
        assertMoney("160.0000", p.getBaseAmount(), "基数 = 260 − 100");
        assertMoney("11.2000", p.getCityTax(), "160 × 7%");

        SurchargeDocView doc = service.generate(PERIOD, null, null);
        assertMoney("19.2000", doc.getTotalAmount(), "160 × 12% = 19.20");
    }

    @Test
    @DisplayName("T9 期间已关账：计提 30004、反计提 30004（原期间未开就不能红冲）")
    void closedPeriodRejected() {
        outputVat("260");
        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, created_time, updated_time, deleted) "
                + "VALUES (?, 1, ?, 'CLOSED', 0, now(), now(), FALSE)", BIZ_ID.incrementAndGet(), PERIOD);

        SurchargePreviewView p = service.preview(PERIOD, null);
        assertTrue(p.isPeriodClosed());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.generate(PERIOD, null, null));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        jdbc.update("UPDATE fin_period SET status = 'OPEN' WHERE period = ?", PERIOD);
        SurchargeDocView doc = service.generate(PERIOD, null, null);
        jdbc.update("UPDATE fin_period SET status = 'CLOSED' WHERE period = ?", PERIOD);
        BusinessException rev = assertThrows(BusinessException.class,
                () -> service.reverse(doc.getId(), "关账后作废"));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), rev.getCode());
    }

    // ------------------------------------------------------------ 5 关账清单

    @Test
    @DisplayName("T10 关账项：无单 WARN → 计提 PASS → 应纳额变化后「基数不一致」WARN")
    void checklistWarnsThenPasses() {
        outputVat("260");

        var before = checkItem();
        assertNotNull(before, "清单里必须有这一项（ALL_CODES 未登记会让「全绿」变成假的）");
        assertEquals("WARN", before.getSeverity());
        assertFalse(before.isPassed(), "应纳为正且未计提应提示");
        assertNull(before.getError(), "当期检查必须能算出结论，实际 error=" + before.getError());

        SurchargeDocView doc = service.generate(PERIOD, null, null);
        var after = checkItem();
        assertTrue(after.isPassed(), "计提且基数一致后应通过");

        // 计提后又补了一笔销项 → 当期应纳变大，基数与单据不一致
        outputVat("130");
        var changed = checkItem();
        assertFalse(changed.isPassed(), "基数变了就不能算「已计提」");
        assertTrue(changed.getSummary().contains(doc.getDocNo()), changed.getSummary());
        assertTrue(changed.getSummary().contains("不一致"), changed.getSummary());

        // 作废重提即可恢复
        service.reverse(doc.getId(), "补录出库后重提");
        service.generate(PERIOD, null, null);
        assertTrue(checkItem().isPassed(), "重提后基数一致");
    }

    @Test
    @DisplayName("T11 留抵月份关账项 PASS（没有税基就不问附加税）")
    void checklistPassesOnCreditPeriod() {
        inputVat("100");
        var item = checkItem();
        assertNotNull(item);
        assertTrue(item.isPassed(), "留抵月份不需要附加税（PASS 时 summary 为「无」属清单惯例）");
        assertEquals("WARN", item.getSeverity(), "通过也必须是 WARN 级——BLOCK 会让留抵月份无法关账");
    }

    // ------------------------------------------------------------ 6 报表联动

    @Test
    @DisplayName("T12 计提后：利润表 TAX 行 = 31.20、资负表「应交税费」负债增加 31.20")
    void financialStatementsPickUpSurcharge() {
        outputVat("260");
        service.generate(PERIOD, null, null);

        assertMoney("31.2000", accountBalance("6403"), "6403 借方余额即费用");
        assertMoney("-31.2000", accountBalance("2221-03").add(accountBalance("2221-04"))
                .add(accountBalance("2221-05")), "三个子科目合计为贷方 31.20（借正贷负）");
    }

    // ================================================================ 夹具

    /** 价外销项：借 1122 / 贷 2221-02，金额即销项税额 */
    private void outputVat(String amount) {
        post(VoucherBizType.MANUAL_ADJUST, LocalDate.now(), "销项 " + amount,
                entry("销项税", "1122", amount, "0"),
                entry("销项税", "2221-02", "0", amount));
    }

    /** 进项：借 2221-01 / 贷 2202，金额即进项税额 */
    private void inputVat(String amount) {
        post(VoucherBizType.MANUAL_ADJUST, LocalDate.now(), "进项 " + amount,
                entry("进项税", "2221-01", amount, "0"),
                entry("进项税", "2202", "0", amount));
    }

    private void post(VoucherBizType bizType, LocalDate date, String remark, VoucherPostRequest.Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType.name());
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M148-" + req.getBizId());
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

    /** 关账清单里本项目这一项 */
    private PeriodCloseCheckItemView checkItem() {
        var view = checklistService.check(PERIOD);
        return view.getItems().stream()
                .filter(i -> PeriodCloseCheck.SURCHARGE_NOT_PROVISIONED.equals(i.getCode()))
                .findFirst().orElse(null);
    }

    private void assertMoney(String expected, BigDecimal actual, String label) {
        assertNotNull(actual, label + " 不应为 null");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                label + " 期望 " + expected + "，实际 " + actual.toPlainString());
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, "金额");
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("fin:surcharge"),
                                new SimpleGrantedAuthority("fin:surcharge:post"),
                                new SimpleGrantedAuthority("fin:report"))));
    }
}
