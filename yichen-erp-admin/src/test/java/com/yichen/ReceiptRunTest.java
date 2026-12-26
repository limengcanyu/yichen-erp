package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.ReceiptRunCandidates;
import com.yichen.finance.dto.ReceiptRunSaveRequest;
import com.yichen.finance.entity.FinReceiptRun;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.ReceiptRunService;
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
 * M102 应收收款排程与批量收款（设计见 {@code docs/receipt-run-design.md}）。
 *
 * <p>锁死五条最容易改坏的口径：
 * <ol>
 *   <li><b>一个收款批 = 1 张凭证</b>：借 1001|1002 一行合计、贷 1122 逐单一行，借贷相等；</li>
 *   <li><b>带 batch 的核销行不能单独作废</b>，且必须按 {@code batch_type} 指向「收款排程」；</li>
 *   <li><b>执行与作废都整批原子</b>：任一行失败整批回滚；</li>
 *   <li><b>作废后账龄时点重放回到原值</b>；</li>
 *   <li><b>收款批与付款批的 batch_id 互不干扰</b>（两类批共用一个列，靠 batch_type 分流）。</li>
 * </ol>
 *
 * <p>期间一律动态取：写死 2026-12 的用例下个月就会落在「历史关账」上。
 */
class ReceiptRunTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(880000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(8000L);
    private static final String AR = "1122";
    private static final String BANK = "1002";

    @Autowired private ReceiptRunService service;
    @Autowired private ArapService arapService;
    @Autowired private AgingService agingService;
    @Autowired private FinPeriodService periodService;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 排程候选

    @Test
    @DisplayName("T1 候选只回未结 > 0：已结清的不出现，按客户分组、组内按到期日升序")
    void candidatesOnlyUnsettled() {
        FinReceivable later = receivable(41L, "300", TODAY.minusDays(20), TODAY.minusDays(2));
        FinReceivable earlier = receivable(41L, "200", TODAY.minusDays(40), TODAY.minusDays(12));
        FinReceivable settled = receivable(41L, "500", TODAY.minusDays(30), TODAY.minusDays(5));
        settled.setSettledAmount(new BigDecimal("500"));
        settled.setStatus("SETTLED");
        receivableMapper.updateById(settled);

        ReceiptRunCandidates view = service.candidates(TODAY.minusDays(60), TODAY.plusDays(30), 41L, true);

        assertEquals(1, view.getGroups().size());
        List<ReceiptRunCandidates.Row> rows = view.getGroups().get(0).getRows();
        assertEquals(2, rows.size());
        assertEquals(earlier.getDocNo(), rows.get(0).getDocNo(), "组内按到期日升序");
        assertEquals(later.getDocNo(), rows.get(1).getDocNo());
        assertEquals(12, rows.get(0).getOverdueDays());
        assertMoney("200", rows.get(0).getSuggestedAmount(), "建议收款额默认等于未结额");
        assertMoney("500", view.getTotalUnsettled());
        assertEquals(2, view.getDueCount());
        assertEquals(2, view.getOverdueCount());
    }

    @Test
    @DisplayName("T2 候选带最近催收与承诺状态（复用 M85 口径，只读）")
    void candidatesCarryCollectionSummary() {
        FinReceivable ar = receivable(42L, "800", TODAY.minusDays(30), TODAY.minusDays(10));

        ReceiptRunCandidates view = service.candidates(TODAY.minusDays(60), TODAY, 42L, true);

        ReceiptRunCandidates.Row row = view.getGroups().get(0).getRows().get(0);
        assertEquals(0, row.getCollectCount(), "从未催收 = 0，不是 null");
        assertEquals("NONE", row.getPromiseStatus());
        assertNull(row.getPromiseDate());
        assertEquals(ar.getDocNo(), row.getDocNo());
    }

    @Test
    @DisplayName("T3 窗口上限：到期日截止晚于今天 + 90 天直接 10001")
    void dueToUpperBound() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.candidates(null, TODAY.plusDays(91), 43L, true));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("90"), e.getMessage());
    }

    @Test
    @DisplayName("T4 includeOverdue=false 时逾期行不进视图，但 overdueCount 仍如实反映")
    void includeOverdueFalse() {
        receivable(44L, "800", TODAY.minusDays(60), TODAY.minusDays(20));
        receivable(44L, "200", TODAY, TODAY.plusDays(5));

        ReceiptRunCandidates view = service.candidates(TODAY.minusDays(90), TODAY.plusDays(30), 44L, false);

        List<ReceiptRunCandidates.Row> rows = view.getGroups().get(0).getRows();
        assertEquals(1, rows.size(), "只留未逾期的那张");
        assertMoney("200", rows.get(0).getUnsettledAmount());
        assertEquals(1, view.getOverdueCount(), "逾期计数不因过滤而消失");
    }

    @Test
    @DisplayName("T5 排程不传截止日时缺省到今天：今天到期可见、明天的不进候选")
    void candidatesDefaultDueToToday() {
        receivable(45L, "100", TODAY, TODAY);
        receivable(45L, "200", TODAY, TODAY.plusDays(1));

        ReceiptRunCandidates view = service.candidates(null, null, 45L, true);

        assertEquals(TODAY, view.getAsOf());
        assertEquals(1, view.getDueCount());
        assertMoney("100", view.getTotalUnsettled());
    }

    // ------------------------------------------------------------ 建批校验

    @Test
    @DisplayName("T6 一个收款批不能跨客户")
    void createRejectsCrossCustomer() {
        FinReceivable a = receivable(51L, "100", TODAY, TODAY);
        FinReceivable b = receivable(52L, "100", TODAY, TODAY);

        ReceiptRunSaveRequest req = request(51L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null));
        BusinessException e = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains(b.getDocNo()), e.getMessage());
    }

    @Test
    @DisplayName("T7 同一张应收不能在一批里出现两次")
    void createRejectsDuplicateReceivable() {
        FinReceivable a = receivable(53L, "100", TODAY, TODAY);

        ReceiptRunSaveRequest req = request(53L, "BANK", TODAY, item(a.getId(), null), item(a.getId(), null));
        BusinessException e = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("两次"), e.getMessage());
    }

    @Test
    @DisplayName("T8 收款额超过未结额被拒，且点名剩余")
    void createRejectsOverAmount() {
        FinReceivable a = receivable(54L, "100", TODAY, TODAY);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(request(54L, "BANK", TODAY, item(a.getId(), new BigDecimal("100.0001")))));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("剩余 100.0000"), e.getMessage());
    }

    @Test
    @DisplayName("T9 收款额为 0 被拒")
    void createRejectsZeroAmount() {
        FinReceivable a = receivable(55L, "100", TODAY, TODAY);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(request(55L, "BANK", TODAY, item(a.getId(), BigDecimal.ZERO))));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("大于 0"), e.getMessage());
    }

    @Test
    @DisplayName("T10 收款日不能晚于今天")
    void createRejectsFutureReceiptDate() {
        FinReceivable a = receivable(56L, "100", TODAY, TODAY);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(request(56L, "BANK", TODAY.plusDays(1), item(a.getId(), null))));
        assertEquals(10001, e.getCode());
    }

    @Test
    @DisplayName("T11 方式 BILL 被拒并指向「应收票据」页；PREPAY 也拒")
    void createRejectsBillAndPrepay() {
        FinReceivable a = receivable(57L, "100", TODAY, TODAY);

        BusinessException bill = assertThrows(BusinessException.class,
                () -> service.create(request(57L, "BILL", TODAY, item(a.getId(), null))));
        assertEquals(10001, bill.getCode());
        assertTrue(bill.getMessage().contains("应收票据"), bill.getMessage());

        BusinessException prepay = assertThrows(BusinessException.class,
                () -> service.create(request(57L, "PREPAY", TODAY, item(a.getId(), null))));
        assertTrue(prepay.getMessage().contains("预收"), prepay.getMessage());
    }

    // ------------------------------------------------------------ 执行

    @Test
    @DisplayName("T12 执行：全额→SETTLED、部分→PARTIAL，settlement 行带 batch_id + batch_type=RECEIPT_RUN")
    void postWritesSettlementRows() {
        FinReceivable full = receivable(61L, "600", TODAY, TODAY);
        FinReceivable partial = receivable(61L, "400", TODAY, TODAY);
        FinReceiptRun run = service.create(request(61L, "BANK", TODAY,
                item(full.getId(), null), item(partial.getId(), new BigDecimal("150"))));

        FinReceiptRun posted = service.post(run.getId());

        assertEquals(FinReceiptRun.STATUS_POSTED, posted.getStatus());
        assertNotNull(posted.getVoucherNo());
        assertMoney("750", posted.getTotalAmount());

        FinReceivable ar1 = receivableMapper.selectById(full.getId());
        assertEquals("SETTLED", ar1.getStatus());
        assertMoney("600", ar1.getSettledAmount());
        FinReceivable ar2 = receivableMapper.selectById(partial.getId());
        assertEquals("PARTIAL", ar2.getStatus());
        assertMoney("150", ar2.getSettledAmount());

        List<FinSettlement> rows = settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).toList();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(s -> "RECEIVE".equals(s.getSettleType())));
        assertTrue(rows.stream().allMatch(s -> FinSettlement.BATCH_TYPE_RECEIPT_RUN.equals(s.getBatchType())));
        assertTrue(rows.stream().allMatch(s -> TODAY.equals(s.getSettleDate())));
        assertTrue(rows.stream().allMatch(s -> s.getRemark().contains(run.getDocNo())));
    }

    @Test
    @DisplayName("T13 整批 1 张凭证：借 1002 一行合计、贷 1122 逐单，借贷精确相等")
    void postWritesOneVoucher() {
        FinReceivable a = receivable(62L, "300", TODAY, TODAY);
        FinReceivable b = receivable(62L, "200", TODAY, TODAY);
        FinReceiptRun run = service.create(request(62L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));

        service.post(run.getId());

        List<FinVoucher> vouchers = voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.RECEIPT_RUN.name().equals(v.getBizType())).toList();
        assertEquals(1, vouchers.size(), "一个收款批只出 1 张凭证");
        FinVoucher v = vouchers.get(0);
        assertEquals(run.getId(), v.getBizId());
        assertEquals(TODAY, v.getVoucherDate());
        assertEquals("POSTED", v.getStatus());

        List<FinVoucherLine> lines = voucherLineMapper.selectList(null).stream()
                .filter(l -> v.getId().equals(l.getVoucherId())).toList();
        assertEquals(1, lines.stream().filter(l -> BANK.equals(l.getSubjectCode())).count(), "银行只一行借方");
        assertEquals(2, lines.stream().filter(l -> AR.equals(l.getSubjectCode())).count(), "两张应收出两行贷方");

        BigDecimal debit = lines.stream().map(FinVoucherLine::getDebitAmount)
                .filter(x -> x != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = lines.stream().map(FinVoucherLine::getCreditAmount)
                .filter(x -> x != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("500", debit);
        assertEquals(0, debit.compareTo(credit), "借贷必须精确相等");
    }

    @Test
    @DisplayName("T14 执行幂等：重复 post 不新增凭证、不重复回写")
    void postIsIdempotent() {
        FinReceivable a = receivable(63L, "100", TODAY, TODAY);
        FinReceiptRun run = service.create(request(63L, "BANK", TODAY, item(a.getId(), null)));
        service.post(run.getId());

        service.post(run.getId());
        service.post(run.getId());

        assertEquals(1, voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.RECEIPT_RUN.name().equals(v.getBizType())).count());
        assertMoney("100", receivableMapper.selectById(a.getId()).getSettledAmount());
        assertEquals(1, settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).count());
    }

    @Test
    @DisplayName("T15 收款日落在已关账期间：30004，整批回滚（应收未变、无核销行、无凭证、仍 DRAFT）")
    void postRejectedWhenPeriodClosed() {
        LocalDate lastMonthDay = YearMonth.now().minusMonths(1).atDay(10);
        FinReceivable a = receivable(64L, "100", lastMonthDay, lastMonthDay);
        FinReceiptRun run = service.create(request(64L, "BANK", lastMonthDay, item(a.getId(), null)));
        periodService.close(YearMonth.now().minusMonths(1).toString(), "测试关账");

        try {
            BusinessException e = assertThrows(BusinessException.class, () -> service.post(run.getId()));
            assertEquals(30004, e.getCode());
        } finally {
            periodService.reopen(YearMonth.now().minusMonths(1).toString(), "测试反关");
        }

        assertEquals(FinReceiptRun.STATUS_DRAFT, service.detail(run.getId()).getStatus());
        assertMoney("0", receivableMapper.selectById(a.getId()).getSettledAmount());
        assertEquals(0, settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).count());
        assertEquals(0, voucherMapper.selectList(null).stream()
                .filter(v -> run.getId().equals(v.getBizId())).count());
    }

    @Test
    @DisplayName("T16 执行中途一行已被单独收款：整批回滚，先收的那笔不受影响")
    void postRollsBackWhenOneLineChanged() {
        FinReceivable a = receivable(65L, "300", TODAY, TODAY);
        FinReceivable b = receivable(65L, "300", TODAY, TODAY);
        FinReceiptRun run = service.create(request(65L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));
        // 模拟「另一个 tab 手工把 b 全额收掉了」
        arapService.settle("RECEIVE", b.getId(), settleRequest("300"));

        assertThrows(BusinessException.class, () -> service.post(run.getId()));

        assertEquals(FinReceiptRun.STATUS_DRAFT, service.detail(run.getId()).getStatus());
        assertMoney("0", receivableMapper.selectById(a.getId()).getSettledAmount(), "先成功的行要跟着回滚");
        assertMoney("300", receivableMapper.selectById(b.getId()).getSettledAmount(), "手工核销的那笔不受影响");
        assertEquals(0, voucherMapper.selectList(null).stream()
                .filter(v -> run.getId().equals(v.getBizId())).count());
    }

    @Test
    @DisplayName("T17 带 batch 的核销行不能单独作废，文案点名收款批号与「收款排程」")
    void reverseBatchSettlementRejected() {
        FinReceivable a = receivable(66L, "100", TODAY, TODAY);
        FinReceiptRun run = service.create(request(66L, "BANK", TODAY, item(a.getId(), null)));
        service.post(run.getId());
        FinSettlement s = settlementMapper.selectList(null).stream()
                .filter(x -> run.getId().equals(x.getBatchId())).findFirst().orElseThrow();

        BusinessException e = assertThrows(BusinessException.class, () -> arapService.reverseSettlement(s.getId()));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains(run.getDocNo()), e.getMessage());
        assertTrue(e.getMessage().contains("收款排程"), e.getMessage());
    }

    // ------------------------------------------------------------ 作废与删除

    @Test
    @DisplayName("T18 作废：红冲 1 张凭证（借 1122 / 贷 1002）、应收回退、核销行 REVERSED")
    void voidReversesEverything() {
        FinReceivable a = receivable(71L, "300", TODAY, TODAY);
        FinReceivable b = receivable(71L, "200", TODAY, TODAY);
        FinReceiptRun run = service.create(request(71L, "BANK", TODAY, item(a.getId(), null), item(b.getId(), null)));
        service.post(run.getId());

        FinReceiptRun voided = service.voidRun(run.getId(), "客户回款被退回");

        assertEquals(FinReceiptRun.STATUS_VOID, voided.getStatus());
        assertEquals("OPEN", receivableMapper.selectById(a.getId()).getStatus());
        assertMoney("0", receivableMapper.selectById(a.getId()).getSettledAmount());
        assertMoney("0", receivableMapper.selectById(b.getId()).getSettledAmount());

        List<FinSettlement> rows = settlementMapper.selectList(null).stream()
                .filter(s -> run.getId().equals(s.getBatchId())).toList();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(s -> FinSettlement.STATUS_REVERSED.equals(s.getStatus())));
        assertTrue(rows.stream().allMatch(s -> TODAY.equals(s.getReversedDate())));

        assertEquals("POSTED", voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.RECEIPT_RUN.name().equals(v.getBizType())
                        && run.getId().equals(v.getBizId()))
                .findFirst().orElseThrow().getStatus(), "原凭证保持 POSTED，另出红冲");
        FinVoucher reversal = voucherMapper.selectList(null).stream()
                .filter(v -> VoucherBizType.RECEIPT_RUN_REVERSAL.name().equals(v.getBizType())
                        && run.getId().equals(v.getBizId()))
                .findFirst().orElseThrow();
        assertEquals(TODAY, reversal.getVoucherDate(), "红冲日期取今天");

        BigDecimal debitAr = voucherLineMapper.selectList(null).stream()
                .filter(l -> reversal.getId().equals(l.getVoucherId()) && AR.equals(l.getSubjectCode()))
                .map(FinVoucherLine::getDebitAmount).filter(x -> x != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("500", debitAr, "红冲把应收记回借方");
        long creditBank = voucherLineMapper.selectList(null).stream()
                .filter(l -> reversal.getId().equals(l.getVoucherId()) && BANK.equals(l.getSubjectCode())
                        && l.getCreditAmount() != null)
                .count();
        assertEquals(1, creditBank);
    }

    @Test
    @DisplayName("T19 作废后账龄时点重放回到作废前（未结额复原）")
    void voidRestoresAging() {
        receivable(72L, "700", TODAY, TODAY);
        assertMoney("700", outstanding(72L));

        FinReceiptRun run = service.create(request(72L, "BANK", TODAY,
                item(openLine(72L), null)));
        service.post(run.getId());
        assertMoney("0", outstanding(72L), "收完款后这笔不再挂在账龄上");

        service.voidRun(run.getId(), null);
        assertMoney("700", outstanding(72L), "作废后核销行 REVERSED，账龄重放要把它还原成未结");
    }

    @Test
    @DisplayName("T20 草稿不能作废（提示直接删除），已作废不能重复作废")
    void voidRequiresPosted() {
        FinReceivable a = receivable(73L, "100", TODAY, TODAY);
        FinReceiptRun run = service.create(request(73L, "BANK", TODAY, item(a.getId(), null)));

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
    @DisplayName("T21 删除：草稿可删（明细一起删），已执行拒绝；删后新建单号不回退")
    void deleteOnlyDraft() {
        FinReceivable a = receivable(74L, "100", TODAY, TODAY);
        FinReceiptRun draft = service.create(request(74L, "BANK", TODAY, item(a.getId(), null)));
        String deletedDocNo = draft.getDocNo();
        service.delete(draft.getId());
        assertThrows(BusinessException.class, () -> service.detail(draft.getId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_receipt_run_item WHERE run_id = ? AND deleted = FALSE",
                Integer.class, draft.getId()));

        FinReceiptRun again = service.create(request(74L, "BANK", TODAY, item(a.getId(), null)));
        assertNotEquals(deletedDocNo, again.getDocNo(), "删掉当天最后一张后单号不能回退（坑 17）");

        FinReceiptRun posted = service.create(request(74L, "BANK", TODAY, item(a.getId(), null)));
        service.post(posted.getId());
        BusinessException e = assertThrows(BusinessException.class, () -> service.delete(posted.getId()));
        assertEquals(30002, e.getCode());
    }

    @Test
    @DisplayName("T22 核销行显示批次凭证号；业务类型字典含「批量收款 / 批量收款红冲」")
    void settlementShowsBatchVoucher() {
        FinReceivable a = receivable(75L, "100", TODAY, TODAY);
        FinReceiptRun run = service.create(request(75L, "BANK", TODAY, item(a.getId(), null)));
        FinReceiptRun posted = service.post(run.getId());

        List<FinSettlement> rows = arapService.settlements("RECEIVE", a.getId());
        assertEquals(1, rows.size());
        assertEquals(posted.getVoucherNo(), rows.get(0).getVoucherDocNo(), "核销行要显示批次凭证号");
        assertEquals("批量收款", VoucherBizType.labelOf("RECEIPT_RUN"));
        assertEquals("批量收款红冲", VoucherBizType.labelOf("RECEIPT_RUN_REVERSAL"));
    }

    // ------------------------------------------------------------ 工具

    private ReceiptRunSaveRequest request(Long customerId, String method, LocalDate receiptDate,
                                          ReceiptRunSaveRequest.Item... items) {
        ReceiptRunSaveRequest req = new ReceiptRunSaveRequest();
        req.setCustomerId(customerId);
        req.setMethod(method);
        req.setReceiptDate(receiptDate);
        req.setItems(List.of(items));
        return req;
    }

    private ReceiptRunSaveRequest.Item item(Long receivableId, BigDecimal amount) {
        ReceiptRunSaveRequest.Item it = new ReceiptRunSaveRequest.Item();
        it.setReceivableId(receivableId);
        it.setAmount(amount);
        return it;
    }

    private FinReceivable receivable(Long customerId, String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-RUN-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensureReceivable(req);
    }

    /** 取该客户当天唯一的未结应收 id（T19 造数用：先断言账龄，再建批） */
    private Long openLine(Long customerId) {
        return receivableMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinReceivable>()
                        .eq(FinReceivable::getCustomerId, customerId)
                        .in(FinReceivable::getStatus, "OPEN", "PARTIAL")
                        .orderByDesc(FinReceivable::getId))
                .stream().findFirst().orElseThrow().getId();
    }

    private com.yichen.finance.dto.SettleRequest settleRequest(String amount) {
        com.yichen.finance.dto.SettleRequest req = new com.yichen.finance.dto.SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setMethod("BANK");
        req.setSettleDate(TODAY);
        return req;
    }

    /** 该客户当天时点的未结合计（按流水重放，与账龄表同一口径） */
    private BigDecimal outstanding(Long customerId) {
        AgingSummary s = agingService.summary("RECEIVABLE", TODAY, "BIZ_DATE", customerId, null, null, null);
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
