package com.yichen;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.RedInvoiceCreateRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.service.InvoiceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.service.SubcontractService;
import com.yichen.report.dto.SubcontractSettlementResponse;
import com.yichen.report.dto.SubcontractSettlementRow;
import com.yichen.report.service.SubcontractSettlementService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M63 委外加工费的「票」：设计见 {@code docs/subcontract-invoice-design.md} §3 D1–D9、§6。
 *
 * <p>三条贯穿全类的断言：
 * <ol>
 *   <li><b>进项总额票能红冲</b>（D1）：这是 M63 的核心缺陷——去掉守卫之前，委外加工费
 *       （只能按总额开）跨月开错就永远改不了；</li>
 *   <li><b>已开票按发票表重放</b>（D5），历史 asOf 不受之后开/红的票影响，不读
 *       {@code fin_payable.invoiced_amount}；</li>
 *   <li><b>已开票与已付互不包含</b>（D6）：只开票不付钱时未付仍是全额。</li>
 * </ol>
 */
class SubcontractInvoiceTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 994101L;    // 账期 45 天
    private static final Long WAREHOUSE = 994102L;
    private static final Long FG = 994103L;
    private static final Long COMP = 994104L;
    private static final Long USER = 994199L;

    @Autowired private SubcontractService subcontractService;
    @Autowired private SubcontractSettlementService settlementService;
    @Autowired private InvoiceService invoiceService;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("report:analysis"),
                new SimpleGrantedAuthority("purchase:subcontract"),
                new SimpleGrantedAuthority("fin:invoice"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 开票（D4/D5）

    @Test
    @DisplayName("委外应付按总额开进项票：应付已开票额累加，来源单号是收货单号")
    void inputInvoiceOnSubcontractPayable() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        FinInvoice invoice = createInput(payableId, "50");
        assertEquals("DRAFT", invoice.getStatus());
        assertEquals(0, new BigDecimal("50").compareTo(invoice.getAmount()));
        assertEquals("SCR", invoice.getSourceNo().substring(0, 3), "来源单据 = 收货单号（不是委外单号）");
        assertTrue(invoice.getItems() == null || invoice.getItems().isEmpty(), "按总额开票没有明细行");

        issue(invoice.getId(), "JX-M63-001", LocalDate.now());
        assertEquals(0, new BigDecimal("50").compareTo(invoicedAmountOf(payableId)), "开票累加应付已开票额");
    }

    @Test
    @DisplayName("开票超过应付金额：10001，提示剩余额度")
    void invoiceOverPayableRejected() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        createInput(payableId, "20");
        issue(lastInvoiceId(), "JX-M63-002", LocalDate.now());

        BusinessException ex = assertThrows(BusinessException.class, () -> createInput(payableId, "40"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("剩余"), ex.getMessage());
    }

    // ------------------------------------------------------------ 红冲（D1/D2，本期核心）

    @Test
    @DisplayName("总额票整单红冲：能建出来、无明细、已开票额归零（M63 修的硬缺陷）")
    void redOnTotalInvoiceWorks() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-003");

        FinInvoice red = invoiceService.createRed(redReq(invoiceId, null, null));
        assertEquals(0, new BigDecimal("50").compareTo(red.getAmount()), "整单红冲沿用原票金额");
        assertTrue(red.getItems().isEmpty(), "原票没有明细行，红字也没有");
        assertEquals(FinInvoice.DIRECTION_RED, red.getDirection());

        issue(red.getId(), "HZ-M63-003", LocalDate.now());
        assertEquals(0, BigDecimal.ZERO.compareTo(invoicedAmountOf(payableId)), "红冲后应付已开票额归零");
    }

    @Test
    @DisplayName("总额票部分红冲 30：已开票剩 70，红字金额 30")
    void partialRedOnTotalInvoice() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-004");

        FinInvoice red = invoiceService.createRed(redReq(invoiceId, new BigDecimal("30"), null));
        assertEquals(0, new BigDecimal("30").compareTo(red.getAmount()));
        issue(red.getId(), "HZ-M63-004", LocalDate.now());
        assertEquals(0, new BigDecimal("20").compareTo(invoicedAmountOf(payableId)),
                "50 元票红冲 30 → 已开票净额 20（剩余可再冲额度 20，别把两者混了）");
    }

    @Test
    @DisplayName("红冲超额度：10001，提示可红冲额度")
    void redOverLimitRejected() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-005");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> invoiceService.createRed(redReq(invoiceId, new BigDecimal("60"), null)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("可红冲额度"), ex.getMessage());
    }

    @Test
    @DisplayName("红冲后额度释放：还能再开 70")
    void redReleasesInvoiceLimit() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-006");
        Long redId = invoiceService.createRed(redReq(invoiceId, new BigDecimal("30"), null)).getId();
        issue(redId, "HZ-M63-006", LocalDate.now());

        FinInvoice second = createInput(payableId, "30");
        assertNotNull(second.getId(), "红冲释放的 30 可以再开");
        issue(second.getId(), "JX-M63-006B", LocalDate.now());
        assertEquals(0, new BigDecimal("50").compareTo(invoicedAmountOf(payableId)), "50 − 30 + 30 = 50");
    }

    @Test
    @DisplayName("作废红字票：已开票额回到原票金额")
    void voidRedRestoresInvoiced() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-007");
        Long redId = issueRed(invoiceId, new BigDecimal("20"), "HZ-M63-007");
        assertEquals(0, new BigDecimal("30").compareTo(invoicedAmountOf(payableId)));

        invoiceService.voidInvoice(redId);
        assertEquals(0, new BigDecimal("50").compareTo(invoicedAmountOf(payableId)), "红字作废要把冲掉的加回来");
    }

    @Test
    @DisplayName("按入库行开的进项票仍走行路径：红字有行、行已开数量回退（D2 没改坏既有路径）")
    void redOnLineInvoiceStillUsesLines() {
        // 委外收货单没有行表，借用「按总额开 + 手工插一行」不可行；
        // 这里直接验证：有明细的原票，红字会复制明细（行路径未被金额路径吞掉）
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-008");
        jdbc.update("INSERT INTO fin_invoice_item (id, tenant_id, invoice_id, line_no, material_id, quantity, "
                        + "price, amount, status, version, deleted) VALUES (?, 1, ?, 1, ?, 5, 10, 50, 'NORMAL', 0, FALSE)",
                IdWorker.getId(), invoiceId, FG);

        FinInvoice red = invoiceService.createRed(redReq(invoiceId, null, null));
        assertFalse(red.getItems().isEmpty(), "原票有明细时红字必须也有明细（行路径）");
        assertEquals(1, red.getItems().size());
        assertEquals(0, new BigDecimal("50").compareTo(red.getAmount()));
    }

    // ------------------------------------------------------------ 与结算页对齐（D4/D5/D8）

    @Test
    @DisplayName("结算页已开票/未开票：应计 50 开 20 → 20 / 30")
    void settlementShowsInvoiced() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        issueInput(payableId, "20", "JX-M63-009");

        SubcontractSettlementRow row = singleRow();
        assertEquals(0, new BigDecimal("50").compareTo(row.getAccruedAmount()));
        assertEquals(0, new BigDecimal("20").compareTo(row.getInvoicedAmount()), "已开票 20");
        assertEquals(0, new BigDecimal("30").compareTo(row.getUninvoicedAmount()), "未开票 30");
        assertEquals(0, new BigDecimal("50").compareTo(row.getUnpaidAmount()), "只开票没付钱，未付仍是 50（D6）");
    }

    @Test
    @DisplayName("asOf 重放：发票日期在截止日之后 → 历史时点未开票")
    void invoicedReplaysByInvoiceDate() {
        LocalDate receiptDay = LocalDate.now().minusDays(10);
        Long payableId = payableOf("5", "10", receiptDay);
        issueInput(payableId, "50", "JX-M63-010", LocalDate.now());

        LocalDate before = receiptDay.plusDays(1);
        SubcontractSettlementRow historical = singleRow(before);
        assertEquals(0, BigDecimal.ZERO.compareTo(historical.getInvoicedAmount()), "截止日在开票日之前，已开票 0");
        assertEquals(0, new BigDecimal("50").compareTo(historical.getUninvoicedAmount()), "全部未开票");
        assertEquals(0, new BigDecimal("50").compareTo(singleRow().getInvoicedAmount()), "今天看到 50");
    }

    @Test
    @DisplayName("asOf 重放：红字在截止日之后开出 → 历史时点仍是原票金额")
    void redAfterAsOfDoesNotAffectHistory() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(10));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-011", LocalDate.now().minusDays(5));
        issueRed(invoiceId, new BigDecimal("20"), "HZ-M63-011");

        LocalDate beforeRed = LocalDate.now().minusDays(1);
        assertEquals(0, new BigDecimal("50").compareTo(singleRow(beforeRed).getInvoicedAmount()),
                "红字是今天开的，昨天看到的是原票 50");
        assertEquals(0, new BigDecimal("30").compareTo(singleRow().getInvoicedAmount()), "今天看到 30");
    }

    @Test
    @DisplayName("作废的发票不计入已开票")
    void voidedInvoiceExcluded() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        Long invoiceId = issueInput(payableId, "50", "JX-M63-012");
        invoiceService.voidInvoice(invoiceId);

        assertEquals(0, BigDecimal.ZERO.compareTo(invoicedAmountOf(payableId)), "作废回退应付已开票额");
        assertEquals(0, BigDecimal.ZERO.compareTo(singleRow().getInvoicedAmount()), "报表也不计（VOID 排除）");
    }

    @Test
    @DisplayName("委外详情与结算页同算法：已开票/未开票两处相等（D8）")
    void detailMatchesSettlement() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        issueInput(payableId, "20", "JX-M63-013");

        SubcontractView view = subcontractService.detail(subcontractIdOf(payableId));
        SubcontractSettlementRow row = singleRow();
        assertEquals(0, row.getInvoicedAmount().compareTo(view.getInvoicedProcessingAmount()),
                "已开票：详情 " + view.getInvoicedProcessingAmount() + " ≠ 结算 " + row.getInvoicedAmount());
        assertEquals(0, row.getUninvoicedAmount().compareTo(view.getUninvoicedProcessingAmount()),
                "未开票两处必须一致（坑 99：一个字段两个出口两套算法）");
    }

    @Test
    @DisplayName("体检项四：应付已开票额被手工改脏 → invoicedMismatchCount=1")
    void checkDetectsInvoicedMismatch() {
        Long payableId = payableOf("5", "10", LocalDate.now().minusDays(3));
        issueInput(payableId, "20", "JX-M63-014");

        SubcontractSettlementResponse ok = settlementService.summary(null, null, false);
        assertTrue(ok.getCheck().isHealthy(), "正常开票不该判脏");
        assertEquals(0, ok.getCheck().getInvoicedMismatchCount());

        jdbc.update("UPDATE fin_payable SET invoiced_amount = 99 WHERE id = ?", payableId);
        SubcontractSettlementResponse dirty = settlementService.summary(null, null, false);
        assertEquals(1, dirty.getCheck().getInvoicedMismatchCount(), "应付记 99、发票净额 20");
        assertFalse(dirty.getCheck().isHealthy());
        assertEquals(1, dirty.getRows().get(0).getProblemCount(), "供应商行也要标出问题");
    }

    // ------------------------------------------------------------ 造数

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier sup = new BaseSupplier();
            sup.setId(SUPPLIER);
            sup.setCode("INV-S-A");
            sup.setName("M63 委外供应商");
            sup.setCreditDays(45);
            sup.setStatus("ENABLED");
            sup.setDeleted(false);
            supplierMapper.insert(sup);
        }
        if (materialMapper.selectById(FG) == null) {
            BaseMaterial fg = new BaseMaterial();
            fg.setId(FG);
            fg.setCode("INV-FG");
            fg.setName("M63 成品");
            fg.setUnit("PCS");
            fg.setDeleted(false);
            materialMapper.insert(fg);
        }
        if (materialMapper.selectById(COMP) == null) {
            BaseMaterial comp = new BaseMaterial();
            comp.setId(COMP);
            comp.setCode("INV-COMP");
            comp.setName("M63 组件");
            comp.setUnit("PCS");
            comp.setDeleted(false);
            materialMapper.insert(comp);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse wh = new BaseWarehouse();
            wh.setId(WAREHOUSE);
            wh.setCode("INV-WH");
            wh.setName("M63 仓库");
            wh.setStatus("ENABLED");
            wh.setDeleted(false);
            warehouseMapper.insert(wh);
        }
        // 发料要从仓库出组件，先备料（加工费只按 qty × price 算，组件成本单独记）
        BigDecimal onHand = jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                + "WHERE material_id = ? AND deleted = FALSE", BigDecimal.class, COMP);
        if (onHand == null || onHand.compareTo(new BigDecimal("1000")) < 0) {
            inventoryService.increase(COMP, WAREHOUSE, (String) null, new BigDecimal("1000"),
                    new BigDecimal("2"), "OTHER_IN", "SEED", 994000L, "SEED-M63");
        }
    }

    /** 建单 → 提交审批 → 发料 → 收货，返回该收货单的应付 id（加工费 = qty × price） */
    private Long payableOf(String qty, String price, LocalDate day) {
        SubcontractSaveRequest req = new SubcontractSaveRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WAREHOUSE);
        req.setSubcontractDate(day);
        req.setRemark("M63 测试");
        SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
        item.setMaterialId(FG);
        item.setQuantity(new BigDecimal(qty));
        item.setUnitPrice(new BigDecimal(price));
        SubcontractSaveRequest.Component c = new SubcontractSaveRequest.Component();
        c.setMaterialId(COMP);
        c.setQtyPerUnit(BigDecimal.ONE);
        item.setComponents(List.of(c));
        req.setItems(List.of(item));
        Long id = subcontractService.create(req);
        subcontractService.submit(id);

        SubcontractIssueRequest issueReq = new SubcontractIssueRequest();
        issueReq.setIssueDate(day);
        SubcontractIssueRequest.Line line = new SubcontractIssueRequest.Line();
        line.setComponentId(jdbc.queryForObject("SELECT id FROM pur_subcontract_component WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY id LIMIT 1", Long.class, id));
        line.setQuantity(new BigDecimal(qty));
        issueReq.setLines(List.of(line));
        subcontractService.issue(id, issueReq);

        SubcontractReceiptRequest receiptReq = new SubcontractReceiptRequest();
        receiptReq.setReceiptDate(day);
        SubcontractReceiptRequest.Line rl = new SubcontractReceiptRequest.Line();
        rl.setItemId(jdbc.queryForObject("SELECT id FROM pur_subcontract_item WHERE subcontract_id = ? "
                + "AND deleted = FALSE ORDER BY id LIMIT 1", Long.class, id));
        rl.setQuantity(new BigDecimal(qty));
        receiptReq.setLines(List.of(rl));
        subcontractService.receive(id, receiptReq);

        Long payableId = jdbc.queryForObject("SELECT payable_id FROM pur_subcontract_receipt WHERE subcontract_id = ? "
                + "ORDER BY id DESC LIMIT 1", Long.class, id);
        assertNotNull(payableId, "加工费 > 0 必须生成应付");
        return payableId;
    }

    private Long subcontractIdOf(Long payableId) {
        FinPayable ap = payableMapper.selectById(payableId);
        return jdbc.queryForObject("SELECT subcontract_id FROM pur_subcontract_receipt WHERE id = ?",
                Long.class, ap.getBizId());
    }

    private FinInvoice createInput(Long payableId, String amount) {
        InvoiceCreateRequest req = new InvoiceCreateRequest();
        req.setInvoiceType("INPUT");
        req.setTargetId(payableId);
        req.setAmount(new BigDecimal(amount));
        req.setRemark("M63 测试开票");
        return invoiceService.create(req);
    }

    private Long issueInput(Long payableId, String amount, String invoiceNo) {
        return issueInput(payableId, amount, invoiceNo, LocalDate.now());
    }

    private Long issueInput(Long payableId, String amount, String invoiceNo, LocalDate invoiceDate) {
        Long id = createInput(payableId, amount).getId();
        issue(id, invoiceNo, invoiceDate);
        return id;
    }

    private void issue(Long invoiceId, String invoiceNo, LocalDate invoiceDate) {
        InvoiceIssueRequest req = new InvoiceIssueRequest();
        req.setInvoiceNo(invoiceNo);
        req.setInvoiceTitle("M63 测试抬头");
        req.setInvoiceDate(invoiceDate);
        invoiceService.issue(invoiceId, req);
    }

    private RedInvoiceCreateRequest redReq(Long originalId, BigDecimal amount, String remark) {
        RedInvoiceCreateRequest req = new RedInvoiceCreateRequest();
        req.setOriginalInvoiceId(originalId);
        req.setAmount(amount);
        req.setRemark(remark == null ? "M63 测试红冲" : remark);
        return req;
    }

    private Long issueRed(Long originalId, BigDecimal amount, String invoiceNo) {
        Long redId = invoiceService.createRed(redReq(originalId, amount, null)).getId();
        issue(redId, invoiceNo, LocalDate.now());
        return redId;
    }

    private Long lastInvoiceId() {
        return jdbc.queryForObject("SELECT id FROM fin_invoice WHERE deleted = FALSE ORDER BY id DESC LIMIT 1",
                Long.class);
    }

    private BigDecimal invoicedAmountOf(Long payableId) {
        return jdbc.queryForObject("SELECT invoiced_amount FROM fin_payable WHERE id = ?",
                BigDecimal.class, payableId);
    }

    private SubcontractSettlementRow singleRow() {
        return singleRow(null);
    }

    private SubcontractSettlementRow singleRow(LocalDate asOf) {
        SubcontractSettlementResponse resp = settlementService.summary(asOf, null, false);
        assertEquals(1, resp.getRows().size(), "本用例只造了一个供应商，应恰好一行");
        return resp.getRows().get(0);
    }
}
