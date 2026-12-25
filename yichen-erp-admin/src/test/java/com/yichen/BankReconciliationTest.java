package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BankIgnoreRequest;
import com.yichen.finance.dto.BankMatchRequest;
import com.yichen.finance.dto.BankReconciliationView;
import com.yichen.finance.dto.BankStatementDetailView;
import com.yichen.finance.dto.BankStatementLineRequest;
import com.yichen.finance.dto.BankStatementSaveRequest;
import com.yichen.finance.dto.BankVoucherLineView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.entity.FinBankStatementLine;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinBankStatementLineMapper;
import com.yichen.finance.mapper.FinBankStatementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.service.BankReconciliationService;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M81 银行存款对账（设计见 docs/bank-reconciliation-design.md）。
 *
 * <p>23 例覆盖四块：对账单维护与守卫（T1~T6）、勾对规则（T7~T16）、忽略与确认（T17~T19）、
 * 余额调节表（T20~T23）。调节表三例刻意锁死口径：
 * 「期初一致 → diff 0」、「期初差 10 元 → openingDiff +10 且 diff 仍 0」、「漏录流水 → diff 变为差额」。</p>
 */
class BankReconciliationTest extends PostgresIntegrationTest {

    private static final String ACCOUNT = "1002";
    private static final String PERIOD = "2026-12";
    private static final LocalDate T1 = LocalDate.of(2026, 12, 5);
    private static final LocalDate T2 = LocalDate.of(2026, 12, 20);
    private static final LocalDate NOV = LocalDate.of(2026, 11, 20);
    private static final AtomicLong BIZ_ID = new AtomicLong(880000L);

    @Autowired private BankReconciliationService service;
    @Autowired private FinanceService financeService;
    @Autowired private FinBankStatementMapper statementMapper;
    @Autowired private FinBankStatementLineMapper lineMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ T1~T6 对账单维护

    @Test
    @DisplayName("T1 建单：BS 单号 + 派生冗余（笔数/收支合计）按行重算")
    void createStatementRecalculatesTotals() {
        BankStatementDetailView view = service.create(saveReq("500", "560",
                line(T1, "100", null), line(T1, null, "40")));

        FinBankStatement statement = view.getStatement();
        assertTrue(statement.getDocNo().startsWith("BS202612-"), "单号 BS + yyyyMM + 3 位：" + statement.getDocNo());
        assertEquals(FinBankStatement.STATUS_DRAFT, statement.getStatus());
        assertEquals(2, statement.getLineCount());
        assertEquals(0, new BigDecimal("100").compareTo(statement.getInTotal()));
        assertEquals(0, new BigDecimal("40").compareTo(statement.getOutTotal()));
        assertEquals(2, view.getLines().size());
        assertEquals(1, view.getLines().get(0).getSeq(), "行号从 1 递增");
        assertEquals(2, view.getLines().get(1).getSeq());
        assertFalse(Boolean.TRUE.equals(statement.getBalanceMismatch()), "期初 500 + 收 100 − 支 40 = 期末 560，应判平");
    }

    @Test
    @DisplayName("T2 同账户同期间重复建单：30002（一期一账户只能一张）")
    void duplicatePeriodRejected() {
        service.create(saveReq("0", "0"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.create(saveReq("0", "0")));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已有对账单"), ex.getMessage());
    }

    @Test
    @DisplayName("T3 期间格式：2026-13 拒绝，202612 规范化为 2026-12")
    void periodNormalization() {
        BankStatementSaveRequest bad = saveReq("0", "0");
        bad.setPeriod("2026-13");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(bad));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());

        BankStatementSaveRequest compact = saveReq("0", "0");
        compact.setPeriod("202612");
        assertEquals(PERIOD, service.create(compact).getStatement().getPeriod());
    }

    @Test
    @DisplayName("T4 非银行存款科目（1001 库存现金）：10001")
    void nonBankAccountRejected() {
        BankStatementSaveRequest req = saveReq("0", "0");
        req.setAccountCode("1001");

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("1002"), ex.getMessage());
    }

    @Test
    @DisplayName("T5 流水交易日期越界：10001")
    void tradeDateOutOfPeriodRejected() {
        BankStatementSaveRequest req = saveReq("0", "0", line(T2.plusDays(15), "10", null));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不在对账期间"), ex.getMessage());
    }

    @Test
    @DisplayName("T6 收入支出同时非零 / 都为零：10001（方向由哪一列非零决定）")
    void amountDirectionRejected() {
        BankStatementSaveRequest both = saveReq("0", "0", line(T1, "10", "10"));
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(both));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("只能填一个"), ex.getMessage());

        BankStatementSaveRequest neither = saveReq("0", "0", line(T1, null, null));
        assertThrows(BusinessException.class, () -> service.create(neither));
    }

    // ------------------------------------------------------------ T7~T12 自动匹配

    @Test
    @DisplayName("T7 自动匹配：金额相等 + 方向一致 + 窗口内 → 命中并写凭证号")
    void autoMatchHits() {
        FinVoucher voucher = postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();

        BankReconciliationService.MatchResult result = service.autoMatch(statementId, 3);

        assertEquals(1, result.getMatched());
        FinBankStatementLine line = onlyLine(statementId);
        assertEquals(FinBankStatementLine.MATCH_MATCHED, line.getMatchStatus());
        assertEquals(FinBankStatementLine.TYPE_AUTO, line.getMatchedType());
        assertEquals(voucher.getDocNo(), line.getMatchedVoucherNo());
        assertEquals(lineId(voucher, ACCOUNT, true), line.getMatchedLineId());
    }

    @Test
    @DisplayName("T8 金额不等：不匹配（0.01 容差之外一律不配）")
    void autoMatchAmountMismatch() {
        postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100.02", null))).getStatement().getId();

        BankReconciliationService.MatchResult result = service.autoMatch(statementId, 3);

        assertEquals(0, result.getMatched());
        assertEquals(1, result.getUnmatched());
        assertEquals(FinBankStatementLine.MATCH_UNMATCHED, onlyLine(statementId).getMatchStatus());
    }

    @Test
    @DisplayName("T9 方向相反：银行收入不能配贷方分录")
    void autoMatchDirectionMismatch() {
        postCash(T1, "付供应商 100", "100", false);
        Long statementId = service.create(saveReq("500", "400", line(T1, "100", null))).getStatement().getId();

        BankReconciliationService.MatchResult result = service.autoMatch(statementId, 3);

        assertEquals(0, result.getMatched(), "银行收入只能配借方现金分录");
    }

    @Test
    @DisplayName("T10 窗口外（windowDays=0）：凭证日期差一天就不配")
    void autoMatchWindowRespected() {
        postCash(T1.minusDays(1), "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();

        assertEquals(0, service.autoMatch(statementId, 0).getMatched());

        assertEquals(FinBankStatementLine.MATCH_UNMATCHED, onlyLine(statementId).getMatchStatus(),
                "窗口 0 天时不能配");
        assertEquals(1, service.autoMatch(statementId, 1).getMatched(), "窗口放宽到 1 天就应命中");
    }

    @Test
    @DisplayName("T11 同额两条分录：取日期最近的一条，另一条仍未匹配，ambiguous 计数 1")
    void autoMatchPicksNearestDate() {
        FinVoucher far = postCash(T1.minusDays(2), "同额远日 100", "100", true);
        FinVoucher near = postCash(T1, "同额近日 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();

        BankReconciliationService.MatchResult result = service.autoMatch(statementId, 3);

        assertEquals(1, result.getMatched());
        assertEquals(1, result.getAmbiguous(), "同额候选 >1 要让页面提示人工复核");
        assertEquals(near.getDocNo(), onlyLine(statementId).getMatchedVoucherNo());
        assertNotEquals(far.getDocNo(), onlyLine(statementId).getMatchedVoucherNo());
    }

    @Test
    @DisplayName("T12 一条分录只能被一条流水匹配：第二条手工匹配同分录被 30002 拦住（库级唯一索引）")
    void voucherLineCannotBeMatchedTwice() {
        FinVoucher voucher = postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "700",
                line(T1, "100", null), line(T1, "100", null))).getStatement().getId();
        List<FinBankStatementLine> lines = lines(statementId);
        Long voucherLineId = lineId(voucher, ACCOUNT, true);

        service.match(statementId, lines.get(0).getId(), matchReq(voucherLineId));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.match(statementId, lines.get(1).getId(), matchReq(voucherLineId)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已被其他流水匹配"), ex.getMessage());
    }

    // ------------------------------------------------------------ T13~T16 手工匹配

    @Test
    @DisplayName("T13 手工匹配：matchedType=MANUAL，候选接口只列同方向分录")
    void manualMatchSucceeds() {
        FinVoucher voucher = postCash(T1, "客户回款 100", "100", true);
        postCash(T1, "另一笔 100", "100", false);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        FinBankStatementLine line = onlyLine(statementId);

        List<BankVoucherLineView> candidates = service.candidates(statementId, line.getId(), 3);
        assertEquals(1, candidates.size(), "候选只列收入方向的分录");
        assertEquals(lineId(voucher, ACCOUNT, true), candidates.get(0).getLineId());

        FinBankStatementLine matched = service.match(statementId, line.getId(), matchReq(candidates.get(0).getLineId()));
        assertEquals(FinBankStatementLine.MATCH_MATCHED, matched.getMatchStatus());
        assertEquals(FinBankStatementLine.TYPE_MANUAL, matched.getMatchedType());
        assertEquals(voucher.getDocNo(), matched.getMatchedVoucherNo());
    }

    @Test
    @DisplayName("T14 手工匹配非本账户的分录：10001")
    void manualMatchForeignSubjectRejected() {
        FinVoucher voucher = postCash("1001", T1, "提现 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        Long cashLine = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .eq(FinVoucherLine::getSubjectCode, "1001")).get(0).getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.match(statementId, onlyLine(statementId).getId(), matchReq(cashLine)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不属于对账科目"), ex.getMessage());
    }

    @Test
    @DisplayName("T15 已匹配的流水再次匹配：30002")
    void matchAlreadyMatchedLineRejected() {
        FinVoucher voucher = postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        FinBankStatementLine line = onlyLine(statementId);
        service.match(statementId, line.getId(), matchReq(lineId(voucher, ACCOUNT, true)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.match(statementId, line.getId(), matchReq(lineId(voucher, ACCOUNT, true))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已匹配"), ex.getMessage());
    }

    @Test
    @DisplayName("T16 取消匹配：清空五个字段、回 UNMATCHED、该分录重新可用")
    void unmatchClearsAndReleases() {
        FinVoucher voucher = postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        FinBankStatementLine line = onlyLine(statementId);
        Long voucherLineId = lineId(voucher, ACCOUNT, true);
        service.match(statementId, line.getId(), matchReq(voucherLineId));

        FinBankStatementLine cleared = service.unmatch(statementId, line.getId());
        assertEquals(FinBankStatementLine.MATCH_UNMATCHED, cleared.getMatchStatus());
        assertNull(cleared.getMatchedLineId());
        assertNull(cleared.getMatchedVoucherNo());
        assertNull(cleared.getMatchedType());

        assertEquals(1, service.candidates(statementId, line.getId(), 3).size(), "取消匹配后该分录回到候选池");
        FinBankStatementLine again = service.match(statementId, line.getId(), matchReq(voucherLineId));
        assertEquals(FinBankStatementLine.MATCH_MATCHED, again.getMatchStatus());
    }

    // ------------------------------------------------------------ T17~T19 忽略与确认

    @Test
    @DisplayName("T17 忽略：原因必填；忽略行不参与匹配、不进银行侧未达（企业那笔仍在，调节表因此不平 100）")
    void ignoreRequiresReasonAndLeavesReconciliation() {
        postCash(T1, "客户回款 100", "100", true);
        Long statementId = service.create(saveReq("0", "100", line(T1, "100", null))).getStatement().getId();
        FinBankStatementLine line = onlyLine(statementId);

        BankIgnoreRequest noReason = new BankIgnoreRequest();
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.ignore(statementId, line.getId(), noReason));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("原因"), ex.getMessage());

        BankIgnoreRequest req = new BankIgnoreRequest();
        req.setReason("内部划转，另行处理");
        FinBankStatementLine ignored = service.ignore(statementId, line.getId(), req);
        assertEquals(FinBankStatementLine.MATCH_IGNORED, ignored.getMatchStatus());

        assertEquals(0, service.autoMatch(statementId, 3).getMatched(), "忽略行不参与匹配");
        service.confirm(statementId);

        BankReconciliationView view = service.reconciliation(ACCOUNT, null, statementId);
        assertTrue(view.getBankUnmatched().isEmpty(), "忽略行不进银行侧未达");
        assertEquals(1, view.getBookUnmatched().size(), "企业那笔 100 还在账上，落到企业侧未达");
        assertEquals(0, new BigDecimal("100").compareTo(view.getDiff()),
                "忽略一笔已经记账的流水，调节表必然差这 100——忽略只该用于企业永不会记账的流水");
        assertFalse(view.getBalanced());

        service.reopen(statementId, "重开验证取消忽略");
        FinBankStatementLine back = service.unignore(statementId, line.getId());
        assertEquals(FinBankStatementLine.MATCH_UNMATCHED, back.getMatchStatus());
        assertNull(back.getIgnoreReason());
        assertNotNull(service.autoMatch(statementId, 3).getMatched(), "取消忽略后重新可匹配");
    }

    @Test
    @DisplayName("T18 已确认后：改行 / 删除行 / 匹配 / 增行 全部 30002")
    void confirmedStatementIsFrozen() {
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        service.confirm(statementId);
        FinBankStatementLine line = onlyLine(statementId);

        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), assertThrows(BusinessException.class,
                () -> service.updateLine(statementId, line.getId(), line(T1, "120", null))).getCode());
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), assertThrows(BusinessException.class,
                () -> service.deleteLine(statementId, line.getId())).getCode());
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), assertThrows(BusinessException.class,
                () -> service.autoMatch(statementId, 3)).getCode());
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), assertThrows(BusinessException.class,
                () -> service.addLine(statementId, line(T2, "10", null))).getCode());
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), assertThrows(BusinessException.class,
                () -> service.delete(statementId)).getCode());
    }

    @Test
    @DisplayName("T19 重开：原因必填、状态回 DRAFT、留痕三列写入；空对账单不能确认")
    void reopenNeedsReason() {
        Long statementId = service.create(saveReq("0", "0")).getStatement().getId();

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirm(statementId));
        assertTrue(ex.getMessage().contains("没有任何流水"), ex.getMessage());

        service.addLine(statementId, line(T1, "100", null));
        service.confirm(statementId);

        assertThrows(BusinessException.class, () -> service.reopen(statementId, "   "));

        FinBankStatement reopened = service.reopen(statementId, "银行流水录错一行");
        assertEquals(FinBankStatement.STATUS_DRAFT, reopened.getStatus());
        assertEquals("银行流水录错一行", reopened.getReopenReason());
        assertNotNull(reopened.getReopenTime());
    }

    // ------------------------------------------------------------ T20~T23 余额调节表

    @Test
    @DisplayName("T20 调节表：期初一致且全部匹配 → diff 0、balanced")
    void reconciliationBalancedWhenAllMatched() {
        postCash(NOV, "11 月回款 500", "500", true);          // 期初：账面 500
        postCash(T1, "12 月回款 100", "100", true);
        Long statementId = service.create(saveReq("500", "600", line(T1, "100", null))).getStatement().getId();
        service.autoMatch(statementId, 3);
        service.confirm(statementId);

        BankReconciliationView view = service.reconciliation(ACCOUNT, null, statementId);

        assertEquals(0, new BigDecimal("600").compareTo(view.getBankEnd()));
        assertEquals(0, new BigDecimal("600").compareTo(view.getBookBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getOpeningDiff()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getDiff()));
        assertTrue(view.getBalanced());
        assertEquals(LocalDate.of(2026, 12, 1), view.getPeriodFrom());
        assertEquals(LocalDate.of(2026, 12, 31), view.getPeriodTo(), "t1 取对账单期末日，不取今天");
    }

    @Test
    @DisplayName("T21 调节表：期初差 10 元 → openingDiff=+10 且 diff 仍 0（锁死 §5.4 符号）")
    void openingDifferenceAbsorbedBySign() {
        postCash(NOV, "11 月回款 500", "500", true);
        postCash(T1, "12 月回款 100", "100", true);
        // 银行期初只有 490：企业账比银行多 10（典型的「银行已付企业未记」历史遗留）
        Long statementId = service.create(saveReq("490", "590", line(T1, "100", null))).getStatement().getId();
        service.autoMatch(statementId, 3);
        service.confirm(statementId);

        BankReconciliationView view = service.reconciliation(ACCOUNT, null, statementId);

        assertEquals(0, new BigDecimal("10").compareTo(view.getOpeningDiff()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getDiff()),
                "diff = adjustedBank - bookBalance + openingDiff；写成减 openingDiff 这里会是 -20");
        assertTrue(view.getBalanced());
        assertEquals(0, new BigDecimal("600").compareTo(view.getBookBalance()));
        assertEquals(0, new BigDecimal("590").compareTo(view.getAdjustedBank()));
    }

    @Test
    @DisplayName("T22 调节表：漏录流水 → diff 等于差额且 balanced 假；多录企业未记的流水 → 仍 balanced")
    void reconciliationDetectsMissingLine() {
        postCash(NOV, "11 月回款 500", "500", true);
        postCash(T1, "12 月回款 100", "100", true);
        // 银行账上还有一笔 50 收入（12-20），用户漏录；end_balance 是银行给的 650
        Long statementId = service.create(saveReq("500", "650", line(T1, "100", null))).getStatement().getId();
        service.autoMatch(statementId, 3);
        service.confirm(statementId);

        BankReconciliationView missing = service.reconciliation(ACCOUNT, null, statementId);
        assertTrue(missing.getBalanceMismatch(), "期初 500 + 收 100 ≠ 期末 650，必须提示");
        assertEquals(0, new BigDecimal("50").compareTo(missing.getDiff()));
        assertFalse(missing.getBalanced(), "漏录流水时调节表必须不平");

        // 补录那一行后：银行侧未达 50，调节表重新平衡（未达账项被正确吸收）
        service.reopen(statementId, "补录 12-20 收入");
        service.addLine(statementId, line(T2, "50", null));
        service.confirm(statementId);

        BankReconciliationView fixed = service.reconciliation(ACCOUNT, null, statementId);
        assertEquals(0, new BigDecimal("50").compareTo(fixed.getBankReceiptNotBook()), "银行已收企业未收 50");
        assertEquals(0, BigDecimal.ZERO.compareTo(fixed.getDiff()));
        assertTrue(fixed.getBalanced());
        assertEquals(1, fixed.getBankUnmatched().size());
    }

    @Test
    @DisplayName("T23 调节表：DRAFT 凭证的分录不进企业侧未达；单张对账单超 200 行被 10001 拦")
    void draftVoucherIgnoredAndLineLimit() {
        insertDraftVoucher(LocalDate.of(2026, 12, 10), "999", BIZ_ID.incrementAndGet());
        postCash(T1, "12 月回款 100", "100", true);
        Long statementId = service.create(saveReq("0", "100", line(T1, "100", null))).getStatement().getId();
        service.autoMatch(statementId, 3);
        service.confirm(statementId);

        BankReconciliationView view = service.reconciliation(ACCOUNT, null, statementId);
        assertEquals(0, new BigDecimal("100").compareTo(view.getBookBalance()), "DRAFT 凭证的 999 不能进账面余额");
        assertTrue(view.getBookUnmatched().isEmpty(), "DRAFT 凭证也不能出现在企业侧未达");

        service.reopen(statementId, "验证行数上限");
        jdbc.update("""
                INSERT INTO fin_bank_statement_line
                    (id, tenant_id, statement_id, account_code, seq, trade_date, in_amount, out_amount,
                     match_status, status, version, created_time, updated_time, deleted)
                SELECT 9000000 + g, 1, ?, ?, 100 + g, DATE '2026-12-10', 1, 0,
                       'UNMATCHED', 'ACTIVE', 0, NOW(), NOW(), FALSE
                FROM generate_series(1, 200) AS g
                """, statementId, ACCOUNT);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.addLine(statementId, line(T2, "5", null)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("200"), ex.getMessage());
    }

    // ------------------------------------------------------------ helpers

    private BankStatementSaveRequest saveReq(String begin, String end, BankStatementLineRequest... lines) {
        BankStatementSaveRequest req = new BankStatementSaveRequest();
        req.setAccountCode(ACCOUNT);
        req.setPeriod(PERIOD);
        req.setBeginBalance(new BigDecimal(begin));
        req.setEndBalance(new BigDecimal(end));
        req.setLines(List.of(lines));
        return req;
    }

    private BankStatementLineRequest line(LocalDate date, String in, String out) {
        BankStatementLineRequest req = new BankStatementLineRequest();
        req.setTradeDate(date);
        req.setSummary("银行流水 " + date);
        req.setCounterparty("测试对方");
        req.setRefNo("REF-" + BIZ_ID.incrementAndGet());
        req.setInAmount(in == null ? null : new BigDecimal(in));
        req.setOutAmount(out == null ? null : new BigDecimal(out));
        return req;
    }

    private BankMatchRequest matchReq(Long voucherLineId) {
        BankMatchRequest req = new BankMatchRequest();
        req.setVoucherLineId(voucherLineId);
        return req;
    }

    /** 造一张现金流凭证：income=true 借 1002 / 贷 1122，false 借 1122 / 贷 1002 */
    private FinVoucher postCash(LocalDate date, String summary, String amount, boolean income) {
        return postCash(ACCOUNT, date, summary, amount, income);
    }

    private FinVoucher postCash(String subjectCode, LocalDate date, String summary, String amount,
                               boolean income) {
        BigDecimal value = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("MANUAL");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("T-" + req.getBizId());
        req.setVoucherDate(date);
        req.setRemark(summary);
        VoucherPostRequest.Line cash = new VoucherPostRequest.Line();
        cash.setSummary(summary);
        cash.setSubjectCode(subjectCode);
        VoucherPostRequest.Line counter = new VoucherPostRequest.Line();
        counter.setSummary(summary);
        counter.setSubjectCode("1002".equals(subjectCode) ? "1122" : "1002");
        if (income) {
            cash.setDebitAmount(value);
            counter.setCreditAmount(value);
        } else {
            cash.setCreditAmount(value);
            counter.setDebitAmount(value);
        }
        req.setLines(List.of(cash, counter));
        return financeService.post(req);
    }

    /** T23 用：用 JdbcTemplate 插一张 DRAFT 凭证（FinanceService.post 只产 POSTED，坑 88 的同款造数） */
    private void insertDraftVoucher(LocalDate date, String amount, Long bizId) {
        Long voucherId = 7000000L + bizId;
        jdbc.update("""
                INSERT INTO fin_voucher (id, tenant_id, doc_no, voucher_date, biz_type, biz_id, biz_no,
                                         total_debit, total_credit, status, version,
                                         created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, 'MANUAL', ?, ?, ?, ?, 'DRAFT', 0, NOW(), NOW(), FALSE)
                """, voucherId, "PZ-DRAFT-" + bizId, date, bizId, "D-" + bizId,
                new BigDecimal(amount), new BigDecimal(amount));
        jdbc.update("""
                INSERT INTO fin_voucher_line (id, tenant_id, voucher_id, line_no, summary, subject_code,
                                              subject_name, debit_amount, credit_amount, status, version,
                                              created_time, updated_time, deleted)
                VALUES (?, 1, ?, 1, '草稿借贷 1002', '1002', '银行存款', ?, 0, 'ACTIVE', 0, NOW(), NOW(), FALSE)
                """, voucherId + 1, voucherId, new BigDecimal(amount));
        jdbc.update("""
                INSERT INTO fin_voucher_line (id, tenant_id, voucher_id, line_no, summary, subject_code,
                                              subject_name, debit_amount, credit_amount, status, version,
                                              created_time, updated_time, deleted)
                VALUES (?, 1, ?, 2, '草稿贷 1122', '1122', '应收账款', 0, ?, 'ACTIVE', 0, NOW(), NOW(), FALSE)
                """, voucherId + 2, voucherId, new BigDecimal(amount));
    }

    private FinBankStatementLine onlyLine(Long statementId) {
        List<FinBankStatementLine> lines = lines(statementId);
        assertEquals(1, lines.size());
        return lines.get(0);
    }

    private List<FinBankStatementLine> lines(Long statementId) {
        return lineMapper.selectList(new LambdaQueryWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getStatementId, statementId)
                .orderByAsc(FinBankStatementLine::getSeq));
    }

    private Long lineId(FinVoucher voucher, String subjectCode, boolean debitSide) {
        List<FinVoucherLine> rows = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .eq(FinVoucherLine::getSubjectCode, subjectCode));
        assertEquals(1, rows.size(), "应有且仅有一条 " + subjectCode + " 分录");
        FinVoucherLine row = rows.get(0);
        if (debitSide) {
            assertTrue(row.getDebitAmount().signum() > 0, "期望借方分录");
        } else {
            assertTrue(row.getCreditAmount().signum() > 0, "期望贷方分录");
        }
        return row.getId();
    }
}
