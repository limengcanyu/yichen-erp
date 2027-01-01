package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.BadDebtDocView;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.BadDebtPreviewView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBadDebtProvision;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.BadDebtProvisionService;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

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
 * M142 应收坏账准备（账龄法计提）。
 *
 * <p>口径见 {@code docs/bad-debt-provision-design.md}：四档金额来自账龄服务（不自己算 SQL）、
 * 目标准备 = Σ(档金额 × 档比例)、按目标余额与 1231 当前贷方余额的差额补提或冲回；
 * 补提「借 6702/贷 1231」、冲回反向；作废换 bizType 红冲、落原期间期末。
 *
 * <p>造应收 + 造凭证两套夹具分开：账龄只认 {@code fin_receivable}，总账余额只认 {@code fin_voucher}，
 * 两者在真机上本来就由审核链路同时产生，测试里要能各自独立摆位才锁得住口径。
 */
class BadDebtProvisionTest extends PostgresIntegrationTest {

    /** 基准日与期间：刻意取过去月份，避开「今天所在期间」（反做凭证落原期间期末，不能被当期干扰） */
    private static final LocalDate AS_OF = LocalDate.of(2026, 11, 30);
    private static final String PERIOD = "2026-11";

    private static final String SUBJECT_AR = "1122";
    private static final String SUBJECT_PROVISION = "1231";
    private static final String SUBJECT_LOSS = "6702";

    private static final AtomicLong BIZ_ID = new AtomicLong(914200L);

    @Autowired private BadDebtProvisionService service;
    @Autowired private FinanceService financeService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private FinVoucherMapper voucherMapper;

    private BaseCustomer customer;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        customer = newCustomer("CUST-M142", "河南易宸机械设备有限公司");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ T1 四档取数与目标准备

    @Test
    @DisplayName("T1 四档金额来自账龄服务：1000/400/200/100 × 1%/5%/20%/50% → 目标准备 120，差额 120（补提）")
    void targetFromFourBuckets() {
        receivable("1000", AS_OF.minusDays(5));    // 0~30
        receivable("400", AS_OF.minusDays(45));    // 31~60
        receivable("200", AS_OF.minusDays(75));    // 61~90
        receivable("100", AS_OF.minusDays(120));   // 90+

        BadDebtPreviewView p = service.preview(AS_OF, null, null, null, null);

        assertEquals(4, p.getRows().size());
        assertMoney("1000", p.getRows().get(0).getAmount());
        assertMoney("400", p.getRows().get(1).getAmount());
        assertMoney("200", p.getRows().get(2).getAmount());
        assertMoney("100", p.getRows().get(3).getAmount());
        // 逐档四舍五入到分：10.00 + 20.00 + 40.00 + 50.00
        assertMoney("10", p.getRows().get(0).getProvision());
        assertMoney("20", p.getRows().get(1).getProvision());
        assertMoney("40", p.getRows().get(2).getProvision());
        assertMoney("50", p.getRows().get(3).getProvision());
        assertMoney("1700", p.getOutstandingTotal());
        assertMoney("120", p.getTargetAmount());
        assertMoney("0", p.getOpeningBalance());
        assertMoney("120", p.getDiffAmount());
        assertEquals(BadDebtPreviewView.ACTION_PROVISION, p.getAction());
        assertTrue(p.isGeneratable());
        assertEquals(PERIOD, p.getPeriod());
    }

    // ------------------------------------------------------------ T2 分档边界（含上界）

    @Test
    @DisplayName("T2 分档含上界：30 → 0~30，31/60 → 31~60，61/90 → 61~90，91 → 90+")
    void bucketBoundaries() {
        // 六个月末边界日期，各 1 元
        int[][] cases = {{30, 0}, {31, 1}, {60, 1}, {61, 2}, {90, 2}, {91, 3}};
        int seq = 0;
        for (int[] c : cases) {
            receivable("1", AS_OF.minusDays(c[0]), "B-" + (seq++));
        }

        BadDebtPreviewView p = service.preview(AS_OF, null, null, null, null);

        assertEquals(new BigDecimal("1").compareTo(p.getRows().get(0).getAmount()), 0, "age=30 落 0~30");
        assertEquals(new BigDecimal("2").compareTo(p.getRows().get(1).getAmount()), 0, "age=31/60 落 31~60");
        assertEquals(new BigDecimal("2").compareTo(p.getRows().get(2).getAmount()), 0, "age=61/90 落 61~90");
        assertEquals(new BigDecimal("1").compareTo(p.getRows().get(3).getAmount()), 0, "age=91 落 90+");
        assertMoney("6", p.getOutstandingTotal());
    }

    // ------------------------------------------------------------ T3 生成补提

    @Test
    @DisplayName("T3 生成补提：借 6702 / 贷 1231，金额 = 差额；单据 POSTED 且挂凭证号")
    void generateProvision() {
        receivable("1000", AS_OF.minusDays(5));

        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, "11 月计提");

        assertEquals(FinBadDebtProvision.STATUS_POSTED, v.getStatus());
        assertMoney("10", v.getTargetAmount());
        assertMoney("0", v.getOpeningBalance());
        assertMoney("10", v.getDiffAmount());
        assertEquals(BadDebtPreviewView.ACTION_PROVISION, v.getAction());
        assertNotNull(v.getVoucherId());
        assertNotNull(v.getVoucherNo());

        Map<String, Object> lines = voucherLines(v.getVoucherId());
        assertAmount(lines, SUBJECT_LOSS + "|D", "10");
        assertAmount(lines, SUBJECT_PROVISION + "|C", "10");
        assertMoney("10", provisionBalance(AS_OF), "1231 贷方余额应等于本次补提额");
    }

    // ------------------------------------------------------------ T4 期初余额存在，只补差额

    @Test
    @DisplayName("T4 期初已有 8 元准备、目标 10 → 只补 2 元（按目标余额，不按本期新增）")
    void onlyTopUpDifference() {
        receivable("1000", AS_OF.minusDays(5));
        historicalProvision("8");

        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);

        assertMoney("8", v.getOpeningBalance());
        assertMoney("2", v.getDiffAmount());
        assertMoney("10", provisionBalance(AS_OF));
    }

    // ------------------------------------------------------------ T5 冲回

    @Test
    @DisplayName("T5 期初 50 元、目标 10 → 冲回 40（借 1231 / 贷 6702）")
    void releaseExcess() {
        receivable("1000", AS_OF.minusDays(5));
        historicalProvision("50");

        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);

        assertEquals(BadDebtPreviewView.ACTION_RELEASE, v.getAction());
        assertMoney("-40", v.getDiffAmount());
        Map<String, Object> lines = voucherLines(v.getVoucherId());
        assertAmount(lines, SUBJECT_PROVISION + "|D", "40");
        assertAmount(lines, SUBJECT_LOSS + "|C", "40");
        assertMoney("10", provisionBalance(AS_OF));
    }

    // ------------------------------------------------------------ T6 差额不足 1 分不出凭证

    @Test
    @DisplayName("T6 差额 0.004：单据照常落库（POSTED）但不出凭证，页面据此显示「无需调整」")
    void diffBelowCentSkipsVoucher() {
        receivable("0.4", AS_OF.minusDays(5));   // 0.4 × 1% = 0.004 → 四舍五入到分 = 0.00

        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);

        assertEquals(FinBadDebtProvision.STATUS_POSTED, v.getStatus());
        assertEquals(BadDebtPreviewView.ACTION_NONE, v.getAction());
        assertNull(v.getVoucherId(), "差额不足 1 分不能生成 0 金额凭证");
        assertMoney("0", v.getTargetAmount());
    }

    // ------------------------------------------------------------ T7 同期间第二张被拒

    @Test
    @DisplayName("T7 同期间已有有效单：第二次生成被拒 30002，预览给出 existingDoc 与阻塞原因")
    void duplicatePeriodRejected() {
        receivable("1000", AS_OF.minusDays(5));
        BadDebtDocView first = service.generate(AS_OF, null, null, null, null, null);

        BadDebtPreviewView p = service.preview(AS_OF, null, null, null, null);
        assertTrue(p.isExistingDoc());
        assertEquals(first.getDocNo(), p.getExistingDocNo());
        assertFalse(p.isGeneratable());

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.generate(AS_OF, null, null, null, null, null));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains(first.getDocNo()));
    }

    // ------------------------------------------------------------ T8 已关账期间被拒

    @Test
    @DisplayName("T8 期间已关账：生成被拒 30004，且提示点名期间")
    void closedPeriodRejected() {
        receivable("1000", AS_OF.minusDays(5));
        closePeriod(PERIOD);

        BadDebtPreviewView p = service.preview(AS_OF, null, null, null, null);
        assertTrue(p.isPeriodClosed());
        assertFalse(p.isGeneratable());

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.generate(AS_OF, null, null, null, null, null));
        assertEquals(30004, e.getCode());
        assertTrue(e.getMessage().contains(PERIOD));
    }

    // ------------------------------------------------------------ T9 作废红冲

    @Test
    @DisplayName("T9 作废：红冲凭证落原期间期末、1231 回到 0，单据 REVERSED 且可重新计提")
    void reverseRestoresBalance() {
        receivable("1000", AS_OF.minusDays(5));
        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);
        assertMoney("10", provisionBalance(AS_OF));

        BadDebtDocView r = service.reverse(v.getId(), "比例调错了");

        assertEquals(FinBadDebtProvision.STATUS_REVERSED, r.getStatus());
        assertNotNull(r.getReversedVoucherId());
        assertEquals(AS_OF, r.getAsOfDate());
        assertMoney("0", provisionBalance(AS_OF), "红冲后 1231 应回到 0");
        // 红冲凭证日期 = 原期间期末（不是今天）
        LocalDate reversalDate = jdbc.queryForObject(
                "SELECT voucher_date FROM fin_voucher WHERE id = ?", LocalDate.class, r.getReversedVoucherId());
        assertEquals(AS_OF, reversalDate);
        assertTrue(r.getRemark().contains("作废："));

        // 作废后可以重新计提
        BadDebtDocView again = service.generate(AS_OF, null, null, null, null, null);
        assertEquals(FinBadDebtProvision.STATUS_POSTED, again.getStatus());
        assertMoney("10", provisionBalance(AS_OF));
    }

    // ------------------------------------------------------------ T10 重复作废

    @Test
    @DisplayName("T10 重复作废被拒 30002")
    void doubleReverseRejected() {
        receivable("1000", AS_OF.minusDays(5));
        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);
        service.reverse(v.getId(), null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.reverse(v.getId(), null));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("已作废"));
    }

    // ------------------------------------------------------------ T11 未来基准日

    @Test
    @DisplayName("T11 基准日晚于今天：拒绝 10001（不做 cap，避免落账日期与用户意图不符）")
    void futureAsOfRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.preview(LocalDate.now().plusDays(1), null, null, null, null));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("不能晚于今天"));
    }

    // ------------------------------------------------------------ T12 比例越界

    @Test
    @DisplayName("T12 比例 >100% 或为负：拒绝 10001")
    void invalidRateRejected() {
        receivable("1000", AS_OF.minusDays(5));

        BusinessException high = assertThrows(BusinessException.class,
                () -> service.preview(AS_OF, new BigDecimal("1.5"), null, null, null));
        assertEquals(10001, high.getCode());

        BusinessException neg = assertThrows(BusinessException.class,
                () -> service.preview(AS_OF, null, null, null, new BigDecimal("-0.01")));
        assertEquals(10001, neg.getCode());
    }

    // ------------------------------------------------------------ T13 无应收无准备

    @Test
    @DisplayName("T13 既无未结应收、也无 1231 余额：目标 0、action NONE、不出凭证")
    void nothingToDo() {
        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);
        assertMoney("0", v.getTargetAmount());
        assertMoney("0", v.getDiffAmount());
        assertEquals(BadDebtPreviewView.ACTION_NONE, v.getAction());
        assertNull(v.getVoucherId());
    }

    // ------------------------------------------------------------ T14 应收全收回，冲回全部

    @Test
    @DisplayName("T14 应收全部收回（期初有 10 元准备、目标 0）→ 冲回 10，1231 归零")
    void releaseAllWhenNothingOpen() {
        historicalProvision("10");

        BadDebtDocView v = service.generate(AS_OF, null, null, null, null, null);

        assertEquals(BadDebtPreviewView.ACTION_RELEASE, v.getAction());
        assertMoney("-10", v.getDiffAmount());
        assertMoney("0", provisionBalance(AS_OF));
    }

    // ------------------------------------------------------------ T15 资负表净额

    @Test
    @DisplayName("T15 资负表：应收账款行 = 1122 − 1231（净额列示），资产合计随之减少，报表仍平衡")
    void balanceSheetNetOfProvision() {
        // 先造一张「借 1122 / 贷 6001」的收入凭证，让 1122 有余额
        post("SALES_DELIVERY", entry("收入 1000", SUBJECT_AR, "1000", "0"),
                entry("收入 1000", "6001", "0", "1000"));
        receivable("1000", AS_OF.minusDays(5));

        var before = balanceSheetService.build(AS_OF);
        assertMoney("1000", rowAmount(before, "应收账款"), "未计提时按总额列示");

        service.generate(AS_OF, null, null, null, null, null);

        var after = balanceSheetService.build(AS_OF);
        assertMoney("990", rowAmount(after, "应收账款"), "计提后应按净额列示");
        assertTrue(Boolean.TRUE.equals(after.getBalanced()), "计提后资负表仍必须平衡");
    }

    // ------------------------------------------------------------ T16 比例快照

    @Test
    @DisplayName("T16 比例快照：按 50% 生成后再用默认比例查看，详情仍显示当时的 50%")
    void rateSnapshotKept() {
        receivable("1000", AS_OF.minusDays(5));

        BadDebtDocView v = service.generate(AS_OF, new BigDecimal("0.5"), null, null, null, null);
        assertMoney("500", v.getTargetAmount());

        BadDebtDocView reopened = service.detail(v.getId());
        assertMoney("0.5", reopened.getRows().get(0).getRate());
        assertMoney("500", reopened.getRows().get(0).getProvision());

        // 预览用的是当前默认比例，与历史单据无关
        assertMoney("10", service.preview(AS_OF, null, null, null, null).getTargetAmount());
    }

    // ------------------------------------------------------------ T17 关账清单

    @Test
    @DisplayName("T17 关账清单：未计提时 BAD_DEBT_NOT_PROVISIONED 为 WARN，计提后通过")
    void checklistWarnsThenPasses() {
        receivable("1000", AS_OF.minusDays(5));

        var before = checkItem(PERIOD);
        assertNotNull(before, "清单里必须有这一项（ALL_CODES 未登记会让「全绿」变成假的）");
        assertEquals("WARN", before.getSeverity());
        assertFalse(before.isPassed(), "未计提时应提示");

        service.generate(AS_OF, null, null, null, null, null);

        var after = checkItem(PERIOD);
        assertTrue(after.isPassed(), "计提且余额一致后应通过");
    }

    @Test
    @DisplayName("T18 当期关账（期末日晚于今天）检查项必须算出结论，不能「检查未完成」")
    void currentPeriodCheckComputes() {
        // 真机以此暴露缺陷：关账重跑检查时，期末日 = 本月最后一天 > 今天，若把入口层的
        // 「基准日不能晚于今天」带进检查链路，这一项永远 failed + error，且异常被清单捕获后
        // 事务被标 rollback-only —— 表现为「任何当期关账都 UnexpectedRollback」
        // （AGENTS 坑 70：入口层规则不能被别的服务复用）
        String current = YearMonth.now().toString();
        receivable("1000", LocalDate.now().minusDays(1), "AR-CUR-" + current);

        var item = checkItem(current);
        assertNotNull(item, "当期也必须有这一项");
        assertNull(item.getError(), "当期检查必须能算出结论，实际 error=" + item.getError());
        assertEquals("WARN", item.getSeverity());
        assertFalse(item.isPassed(), "当期有未结应收且未计提，应提示");
    }

    // ================================================================ 夹具

    private BaseCustomer newCustomer(String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setCode(code);
        c.setName(name);
        c.setContact("张三");
        c.setPhone("13800000000");
        c.setCreditDays(30);
        customerMapper.insert(c);
        return c;
    }

    private void receivable(String amount, LocalDate bizDate) {
        receivable(amount, bizDate, "AR-" + BIZ_ID.incrementAndGet());
    }

    private void receivable(String amount, LocalDate bizDate, String no) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_receivable (id, tenant_id, doc_no, customer_id, biz_type, biz_id, biz_no,
                    amount, settled_amount, invoiced_amount, due_date, biz_date, status, version,
                    created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, 'SALES_DELIVERY', ?, ?, ?, 0, 0, ?, ?, 'OPEN', 0, now(), now(), FALSE)
                """, id, no, customer.getId(), id, no, new BigDecimal(amount),
                bizDate.plusDays(30), bizDate);
    }

    /** 历史计提凭证（模拟上一期已提的准备）：借 6702 / 贷 1231，bizId 唯一 */
    private void historicalProvision(String amount) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.BAD_DEBT_PROVISION.name());
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("BP-HIST-" + req.getBizId());
        req.setVoucherDate(AS_OF);
        req.setRemark("历史计提");
        req.setLines(List.of(entry("历史计提", SUBJECT_LOSS, amount, "0"),
                entry("历史计提", SUBJECT_PROVISION, "0", amount)));
        financeService.post(req);
    }

    private FinVoucher post(String bizType, VoucherPostRequest.Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M142-" + req.getBizId());
        req.setVoucherDate(AS_OF);
        req.setRemark("测试造数");
        req.setLines(List.of(lines));
        return financeService.post(req);
    }

    private VoucherPostRequest.Line entry(String summary, String subject, String debit, String credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subject);
        l.setDebitAmount(new BigDecimal(debit));
        l.setCreditAmount(new BigDecimal(credit));
        return l;
    }

    private void closePeriod(String period) {
        jdbc.update("""
                INSERT INTO fin_period (id, tenant_id, doc_no, period, status, version, deleted)
                VALUES (?, 1, ?, ?, 'CLOSED', 0, FALSE)
                """, BIZ_ID.incrementAndGet(), "P-" + period, period);
    }

    private BigDecimal provisionBalance(LocalDate asOf) {
        BigDecimal debit = voucherMapper.selectDebitBalanceUntil(SUBJECT_PROVISION, asOf);
        return (debit == null ? BigDecimal.ZERO : debit).negate().setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private Map<String, Object> voucherLines(Long voucherId) {
        return jdbc.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN l.subject_code = '%s' THEN l.debit_amount END), 0) AS ar_d,
                       COALESCE(SUM(CASE WHEN l.subject_code = '%s' THEN l.credit_amount END), 0) AS pv_c,
                       COALESCE(SUM(CASE WHEN l.subject_code = '%s' THEN l.debit_amount END), 0) AS pv_d,
                       COALESCE(SUM(CASE WHEN l.subject_code = '%s' THEN l.credit_amount END), 0) AS loss_c,
                       COALESCE(SUM(CASE WHEN l.subject_code = '%s' THEN l.debit_amount END), 0) AS loss_d
                FROM fin_voucher_line l WHERE l.voucher_id = %d
                """.formatted(SUBJECT_AR, SUBJECT_PROVISION, SUBJECT_PROVISION, SUBJECT_LOSS,
                        SUBJECT_LOSS, voucherId));
    }

    private void assertAmount(Map<String, Object> agg, String key, String expected) {
        String column = switch (key) {
            case SUBJECT_AR + "|D" -> "ar_d";
            case SUBJECT_PROVISION + "|C" -> "pv_c";
            case SUBJECT_PROVISION + "|D" -> "pv_d";
            case SUBJECT_LOSS + "|C" -> "loss_c";
            case SUBJECT_LOSS + "|D" -> "loss_d";
            default -> throw new IllegalArgumentException(key);
        };
        assertMoney(expected, (BigDecimal) agg.get(column), key);
    }

    private PeriodCloseCheckItemView checkItem(String period) {
        var view = checklistService.check(period);
        return view.getItems().stream()
                .filter(i -> "BAD_DEBT_NOT_PROVISIONED".equals(i.getCode()))
                .findFirst().orElse(null);
    }

    private BigDecimal rowAmount(BalanceSheetView sheet, String name) {
        for (BalanceSheetRow row : sheet.getRows()) {
            if (name.equals(row.getName())) {
                return row.getEndAmount();
            }
        }
        throw new IllegalStateException("资负表没有这一行：" + name);
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, null);
    }

    private void assertMoney(String expected, BigDecimal actual, String msg) {
        assertNotNull(actual, msg);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (msg == null ? "" : msg + "：") + "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
