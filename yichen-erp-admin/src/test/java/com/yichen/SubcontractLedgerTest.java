package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractReturnRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.service.SubcontractService;
import com.yichen.report.dto.SubcontractLedgerResponse;
import com.yichen.report.dto.SubcontractLedgerRow;
import com.yichen.report.dto.SubcontractOutsideLine;
import com.yichen.report.dto.SubcontractOutsideResponse;
import com.yichen.report.dto.SubcontractOutsideRow;
import com.yichen.report.service.SubcontractLedgerService;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M61 委外台账与在外物资余额（设计见 {@code docs/subcontracting-ledger-design.md} §3 D1–D12、§6）。
 *
 * <p>两条贯穿全类的断言：
 * <ol>
 *   <li>报表的在外金额必须等于 {@link SubcontractService#detail} 视图里的 {@code outsideMaterialAmount}
 *       （两份实现防漂，Q2）；</li>
 *   <li>对账差额 {@code variance = 1408 余额 − totalOutside}，容差 0.01。</li>
 * </ol>
 */
class SubcontractLedgerTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER_A = 992101L;
    private static final Long SUPPLIER_B = 992102L;
    private static final Long WAREHOUSE = 992103L;
    private static final Long FG = 992104L;
    private static final Long COMP = 992105L;
    private static final Long USER = 992199L;
    private static final AtomicLong BIZ_ID = new AtomicLong(8_810_000L);

    @Autowired private SubcontractService subcontractService;
    @Autowired private SubcontractLedgerService ledgerService;
    @Autowired private InventoryService inventoryService;
    @Autowired private FinanceService financeService;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("report:analysis"),
                new SimpleGrantedAuthority("purchase:subcontract"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 台账（A 视图）

    @Test
    @DisplayName("台账一行一单：数量/加工费/在外金额/待收/最后变动日都对")
    void ledgerRowCarriesAmounts() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(id, "10", LocalDate.now());

        SubcontractLedgerResponse resp = ledgerService.ledger(1, 20, null, null, null, null, null, false, false);
        assertEquals(1, resp.getTotal());
        SubcontractLedgerRow row = resp.getRecords().get(0);
        assertEquals(id, row.getId());
        assertEquals("委外供应商A", row.getSupplierName(), "供应商名必须回填，不能显示 ID（坑 58）");
        assertEquals(0, new BigDecimal("10").compareTo(row.getOrderedQty()));
        assertEquals(0, new BigDecimal("10").compareTo(row.getPendingQty()), "没收货时待收 = 订单量");
        assertEquals(0, new BigDecimal("100").compareTo(row.getIssuedAmount()), "10 件 × 10.00 元/件");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getAccruedProcessingAmount()), "没收货就没有应计加工费（M62 由 paid 改名）");
        assertEquals(0, new BigDecimal("100").compareTo(row.getOutsideAmount()));
        assertNotNull(row.getLastMoveDate());
        assertFalse(row.isLossPending());
        assertFalse(row.isClosedWithOutside());
    }

    @Test
    @DisplayName("报表在外金额 == 委外单视图的 outsideMaterialAmount（同一批造数双向断言）")
    void outsideAmountMatchesSubcontractView() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "2", LocalDate.now());
        issue(id, "8", LocalDate.now());          // 8 × 10.00 = 80
        receive(id, "4", LocalDate.now());        // 转出 80 × 4/10 = 32
        returnComponent(id, "2", LocalDate.now()); // 退回 20

        BigDecimal viewOutside = subcontractService.detail(id).getOutsideMaterialAmount();
        SubcontractLedgerRow row = ledgerService.ledger(1, 20, null, null, null, null, null, false, false)
                .getRecords().get(0);

        assertEquals(0, viewOutside.compareTo(row.getOutsideAmount()),
                "两处公式必须一致：视图 " + viewOutside + " vs 报表 " + row.getOutsideAmount());
        assertEquals(0, new BigDecimal("28").compareTo(row.getOutsideAmount()), "80 − 32 − 20");
    }

    @Test
    @DisplayName("合计跟筛选：只筛 A 供应商时合计只剩 A 的单（坑 64）")
    void summaryFollowsFilter() {
        Long a = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(a, "10", LocalDate.now());
        Long b = approvedSub(SUPPLIER_B, "10", "3", "2", LocalDate.now());
        issue(b, "20", LocalDate.now());

        SubcontractLedgerResponse all = ledgerService.ledger(1, 20, null, null, null, null, null, false, false);
        assertEquals(2, all.getTotal());
        assertEquals(0, new BigDecimal("300").compareTo(all.getSummary().getOutsideAmount()));

        SubcontractLedgerResponse onlyA = ledgerService.ledger(1, 20, null, SUPPLIER_A, null, null, null,
                false, false);
        assertEquals(1, onlyA.getTotal());
        assertEquals(1, onlyA.getSummary().getDocCount());
        assertEquals(0, new BigDecimal("100").compareTo(onlyA.getSummary().getOutsideAmount()));
    }

    @Test
    @DisplayName("onlyOpen 排除草稿/已关单；hasOutside 只留有在外料的单")
    void onlyOpenAndHasOutsideFilters() {
        Long draft = createDraft(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        Long open = approvedSub(SUPPLIER_B, "10", "5", "1", LocalDate.now());
        issue(open, "10", LocalDate.now());
        Long cleared = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(cleared, "10", LocalDate.now());
        receive(cleared, "10", LocalDate.now());   // 收满 → 料钱全转出 → 在外 0

        SubcontractLedgerResponse openOnly = ledgerService.ledger(1, 20, null, null, null, null, null,
                true, false);
        assertEquals(2, openOnly.getTotal(), "草稿不在在途集合里");

        SubcontractLedgerResponse withOutside = ledgerService.ledger(1, 20, null, null, null, null, null,
                false, true);
        assertEquals(1, withOutside.getTotal());
        assertEquals(open, withOutside.getRecords().get(0).getId());
        assertNotNull(draft);
    }

    @Test
    @DisplayName("关键词按单号搜；状态筛选生效")
    void keywordAndStatusFilters() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        String docNo = subcontractService.detail(id).getDocNo();

        SubcontractLedgerResponse byKeyword = ledgerService.ledger(1, 20, docNo.substring(docNo.length() - 3),
                null, null, null, null, false, false);
        assertEquals(1, byKeyword.getTotal());

        assertEquals(1, ledgerService.ledger(1, 20, null, null, "APPROVED", null, null, false, false)
                .getTotal());
        assertEquals(0, ledgerService.ledger(1, 20, null, null, "DRAFT", null, null, false, false).getTotal());

        // 委外日期 = 今天，查昨天之前必须查不到
        assertEquals(0, ledgerService.ledger(1, 20, null, null, null, null,
                LocalDate.now().minusDays(1), false, false).getTotal());
    }

    @Test
    @DisplayName("收满后补发料 = 损耗待处理：pendingQty=0 但 outside>0，单独计入损耗")
    void lossPendingWhenReceivedAllButMaterialLeft() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "2", LocalDate.now());
        issue(id, "10", LocalDate.now());                 // 100 元
        receive(id, "10", LocalDate.now());               // 最后一次收货吸收全部料钱 → 0
        assertEquals(0, BigDecimal.ZERO.compareTo(
                subcontractService.detail(id).getOutsideMaterialAmount()));
        issue(id, "10", LocalDate.now());                 // 收完后又补发 10 件

        SubcontractLedgerResponse resp = ledgerService.ledger(1, 20, null, null, null, null, null, false, false);
        SubcontractLedgerRow row = resp.getRecords().get(0);
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getPendingQty()), "数量已收满");
        assertEquals(0, new BigDecimal("100").compareTo(row.getOutsideAmount()));
        assertTrue(row.isLossPending(), "收完了料钱还挂着 = 损耗待处理（D5）");
        assertEquals(0, new BigDecimal("100").compareTo(row.getLossAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(resp.getSummary().getLossAmount()));
    }

    // ------------------------------------------------------------ 在外物资（B 视图）+ 对账

    @Test
    @DisplayName("发料后在外的钱 = 发料金额，且与 1408 余额平衡")
    void outsideBalancesWithGlAfterIssue() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(id, "10", LocalDate.now());

        SubcontractOutsideResponse resp = ledgerService.outside(null, null);
        assertEquals(1, resp.getRows().size());
        SubcontractOutsideRow row = resp.getRows().get(0);
        assertEquals(SUPPLIER_A, row.getSupplierId());
        assertEquals("委外供应商A", row.getSupplierName());
        assertEquals(0, new BigDecimal("100").compareTo(row.getOutsideAmount()));
        assertEquals(1, row.getDocCount());
        assertEquals(0, new BigDecimal("100").compareTo(resp.getTotalOutside()));
        assertEquals(0, new BigDecimal("100").compareTo(resp.getGlBalance()), "1408 余额");
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getVariance()));
        assertTrue(resp.isBalanced());
        assertTrue(resp.getReasons().isEmpty());
        assertTrue(resp.isAnySubcontract());
    }

    @Test
    @DisplayName("收货按比例转出、退料再减，全程与 1408 平衡")
    void receiveAndReturnKeepBalance() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "2", LocalDate.now());
        issue(id, "10", LocalDate.now());            // 100
        receive(id, "5", LocalDate.now());           // 转出 50 → 50
        returnComponent(id, "1", LocalDate.now());   // 退 10 → 40

        SubcontractOutsideResponse resp = ledgerService.outside(null, null);
        assertEquals(0, new BigDecimal("40").compareTo(resp.getTotalOutside()));
        assertEquals(0, new BigDecimal("40").compareTo(resp.getGlBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getVariance()));
        assertTrue(resp.isBalanced());
    }

    @Test
    @DisplayName("供应商筛选：filteredOutside 变小，totalOutside 不变（对账只用全量）")
    void supplierFilterKeepsTotalOutside() {
        Long a = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(a, "10", LocalDate.now());
        Long b = approvedSub(SUPPLIER_B, "10", "5", "2", LocalDate.now());
        issue(b, "20", LocalDate.now());

        SubcontractOutsideResponse resp = ledgerService.outside(null, SUPPLIER_A);
        assertEquals(1, resp.getRows().size());
        assertEquals(0, new BigDecimal("100").compareTo(resp.getFilteredOutside()));
        assertEquals(0, new BigDecimal("300").compareTo(resp.getTotalOutside()), "全量不受筛选影响");
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getVariance()), "对账必须用全量才对得上 1408");
        assertTrue(resp.isBalanced());
    }

    @Test
    @DisplayName("asOf 按日期截断：查发料前一天 → 在外为 0；查发料当天 → 恢复当时的数")
    void asOfReplaysHistory() {
        LocalDate today = LocalDate.now();
        LocalDate subDate = today.minusDays(10);
        LocalDate issueDate = today.minusDays(5);
        Long id = approvedSub(SUPPLIER_A, "10", "5", "1", subDate);
        issue(id, "10", issueDate);
        receive(id, "5", today.minusDays(1));

        SubcontractOutsideResponse before = ledgerService.outside(issueDate.minusDays(1), null);
        assertEquals(0, BigDecimal.ZERO.compareTo(before.getTotalOutside()), "发料前一天还没有在外料");
        assertTrue(before.isAnySubcontract(), "有单但没料，与「一张单都没有」要能区分开");

        SubcontractOutsideResponse onIssueDate = ledgerService.outside(issueDate, null);
        assertEquals(0, new BigDecimal("100").compareTo(onIssueDate.getTotalOutside()));

        SubcontractOutsideResponse todayResp = ledgerService.outside(today, null);
        assertEquals(0, new BigDecimal("50").compareTo(todayResp.getTotalOutside()), "收 5/10 件 → 转出 50");
    }

    @Test
    @DisplayName("账龄分档落在「按单的最后变动日」上，不在供应商聚合值上")
    void agingBucketsByDocLastMoveDate() {
        LocalDate today = LocalDate.now();
        Long old = approvedSub(SUPPLIER_A, "10", "5", "1", today.minusDays(100));
        issue(old, "10", today.minusDays(100));      // 100 天没动
        Long recent = approvedSub(SUPPLIER_A, "10", "5", "1", today.minusDays(5));
        issue(recent, "10", today.minusDays(5));     // 5 天

        SubcontractOutsideRow row = ledgerService.outside(null, null).getRows().get(0);
        assertEquals(0, new BigDecimal("100").compareTo(row.getBucket0to30()), "近 5 天那单");
        assertEquals(0, new BigDecimal("100").compareTo(row.getBucketOver90()), "100 天那单");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getBucket31to60()));
        assertEquals(100, row.getMaxDaysOutside());
        assertEquals(today.minusDays(100), row.getEarliestMoveDate());
    }

    @Test
    @DisplayName("已关单但仍有在外料：进 totalOutside、标 closedWithOutside、台账排最前")
    void closedDocWithOutsideStillCounts() {
        LocalDate today = LocalDate.now();
        Long newer = approvedSub(SUPPLIER_B, "10", "5", "1", today);
        issue(newer, "10", today);
        Long closed = approvedSub(SUPPLIER_A, "10", "5", "1", today.minusDays(30));
        issue(closed, "10", today.minusDays(30));
        subcontractService.close(closed);

        SubcontractOutsideResponse all = ledgerService.outside(null, null);
        assertEquals(0, new BigDecimal("200").compareTo(all.getTotalOutside()),
                "两张单各 100 元，关单那张也必须在合计里");
        SubcontractOutsideResponse outside = ledgerService.outside(null, supplierIdOf(closed));
        assertEquals(0, new BigDecimal("100").compareTo(outside.getFilteredOutside()),
                "M60 关单不冲销 1408，排掉它会永久多一笔无人认领的钱（D7）");
        assertEquals(0, new BigDecimal("200").compareTo(outside.getTotalOutside()), "对账口径仍是全量");

        SubcontractLedgerResponse ledger = ledgerService.ledger(1, 20, null, null, null, null, null,
                false, false);
        SubcontractLedgerRow first = ledger.getRecords().get(0);
        assertEquals(closed, first.getId(), "已关单还有在外料的要顶到最前");
        assertTrue(first.isClosedWithOutside());
        assertEquals(1, ledger.getSummary().getClosedWithOutsideCount());
    }

    @Test
    @DisplayName("下钻：只列该供应商还有在外料的单，最老的在前，带在外天数")
    void linesDrillDownOldestFirst() {
        LocalDate today = LocalDate.now();
        Long older = approvedSub(SUPPLIER_A, "10", "5", "1", today.minusDays(40));
        issue(older, "10", today.minusDays(40));
        Long newer = approvedSub(SUPPLIER_A, "10", "5", "1", today.minusDays(3));
        issue(newer, "10", today.minusDays(3));
        Long otherSupplier = approvedSub(SUPPLIER_B, "10", "5", "1", today);
        issue(otherSupplier, "10", today);

        List<SubcontractOutsideLine> lines = ledgerService.outsideLines(SUPPLIER_A, today);
        assertEquals(2, lines.size(), "不列别的供应商");
        assertEquals(older, lines.get(0).getSubcontractId(), "最老的在前");
        assertEquals(40, lines.get(0).getDaysOutside());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get(0).getOutsideAmount()));
        assertFalse(lines.get(0).isClosedWithOutside());

        BusinessException e = assertThrows(BusinessException.class, () -> ledgerService.outsideLines(null, today));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
    }

    @Test
    @DisplayName("手工凭证动过 1408 → 差额要报出来，并给出三种可能原因（黄色提示不是报警）")
    void manualVoucherOn1408BreaksBalance() {
        Long id = approvedSub(SUPPLIER_A, "10", "5", "1", LocalDate.now());
        issue(id, "10", LocalDate.now());          // 1408 = 10
        postManualVoucher(LocalDate.now(), "1408", "1405", "7.50");

        SubcontractOutsideResponse resp = ledgerService.outside(null, null);
        assertEquals(0, new BigDecimal("107.50").compareTo(resp.getGlBalance()), "发料 100 + 手工 7.50");
        assertEquals(0, new BigDecimal("7.50").compareTo(resp.getVariance()));
        assertFalse(resp.isBalanced());
        assertEquals(3, resp.getReasons().size(), "三种原因都要摆出来，别只丢一个红条");
        assertTrue(resp.getReasons().get(0).contains("手工凭证"));
    }

    @Test
    @DisplayName("未来日期抛 10001；1408 无余额但无单据时不误报不平")
    void futureAsOfRejectedAndEmptyState() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> ledgerService.outside(LocalDate.now().plusDays(1), null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("截止日不能晚于今天"));

        SubcontractOutsideResponse empty = ledgerService.outside(null, null);
        assertEquals(0, empty.getRows().size());
        assertEquals(0, BigDecimal.ZERO.compareTo(empty.getTotalOutside()));
        assertFalse(empty.isAnySubcontract());
        assertTrue(empty.isBalanced(), "两边都是 0 就是平的");
    }

    // ------------------------------------------------------------ 造数

    private Long createDraft(Long supplierId, String qty, String unitPrice, String qtyPerUnit, LocalDate date) {
        SubcontractSaveRequest req = new SubcontractSaveRequest();
        req.setSupplierId(supplierId);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(date);
        req.setRemark("M61 测试");
        SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
        item.setMaterialId(FG);
        item.setQuantity(new BigDecimal(qty));
        item.setUnitPrice(new BigDecimal(unitPrice));
        SubcontractSaveRequest.Component c = new SubcontractSaveRequest.Component();
        c.setMaterialId(COMP);
        c.setQtyPerUnit(new BigDecimal(qtyPerUnit));
        item.setComponents(List.of(c));
        req.setItems(List.of(item));
        return subcontractService.create(req);
    }

    /** 建单 + 提交；没配审批规则时「提交即通过」，所以这里拿到的一定是 APPROVED。 */
    private Long approvedSub(Long supplierId, String qty, String unitPrice, String qtyPerUnit, LocalDate date) {
        Long id = createDraft(supplierId, qty, unitPrice, qtyPerUnit, date);
        subcontractService.submit(id);
        assertEquals(SubcontractService.STATUS_APPROVED, subcontractService.detail(id).getStatus());
        return id;
    }

    private void issue(Long id, String qty, LocalDate date) {
        SubcontractIssueRequest req = new SubcontractIssueRequest();
        req.setIssueDate(date);
        SubcontractIssueRequest.Line line = new SubcontractIssueRequest.Line();
        line.setComponentId(componentIdOf(id));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        subcontractService.issue(id, req);
    }

    private void receive(Long id, String qty, LocalDate date) {
        SubcontractReceiptRequest req = new SubcontractReceiptRequest();
        req.setReceiptDate(date);
        SubcontractReceiptRequest.Line line = new SubcontractReceiptRequest.Line();
        line.setItemId(itemIdOf(id));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        subcontractService.receive(id, req);
    }

    private void returnComponent(Long id, String qty, LocalDate date) {
        SubcontractReturnRequest req = new SubcontractReturnRequest();
        req.setReturnDate(date);
        SubcontractReturnRequest.Line line = new SubcontractReturnRequest.Line();
        line.setComponentId(componentIdOf(id));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        subcontractService.returnComponents(id, req);
    }

    private Long supplierIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT supplier_id FROM pur_subcontract WHERE id = ?", Long.class,
                subcontractId);
    }

    private Long itemIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_item WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private Long componentIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_component WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private void postManualVoucher(LocalDate date, String debitCode, String creditCode, String amount) {
        BigDecimal amt = new BigDecimal(amount);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType("M61_TEST");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        VoucherPostRequest.Line d = new VoucherPostRequest.Line();
        d.setSubjectCode(debitCode);
        d.setDebitAmount(amt);
        d.setSummary("手工动 1408");
        VoucherPostRequest.Line c = new VoucherPostRequest.Line();
        c.setSubjectCode(creditCode);
        c.setCreditAmount(amt);
        c.setSummary("手工动 1408");
        req.setLines(List.of(d, c));
        financeService.post(req);
    }

    private void seedBaseData() {
        supplier(SUPPLIER_A, "SC-L-A", "委外供应商A");
        supplier(SUPPLIER_B, "SC-L-B", "委外供应商B");
        material(FG, "SCL-FG", "委外台账成品");
        material(COMP, "SCL-COMP", "委外台账组件");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SCL-WH");
            wh.setName("委外台账测试仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 组件备料 1000 件 @ 10.00（走真实入库，成本与流水都真）
        BigDecimal onHand = jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                + "WHERE material_id = ? AND deleted = FALSE", BigDecimal.class, COMP);
        if (onHand == null || onHand.compareTo(new BigDecimal("1000")) < 0) {
            inventoryService.increase(COMP, WAREHOUSE, (String) null, new BigDecimal("1000"),
                    new BigDecimal("10"), "OTHER_IN", "SEED", 992000L, "SEED-M61");
        }
    }

    private void supplier(Long id, String code, String name) {
        if (supplierMapper.selectById(id) != null) {
            return;
        }
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        supplierMapper.insert(s);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setDeleted(false);
        materialMapper.insert(m);
    }
}
