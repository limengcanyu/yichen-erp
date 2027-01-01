package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.CashFlowRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.ExpenseClaimPayRequest;
import com.yichen.finance.dto.ExpenseClaimSaveRequest;
import com.yichen.finance.dto.ExpenseClaimView;
import com.yichen.finance.entity.FinExpenseClaim;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinExpenseClaimMapper;
import com.yichen.finance.mapper.FinPeriodMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.ExpenseClaimService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.ProfitStatementService;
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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报销单红冲联动（M78，{@code docs/expense-reversal-design.md}）。
 *
 * <p>锁的是五件事：<b>三种形态出几张凭证</b>（T1~T4：UNPAID 未付款 1 张 / UNPAID 已付款 2 张 /
 * CASH·BANK 1 张，判据是 {@code pay_voucher_id} 而不是 {@code status == PAID}）、
 * <b>状态守卫与幂等</b>（T5/T6/T14：{@code FinanceService.post} 幂等返回，重复红冲只能靠状态拦，坑 52）、
 * <b>原因与期间守卫</b>（T7/T8）、<b>原凭证已作废不能红冲</b>（T9/T10）、
 * <b>红冲后单据封死 + 报表口径</b>（T11~T13）。</p>
 *
 * <p>测试库 {@code sys_approval_rule} 被清空，所以「提交 → 审核」是人工路径（与 {@code ExpenseClaimTest} 同）。</p>
 */
class ExpenseClaimReversalTest extends PostgresIntegrationTest {

    /**
     * 报销业务日期取<b>今天</b>，不写死 2026-12-20。
     *
     * <p>为什么必须动态：{@code reverse()} 的红冲凭证日期是 {@code LocalDate.now()}，
     * 而「关账拦截」「同期间现金流相抵」都要求原始凭证与红冲凭证落在<b>同一期间</b>。
     * 写死日期后一到下个月就跑错位——2027-01-01 实跑时 T8 不抛 30004、T12 现金流不归零
     * （红冲落在未关的 2027-01，原始凭证留在已关的 2026-12）。</p>
     */
    private static final LocalDate CLAIM_DATE = LocalDate.now();
    /** 上月的报销日期：T13 跨期间用（上月同日，跨月边界也成立） */
    private static final LocalDate LAST_MONTH_DATE = LocalDate.now().minusMonths(1);
    private static final String REASON = "金额录错，重报";

    @Autowired private ExpenseClaimService claimService;
    @Autowired private FinanceService financeService;
    @Autowired private CashFlowService cashFlowService;
    @Autowired private ProfitStatementService profitStatementService;
    @Autowired private FinExpenseClaimMapper claimMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;
    @Autowired private FinPeriodMapper periodMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("fin:expense"),
                        new SimpleGrantedAuthority("fin:expense:audit"),
                        new SimpleGrantedAuthority("fin:expense:pay"),
                        new SimpleGrantedAuthority("fin:expense:reverse"))));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 三种形态（T1~T4）

    @Test
    @DisplayName("T1 APPROVED 未付款红冲：1 张反向凭证（借 2241 / 贷 6602），单据 REVERSED + 留痕")
    void reverseUnpaidNotPaid() {
        FinExpenseClaim claim = approvedUnpaid("300", "200");
        ExpenseClaimView view = claimService.reverse(claim.getId(), REASON);

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_REVERSED, after.getStatus());
        assertEquals(LocalDate.now(), after.getReversedDate(), "红冲日期取今天，不是 claim_date");
        assertEquals(REASON, after.getReverseReason());
        assertNotNull(after.getReverseVoucherId());
        assertNull(after.getReversePayVoucherId(), "未付过款的单不该有付款红冲");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getPayableAmount()), "红冲后不再有应付金额");

        FinVoucher reversal = voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL, claim.getId());
        assertEquals(after.getReverseVoucherNo(), reversal.getDocNo());
        assertEquals(LocalDate.now(), reversal.getVoucherDate());
        assertTrue(reversal.getRemark().contains("红冲原凭证"), reversal.getRemark());
        List<FinVoucherLine> lines = linesOf(reversal.getId());
        assertEquals(3, lines.size());
        assertLine(lines.get(0), "2241", "500", "0");
        assertLine(lines.get(1), "6602", "0", "300");
        assertLine(lines.get(2), "6602", "0", "200");
        assertEquals("测试摘要-6602", lines.get(2).getSummary(), "费用明细摘要原样带回");

        // 原凭证保持 POSTED（红冲不是作废）
        assertEquals("POSTED", voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM, claim.getId()).getStatus());
        assertEquals(0L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ExpenseClaimService.BIZ_TYPE_PAYMENT_REVERSAL)
                .eq(FinVoucher::getBizId, claim.getId())));
    }

    @Test
    @DisplayName("T2 PAID（UNPAID 已付款）红冲：2 张（借 1002 / 贷 2241 + 借 2241 / 贷 6602），2241 净 0")
    void reversePaidUnpaid() {
        FinExpenseClaim claim = paidUnpaidClaim("500");
        ExpenseClaimView view = claimService.reverse(claim.getId(), REASON);

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_REVERSED, after.getStatus());
        assertNotNull(after.getReversePayVoucherId(), "付过款的单必须有付款红冲");
        assertEquals(LocalDate.now(), after.getReversedDate());
        assertEquals(CLAIM_DATE, after.getPaidDate(), "付款日是历史事实，红冲不改它");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getPayableAmount()));

        FinVoucher payReversal = voucherOf(ExpenseClaimService.BIZ_TYPE_PAYMENT_REVERSAL, claim.getId());
        assertLine(linesOf(payReversal.getId()).get(0), "1002", "500", "0");
        assertLine(linesOf(payReversal.getId()).get(1), "2241", "0", "500");

        FinVoucher claimReversal = voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL, claim.getId());
        assertEquals(2, linesOf(claimReversal.getId()).size());
        assertLine(linesOf(claimReversal.getId()).get(0), "2241", "500", "0");
        assertLine(linesOf(claimReversal.getId()).get(1), "6602", "0", "500");

        // 2241 全链：挂账贷 500 + 付款借 500 + 付款红冲贷 500 + 费用红冲借 500 = 0
        assertEquals(0, subjectNet("2241", claim.getId()).compareTo(BigDecimal.ZERO),
                "2241 红冲后必须归零，否则退回来的钱无处可挂");
        // 1002：付款贷 500 + 付款红冲借 500 = 0（现金回流）
        assertEquals(0, subjectNet("1002", claim.getId()).compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("T3 BANK 单（审核即付）红冲：只有 1 张，借 1002 / 贷 6601，不得出现 2241 行")
    void reverseBankClaim() {
        FinExpenseClaim claim = approvedCash("BANK", "1002", "150", "6601");
        claimService.reverse(claim.getId(), REASON);

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_REVERSED, after.getStatus());
        assertNull(after.getReversePayVoucherId(), "直接付现的单只有一张凭证，不能凭空造付款红冲");
        assertEquals(0L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ExpenseClaimService.BIZ_TYPE_PAYMENT_REVERSAL)
                .eq(FinVoucher::getBizId, claim.getId())));

        List<FinVoucherLine> lines = linesOf(
                voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL, claim.getId()).getId());
        assertEquals(2, lines.size());
        assertLine(lines.get(0), "1002", "150", "0");
        assertLine(lines.get(1), "6601", "0", "150");
        assertTrue(lines.stream().noneMatch(l -> "2241".equals(l.getSubjectCode())),
                "该单从未挂账，红冲里出现 2241 会把其他应付款打成借方余额");
    }

    @Test
    @DisplayName("T4 CASH 单红冲：1 张，借 1001 / 贷 6603，同样不出现 2241")
    void reverseCashClaim() {
        FinExpenseClaim claim = approvedCash("CASH", "1001", "80", "6603");
        claimService.reverse(claim.getId(), REASON);

        List<FinVoucherLine> lines = linesOf(
                voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL, claim.getId()).getId());
        assertEquals(2, lines.size());
        assertLine(lines.get(0), "1001", "80", "0");
        assertLine(lines.get(1), "6603", "0", "80");
        assertTrue(lines.stream().noneMatch(l -> "2241".equals(l.getSubjectCode())));
    }

    // ------------------------------------------------------------ 守卫（T5~T10）

    @Test
    @DisplayName("T5 DRAFT / SUBMITTED / REJECTED 红冲：全部 30002，且不产生任何凭证")
    void onlyApprovedOrPaidCanReverse() {
        FinExpenseClaim draft = claimService.create(request(CLAIM_DATE, "UNPAID", null, item("6602", "100")));
        assertRevise30002(draft.getId(), "DRAFT");

        FinExpenseClaim submitted = claimService.create(request(CLAIM_DATE, "UNPAID", null, item("6602", "100")));
        claimService.submit(submitted.getId());
        assertRevise30002(submitted.getId(), "SUBMITTED");

        FinExpenseClaim rejected = claimService.create(request(CLAIM_DATE, "UNPAID", null, item("6602", "100")));
        claimService.submit(rejected.getId());
        claimService.reject(rejected.getId(), "发票不合规");
        assertRevise30002(rejected.getId(), "REJECTED");

        assertEquals(0L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType,
                        ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL,
                        ExpenseClaimService.BIZ_TYPE_PAYMENT_REVERSAL)));
    }

    @Test
    @DisplayName("T6 重复红冲：30002「已红冲」，凭证数不变（post 幂等返回，只能靠状态拦，坑 52）")
    void doubleReverseRejected() {
        FinExpenseClaim claim = approvedUnpaid("300");
        claimService.reverse(claim.getId(), REASON);
        long before = countReversals(claim.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), "再冲一次"));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertEquals(FinExpenseClaim.STATUS_REVERSED, claimMapper.selectById(claim.getId()).getStatus());
        assertEquals(before, countReversals(claim.getId()), "第二次红冲不能多出凭证");
    }

    @Test
    @DisplayName("T7 原因空 / 全空格 / 超 200 字：10001，状态不变")
    void reasonRequired() {
        FinExpenseClaim claim = approvedUnpaid("100");

        BusinessException blank = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), "   "));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), blank.getCode());
        assertTrue(blank.getMessage().contains("原因"), blank.getMessage());

        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), "错".repeat(201)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), tooLong.getCode());

        assertEquals(FinExpenseClaim.STATUS_APPROVED, claimMapper.selectById(claim.getId()).getStatus());
        assertEquals(0L, countReversals(claim.getId()));
    }

    @Test
    @DisplayName("T8 今天期间已关账：30004，单据仍 APPROVED、凭证一张都没多（先记账后改状态 + 同事务）")
    void closedPeriodBlocksReversal() {
        FinExpenseClaim claim = approvedUnpaid("100");
        closePeriod(YearMonth.now().toString());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), REASON));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_APPROVED, after.getStatus());
        assertNull(after.getReverseVoucherId());
        assertNull(after.getReversedDate());
        assertEquals(0L, countReversals(claim.getId()));
    }

    @Test
    @DisplayName("T9 原记账凭证被作废后红冲：30002「原记账凭证」，不产生红冲凭证")
    void voidedClaimVoucherBlocksReversal() {
        FinExpenseClaim claim = approvedUnpaid("100");
        financeService.voidVoucher(claim.getVoucherId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), REASON));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("原记账凭证"), ex.getMessage());
        assertEquals(0L, countReversals(claim.getId()));
    }

    @Test
    @DisplayName("T10 原付款凭证被作废后红冲：30002「原付款凭证」，费用红冲也不许出（整笔回滚）")
    void voidedPaymentVoucherBlocksReversal() {
        FinExpenseClaim claim = paidUnpaidClaim("100");
        financeService.voidVoucher(claim.getPayVoucherId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.reverse(claim.getId(), REASON));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("原付款凭证"), ex.getMessage());
        assertEquals(0L, countReversals(claim.getId()), "守卫在记账之前，一张红冲凭证都不该落");
    }

    // ------------------------------------------------------------ 红冲后封死与报表（T11~T14）

    @Test
    @DisplayName("T11 红冲后：付款 / 编辑 / 删除 / 提交 / 再审核 全部 30002")
    void reversedIsTerminal() {
        FinExpenseClaim claim = paidUnpaidClaim("100");
        claimService.reverse(claim.getId(), REASON);

        assert30002(() -> claimService.pay(claim.getId(), payRequest()));
        assert30002(() -> claimService.update(claim.getId(),
                request(CLAIM_DATE, "UNPAID", null, item("6602", "999"))));
        assert30002(() -> claimService.delete(claim.getId()));
        assert30002(() -> claimService.submit(claim.getId()));
        assert30002(() -> claimService.approve(claim.getId()));

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_REVERSED, after.getStatus());
        assertEquals(0, new BigDecimal("100").compareTo(after.getTotalAmount()), "编辑没有生效");
    }

    @Test
    @DisplayName("T12 现金流：BANK 300 与同期间红冲相抵归 0，未映射为空且借贷平衡")
    void cashFlowNetsToZero() {
        FinExpenseClaim claim = approvedCash("BANK", "1002", "300", "6602");
        // 区间右端取今天：红冲凭证日期是今天，用 claim_date 当右端会把它挡在区间外
        LocalDate monthStart = YearMonth.now().atDay(1);
        LocalDate today = LocalDate.now();
        CashFlowView before = cashFlowService.report(monthStart, today);
        assertEquals(0, new BigDecimal("-300").compareTo(
                operatingAmount(before, "支付其他与经营活动有关的现金")));

        claimService.reverse(claim.getId(), REASON);
        CashFlowView after = cashFlowService.report(monthStart, today);
        assertEquals(0, BigDecimal.ZERO.compareTo(
                operatingAmount(after, "支付其他与经营活动有关的现金")),
                "同期间红冲后现金流出必须归 0");
        assertTrue(after.getUnmapped().isEmpty(), "红冲凭证明细科目都是已配置的");
        assertTrue(Boolean.TRUE.equals(after.getBalanced()), "直接法借贷必须仍平衡");
    }

    @Test
    @DisplayName("T13 跨期间：上月费用本月红冲，上月利润表不变、本月为负，上月现金流出不变")
    void crossPeriodReversalKeepsLastMonth() {
        // 上月费用 100（现金流出记上月），本月红冲（现金回流记本月）
        YearMonth prevMonth = YearMonth.now().minusMonths(1);
        YearMonth thisMonth = YearMonth.now();
        FinExpenseClaim lastMonth = approvedCashAt(LAST_MONTH_DATE, "BANK", "1002", "100", "6602");

        BigDecimal beforeProfit = profitOf(prevMonth);
        BigDecimal beforeCash = operatingAmount(cashFlowService.report(
                prevMonth.atDay(1), prevMonth.atEndOfMonth()), "支付其他与经营活动有关的现金");

        claimService.reverse(lastMonth.getId(), REASON);

        assertEquals(0, beforeProfit.compareTo(profitOf(prevMonth)), "上月利润表不能被红冲改写");
        assertEquals(0, beforeCash.compareTo(operatingAmount(cashFlowService.report(
                prevMonth.atDay(1), prevMonth.atEndOfMonth()), "支付其他与经营活动有关的现金")),
                "上月现金流出不能被红冲改写");
        assertTrue(profitOf(thisMonth).signum() > 0, "红冲让本月费用变负，本月利润因此增加");
        assertTrue(operatingAmount(
                cashFlowService.report(thisMonth.atDay(1), LocalDate.now()),
                "支付其他与经营活动有关的现金").signum() > 0, "本月现金回流显示为正数，含义是退回");
    }

    @Test
    @DisplayName("T14 红冲回包：留痕 6 列齐全、凭证号可追、原记账/付款凭证仍 POSTED")
    void reversalTraceability() {
        FinExpenseClaim claim = paidUnpaidClaim("66");
        ExpenseClaimView view = claimService.reverse(claim.getId(), "供应商开错票");

        FinExpenseClaim claimOut = view.getClaim();
        assertEquals(FinExpenseClaim.STATUS_REVERSED, claimOut.getStatus());
        assertEquals("供应商开错票", claimOut.getReverseReason());
        assertEquals(LocalDate.now(), claimOut.getReversedDate());
        assertNotNull(claimOut.getReverseVoucherNo());
        assertNotNull(claimOut.getReversePayVoucherNo());
        assertEquals(1, view.getItems().size(), "明细仍可查（红冲不删明细）");

        FinVoucher claimOriginal = voucherMapper.selectById(claim.getVoucherId());
        assertEquals("POSTED", claimOriginal.getStatus(), "原凭证保持 POSTED，红冲是另记一笔");
        FinVoucher payOriginal = voucherMapper.selectById(claim.getPayVoucherId());
        assertEquals("POSTED", payOriginal.getStatus());
    }

    // ------------------------------------------------------------ 工具

    private ExpenseClaimSaveRequest request(LocalDate claimDate, String payMethod, String cashSubject,
                                           ExpenseClaimSaveRequest.Item... items) {
        ExpenseClaimSaveRequest req = new ExpenseClaimSaveRequest();
        req.setClaimDate(claimDate);
        req.setClaimantName("张三");
        req.setDeptName("财务部");
        req.setExpenseType(FinExpenseClaim.TYPE_TRAVEL);
        req.setPayMethod(payMethod);
        req.setCashSubjectCode(cashSubject);
        req.setItems(List.of(items));
        return req;
    }

    private ExpenseClaimSaveRequest.Item item(String subjectCode, String amount) {
        ExpenseClaimSaveRequest.Item item = new ExpenseClaimSaveRequest.Item();
        item.setSubjectCode(subjectCode);
        item.setAmount(new BigDecimal(amount));
        item.setSummary("测试摘要-" + subjectCode);
        return item;
    }

    private ExpenseClaimPayRequest payRequest() {
        ExpenseClaimPayRequest req = new ExpenseClaimPayRequest();
        req.setPaidDate(CLAIM_DATE);
        req.setCashSubjectCode("1002");
        return req;
    }

    /** UNPAID 单：建单 → 提交 → 审核（落 APPROVED，挂 2241），金额为传入各项之和 */
    private FinExpenseClaim approvedUnpaid(String... amounts) {
        ExpenseClaimSaveRequest.Item[] items = new ExpenseClaimSaveRequest.Item[amounts.length];
        for (int i = 0; i < amounts.length; i++) {
            items[i] = item("6602", amounts[i]);
        }
        FinExpenseClaim claim = claimService.create(request(CLAIM_DATE, "UNPAID", null, items));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());
        return claimMapper.selectById(claim.getId());
    }

    /** UNPAID 单：建 → 提交 → 审核 → 付款（落 PAID，两张凭证） */
    private FinExpenseClaim paidUnpaidClaim(String amount) {
        FinExpenseClaim claim = approvedUnpaid(amount);
        claimService.pay(claim.getId(), payRequest());
        return claimMapper.selectById(claim.getId());
    }

    /** CASH/BANK 单：建 → 提交 → 审核（审核即付现，落 PAID，一张凭证） */
    private FinExpenseClaim approvedCash(String payMethod, String cashSubject, String amount,
                                         String subjectCode) {
        return approvedCashAt(CLAIM_DATE, payMethod, cashSubject, amount, subjectCode);
    }

    private FinExpenseClaim approvedCashAt(LocalDate claimDate, String payMethod, String cashSubject,
                                           String amount, String subjectCode) {
        FinExpenseClaim claim = claimService.create(
                request(claimDate, payMethod, cashSubject, item(subjectCode, amount)));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());
        return claimMapper.selectById(claim.getId());
    }

    /** 某个科目在这张单所有凭证里的净额（借 − 贷），只算 2241/1002 这类往来与现金科目 */
    private BigDecimal subjectNet(String subjectCode, Long claimId) {
        List<FinVoucher> vouchers = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizId, claimId));
        BigDecimal net = BigDecimal.ZERO;
        for (FinVoucher voucher : vouchers) {
            for (FinVoucherLine line : linesOf(voucher.getId())) {
                if (!subjectCode.equals(line.getSubjectCode())) {
                    continue;
                }
                BigDecimal debit = line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount();
                BigDecimal credit = line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount();
                net = net.add(debit).subtract(credit);
            }
        }
        return net;
    }

    /** 按月取净利润：区间按传入的月份算，不写死具体年月（否则跨月就跑错位） */
    private BigDecimal profitOf(YearMonth month) {
        return profitStatementService.build(month.atDay(1), month.atEndOfMonth(), false)
                .getMetrics().getNetProfit();
    }

    private void closePeriod(String period) {
        FinPeriod row = new FinPeriod();
        row.setPeriod(period);
        row.setStatus("CLOSED");
        periodMapper.insert(row);
    }

    private long countReversals(Long claimId) {
        return voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType,
                        ExpenseClaimService.BIZ_TYPE_CLAIM_REVERSAL,
                        ExpenseClaimService.BIZ_TYPE_PAYMENT_REVERSAL)
                .eq(FinVoucher::getBizId, claimId));
    }

    private void assertRevise30002(Long id, String status) {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.reverse(id, REASON), status + " 不该能红冲");
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode(), status);
        assertTrue(ex.getMessage().contains(status), ex.getMessage());
    }

    private void assert30002(org.junit.jupiter.api.function.Executable action) {
        BusinessException ex = assertThrows(BusinessException.class, action);
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
    }

    private FinVoucher voucherOf(String bizType, Long bizId) {
        FinVoucher voucher = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, bizType)
                .eq(FinVoucher::getBizId, bizId)
                .last("LIMIT 1"));
        assertTrue(voucher != null, bizType + " 凭证没生成");
        return voucher;
    }

    private List<FinVoucherLine> linesOf(Long voucherId) {
        return new ArrayList<>(voucherLineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>()
                        .eq(FinVoucherLine::getVoucherId, voucherId)
                        .orderByAsc(FinVoucherLine::getLineNo)));
    }

    private void assertLine(FinVoucherLine line, String subjectCode, String debit, String credit) {
        assertEquals(subjectCode, line.getSubjectCode());
        BigDecimal actualDebit = line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount();
        BigDecimal actualCredit = line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount();
        assertEquals(0, new BigDecimal(debit).compareTo(actualDebit),
                subjectCode + " 借方应为 " + debit + "，实际 " + actualDebit);
        assertEquals(0, new BigDecimal(credit).compareTo(actualCredit),
                subjectCode + " 贷方应为 " + credit + "，实际 " + actualCredit);
    }

    private BigDecimal operatingAmount(CashFlowView view, String item) {
        for (CashFlowSection section : view.getSections()) {
            if (!"OPERATING".equals(section.getCategory())) {
                continue;
            }
            for (CashFlowRow row : section.getRows()) {
                if (item.equals(row.getItem())) {
                    return row.getAmount();
                }
            }
        }
        return BigDecimal.ZERO;
    }
}
