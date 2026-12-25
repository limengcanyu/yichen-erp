package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BillPayableActionRequest;
import com.yichen.finance.dto.BillPayableSaveRequest;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.entity.FinBillPayable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinBillPayableMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.BillPayableService;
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
 * M80 应付票据（设计见 docs/bill-payable-design.md）。
 *
 * <p>21 例覆盖两个动作与它们的连带：开票=借 2202 / 贷 2201 且核销应付（走 ArapService 票据通道）；
 * 到期付款=借 2201 / 贷 1002 且<b>不写 fin_settlement</b>（D13）；退票=借 2201 / 贷 2202 且新开
 * {@code BILL_PAYABLE_DISHONOR} 应付、<b>不回滚</b>原核销；票据核销不能走 reverseSettlement（T16）。</p>
 */
class BillPayableTest extends PostgresIntegrationTest {

    private static final String CURRENT_PERIOD = YearMonth.now().toString();
    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);
    private static final AtomicLong BILL_SEQ = new AtomicLong(1L);

    @Autowired private BillPayableService billService;
    @Autowired private ArapService arapService;
    @Autowired private FinPeriodService periodService;
    @Autowired private CashFlowService cashFlowService;
    @Autowired private FinBillPayableMapper billMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ T1 开票全额核销

    @Test
    @DisplayName("T1 开票 1000 全额核销：凭证 BILL_ISSUE 借 2202 / 贷 2201，应付 SETTLED，流水 method=BILL_PAYABLE")
    void createSettlesPayableAndPosts() {
        FinPayable ap = payable("1000");
        FinBillPayable bill = billService.create(billReq(ap, "1000"));

        assertEquals(FinBillPayable.STATUS_ISSUED, bill.getStatus());
        assertNotNull(bill.getDocNo(), "必须生成 BP 单号");
        assertTrue(bill.getDocNo().startsWith("BP"), "单号前缀 BP：" + bill.getDocNo());
        assertEquals(ap.getDocNo(), bill.getSourcePayableNo(), "必须记下来源应付单号");

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("SETTLED", after.getStatus());
        assertEquals(0, new BigDecimal("1000").compareTo(after.getSettledAmount()));

        FinSettlement settlement = settlementMapper.selectById(bill.getSettlementId());
        assertNotNull(settlement, "开票必须写下核销流水");
        assertEquals(ArapService.METHOD_BILL_PAYABLE, settlement.getMethod());
        assertEquals("PAY", settlement.getSettleType());
        assertTrue(settlement.getRemark().contains(bill.getDocNo()), "流水摘要要带 BP 单号便于反查");

        FinVoucher voucher = voucherMapper.selectById(bill.getSettleVoucherId());
        assertNotNull(voucher, "开票必须记账");
        assertEquals(VoucherBizType.BILL_ISSUE.name(), voucher.getBizType());
        assertEquals(0, new BigDecimal("1000").compareTo(line(voucher, "2202").getDebitAmount()));
        assertEquals(0, new BigDecimal("1000").compareTo(line(voucher, "2201").getCreditAmount()));
    }

    // ------------------------------------------------------------ T2~T6 开票校验

    @Test
    @DisplayName("T2 票面 1500 > 应付未结 1000：10001，票据不落库、无凭证")
    void amountExceedsUnsettledRejected() {
        FinPayable ap = payable("1000");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.create(billReq(ap, "1500")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("超过应付未结"), ex.getMessage());
        assertTrue(billMapper.selectList(new LambdaQueryWrapper<FinBillPayable>()).isEmpty(), "校验失败不能留票据");
        assertEquals("OPEN", payableMapper.selectById(ap.getId()).getStatus());
        assertTrue(settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()).isEmpty());
    }

    @Test
    @DisplayName("T3 应付已结清：30002")
    void settledPayableRejected() {
        FinPayable ap = payable("1000");
        billService.create(billReq(ap, "1000"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.create(billReq(ap, "1000")));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已结清"), ex.getMessage());
    }

    @Test
    @DisplayName("T4 选定供应商 ≠ 应付的供应商：10001（doSettle 从不校验归属，必须自己拦）")
    void supplierMismatchRejected() {
        FinPayable ap = payable("1000");
        BillPayableSaveRequest req = billReq(ap, "1000");
        req.setSupplierId(ap.getSupplierId() + 999L);
        req.setSupplierName("别的供应商");

        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不属于该供应商"), ex.getMessage());
        assertEquals("OPEN", payableMapper.selectById(ap.getId()).getStatus(), "被拒后应付不能被动过");
    }

    @Test
    @DisplayName("T5 同一票号重复登记：10001（唯一索引之外的应用层提示，坑 24）")
    void duplicateBillNoRejected() {
        FinBillPayable first = billService.create(billReq(payable("1000"), "1000"));

        BillPayableSaveRequest second = billReq(payable("1000"), "1000");
        second.setBillNo(first.getBillNo());
        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(second));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已登记过"), ex.getMessage());
    }

    @Test
    @DisplayName("T6 日期非法：到期日不晚于开票日 / 开票日在未来，都是 10001")
    void invalidDatesRejected() {
        FinPayable ap = payable("1000");

        BillPayableSaveRequest sameDay = billReq(ap, "1000");
        sameDay.setDueDate(sameDay.getIssueDate());
        assertThrows(BusinessException.class, () -> billService.create(sameDay));

        BillPayableSaveRequest future = billReq(ap, "1000");
        future.setIssueDate(TODAY.plusDays(1));
        future.setDueDate(TODAY.plusDays(90));
        BusinessException ex = assertThrows(BusinessException.class, () -> billService.create(future));
        assertTrue(ex.getMessage().contains("不能晚于今天"), ex.getMessage());

        assertEquals("OPEN", payableMapper.selectById(ap.getId()).getStatus());
    }

    // ------------------------------------------------------------ T7 关账同事务回滚

    @Test
    @DisplayName("T7 开票日落在已关账期间：30004，票据与应付都不变（同事务）")
    void closedPeriodRollsBackEverything() {
        FinPayable ap = payable("1000");
        periodService.close(CURRENT_PERIOD, "测试关账");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.create(billReq(ap, "1000")));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        assertTrue(billMapper.selectList(new LambdaQueryWrapper<FinBillPayable>()).isEmpty(), "票据必须随事务回滚");
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("OPEN", after.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getSettledAmount()));
        assertTrue(settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()).isEmpty());
    }

    // ------------------------------------------------------------ T8 部分核销

    @Test
    @DisplayName("T8 票面 600 / 应付 1000：应付 PARTIAL、settled=600，票据不拆")
    void partialSettleKeepsPayableOpen() {
        FinPayable ap = payable("1000");
        FinBillPayable bill = billService.create(billReq(ap, "600"));

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("PARTIAL", after.getStatus());
        assertEquals(0, new BigDecimal("600").compareTo(after.getSettledAmount()));
        assertEquals(0, new BigDecimal("600").compareTo(bill.getAmount()));
        FinVoucher voucher = voucherMapper.selectById(bill.getSettleVoucherId());
        assertEquals(0, new BigDecimal("600").compareTo(line(voucher, "2201").getCreditAmount()));
    }

    // ------------------------------------------------------------ T9/T10 到期付款

    @Test
    @DisplayName("T9 到期付款：凭证 BILL_PAY 借 2201 / 贷 1002，状态 PAID")
    void payPostsToBank() {
        FinBillPayable bill = billService.create(billReq(payable("800"), "800"));
        FinBillPayable done = billService.pay(bill.getId(), action(TODAY));

        assertEquals(FinBillPayable.STATUS_PAID, done.getStatus());
        assertEquals(TODAY, done.getPayDate());
        assertNotNull(done.getPayVoucherNo(), "付款必须记账");
        assertTrue(done.getPayVoucherNo().startsWith("PZ"), done.getPayVoucherNo());

        FinVoucher voucher = voucherMapper.selectById(done.getPayVoucherId());
        assertEquals(VoucherBizType.BILL_PAY.name(), voucher.getBizType());
        assertEquals(bill.getId(), voucher.getBizId(), "凭证必须挂在票据上，不能挂在应付上");
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "2201").getDebitAmount()));
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "1002").getCreditAmount()));
    }

    @Test
    @DisplayName("T10 已付款再付款：30002，文案标明「已付款」")
    void payTwiceRejected() {
        FinBillPayable bill = billService.create(billReq(payable("800"), "800"));
        billService.pay(bill.getId(), action(TODAY));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.pay(bill.getId(), action(TODAY)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已付款"), ex.getMessage());
    }

    // ------------------------------------------------------------ T11/T12 退票

    @Test
    @DisplayName("T11 退票：凭证 BILL_PAYABLE_DISHONOR 借 2201 / 贷 2202，新开应付，原应付仍 SETTLED")
    void dishonorReopensPayable() {
        FinPayable ap = payable("800");
        FinBillPayable bill = billService.create(billReq(ap, "800"));
        BillPayableActionRequest req = action(TODAY);
        req.setReason("银行通知承兑人账户余额不足");

        FinBillPayable done = billService.dishonor(bill.getId(), req);

        assertEquals(FinBillPayable.STATUS_DISHONORED, done.getStatus());
        assertEquals("银行通知承兑人账户余额不足", done.getDishonorReason());
        assertNotNull(done.getDishonorPayableNo(), "退票必须新开一张应付");

        FinVoucher voucher = voucherMapper.selectById(done.getDishonorVoucherId());
        assertEquals(VoucherBizType.BILL_PAYABLE_DISHONOR.name(), voucher.getBizType());
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "2201").getDebitAmount()));
        assertEquals(0, new BigDecimal("800").compareTo(line(voucher, "2202").getCreditAmount()));

        // 原应付不回滚：它确实已经核销掉了，回滚会让已核销记录消失（§5-⑤）
        FinPayable origin = payableMapper.selectById(ap.getId());
        assertEquals("SETTLED", origin.getStatus());
        assertEquals(0, new BigDecimal("800").compareTo(origin.getSettledAmount()));

        FinPayable reopened = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, BillPayableService.BIZ_TYPE_DISHONOR)
                .eq(FinPayable::getBizId, bill.getId()));
        assertNotNull(reopened, "必须新开 BILL_PAYABLE_DISHONOR 应付");
        assertEquals(reopened.getId(), done.getDishonorPayableId());
        assertEquals("OPEN", reopened.getStatus());
        assertEquals(0, new BigDecimal("800").compareTo(reopened.getAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(reopened.getSettledAmount()));
        assertEquals("800", reopened.getAmount().stripTrailingZeros().toPlainString(), "金额不能缩放失真");
    }

    @Test
    @DisplayName("T12 退票原因为空：10001，票据仍 ISSUED、不生成凭证")
    void dishonorWithoutReasonRejected() {
        FinBillPayable bill = billService.create(billReq(payable("800"), "800"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.dishonor(bill.getId(), action(TODAY)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("退票原因必填"), ex.getMessage());
        assertEquals(FinBillPayable.STATUS_ISSUED, billMapper.selectById(bill.getId()).getStatus());
        assertNull(billMapper.selectById(bill.getId()).getDishonorVoucherId());
    }

    @Test
    @DisplayName("T13 已退票再付款：30002，文案标明「已退票」（终态互斥）")
    void payAfterDishonorRejected() {
        FinBillPayable bill = billService.create(billReq(payable("800"), "800"));
        BillPayableActionRequest req = action(TODAY);
        req.setReason("承兑人拒付");
        billService.dishonor(bill.getId(), req);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> billService.pay(bill.getId(), action(TODAY)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已退票"), ex.getMessage());
    }

    // ------------------------------------------------------------ T14 动作日期校验

    @Test
    @DisplayName("T14 付款日早于开票日：10001；动作日在未来：10001")
    void actionDateBoundaries() {
        BillPayableSaveRequest save = billReq(payable("800"), "800");
        save.setIssueDate(TODAY.minusDays(10));
        save.setDueDate(TODAY.plusDays(80));
        FinBillPayable bill = billService.create(save);

        BusinessException before = assertThrows(BusinessException.class,
                () -> billService.pay(bill.getId(), action(TODAY.minusDays(20))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), before.getCode());
        assertTrue(before.getMessage().contains("不能早于开票日"), before.getMessage());

        BusinessException future = assertThrows(BusinessException.class,
                () -> billService.pay(bill.getId(), action(TODAY.plusDays(1))));
        assertTrue(future.getMessage().contains("不能晚于今天"), future.getMessage());
        assertEquals(FinBillPayable.STATUS_ISSUED, billMapper.selectById(bill.getId()).getStatus());
    }

    // ------------------------------------------------------------ T15 现金流

    @Test
    @DisplayName("T15 现金流：票据付款 400 进「购买商品、接受劳务支付的现金」，间接法 diff=0（2201 已进 AP_CODES）")
    void payEntersCashFlowAndIndirectBalances() {
        FinBillPayable bill = billService.create(billReq(payable("400"), "400"));
        billService.pay(bill.getId(), action(TODAY));

        CashFlowView view = cashFlowService.report(TODAY.withDayOfMonth(1), TODAY);
        // 支付类项目在报表里是负数（M77 起「支付其他…」也是这样展示），比较绝对值
        BigDecimal purchasePaid = itemAmount(view, "购买商品、接受劳务支付的现金");
        assertEquals(0, new BigDecimal("400").compareTo(purchasePaid.abs()),
                "开票无现金发生额、付款才有 400：" + purchasePaid);
        assertTrue(view.getUnmapped() == null || view.getUnmapped().isEmpty(),
                "2201 已配现金流项目，不应有未映射科目");
        assertTrue(Boolean.TRUE.equals(view.getBalanced()), "三节 + 未映射 = 期末 − 期初");
        assertNotNull(view.getIndirect());
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getIndirect().getDiff()),
                "2201 已进 AP_CODES，间接法与直接法必须对上：" + view.getIndirect().getRows());
    }

    // ------------------------------------------------------------ T16 核销作废守卫

    @Test
    @DisplayName("T16 票据核销走 reverseSettlement：30002「请用退票处理」")
    void reverseBillSettlementRejected() {
        FinBillPayable bill = billService.create(billReq(payable("800"), "800"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.reverseSettlement(bill.getSettlementId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("应付票据") && ex.getMessage().contains("退票"),
                ex.getMessage());
        FinSettlement settlement = settlementMapper.selectById(bill.getSettlementId());
        assertEquals(FinSettlement.STATUS_NORMAL, settlement.getStatus(), "守卫要在删任何行之前拦下");
        assertEquals("SETTLED", payableMapper.selectById(bill.getSourcePayableId()).getStatus());
    }

    // ------------------------------------------------------------ T17 基础字段校验

    @Test
    @DisplayName("T17 票据类型非法 / 承兑人空缺 / 金额为 0：都是 10001")
    void basicFieldValidation() {
        FinPayable ap = payable("1000");

        BillPayableSaveRequest badType = billReq(ap, "1000");
        badType.setBillType("OTHER");
        assertTrue(assertThrows(BusinessException.class, () -> billService.create(badType))
                .getMessage().contains("银行承兑或商业承兑"));

        BillPayableSaveRequest noAcceptor = billReq(ap, "1000");
        noAcceptor.setAcceptor("  ");
        assertTrue(assertThrows(BusinessException.class, () -> billService.create(noAcceptor))
                .getMessage().contains("承兑人必填"));

        BillPayableSaveRequest zero = billReq(ap, "1000");
        zero.setAmount(BigDecimal.ZERO);
        assertTrue(assertThrows(BusinessException.class, () -> billService.create(zero))
                .getMessage().contains("必须大于 0"));

        BillPayableSaveRequest noSource = billReq(ap, "1000");
        noSource.setPayableId(null);
        assertTrue(assertThrows(BusinessException.class, () -> billService.create(noSource))
                .getMessage().contains("不做无来源开票"));

        assertEquals("OPEN", payableMapper.selectById(ap.getId()).getStatus());
    }

    // ------------------------------------------------------------ T18 下拉口径

    @Test
    @DisplayName("T18 payableOptions 只返回同供应商的 OPEN/PARTIAL 应付")
    void payableOptionsFiltersSettled() {
        FinPayable open = payable("1000");
        FinPayable settled = payable("500");
        billService.create(billReq(settled, "500"));

        List<FinPayable> options = billService.payableOptions(open.getSupplierId());
        List<Long> ids = options.stream().map(FinPayable::getId).toList();
        assertTrue(ids.contains(open.getId()), "未结应付必须在下拉里");
        assertFalse(ids.contains(settled.getId()), "已结清应付不能出现在下拉里");
        assertTrue(options.stream().allMatch(p -> "OPEN".equals(p.getStatus()) || "PARTIAL".equals(p.getStatus())));
    }

    // ------------------------------------------------------------ T19 列表筛选

    @Test
    @DisplayName("T19 列表：onlyOverdue 只给「ISSUED 且已过期」，status / keyword 各自生效")
    void pageFilters() {
        BillPayableSaveRequest overdueReq = billReq(payable("300"), "300");
        overdueReq.setIssueDate(TODAY.minusDays(60));
        overdueReq.setDueDate(TODAY.minusDays(10));
        FinBillPayable overdue = billService.create(overdueReq);

        FinBillPayable fresh = billService.create(billReq(payable("300"), "300"));

        List<FinBillPayable> overdueOnly = billService.page(1, 20, null, null, null, null, null, true)
                .getRecords();
        List<Long> overdueIds = overdueOnly.stream().map(FinBillPayable::getId).toList();
        assertTrue(overdueIds.contains(overdue.getId()), "过期未付票必须在 onlyOverdue 里");
        assertFalse(overdueIds.contains(fresh.getId()), "未过期票不能算逾期");

        assertEquals(1, billService.page(1, 20, FinBillPayable.STATUS_ISSUED, fresh.getBillNo(),
                null, null, null, null).getRecords().size(), "keyword 命中票号");
        assertTrue(billService.page(1, 20, FinBillPayable.STATUS_PAID, null, null, null, null, null)
                .getRecords().isEmpty(), "还没有已付款的票");
    }

    // ------------------------------------------------------------ T20 摘要可查账

    @Test
    @DisplayName("T20 开票凭证摘要带「开立票据」+ BP 单号 + 源应付单号，明细账能反查（票号挂在台账，不进摘要）")
    void issueVoucherSummaryIsTraceable() {
        FinBillPayable bill = billService.create(billReq(payable("1000"), "1000"));
        FinVoucher voucher = voucherMapper.selectById(bill.getSettleVoucherId());

        assertTrue(voucher.getRemark().contains(bill.getDocNo()), voucher.getRemark());
        assertTrue(voucher.getRemark().contains(bill.getSourcePayableNo()), "remark 要带源应付单号：" + voucher.getRemark());
        assertTrue(voucher.getRemark().contains("开立票据"), "不能写成「票据背书」（那是 M79 的应收侧）");
        assertFalse(voucher.getRemark().contains("票据背书"), voucher.getRemark());
        assertEquals(bill.getSettlementId(), voucher.getBizId(), "结算凭证挂在核销单上（bizNo 是 HX 单号，不是 BP 单号）");

        // 凭证行摘要同样要能让财务按票号查到（明细账页读的是行摘要，不是凭证 remark）
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId()));
        assertEquals(2, lines.size());
        assertTrue(lines.stream().allMatch(l -> l.getSummary().contains(bill.getDocNo())),
                "行摘要都要带 BP 单号：" + lines.stream().map(FinVoucherLine::getSummary).toList());
    }

    // ------------------------------------------------------------ T21 D11 日期口径

    @Test
    @DisplayName("T21 退票新开应付：biz_date=退票日、due_date 沿原应付（D11），账龄按退票日入档")
    void dishonorPayableDatesFollowDesign() {
        FinPayable ap = payable("700");
        FinBillPayable bill = billService.create(billReq(ap, "700"));
        BillPayableActionRequest req = action(TODAY);
        req.setReason("承兑人拒付，票已退回");
        FinBillPayable done = billService.dishonor(bill.getId(), req);

        FinPayable reopened = payableMapper.selectById(done.getDishonorPayableId());
        assertEquals(TODAY, reopened.getBizDate(), "biz_date 取退票日（否则账龄会按原应付日期提前老化）");
        assertEquals(ap.getDueDate(), reopened.getDueDate(), "due_date 沿原应付");
        assertEquals(bill.getDocNo(), reopened.getBizNo(), "新应付反指票据单号");
    }

    // ------------------------------------------------------------ helpers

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

    private BillPayableSaveRequest billReq(FinPayable ap, String amount) {
        BillPayableSaveRequest req = new BillPayableSaveRequest();
        req.setSupplierId(ap.getSupplierId());
        req.setSupplierName("测试供应商");
        req.setBillType(FinBillPayable.TYPE_BANK_ACCEPT);
        req.setBillNo("BANK-P-" + BILL_SEQ.incrementAndGet() + "-" + BIZ_ID.incrementAndGet());
        req.setPayee("测试供应商");
        req.setAcceptor("测试银行");
        req.setIssueDate(TODAY);
        req.setDueDate(TODAY.plusDays(90));
        req.setAmount(new BigDecimal(amount));
        req.setPayableId(ap.getId());
        return req;
    }

    private BillPayableActionRequest action(LocalDate date) {
        BillPayableActionRequest req = new BillPayableActionRequest();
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
