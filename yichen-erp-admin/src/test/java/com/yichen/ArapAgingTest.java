package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingPartnerRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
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
 * M50 应收应付账龄表（设计见 docs/ar-ap-aging-design.md）。
 *
 * <p>锁死四条最容易改坏的口径：
 * <ol>
 *   <li>分档边界含上界（30/60/90），四档之和 = 未结合计；</li>
 *   <li>已核销金额靠核销流水在 asOf 时点<b>重放</b>，不是读 {@code settled_amount}；</li>
 *   <li>「作废发生在 asOf 之后」的历史时点必须算已收到；</li>
 *   <li>合计只算筛选后的行。</li>
 * </ol>
 */
class ArapAgingTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(9000L);

    @Autowired private AgingService agingService;
    @Autowired private ArapService arapService;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private BaseCustomerMapper customerMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 单张未结落档

    @Test
    @DisplayName("1 未结应收按业务日期落 0-30 档，未逾期时 overdueAmount=0")
    void singleOpenLineFallsIntoFirstBucket() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(10), TODAY.plusDays(20));

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);

        AgingPartnerRow row = rowOf(s, 1L);
        assertMoney("1000", row.getBucket0To30());
        assertMoney("0", row.getBucket31To60());
        assertMoney("1000", row.getOutstanding());
        assertMoney("0", row.getOverdueAmount());
        assertEquals(0, row.getMaxOverdueDays(), "未逾期时最长逾期天数是 0 不是 null");
        assertEquals(1, row.getOpenCount());
        assertEquals(1, s.getTotal().getPartnerCount());
        assertMoney("1000", s.getTotal().getOutstanding());
        assertNotNull(ar.getId());
    }

    // ------------------------------------------------------------ 2 四档边界

    @Test
    @DisplayName("2 分档边界含上界：30/31、60/61、90/91 各落对档，四档之和 = 未结合计")
    void bucketBoundariesAreInclusive() {
        receivable(1L, "100", TODAY.minusDays(30), TODAY.minusDays(30)); // 0-30
        receivable(1L, "100", TODAY.minusDays(31), TODAY.minusDays(31)); // 31-60
        receivable(1L, "100", TODAY.minusDays(60), TODAY.minusDays(60)); // 31-60
        receivable(1L, "100", TODAY.minusDays(61), TODAY.minusDays(61)); // 61-90
        receivable(1L, "100", TODAY.minusDays(90), TODAY.minusDays(90)); // 61-90
        receivable(1L, "100", TODAY.minusDays(91), TODAY.minusDays(91)); // 90+

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        AgingPartnerRow row = rowOf(s, 1L);

        assertMoney("100", row.getBucket0To30());
        assertMoney("200", row.getBucket31To60());
        assertMoney("200", row.getBucket61To90());
        assertMoney("100", row.getBucketOver90());
        assertMoney("600", row.getOutstanding());
        assertEquals(6, row.getOpenCount());
        // 四档之和 必须等于 未结合计
        BigDecimal sum = row.getBucket0To30().add(row.getBucket31To60())
                .add(row.getBucket61To90()).add(row.getBucketOver90());
        assertEquals(0, sum.compareTo(row.getOutstanding()), "四档之和必须等于未结合计");
    }

    // ------------------------------------------------------------ 3 部分核销

    @Test
    @DisplayName("3 部分核销：未结 = 金额 − 已核销，仍占一行并按账龄落档")
    void partialSettlementReducesOutstanding() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(10), TODAY.plusDays(20));
        settlement("RECEIVE", ar.getId(), "400", TODAY.minusDays(5), FinSettlement.STATUS_NORMAL, null);

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        AgingPartnerRow row = rowOf(s, 1L);
        assertMoney("600", row.getOutstanding());
        assertMoney("600", row.getBucket0To30());
        assertEquals(1, row.getOpenCount());

        List<AgingDetailRow> lines = agingService.detail("RECEIVABLE", 1L, TODAY, "BIZ_DATE");
        assertEquals(1, lines.size());
        assertMoney("1000", lines.get(0).getAmount());
        assertMoney("400", lines.get(0).getSettledAmount());
        assertMoney("600", lines.get(0).getOutstanding());
    }

    // ------------------------------------------------------------ 4 全额核销

    @Test
    @DisplayName("4 全额核销后汇总是空、明细也是空（不占一行）")
    void fullySettledDisappears() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(10), TODAY.plusDays(20));
        settlement("RECEIVE", ar.getId(), "1000", TODAY.minusDays(3), FinSettlement.STATUS_NORMAL, null);

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertTrue(s.getRows().isEmpty(), "全额核销的单不该出现在账龄表里");
        assertEquals(0, s.getTotal().getPartnerCount());
        assertMoney("0", s.getTotal().getOutstanding());
        assertTrue(agingService.detail("RECEIVABLE", 1L, TODAY, "BIZ_DATE").isEmpty());
    }

    // ------------------------------------------------------------ 5 核销发生在 asOf 之后

    @Test
    @DisplayName("5 核销日期晚于 asOf：历史时点该单仍是全额未结")
    void settlementAfterAsOfNotCounted() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(40), TODAY.minusDays(10));
        settlement("RECEIVE", ar.getId(), "500", TODAY.minusDays(2), FinSettlement.STATUS_NORMAL, null);

        AgingSummary past = summary("RECEIVABLE", TODAY.minusDays(10), "BIZ_DATE", null, null, null, null);
        assertMoney("1000", rowOf(past, 1L).getOutstanding());

        AgingSummary now = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertMoney("500", rowOf(now, 1L).getOutstanding());
    }

    // ------------------------------------------------------------ 6 作废晚于 asOf

    @Test
    @DisplayName("6 核销在 asOf 之后才作废：历史时点必须算已收到（口径③的核心）")
    void reversalAfterAsOfStillCountsAsSettled() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(60), TODAY.minusDays(30));
        settlement("RECEIVE", ar.getId(), "500", TODAY.minusDays(50),
                FinSettlement.STATUS_REVERSED, TODAY);

        // asOf = 10 天前：那时还没作废 → 算已收
        AgingSummary past = summary("RECEIVABLE", TODAY.minusDays(10), "BIZ_DATE", null, null, null, null);
        assertMoney("500", rowOf(past, 1L).getOutstanding());

        // 今天：已作废 → 不算
        AgingSummary now = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertMoney("1000", rowOf(now, 1L).getOutstanding());
    }

    // ------------------------------------------------------------ 7 作废早于 asOf

    @Test
    @DisplayName("7 作废日期早于 asOf：历史时点就不算已收到")
    void reversalBeforeAsOfIgnored() {
        FinReceivable ar = receivable(1L, "1000", TODAY.minusDays(60), TODAY.minusDays(30));
        settlement("RECEIVE", ar.getId(), "500", TODAY.minusDays(50),
                FinSettlement.STATUS_REVERSED, TODAY.minusDays(20));

        AgingSummary past = summary("RECEIVABLE", TODAY.minusDays(10), "BIZ_DATE", null, null, null, null);
        assertMoney("1000", rowOf(past, 1L).getOutstanding());
    }

    // ------------------------------------------------------------ 8 基准日切换

    @Test
    @DisplayName("8 basis=DUE_DATE 换档：同一单据从 90+ 落到 0-30")
    void dueDateBasisShiftsBucket() {
        receivable(1L, "1000", TODAY.minusDays(100), TODAY.minusDays(5));

        AgingPartnerRow byBiz = rowOf(summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null), 1L);
        AgingPartnerRow byDue = rowOf(summary("RECEIVABLE", TODAY, "DUE_DATE", null, null, null, null), 1L);

        assertMoney("1000", byBiz.getBucketOver90());
        assertMoney("1000", byDue.getBucket0To30());
        // 逾期天数与基准无关
        assertEquals(5, byBiz.getMaxOverdueDays());
        assertEquals(5, byDue.getMaxOverdueDays());
    }

    // ------------------------------------------------------------ 9 逾期列

    @Test
    @DisplayName("9 逾期金额只算已过期部分，最长逾期取最大值；明细按业务日期升序")
    void overdueAmountAndMaxDays() {
        receivable(1L, "8000", TODAY.minusDays(200), TODAY.minusDays(186));
        receivable(1L, "2000", TODAY.minusDays(10), TODAY.plusDays(20));

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        AgingPartnerRow row = rowOf(s, 1L);
        assertMoney("10000", row.getOutstanding());
        assertMoney("8000", row.getOverdueAmount());
        assertEquals(186, row.getMaxOverdueDays());

        List<AgingDetailRow> lines = agingService.detail("RECEIVABLE", 1L, TODAY, "BIZ_DATE");
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).getBizDate().isBefore(lines.get(1).getBizDate()), "最老的在前");
        assertEquals(186, lines.get(0).getOverdueDays());
        assertEquals(0, lines.get(1).getOverdueDays());
    }

    // ------------------------------------------------------------ 10 截止日守卫

    @Test
    @DisplayName("10 截止日晚于今天直接 10001")
    void asOfInFutureRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> agingService.summary("RECEIVABLE", TODAY.plusDays(1), "BIZ_DATE", null, null, null, null));
        assertTrue(ex.getMessage().contains("截止日不能晚于今天"), "实际：" + ex.getMessage());
    }

    // ------------------------------------------------------------ 11 过滤与合计

    @Test
    @DisplayName("11 keyword / minOutstanding / onlyOverdue 过滤后，合计同步缩小（口径⑧）")
    void filtersShrinkTotal() {
        BaseCustomer a = customer("AGING-CUST-A", "账龄客户甲");
        BaseCustomer b = customer("AGING-CUST-B", "账龄客户乙");
        receivable(a.getId(), "5000", TODAY.minusDays(40), TODAY.minusDays(10)); // 逾期
        receivable(b.getId(), "500", TODAY.minusDays(5), TODAY.plusDays(25));    // 未逾期

        // 无过滤：两家合计 5500
        AgingSummary all = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertEquals(2, all.getTotal().getPartnerCount());
        assertMoney("5500", all.getTotal().getOutstanding());

        // keyword：只留甲
        AgingSummary byKeyword = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, "甲", null, null);
        assertEquals(1, byKeyword.getTotal().getPartnerCount());
        assertEquals(a.getId(), byKeyword.getRows().get(0).getPartnerId());
        assertEquals("账龄客户甲", byKeyword.getRows().get(0).getPartnerName());
        assertMoney("5000", byKeyword.getTotal().getOutstanding());

        // 金额下限：只留 5000
        AgingSummary byAmount = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, new BigDecimal("1000"), null);
        assertEquals(1, byAmount.getTotal().getPartnerCount());
        assertMoney("5000", byAmount.getTotal().getOutstanding());

        // 只看逾期：只留甲
        AgingSummary byOverdue = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, true);
        assertEquals(1, byOverdue.getTotal().getPartnerCount());
        assertMoney("5000", byOverdue.getTotal().getOverdueAmount());

        // keyword 命中不到任何单位：空表，不报错
        AgingSummary none = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, "不存在的客户XYZ", null, null);
        assertEquals(0, none.getTotal().getPartnerCount());
    }

    // ------------------------------------------------------------ 12 应付同构

    @Test
    @DisplayName("12 应付侧同构：90+ 与 0-30 各一行，且应收侧查不到")
    void payableSideSameRules() {
        payable(7L, "3000", TODAY.minusDays(120), TODAY.minusDays(90));
        payable(7L, "700", TODAY.minusDays(3), TODAY.plusDays(27));

        AgingSummary s = summary("PAYABLE", TODAY, "BIZ_DATE", null, null, null, null);
        AgingPartnerRow row = rowOf(s, 7L);
        assertMoney("3000", row.getBucketOver90());
        assertMoney("700", row.getBucket0To30());
        assertMoney("3700", row.getOutstanding());
        assertMoney("3000", row.getOverdueAmount());
        assertEquals(90, row.getMaxOverdueDays());

        AgingSummary receivableSide = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertTrue(receivableSide.getRows().isEmpty(), "应付数据不该出现在应收账龄里");
    }

    // ------------------------------------------------------------ 13 未结为 0 的零金额行

    @Test
    @DisplayName("13 已核销金额 > 金额（数据异常）时未结为负，不进账龄表")
    void overSettledLineExcluded() {
        FinReceivable ar = receivable(1L, "100", TODAY.minusDays(10), TODAY.plusDays(20));
        settlement("RECEIVE", ar.getId(), "150", TODAY.minusDays(2), FinSettlement.STATUS_NORMAL, null);

        AgingSummary s = summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertTrue(s.getRows().isEmpty(), "未结 ≤ 0 的单不占一行");
    }

    // ------------------------------------------------------------------ 辅助

    private AgingSummary summary(String type, LocalDate asOf, String basis, Long partnerId,
                                 String keyword, BigDecimal minOutstanding, Boolean onlyOverdue) {
        return agingService.summary(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue);
    }

    private FinReceivable receivable(Long customerId, String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-AGING-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensureReceivable(req);
    }

    private FinPayable payable(Long supplierId, String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(supplierId);
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("PR-AGING-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensurePayable(req);
    }

    /** 直接插核销流水：不走 settle（不记账），才能精确控制 settle_date / 作废日期 */
    private FinSettlement settlement(String type, Long targetId, String amount, LocalDate settleDate,
                                    String status, LocalDate reversedDate) {
        FinSettlement s = new FinSettlement();
        s.setSettleType(type);
        s.setTargetId(targetId);
        s.setAmount(new BigDecimal(amount));
        s.setSettleDate(settleDate);
        s.setMethod("BANK");
        s.setStatus(status);
        s.setReversedDate(reversedDate);
        s.setDocNo("SJ-AGING-" + DOC_SEQ.incrementAndGet());
        settlementMapper.insert(s);
        return s;
    }

    private BaseCustomer customer(String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setCode(code);
        c.setName(name);
        customerMapper.insert(c);
        return c;
    }

    private AgingPartnerRow rowOf(AgingSummary s, Long partnerId) {
        return s.getRows().stream().filter(r -> partnerId.equals(r.getPartnerId())).findFirst()
                .orElseThrow(() -> new AssertionError("账龄表里没有往来单位 " + partnerId));
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
