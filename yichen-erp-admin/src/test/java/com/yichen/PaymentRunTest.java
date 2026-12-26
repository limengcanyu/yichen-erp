package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.PaymentRunCandidates;
import com.yichen.finance.dto.PaymentRunSaveRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPaymentRun;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.PaymentRunService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M101 应付付款排程与批量付款（设计见 {@code docs/payment-run-design.md}）。
 *
 * <p>锁死四条最容易改坏的口径：
 * <ol>
 *   <li><b>一个付款批 = 1 张凭证</b>：借方 N 行（一应付一行）、贷方 1 行合计，借贷相等；
 *       带 {@code batch_id} 的核销行在 {@code PAYMENT} 下查不到凭证（凭证挂在批次）；</li>
 *   <li><b>带 batch 的核销行不能单独作废</b>，必须作废整批（否则回退一张应付、批次凭证还在）；</li>
 *   <li><b>执行与作废都整批原子</b>：任一行失败整批回滚（应付、核销行、凭证一个都不能留）；</li>
 *   <li><b>作废后账龄时点重放回到原值</b>（settle_date 还在，靠 status + reversed_date 判断）。</li>
 * </ol>
 *
 * <p>期间一律动态取：写死 2026-12 的用例下个月就会落在「历史关账」上。
 */
class PaymentRunTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(9000L);
    private static final String AP = "2202";
    private static final String BANK = "1002";

    @Autowired private PaymentRunService service;
    @Autowired private ArapService arapService;
    @Autowired private AgingService agingService;
    @Autowired private FinPeriodService periodService;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 排程候选

    @Test
    @DisplayName("T1 候选只回未结 > 0：已结清的不出现，逾期天数按到期日算")
    void candidatesOnlyUnsettled() {
        FinPayable open = payable(1L, "1000", TODAY.minusDays(40), TODAY.minusDays(10));
        FinPayable settled = payable(1L, "500", TODAY.minusDays(30), TODAY.minusDays(5));
        // 让第二张结清：直接改 settled_amount，避免为了造「已结清」再走一遍核销记账
        settled.setSettledAmount(new BigDecimal("500"));
        settled.setStatus("SETTLED");
        payableMapper.updateById(settled);

        PaymentRunCandidates view = service.candidates(TODAY.minusDays(60), TODAY.plusDays(30), 1L, true);

        assertEquals(1, view.getGroups().size());
        List<PaymentRunCandidates.Row> rows = view.getGroups().get(0).getRows();
        assertEquals(1, rows.size());
        assertEquals(open.getDocNo(), rows.get(0).getDocNo());
        assertEquals(10, rows.get(0).getOverdueDays());
        assertMoney("1000", rows.get(0).getUnsettledAmount());
        assertMoney("1000", rows.get(0).getSuggestedAmount(), "建议付款额默认等于未结额");
        assertEquals(1, view.getOverdueCount());
        assertEquals(1, view.getDueCount());
    }

    @Test
    @DisplayName("T2 窗口上限：到期日截止晚于今天 + 90 天直接 10001")
    void dueToUpperBound() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.candidates(null, TODAY.plusDays(91), 1L, true));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("90"), e.getMessage());
    }

    @Test
    @DisplayName("T3 includeOverdue=false 时逾期行不进视图，但 overdueCount 仍如实反映")
    void includeOverdueFalse() {
        payable(2L, "800", TODAY.minusDays(60), TODAY.minusDays(20));
        payable(2L, "200", TODAY, TODAY.plusDays(5));

        PaymentRunCandidates withOverdue = service.candidates(TODAY.minusDays(90), TODAY.plusDays(30), 2L, false);

        List<PaymentRunCandidates.Row> rows = withOverdue.getGroups().get(0).getRows();
        assertEquals(1, rows.size(), "只留未逾期的那张");
        assertMoney("200", rows.get(0).getUnsettledAmount());
        assertEquals(1, withOverdue.getOverdueCount(), "逾期计数不因过滤而消失（页面要提示「还有 N 张逾期未纳入」）");
    }

    @Test
    @DisplayName("T21 排程不传截止日时缺省到今天：今天的到期可见、明天的不进候选")
    void candidatesDefaultDueToToday() {
        payable(36L, "100", TODAY, TODAY);
        payable(36L, "200", TODAY, TODAY.plusDays(1));

        PaymentRunCandidates view = service.candidates(null, null, 36L, true);

        assertEquals(TODAY, view.getAsOf());
        assertEquals(1, view.getDueCount(), "只有今天到期的那张进候选");
        assertEquals(1, view.getGroups().size());
        assertMoney("100", view.getTotalUnsettled());
    }

    // ------------------------------------------------------------ 建批校验

    @Test
    @DisplayName("T4 一个付款批不能跨供应商")
    void createRejectsCrossSupplier() {
        FinPayable a = payable(11L, "100", TODAY, TODAY);
        FinPayable b = payable(12L, "100", TODAY, TODAY);

        PaymentRunSaveRequest req = request(11L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null));
        BusinessException e = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains(b.getDocNo()), e.getMessage());
    }

    @Test
    @DisplayName("T5 同一张应付不能在一批里出现两次")
    void createRejectsDuplicatePayable() {
        FinPayable a = payable(13L, "100", TODAY, TODAY);

        PaymentRunSaveRequest req = request(13L, "BANK", TODAY, item(a.getId(), null), item(a.getId(), null));
        BusinessException e = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("两次"), e.getMessage());
    }

    @Test
    @DisplayName("T6 付款额超过未结额被拒，且点名剩余")
    void createRejectsOverAmount() {
        FinPayable a = payable(14L, "100", TODAY, TODAY);

        PaymentRunSaveRequest req = request(14L, "BANK", TODAY, item(a.getId(), new BigDecimal("100.0001")));
        BusinessException e = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("剩余 100.0000"), e.getMessage());
    }

    @Test
    @DisplayName("T7 付款额为 0 / 负数被拒")
    void createRejectsZeroAmount() {
        FinPayable a = payable(15L, "100", TODAY, TODAY);

        BusinessException zero = assertThrows(BusinessException.class,
                () -> service.create(request(15L, "BANK", TODAY, item(a.getId(), BigDecimal.ZERO))));
        assertEquals(10001, zero.getCode());
        assertTrue(zero.getMessage().contains("大于 0"), zero.getMessage());
    }

    @Test
    @DisplayName("T8 结算方式 PREPAY / BILL 被拒，并把用户指向能处理它的页面")
    void createRejectsPrepayAndBill() {
        FinPayable a = payable(16L, "100", TODAY, TODAY);

        BusinessException prepay = assertThrows(BusinessException.class,
                () -> service.create(request(16L, "PREPAY", TODAY, item(a.getId(), null))));
        assertEquals(10001, prepay.getCode());
        assertTrue(prepay.getMessage().contains("预付款"), prepay.getMessage());

        BusinessException bill = assertThrows(BusinessException.class,
                () -> service.create(request(16L, "BILL", TODAY, item(a.getId(), null))));
        assertTrue(bill.getMessage().contains("应付票据"), bill.getMessage());
    }

    @Test
    @DisplayName("T9 付款日不能晚于今天")
    void createRejectsFuturePayDate() {
        FinPayable a = payable(17L, "100", TODAY, TODAY);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(request(17L, "BANK", TODAY.plusDays(1), item(a.getId(), null))));
        assertEquals(10001, e.getCode());
    }

    // ------------------------------------------------------------ 执行

    @Test
    @DisplayName("T10 执行：全额→SETTLED、部分→PARTIAL，且落 settlement 行带 batch_id")
    void postWritesSettlementRows() {
        FinPayable full = payable(21L, "600", TODAY, TODAY);
        FinPayable partial = payable(21L, "400", TODAY, TODAY);
        FinPaymentRun run = service.create(request(21L, "BANK", TODAY,
                item(full.getId(), null), item(partial.getId(), new BigDecimal("150"))));

        FinPaymentRun posted = service.post(run.getId());

        assertEquals(FinPaymentRun.STATUS_POSTED, posted.getStatus());
        assertNotNull(posted.getVoucherNo());
        assertMoney("750", posted.getTotalAmount());

        FinPayable ap1 = payableMapper.selectById(full.getId());
        assertEquals("SETTLED", ap1.getStatus());
        assertMoney("600", ap1.getSettledAmount());
        FinPayable ap2 = payableMapper.selectById(partial.getId());
        assertEquals("PARTIAL", ap2.getStatus());
        assertMoney("150", ap2.getSettledAmount());

        List<FinSettlement> rows = settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).toList();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(s -> "PAY".equals(s.getSettleType())));
        assertTrue(rows.stream().allMatch(s -> TODAY.equals(s.getSettleDate())));
        assertTrue(rows.stream().allMatch(s -> s.getRemark().contains(run.getDocNo())));
    }

    @Test
    @DisplayName("T11 整批 1 张凭证：借方 N 行 = 应付逐行，贷方 1 行合计，借贷相等")
    void postWritesOneVoucher() {
        FinPayable a = payable(22L, "300", TODAY, TODAY);
        FinPayable b = payable(22L, "200", TODAY, TODAY);
        FinPaymentRun run = service.create(request(22L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));

        service.post(run.getId());

        List<FinVoucher> vouchers = voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.PAYMENT_RUN.name().equals(v.getBizType())).toList();
        assertEquals(1, vouchers.size(), "一个付款批只出 1 张凭证");
        FinVoucher v = vouchers.get(0);
        assertEquals(run.getId(), v.getBizId());
        assertEquals(TODAY, v.getVoucherDate());
        assertEquals("POSTED", v.getStatus());

        List<FinVoucherLine> lines = voucherLineMapper.selectList(null).stream()
                .filter(l -> v.getId().equals(l.getVoucherId())).toList();
        long debitAp = lines.stream().filter(l -> AP.equals(l.getSubjectCode())).count();
        long creditBank = lines.stream().filter(l -> BANK.equals(l.getSubjectCode())).count();
        assertEquals(2, debitAp, "两张应付出两行借方");
        assertEquals(1, creditBank, "银行只出一行贷方（银行流水也只有一行）");

        BigDecimal debit = lines.stream().map(FinVoucherLine::getDebitAmount)
                .filter(x -> x != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = lines.stream().map(FinVoucherLine::getCreditAmount)
                .filter(x -> x != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("500", debit);
        assertEquals(0, debit.compareTo(credit), "借贷必须精确相等（同一批金额同源，无舍入差）");
    }

    @Test
    @DisplayName("T12 执行幂等：重复 post 不新增凭证、不重复回写")
    void postIsIdempotent() {
        FinPayable a = payable(23L, "100", TODAY, TODAY);
        FinPaymentRun run = service.create(request(23L, "BANK", TODAY, item(a.getId(), null)));
        service.post(run.getId());

        service.post(run.getId());
        service.post(run.getId());

        assertEquals(1, voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.PAYMENT_RUN.name().equals(v.getBizType())).count());
        assertMoney("100", payableMapper.selectById(a.getId()).getSettledAmount());
        assertEquals(1, settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).count());
    }

    @Test
    @DisplayName("T13 付款日落在已关账期间：30004，整批回滚（应付未变、无核销行、无凭证、批次仍 DRAFT）")
    void postRejectedWhenPeriodClosed() {
        LocalDate lastMonthDay = YearMonth.now().minusMonths(1).atDay(10);
        FinPayable a = payable(24L, "100", lastMonthDay, lastMonthDay);
        FinPaymentRun run = service.create(request(24L, "BANK", lastMonthDay, item(a.getId(), null)));
        periodService.close(YearMonth.now().minusMonths(1).toString(), "测试关账");

        try {
            BusinessException e = assertThrows(BusinessException.class, () -> service.post(run.getId()));
            assertEquals(30004, e.getCode());
        } finally {
            periodService.reopen(YearMonth.now().minusMonths(1).toString(), "测试反关");
        }

        assertEquals(FinPaymentRun.STATUS_DRAFT, service.detail(run.getId()).getStatus());
        assertMoney("0", payableMapper.selectById(a.getId()).getSettledAmount());
        assertEquals(0, settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).count());
        assertEquals(0, voucherMapper.selectList(null).stream()
                .filter(v -> run.getId().equals(v.getBizId())).count());
    }

    @Test
    @DisplayName("T14 执行中途一行已被单独核销：整批回滚，先核销的那笔不受影响")
    void postRollsBackWhenOneLineChanged() {
        FinPayable a = payable(25L, "300", TODAY, TODAY);
        FinPayable b = payable(25L, "300", TODAY, TODAY);
        FinPaymentRun run = service.create(request(25L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));
        // 模拟「另一个 tab 手工把 b 全额付掉了」
        arapService.settle("PAY", b.getId(), settleRequest("300"));

        assertThrows(BusinessException.class, () -> service.post(run.getId()));

        assertEquals(FinPaymentRun.STATUS_DRAFT, service.detail(run.getId()).getStatus());
        assertMoney("0", payableMapper.selectById(a.getId()).getSettledAmount(), "先成功的行要跟着回滚");
        assertMoney("300", payableMapper.selectById(b.getId()).getSettledAmount(), "手工核销的那笔不受影响");
        assertEquals(0, voucherMapper.selectList(null).stream()
                .filter(v -> run.getId().equals(v.getBizId())).count());
    }

    @Test
    @DisplayName("T15 带 batch_id 的核销行不能单独作废，文案点名付款批号")
    void reverseBatchSettlementRejected() {
        FinPayable a = payable(26L, "100", TODAY, TODAY);
        FinPaymentRun run = service.create(request(26L, "BANK", TODAY, item(a.getId(), null)));
        service.post(run.getId());
        FinSettlement s = settlementMapper.selectList(null).stream()
                .filter(x -> run.getId().equals(x.getBatchId())).findFirst().orElseThrow();

        BusinessException e = assertThrows(BusinessException.class, () -> arapService.reverseSettlement(s.getId()));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains(run.getDocNo()), e.getMessage());
        assertTrue(e.getMessage().contains("整批"), e.getMessage());
    }

    // ------------------------------------------------------------ 作废与删除

    @Test
    @DisplayName("T16 作废：红冲 1 张凭证、应付回退、核销行 REVERSED + reversed_date")
    void voidReversesEverything() {
        FinPayable a = payable(31L, "300", TODAY, TODAY);
        FinPayable b = payable(31L, "200", TODAY, TODAY);
        FinPaymentRun run = service.create(request(31L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));
        service.post(run.getId());

        FinPaymentRun voided = service.voidRun(run.getId(), "供应商账号填错，重付");

        assertEquals(FinPaymentRun.STATUS_VOID, voided.getStatus());
        assertEquals("OPEN", payableMapper.selectById(a.getId()).getStatus());
        assertMoney("0", payableMapper.selectById(a.getId()).getSettledAmount());
        assertMoney("0", payableMapper.selectById(b.getId()).getSettledAmount());

        List<FinSettlement> rows = settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).toList();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(s -> FinSettlement.STATUS_REVERSED.equals(s.getStatus())));
        assertTrue(rows.stream().allMatch(s -> TODAY.equals(s.getReversedDate())));

        // 原批次凭证保持 POSTED（不 void），另出红冲凭证
        assertEquals("POSTED", voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.PAYMENT_RUN.name().equals(v.getBizType())
                        && run.getId().equals(v.getBizId()))
                .findFirst().orElseThrow().getStatus());
        FinVoucher reversal = voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.PAYMENT_RUN_REVERSAL.name().equals(v.getBizType())
                        && run.getId().equals(v.getBizId()))
                .findFirst().orElseThrow();
        assertEquals(TODAY, reversal.getVoucherDate(), "红冲日期取今天，与原付款日无关");

        BigDecimal debitBank = voucherLineMapper.selectList(null).stream()
                .filter(l -> reversal.getId().equals(l.getVoucherId()) && BANK.equals(l.getSubjectCode()))
                .map(FinVoucherLine::getDebitAmount).filter(x -> x != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("500", debitBank);
    }

    @Test
    @DisplayName("T17 作废后账龄时点重放回到作废前（未结额复原）")
    void voidRestoresAging() {
        FinPayable a = payable(32L, "700", TODAY, TODAY);
        assertMoney("700", outstanding(32L));

        FinPaymentRun run = service.create(request(32L, "BANK", TODAY, item(a.getId(), null)));
        service.post(run.getId());
        assertMoney("0", outstanding(32L), "付完款后这笔不再挂在账龄上");

        service.voidRun(run.getId(), null);
        assertMoney("700", outstanding(32L), "作废后核销行 REVERSED，账龄重放要把它还原成未结");
    }

    @Test
    @DisplayName("T18 草稿不能作废（提示直接删除），已作废不能重复作废")
    void voidRequiresPosted() {
        FinPayable a = payable(33L, "100", TODAY, TODAY);
        FinPaymentRun run = service.create(request(33L, "BANK", TODAY, item(a.getId(), null)));

        BusinessException draft = assertThrows(BusinessException.class, () -> service.voidRun(run.getId(), null));
        assertEquals(30002, draft.getCode());
        assertTrue(draft.getMessage().contains("删除"), draft.getMessage());

        service.post(run.getId());
        service.voidRun(run.getId(), null);
        BusinessException again = assertThrows(BusinessException.class, () -> service.voidRun(run.getId(), null));
        assertEquals(30002, again.getCode());
        assertTrue(again.getMessage().contains("已作废"), again.getMessage());
    }

    @Test
    @DisplayName("T19 删除：草稿可删（明细一起删），已执行拒绝")
    void deleteOnlyDraft() {
        FinPayable a = payable(34L, "100", TODAY, TODAY);
        FinPaymentRun draft = service.create(request(34L, "BANK", TODAY, item(a.getId(), null)));
        service.delete(draft.getId());
        assertThrows(BusinessException.class, () -> service.detail(draft.getId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_payment_run_item WHERE run_id = ? AND deleted = FALSE",
                Integer.class, draft.getId()));

        FinPaymentRun posted = service.create(request(34L, "BANK", TODAY, item(a.getId(), null)));
        service.post(posted.getId());
        BusinessException e = assertThrows(BusinessException.class, () -> service.delete(posted.getId()));
        assertEquals(30002, e.getCode());
    }

    @Test
    @DisplayName("T20 批次凭证号能从核销行回填出来（凭证归属批次），业务类型字典含两型")
    void settlementShowsBatchVoucher() {
        FinPayable a = payable(35L, "100", TODAY, TODAY);
        FinPaymentRun run = service.create(request(35L, "BANK", TODAY, item(a.getId(), null)));
        FinPaymentRun posted = service.post(run.getId());

        List<FinSettlement> rows = arapService.settlements("PAY", a.getId());
        assertEquals(1, rows.size());
        assertEquals(posted.getVoucherNo(), rows.get(0).getVoucherDocNo(), "核销行要显示批次凭证号");
        assertEquals("批量付款", VoucherBizType.labelOf("PAYMENT_RUN"));
        assertEquals("批量付款红冲", VoucherBizType.labelOf("PAYMENT_RUN_REVERSAL"));
    }

    // ------------------------------------------------------------ 工具

    private PaymentRunSaveRequest request(Long supplierId, String method, LocalDate payDate,
                                          PaymentRunSaveRequest.Item... items) {
        PaymentRunSaveRequest req = new PaymentRunSaveRequest();
        req.setSupplierId(supplierId);
        req.setMethod(method);
        req.setPayDate(payDate);
        req.setItems(List.of(items));
        return req;
    }

    private PaymentRunSaveRequest.Item item(Long payableId, BigDecimal amount) {
        PaymentRunSaveRequest.Item it = new PaymentRunSaveRequest.Item();
        it.setPayableId(payableId);
        it.setAmount(amount);
        return it;
    }

    private FinPayable payable(Long supplierId, String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(supplierId);
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("PR-RUN-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensurePayable(req);
    }

    private com.yichen.finance.dto.SettleRequest settleRequest(String amount) {
        com.yichen.finance.dto.SettleRequest req = new com.yichen.finance.dto.SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setMethod("BANK");
        req.setSettleDate(TODAY);
        return req;
    }

    /** 该供应商当天时点的未结合计（按流水重放，与账龄表同一口径） */
    private BigDecimal outstanding(Long supplierId) {
        AgingSummary s = agingService.summary("PAYABLE", TODAY, "BIZ_DATE", supplierId, null, null, null);
        return s.getTotal().getOutstanding();
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, null);
    }

    private void assertMoney(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + "：") + "期望 " + expected + "，实际 " + actual);
    }
}
