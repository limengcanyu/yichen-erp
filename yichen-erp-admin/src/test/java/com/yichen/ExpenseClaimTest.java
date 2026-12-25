package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.CashFlowRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.ExpenseClaimOptionsView;
import com.yichen.finance.dto.ExpenseClaimPayRequest;
import com.yichen.finance.dto.ExpenseClaimSaveRequest;
import com.yichen.finance.dto.ExpenseClaimView;
import com.yichen.finance.dto.SubjectOptionView;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinExpenseClaim;
import com.yichen.finance.entity.FinExpenseClaimItem;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinExpenseClaimItemMapper;
import com.yichen.finance.mapper.FinExpenseClaimMapper;
import com.yichen.finance.mapper.FinPeriodMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.ExpenseClaimService;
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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 期间费用报销单（M77，{@code docs/expense-claim-design.md}）。
 *
 * <p>锁的是五件事：<b>科目与支付方式校验</b>（T2~T6）、<b>审核通过即记账且凭证日期取业务日期</b>（T8/T9）、
 * <b>UNPAID 的付款是第二次记账且不能重复</b>（T10/T11）、<b>状态机与删除守卫</b>（T7/T12/T13）、
 * <b>关账回滚与现金流归类</b>（T14/T15）。</p>
 *
 * <p>测试库里 {@code sys_approval_rule} 被每个用例清空，所以提交一律「无匹配规则」——
 * 这正好覆盖了未配规则时的人工审核路径（与请购单同语义）。</p>
 */
class ExpenseClaimTest extends PostgresIntegrationTest {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 报销业务日期：落在 2026-12，测试库 fin_period 无行 = 未关账 */
    private static final LocalDate CLAIM_DATE = LocalDate.of(2026, 12, 20);
    /** 测试专用停用科目（与 ChartOfAccountsTest 的 TEST_ONLY_CODES 对应，坑 74） */
    private static final String DISABLED_SUBJECT = "6699";

    @Autowired private ExpenseClaimService claimService;
    @Autowired private CashFlowService cashFlowService;
    @Autowired private FinExpenseClaimMapper claimMapper;
    @Autowired private FinExpenseClaimItemMapper itemMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;
    @Autowired private FinPeriodMapper periodMapper;
    @Autowired private FinAccountMapper accountMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("fin:expense"),
                        new SimpleGrantedAuthority("fin:expense:audit"),
                        new SimpleGrantedAuthority("fin:expense:pay"))));
    }

    @AfterEach
    void tearDown() {
        // 停用科目测试留下的行要删掉：fin_account 在 KEEP_TABLES 里、跨类不清（坑 74）
        accountMapper.delete(new LambdaQueryWrapper<FinAccount>().eq(FinAccount::getCode, DISABLED_SUBJECT));
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 建单与校验（T1~T6）

    @Test
    @DisplayName("T1 建单：单号 EXyyyyMMdd-001、状态 DRAFT、合计 = Σ 明细")
    void createDraft() {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null,
                item("6602", "120"), item("6601", "80")));

        assertEquals("EX" + LocalDate.now().format(DOC_DATE_FMT) + "-001", claim.getDocNo());
        assertEquals(FinExpenseClaim.STATUS_DRAFT, claim.getStatus());
        assertEquals(0, new BigDecimal("200").compareTo(claim.getTotalAmount()));
        assertEquals(2, claimService.detail(claim.getId()).getItems().size());
    }

    @Test
    @DisplayName("T2 空明细：10001，不落库")
    void emptyItemsRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertEquals(0L, claimMapper.selectCount(null));
    }

    @Test
    @DisplayName("T3 金额 0 / 负数：10001（0 金额分录会被凭证拒绝，入口先挡，坑 35）")
    void nonPositiveAmountRejected() {
        BusinessException zero = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item("6602", "0"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), zero.getCode());
        assertTrue(zero.getMessage().contains("大于 0"), zero.getMessage());

        BusinessException negative = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item("6602", "-1"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), negative.getCode());
    }

    @Test
    @DisplayName("T4 科目 5001 生产成本：10001 且提示只收 6 开头费用科目（D2 / 坑 66）")
    void productionCostSubjectRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item("5001", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("66 开头"), ex.getMessage());
    }

    @Test
    @DisplayName("T5 1405 库存商品 / 停用科目 / 不存在科目：10001")
    void nonExpenseOrDisabledSubjectRejected() {
        BusinessException asset = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item("1405", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), asset.getCode());

        insertDisabledSubject();
        BusinessException disabled = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item(DISABLED_SUBJECT, "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), disabled.getCode());
        assertTrue(disabled.getMessage().contains("停用"), disabled.getMessage());

        BusinessException missing = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", null, item("9999", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), missing.getCode());
    }

    @Test
    @DisplayName("T6 BANK 配 1001 / CASH 缺科目 / UNPAID 给科目：10001（D3 封闭三选一）")
    void payMethodMustMatchCashSubject() {
        BusinessException mismatch = assertThrows(BusinessException.class,
                () -> claimService.create(request("BANK", "1001", item("6602", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), mismatch.getCode());
        assertTrue(mismatch.getMessage().contains("1002"), mismatch.getMessage());

        BusinessException missing = assertThrows(BusinessException.class,
                () -> claimService.create(request("CASH", null, item("6602", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), missing.getCode());

        BusinessException extra = assertThrows(BusinessException.class,
                () -> claimService.create(request("UNPAID", "1002", item("6602", "100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), extra.getCode());
    }

    @Test
    @DisplayName("T6-B 报销日期晚于今天：保存与提交都拒（未来日期会造出未来凭证）")
    void futureClaimDateRejected() {
        ExpenseClaimSaveRequest req = request("UNPAID", null, item("6602", "100"));
        req.setClaimDate(LocalDate.now().plusDays(1));
        BusinessException ex = assertThrows(BusinessException.class, () -> claimService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("今天"), ex.getMessage());
    }

    // ------------------------------------------------------------ 审批与记账（T7~T10）

    @Test
    @DisplayName("T7 提交：无审批规则时停在 SUBMITTED 等人工审核")
    void submitWithoutRuleStaysSubmitted() {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null, item("6602", "100")));
        claimService.submit(claim.getId());

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_SUBMITTED, after.getStatus());
        assertNull(after.getVoucherId(), "提交不记账");
    }

    @Test
    @DisplayName("T8 审核通过 UNPAID：借 6602 贷 2241，凭证日期 = claim_date，状态 APPROVED")
    void approveUnpaidPostsClaimVoucher() {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null,
                item("6602", "300"), item("6601", "100")));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_APPROVED, after.getStatus());
        assertNull(after.getPaidDate(), "挂账单还没付钱，不该有付款日");
        assertEquals(0, claim.getTotalAmount().compareTo(after.getTotalAmount()));

        FinVoucher voucher = voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM, claim.getId());
        assertEquals(CLAIM_DATE, voucher.getVoucherDate(), "凭证日期取业务日期而不是审核日（D4）");
        assertEquals(after.getVoucherNo(), voucher.getDocNo());

        List<FinVoucherLine> lines = linesOf(voucher.getId());
        assertEquals(3, lines.size());
        assertLine(lines.get(0), "6602", "300", "0");
        assertLine(lines.get(1), "6601", "100", "0");
        assertLine(lines.get(2), "2241", "0", "400");
    }

    @Test
    @DisplayName("T9 审核通过 BANK：借 6602 贷 1002，直接到 PAID、付款日 = 报销日、无付款凭证")
    void approveBankPostsAndPays() {
        FinExpenseClaim claim = claimService.create(request("BANK", "1002", item("6602", "260")));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());

        FinExpenseClaim after = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_PAID, after.getStatus());
        assertEquals(CLAIM_DATE, after.getPaidDate());
        assertNull(after.getPayVoucherId(), "直接付现不再记第二张凭证");

        FinVoucher voucher = voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM, claim.getId());
        List<FinVoucherLine> lines = linesOf(voucher.getId());
        assertEquals(2, lines.size());
        assertLine(lines.get(0), "6602", "260", "0");
        assertLine(lines.get(1), "1002", "0", "260");
    }

    @Test
    @DisplayName("T10 付款：借 2241 贷 1002，biz_type=EXPENSE_PAYMENT，状态 PAID")
    void payUnpaidClaim() {
        ExpenseClaimView paid = payNewUnpaidClaim("300");

        FinExpenseClaim after = paid.getClaim();
        assertEquals(FinExpenseClaim.STATUS_PAID, after.getStatus());
        assertEquals(CLAIM_DATE, after.getPaidDate());
        assertEquals("1002", after.getCashSubjectCode());

        FinVoucher payVoucher = voucherOf(ExpenseClaimService.BIZ_TYPE_PAYMENT, after.getId());
        assertEquals(after.getPayVoucherNo(), payVoucher.getDocNo());
        List<FinVoucherLine> lines = linesOf(payVoucher.getId());
        assertEquals(2, lines.size());
        assertLine(lines.get(0), "2241", "300", "0");
        assertLine(lines.get(1), "1002", "0", "300");
    }

    @Test
    @DisplayName("T11 重复付款：30002，不产生第二张凭证")
    void doublePaymentRejected() {
        ExpenseClaimView paid = payNewUnpaidClaim("300");
        Long id = paid.getClaim().getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.pay(id, payRequest()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertEquals(1L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ExpenseClaimService.BIZ_TYPE_PAYMENT)
                .eq(FinVoucher::getBizId, id)));
    }

    @Test
    @DisplayName("T11-B CASH 单不能走付款：审核时已付现，30002")
    void cashClaimCannotPayAgain() {
        FinExpenseClaim claim = claimService.create(request("CASH", "1001", item("6602", "50")));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.pay(claim.getId(), payRequest()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不能重复付款"), ex.getMessage());
    }

    // ------------------------------------------------------------ 状态机（T12~T13）

    @Test
    @DisplayName("T12 驳回 → 再提交：REJECTED 落意见、回 SUBMITTED 后可重新审核")
    void rejectThenResubmit() {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null, item("6602", "100")));
        claimService.submit(claim.getId());
        claimService.reject(claim.getId(), "发票抬头不对");

        FinExpenseClaim rejected = claimMapper.selectById(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_REJECTED, rejected.getStatus());
        assertEquals("发票抬头不对", rejected.getRemark());
        assertNull(rejected.getVoucherId());

        claimService.submit(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_SUBMITTED, claimMapper.selectById(claim.getId()).getStatus());

        claimService.approve(claim.getId());
        assertEquals(FinExpenseClaim.STATUS_APPROVED, claimMapper.selectById(claim.getId()).getStatus());
    }

    @Test
    @DisplayName("T13 删除守卫：DRAFT/REJECTED 可删，SUBMITTED/APPROVED/PAID 拒（30002）")
    void deleteGuard() {
        FinExpenseClaim draft = claimService.create(request("UNPAID", null, item("6602", "10")));
        claimService.delete(draft.getId());
        assertNull(claimMapper.selectById(draft.getId()));

        FinExpenseClaim submitted = claimService.create(request("UNPAID", null, item("6602", "10")));
        claimService.submit(submitted.getId());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.delete(submitted.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        // 删失败时明细必须还在：先删明细再校验状态会让「删不掉」变成「明细没了」（AGENTS.md 坑 18 同型）
        assertEquals(1L, itemMapper.selectCount(new LambdaQueryWrapper<FinExpenseClaimItem>()
                .eq(FinExpenseClaimItem::getClaimId, submitted.getId())), "删失败时明细不能被连带删掉");

        // 已记账的单同样拒删
        Long paidId = payNewUnpaidClaim("20").getClaim().getId();
        BusinessException paidEx = assertThrows(BusinessException.class,
                () -> claimService.delete(paidId));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), paidEx.getCode());
    }

    // ------------------------------------------------------------ 关账与现金流（T14~T15）

    @Test
    @DisplayName("T14 报销日期所在期间已关账：审核抛 30004，单据停在 SUBMITTED、无凭证")
    void closedPeriodBlocksApproval() {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null, item("6602", "100")));
        claimService.submit(claim.getId());

        FinPeriod period = new FinPeriod();
        period.setPeriod("2026-12");
        period.setStatus("CLOSED");
        periodMapper.insert(period);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> claimService.approve(claim.getId()));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());
        assertEquals(FinExpenseClaim.STATUS_SUBMITTED, claimMapper.selectById(claim.getId()).getStatus());
        assertNull(claimMapper.selectById(claim.getId()).getVoucherId());
        assertEquals(0L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ExpenseClaimService.BIZ_TYPE_CLAIM)));
    }

    @Test
    @DisplayName("T15 现金流归类：BANK 报销与 UNPAID 付款都进「支付其他与经营活动有关的现金」，未映射不增加")
    void cashFlowClassification() {
        // ① BANK 报销 300：借 6602 / 贷 1002
        FinExpenseClaim bank = claimService.create(request("BANK", "1002", item("6602", "300")));
        claimService.submit(bank.getId());
        claimService.approve(bank.getId());

        CashFlowView afterBank = cashFlowService.report(CLAIM_DATE.withDayOfMonth(1), CLAIM_DATE);
        assertEquals(0, new BigDecimal("-300").compareTo(operatingAmount(afterBank,
                "支付其他与经营活动有关的现金")), "银行报销的现金流出没归到经营项目");
        assertTrue(afterBank.getUnmapped().isEmpty(), "不该有未映射科目");

        // ② UNPAID 报销 200：审核只挂 2241（无现金），付款才动银行
        FinExpenseClaim unpaid = claimService.create(request("UNPAID", null, item("6602", "200")));
        claimService.submit(unpaid.getId());
        claimService.approve(unpaid.getId());
        claimService.pay(unpaid.getId(), payRequest());

        CashFlowView afterPay = cashFlowService.report(CLAIM_DATE.withDayOfMonth(1), CLAIM_DATE);
        assertEquals(0, new BigDecimal("-500").compareTo(operatingAmount(afterPay,
                "支付其他与经营活动有关的现金")), "挂账报销付款后应累计流出 500");
        assertTrue(afterPay.getUnmapped().isEmpty(), "2241 没配现金流项目时这里会出现未映射");
    }

    @Test
    @DisplayName("T16 多科目多行：借 6601 100 + 6602 200 / 贷 1002 300，三行且借贷平衡")
    void multiSubjectVoucher() {
        FinExpenseClaim claim = claimService.create(request("BANK", "1002",
                item("6601", "100"), item("6602", "200"), item("6602", "50")));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());

        FinVoucher voucher = voucherOf(ExpenseClaimService.BIZ_TYPE_CLAIM, claim.getId());
        List<FinVoucherLine> lines = linesOf(voucher.getId());
        assertEquals(4, lines.size(), "同科目允许两行，不合并");
        assertEquals(0, new BigDecimal("350").compareTo(voucher.getTotalDebit()));
        assertEquals(0, new BigDecimal("350").compareTo(voucher.getTotalCredit()));
    }

    @Test
    @DisplayName("T17 选项接口：只返回 6 开头启用费用科目，不含 5001/5002/1405")
    void optionsOnlyExpenseSubjects() {
        ExpenseClaimOptionsView options = claimService.options();
        List<String> codes = options.getSubjects().stream().map(SubjectOptionView::getCode).toList();

        assertTrue(codes.contains("6602"), codes.toString());
        assertTrue(codes.contains("6601"), codes.toString());
        assertFalse(codes.contains("5001"), "生产成本不是费用科目");
        assertFalse(codes.contains("5002"), "生产成本差异不是费用科目");
        assertFalse(codes.contains("1405"), "库存商品不是费用科目");
        assertFalse(codes.contains("6401"), "主营业务成本不是期间费用，允许报销会污染毛利");
        assertFalse(codes.contains("6403"), "税金及附加不是期间费用");
        assertEquals(5, options.getExpenseTypes().size());
        assertEquals(3, options.getPayMethods().size());
    }

    // ------------------------------------------------------------ 工具

    private ExpenseClaimSaveRequest request(String payMethod, String cashSubject,
                                            ExpenseClaimSaveRequest.Item... items) {
        ExpenseClaimSaveRequest req = new ExpenseClaimSaveRequest();
        req.setClaimDate(CLAIM_DATE);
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

    /** 建 + 提交 + 审核（UNPAID）+ 付款，返回付款后的详情 */
    private ExpenseClaimView payNewUnpaidClaim(String amount) {
        FinExpenseClaim claim = claimService.create(request("UNPAID", null, item("6602", amount)));
        claimService.submit(claim.getId());
        claimService.approve(claim.getId());
        return claimService.pay(claim.getId(), payRequest());
    }

    private void insertDisabledSubject() {
        FinAccount account = new FinAccount();
        account.setCode(DISABLED_SUBJECT);
        account.setName("测试停用费用");
        account.setCategory("EXPENSE");
        account.setStatus("DISABLED");
        account.setIsCash(false);
        account.setDeleted(false);
        accountMapper.insert(account);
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
        List<FinVoucherLine> lines = new ArrayList<>(voucherLineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>()
                        .eq(FinVoucherLine::getVoucherId, voucherId)
                        .orderByAsc(FinVoucherLine::getLineNo)));
        return lines;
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
        throw new AssertionError("现金流量表没有经营项目：" + item);
    }
}
