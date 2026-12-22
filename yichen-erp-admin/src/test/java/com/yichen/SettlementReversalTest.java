package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.SubjectBalanceRow;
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
 * M45 核销作废 / 红冲（设计见 docs/settlement-reversal-design.md）。
 *
 * <p>三条硬约束：① 原凭证保持 POSTED 不动、另出 SETTLE_REVERSAL 反向凭证；② 红冲日期取今天；
 * ③ 红冲凭证 + 核销状态 + 应收应付回退三者同事务，任一失败整笔回滚。
 */
class SettlementReversalTest extends PostgresIntegrationTest {

    private static final String CURRENT_PERIOD = YearMonth.now().toString();
    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(880000L);

    @Autowired private ArapService arapService;
    @Autowired private FinanceService financeService;
    @Autowired private FinPeriodService periodService;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 全额收款作废

    @Test
    @DisplayName("应收 100 全额收款后作废：核销 REVERSED、应收回 OPEN、红冲凭证借 1122 / 贷 1002")
    void reverseFullReceiveRestoresOpen() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("100", "BANK"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        FinVoucher origin = voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId());
        assertNotNull(origin);

        arapService.reverseSettlement(s.getId());

        // ① 核销记录：置 REVERSED 但行不删
        FinSettlement after = settlementMapper.selectById(s.getId());
        assertNotNull(after, "作废不物理删除核销行");
        assertEquals(FinSettlement.STATUS_REVERSED, after.getStatus());

        // ② 应收回退
        FinReceivable arAfter = receivableMapper.selectById(ar.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(arAfter.getSettledAmount()));
        assertEquals("OPEN", arAfter.getStatus());

        // ③ 原凭证不动，另出红冲凭证
        assertEquals("POSTED", voucherMapper.selectById(origin.getId()).getStatus(), "原凭证必须保持 POSTED");
        FinVoucher reversal = voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId());
        assertNotNull(reversal, "必须生成核销冲销凭证");
        assertEquals("POSTED", reversal.getStatus());
        assertEquals(s.getDocNo(), reversal.getBizNo(), "红冲凭证的来源单号用原核销单号");
        assertEquals(0, new BigDecimal("100").compareTo(line(reversal, "1122").getDebitAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(line(reversal, "1002").getCreditAmount()));
    }

    // ------------------------------------------------------------ 2 部分核销作废

    @Test
    @DisplayName("应收 100 收 60 后作废：settled 回 0、状态回 OPEN（不是 PARTIAL）")
    void reversePartialRestoresOpen() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("60", "BANK"));
        assertEquals("PARTIAL", receivableMapper.selectById(ar.getId()).getStatus());

        arapService.reverseSettlement(onlySettlement("RECEIVE", ar.getId()).getId());

        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getSettledAmount()));
        assertEquals("OPEN", after.getStatus());
    }

    // ------------------------------------------------------------ 3 两笔只撤一笔

    @Test
    @DisplayName("应收 100 收 60+40 后只作废 40：settled 回 60、状态 PARTIAL（不误判 SETTLED）")
    void reverseOneOfTwoKeepsPartial() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("60", "BANK"));
        arapService.settle("RECEIVE", ar.getId(), settleReq("40", "BANK"));
        assertEquals("SETTLED", receivableMapper.selectById(ar.getId()).getStatus());

        FinSettlement second = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, "RECEIVE")
                .eq(FinSettlement::getTargetId, ar.getId())
                .eq(FinSettlement::getAmount, new BigDecimal("40"))).get(0);
        arapService.reverseSettlement(second.getId());

        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals(0, new BigDecimal("60").compareTo(after.getSettledAmount()));
        assertEquals("PARTIAL", after.getStatus());
        // 另一笔核销与其凭证都不受影响
        assertEquals(1, voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_SETTLE_REVERSAL)).size());
    }

    // ------------------------------------------------------------ 4 现金方式对称

    @Test
    @DisplayName("CASH 核销后作废：红冲科目走 1001（取原核销方式，不是当天默认 1002）")
    void reversalUsesOriginalMethod() {
        FinReceivable ar = receivable("30");
        arapService.settle("RECEIVE", ar.getId(), settleReq("30", "CASH"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());

        arapService.reverseSettlement(s.getId());

        FinVoucher reversal = voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId());
        assertNotNull(line(reversal, "1001"), "结算科目必须取原核销的 CASH → 1001");
        assertTrue(voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, reversal.getId())
                .eq(FinVoucherLine::getSubjectCode, "1002")).isEmpty());
    }

    // ------------------------------------------------------------ 5 付款作废

    @Test
    @DisplayName("应付 200 全额付款后作废：红冲凭证借 1002 / 贷 2202，应付回 OPEN")
    void reversePay() {
        FinPayable ap = payable("200");
        arapService.settle("PAY", ap.getId(), settleReq("200", "BANK"));
        FinSettlement s = onlySettlement("PAY", ap.getId());

        arapService.reverseSettlement(s.getId());

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getSettledAmount()));
        assertEquals("OPEN", after.getStatus());

        FinVoucher reversal = voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId());
        assertNotNull(reversal);
        assertEquals(0, new BigDecimal("200").compareTo(line(reversal, "1002").getDebitAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(line(reversal, "2202").getCreditAmount()));
    }

    // ------------------------------------------------------------ 6 重复作废

    @Test
    @DisplayName("同一笔核销重复作废：30002，且红冲凭证仍只有一张")
    void doubleReverseRejected() {
        FinReceivable ar = receivable("50");
        arapService.settle("RECEIVE", ar.getId(), settleReq("50", "BANK"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        arapService.reverseSettlement(s.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.reverseSettlement(s.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertEquals(1, voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_SETTLE_REVERSAL)
                .eq(FinVoucher::getBizId, s.getId())).size());

        // 应收不会被二次回退成负数
        assertEquals(0, BigDecimal.ZERO.compareTo(receivableMapper.selectById(ar.getId()).getSettledAmount()));
    }

    // ------------------------------------------------------------ 7 原凭证已冲销

    @Test
    @DisplayName("原核销凭证已被手工冲销（VOID）时作废核销：30002，应收不回退")
    void reverseRejectedWhenOriginVoid() {
        FinReceivable ar = receivable("70");
        arapService.settle("RECEIVE", ar.getId(), settleReq("70", "BANK"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        financeService.voidVoucher(voucherOf(ArapService.BIZ_TYPE_RECEIPT, s.getId()).getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.reverseSettlement(s.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());

        assertEquals(FinSettlement.STATUS_NORMAL, settlementMapper.selectById(s.getId()).getStatus());
        assertEquals(0, new BigDecimal("70").compareTo(receivableMapper.selectById(ar.getId()).getSettledAmount()));
        assertNull(voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId()), "被拒时不应留红冲凭证");
    }

    // ------------------------------------------------------------ 8 关账回滚

    @Test
    @DisplayName("当前期间已关账时作废：30004，且状态仍 NORMAL、应收未回退、无红冲凭证（整笔回滚）")
    void closedPeriodRollsBack() {
        FinReceivable ar = receivable("90");
        arapService.settle("RECEIVE", ar.getId(), settleReq("90", "BANK"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        periodService.close(CURRENT_PERIOD, "测试关账");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.reverseSettlement(s.getId()));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());

        assertEquals(FinSettlement.STATUS_NORMAL, settlementMapper.selectById(s.getId()).getStatus());
        FinReceivable after = receivableMapper.selectById(ar.getId());
        assertEquals(0, new BigDecimal("90").compareTo(after.getSettledAmount()));
        assertEquals("SETTLED", after.getStatus());
        assertNull(voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId()));
    }

    // ------------------------------------------------------------ 9 补账不重复

    @Test
    @DisplayName("作废后跑历史补账：不把已作废核销重新补一张凭证")
    void backfillIgnoresReversed() {
        FinReceivable ar = receivable("60");
        arapService.settle("RECEIVE", ar.getId(), settleReq("60", "BANK"));
        FinSettlement s = onlySettlement("RECEIVE", ar.getId());
        arapService.reverseSettlement(s.getId());

        BackfillResult result = arapService.backfillSettlementVouchers();
        assertEquals(0, result.getTotal(), "补账只挑 NORMAL，作废行不进候选");
        assertEquals(0, result.getPosted());
        assertEquals(1, voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_SETTLE_REVERSAL)).size());
    }

    // ------------------------------------------------------------ 10 余额净额归零

    @Test
    @DisplayName("作废前后科目余额净额不变：1002 与 1122 由 ±100 回到 0（正负抵消）")
    void subjectBalanceNetsToZero() {
        FinReceivable ar = receivable("100");
        arapService.settle("RECEIVE", ar.getId(), settleReq("100", "BANK"));

        var before = financeService.subjectBalance(null, TODAY);
        assertEquals(0, new BigDecimal("100").compareTo(balanceOf(before, "1002")));
        assertEquals(0, new BigDecimal("-100").compareTo(balanceOf(before, "1122")));

        arapService.reverseSettlement(onlySettlement("RECEIVE", ar.getId()).getId());

        var after = financeService.subjectBalance(null, TODAY);
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf(after, "1002")), "1002 借贷相抵应为 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf(after, "1122")), "1122 借贷相抵应为 0");
    }

    // ------------------------------------------------------------ helpers

    private FinReceivable receivable(String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(1L);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-REV-TEST");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        return arapService.ensureReceivable(req);
    }

    private FinPayable payable(String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(1L);
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("PR-REV-TEST");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        return arapService.ensurePayable(req);
    }

    private SettleRequest settleReq(String amount, String method) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setMethod(method);
        req.setSettleDate(TODAY);
        req.setRemark("测试");
        return req;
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

    private BigDecimal balanceOf(List<SubjectBalanceRow> rows, String subjectCode) {
        for (SubjectBalanceRow row : rows) {
            if (subjectCode.equals(row.getSubjectCode())) {
                return row.getBalance();
            }
        }
        return BigDecimal.ZERO;
    }
}
