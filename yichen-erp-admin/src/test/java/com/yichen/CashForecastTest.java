package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.CashForecastBucket;
import com.yichen.finance.dto.CashForecastItem;
import com.yichen.finance.dto.CashForecastView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.CashForecastService;
import com.yichen.finance.service.FinanceService;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M143 资金计划（未来现金头寸预测）。
 *
 * <p>口径见 {@code docs/cash-forecast-design.md}：未结应收/应付 + 未动作票据按<b>到期日</b>排进七个时间桶，
 * 起点余额取总账现金科目，逐桶累计为负即缺口。
 *
 * <p>三条纪律各有专门用例锁住：已结清/已动作的不能进（否则与起点余额双算）、无到期日单列不排期、
 * 拒付票据不能与新生成的应收/应付双算。
 */
class CashForecastTest extends PostgresIntegrationTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 12, 31);
    private static final String SUBJECT_BANK = "1002";
    private static final String SUBJECT_INCOME = "6001";
    private static final AtomicLong BIZ_ID = new AtomicLong(914300L);

    @Autowired private CashForecastService service;
    @Autowired private FinanceService financeService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    private BaseCustomer customer;
    private BaseSupplier supplier;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        customer = newCustomer();
        supplier = newSupplier();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ T1 分档边界

    @Test
    @DisplayName("T1 到期日分档含上界：0/7→0~7，8/14→8~14，15/30→15~30，31/60，61/90，91→90+，昨天→逾期")
    void bucketBoundaries() {
        ap("100", AS_OF);                 // 0 天 → 0~7
        ap("100", AS_OF.plusDays(7));     // 7 → 0~7
        ap("100", AS_OF.plusDays(8));     // 8 → 8~14
        ap("100", AS_OF.plusDays(14));    // 14 → 8~14
        ap("100", AS_OF.plusDays(15));    // 15 → 15~30
        ap("100", AS_OF.plusDays(30));    // 30 → 15~30
        ap("100", AS_OF.plusDays(31));    // 31 → 31~60
        ap("100", AS_OF.plusDays(60));    // 60 → 31~60
        ap("100", AS_OF.plusDays(61));    // 61 → 61~90
        ap("100", AS_OF.plusDays(90));    // 90 → 61~90
        ap("100", AS_OF.plusDays(91));    // 91 → 90+
        ap("100", AS_OF.minusDays(1));    // 昨天 → 逾期

        CashForecastView v = service.forecast(AS_OF, null, 3650); // 明细范围放开，否则 +91 天的行被略过

        assertMoney("200", bucket(v, CashForecastService.BUCKET_D0_7).getOutflow());
        assertMoney("200", bucket(v, CashForecastService.BUCKET_D8_14).getOutflow());
        assertMoney("200", bucket(v, CashForecastService.BUCKET_D15_30).getOutflow());
        assertMoney("200", bucket(v, CashForecastService.BUCKET_D31_60).getOutflow());
        assertMoney("200", bucket(v, CashForecastService.BUCKET_D61_90).getOutflow());
        assertMoney("100", bucket(v, CashForecastService.BUCKET_D90P).getOutflow());
        assertMoney("100", bucket(v, CashForecastService.BUCKET_OVERDUE).getOutflow());
        // 逐笔明细的桶键也必须一致（页面按明细展开时不能与桶表打架）
        assertEquals(12, v.getItems().size());
        assertMoney("1200", v.getOutflowTotal());
    }

    // ------------------------------------------------------------ T2 起点余额

    @Test
    @DisplayName("T2 起点余额 = 现金科目（is_cash）余额之和，只列非零科目；非现金科目不进")
    void openingCashFromCashSubjects() {
        voucher("借 1002 5000 / 贷 6001 5000");
        voucher("借 1122 3000 / 贷 6001 3000"); // 应收账款不是现金，不进起点

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("5000", v.getOpeningCash());
        assertEquals(1, v.getAccounts().size());
        assertEquals(SUBJECT_BANK, v.getAccounts().get(0).getCode());
        assertMoney("5000", v.getAccounts().get(0).getBalance());
        assertMoney("5000", v.getPositionEnd());
    }

    // ------------------------------------------------------------ T3 只算未结金额

    @Test
    @DisplayName("T3 应收按 amount − settled_amount 计入：PARTIAL 只算差额，OPEN 全额")
    void outstandingOnlyPartialIncluded() {
        ar("1000", "0", AS_OF.plusDays(3), "OPEN");
        ar("1000", "400", AS_OF.plusDays(3), "PARTIAL");

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("1600", v.getInflowTotal());
        assertEquals(2, bucket(v, CashForecastService.BUCKET_D0_7).getCountIn());
    }

    // ------------------------------------------------------------ T4 已结清排除

    @Test
    @DisplayName("T4 SETTLED 的不计流入（钱已在起点余额里，再算一次就是双算）")
    void settledExcluded() {
        ar("1000", "1000", AS_OF.plusDays(3), "SETTLED");
        ar("500", "0", AS_OF.plusDays(3), "OPEN");

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("500", v.getInflowTotal());
        assertEquals(1, v.getItems().size());
    }

    // ------------------------------------------------------------ T5 应收票据只认 RECEIVED

    @Test
    @DisplayName("T5 应收票据只有 RECEIVED 进流入：已收/已贴现/已背书/拒付都不进")
    void onlyReceivedBillInflows() {
        billR("100", AS_OF.plusDays(10), "RECEIVED");
        billR("1000", AS_OF.plusDays(10), "COLLECTED");
        billR("300", AS_OF.plusDays(10), "DISCOUNTED");
        billR("200", AS_OF.plusDays(10), "ENDORSED");
        billR("88", AS_OF.plusDays(40), "DISHONORED");

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("100", v.getInflowTotal());
        assertEquals(1, v.getItems().size());
        assertEquals(CashForecastService.TYPE_BR, v.getItems().get(0).getType());
        // 票据自带的往来单位名称直接展示（不回填、不显示 id）
        assertEquals(customer.getName(), v.getItems().get(0).getPartyName());
    }

    // ------------------------------------------------------------ T6 应付票据只认 ISSUED

    @Test
    @DisplayName("T6 应付票据只有 ISSUED 进流出：PAID 已在余额里、DISHONORED 已转应付")
    void onlyIssuedBillOutflows() {
        billP("208", AS_OF.plusDays(20), "ISSUED");
        billP("12.8", AS_OF.plusDays(20), "PAID");

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("208", v.getOutflowTotal());
        assertEquals(1, v.getItems().size());
        assertEquals(CashForecastService.TYPE_BP, v.getItems().get(0).getType());
    }

    // ------------------------------------------------------------ T7 拒付不双算

    @Test
    @DisplayName("T7 拒付票据与其生成的新应付只算一次（双算陷阱）")
    void dishonoredBillNotDoubleCounted() {
        billP("60", AS_OF.plusDays(5), "DISHONORED");
        ap("60", AS_OF.plusDays(5)); // 拒付后由票据服务生成的应付行

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("60", v.getOutflowTotal());
        assertEquals(1, v.getItems().size());
        assertEquals(CashForecastService.TYPE_AP, v.getItems().get(0).getType());
    }

    // ------------------------------------------------------------ T8 无到期日单列

    @Test
    @DisplayName("T8 无到期日的往来进 NO_DUE 桶且不参与累计")
    void noDueDateSeparateBucket() {
        voucher("借 1002 1000 / 贷 6001 1000");
        ap("30", null);
        ap("100", AS_OF.plusDays(2));

        CashForecastView v = service.forecast(AS_OF, null, null);

        CashForecastBucket noDue = bucket(v, CashForecastService.BUCKET_NO_DUE);
        assertFalse(noDue.isIncluded());
        assertNull(noDue.getPosition());
        assertMoney("30", noDue.getOutflow());
        assertMoney("30", v.getNoDueOutflow());
        assertEquals(1, v.getNoDueCount());
        // 累计只受 100 影响：1000 − 100 = 900
        assertMoney("900", v.getPositionEnd());
        assertTrue(v.getNotes().stream().anyMatch(n -> n.contains("没有到期日")));
    }

    // ------------------------------------------------------------ T9 累计含起点 + T10 缺口

    @Test
    @DisplayName("T9 累计头寸含起点余额，出现负值即记缺口（含最早到期日）")
    void cumulativeIncludesOpeningAndGap() {
        voucher("借 1002 1000 / 贷 6001 1000");
        ar("2000", "0", AS_OF.plusDays(20), "OPEN");
        ap("5000", AS_OF.plusDays(20));

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("1000", v.getOpeningCash());
        assertMoney("2000", v.getInflowTotal());
        assertMoney("5000", v.getOutflowTotal());
        assertMoney("-2000", v.getPositionEnd());
        assertFalse(v.getGaps().isEmpty());
        // 第一笔缺口出现在 15~30 天桶；之后几个桶没有新业务，累计仍为负，也会各记一条
        assertEquals(CashForecastService.BUCKET_D15_30, v.getGaps().get(0).getBucketKey());
        assertMoney("2000", v.getGaps().get(0).getShortfall());
        assertEquals(AS_OF.plusDays(20), v.getGaps().get(0).getFirstDueDate());
        assertTrue(v.getNotes().stream().anyMatch(n -> n.contains("最早资金缺口")));
    }

    // ------------------------------------------------------------ T11 排除逾期口径

    @Test
    @DisplayName("T11 includeOverdue=false：桶内仍列金额但不计入累计，头寸相应变大")
    void excludeOverdueKeepsBucketButDropsPosition() {
        voucher("借 1002 100 / 贷 6001 100");
        ar("500", "0", AS_OF.minusDays(10), "OPEN"); // 逾期流入
        ap("200", AS_OF.minusDays(3));               // 逾期流出
        ar("300", "0", AS_OF.plusDays(5), "OPEN");   // 正常流入

        CashForecastView withOverdue = service.forecast(AS_OF, true, null);
        assertMoney("100", withOverdue.getOpeningCash());
        assertMoney("800", withOverdue.getInflowTotal());
        assertMoney("200", withOverdue.getOutflowTotal());
        assertMoney("700", withOverdue.getPositionEnd());

        CashForecastView conservative = service.forecast(AS_OF, false, null);
        CashForecastBucket overdue = bucket(conservative, CashForecastService.BUCKET_OVERDUE);
        assertFalse(overdue.isIncluded());
        assertMoney("500", overdue.getInflow());
        assertMoney("200", overdue.getOutflow());
        assertMoney("300", conservative.getInflowTotal());
        assertMoney("0", conservative.getOutflowTotal());
        assertMoney("400", conservative.getPositionEnd());
        assertTrue(conservative.getNotes().stream().anyMatch(n -> n.contains("排除在累计之外")));
    }

    // ------------------------------------------------------------ T12 预付不进流出

    @Test
    @DisplayName("T12 已预付未核销只做提示，不进任何桶（钱已经付出去了）")
    void prepaidNotOutflow() {
        voucher("借 1002 5000 / 贷 6001 5000");
        prepayment("264", "0");
        prepayment("100", "100"); // 已核销完 → 不计

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("0", v.getOutflowTotal());
        assertMoney("264", v.getPrepaidOpen());
        assertEquals(1, v.getPrepaidCount());
        assertMoney("5000", v.getPositionEnd());
        assertTrue(v.getNotes().stream().anyMatch(n -> n.contains("已预付未核销")));
    }

    // ------------------------------------------------------------ T13 明细截断不影响汇总

    @Test
    @DisplayName("T13 days 只影响明细：超出范围的明细被略过并置 truncated，汇总仍是全量")
    void daysTruncatesItemsOnly() {
        ap("100", AS_OF.plusDays(10));
        ap("400", AS_OF.plusDays(400));

        CashForecastView narrow = service.forecast(AS_OF, null, 30);
        assertTrue(narrow.isTruncated());
        assertEquals(1, narrow.getItems().size());
        assertMoney("500", narrow.getOutflowTotal());

        CashForecastView wide = service.forecast(AS_OF, null, 400);
        assertFalse(wide.isTruncated());
        assertEquals(2, wide.getItems().size());
        assertMoney("500", wide.getOutflowTotal());
    }

    // ------------------------------------------------------------ T14 基准日越界

    @Test
    @DisplayName("T14 基准日早于账套最早业务日 → 10001（那之前的往来与余额毫无意义）")
    void asOfBeforeBooksRejected() {
        voucher("借 1002 1000 / 贷 6001 1000");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.forecast(AS_OF.minusDays(1), null, null));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("最早业务日期"));

        // 当天与之后都可以
        assertNotNull(service.forecast(AS_OF, null, null));
    }

    // ------------------------------------------------------------ T15 零未结行

    @Test
    @DisplayName("T15 status=OPEN 但未结金额为 0 的行不计入（不污染笔数与桶金额）")
    void zeroOpenRowIgnored() {
        ar("500", "500", AS_OF.plusDays(3), "OPEN");

        CashForecastView v = service.forecast(AS_OF, null, null);

        assertMoney("0", v.getInflowTotal());
        assertTrue(v.getItems().isEmpty());
    }

    // ------------------------------------------------------------ T16 汇总自洽

    @Test
    @DisplayName("T16 汇总自洽：positionEnd = 起点 + Σ 计入桶净额；笔数与明细一一对应；口径说明齐备")
    void totalsSelfConsistent() {
        voucher("借 1002 3000 / 贷 6001 3000");
        ar("700", "200", AS_OF.minusDays(5), "PARTIAL");
        ar("900", "0", AS_OF.plusDays(12), "OPEN");
        ap("1500", AS_OF.plusDays(25));
        billR("100", AS_OF.plusDays(80), "RECEIVED");
        billP("50", AS_OF.plusDays(200), "ISSUED");

        CashForecastView v = service.forecast(AS_OF, null, 3650); // 明细要装下 200 天后那张票据

        BigDecimal sumNet = v.getBuckets().stream()
                .filter(CashForecastBucket::isIncluded)
                .map(CashForecastBucket::getNet)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertMoney("0", v.getPositionEnd().subtract(v.getOpeningCash().add(sumNet)));
        assertMoney("1500", v.getInflowTotal());   // 500(700−200) + 900 + 100(票据)
        assertEquals(5, v.getItems().size());
        int countIn = v.getBuckets().stream().mapToInt(CashForecastBucket::getCountIn).sum();
        int countOut = v.getBuckets().stream().mapToInt(CashForecastBucket::getCountOut).sum();
        assertEquals(5, countIn + countOut);
        assertTrue(v.getNotes().get(0).contains("已成立的债权债务"));
        // 明细按到期日升序，逾期行在最前
        LocalDate first = v.getItems().get(0).getDueDate();
        assertEquals(AS_OF.minusDays(5), first);
        CashForecastItem last = v.getItems().get(v.getItems().size() - 1);
        assertEquals(AS_OF.plusDays(200), last.getDueDate());
        assertTrue(last.getOverdueDays() == 0);
    }

    // ------------------------------------------------------------ T17 方向与名称回填

    @Test
    @DisplayName("T17 明细方向与往来单位名称正确：应收 IN、应付 OUT，名称是名字不是 id（坑 58 的出口检查）")
    void directionAndPartyNameFilled() {
        ar("500", "0", AS_OF.plusDays(3), "OPEN");
        ap("800", AS_OF.plusDays(4));

        CashForecastView v = service.forecast(AS_OF, null, null);

        CashForecastItem in = v.getItems().stream()
                .filter(i -> CashForecastService.TYPE_AR.equals(i.getType())).findFirst().orElseThrow();
        assertEquals(CashForecastService.DIR_IN, in.getDirection());
        assertEquals(customer.getName(), in.getPartyName());
        assertNotNull(in.getDocNo());

        CashForecastItem out = v.getItems().stream()
                .filter(i -> CashForecastService.TYPE_AP.equals(i.getType())).findFirst().orElseThrow();
        assertEquals(CashForecastService.DIR_OUT, out.getDirection());
        assertEquals(supplier.getName(), out.getPartyName());
        // 逾期天数为 0（两笔都未到期），未来日期不会被算成负数
        assertEquals(0, in.getOverdueDays());
    }

    // ---------------------------------------------------------------- 夹具

    private BaseCustomer newCustomer() {
        BaseCustomer c = new BaseCustomer();
        c.setCode("CUST-M143");
        c.setName("南阳易宸机械有限公司");
        c.setContact("张三");
        c.setPhone("13800000000");
        c.setCreditDays(30);
        customerMapper.insert(c);
        return c;
    }

    private BaseSupplier newSupplier() {
        BaseSupplier s = new BaseSupplier();
        s.setCode("SUP-M143");
        s.setName("郑州鑫达五金厂");
        s.setCreditDays(30);
        s.setBlocked(false);
        supplierMapper.insert(s);
        return s;
    }

    private void ar(String amount, String settled, LocalDate dueDate, String status) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_receivable (id, tenant_id, doc_no, customer_id, biz_type, biz_id, biz_no,
                    amount, settled_amount, invoiced_amount, due_date, biz_date, status, version,
                    created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, 'SALES_DELIVERY', ?, ?, ?, ?, 0, ?, ?, ?, 0, now(), now(), FALSE)
                """, id, "AR-M143-" + id, customer.getId(), id, "AR-M143-" + id,
                new BigDecimal(amount), new BigDecimal(settled), dueDate, dueDate, status);
    }

    private void ap(String amount, LocalDate dueDate) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_payable (id, tenant_id, doc_no, supplier_id, biz_type, biz_id, biz_no,
                    amount, settled_amount, invoiced_amount, due_date, biz_date, status, version,
                    created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, 'PURCHASE_RECEIVE', ?, ?, ?, 0, 0, ?, ?, 'OPEN', 0, now(), now(), FALSE)
                """, id, "AP-M143-" + id, supplier.getId(), id, "AP-M143-" + id,
                new BigDecimal(amount), dueDate, dueDate);
    }

    private void billR(String amount, LocalDate dueDate, String status) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_bill_receivable (id, tenant_id, doc_no, customer_id, customer_name, bill_type,
                    bill_no, issue_date, due_date, amount, status, received_date, version,
                    created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, ?, 'BANK', ?, ?, ?, ?, ?, ?, 0, now(), now(), FALSE)
                """, id, "BR-M143-" + id, customer.getId(), customer.getName(), "BILL-M143-" + id,
                dueDate.minusDays(30), dueDate, new BigDecimal(amount), status, dueDate.minusDays(30));
    }

    private void billP(String amount, LocalDate dueDate, String status) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_bill_payable (id, tenant_id, doc_no, supplier_id, supplier_name, bill_type,
                    bill_no, issue_date, due_date, amount, status, version, created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, ?, 'BANK', ?, ?, ?, ?, ?, 0, now(), now(), FALSE)
                """, id, "BP-M143-" + id, supplier.getId(), supplier.getName(), "BILLP-M143-" + id,
                dueDate.minusDays(30), dueDate, new BigDecimal(amount), status);
    }

    private void prepayment(String amount, String applied) {
        long id = BIZ_ID.incrementAndGet();
        jdbc.update("""
                INSERT INTO fin_prepayment (id, tenant_id, doc_no, supplier_id, prepay_date,
                    amount, applied_amount, method, status, version, created_time, updated_time, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, 'BANK', 'OPEN', 0, now(), now(), FALSE)
                """, id, "PRE-M143-" + id, supplier.getId(), AS_OF.minusDays(5),
                new BigDecimal(amount), new BigDecimal(applied));
    }

    /** 造一张平衡的记账凭证：{@code spec} 形如「借 1002 5000 / 贷 6001 5000」 */
    private void voucher(String spec) {
        List<VoucherPostRequest.Line> lines = new java.util.ArrayList<>();
        for (String part : spec.split("/")) {
            String[] token = part.trim().split("\\s+");
            VoucherPostRequest.Line line = new VoucherPostRequest.Line();
            line.setSummary("M143 造数");
            line.setSubjectCode(token[1]);
            line.setDebitAmount("借".equals(token[0]) ? new BigDecimal(token[2]) : BigDecimal.ZERO);
            line.setCreditAmount("贷".equals(token[0]) ? new BigDecimal(token[2]) : BigDecimal.ZERO);
            lines.add(line);
        }
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("EXPENSE_CLAIM");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("M143-V-" + req.getBizId());
        req.setVoucherDate(AS_OF);
        req.setRemark("M143 测试造数");
        req.setLines(lines);
        financeService.post(req);
    }

    private CashForecastBucket bucket(CashForecastView v, String key) {
        return v.getBuckets().stream()
                .filter(b -> key.equals(b.getBucketKey()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("桶不存在：" + key));
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertMoney(expected, actual, "");
    }

    private void assertMoney(String expected, BigDecimal actual, String msg) {
        assertNotNull(actual, msg + " 金额为 null");
        BigDecimal want = new BigDecimal(expected);
        if (want.compareTo(actual) != 0) {
            throw new AssertionError(msg + " 期望 " + want.toPlainString() + " 实际 " + actual.toPlainString());
        }
    }
}
