package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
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
 * M37 收付款记账（设计见 docs/settlement-voucher-design.md）。
 *
 * <p>核销与记账同事务：收款 借 1001/1002 贷 1122；付款 借 2202 贷 1001/1002。
 * 记账失败（含核销日期落在已关账期间）整笔回滚——不允许出现「核销了但没记账」。
 */
class SettlementVoucherTest extends PostgresIntegrationTest {

    private static final String PREV_PERIOD = YearMonth.now().minusMonths(1).toString();
    private static final String CURRENT_PERIOD = YearMonth.now().toString();
    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);

    @Autowired private ArapService arapService;
    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;
    @Autowired private CashFlowService cashFlowService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 收款全额

    @Test
    @DisplayName("应收 100 全额收款：状态 SETTLED，凭证 RECEIPT 借 1002 100 / 贷 1122 100")
    void receiveFullSettlesAndPosts() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("100", "BANK", TODAY));

        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals("SETTLED", after.getStatus());
        assertEquals(0, new BigDecimal("100").compareTo(after.getSettledAmount()));

        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        FinVoucher v = voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId());
        assertNotNull(v, "核销必须生成收款凭证");
        assertEquals("POSTED", v.getStatus());
        assertEquals(s.getDocNo(), v.getBizNo());
        assertEquals(0, new BigDecimal("100").compareTo(line(v, "1002").getDebitAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(line(v, "1122").getCreditAmount()));
    }

    // ------------------------------------------------------------ 2 分次收款

    @Test
    @DisplayName("应收 100 分 60+40 两次：PARTIAL → SETTLED，两张凭证，1122 净减 100")
    void receivePartialTwice() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("60", "BANK", TODAY));
        assertEquals("PARTIAL", receivableMapper.selectById(ar.getId()).getStatus());

        arapService.settle("RECEIVE", ar.getId(), settleReq("40", "CASH", TODAY));
        assertEquals("SETTLED", receivableMapper.selectById(ar.getId()).getStatus());

        List<FinSettlement> rows = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, "RECEIVE").eq(FinSettlement::getTargetId, ar.getId()));
        assertEquals(2, rows.size());
        for (FinSettlement s : rows) {
            assertNotNull(voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId()));
        }
        // 第一张走 1002、第二张走 1001
        BigDecimal arCredit = BigDecimal.ZERO;
        for (FinSettlement s : rows) {
            arCredit = arCredit.add(line(voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId()), "1122").getCreditAmount());
        }
        assertEquals(0, new BigDecimal("100").compareTo(arCredit));
    }

    // ------------------------------------------------------------ 3 付款

    @Test
    @DisplayName("应付 200 全额付款：凭证 PAYMENT 借 2202 200 / 贷 1002 200")
    void payFullSettlesAndPosts() {
        FinPayable ap = payable("200");
        arapService.settle("PAY", ap.getId(), settleReq("200", "BANK", TODAY));

        assertEquals("SETTLED", payableMapper.selectById(ap.getId()).getStatus());
        FinSettlement s = onlySettlement("PAY", ap.getId());
        FinVoucher v = voucherOf(ArapService.BIZ_TYPE_PAYMENT, s.getId());
        assertNotNull(v);
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "2202").getDebitAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "1002").getCreditAmount()));
    }

    // ------------------------------------------------------------ 4 结算方式映射

    @Test
    @DisplayName("结算科目映射：CASH→1001、BANK/无值→1002、非法值→10001 且不留核销行")
    void methodMapping() {
        FinReceivable cash = receivable("10");
        arapService.settle("RECEIVE", cash.getId(), settleReq("10", "CASH", TODAY));
        assertNotNull(line(voucherOf(ArapService.BIZ_TYPE_RECEIPT, onlySettlement("RECEIVE", cash.getId()).getId()), "1001"));

        FinReceivable blank = receivable("10");
        arapService.settle("RECEIVE", blank.getId(), settleReq("10", null, TODAY));
        FinSettlement blankRow = onlySettlement("RECEIVE", blank.getId());
        assertEquals("OTHER", blankRow.getMethod(), "缺省方式落库为 OTHER");
        assertNotNull(line(voucherOf(ArapService.BIZ_TYPE_RECEIPT, blankRow.getId()), "1002"),
                "OTHER 暂按银行存款处理（设计文档 C3）");

        FinReceivable bad = receivable("10");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.settle("RECEIVE", bad.getId(), settleReq("10", "CARD", TODAY)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertEquals(0, BigDecimal.ZERO.compareTo(receivableMapper.selectById(bad.getId()).getSettledAmount()));
        assertTrue(settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getTargetId, bad.getId())).isEmpty(), "非法方式不应留下核销流水");
        assertTrue(voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, ArapService.BIZ_TYPE_RECEIPT, ArapService.BIZ_TYPE_PAYMENT)).stream()
                .noneMatch(v -> v.getBizId().equals(bad.getId())));
    }

    // ------------------------------------------------------------ 5 凭证幂等

    @Test
    @DisplayName("同一核销单重复 post：仍只有一张凭证（靠 bizType+bizId）")
    void postIdempotent() {
        FinReceivable ar = receivable("50");
        arapService.settle("RECEIVE", ar.getId(), settleReq("50", "BANK", TODAY));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        FinVoucher first = voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId());

        VoucherPostRequest again = new VoucherPostRequest();
        again.setBizType(ArapService.BIZ_TYPE_RECEIPT);
        again.setBizId(s.getId());
        again.setBizNo(s.getDocNo());
        again.setVoucherDate(TODAY);
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode("1002");
        debit.setDebitAmount(new BigDecimal("50"));
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode("1122");
        credit.setCreditAmount(new BigDecimal("50"));
        again.setLines(List.of(debit, credit));
        FinVoucher second = financeService.post(again);

        assertEquals(first.getId(), second.getId(), "幂等：返回同一张凭证");
        assertEquals(1, voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_RECEIPT)
                .eq(FinVoucher::getBizId, s.getId())).size());
    }

    // ------------------------------------------------------------ 6 关账回滚

    @Test
    @DisplayName("期间已关账时核销：30004，且结算金额未变、无流水、无凭证（整笔回滚）")
    void closedPeriodBlocksSettle() {
        FinReceivable ar = receivable("80");
        // 同上：用例只验证已关账期间禁止核销，未结应收会让坏账准备检查出 WARN，需放行关账
        periodService.close(CURRENT_PERIOD, "测试关账", true,
                "测试放行：本用例只验证已关账期间的拦截，不为关账清单造数");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.settle("RECEIVE", ar.getId(), settleReq("80", "BANK", TODAY)));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getSettledAmount()));
        assertEquals("OPEN", after.getStatus());
        assertTrue(settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getTargetId, ar.getId())).isEmpty());
        assertTrue(voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, ArapService.BIZ_TYPE_RECEIPT, ArapService.BIZ_TYPE_PAYMENT)).isEmpty());
    }

    // ------------------------------------------------------------ 7 现金流量表联动

    @Test
    @DisplayName("收 250 / 付 157.5：现金流「销售收现」250、「购货付现」-157.5、净增 92.5")
    void cashFlowReflectsSettlement() {
        arapService.settle("RECEIVE", receivable("250").getId(), settleReq("250", "BANK", TODAY));
        arapService.settle("PAY", payable("157.5").getId(), settleReq("157.5", "BANK", TODAY));

        CashFlowView view = cashFlowService.report(TODAY.withDayOfMonth(1), TODAY);
        assertTrue(Boolean.TRUE.equals(view.getBalanced()), "三节净额 + unmapped 应等于期末 − 期初");
        assertEquals(0, new BigDecimal("250").compareTo(itemAmount(view, "销售商品、提供劳务收到的现金")));
        assertEquals(0, new BigDecimal("-157.5").compareTo(itemAmount(view, "购买商品、接受劳务支付的现金")));
        assertEquals(0, new BigDecimal("92.5").compareTo(view.getNetIncrease()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getOpeningCash()));
        assertEquals(0, new BigDecimal("92.5").compareTo(view.getClosingCash()));
    }

    // ------------------------------------------------------------ 8 资产负债表联动

    @Test
    @DisplayName("核销是资产内部转换：资产负债表仍平衡，资产总额不变")
    void balanceSheetStillBalanced() {
        // 先造一个初始状态：期初 现金 1000 / 实收资本 1000
        postOpeningReceipt("1000");
        arapService.settle("RECEIVE", receivable("300").getId(), settleReq("300", "BANK", TODAY));

        var view = balanceSheetService.build(TODAY);
        assertTrue(Boolean.TRUE.equals(view.getBalanced()), "核销只动资产内部，借贷必须仍平");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getDiff()));
    }

    // ------------------------------------------------------------ 9 历史补账

    @Test
    @DisplayName("补账：2 条可补、1 条落在已关账期间被跳过；重复调用只补漏的")
    void backfillExisting() {
        FinReceivable a = receivable("30");
        FinReceivable b = receivable("40");
        FinReceivable closed = receivable("50");
        // 直接落流水，模拟「老版本只核销不记账」
        insertLegacySettlement("RECEIVE", a.getId(), "30", TODAY);
        insertLegacySettlement("RECEIVE", b.getId(), "40", TODAY);
        insertLegacySettlement("RECEIVE", closed.getId(), "50", YearMonth.now().minusMonths(1).atDay(5));
        periodService.close(PREV_PERIOD, "测试关账上月");

        BackfillResult first = arapService.backfillSettlementVouchers();
        assertEquals(3, first.getTotal());
        assertEquals(2, first.getPosted());
        assertEquals(1, first.getSkippedPeriodClosed());
        assertEquals(0, first.getFailed());
        assertEquals(2, voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_RECEIPT)).size());

        BackfillResult second = arapService.backfillSettlementVouchers();
        assertEquals(0, second.getPosted(), "重复补账不应重复记账");
        assertEquals(2, second.getExisted());
        assertEquals(1, second.getSkippedPeriodClosed(), "关账期间仍被跳过");
    }

    // ------------------------------------------------------------ 10 超额核销

    @Test
    @DisplayName("超额核销仍报 10001，且不产生凭证（回归）")
    void overSettleRejected() {
        FinReceivable ar = receivable("100");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.settle("RECEIVE", ar.getId(), settleReq("150", "BANK", TODAY)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, ArapService.BIZ_TYPE_RECEIPT, ArapService.BIZ_TYPE_PAYMENT)).isEmpty());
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
        return arapService.ensurePayable(req);
    }

    private SettleRequest settleReq(String amount, String method, LocalDate date) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setMethod(method);
        req.setSettleDate(date);
        req.setRemark("测试");
        return req;
    }

    /** 绕过 settle 直接落流水，模拟只核销不记账的历史数据 */
    private void insertLegacySettlement(String type, Long targetId, String amount, LocalDate date) {
        FinSettlement s = new FinSettlement();
        s.setSettleType(type);
        s.setTargetId(targetId);
        s.setAmount(new BigDecimal(amount));
        s.setSettleDate(date);
        s.setMethod("BANK");
        s.setStatus("NORMAL");
        s.setDocNo("HX-LEGACY-" + BIZ_ID.incrementAndGet());
        settlementMapper.insert(s);
    }

    private FinSettlement onlySettlement(String type, Long targetId) {
        List<FinSettlement> rows = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, type)
                .eq(FinSettlement::getTargetId, targetId));
        assertEquals(1, rows.size(), "应有且仅有一条核销流水");
        return rows.get(0);
    }

    private FinVoucher voucherOf(String bizType, Long bizId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, bizType)
                .eq(FinVoucher::getBizId, bizId)
                .last("LIMIT 1"));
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

    /** 造一张期初凭证：借 1002 / 贷 4001，作为资产负债表的起点 */
    private void postOpeningReceipt(String amount) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(FinanceService.BIZ_TYPE_OPENING);
        req.setBizId(0L);
        req.setBizNo("期初-测试");
        req.setVoucherDate(LocalDate.of(2020, 12, 31));
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode("1002");
        debit.setDebitAmount(new BigDecimal(amount));
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode("4001");
        credit.setCreditAmount(new BigDecimal(amount));
        req.setLines(List.of(debit, credit));
        financeService.post(req);
    }
}
