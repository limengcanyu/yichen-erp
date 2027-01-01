package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BillActionRequest;
import com.yichen.finance.dto.BillReceivableSaveRequest;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.entity.FinBillReceivable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinBillReceivableMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.BillReceivableService;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinPeriodService;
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
 * M79 应收票据（设计见 docs/bill-receivable-design.md）。
 *
 * <p>19 例覆盖五个动作与它们的连带：收票=借 1121/贷 1122 且核销应收；托收借 1002/贷 1121；
 * 贴现净额法（6604 贴现息不进现金流分摊）；背书借 2202/贷 1121 并核销应付；拒付借 1122/贷 1121
 * 且新开 BILL_DISHONOR 应收（不回滚原应收）。</p>
 */
class BillReceivableTest extends PostgresIntegrationTest {

    private static final String CURRENT_PERIOD = YearMonth.now().toString();
    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(880000L);
    private static final AtomicLong BILL_SEQ = new AtomicLong(1L);

    @Autowired private BillReceivableService billService;
    @Autowired private ArapService arapService;
    @Autowired private FinPeriodService periodService;
    @Autowired private CashFlowService cashFlowService;
    @Autowired private FinBillReceivableMapper billMapper;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ T1 收票全额核销

    @Test
    @DisplayName("T1 收票 1000 全额核销：凭证 借 1121 / 贷 1122，应收 SETTLED，流水 method=BILL")
    void createSettlesReceivableAndPosts() {
        FinReceivable ar = receivable("1000");
        FinBillReceivable bill = billService.create(billReq(ar, "1000"));

        assertEquals(FinBillReceivable.STATUS_RECEIVED, bill.getStatus());
        assertNotNull(bill.getDocNo(), "必须生成 BR 单号");
        assertTrue(bill.getDocNo().startsWith("BR"), "单号前缀 BR：" + bill.getDocNo());

        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals("SETTLED", after.getStatus());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getSettledAmount()));

        FinSettlement settlement = settlementMapper.selectById(bill.getSettlementId());
        assertNotNull(settlement, "收票必须写下核销流水");
        assertEquals(ArapService.METHOD_BILL, settlement.getMethod());
        assertEquals("RECEIVE", settlement.getSettleType());
        assertTrue(settlement.getRemark().contains(bill.getDocNo()), "流水摘要要带 BR 单号便于反查");

        FinVoucher voucher = voucherMapper.selectById(bill.getSettleVoucherId());
        assertNotNull(voucher, "收票必须记账");
        assertEquals(ArapService.BIZ_TYPE_RECEIPT, voucher.getBizType());
        assertEquals(0, new BigDecimal("1000").compareTo(line(voucher, "1121").getDebitAmount()));
        assertEquals(0, new BigDecimal("1000").compareTo(line(voucher, "1122").getCreditAmount()));
    }

    // ------------------------------------------------------------ T2/T3/T4/T5/T6 收票校验

    @Test
    @DisplayName("T2 票面 1500 > 应收未结 1000：10001，票据不落库、无凭证")
    void amountExceedsUnsettledRejected() {
        FinReceivable ar = receivable("1000");
        BillReceivableSaveRequest req = billReq(ar, "1500");

        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("超过应收未结"), ex.getMessage());
        assertTrue(billMapper.selectList(new LambdaQueryWrapper<FinBillReceivable>()).isEmpty(), "校验失败不能留票据");
        assertEquals("OPEN", receivableMapper.selectById(ar.getId()).getStatus());
    }

    @Test
    @DisplayName("T3 应收已结清：30002")
    void settledReceivableRejected() {
        FinReceivable ar = receivable("1000");
        billService.create(billReq(ar, "1000"));

        BillReceivableSaveRequest second = billReq(ar, "1000");
        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(second));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已结清"), ex.getMessage());
    }

    @Test
    @DisplayName("T4 票面客户与应收客户不一致：10001")
    void customerMismatchRejected() {
        FinReceivable ar = receivable("1000");
        BillReceivableSaveRequest req = billReq(ar, "1000");
        req.setCustomerId(999999L);

        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不属于该客户"), ex.getMessage());
    }

    @Test
    @DisplayName("T5 同一票号重复登记：10001")
    void duplicateBillNoRejected() {
        FinReceivable first = receivable("1000");
        FinBillReceivable bill = billService.create(billReq(first, "1000"));

        FinReceivable second = receivable("1000");
        BillReceivableSaveRequest req = billReq(second, "1000");
        req.setBillNo(bill.getBillNo());

        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已登记"), ex.getMessage());
    }

    @Test
    @DisplayName("T6 日期非法：到期日不晚于出票日 / 收票日在未来，都是 10001")
    void invalidDatesRejected() {
        FinReceivable ar = receivable("1000");

        BillReceivableSaveRequest sameDay = billReq(ar, "1000");
        sameDay.setDueDate(sameDay.getIssueDate());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> billService.create(sameDay)).getCode());

        BillReceivableSaveRequest future = billReq(ar, "1000");
        future.setReceivedDate(TODAY.plusDays(1));
        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(future));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不能晚于今天"), ex.getMessage());
    }

    // ------------------------------------------------------------ T7 关账回滚

    @Test
    @DisplayName("T7 收票日落在已关账期间：30004，票据与应收都不变（同事务）")
    void closedPeriodRollsBackEverything() {
        FinReceivable ar = receivable("1000");
        // 本用例只关心「已关账期间被拒 + 整笔回滚」，不但应收未结 → 坏账准备/存货跌价等例外要放行关账
        periodService.close(CURRENT_PERIOD, "测试关账", true,
                "测试放行：本用例只验证已关账期间的拦截，不为关账清单造数");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.create(billReq(ar, "1000")));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        assertTrue(billMapper.selectList(new LambdaQueryWrapper<FinBillReceivable>()).isEmpty(), "票据必须随事务回滚");
        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals("OPEN", after.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getSettledAmount()));
        assertTrue(settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()).isEmpty());
    }

    // ------------------------------------------------------------ T8/T9 托收

    @Test
    @DisplayName("T8 托收：凭证 BILL_COLLECT 借 1002 / 贷 1121，状态 COLLECTED，现金流「销售商品收到」+票面")
    void collectPostsAndEntersCashFlow() {
        FinBillReceivable bill = billService.create(billReq(receivable("400"), "400"));
        FinBillReceivable done = billService.collect(bill.getId(), action(TODAY));

        assertEquals(FinBillReceivable.STATUS_COLLECTED, done.getStatus());
        assertNotNull(done.getActionVoucherNo(), "托收必须记账");

        FinVoucher voucher = voucherMapper.selectById(done.getActionVoucherId());
        assertEquals(VoucherBizType.BILL_COLLECT.name(), voucher.getBizType());
        assertEquals(bill.getId(), voucher.getBizId());
        assertEquals(0, new BigDecimal("400").compareTo(line(voucher, "1002").getDebitAmount()));
        assertEquals(0, new BigDecimal("400").compareTo(line(voucher, "1121").getCreditAmount()));

        CashFlowView view = cashFlowService.report(TODAY.withDayOfMonth(1), TODAY);
        assertEquals(0, new BigDecimal("400").compareTo(itemAmount(view, "销售商品、提供劳务收到的现金")));
    }

    @Test
    @DisplayName("T9 已托收再托收：30002")
    void collectTwiceRejected() {
        FinBillReceivable bill = billService.create(billReq(receivable("400"), "400"));
        billService.collect(bill.getId(), action(TODAY));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.collect(bill.getId(), action(TODAY)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已托收"), ex.getMessage());
    }

    // ------------------------------------------------------------ T10/T11/T12 贴现

    @Test
    @DisplayName("T10 贴现 30 天 / 3.6%：息 3、实收 997，凭证三行 借 1002 997 + 借 6604 3 / 贷 1121 1000")
    void discountComputesInterestAndPostsThreeLines() {
        // 收票日 60 天前、到期日 +30 天，动作日取今天 → 剩余 30 天
        FinBillReceivable bill = billService.create(
                billReq(receivable("1000"), "1000", TODAY.minusDays(60)));
        BillActionRequest req = action(TODAY);
        req.setRate(new BigDecimal("3.6"));

        FinBillReceivable done = billService.discount(bill.getId(), req);

        assertEquals(FinBillReceivable.STATUS_DISCOUNTED, done.getStatus());
        assertEquals(30, done.getDiscountDays());
        assertEquals(0, new BigDecimal("3.0000").compareTo(done.getDiscountInterest()));
        assertEquals(0, new BigDecimal("997.0000").compareTo(done.getNetAmount()));

        FinVoucher voucher = voucherMapper.selectById(done.getActionVoucherId());
        assertEquals(VoucherBizType.BILL_DISCOUNT.name(), voucher.getBizType());
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .orderByAsc(FinVoucherLine::getId));
        assertEquals(3, lines.size(), "贴现凭证应是三行");
        assertEquals("1002", lines.get(0).getSubjectCode());
        assertEquals(0, new BigDecimal("997").compareTo(lines.get(0).getDebitAmount()));
        assertEquals("6604", lines.get(1).getSubjectCode());
        assertEquals(0, new BigDecimal("3").compareTo(lines.get(1).getDebitAmount()));
        assertEquals("1121", lines.get(2).getSubjectCode());
        assertEquals(0, new BigDecimal("1000").compareTo(lines.get(2).getCreditAmount()));
    }

    @Test
    @DisplayName("T11 贴现率 0：只有两行，不生成 6604 分录（坑 35）")
    void zeroInterestSkipsFinanceExpenseLine() {
        FinBillReceivable bill = billService.create(
                billReq(receivable("1000"), "1000", TODAY.minusDays(60)));
        BillActionRequest req = action(TODAY);
        req.setRate(BigDecimal.ZERO);

        FinBillReceivable done = billService.discount(bill.getId(), req);

        assertEquals(0, BigDecimal.ZERO.compareTo(done.getDiscountInterest()));
        assertEquals(0, new BigDecimal("1000").compareTo(done.getNetAmount()));
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, done.getActionVoucherId()));
        assertEquals(2, lines.size(), "息为 0 时不能有 6604 行");
        assertTrue(lines.stream().noneMatch(l -> "6604".equals(l.getSubjectCode())));
    }

    @Test
    @DisplayName("T12 票据已到期再贴现：10001「已到期，请走托收」")
    void discountExpiredBillRejected() {
        BillReceivableSaveRequest save = billReq(receivable("1000"), "1000", TODAY.minusDays(30));
        save.setIssueDate(TODAY.minusDays(60));
        save.setDueDate(TODAY.minusDays(1));
        FinBillReceivable bill = billService.create(save);

        BillActionRequest req = action(TODAY);
        req.setRate(new BigDecimal("3.6"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.discount(bill.getId(), req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已到期"), ex.getMessage());
    }

    // ------------------------------------------------------------ T13/T14/T15 背书

    @Test
    @DisplayName("T13 背书抵付应付：借 2202 / 贷 1121，应付 SETTLED，流水 PAY+BILL，状态 ENDORSED")
    void endorseSettlesPayable() {
        FinBillReceivable bill = billService.create(billReq(receivable("800"), "800"));
        FinPayable ap = payable("800");

        BillActionRequest req = action(TODAY);
        req.setSupplierId(ap.getSupplierId());
        req.setPayableId(ap.getId());
        FinBillReceivable done = billService.endorse(bill.getId(), req);

        assertEquals(FinBillReceivable.STATUS_ENDORSED, done.getStatus());
        assertEquals(ap.getId(), done.getEndorsePayableId());

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("SETTLED", after.getStatus());
        assertEquals(0, new BigDecimal("800").compareTo(after.getSettledAmount()));

        FinSettlement settlement = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, "PAY")
                .eq(FinSettlement::getTargetId, ap.getId()));
        assertNotNull(settlement);
        assertEquals(ArapService.METHOD_BILL, settlement.getMethod());

        FinVoucher voucher = voucherMapper.selectById(done.getActionVoucherId());
        assertEquals(ArapService.BIZ_TYPE_PAYMENT, voucher.getBizType());
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "2202").getDebitAmount()));
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "1121").getCreditAmount()));
    }

    @Test
    @DisplayName("T14 背书：应付未结 500 < 票面 800，10001（票据不拆）")
    void endorseExceedingPayableRejected() {
        FinBillReceivable bill = billService.create(billReq(receivable("800"), "800"));
        FinPayable ap = payable("500");

        BillActionRequest req = action(TODAY);
        req.setSupplierId(ap.getSupplierId());
        req.setPayableId(ap.getId());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.endorse(bill.getId(), req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("超过应付未结"), ex.getMessage());
        assertEquals(FinBillReceivable.STATUS_RECEIVED,
                billMapper.selectById(bill.getId()).getStatus(), "失败要守住 RECEIVED");
    }

    @Test
    @DisplayName("T15 背书：应付的供应商 ≠ 选定供应商，10001")
    void endorseSupplierMismatchRejected() {
        FinBillReceivable bill = billService.create(billReq(receivable("800"), "800"));
        FinPayable ap = payable("800");

        BillActionRequest req = action(TODAY);
        req.setSupplierId(ap.getSupplierId() + 1);
        req.setPayableId(ap.getId());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.endorse(bill.getId(), req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不属于该供应商"), ex.getMessage());
    }

    // ------------------------------------------------------------ T16/T17 拒付

    @Test
    @DisplayName("T16 拒付：借 1122 / 贷 1121，新开 BILL_DISHONOR 应收，原应收仍 SETTLED")
    void dishonorRecreatesReceivable() {
        FinReceivable origin = receivable("600");
        FinBillReceivable bill = billService.create(billReq(origin, "600"));

        BillActionRequest req = action(TODAY);
        req.setReason("承兑行退回：出票人账户余额不足");
        FinBillReceivable done = billService.dishonor(bill.getId(), req);

        assertEquals(FinBillReceivable.STATUS_DISHONORED, done.getStatus());
        assertEquals("承兑行退回：出票人账户余额不足", done.getDishonorReason());

        FinVoucher voucher = voucherMapper.selectById(done.getActionVoucherId());
        assertEquals(VoucherBizType.BILL_DISHONOR.name(), voucher.getBizType());
        assertEquals(0, new BigDecimal("600").compareTo(line(voucher, "1122").getDebitAmount()));
        assertEquals(0, new BigDecimal("600").compareTo(line(voucher, "1121").getCreditAmount()));

        FinReceivable recreated = receivableMapper.selectById(done.getDishonorReceivableId());
        assertNotNull(recreated, "拒付必须新开应收，否则账龄表看不到这笔钱又欠回来");
        assertEquals(BillReceivableService.BIZ_TYPE_DISHONOR, recreated.getBizType());
        assertEquals("OPEN", recreated.getStatus());
        assertEquals(0, new BigDecimal("600").compareTo(recreated.getAmount()));
        assertEquals(origin.getCustomerId(), recreated.getCustomerId());
        assertEquals(receivableMapper.selectById(origin.getId()).getDueDate(), recreated.getDueDate(),
                "新应收到期日沿原应收（D11）");
        assertEquals(TODAY, recreated.getBizDate(), "业务日期取拒付日，账龄按它分档");

        assertEquals("SETTLED", receivableMapper.selectById(origin.getId()).getStatus(),
                "原应收保持已核销，不回滚");
    }

    @Test
    @DisplayName("T17 拒付原因为空：10001")
    void dishonorWithoutReasonRejected() {
        FinBillReceivable bill = billService.create(billReq(receivable("600"), "600"));
        BillActionRequest req = action(TODAY);
        req.setReason("   ");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.dishonor(bill.getId(), req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("拒付原因必填"), ex.getMessage());
    }

    // ------------------------------------------------------------ T18 现金流连带

    @Test
    @DisplayName("T18 现金流：托收 400 全额进「销售商品收到」，贴现 1000/3.6% 只进实收 997（净额法），间接法 diff=0")
    void cashFlowUsesNetAmountForDiscount() {
        FinBillReceivable collected = billService.create(billReq(receivable("400"), "400"));
        billService.collect(collected.getId(), action(TODAY));

        FinBillReceivable discounted = billService.create(
                billReq(receivable("1000"), "1000", TODAY.minusDays(60)));
        BillActionRequest req = action(TODAY);
        req.setRate(new BigDecimal("3.6"));
        billService.discount(discounted.getId(), req);

        CashFlowView view = cashFlowService.report(TODAY.withDayOfMonth(1), TODAY);
        assertEquals(0, new BigDecimal("1397").compareTo(itemAmount(view, "销售商品、提供劳务收到的现金")),
                "托收 400 + 贴现实收 997；贴现息不能在项目里单列");
        assertTrue(view.getUnmapped() == null || view.getUnmapped().isEmpty(),
                "1121 已配现金流项目，不应有未映射科目");
        assertTrue(Boolean.TRUE.equals(view.getBalanced()), "三节 + 未映射 = 期末 − 期初");
        assertNotNull(view.getIndirect());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getIndirect().getDiff()),
                "1121 已进 AR_CODES，间接法与直接法必须对上：" + view.getIndirect().getRows());
    }

    // ------------------------------------------------------------ T19 作废守卫

    @Test
    @DisplayName("T19 票据核销走 reverseSettlement：30002「请用拒付 / 退票」")
    void reverseBillSettlementRejected() {
        FinBillReceivable bill = billService.create(billReq(receivable("500"), "500"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.reverseSettlement(bill.getSettlementId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("拒付"), ex.getMessage());

        FinSettlement settlement = settlementMapper.selectById(bill.getSettlementId());
        assertEquals(FinSettlement.STATUS_NORMAL, settlement.getStatus(), "守卫要在删任何行之前拦下");
        assertEquals("SETTLED", receivableMapper.selectById(bill.getSourceReceivableId()).getStatus());
    }

    // ------------------------------------------------------------ helpers

    private FinReceivable receivable(String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(1L);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-TEST");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        req.setBizDate(TODAY.minusDays(10));
        return arapService.ensureReceivable(req);
    }

    private FinPayable payable(String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(1L);
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("PR-TEST");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        req.setBizDate(TODAY.minusDays(10));
        return arapService.ensurePayable(req);
    }

    private BillReceivableSaveRequest billReq(FinReceivable ar, String amount) {
        return billReq(ar, amount, TODAY);
    }

    private BillReceivableSaveRequest billReq(FinReceivable ar, String amount, LocalDate receivedDate) {
        BillReceivableSaveRequest req = new BillReceivableSaveRequest();
        req.setCustomerId(ar.getCustomerId());
        req.setCustomerName("测试客户");
        req.setBillType(FinBillReceivable.TYPE_BANK_ACCEPT);
        req.setBillNo("BANK-" + BILL_SEQ.incrementAndGet() + "-" + BIZ_ID.incrementAndGet());
        req.setDrawer("出票人甲");
        req.setAcceptor("测试银行");
        req.setIssueDate(receivedDate.minusDays(5));
        req.setDueDate(receivedDate.plusDays(90));
        req.setAmount(new BigDecimal(amount));
        req.setReceivedDate(receivedDate);
        req.setReceivableId(ar.getId());
        return req;
    }

    private BillActionRequest action(LocalDate date) {
        BillActionRequest req = new BillActionRequest();
        req.setActionDate(date);
        return req;
    }

    private FinVoucherLine line(FinVoucher voucher, String subjectCode) {
        assertNotNull(voucher, "凭证不存在");
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .eq(FinVoucherLine::getSubjectCode, subjectCode));
        assertEquals(1, lines.size(), "应有且仅有一条 " + subjectCode + " 分录");
        return lines.get(0);
    }

    private BigDecimal itemAmount(CashFlowView view, String itemName) {
        for (CashFlowSection section : view.getSections()) {
            for (var row : section.getRows()) {
                if (itemName.equals(row.getItem())) {
                    return row.getAmount();
                }
            }
        }
        fail("现金流量表未包含项目：" + itemName);
        return BigDecimal.ZERO;
    }
}
