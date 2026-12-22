package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.OpeningPeriod;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.OpeningArapRequest;
import com.yichen.finance.dto.OpeningArapView;
import com.yichen.finance.dto.OpeningBalanceRequest;
import com.yichen.finance.dto.ReceivableCreditSnapshot;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.CustomerCreditQueryService;
import com.yichen.finance.service.OpeningArapService;
import com.yichen.finance.service.OpeningBalanceService;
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
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M55 期初往来明细（见 docs/opening-arap-design.md）。
 *
 * <p>核心是「期初往来落成未清项」这个决策的效果：
 * <ul>
 *   <li>D1 落 {@code fin_receivable/fin_payable}、{@code biz_type=ARAP_OPENING}；</li>
 *   <li>D2 {@code biz_id = 自身 id}，同账套多行不撞唯一索引；</li>
 *   <li>D3 不出凭证；D4 与期初凭证 1122/2202 对账只看总额；</li>
 *   <li>D5 bizDate 缺省期初日、可填更早原发票日期（账龄按它分档）；</li>
 *   <li>D6 dueDate 缺省 = 单据日 + 往来单位账期；</li>
 *   <li>D7 已核销的行不允许重建；</li>
 *   <li>D9 单号 QC-YS/QC-YF 重建后从 001 起。</li>
 * </ul>
 */
class OpeningArapTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 885001L;
    private static final Long CUSTOMER_B = 885002L;
    private static final Long SUPPLIER = 885003L;

    private static final LocalDate TODAY = LocalDate.now();
    /** 期初期间取「本月」：期初日 = 本月首日 − 1，保证 today−90 一定早于期初日 */
    private static final String PERIOD = YearMonth.from(TODAY).toString();
    private static final LocalDate OPENING_DATE = OpeningPeriod.openingDate(PERIOD);

    @Autowired private OpeningArapService arapOpeningService;
    @Autowired private OpeningBalanceService balanceService;
    @Autowired private ArapService arapService;
    @Autowired private AgingService agingService;
    @Autowired private CustomerCreditQueryService creditQuery;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L);
        customer(CUSTOMER, "M55-C1", "期初客户甲", "1000", 45);
        customer(CUSTOMER_B, "M55-C2", "期初客户乙", "0", null);
        supplier(SUPPLIER, "M55-S1", "期初供应商甲", null);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 落库与视图

    @Test
    @DisplayName("2 应收 + 1 应付落库：视图合计正确，行是 OPEN 未清项、biz_no=期初-YYYY-MM")
    void saveThenView() {
        OpeningArapView view = arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "1000"),
                line(DIR_AR, CUSTOMER_B, "500"),
                line(DIR_AP, SUPPLIER, "800")));

        assertTrue(view.isExists());
        assertEquals(PERIOD, view.getPeriod());
        assertEquals(OPENING_DATE, view.getOpeningDate());
        assertEquals(3, view.getLines().size());
        assertAmount("1500", view.getReceivableTotal());
        assertAmount("800", view.getPayableTotal());
        assertEquals(0, view.getSettledCount());

        List<Map<String, Object>> rows = openingReceivableRows();
        assertEquals(2, rows.size());
        for (Map<String, Object> row : rows) {
            assertEquals("OPEN", row.get("status"));
            assertEquals(0, ((BigDecimal) row.get("settled_amount")).signum());
            assertEquals("期初-" + PERIOD, row.get("biz_no"));
        }
        assertEquals(1, openingPayableRows().size());

        // 名称回填（列表要显示客户名，不能只显示 id）
        assertEquals("期初客户甲", view.getLines().stream()
                .filter(l -> DIR_AR.equals(l.getDirection()) && CUSTOMER.equals(l.getPartnerId()))
                .findFirst().orElseThrow().getPartnerName());
    }

    @Test
    @DisplayName("D2：biz_id = 自身 id，同账套多行不会撞 uk_fin_receivable_biz")
    void bizIdIsSelfId() {
        arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "100"),
                line(DIR_AR, CUSTOMER, "200"),
                line(DIR_AR, CUSTOMER_B, "300")));

        Integer mismatched = jdbc.queryForObject(
                "SELECT count(*) FROM fin_receivable WHERE biz_type = ? AND id <> biz_id",
                Integer.class, OpeningArapService.BIZ_TYPE);
        assertEquals(0, mismatched, "biz_id 必须是每行自己的 id，固定 0 会全撞唯一索引");
        assertEquals(3, openingReceivableRows().size(), "同一客户多行也必须能插进去（老账套多张发票）");
    }

    @Test
    @DisplayName("D8：再次保存是全量重建，不叠加行数，旧行逻辑删除")
    void rebuildReplacesOld() {
        arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "1000"), line(DIR_AR, CUSTOMER_B, "500")));
        OpeningArapView view = arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "600")));

        assertAmount("600", view.getReceivableTotal());
        assertEquals(1, openingReceivableRows().size(), "存活行只有一条");
        assertEquals(2, jdbc.queryForObject(
                "SELECT count(*) FROM fin_receivable WHERE biz_type = ? AND deleted = TRUE",
                Integer.class, OpeningArapService.BIZ_TYPE), "旧的两行必须逻辑删除而不是物理消失（台账留痕）");
    }

    @Test
    @DisplayName("D9：单号 QC-YS-001/002，重建后仍从 001 起（不靠 max(doc_no)，逻辑删除不会让号回退撞车）")
    void docNoRestartsAfterRebuild() {
        OpeningArapView first = arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "100"), line(DIR_AR, CUSTOMER_B, "200")));
        assertEquals(List.of("QC-YS-001", "QC-YS-002"), docNos(first));

        OpeningArapView second = arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "300"), line(DIR_AR, CUSTOMER_B, "400")));
        assertEquals(List.of("QC-YS-001", "QC-YS-002"), docNos(second));

        OpeningArapView ap = arapOpeningService.save(request(line(DIR_AP, SUPPLIER, "50")));
        assertEquals(List.of("QC-YF-001"), docNos(ap));
    }

    // ---------------------------------------------------------------- 守卫与校验

    @Test
    @DisplayName("D7：期初行已核销时拒绝重建（30002），消息点名客户与金额，旧行不动")
    void settledBlocksRebuild() {
        arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "1000")));
        Long arId = (Long) openingReceivableRows().get(0).get("id");
        arapService.settle("RECEIVE", arId, settle("400"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "2000"))));

        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("期初客户甲"), ex.getMessage());
        assertTrue(ex.getMessage().contains("400"), ex.getMessage());
        assertEquals(1, openingReceivableRows().size(), "被拒后旧行必须还在");
        assertAmount("1000", (BigDecimal) openingReceivableRows().get(0).get("amount"));
    }

    @Test
    @DisplayName("D5/D10：金额 ≤ 0、未选对方、方向非法、单据日期晚于期初日 → 10001/10004")
    void invalidLinesRejected() {
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "0")))).getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "-5")))).getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line("XX", CUSTOMER, "100")))).getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, null, "100")))).getCode());

        OpeningArapRequest.Line future = line(DIR_AR, CUSTOMER, "100");
        future.setBizDate(OPENING_DATE.plusDays(1));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(future)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("晚于期初日"), ex.getMessage());

        assertEquals(ErrorCode.NOT_FOUND.getCode(), assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, 999_999L, "100")))).getCode());

        assertEquals(0, openingReceivableRows().size(), "任何校验失败都不得落库");
    }

    @Test
    @DisplayName("Q10：往来期初期间与科目期初不一致 → 30002")
    void periodMustMatchBalanceSheet() {
        openingVoucher("1122", "2000");
        String other = YearMonth.from(TODAY).minusMonths(1).toString();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(other, line(DIR_AR, CUSTOMER, "2000"))));

        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("科目期初"), ex.getMessage());
        assertEquals(0, openingReceivableRows().size());
    }

    // ---------------------------------------------------------------- 与三处既有口径的联动

    @Test
    @DisplayName("账龄表认得期初应收：summary 未结 = 期初额，detail 按 biz_date 算出账龄天数")
    void agingPicksUpOpening() {
        arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "1000")));

        AgingSummary summary = agingService.summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertAmount("1000", summary.getTotal().getOutstanding());
        assertAmount("1000", summary.getRows().get(0).getBucket0To30());

        List<AgingDetailRow> detail = agingService.detail("RECEIVABLE", CUSTOMER, TODAY, "BIZ_DATE");
        assertEquals(1, detail.size());
        assertEquals((int) java.time.temporal.ChronoUnit.DAYS.between(OPENING_DATE, TODAY),
                detail.get(0).getAgeDays());
    }

    @Test
    @DisplayName("D5：填了原发票日期（90 天前）就落 61-90 档，不会被压到 0-30 档")
    void agingUsesOriginalBizDate() {
        OpeningArapRequest.Line old = line(DIR_AR, CUSTOMER, "1000");
        old.setBizDate(TODAY.minusDays(90));
        arapOpeningService.save(request(old));

        AgingSummary summary = agingService.summary("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null, null);
        assertAmount("1000", summary.getTotal().getBucket61To90());
        assertAmount("0", summary.getTotal().getBucket0To30());
    }

    @Test
    @DisplayName("客户信用敞口含期初应收：核销掉一半后敞口同步减半")
    void creditExposureIncludesOpening() {
        arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "600")));
        assertAmount("600", creditQuery.creditOf(CUSTOMER).getUnsettledAmount());

        Long arId = (Long) openingReceivableRows().get(0).get("id");
        arapService.settle("RECEIVE", arId, settle("250"));
        assertAmount("350", creditQuery.creditOf(CUSTOMER).getUnsettledAmount());
    }

    @Test
    @DisplayName("核销入口零改动即支持期初行：400 → PARTIAL，再 600 → SETTLED")
    void settleOpeningWorks() {
        arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "1000")));
        Long arId = (Long) openingReceivableRows().get(0).get("id");

        arapService.settle("RECEIVE", arId, settle("400"));
        assertEquals("PARTIAL", openingReceivableRows().get(0).get("status"));

        arapService.settle("RECEIVE", arId, settle("600"));
        assertEquals("SETTLED", openingReceivableRows().get(0).get("status"));
        assertAmount("0", creditQuery.creditOf(CUSTOMER).getUnsettledAmount());

        // 即使已全部结清也不允许重建：那笔收款单日后可能被作废，作废时要回退这一行的 settled_amount，
        // 行被逻辑删掉就回退到孤儿行（设计 D7 的判据是"有没有核销过"，不是"还欠不欠"）
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "1200"))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
    }

    // ---------------------------------------------------------------- 到期日与对账

    @Test
    @DisplayName("D6：到期日缺省 = 单据日 + 往来单位账期（客户 45 天），未设置账期的按 30 天")
    void dueDateFallback() {
        arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "100"),
                line(DIR_AR, CUSTOMER_B, "100"),
                line(DIR_AP, SUPPLIER, "100")));

        Map<String, Object> ar45 = openingReceivableRows().stream()
                .filter(r -> CUSTOMER.equals(r.get("customer_id"))).findFirst().orElseThrow();
        assertEquals(OPENING_DATE.plusDays(45), ((java.sql.Date) ar45.get("due_date")).toLocalDate());

        Map<String, Object> ar30 = openingReceivableRows().stream()
                .filter(r -> CUSTOMER_B.equals(r.get("customer_id"))).findFirst().orElseThrow();
        assertEquals(OPENING_DATE.plusDays(30), ((java.sql.Date) ar30.get("due_date")).toLocalDate());

        assertEquals(OPENING_DATE.plusDays(30),
                ((java.sql.Date) openingPayableRows().get(0).get("due_date")).toLocalDate());
    }

    @Test
    @DisplayName("D4：明细合计与期初凭证 1122 净额对账，只算差额不拦截")
    void reconcileWithOpeningVoucher() {
        openingVoucher("1122", "2000");
        OpeningArapView view = arapOpeningService.save(request(line(DIR_AR, CUSTOMER, "2000")));

        assertAmount("2000", view.getGlReceivable());
        assertAmount("0", view.getArDifference());

        // 把期初凭证改成 2500：差额 −500，但保存不报错（用户可能正分几次录）
        openingVoucher("1122", "2500");
        OpeningArapView after = arapOpeningService.view();
        assertAmount("2500", after.getGlReceivable());
        assertAmount("-500", after.getArDifference());
    }

    @Test
    @DisplayName("D3：保存期初往来不产生任何凭证")
    void savePostsNoVoucher() {
        arapOpeningService.save(request(
                line(DIR_AR, CUSTOMER, "1000"), line(DIR_AP, SUPPLIER, "800")));

        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM fin_voucher WHERE biz_type = ?",
                Integer.class, OpeningArapService.BIZ_TYPE));
    }

    // ---------------------------------------------------------------- 辅助

    private static final String DIR_AR = OpeningArapService.DIR_AR;
    private static final String DIR_AP = OpeningArapService.DIR_AP;

    private OpeningArapRequest request(OpeningArapRequest.Line... lines) {
        return request(PERIOD, lines);
    }

    private OpeningArapRequest request(String period, OpeningArapRequest.Line... lines) {
        OpeningArapRequest req = new OpeningArapRequest();
        req.setPeriod(period);
        req.setLines(new ArrayList<>(List.of(lines)));
        return req;
    }

    private OpeningArapRequest.Line line(String direction, Long partnerId, String amount) {
        OpeningArapRequest.Line line = new OpeningArapRequest.Line();
        line.setDirection(direction);
        line.setPartnerId(partnerId);
        line.setAmount(new BigDecimal(amount));
        return line;
    }

    private SettleRequest settle(String amount) {
        SettleRequest req = new SettleRequest();
        req.setAmount(new BigDecimal(amount));
        req.setSettleDate(TODAY);
        req.setMethod("BANK");
        req.setRemark("期初往来测试核销");
        return req;
    }

    /** 期初凭证：只录 1122 借方 + 实收资本贷方，保证借贷平衡 */
    private void openingVoucher(String debitCode, String amount) {
        OpeningBalanceRequest req = new OpeningBalanceRequest();
        req.setPeriod(PERIOD);
        OpeningBalanceRequest.Line debit = new OpeningBalanceRequest.Line();
        debit.setSubjectCode(debitCode);
        debit.setDebitAmount(new BigDecimal(amount));
        OpeningBalanceRequest.Line credit = new OpeningBalanceRequest.Line();
        credit.setSubjectCode("4001");
        credit.setCreditAmount(new BigDecimal(amount));
        req.setLines(List.of(debit, credit));
        balanceService.save(req);
    }

    private void customer(Long id, String code, String name, String limit, Integer creditDays) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditLimit(new BigDecimal(limit));
        c.setCreditDays(creditDays);
        customerMapper.insert(c);
    }

    private void supplier(Long id, String code, String name, Integer creditDays) {
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        s.setCreditDays(creditDays);
        supplierMapper.insert(s);
    }

    private List<Map<String, Object>> openingReceivableRows() {
        return jdbc.queryForList("SELECT * FROM fin_receivable WHERE biz_type = ? AND deleted = FALSE "
                + "ORDER BY doc_no", OpeningArapService.BIZ_TYPE);
    }

    private List<Map<String, Object>> openingPayableRows() {
        return jdbc.queryForList("SELECT * FROM fin_payable WHERE biz_type = ? AND deleted = FALSE "
                + "ORDER BY doc_no", OpeningArapService.BIZ_TYPE);
    }

    private static List<String> docNos(OpeningArapView view) {
        return view.getLines().stream().map(OpeningArapView.Line::getDocNo).toList();
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual);
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority("fin:opening"),
                                new SimpleGrantedAuthority("fin:opening:write"),
                                new SimpleGrantedAuthority("fin:receivable"),
                                new SimpleGrantedAuthority("fin:payable"))));
    }
}
