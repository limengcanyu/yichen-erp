package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PeriodCloseChecklistService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M58 关账前检查清单（设计见 docs/period-close-checklist-design.md）。
 *
 * <p>口径：BLOCK 一级先把「账做坏了」挡住（借贷不平、分录金额异常），不允许放行；
 * WARN 一级是业务例外（草稿凭证、未审单据、库存缺口等），必须填原因才能关账，
 * 并把原因/放行人/时间/当时的清单快照留在期间上。关账时服务端重跑清单，不信任前端看到的旧结果。
 */
class PeriodCloseChecklistTest extends PostgresIntegrationTest {

    private static final String PREV = YearMonth.now().minusMonths(1).toString();
    private static final String CURRENT = YearMonth.now().toString();
    private static final LocalDate PREV_FIRST = YearMonth.now().minusMonths(1).atDay(1);
    private static final LocalDate PREV_MID = YearMonth.now().minusMonths(1).atDay(15);

    private static final Long MATERIAL = 880701L;
    private static final Long WAREHOUSE = 880702L;

    private static final AtomicLong SEQ = new AtomicLong(880700L);

    @Autowired private PeriodCloseChecklistService checklistService;
    @Autowired private FinPeriodService periodService;
    @Autowired private FinanceService financeService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        material();
        warehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 1 干净库

    @Test
    @DisplayName("干净库：8 项全部通过，可以关账、不用放行")
    void cleanDatabaseAllPass() {
        PeriodCloseCheckView view = checklistService.check(PREV);

        assertEquals(PeriodCloseCheck.ALL_CODES.size(), view.getCheckable());
        assertEquals(view.getCheckable(), view.getChecked(), "8 项都该有实现");
        assertTrue(view.getMissingCodes().isEmpty(), "不该缺检查实现：" + view.getMissingCodes());
        assertTrue(view.getItems().stream().allMatch(PeriodCloseCheckItemView::isPassed),
                "干净库不该有未通过项：" + view.getItems().stream()
                        .filter(i -> !i.isPassed()).map(PeriodCloseCheckItemView::getCode).toList());
        assertEquals(0, view.getBlockCount());
        assertEquals(0, view.getWarnCount());
        assertTrue(view.isCanClose());
        assertFalse(view.isNeedForce());
        // 期间边界按 [月初, 下月1日) 口径
        assertEquals(PREV_FIRST, view.getFrom());
        assertEquals(PREV_FIRST.plusMonths(1), view.getTo());
    }

    // ------------------------------------------------------------ 2 草稿凭证

    @Test
    @DisplayName("草稿凭证：DRAFT_VOUCHER 不通过，明细带凭证号")
    void draftVoucherWarns() {
        insertDraftVoucher("PZ-TEST-D1", PREV_MID, "120");

        PeriodCloseCheckItemView item = item(checklistService.check(PREV), PeriodCloseCheck.DRAFT_VOUCHER);
        assertFalse(item.isPassed());
        assertEquals("WARN", item.getSeverity());
        assertEquals(1, item.getCount());
        assertTrue(item.getItems().stream().anyMatch(i -> "PZ-TEST-D1".equals(i.getDocNo())));
    }

    // ------------------------------------------------------------ 3 未审采购单

    @Test
    @DisplayName("未审采购请购单：UNREVIEWED_DOC 不通过，模块是 purchase")
    void purchaseUnreviewedDocWarns() {
        insertRequisition("PR20261299-001", "DRAFT", PREV_MID);

        PeriodCloseCheckItemView item = item(checklistService.check(PREV), PeriodCloseCheck.UNREVIEWED_DOC);
        assertFalse(item.isPassed());
        assertTrue(item.getModule().contains("purchase"), item.getModule());
        assertTrue(item.getItems().stream().anyMatch(i -> "PR20261299-001".equals(i.getDocNo())));
    }

    // ------------------------------------------------------------ 4 多实现合并

    @Test
    @DisplayName("销售草稿单 + 库存草稿盘点：同一个 UNREVIEWED_DOC 合并成一行，张数相加")
    void mergedUnreviewedDocRow() {
        insertSalesOrder("SO20261299-001", "DRAFT", PREV_MID);
        insertCheck("PD20261299-001", "SUBMITTED", PREV_MID);

        PeriodCloseCheckItemView item = item(checklistService.check(PREV), PeriodCloseCheck.UNREVIEWED_DOC);
        assertFalse(item.isPassed());
        assertEquals(2, item.getCount(), "两个模块的未审单据要相加");
        assertTrue(item.getModule().contains("sales") && item.getModule().contains("inventory"),
                item.getModule());
        assertTrue(item.getSummary().contains("销售") && item.getSummary().contains("库存"), item.getSummary());
    }

    // ------------------------------------------------------------ 5/6 未登记类型 + 应记未记

    @Test
    @DisplayName("未登记的流水类型：UNKNOWN_TRANS_TYPE 与 UNBOOKED_STOCK 同时点名")
    void unknownTypeAndUnbookedAmount() {
        flow(PREV_MID, new BigDecimal("7"), "FOO_BAR", new BigDecimal("70"));

        PeriodCloseCheckView view = checklistService.check(PREV);
        PeriodCloseCheckItemView unknown = item(view, PeriodCloseCheck.UNKNOWN_TRANS_TYPE);
        assertFalse(unknown.isPassed());
        assertTrue(unknown.getSummary().contains("FOO_BAR"), unknown.getSummary());

        PeriodCloseCheckItemView unbooked = item(view, PeriodCloseCheck.UNBOOKED_STOCK);
        assertFalse(unbooked.isPassed());
        assertEquals(0, new BigDecimal("70").compareTo(unbooked.getAmount().abs()));
        // 三项目前都会命中：造了库存流水（7 件 / 70 元）却没有跌价计提单，M73 的
        // IMPAIRMENT_NOT_PROVISIONED 也会 WARN。**新增关账检查项时要回来核这一条**
        // （AGENTS.md 坑 135）——期望值跟「系统应有检查项」一起变。
        assertEquals(3, view.getWarnCount(), "三条 WARN：UNKNOWN_TRANS_TYPE + UNBOOKED_STOCK + "
                + "IMPAIRMENT_NOT_PROVISIONED（M73 起有结存没计提跌价单也 WARN）；实际未通过="
                + view.getItems().stream().filter(i -> !i.isPassed())
                        .map(i -> i.getCode() + "/" + i.getSeverity()).toList());
        assertTrue(view.isCanClose(), "WARN 不阻止关账（只是要放行）");
        assertTrue(view.isNeedForce());
    }

    // ------------------------------------------------------------ 7 缺口单据

    @Test
    @DisplayName("存货缺口：库存动了没出凭证 → STOCK_VOUCHER_GAP 不通过，明细是「缺凭证」")
    void stockVoucherGapWarns() {
        flow(PREV_MID, new BigDecimal("3"), "PUR_IN", new BigDecimal("45"),
                "PURCHASE_RECEIVE", SEQ.incrementAndGet(), "RK20261299-001");

        PeriodCloseCheckItemView gap = item(checklistService.check(PREV), PeriodCloseCheck.STOCK_VOUCHER_GAP);
        assertFalse(gap.isPassed());
        assertTrue(gap.getItems().stream().anyMatch(i -> "RK20261299-001".equals(i.getDocNo())
                && i.getNote().contains("缺凭证")), "明细应点名单号并说明是缺凭证");
    }

    // ------------------------------------------------------------ 8 黄灯未放行

    @Test
    @DisplayName("有例外但没放行：关账被拒（30002），消息点名例外项")
    void closeRejectedWithoutForce() {
        insertRequisition("PR20261299-002", "DRAFT", PREV_MID);

        BusinessException e = assertThrows(BusinessException.class,
                () -> periodService.close(PREV, "月底关账"));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("关账例外"), e.getMessage());
        assertTrue(e.getMessage().contains("未审核业务单据"), e.getMessage());
        assertEquals("OPEN", findPeriodStatus(PREV), "被拒后期间必须还是未关账");
    }

    // ------------------------------------------------------------ 9 原因太短

    @Test
    @DisplayName("放行原因为空或不足 4 个字：10001")
    void forceReasonTooShort() {
        insertRequisition("PR20261299-003", "DRAFT", PREV_MID);

        BusinessException shortReason = assertThrows(BusinessException.class,
                () -> periodService.close(PREV, null, true, "过"));
        assertEquals(10001, shortReason.getCode());
        assertTrue(shortReason.getMessage().contains("至少 4 个字"), shortReason.getMessage());

        BusinessException blank = assertThrows(BusinessException.class,
                () -> periodService.close(PREV, null, true, "   "));
        assertEquals(10001, blank.getCode());
        assertEquals("OPEN", findPeriodStatus(PREV));
    }

    // ------------------------------------------------------------ 10 放行留痕

    @Test
    @DisplayName("放行成功：原因/放行人/时间/清单快照四件套落库，快照含未通过项")
    void forceClosePersistsTrace() {
        insertRequisition("PR20261299-004", "DRAFT", PREV_MID);
        String reason = "月底最后一张请购单待总经理审批，已电话确认下月处理";
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of()));
        try {
            periodService.close(PREV, "10 月关账", true, reason);
        } finally {
            SecurityContextHolder.clearContext();
        }

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, force_reason, force_by, force_time, check_snapshot FROM fin_period WHERE period = ?",
                PREV);
        assertEquals("CLOSED", row.get("status"));
        assertEquals(reason, row.get("force_reason"));
        assertNotNull(row.get("force_by"));
        assertNotNull(row.get("force_time"));
        String snapshot = (String) row.get("check_snapshot");
        assertNotNull(snapshot, "快照必须落库");
        assertTrue(snapshot.contains(PeriodCloseCheck.UNREVIEWED_DOC), snapshot);
        assertTrue(snapshot.contains("PR20261299-004") || snapshot.contains("\"passed\":false"), snapshot);
    }

    // ------------------------------------------------------------ 11 全绿关账不留痕

    @Test
    @DisplayName("全绿关账：四个 force 字段全为空（正常关账不能被误读成「有人签过字」）")
    void cleanCloseHasNoForceTrace() {
        periodService.close(PREV, "干净关账");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, force_reason, force_by, force_time, check_snapshot FROM fin_period WHERE period = ?",
                PREV);
        assertEquals("CLOSED", row.get("status"));
        assertNull(row.get("force_reason"));
        assertNull(row.get("force_by"));
        assertNull(row.get("force_time"));
        assertNull(row.get("check_snapshot"));
    }

    // ------------------------------------------------------------ 12 红灯不给放行

    @Test
    @DisplayName("借贷不平（BLOCK）即便 force=true 也拒绝关账")
    void blockCannotBeForced() {
        FinVoucher voucher = post(PREV_MID, "300");
        // 直接改库造坏数据：正常写入被 FinanceService.post 拦住，能出现只说明数据被改过
        jdbc.update("UPDATE fin_voucher SET total_debit = total_debit + 1 WHERE id = ?", voucher.getId());

        BusinessException e = assertThrows(BusinessException.class,
                () -> periodService.close(PREV, null, true, "我觉得没问题就放行了吧"));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("必须先修复"), e.getMessage());
        assertTrue(e.getMessage().contains("借贷不平衡"), e.getMessage());
        assertEquals("OPEN", findPeriodStatus(PREV));
    }

    // ------------------------------------------------------------ 13 关账时重跑

    @Test
    @DisplayName("先查清单是全绿，随后出现新单据 → 关账仍被拦（证明事务内重跑，不信任旧清单）")
    void staleChecklistDoesNotHelp() {
        PeriodCloseCheckView before = checklistService.check(PREV);
        assertTrue(before.isCanClose() && !before.isNeedForce(), "前置条件：查清单时全绿");

        insertRequisition("PR20261299-005", "SUBMITTED", PREV_MID);

        BusinessException e = assertThrows(BusinessException.class, () -> periodService.close(PREV, null));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains("关账例外"), e.getMessage());
    }

    // ------------------------------------------------------------ 14 反关后重关清签名

    @Test
    @DisplayName("放行关账 → 反关账 → 例外消除后再关：旧的放行签名必须已被清掉")
    void reopenThenCleanCloseClearsForceTrace() {
        insertRequisition("PR20261299-006", "DRAFT", PREV_MID);
        periodService.close(PREV, null, true, "先放行一次，验证签名会被清掉");
        assertEquals("先放行一次，验证签名会被清掉", jdbc.queryForObject(
                "SELECT force_reason FROM fin_period WHERE period = ?", String.class, PREV));

        periodService.reopen(PREV, "要补一张退货单");
        jdbc.update("UPDATE pur_requisition SET deleted = TRUE WHERE doc_no = ?", "PR20261299-006");
        periodService.close(PREV, "例外已消除");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, force_reason, force_by, force_time, check_snapshot FROM fin_period WHERE period = ?",
                PREV);
        assertEquals("CLOSED", row.get("status"));
        assertNull(row.get("force_reason"), "反关后再关不能沿用上次的放行签名");
        assertNull(row.get("force_by"));
        assertNull(row.get("force_time"));
        assertNull(row.get("check_snapshot"));
    }

    // ------------------------------------------------------------ 15 期间边界

    @Test
    @DisplayName("凭证边界：上月最后一天 23:30 的凭证算本期，本月 1 日 00:10 的不算")
    void voucherBoundaryIsHalfOpen() {
        LocalDate lastDay = YearMonth.now().minusMonths(1).atEndOfMonth();
        insertDraftVoucher("PZ-TEST-EDGE-IN", lastDay, "10");
        insertDraftVoucher("PZ-TEST-EDGE-OUT", YearMonth.now().atDay(1), "20");

        PeriodCloseCheckItemView item = item(checklistService.check(PREV), PeriodCloseCheck.DRAFT_VOUCHER);
        assertFalse(item.isPassed());
        assertEquals(1, item.getCount(), "只该算上月最后一天那张草稿");
        assertTrue(item.getItems().stream().anyMatch(i -> "PZ-TEST-EDGE-IN".equals(i.getDocNo())));
        assertTrue(item.getItems().stream().noneMatch(i -> "PZ-TEST-EDGE-OUT".equals(i.getDocNo())),
                "本月 1 日的凭证属于下期");
    }

    @Test
    @DisplayName("流水边界：上月最后一天 23:30 算本期，本月 1 日 00:10 不算")
    void periodBoundaryIsHalfOpen() {
        LocalDate lastDay = YearMonth.now().minusMonths(1).atEndOfMonth();
        LocalDateTime inside = lastDay.atTime(23, 30);
        LocalDateTime outside = YearMonth.now().atDay(1).atTime(0, 10);
        flowAt(inside, new BigDecimal("2"), "FOO_BAR", new BigDecimal("20"));
        flowAt(outside, new BigDecimal("5"), "FOO_BAR", new BigDecimal("50"));

        PeriodCloseCheckItemView unbooked = item(checklistService.check(PREV), PeriodCloseCheck.UNBOOKED_STOCK);
        assertFalse(unbooked.isPassed());
        assertEquals(0, new BigDecimal("20").compareTo(unbooked.getAmount().abs()),
                "只该算上月 23:30 那一条，本月 00:10 的属于下期");
    }

    // ------------------------------------------------------------ 辅助

    private PeriodCloseCheckItemView item(PeriodCloseCheckView view, String code) {
        return view.getItems().stream()
                .filter(i -> code.equals(i.getCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("清单里没有检查项 " + code));
    }

    private FinVoucher post(LocalDate date, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("PERIOD_CHECK_TEST");
        req.setBizId(SEQ.incrementAndGet());
        req.setVoucherDate(date);
        req.setRemark("M58 关账清单测试");
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode("1405");
        debit.setSummary("测试借方");
        debit.setDebitAmount(amt);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode("2202");
        credit.setSummary("测试贷方");
        credit.setCreditAmount(amt);
        req.setLines(List.of(debit, credit));
        return financeService.post(req);
    }

    /** 造草稿凭证：系统没有「手工保存草稿」的入口，直接落库（只为本检查项服务） */
    private void insertDraftVoucher(String docNo, LocalDate date, String amount) {
        long id = SEQ.incrementAndGet();
        // uk_fin_voucher_biz(tenant_id, biz_type, biz_id) 是唯一索引，同一次测试里造多张就把 biz_id 换成各自 id
        jdbc.update("INSERT INTO fin_voucher (id, tenant_id, doc_no, voucher_date, biz_type, biz_id, biz_no, "
                        + "total_debit, total_credit, status, deleted) VALUES (?, 1, ?, ?, 'MANUAL', ?, ?, ?, ?, 'DRAFT', FALSE)",
                id, docNo, date, id, docNo, new BigDecimal(amount), new BigDecimal(amount));
        jdbc.update("INSERT INTO fin_voucher_line (id, tenant_id, doc_no, voucher_id, line_no, summary, "
                        + "subject_code, subject_name, debit_amount, credit_amount, deleted) "
                        + "VALUES (?, 1, ?, ?, 1, '草稿借方', '1405', '库存商品', ?, 0, FALSE)",
                SEQ.incrementAndGet(), docNo, id, new BigDecimal(amount));
        jdbc.update("INSERT INTO fin_voucher_line (id, tenant_id, doc_no, voucher_id, line_no, summary, "
                        + "subject_code, subject_name, debit_amount, credit_amount, deleted) "
                        + "VALUES (?, 1, ?, ?, 2, '草稿贷方', '2202', '应付账款', 0, ?, FALSE)",
                SEQ.incrementAndGet(), docNo, id, new BigDecimal(amount));
    }

    private void insertRequisition(String docNo, String status, LocalDate date) {
        jdbc.update("INSERT INTO pur_requisition (id, tenant_id, doc_no, status, source_type, request_date, "
                + "total_amount, deleted) VALUES (?, 1, ?, ?, 'MANUAL', ?, 0, FALSE)",
                SEQ.incrementAndGet(), docNo, status, date);
    }

    private void insertSalesOrder(String docNo, String status, LocalDate date) {
        jdbc.update("INSERT INTO sales_order (id, tenant_id, doc_no, customer_id, order_date, status, "
                + "total_amount, deleted) VALUES (?, 1, ?, 0, ?, ?, 0, FALSE)",
                SEQ.incrementAndGet(), docNo, date, status);
    }

    private void insertCheck(String docNo, String status, LocalDate date) {
        jdbc.update("INSERT INTO inv_check (id, tenant_id, doc_no, check_date, warehouse_id, status, deleted) "
                + "VALUES (?, 1, ?, ?, ?, ?, FALSE)",
                SEQ.incrementAndGet(), docNo, date, WAREHOUSE, status);
    }

    private void flow(LocalDate date, BigDecimal qty, String transType, BigDecimal costAmount) {
        flowAt(date.atTime(10, 0), qty, transType, costAmount);
    }

    private void flowAt(LocalDateTime time, BigDecimal qty, String transType, BigDecimal costAmount) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, trans_type, "
                        + "quantity, cost_amount, balance_qty, status, trans_time, deleted) "
                        + "VALUES (?, 1, ?, ?, 'DEFAULT', ?, ?, ?, ?, 'ENABLED', ?, FALSE)",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE, transType, qty, costAmount, qty, time);
    }

    private void flow(LocalDate date, BigDecimal qty, String transType, BigDecimal costAmount,
                      String bizType, Long bizId, String bizNo) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, trans_type, "
                        + "biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, status, trans_time, deleted) "
                        + "VALUES (?, 1, ?, ?, 'DEFAULT', ?, ?, ?, ?, ?, ?, ?, 'ENABLED', ?, FALSE)",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE, transType, bizType, bizId, bizNo,
                qty, costAmount, qty, date.atTime(10, 0));
    }

    private String findPeriodStatus(String period) {
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM fin_period WHERE period = ?", String.class, period);
        return rows.isEmpty() ? "OPEN" : rows.get(0);
    }

    private void material() {
        if (materialMapper.selectById(MATERIAL) != null) {
            return;
        }
        BaseMaterial m = new BaseMaterial();
        m.setId(MATERIAL);
        m.setCode("PC-TEST-MAT");
        m.setName("关账清单测试物料");
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        materialMapper.insert(m);
    }

    private void warehouse() {
        if (warehouseMapper.selectById(WAREHOUSE) != null) {
            return;
        }
        BaseWarehouse w = new BaseWarehouse();
        w.setId(WAREHOUSE);
        w.setCode("PC-TEST-WH");
        w.setName("关账清单测试仓");
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }
}
