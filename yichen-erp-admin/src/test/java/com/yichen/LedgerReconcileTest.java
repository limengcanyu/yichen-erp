package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.LedgerReconcileLineView;
import com.yichen.inventory.dto.LedgerReconcileView;
import com.yichen.inventory.service.LedgerReconcileService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M88 库存台账核对与修复（设计见 {@code docs/stock-ledger-reconcile-design.md} §8 的 15 例）。
 *
 * <p>造数刻意<b>绕过业务链路</b>、直接写 {@code inv_stock} 与 {@code inv_transaction}：
 * 本组件要处理的正是「链路跑偏之后账对不上」的脏状态，用正常入库/出库接口造不出这种状态。
 * 所有断言都查库，不看返回值自证。
 */
class LedgerReconcileTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 990801L;
    private static final Long WAREHOUSE = 990802L;
    private static final String BATCH = "DEFAULT";
    private static final AtomicLong SEQ = new AtomicLong(990800000L);

    @Autowired private LedgerReconcileService reconcileService;
    @Autowired private FinanceService financeService;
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

    // ---------------------------------------------------------------- 一致 / 干净

    @Test
    @DisplayName("台账与流水一致：核对单 0 行差异，三本账只差总账侧")
    void cleanLedgerHasNoDiff() {
        stock("10", "0", "0", "0", "5.0000");
        tx("10", "50", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();

        assertEquals(0, view.getLineCount());
        assertTrue(view.getLines().isEmpty());
        assertMoney("50", view.getTotalStockAmount());
        assertMoney("50", view.getTotalReplayAmount());
        assertMoney("0", view.getDiffStockReplay());
        assertMoney("50", view.getDiffReplayGl());
        assertTrue(view.getDocNo().startsWith("RC"), view.getDocNo());
        assertEquals("PREVIEW", view.getStatus());
        // 落盘：头 1 行、明细 0 行
        assertEquals(1, count("SELECT COUNT(*) FROM inv_ledger_reconcile WHERE deleted = FALSE"));
        assertEquals(0, count("SELECT COUNT(*) FROM inv_ledger_reconcile_line WHERE deleted = FALSE"));
    }

    // ---------------------------------------------------------------- 只量差

    @Test
    @DisplayName("只量差（单价 0）：QTY_ONLY 可修，改完台账数量等于回放净额")
    void qtyOnlyFixedWhenZeroPriced() {
        stock("116", "0", "0", "0", "0");
        tx("16", "0", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        assertEquals(1, view.getLineCount());
        LedgerReconcileLineView line = only(view);
        assertEquals("QTY_ONLY", line.getDiffType());
        assertTrue(line.getFixable());
        assertMoney("116", line.getStockQty());
        assertMoney("16", line.getReplayQty());
        assertMoney("100", line.getQtyDiff());
        assertMoney("0", line.getStockAmount());
        assertMoney("0", line.getReplayAmount());
        assertMoney("16", line.getNewQty());

        LedgerReconcileView applied = reconcileService.apply(view.getId(), null);

        assertMoney("16", stockQty());
        assertMoney("0", stockPrice());
        assertEquals("APPLIED", applied.getStatus());
        assertMoney("0", applied.getAfterDiffStockReplay());
        assertEquals(0, applied.getAfterLineCount());
    }

    // ---------------------------------------------------------------- 只金额差

    @Test
    @DisplayName("只金额差：AMOUNT_ONLY 按回放金额重算单价（4 位），数量不动")
    void amountOnlyReflowsPrice() {
        stock("16", "0", "0", "0", "5.0000");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileLineView line = only(view);
        assertEquals("AMOUNT_ONLY", line.getDiffType());
        assertTrue(line.getFixable());
        assertMoney("16", line.getStockQty());
        assertMoney("80", line.getStockAmount());
        assertMoney("1000", line.getReplayAmount());
        assertMoney("920", line.getAmountDiff());
        assertMoney("62.5000", line.getNewPrice());

        reconcileService.apply(view.getId(), null);

        assertMoney("16", stockQty());
        assertMoney("62.5000", stockPrice());
    }

    // ---------------------------------------------------------------- 量与金额都差

    @Test
    @DisplayName("量与金额都差：拆成 QTY_ONLY + AMOUNT_ONLY 两行，量行备注提示先改量")
    void bothDiffSplitsIntoTwoLines() {
        stock("116", "0", "0", "0", "18.5839");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        assertEquals(2, view.getLineCount());
        Map<String, LedgerReconcileLineView> byType = view.getLines().stream()
                .collect(Collectors.toMap(LedgerReconcileLineView::getDiffType, Function.identity()));
        assertTrue(byType.containsKey("QTY_ONLY"));
        assertTrue(byType.containsKey("AMOUNT_ONLY"));

        LedgerReconcileLineView qty = byType.get("QTY_ONLY");
        assertMoney("100", qty.getQtyDiff());
        assertMoney("16", qty.getNewQty());
        assertTrue(qty.getRemark().contains("先改数量"), qty.getRemark());

        LedgerReconcileLineView amount = byType.get("AMOUNT_ONLY");
        assertMoney("62.5000", amount.getNewPrice());
        // 两行的「台账原值」一致，反做只需要恢复一次
        assertMoney("18.5839", qty.getOldPrice());
        assertMoney("18.5839", amount.getOldPrice());
    }

    @Test
    @DisplayName("量与金额都差：一起纠正后台账金额等于回放金额、差异归零")
    void bothFixedTogetherBecomesClean() {
        stock("116", "0", "0", "0", "18.5839");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileView applied = reconcileService.apply(view.getId(), null);

        assertMoney("16", stockQty());
        assertMoney("62.5000", stockPrice());
        assertMoney("1000", stockAmount());
        assertMoney("0", applied.getAfterDiffStockReplay());
        assertEquals(0, applied.getAfterLineCount());
        assertEquals(2, count("SELECT COUNT(*) FROM inv_ledger_reconcile_line WHERE status = 'FIXED'"));
    }

    @Test
    @DisplayName("量与金额都差：只选其中一行被拒（只改价会把单价算在错的数量上）")
    void partialApplyOfBothGroupRejected() {
        stock("116", "0", "0", "0", "18.5839");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        Long qtyLineId = view.getLines().stream()
                .filter(l -> "QTY_ONLY".equals(l.getDiffType())).findFirst().orElseThrow().getId();

        BusinessException e = assertThrows(BusinessException.class,
                () -> reconcileService.apply(view.getId(), List.of(qtyLineId)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("必须一起纠正"), e.getMessage());
        // 事务回滚：台账原样
        assertMoney("116", stockQty());
        assertMoney("18.5839", stockPrice());
    }

    @Test
    @DisplayName("两个批次各有一处量差：只选一行时只改那一行，另一行仍待处理")
    void partialApplyFixesOnlyPickedLine() {
        stock("10", "0", "0", "0", "0");
        tx("10", "0", "UNRESTRICTED");
        stock("B1", "20", "0", "0", "0", "0");
        tx("B1", "5", "0", "UNRESTRICTED");
        stock("B2", "30", "0", "0", "0", "0");
        tx("B2", "7", "0", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        assertEquals(2, view.getLineCount());
        Long b1LineId = view.getLines().stream()
                .filter(l -> "B1".equals(l.getBatchNo())).findFirst().orElseThrow().getId();

        LedgerReconcileView applied = reconcileService.apply(view.getId(), List.of(b1LineId));

        assertMoney("5", jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE batch_no = 'B1'", BigDecimal.class));
        assertMoney("30", jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE batch_no = 'B2'", BigDecimal.class));
        assertEquals(1, applied.getAfterLineCount());
        assertEquals(1, count("SELECT COUNT(*) FROM inv_ledger_reconcile_line WHERE status = 'PENDING'"));
    }

    // ---------------------------------------------------------------- 三道守卫

    @Test
    @DisplayName("改后数量小于已锁定：不可修，apply 直接拒（没有可纠正的行）")
    void qtyBelowLockedUnfixable() {
        stock("116", "0", "0", "20", "0");
        tx("16", "0", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileLineView line = only(view);
        assertEquals("QTY_ONLY", line.getDiffType());
        assertEquals(Boolean.FALSE, line.getFixable());
        assertTrue(line.getRemark().contains("已锁定"), line.getRemark());
        assertEquals(0, view.getFixableCount());
        assertEquals(1, view.getUnfixableCount());

        BusinessException e = assertThrows(BusinessException.class,
                () -> reconcileService.apply(view.getId(), null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertMoney("116", stockQty());
    }

    @Test
    @DisplayName("分状态错位：只报告不修（要求补状态转移流水，不是改 quantity）")
    void statusMismatchReportedOnly() {
        stock("10", "4", "0", "0", "5.0000");
        tx("14", "70", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileLineView line = only(view);
        assertEquals("STATUS_MISMATCH", line.getDiffType());
        assertEquals(Boolean.FALSE, line.getFixable());
        assertMoney("10", line.getStockQty());
        assertMoney("4", line.getStockQcQty());
        assertMoney("14", line.getReplayQty());
        assertMoney("0", line.getReplayQcQty());
        assertTrue(line.getRemark().contains("状态转移"), line.getRemark());
    }

    @Test
    @DisplayName("台账有、流水一条没有：ORPHAN_STOCK 只报告，apply 不处理")
    void orphanStockReportedOnly() {
        stock("116", "0", "0", "0", "18.5839");
        tx("16", "1000", "UNRESTRICTED");
        // 另一批次：只有台账
        stock("ORPHAN", "8", "0", "0", "0", "10.0000");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileLineView line = view.getLines().stream()
                .filter(l -> "ORPHAN".equals(l.getBatchNo())).findFirst().orElseThrow();
        assertEquals("ORPHAN_STOCK", line.getDiffType());
        assertEquals(Boolean.FALSE, line.getFixable());
        assertMoney("8", line.getStockQty());
        assertMoney("0", line.getReplayQty());
        assertMoney("80", line.getStockAmount());
        assertTrue(line.getRemark().contains("手工库存修正"), line.getRemark());

        // 只修可修的那个批次，孤儿行保持原样
        reconcileService.apply(view.getId(), null);
        assertMoney("8", jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE batch_no = 'ORPHAN'", BigDecimal.class));
        assertEquals(1, count("SELECT COUNT(*) FROM inv_ledger_reconcile_line "
                + "WHERE diff_type = 'ORPHAN_STOCK' AND status = 'PENDING'"));
    }

    @Test
    @DisplayName("流水有、台账无：MISSING_STOCK 只报告（补行要凭空定数量与单价）")
    void missingStockReportedOnly() {
        stock("10", "0", "0", "0", "5.0000");
        tx("10", "50", "UNRESTRICTED");
        tx("MISS", "3", "30", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        LedgerReconcileLineView line = view.getLines().stream()
                .filter(l -> "MISS".equals(l.getBatchNo())).findFirst().orElseThrow();
        assertEquals("MISSING_STOCK", line.getDiffType());
        assertEquals(Boolean.FALSE, line.getFixable());
        assertMoney("0", line.getStockQty());
        assertMoney("3", line.getReplayQty());
        assertMoney("30", line.getReplayAmount());
        assertTrue(line.getRemark().contains("人工核查"), line.getRemark());
        assertEquals(0, count("SELECT COUNT(*) FROM inv_stock WHERE batch_no = 'MISS'"));
    }

    // ---------------------------------------------------------------- 反做

    @Test
    @DisplayName("纠正后反做：台账回到纠正前的值，行状态 SKIPPED、单状态 REVERSED")
    void applyThenRollbackRestores() {
        stock("116", "0", "0", "0", "18.5839");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        reconcileService.apply(view.getId(), null);
        assertMoney("62.5000", stockPrice());

        LedgerReconcileView rolled = reconcileService.rollback(view.getId());

        assertMoney("116", stockQty());
        assertMoney("18.5839", stockPrice());
        assertEquals("REVERSED", rolled.getStatus());
        assertEquals(2, count("SELECT COUNT(*) FROM inv_ledger_reconcile_line WHERE status = 'SKIPPED'"));
        // 反做后差异回到原样：台账 116 × 18.5839 = 2155.7324，回放 1000
        assertEquals(2, rolled.getAfterLineCount());
        assertMoney("1155.7324", rolled.getAfterDiffStockReplay());
    }

    @Test
    @DisplayName("纠正后台账又被别人改过：反做被拒（不覆盖别人的改动）")
    void rollbackRejectedAfterExternalEdit() {
        stock("16", "0", "0", "0", "5.0000");
        tx("16", "1000", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        reconcileService.apply(view.getId(), null);
        // 必须真的把 updated_time 往前推：同一事务里 now() 恒等，用 interval 才保证「被别人改过」
        jdbc.update("UPDATE inv_stock SET quantity = 99, updated_time = updated_time + interval '1 second' "
                + "WHERE batch_no = ?", BATCH);

        BusinessException e = assertThrows(BusinessException.class,
                () -> reconcileService.rollback(view.getId()));
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("又被改动过"), e.getMessage());
        assertMoney("99", stockQty());
    }

    @Test
    @DisplayName("核对之后台账被改过：apply 被拒（乐观校验，提示重新核对）")
    void applyRejectedWhenLedgerChangedAfterPreview() {
        stock("116", "0", "0", "0", "0");
        tx("16", "0", "UNRESTRICTED");

        LedgerReconcileView view = reconcileService.preview();
        jdbc.update("UPDATE inv_stock SET quantity = 120, updated_time = updated_time + interval '1 second' "
                + "WHERE batch_no = ?", BATCH);

        BusinessException e = assertThrows(BusinessException.class,
                () -> reconcileService.apply(view.getId(), null));
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("重新核对"), e.getMessage());
        assertMoney("120", stockQty());
    }

    // ---------------------------------------------------------------- 边界与不变量

    @Test
    @DisplayName("纠正不动凭证、不动总账：凭证张数与 1405 借方净额纠正前后完全一致")
    void applyLeavesVoucherAndGlUntouched() {
        // 先造一张真凭证：借 1405 100 / 贷 1001 100
        voucher("LEDGER_RECON_TEST", "1405", "1001", new BigDecimal("100"));
        stock("16", "0", "0", "0", "5.0000");
        tx("16", "1000", "UNRESTRICTED");

        int vouchersBefore = count("SELECT COUNT(*) FROM fin_voucher WHERE deleted = FALSE");
        BigDecimal glBefore = gl1405();

        LedgerReconcileView view = reconcileService.preview();
        assertTrue(view.getGlAvailable());
        assertMoney("100", view.getTotalGlAmount());
        reconcileService.apply(view.getId(), null);

        assertEquals(vouchersBefore, count("SELECT COUNT(*) FROM fin_voucher WHERE deleted = FALSE"));
        assertMoney(glBefore.toPlainString(), gl1405());
        assertMoney("100", gl1405());
        // 也不许伪造 COST_ADJ 流水留痕（否则「已记账金额」凭空多出而凭证没有，坑 40/47）
        assertEquals(0, count("SELECT COUNT(*) FROM inv_transaction WHERE trans_type = 'COST_ADJ'"));
    }

    @Test
    @DisplayName("批次号空与空白按 DEFAULT 归一：不会因为 '' 另起一组")
    void blankBatchNormalizedToDefault() {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, quantity, "
                + "qc_qty, blocked_qty, locked_qty, cost_price) VALUES (?, 1, ?, ?, '  ', 10, 0, 0, 0, 0)",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE);
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, "
                + "trans_type, quantity, cost_amount, stock_status, trans_time) "
                + "VALUES (?, 1, ?, ?, '', 'CHECK_IN', 10, 0, 'UNRESTRICTED', now())",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE);

        LedgerReconcileView view = reconcileService.preview();

        // 台账 '  ' 与流水 '' 都被归一成 DEFAULT，两侧相等 → 无差异
        assertEquals(0, view.getLineCount(), view.getLines().toString());
    }

    // ---------------------------------------------------------------- 工具

    private void material() {
        if (materialMapper.selectById(MATERIAL) != null) {
            return;
        }
        BaseMaterial entity = new BaseMaterial();
        entity.setId(MATERIAL);
        entity.setCode("LR-MAT");
        entity.setName("台账核对物料");
        entity.setUnit("PCS");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        materialMapper.insert(entity);
    }

    private void warehouse() {
        if (warehouseMapper.selectById(WAREHOUSE) != null) {
            return;
        }
        BaseWarehouse entity = new BaseWarehouse();
        entity.setId(WAREHOUSE);
        entity.setCode("LR-WH");
        entity.setName("台账核对仓");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        warehouseMapper.insert(entity);
    }

    /** 默认批次的台账行：数量 / 质检量 / 冻结量 / 锁定量 / 单价 */
    private void stock(String qty, String qc, String blocked, String locked, String price) {
        stock(BATCH, qty, qc, blocked, locked, price);
    }

    /** 指定批次的台账行 */
    private void stock(String batchNo, String qty, String qc, String blocked, String locked, String price) {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, quantity, "
                        + "qc_qty, blocked_qty, locked_qty, cost_price, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE, batchNo,
                new BigDecimal(qty), new BigDecimal(qc), new BigDecimal(blocked),
                new BigDecimal(locked), new BigDecimal(price));
    }

    private void tx(String batchNo, String qty, String amount, String stockStatus) {
        String batch = "DEFAULT".equals(batchNo) ? BATCH : batchNo;
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, "
                        + "trans_type, quantity, cost_amount, stock_status, trans_time, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 'CHECK_IN', ?, ?, ?, now(), FALSE)",
                SEQ.incrementAndGet(), MATERIAL, WAREHOUSE, batch,
                new BigDecimal(qty), new BigDecimal(amount), stockStatus);
    }

    /** 单批次流水（默认批次），金额单位与 quantity 同符号 */
    private void tx(String qty, String amount, String stockStatus) {
        tx(BATCH, qty, amount, stockStatus);
    }

    private void voucher(String bizType, String debitCode, String creditCode, BigDecimal amount) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(SEQ.incrementAndGet());
        req.setVoucherDate(LocalDate.now());
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSubjectCode(debitCode);
        d.setDebitAmount(amount);
        d.setSummary("M88 测试借");
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSubjectCode(creditCode);
        c.setCreditAmount(amount);
        c.setSummary("M88 测试贷");
        req.setLines(List.of(d, c));
        financeService.post(req);
    }

    private LedgerReconcileLineView only(LedgerReconcileView view) {
        assertEquals(1, view.getLines().size(), view.getLines().toString());
        return view.getLines().get(0);
    }

    private BigDecimal stockQty() {
        return jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE batch_no = ? AND deleted = FALSE", BigDecimal.class, BATCH);
    }

    private BigDecimal stockPrice() {
        return jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE batch_no = ? AND deleted = FALSE", BigDecimal.class, BATCH);
    }

    private BigDecimal stockAmount() {
        return jdbc.queryForObject("SELECT quantity * cost_price FROM inv_stock "
                + "WHERE batch_no = ? AND deleted = FALSE", BigDecimal.class, BATCH);
    }

    private BigDecimal gl1405() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0) "
                + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE l.subject_code = '1405' AND l.deleted = FALSE AND v.deleted = FALSE", BigDecimal.class);
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual, "金额为空，期望 " + expected);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
