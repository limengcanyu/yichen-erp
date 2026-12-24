package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
import com.yichen.purchase.dto.SubcontractComponentView;
import com.yichen.purchase.dto.SubcontractDocView;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractItemView;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractReturnRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.service.SubcontractService;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M60 委外加工（设计见 {@code docs/subcontracting-design.md} §3 D1–D16、§7）。
 *
 * <p>全部走真实链路：发料/退料/收货都过 {@link InventoryService} 与财务凭证，
 * 成本断言查 {@code inv_stock}、凭证断言查 {@code fin_voucher_line}。</p>
 */
class SubcontractTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 991001L;
    private static final Long WAREHOUSE = 991002L;
    private static final Long FG = 991003L;
    private static final Long COMP1 = 991004L;
    private static final Long COMP2 = 991005L;
    private static final Long USER = 991099L;

    @Autowired private SubcontractService service;
    @Autowired private InventoryService inventoryService;
    @Autowired private InventoryCostService inventoryCostService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("purchase:subcontract"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 建单 / 改单

    @Test
    @DisplayName("建单：成品行 + 组件行落库，requiredQty = 单位用量 × 成品数量")
    void createSavesItemsAndComponents() {
        SubcontractView view = service.detail(createDraft("10", "5", comp(COMP1, "1.5", "1000")));

        assertEquals(SubcontractService.STATUS_DRAFT, view.getStatus());
        assertTrue(view.getDocNo().startsWith("SC"), view.getDocNo());
        assertEquals(0, new BigDecimal("50").compareTo(view.getTotalProcessingAmount()), "10 × 5");
        assertEquals(1, view.getItems().size());
        SubcontractItemView item = view.getItems().get(0);
        assertEquals(0, new BigDecimal("10").compareTo(item.getQuantity()));
        assertEquals(1, item.getComponents().size());
        SubcontractComponentView comp = item.getComponents().get(0);
        assertEquals(0, new BigDecimal("15").compareTo(comp.getRequiredQty()), "1.5 × 10");
        assertEquals(0, BigDecimal.ZERO.compareTo(comp.getIssuedQty()));
        assertEquals("FG-COMP", comp.getMaterialCode(), "组件要带物料编码，不能只回 id（坑 58）");
    }

    @Test
    @DisplayName("改单重算 requiredQty；已批准后禁止改单")
    void updateRecalculatesAndApprovedIsReadOnly() {
        Long id = createDraft("10", "5", comp(COMP1, "1", null));
        service.update(id, saveRequest("20", "5", comp(COMP1, "2", null)));
        SubcontractView updated = service.detail(id);
        assertEquals(0, new BigDecimal("40").compareTo(updated.getItems().get(0).getComponents().get(0)
                .getRequiredQty()), "2 × 20");
        assertEquals(0, new BigDecimal("100").compareTo(updated.getTotalProcessingAmount()), "20 × 5");

        service.submit(id);
        assertEquals(SubcontractService.STATUS_APPROVED, service.detail(id).getStatus(), "没配规则＝提交即通过");
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(id, saveRequest("20", "5", comp(COMP1, "2", null))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    @Test
    @DisplayName("驳回：REJECTED 后可以再改单、再提交")
    void rejectedCanBeEditedAgain() {
        Long id = createDraft("10", "5", comp(COMP1, "1", null));
        service.submit(id);
        // 没配规则时提交即通过，这里把它退回 SUBMITTED 再走驳回分支（等价于「配了规则、审批人驳回」）
        jdbc.update("UPDATE pur_subcontract SET status = 'SUBMITTED' WHERE id = ?", id);
        service.reject(id, "加工费偏高");
        SubcontractView rejected = service.detail(id);
        assertEquals(SubcontractService.STATUS_REJECTED, rejected.getStatus());
        assertEquals("加工费偏高", rejected.getRejectReason());

        service.update(id, saveRequest("10", "4", comp(COMP1, "1", null)));
        assertEquals(0, new BigDecimal("40").compareTo(service.detail(id).getTotalProcessingAmount()));
        service.submit(id);
        assertEquals(SubcontractService.STATUS_APPROVED, service.detail(id).getStatus());
    }

    @Test
    @DisplayName("非 APPROVED 发料被拒（30002）")
    void issueRequiresApproved() {
        Long id = createDraft("10", "5", comp(COMP1, "1", null));
        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(id, issueReq("10")));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已批准"), e.getMessage());
    }

    @Test
    @DisplayName("审核按钮：草稿直接审核即通过（没配审批规则的一条动作），已关单不能审核")
    void approveOnDraftPassesThenCloseBlocks() {
        Long id = createDraft("10", "5", comp(COMP1, "1", "1000"));
        service.approve(id);
        assertEquals(SubcontractService.STATUS_APPROVED, service.detail(id).getStatus());

        service.close(id);
        BusinessException e = assertThrows(BusinessException.class, () -> service.approve(id));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    @Test
    @DisplayName("子单号不出现双横线：SCL/SCR/SCT + 202612- + 序号")
    void childDocNoHasSingleDash() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("4"));
        service.receive(id, receiptReq("4"));
        service.returnComponents(id, returnReq("1"));
        SubcontractView view = service.detail(id);
        String month = LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM"));
        for (List<SubcontractDocView> docs : List.of(view.getIssues(), view.getReceipts(), view.getReturns())) {
            for (SubcontractDocView doc : docs) {
                assertFalse(doc.getDocNo().contains("--"), doc.getDocNo());
                assertTrue(doc.getDocNo().matches("[A-Z]{3}" + month + "-\\d{3}"), doc.getDocNo());
            }
        }
    }

    // ------------------------------------------------------------ 发料

    @Test
    @DisplayName("发料过账：库存减、SUCON_OUT 流水、借 1408 / 贷 1405、金额 = 出库实际成本")
    void issuePostsStockAndVoucher() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        SubcontractView view = service.issue(id, issueReq("10"));

        assertEquals(0, new BigDecimal("90").compareTo(stockQty(COMP1)), "组件库存 100 − 10");
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_OUT'",
                COMP1), "只写一条 SUBCON_OUT 流水");
        assertEquals(1, view.getIssues().size());
        assertEquals(0, new BigDecimal("100").compareTo(view.getIssues().get(0).getAmount()), "10 × 10");
        assertNotNull(view.getIssues().get(0).getVoucherNo());

        Map<String, BigDecimal> lines = voucherLines("PURCHASE_SUBCONTRACT_ISSUE", view.getIssues().get(0).getId());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get("1408")), "借 1408 委外加工物资");
        assertEquals(0, new BigDecimal("-100").compareTo(lines.get("1405")), "贷 1405（负数＝贷方）");
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE trans_type = 'SUBCON_OUT'"));
    }

    @Test
    @DisplayName("发料超发被拒：已发 + 本次 > 应发")
    void issueOverRequiredRejected() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("6"));
        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(id, issueReq("5")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("超过应发数量"), e.getMessage());
        assertEquals(0, new BigDecimal("94").compareTo(stockQty(COMP1)), "第二次发料整单回滚，库存仍是 94");
    }

    @Test
    @DisplayName("多次发料累计不覆盖：issued_qty = 4 + 6")
    void issueAccumulates() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("4"));
        SubcontractView view = service.issue(id, issueReq("6"));
        SubcontractComponentView comp = view.getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("10").compareTo(comp.getIssuedQty()), "累计 10，不是 6");
        assertEquals(0, new BigDecimal("100").compareTo(comp.getIssuedAmount()), "两笔 40 + 60");
        assertEquals(2, view.getIssues().size(), "两张发料单各留痕");
    }

    @Test
    @DisplayName("组件库存不足被拒（30001），库存与单据都不动")
    void issueWithoutStockRejected() {
        Long id = approvedSub("200", "5", comp(COMP1, "1", "1000"));
        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(id, issueReq("150")));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), e.getCode());
        assertEquals(0, new BigDecimal("100").compareTo(stockQty(COMP1)), "整单回滚");
        assertEquals(0, service.detail(id).getIssues().size(), "没有留下发料单");
    }

    // ------------------------------------------------------------ 收货

    @Test
    @DisplayName("收货过账：成品入库单位成本 =（组件成本 + 加工费）÷ 数量，SUBCON_IN 流水")
    void receiveComputesUnitCost() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        SubcontractView view = service.receive(id, receiptReq("10"));

        assertEquals(0, new BigDecimal("10").compareTo(stockQty(FG)));
        assertEquals(0, new BigDecimal("15").compareTo(stockCost(FG)), "(100 + 50) ÷ 10");
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'SUBCON_IN'",
                FG));
        assertEquals(0, new BigDecimal("150").compareTo(view.getReceipts().get(0).getAmount()));
        assertEquals(0, new BigDecimal("10").compareTo(view.getReceivedQty()));
    }

    @Test
    @DisplayName("收货凭证三行：借 1405 合计 / 贷 1408 组件 / 贷 2202 加工费，1408 归零")
    void receivePostsThreeLines() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        SubcontractView view = service.receive(id, receiptReq("10"));

        Map<String, BigDecimal> lines = voucherLines("PURCHASE_SUBCONTRACT_RECEIPT",
                view.getReceipts().get(0).getId());
        assertEquals(3, lines.size(), "三条分录：" + lines);
        assertEquals(0, new BigDecimal("150").compareTo(lines.get("1405")));
        assertEquals(0, new BigDecimal("-100").compareTo(lines.get("1408")));
        assertEquals(0, new BigDecimal("-50").compareTo(lines.get("2202")));
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("1408")), "1408 全部转出，余额 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getOutsideMaterialAmount()), "料已全部收回");
    }

    @Test
    @DisplayName("收货生成应付（只对加工费）；加工费为 0 时不生成应付")
    void receiveCreatesPayableOnlyForProcessing() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        service.receive(id, receiptReq("10"));
        assertEquals(0, new BigDecimal("50").compareTo(jdbc.queryForObject(
                "SELECT amount FROM fin_payable WHERE biz_type = 'SUBCONTRACT_RECEIPT'", BigDecimal.class)),
                "加工费 50 进应付，料钱 100 不进");

        Long freeId = approvedSub("2", "0", comp(COMP1, "1", "1000"));
        service.issue(freeId, issueReq("2"));
        service.receive(freeId, receiptReq("2"));
        assertEquals(1, count("SELECT count(*) FROM fin_payable"), "加工费 0 不再生成第二笔应付（坑 60）");
    }

    @Test
    @DisplayName("部分收货：按数量比例转组件成本，最后一次吸收尾差，1408 归零")
    void partialReceiptAbsorbsRemainder() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        service.receive(id, receiptReq("4"));
        assertEquals(0, new BigDecimal("4").compareTo(stockQty(FG)));
        assertEquals(0, new BigDecimal("15").compareTo(stockCost(FG)), "(40 + 20) ÷ 4");
        assertEquals(0, new BigDecimal("60").compareTo(subjectBalance("1408")), "1408 还剩 60");

        service.receive(id, receiptReq("6"));
        assertEquals(0, new BigDecimal("10").compareTo(stockQty(FG)));
        assertEquals(0, BigDecimal.ZERO.compareTo(subjectBalance("1408")), "最后一次把剩余 60 全转出");
        assertEquals(0, new BigDecimal("15").compareTo(stockCost(FG)), "两批同价，加权仍是 15");
    }

    @Test
    @DisplayName("损耗：发 100 收 98，料钱按比例进成品、1408 留 2% 并在关单提示里点名")
    void lossKeepsResidualOn1408() {
        Long id = approvedSub("100", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("100"));
        SubcontractView view = service.receive(id, receiptReq("98"));

        assertEquals(0, new BigDecimal("15").compareTo(stockCost(FG)), "980 ÷ 98 + 加工费 5，单位成本仍是 15");
        assertEquals(0, new BigDecimal("20").compareTo(subjectBalance("1408")), "2 件的料钱 20 留在 1408");
        assertTrue(view.getCloseNotice().contains("未收回"), view.getCloseNotice());
        assertTrue(view.getCloseNotice().contains("20.00"), "提示里要带还挂在供应商处的金额：" + view.getCloseNotice());
    }

    // ------------------------------------------------------------ 退料

    @Test
    @DisplayName("退料：SUBCON_RET 流水 + 凭证反向 + returned_qty 增加、issued_qty 不变")
    void returnPostsReverseVoucher() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        SubcontractView view = service.returnComponents(id, returnReq("3"));

        assertEquals(0, new BigDecimal("93").compareTo(stockQty(COMP1)), "90 + 3 退回仓库");
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE trans_type = 'SUBCON_RET'"));
        Map<String, BigDecimal> lines = voucherLines("PURCHASE_SUBCONTRACT_RETURN", view.getReturns().get(0).getId());
        assertEquals(0, new BigDecimal("30").compareTo(lines.get("1405")), "借 1405");
        assertEquals(0, new BigDecimal("-30").compareTo(lines.get("1408")), "贷 1408");

        SubcontractComponentView comp = view.getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("3").compareTo(comp.getReturnedQty()));
        assertEquals(0, new BigDecimal("10").compareTo(comp.getIssuedQty()), "issued_qty 只增不减（坑 51）");
        assertEquals(0, new BigDecimal("7").compareTo(comp.getReturnableQty()), "还能退 10 − 3 − 0");
    }

    @Test
    @DisplayName("退料超量被拒：退回 > 已发 − 已耗用")
    void returnOverReturnableRejected() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        service.receive(id, receiptReq("8"));
        SubcontractComponentView comp = service.detail(id).getItems().get(0).getComponents().get(0);
        assertEquals(0, new BigDecimal("2").compareTo(comp.getReturnableQty()), "8 件已耗用，只剩 2 可退");

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.returnComponents(id, returnReq("3")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("超过可退数量"), e.getMessage());
    }

    // ------------------------------------------------------------ 期间 / 关单 / 报表

    @Test
    @DisplayName("已关账期间发料被拒（30004），库存与流水整单回滚")
    void closedPeriodRejected() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, deleted) "
                + "VALUES (991098, 1, ?, 'CLOSED', 0, FALSE)", java.time.YearMonth.now().toString());
        BusinessException e = assertThrows(BusinessException.class, () -> service.issue(id, issueReq("10")));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
        assertEquals(0, new BigDecimal("100").compareTo(stockQty(COMP1)), "库存没被动过");
        assertEquals(0, service.detail(id).getIssues().size());
    }

    @Test
    @DisplayName("关单：草稿单被拒；未收完允许关单但返回提示，重复关单被拒")
    void closeGuardsAndNotice() {
        Long draft = createDraft("10", "5", comp(COMP1, "1", "1000"));
        BusinessException e = assertThrows(BusinessException.class, () -> service.close(draft));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());

        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));
        service.receive(id, receiptReq("4"));
        SubcontractView closed = service.close(id);
        assertEquals(SubcontractService.STATUS_CLOSED, closed.getStatus());
        assertNotNull(closed.getCloseNotice(), "未收完要给出提示");
        assertTrue(closed.getCloseNotice().contains("6"), "还差 6 件：" + closed.getCloseNotice());
        assertFalse(closed.isCanReceive(), "关单后不能再收货");

        BusinessException again = assertThrows(BusinessException.class, () -> service.close(id));
        assertTrue(again.getMessage().contains("请勿重复"), again.getMessage());
    }

    @Test
    @DisplayName("资产负债表「存货」行含 1408：发料后、收货前能看到在外物资，且不落进未映射")
    void balanceSheetIncludesForeignMaterial() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        service.issue(id, issueReq("10"));

        BalanceSheetView view = balanceSheetService.build(LocalDate.now());
        BalanceSheetRow stock = view.getRows().stream()
                .filter(r -> "存货".equals(r.getName())).findFirst().orElseThrow();
        BigDecimal expected = subjectBalance("1405").add(subjectBalance("1408"));
        assertEquals(0, expected.compareTo(stock.getEndAmount()),
                "存货行 = 1405 + 1408（在外物资 100 必须在里面），期望 " + expected);
        assertEquals(0, new BigDecimal("100").compareTo(subjectBalance("1408")), "发料后 1408 挂 100");
        assertTrue(view.getUnmapped() == null || view.getUnmapped().stream()
                .noneMatch(u -> "1408".equals(u.getCode())), "1408 不能被当成未映射科目");
    }

    @Test
    @DisplayName("存货估值白名单认 SUBCON_*：发料 + 收货不会把对账差额撑大，也不落进应记未记")
    void valuationWhitelistCoversSubcontract() {
        Long id = approvedSub("10", "5", comp(COMP1, "1", "1000"));
        // 期初组件入库是本用例直接塞的（没有凭证），先取基线，只看委外两笔带来的增量
        ValuationResponse before = inventoryCostService.valuation(null, null, null);
        service.issue(id, issueReq("10"));
        service.receive(id, receiptReq("10"));
        ValuationResponse after = inventoryCostService.valuation(null, null, null);

        BigDecimal bookedDelta = before.getBookedVariance().subtract(after.getBookedVariance()).abs();
        assertTrue(bookedDelta.compareTo(new BigDecimal("0.01")) <= 0,
                "SUBCON_OUT / SUBCON_IN 都在 BOOKED 白名单里（坑 40/47），差额不应变化："
                        + before.getBookedVariance() + " → " + after.getBookedVariance());
        BigDecimal unbookedDelta = before.getUnbookedAmount().subtract(after.getUnbookedAmount()).abs();
        assertTrue(unbookedDelta.compareTo(new BigDecimal("0.01")) <= 0, "委外流水不能落进「应记未记」");
    }

    // ------------------------------------------------------------ 辅助

    private Long createDraft(String qty, String unitPrice, SubcontractSaveRequest.Component... comps) {
        Long id = service.create(saveRequest(qty, unitPrice, comps));
        currentSubcontractId = id;
        return id;
    }

    private Long approvedSub(String qty, String unitPrice, SubcontractSaveRequest.Component... comps) {
        Long id = createDraft(qty, unitPrice, comps);
        service.submit(id);
        assertEquals(SubcontractService.STATUS_APPROVED, service.detail(id).getStatus());
        return id;
    }

    private SubcontractSaveRequest saveRequest(String qty, String unitPrice,
                                               SubcontractSaveRequest.Component... comps) {
        SubcontractSaveRequest req = new SubcontractSaveRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(LocalDate.now());
        req.setRemark("M60 测试");
        SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
        item.setMaterialId(FG);
        item.setQuantity(new BigDecimal(qty));
        item.setUnitPrice(new BigDecimal(unitPrice));
        item.setComponents(List.of(comps));
        req.setItems(List.of(item));
        return req;
    }

    private SubcontractSaveRequest.Component comp(Long materialId, String qtyPerUnit, String ignored) {
        SubcontractSaveRequest.Component c = new SubcontractSaveRequest.Component();
        c.setMaterialId(materialId);
        c.setQtyPerUnit(new BigDecimal(qtyPerUnit));
        return c;
    }

    private Long currentSubcontractId;

    private SubcontractIssueRequest issueReq(String qty) {
        SubcontractIssueRequest req = new SubcontractIssueRequest();
        req.setIssueDate(LocalDate.now());
        SubcontractIssueRequest.Line line = new SubcontractIssueRequest.Line();
        line.setComponentId(componentIdOf(currentSubcontractId));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        return req;
    }

    private SubcontractReceiptRequest receiptReq(String qty) {
        SubcontractReceiptRequest req = new SubcontractReceiptRequest();
        req.setReceiptDate(LocalDate.now());
        SubcontractReceiptRequest.Line line = new SubcontractReceiptRequest.Line();
        line.setItemId(itemIdOf(currentSubcontractId));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        return req;
    }

    private SubcontractReturnRequest returnReq(String qty) {
        SubcontractReturnRequest req = new SubcontractReturnRequest();
        req.setReturnDate(LocalDate.now());
        SubcontractReturnRequest.Line line = new SubcontractReturnRequest.Line();
        line.setComponentId(componentIdOf(currentSubcontractId));
        line.setQuantity(new BigDecimal(qty));
        req.setLines(List.of(line));
        return req;
    }

    private Long itemIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_item WHERE subcontract_id = ? AND deleted = FALSE "
                + "ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private Long componentIdOf(Long subcontractId) {
        return jdbc.queryForObject("SELECT id FROM pur_subcontract_component WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY line_no LIMIT 1", Long.class, subcontractId);
    }

    private BigDecimal stockQty(Long materialId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                + "WHERE material_id = ? AND deleted = FALSE", BigDecimal.class, materialId);
    }

    private BigDecimal stockCost(Long materialId) {
        return jdbc.queryForObject("SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ? "
                + "AND deleted = FALSE ORDER BY id LIMIT 1", BigDecimal.class, materialId, WAREHOUSE);
    }

    private BigDecimal subjectBalance(String code) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(debit_amount - credit_amount), 0) FROM fin_voucher_line "
                + "WHERE subject_code = ? AND deleted = FALSE", BigDecimal.class, code);
    }

    private Map<String, BigDecimal> voucherLines(String bizType, Long bizId) {
        Map<String, BigDecimal> out = new HashMap<>();
        jdbc.query("SELECT l.subject_code, SUM(l.debit_amount - l.credit_amount) AS amt FROM fin_voucher_line l "
                + "JOIN fin_voucher v ON v.id = l.voucher_id "
                + "WHERE v.biz_type = ? AND v.biz_id = ? AND v.deleted = FALSE AND l.deleted = FALSE "
                + "GROUP BY l.subject_code", rs -> {
            out.put(rs.getString("subject_code"), rs.getBigDecimal("amt"));
        }, bizType, bizId);
        return out;
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private void seedBaseData() {
        supplier(SUPPLIER, "SC-SUP", "委外加工测试供应商");
        material(FG, "SC-FG", "委外成品");
        material(COMP1, "FG-COMP", "委外组件一");
        material(COMP2, "FG-COMP2", "委外组件二");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("SC-WH");
            wh.setName("委外测试仓");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 组件库存 100 件 @ 10.00（走真实入库，成本与流水都真）
        if (stockQty(COMP1).signum() == 0) {
            inventoryService.increase(COMP1, WAREHOUSE, (String) null, new BigDecimal("100"), new BigDecimal("10"),
                    "OTHER_IN", "SEED", 991000L, "SEED-SC");
        }
    }

    private void supplier(Long id, String code, String name) {
        if (supplierMapper.selectById(id) != null) {
            return;
        }
        BaseSupplier supplier = new BaseSupplier();
        supplier.setId(id);
        supplier.setCode(code);
        supplier.setName(name);
        supplier.setStatus("ENABLED");
        supplier.setDeleted(false);
        supplierMapper.insert(supplier);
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
        m.setStatus("ENABLED");
        m.setDeleted(false);
        materialMapper.insert(m);
    }
}
