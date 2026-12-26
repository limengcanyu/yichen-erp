package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.PriceDiffAllocPreview;
import com.yichen.finance.dto.PriceDiffAllocRequest;
import com.yichen.finance.dto.PriceDiffAllocView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPriceDiffAlloc;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.finance.service.PriceDiffAllocService;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M105 材料成本差异期末分摊：1404 余额按「本期存货消耗比例」转 6401。
 *
 * <p>口径见 {@code docs/price-diff-alloc-design.md}：
 * {@code 已消耗比 = 本期存货贷方 / (期初存货 + 本期借方)}，{@code 结转额 = 1404 余额 × 比率}；
 * 超支借 6401/贷 1404，节约反向；库存成本不重估。</p>
 *
 * <p>造数全部走 {@link FinanceService#post} 手工凭证（不依赖采购/销售链路）：测试要锁的是
 * 「比率怎么算、方向怎么走、边界怎么拦」，而不是上游单据。</p>
 */
class PriceDiffAllocTest extends PostgresIntegrationTest {

    /** 测试期间：刻意取一个不会等于「今天所在期间」的月份——反做凭证落在今天，两者不能互相干扰 */
    private static final String PERIOD = "2026-11";
    private static final LocalDate IN_PERIOD = LocalDate.of(2026, 11, 15);
    /** 造数用的 bizId 起点（避开其它测试类的固定 id 段） */
    private static final long BIZ_BASE = 886001L;

    private static final String SUBJECT_DIFF = "1404";
    private static final String SUBJECT_STOCK = "1405";
    private static final String SUBJECT_COST = "6401";
    private static final String SUBJECT_PAYABLE = "2202";

    @Autowired private PriceDiffAllocService service;
    @Autowired private FinanceService financeService;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private PeriodCloseChecklistService checklistService;

    private long seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM fin_price_diff_alloc");
        jdbc.update("DELETE FROM fin_voucher_line");
        jdbc.update("DELETE FROM fin_voucher");
        jdbc.update("DELETE FROM fin_period");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- T1/T2 两个方向

    @Test
    @DisplayName("T1 超支：1404 借方 100、本期出库 400 / 可供 1000 → 比率 0.4、转 40（借 6401 / 贷 1404）")
    void surplusAllocatesByConsumedRate() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");

        PriceDiffAllocPreview p = service.preview(PERIOD);
        assertEquals(0, new BigDecimal("100").compareTo(p.getDiffBalance()));
        assertEquals(0, new BigDecimal("1000").compareTo(p.getAvailableStock()));
        assertEquals(0, new BigDecimal("0.4").compareTo(p.getAllocRate()));
        assertEquals(0, new BigDecimal("40").compareTo(p.getAllocAmount()));
        assertEquals(0, new BigDecimal("60").compareTo(p.getRemainAmount()));

        PriceDiffAllocView v = service.allocate(req(PERIOD));
        assertEquals(FinPriceDiffAlloc.STATUS_APPLIED, v.getStatus());
        assertNotNull(v.getVoucherNo());
        assertEquals(0, new BigDecimal("40").compareTo(v.getAllocAmount()));

        FinVoucher voucher = voucherMapper.selectById(v.getVoucherId());
        assertEquals(VoucherBizType.PRICE_DIFF_ALLOC.name(), voucher.getBizType());
        assertEquals(LocalDate.of(2026, 11, 30), voucher.getVoucherDate());
        assertEquals(0, lineAmount(voucher.getId(), SUBJECT_COST, "D").compareTo(new BigDecimal("40")));
        assertEquals(0, lineAmount(voucher.getId(), SUBJECT_DIFF, "C").compareTo(new BigDecimal("40")));
        // 1404 只减掉已销部分，在库 60 仍留在存货里
        assertEquals(0, balance(SUBJECT_DIFF).compareTo(new BigDecimal("60")));
    }

    @Test
    @DisplayName("T2 节约：1404 贷方 100 → 比率 0.4、转 −40（借 1404 / 贷 6401），余额 −60")
    void savingAllocatesInReverseDirection() {
        receiveStock("1000");
        issueStock("400");
        priceDiffCredit("100");

        PriceDiffAllocPreview p = service.preview(PERIOD);
        assertEquals(0, new BigDecimal("-100").compareTo(p.getDiffBalance()));
        assertEquals(0, new BigDecimal("-40").compareTo(p.getAllocAmount()));

        PriceDiffAllocView v = service.allocate(req(PERIOD));
        FinVoucher voucher = voucherMapper.selectById(v.getVoucherId());
        assertEquals(0, lineAmount(voucher.getId(), SUBJECT_DIFF, "D").compareTo(new BigDecimal("40")));
        assertEquals(0, lineAmount(voucher.getId(), SUBJECT_COST, "C").compareTo(new BigDecimal("40")));
        assertEquals(0, balance(SUBJECT_DIFF).compareTo(new BigDecimal("-60")));
    }

    // ---------------------------------------------------------------- T3~T6 拒绝分支

    @Test
    @DisplayName("T3 本期没有出库：比率 0 → 拒绝分摊（10001），不落单")
    void noIssueRejectsAllocation() {
        receiveStock("1000");
        priceDiffDebit("100");

        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("没有可分摊的存货消耗"), e.getMessage());
        assertEquals(0, allocCount());
    }

    @Test
    @DisplayName("T4 可供成本为 0（本期没有任何存货流水）→ 拒绝分摊")
    void noStockMovementRejectsAllocation() {
        priceDiffDebit("100");

        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(10001, e.getCode());
        assertEquals(0, allocCount());
    }

    @Test
    @DisplayName("T5 1404 无余额 → 拒绝分摊")
    void zeroBalanceRejectsAllocation() {
        receiveStock("1000");
        issueStock("400");

        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("余额为 0"), e.getMessage());
    }

    @Test
    @DisplayName("T6 分摊额四舍五入后为 0（0.01 × 0.4 = 0.004）→ 拒绝，不出 0 金额凭证")
    void tinyAmountRejectsAllocation() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("0.01");

        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("不足 0.005"), e.getMessage());
        assertEquals(0, allocCount());
    }

    // ---------------------------------------------------------------- T7~T11 幂等 / 反做

    @Test
    @DisplayName("T7 同期重复分摊 → 30002，仍是原来那张单")
    void duplicateAllocationRejected() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        service.allocate(req(PERIOD));

        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("已有分摊单"), e.getMessage());
        assertEquals(1, allocCount());
    }

    @Test
    @DisplayName("T9 反做：冲回 40 → 1404 回到 100、状态 REVERSED、反做凭证落在今天")
    void reverseRestoresBalance() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        PriceDiffAllocView v = service.allocate(req(PERIOD));
        assertEquals(0, balance(SUBJECT_DIFF).compareTo(new BigDecimal("60")));

        PriceDiffAllocView r = service.reverse(v.getId());
        assertEquals(FinPriceDiffAlloc.STATUS_REVERSED, r.getStatus());
        assertNotNull(r.getReversedVoucherNo());
        assertEquals(LocalDate.now(), r.getReversedDate());
        // 反做凭证落回期末日（设计 §5）：期末口径必须精确回到分摊前的 100，否则同期间重结会按缩小后的基数重算
        BigDecimal periodDiff = balance(SUBJECT_DIFF);
        BigDecimal periodCost = balance(SUBJECT_COST);
        assertEquals(0, periodDiff.compareTo(new BigDecimal("100")), "1404 截至期末=" + periodDiff);
        assertEquals(0, periodCost.compareTo(new BigDecimal("400")), "6401 截至期末=" + periodCost);

        Long revId = jdbc.queryForObject(
                "SELECT reversed_voucher_id FROM fin_price_diff_alloc WHERE id = ?", Long.class, v.getId());
        FinVoucher rev = voucherMapper.selectById(revId);
        assertEquals(VoucherBizType.PRICE_DIFF_ALLOC_REVERSAL.name(), rev.getBizType());
        assertEquals(LocalDate.of(2026, 11, 30), rev.getVoucherDate(), "反做凭证落回原期间期末");
    }

    @Test
    @DisplayName("T10 反做后再分摊：允许，新单号、新凭证，状态 APPLIED")
    void reallocateAfterReverse() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        PriceDiffAllocView first = service.allocate(req(PERIOD));
        service.reverse(first.getId());

        PriceDiffAllocView second = service.allocate(req(PERIOD));
        assertEquals(FinPriceDiffAlloc.STATUS_APPLIED, second.getStatus());
        assertFalse(first.getDocNo().equals(second.getDocNo()));
        assertEquals(2, allocCount());
        // 反做落回期末 → 第二张与第一张同额：1404 = 100 − 40 = 60（不是按缩小后的基数算成 24）
        BigDecimal periodDiff = balance(SUBJECT_DIFF);
        assertEquals(0, periodDiff.compareTo(new BigDecimal("60")), "1404 截至期末=" + periodDiff);
    }

    @Test
    @DisplayName("T11 重复反做 → 30002，不再出第二张红冲凭证")
    void reverseTwiceRejected() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        PriceDiffAllocView v = service.allocate(req(PERIOD));
        service.reverse(v.getId());

        BusinessException e = assertThrows(BusinessException.class, () -> service.reverse(v.getId()));
        assertEquals(30002, e.getCode());
        assertEquals(5, voucherCount(), "三张造数 + 结转 + 反做；重复反做不能多出凭证");
    }

    // ---------------------------------------------------------------- T8/T12 极端口径

    @Test
    @DisplayName("T8 期间已关账 → 30004，且预览里 closed=true")
    void closedPeriodRejectsAllocation() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, deleted) "
                + "VALUES (?, 1, ?, 'CLOSED', 0, FALSE)", BIZ_BASE + 900, PERIOD);

        assertTrue(service.preview(PERIOD).isClosed());
        BusinessException e = assertThrows(BusinessException.class, () -> service.allocate(req(PERIOD)));
        assertEquals(30004, e.getCode());
        assertEquals(0, allocCount());
    }

    @Test
    @DisplayName("T12 出库超可供（1500 / 1000）→ 比率 clamp 到 1，全额转 100，note 里点名")
    void rateAboveOneClampsToFull() {
        receiveStock("1000");
        issueStock("1500");
        priceDiffDebit("100");

        PriceDiffAllocPreview p = service.preview(PERIOD);
        assertEquals(0, BigDecimal.ONE.compareTo(p.getAllocRate()));
        assertEquals(0, new BigDecimal("100").compareTo(p.getAllocAmount()));
        assertTrue(p.getNote().contains("全额分摊"), p.getNote());

        PriceDiffAllocView v = service.allocate(req(PERIOD));
        assertEquals(0, new BigDecimal("100").compareTo(v.getAllocAmount()));
        assertEquals(0, balance(SUBJECT_DIFF).compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("T15 分摊后期间关账 → 反做被拒（30004），提示先反关账")
    void reverseRejectedWhenPeriodClosed() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        PriceDiffAllocView v = service.allocate(req(PERIOD));

        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, deleted) "
                + "VALUES (?, 1, ?, 'CLOSED', 0, FALSE)", BIZ_BASE + 901, PERIOD);

        BusinessException e = assertThrows(BusinessException.class, () -> service.reverse(v.getId()));
        assertEquals(30004, e.getCode());
        assertEquals(FinPriceDiffAlloc.STATUS_APPLIED, statusOf(v.getId()), "被拒时状态不能变");
    }

    // ---------------------------------------------------------------- T13/T14 预览与关账检查

    @Test
    @DisplayName("T13 preview 无副作用：不落单、不出凭证、不改余额")
    void previewHasNoSideEffect() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");
        PriceDiffAllocPreview p = service.preview(PERIOD);

        assertEquals(0, new BigDecimal("40").compareTo(p.getAllocAmount()));
        assertNull(p.getExistingAllocId());
        assertEquals(0, allocCount());
        assertEquals(3, voucherCount(), "入库 + 出库 + 价差三张，预览不该多出凭证");
        assertEquals(0, balance(SUBJECT_DIFF).compareTo(new BigDecimal("100")));
    }

    @Test
    @DisplayName("T14 关账检查：1404 有余额未分摊 → WARN 不通过；分摊后 → 通过")
    void closeCheckWarnsUntilAllocated() {
        receiveStock("1000");
        issueStock("400");
        priceDiffDebit("100");

        PeriodCloseCheckItemView before = checkItem();
        assertFalse(before.isPassed(), "1404 有余额未分摊时检查项必须不通过");

        service.allocate(req(PERIOD));

        PeriodCloseCheckItemView after = checkItem();
        assertTrue(after.isPassed(), "分摊后检查项必须通过（余额就是在库部分价差）");
    }

    // ---------------------------------------------------------------- 造数与断言

    /** 采购入库：借 1405 / 贷 2202 —— 提供「可供成本」 */
    private void receiveStock(String amount) {
        post(VoucherBizType.PURCHASE_RECEIVE, IN_PERIOD, SUBJECT_STOCK, SUBJECT_PAYABLE, amount);
    }

    /** 销售出库：借 6401 / 贷 1405 —— 提供「已消耗量」 */
    private void issueStock(String amount) {
        post(VoucherBizType.SALES_DELIVERY, IN_PERIOD, SUBJECT_COST, SUBJECT_STOCK, amount);
    }

    /** 价差超支：借 1404 / 贷 2202 */
    private void priceDiffDebit(String amount) {
        post(VoucherBizType.INVOICE_PRICE_DIFF, IN_PERIOD, SUBJECT_DIFF, SUBJECT_PAYABLE, amount);
    }

    /** 价差节约：借 2202 / 贷 1404 */
    private void priceDiffCredit(String amount) {
        post(VoucherBizType.INVOICE_PRICE_DIFF, IN_PERIOD, SUBJECT_PAYABLE, SUBJECT_DIFF, amount);
    }

    private void post(VoucherBizType type, LocalDate date, String debit, String credit, String amount) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(type.name());
        req.setBizId(BIZ_BASE + (++seq));
        req.setBizNo("T" + seq);
        req.setVoucherDate(date);
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSummary("测试");
        d.setSubjectCode(debit);
        d.setDebitAmount(new BigDecimal(amount));
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSummary("测试");
        c.setSubjectCode(credit);
        c.setCreditAmount(new BigDecimal(amount));
        req.setLines(List.of(d, c));
        financeService.post(req);
    }

    private PriceDiffAllocRequest req(String period) {
        PriceDiffAllocRequest r = new PriceDiffAllocRequest();
        r.setPeriod(period);
        r.setRemark("测试分摊");
        return r;
    }

    /** 某科目截至期末（累计）余额，借正贷负 */
    private BigDecimal balance(String code) {
        return voucherMapper.selectDebitBalanceUntil(code, LocalDate.of(2026, 11, 30));
    }

    private BigDecimal lineAmount(Long voucherId, String code, String side) {
        String col = "D".equals(side) ? "debit_amount" : "credit_amount";
        BigDecimal v = jdbc.queryForObject("SELECT COALESCE(SUM(" + col + "), 0) FROM fin_voucher_line "
                + "WHERE voucher_id = ? AND subject_code = ? AND deleted = FALSE", BigDecimal.class, voucherId, code);
        return v == null ? BigDecimal.ZERO : v;
    }

    private String statusOf(Long id) {
        return jdbc.queryForObject("SELECT status FROM fin_price_diff_alloc WHERE id = ?", String.class, id);
    }

    private int allocCount() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM fin_price_diff_alloc", Integer.class);
        return n == null ? 0 : n;
    }

    private int voucherCount() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM fin_voucher WHERE deleted = FALSE", Integer.class);
        return n == null ? 0 : n;
    }

    private PeriodCloseCheckItemView checkItem() {
        PeriodCloseCheckView view = checklistService.check(PERIOD);
        return view.getItems().stream()
                .filter(i -> "PRICE_DIFF_UNALLOCATED".equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("关账清单里没有 PRICE_DIFF_UNALLOCATED 项"));
    }
}
