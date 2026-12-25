package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.ArapAdjustSource;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.ArapStatementView;
import com.yichen.finance.dto.StatementLineView;
import com.yichen.finance.dto.StatementOpenItemView;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.ArapStatementService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M83 往来对账单（设计见 docs/arap-statement-design.md）。
 *
 * <p>18 例锁死七条口径：</p>
 * <ol>
 *   <li>三段式恒等式 {@code 期末 = 期初 + 增加 − 减少}，且 {@code diff} 恒为 0；</li>
 *   <li>期初/期末是<b>时点值</b>：靠 {@code amount + t 之后发生的冲减} 倒推，不用今天的值；</li>
 *   <li>核销按流水重放，作废单列 REVERSE 行（本期收本期作废净 0、上期收本期作废出借方）；</li>
 *   <li>BIZ 行取<b>原始开单金额</b>，每次冲减另出一行 ADJUST；</li>
 *   <li>「无留痕冲减」（V79 之前的历史数据）只给 {@code approximateAdjust} 提示，不改数字；</li>
 *   <li>与账龄表交叉：{@code openTotal == Σ aging.detail(to).outstanding} 且 {@code endBalance == openTotal}；</li>
 *   <li>截断只影响展示，合计与期末仍按全量算。</li>
 * </ol>
 *
 * <p><b>日期全部相对今天</b>：报表硬校验「截止日不得晚于今天」，写死 2026-12 的用例到月底就会红。</p>
 */
class ArapStatementTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    /** 本期起点：20 天前（窗口要能装下 30 天内的事件，同时留出「上期」空间） */
    private static final LocalDate FROM = TODAY.minusDays(20);
    private static final LocalDate TO = TODAY;
    /** 上期某天 */
    private static final LocalDate LAST_PERIOD = FROM.minusDays(10);

    private static final AtomicLong BIZ_ID = new AtomicLong(980000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(8000L);

    @Autowired private ArapStatementService statementService;
    @Autowired private ArapService arapService;
    @Autowired private AgingService agingService;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    private BaseCustomer customer;
    private BaseSupplier supplier;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        customer = newCustomer("CUST-M83", "河南易宸机械设备有限公司");
        supplier = newSupplier("SUP-M83", "洛阳精工轴承厂");
    }

    // ------------------------------------------------------------ T1 单张本期发生

    @Test
    @DisplayName("T1 单张本期发生、无核销：期初 0、增加 A、期末 A、diff 0、一行 BIZ")
    void singleBizLine() {
        receivable("1000", TODAY.minusDays(5), TODAY.plusDays(20));

        ArapStatementView v = ar();

        assertMoney("0", v.getBeginBalance());
        assertMoney("1000", v.getPeriodIncrease());
        assertMoney("1000", v.getPeriodIncreaseBiz());
        assertMoney("0", v.getPeriodDecrease());
        assertMoney("1000", v.getEndBalance());
        assertDiffZero(v);
        assertEquals(1, v.getLines().size());
        assertEquals(StatementLineView.KIND_BIZ, v.getLines().get(0).getKind());
        assertMoney("1000", v.getLines().get(0).getDebit());
        assertMoney("1000", v.getLines().get(0).getBalance());
        assertEquals(ArapStatementView.SIDE_DEBIT, v.getIncreaseSide());
        assertEquals(customer.getId(), v.getPartner().id());
        assertEquals("河南易宸机械设备有限公司", v.getPartner().name());
    }

    // ------------------------------------------------------------ T2 期初来自上期

    @Test
    @DisplayName("T2 期初来自上期：begin = 上期未结额，且该单不出现在本期明细里")
    void beginFromLastPeriodAndNotRepeated() {
        receivable("2000", LAST_PERIOD, LAST_PERIOD.plusDays(30));

        ArapStatementView v = ar();

        assertMoney("2000", v.getBeginBalance());
        assertMoney("0", v.getPeriodIncrease());
        assertMoney("2000", v.getEndBalance());
        assertDiffZero(v);
        assertTrue(v.getLines().isEmpty(), "期初未结的单不在明细里重列（否则客户以为那是本期的账）");
        assertEquals(1, v.getOpenItems().size());
    }

    // ------------------------------------------------------------ T3 本期核销

    @Test
    @DisplayName("T3 本期核销：减少 S、期末 A−S、SETTLE 行带结算方式")
    void settleLine() {
        FinReceivable ar = receivable("1000", TODAY.minusDays(5), TODAY.plusDays(20));
        settlement("RECEIVE", ar.getId(), "400", TODAY.minusDays(2), FinSettlement.STATUS_NORMAL, null);

        ArapStatementView v = ar();

        assertMoney("1000", v.getPeriodIncrease());
        assertMoney("400", v.getPeriodDecrease());
        assertMoney("400", v.getPeriodDecreaseSettle());
        assertMoney("600", v.getEndBalance());
        assertDiffZero(v);
        assertEquals(2, v.getLines().size());
        StatementLineView settle = line(v, StatementLineView.KIND_SETTLE);
        assertMoney("400", settle.getCredit());
        assertEquals("BANK", settle.getMethod());
        assertMoney("600", settle.getBalance());
    }

    // ------------------------------------------------------------ T4 全额核销

    @Test
    @DisplayName("T4 全额核销后余额 0：单据仍留在本期明细里（客户要能核对付过的钱）")
    void fullySettledStillInLines() {
        FinReceivable ar = receivable("1000", TODAY.minusDays(5), TODAY.plusDays(20));
        settlement("RECEIVE", ar.getId(), "1000", TODAY.minusDays(1), FinSettlement.STATUS_NORMAL, null);

        ArapStatementView v = ar();

        assertMoney("0", v.getEndBalance());
        assertMoney("0", v.getOpenTotal());
        assertDiffZero(v);
        assertEquals(2, v.getLines().size(), "借方发生 + 贷方核销，两行都要在");
        assertTrue(v.getOpenItems().isEmpty());
    }

    // ------------------------------------------------------------ T5 跨期冲减（核心）

    @Test
    @DisplayName("T5 跨期冲减：查 6 月（本期之前）账单，期初与发生额都是原额，diff 0")
    void crossPeriodAdjustKeepsOriginalAmount() {
        // 上期开单 2000，本期退货冲减 500
        FinReceivable ar = receivable("2000", LAST_PERIOD, LAST_PERIOD.plusDays(30));
        reduce(ar, "500", TODAY.minusDays(1), "XT-M83-001");

        ArapStatementView v = ar();

        assertMoney("2000", v.getBeginBalance(), "期初必须倒推回原额：客户退了一次货，历史期初不能跟着变小");
        assertMoney("0", v.getPeriodIncrease(), "上期的发生额不属于本期");
        assertMoney("500", v.getPeriodDecreaseAdjust(), "本期的冲减单列一行");
        assertMoney("1500", v.getEndBalance());
        assertDiffZero(v);
        StatementLineView adjust = line(v, StatementLineView.KIND_ADJUST);
        assertMoney("500", adjust.getCredit());
        assertEquals("XT-M83-001", adjust.getBizNo());
        assertEquals("销售退货", adjust.getBizTypeName());

        // 同一张单查「过去那段期间」（业务发生月）：期初与发生额都是原额，且不出 ADJUST 行
        ArapStatementView past = statementService.statement("RECEIVABLE", customer.getId(),
                LAST_PERIOD.minusDays(10), LAST_PERIOD.plusDays(5));
        assertMoney("0", past.getBeginBalance());
        assertMoney("2000", past.getPeriodIncrease(), "发生额是「当初开了多少钱」，不能被后来的退货改小");
        assertMoney("2000", past.getEndBalance());
        assertDiffZero(past);
        assertTrue(past.getLines().stream()
                .noneMatch(l -> StatementLineView.KIND_ADJUST.equals(l.getKind())));
    }

    // ------------------------------------------------------------ T6 同期冲减

    @Test
    @DisplayName("T6 同期冲减：借方原额、贷方冲减、期末净额，两行都在")
    void samePeriodAdjust() {
        FinReceivable ar = receivable("1000", TODAY.minusDays(6), TODAY.plusDays(20));
        reduce(ar, "300", TODAY.minusDays(4), "XT-M83-002");

        ArapStatementView v = ar();

        assertMoney("1000", v.getPeriodIncreaseBiz());
        assertMoney("300", v.getPeriodDecreaseAdjust());
        assertMoney("700", v.getEndBalance());
        assertDiffZero(v);
        assertEquals(2, v.getLines().size());
        assertMoney("1000", line(v, StatementLineView.KIND_BIZ).getDebit());
        assertMoney("300", line(v, StatementLineView.KIND_ADJUST).getCredit());
    }

    // ------------------------------------------------------------ T7 无留痕冲减

    @Test
    @DisplayName("T7 无留痕冲减（V79 前的历史数据）：diff 仍 0，只给 approximateAdjust 提示")
    void unrecordedAdjustIsHonest() {
        FinReceivable ar = receivable("1000", TODAY.minusDays(6), TODAY.plusDays(20));
        // 模拟老数据：只把 amount 改小、remark 里留字，不写 adjust 流水
        jdbc.update("UPDATE fin_receivable SET amount = 700, remark = ? WHERE id = ?",
                "销售出库生成应收：SD-M83；销售退货 XT-OLD 冲减 300", ar.getId());

        ArapStatementView v = ar();

        assertMoney("700", v.getPeriodIncrease(), "净额口径：少了那行冲减明细，金额不能凭空多出来");
        assertMoney("700", v.getEndBalance());
        assertDiffZero(v);
        assertTrue(v.isApproximateAdjust(), "必须诚实提示「有一笔冲减没留痕」");
        assertEquals(1, v.getLines().size());

        // 同一个客户名下只要有一张无留痕冲减的单，提示就为 true（提示是往来单位粒度的）
        assertTrue(ar().isApproximateAdjust());

        // 换成「有留痕」的干净客户：不该提示
        BaseCustomer clean = newCustomer("CUST-M83-CLEAN", "郑州恒信商贸有限公司");
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(clean.getId());
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-M83-CLEAN");
        req.setAmount(new BigDecimal("500"));
        req.setBizDate(TODAY.minusDays(3));
        req.setDueDate(TODAY.plusDays(20));
        FinReceivable other = arapService.ensureReceivable(req);
        reduce(other, "100", TODAY.minusDays(2), "XT-M83-003");

        ArapStatementView cleanView = statementService.statement("RECEIVABLE", clean.getId(), FROM, TO);
        assertFalse(cleanView.isApproximateAdjust(), "有 adjust 流水的单不触发提示");
        assertMoney("400", cleanView.getEndBalance());
    }

    // ------------------------------------------------------------ T8 本期收本期作废

    @Test
    @DisplayName("T8 本期收、本期作废：SETTLE 与 REVERSE 两行都不出，期末 = 期初")
    void samePeriodSettleAndReverseCancelOut() {
        FinReceivable ar = receivable("1000", LAST_PERIOD, LAST_PERIOD.plusDays(30));
        settlement("RECEIVE", ar.getId(), "400", TODAY.minusDays(5),
                FinSettlement.STATUS_REVERSED, TODAY.minusDays(2));

        ArapStatementView v = ar();

        assertTrue(v.getLines().isEmpty(), "本期收又本期作废，净影响为 0，一行都不该出");
        assertMoney("1000", v.getBeginBalance());
        assertMoney("1000", v.getEndBalance());
        assertDiffZero(v);
    }

    // ------------------------------------------------------------ T9 上期收本期作废

    @Test
    @DisplayName("T9 上期收、本期作废：只出 REVERSE 借方，把上期扣掉的加回来")
    void reversedPreviousSettleAddsBack() {
        FinReceivable ar = receivable("1000", LAST_PERIOD.minusDays(10), LAST_PERIOD.plusDays(30));
        settlement("RECEIVE", ar.getId(), "400", LAST_PERIOD, FinSettlement.STATUS_REVERSED, TODAY.minusDays(3));

        ArapStatementView v = ar();

        assertMoney("600", v.getBeginBalance(), "上期已收到 400，期初就该是 600");
        assertMoney("400", v.getPeriodIncreaseReverse());
        assertEquals(1, v.getLines().size());
        StatementLineView reverse = v.getLines().get(0);
        assertEquals(StatementLineView.KIND_REVERSE, reverse.getKind());
        assertMoney("400", reverse.getDebit());
        assertMoney("1000", v.getEndBalance());
        assertDiffZero(v);
    }

    // ------------------------------------------------------------ T10 应付镜像

    @Test
    @DisplayName("T10 应付镜像：增加在贷方、付款核销在借方、作废回加在贷方")
    void payableMirror() {
        FinPayable ap = payable("1000", TODAY.minusDays(10), TODAY.plusDays(30));
        FinPayable ap2 = payable("800", LAST_PERIOD.minusDays(5), LAST_PERIOD.plusDays(30));
        settlement("PAY", ap.getId(), "200", TODAY.minusDays(3), FinSettlement.STATUS_NORMAL, null);
        settlement("PAY", ap2.getId(), "300", LAST_PERIOD.minusDays(2),
                FinSettlement.STATUS_REVERSED, TODAY.minusDays(4));

        ArapStatementView v = ap();

        assertEquals(ArapStatementView.SIDE_CREDIT, v.getIncreaseSide());
        // 期初 = 上期应付 800 − 已付 300 = 500（本期那张单还没发生）
        assertMoney("500", v.getBeginBalance());
        assertMoney("1000", v.getPeriodIncreaseBiz());
        assertMoney("200", v.getPeriodDecreaseSettle());
        assertMoney("300", v.getPeriodIncreaseReverse());
        // 500 + 1000 + 300 - 200 = 1600
        assertMoney("1600", v.getEndBalance());
        assertDiffZero(v);
        assertMoney("1000", line(v, StatementLineView.KIND_BIZ).getCredit());
        assertMoney("200", line(v, StatementLineView.KIND_SETTLE).getDebit());
        assertMoney("300", line(v, StatementLineView.KIND_REVERSE).getCredit());
    }

    // ------------------------------------------------------------ T11 未结清单

    @Test
    @DisplayName("T11 期末未结清单：两张未结单各占一行，openTotal = Σ 未结，逾期天数正确")
    void openItemsAndOverdue() {
        receivable("1000", TODAY.minusDays(15), TODAY.minusDays(5));  // 逾期 5 天
        receivable("600", TODAY.minusDays(10), TODAY.plusDays(10));   // 未逾期

        ArapStatementView v = ar();

        assertEquals(2, v.getOpenItems().size());
        assertMoney("1600", v.getOpenTotal());
        assertMoney("1600", v.getEndBalance());
        assertMoney("1000", v.getOverdueAmount());
        assertEquals(1, v.getOverdueCount());
        assertEquals(5, v.getOldestOverdueDays());

        StatementOpenItemView overdue = v.getOpenItems().stream()
                .filter(i -> i.getOverdueDays() > 0).findFirst().orElseThrow();
        assertMoney("1000", overdue.getOutstanding());
        assertEquals("0-30", overdue.getBucket());
        assertNotNull(overdue.getBizTypeName());
    }

    // ------------------------------------------------------------ T12 与账龄表交叉

    @Test
    @DisplayName("T12 交叉护栏：openTotal == Σ 账龄表 detail(to).outstanding，且 endBalance == openTotal")
    void crossCheckWithAging() {
        FinReceivable a = receivable("1000", TODAY.minusDays(18), TODAY.minusDays(8));
        receivable("700", LAST_PERIOD, LAST_PERIOD.plusDays(15));
        FinReceivable c = receivable("900", TODAY.minusDays(3), TODAY.plusDays(30));
        settlement("RECEIVE", a.getId(), "300", TODAY.minusDays(4), FinSettlement.STATUS_NORMAL, null);
        reduce(c, "100", TODAY.minusDays(1), "XT-M83-004");

        ArapStatementView v = ar();
        List<AgingDetailRow> aging = agingService.detail("RECEIVABLE", customer.getId(), TO, "BIZ_DATE");
        BigDecimal agingTotal = aging.stream().map(AgingDetailRow::getOutstanding)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertEquals(0, agingTotal.compareTo(v.getOpenTotal()),
                "对账单的期末未结合计必须等于账龄表的未结合计（两条独立路径互相抓漏）");
        assertEquals(0, v.getEndBalance().compareTo(v.getOpenTotal()), "余额就是未结之和");
        assertDiffZero(v);
        assertEquals(aging.size(), v.getOpenItems().size());
    }

    // ------------------------------------------------------------ T13 分档边界

    @Test
    @DisplayName("T13 分档边界含上界：30/31/90/91 天落 0-30 / 31-60 / 61-90 / 90+")
    void bucketBoundaries() {
        receivable("100", TODAY.minusDays(30), TODAY.plusDays(5));   // 0-30
        receivable("200", TODAY.minusDays(31), TODAY.plusDays(5));   // 31-60
        receivable("300", TODAY.minusDays(90), TODAY.plusDays(5));   // 61-90（90 天）
        receivable("400", TODAY.minusDays(91), TODAY.plusDays(5));   // 90+

        ArapStatementView v = ar();
        Map<String, BigDecimal> byBucket = new java.util.HashMap<>();
        for (StatementOpenItemView i : v.getOpenItems()) {
            byBucket.merge(i.getBucket(), i.getOutstanding(), BigDecimal::add);
        }

        assertMoney("100", byBucket.get("0-30"));
        assertMoney("200", byBucket.get("31-60"));
        assertMoney("300", byBucket.get("61-90"));
        assertMoney("400", byBucket.get("90+"));
        assertEquals("90+", v.getMaxBucket(), "金额最大的档是 90+");
        assertMoney("1000", v.getOpenTotal());
    }

    // ------------------------------------------------------------ T14 期间校验

    @Test
    @DisplayName("T14 期间校验：缺 from/to、from>to、to>今天、跨度 367 天 全部 10001")
    void periodValidation() {
        Long id = customer.getId();
        assertCode(ErrorCode.PARAM_ERROR, () -> statementService.statement("RECEIVABLE", id, null, TO));
        assertCode(ErrorCode.PARAM_ERROR, () -> statementService.statement("RECEIVABLE", id, FROM, null));
        assertCode(ErrorCode.PARAM_ERROR,
                () -> statementService.statement("RECEIVABLE", id, TODAY, TODAY.minusDays(1)));
        assertCode(ErrorCode.PARAM_ERROR,
                () -> statementService.statement("RECEIVABLE", id, TODAY.minusDays(1), TODAY.plusDays(1)));
        assertCode(ErrorCode.PARAM_ERROR,
                () -> statementService.statement("RECEIVABLE", id, TODAY.minusDays(367), TODAY));
    }

    // ------------------------------------------------------------ T15 类型与单位校验

    @Test
    @DisplayName("T15 类型与单位校验：非法 type / 缺 partnerId 是 10001，不存在的单位是 10004")
    void typeAndPartnerValidation() {
        assertCode(ErrorCode.PARAM_ERROR,
                () -> statementService.statement("XXX", customer.getId(), FROM, TO));
        assertCode(ErrorCode.PARAM_ERROR,
                () -> statementService.statement("RECEIVABLE", null, FROM, TO));
        assertCode(ErrorCode.NOT_FOUND,
                () -> statementService.statement("RECEIVABLE", 123456789L, FROM, TO));
        // 供应商不能当客户查
        assertCode(ErrorCode.NOT_FOUND,
                () -> statementService.statement("RECEIVABLE", supplier.getId(), FROM, TO));
    }

    // ------------------------------------------------------------ T16 软删单据

    @Test
    @DisplayName("T16 单据被逻辑删除后：它的发生与核销一并不出现，diff 仍为 0")
    void softDeletedDocDisappearsCompletely() {
        FinReceivable keep = receivable("1000", TODAY.minusDays(8), TODAY.plusDays(20));
        FinReceivable gone = receivable("500", TODAY.minusDays(6), TODAY.plusDays(20));
        settlement("RECEIVE", keep.getId(), "200", TODAY.minusDays(3), FinSettlement.STATUS_NORMAL, null);
        settlement("RECEIVE", gone.getId(), "500", TODAY.minusDays(2), FinSettlement.STATUS_NORMAL, null);

        jdbc.update("UPDATE fin_receivable SET deleted = TRUE WHERE id = ?", gone.getId());

        ArapStatementView v = ar();

        assertMoney("800", v.getEndBalance(), "只剩 1000 − 200");
        assertMoney("200", v.getPeriodDecreaseSettle());
        assertDiffZero(v);
        assertEquals(2, v.getLines().size());
    }

    // ------------------------------------------------------------ T17 排序与滚动余额

    @Test
    @DisplayName("T17 同日四类事件按 BIZ→ADJUST→SETTLE→REVERSE 排列，滚动余额逐行累加、末行 = 期末")
    void sameDayOrderAndRollingBalance() {
        // 上期单：本期作废那笔上期核销
        FinReceivable old = receivable("2000", LAST_PERIOD.minusDays(5), LAST_PERIOD.plusDays(30));
        settlement("RECEIVE", old.getId(), "500", LAST_PERIOD,
                FinSettlement.STATUS_REVERSED, FROM);
        // 本期单：同一业务日内发生、冲减、收款
        FinReceivable today = receivable("1000", FROM, FROM.plusDays(30));
        reduce(today, "300", FROM, "XT-M83-005");
        settlement("RECEIVE", today.getId(), "200", FROM, FinSettlement.STATUS_NORMAL, null);

        ArapStatementView v = ar();

        List<String> kinds = v.getLines().stream().map(StatementLineView::getKind).toList();
        assertEquals(List.of(StatementLineView.KIND_BIZ, StatementLineView.KIND_ADJUST,
                StatementLineView.KIND_SETTLE, StatementLineView.KIND_REVERSE), kinds);

        // 期初 = 2000 − 500 = 1500；本期 +1000 −300 −200 +500 = 2500
        assertMoney("1500", v.getBeginBalance());
        assertMoney("2500", v.getEndBalance());
        List<StatementLineView> lines = v.getLines();
        assertMoney("2500", lines.get(lines.size() - 1).getBalance(), "末行余额必须等于期末余额");
        // 逐行滚动：1500 →(BIZ 1000) 2500 →(ADJUST 300) 2200 →(SETTLE 200) 2000 →(REVERSE 500) 2500
        assertMoney("2500", lines.get(0).getBalance());
        assertMoney("2200", lines.get(1).getBalance());
        assertMoney("2000", lines.get(2).getBalance());
        assertMoney("2500", lines.get(3).getBalance());
        assertDiffZero(v);
    }

    // ------------------------------------------------------------ T18 上限截断

    @Test
    @DisplayName("T18 明细超 3000 行：truncated = true，但期末与合计仍按全量算，diff 仍为 0")
    void truncationKeepsTotalsFull() {
        int rows = ArapStatementService.LINE_LIMIT + 1;
        // 一条 SQL 造 N 行：逐行 insert 会让这个用例跑几十秒
        jdbc.update("""
                INSERT INTO fin_receivable (id, tenant_id, doc_no, customer_id, biz_type, biz_id, biz_no,
                    amount, settled_amount, invoiced_amount, due_date, biz_date, status, version,
                    created_time, updated_time, deleted)
                SELECT 700000 + g, 1, 'YS-T18-' || g, ?, 'SALES_DELIVERY', 700000 + g, 'SD-T18-' || g,
                       10, 0, 0, ?, ?, 'OPEN', 0, now(), now(), FALSE
                FROM generate_series(1, ?) g
                """, customer.getId(), TODAY.plusDays(10), TODAY.minusDays(3), rows);

        ArapStatementView v = ar();

        assertTrue(v.isTruncated(), "超过上限必须显式标记");
        assertEquals(ArapStatementService.LINE_LIMIT, v.getLines().size());
        assertMoney(String.valueOf(rows * 10), v.getEndBalance());
        assertMoney(String.valueOf(rows * 10), v.getOpenTotal());
        assertDiffZero(v);
    }

    // ------------------------------------------------------------ 附加：往来单位搜索

    @Test
    @DisplayName("T19 往来单位远程搜索：按编码/名称模糊，≤50 条，空关键字返回空")
    void partnerSearch() {
        assertTrue(statementService.partners("RECEIVABLE", null).isEmpty());
        assertTrue(statementService.partners("RECEIVABLE", "  ").isEmpty());

        List<PartnerRef> byCode = statementService.partners("RECEIVABLE", "CUST-M83");
        assertEquals(1, byCode.size());
        assertEquals(customer.getId(), byCode.get(0).id());

        List<PartnerRef> byName = statementService.partners("RECEIVABLE", "易宸机械");
        assertEquals(1, byName.size());

        assertTrue(statementService.partners("PAYABLE", "CUST-M83").isEmpty(), "类型隔离：客户不能出现在供应商下拉里");
        assertEquals(1, statementService.partners("PAYABLE", "精工轴承").size());
    }

    // ------------------------------------------------------------------ 辅助

    private ArapStatementView ar() {
        return statementService.statement("RECEIVABLE", customer.getId(), FROM, TO);
    }

    private ArapStatementView ap() {
        return statementService.statement("PAYABLE", supplier.getId(), FROM, TO);
    }

    private FinReceivable receivable(String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customer.getId());
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-M83-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensureReceivable(req);
    }

    private FinPayable payable(String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(supplier.getId());
        req.setBizType("PURCHASE_RECEIVE");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("PR-M83-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensurePayable(req);
    }

    /** 走真实入口冲减（会写 fin_arap_adjust），而不是直接改 amount */
    private void reduce(FinReceivable ar, String amount, LocalDate bizDate, String returnDocNo) {
        arapService.reduceReceivable(ar.getBizType(), ar.getBizId(), new BigDecimal(amount),
                "销售退货 " + returnDocNo + " 冲减 " + amount,
                new ArapAdjustSource("SALES_RETURN", BIZ_ID.incrementAndGet(), returnDocNo, bizDate));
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
        s.setDocNo("SJ-M83-" + DOC_SEQ.incrementAndGet());
        settlementMapper.insert(s);
        return s;
    }

    private BaseCustomer newCustomer(String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setCode(code);
        c.setName(name);
        c.setContact("张三");
        c.setPhone("13800000000");
        c.setEmail("zhangsan@example.com");
        c.setAddress("河南省洛阳市涧西区南昌路 1 号");
        c.setCreditDays(30);
        customerMapper.insert(c);
        return c;
    }

    private BaseSupplier newSupplier(String code, String name) {
        BaseSupplier s = new BaseSupplier();
        s.setCode(code);
        s.setName(name);
        s.setContact("李四");
        s.setCreditDays(45);
        supplierMapper.insert(s);
        return s;
    }

    private static StatementLineView line(ArapStatementView v, String kind) {
        return v.getLines().stream().filter(l -> kind.equals(l.getKind())).findFirst()
                .orElseThrow(() -> new AssertionError("没有 " + kind + " 行，实际：" + v.getLines().stream()
                        .map(StatementLineView::getKind).toList()));
    }

    private static void assertDiffZero(ArapStatementView v) {
        assertEquals(0, v.getDiff().signum(),
                "diff 必须为 0（期初 + 本期四类事件 ≠ 时点重放的期末，说明有一类调整没留痕或在期外发生）");
    }

    /** BigDecimal 断言必须用 compareTo：4 位小数与 2 位小数用 equals 永远不等（坑 148 同源） */
    private static void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, "");
    }

    private static void assertMoney(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, "金额为 null：" + message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + " 实际 " + actual.toPlainString() + " " + message);
    }

    private static void assertCode(ErrorCode code, Runnable action) {
        BusinessException e = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), e.getCode(), "错误码不符：" + e.getMessage());
    }
}
