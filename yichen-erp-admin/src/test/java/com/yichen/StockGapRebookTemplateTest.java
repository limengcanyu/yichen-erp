package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.StockGapRebookRequest;
import com.yichen.report.dto.StockGapRebookResult;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.service.StockGapRebookService;
import com.yichen.report.service.VoucherGapService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M132 缺口重记账的「族 + 流水类型」模板（{@code docs/stock-gap-rebook-template-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>模板键是<b>族</b>（{@code VoucherGapRow.family}），不是台账行的 {@code bizType}——
 *       后者取流水侧，生产族拿到的是 {@code MES_WORK_ORDER}，按它查表永远命中不了；</li>
 *   <li>生产族<b>一个工单出两张</b>：领料 {@code 借5001/贷1405}、完工 {@code 借1405/贷5001}，
 *       一段净额为 0 时只出另一张（并单独计 {@code skippedZeroAmount}）；</li>
 *   <li>方向由<b>类型</b>定、盘点的方向由<b>净额符号</b>定（流水 {@code cost_amount} 恒为正，坑 44）；</li>
 *   <li>多行族（销售退货四行、委外收货三行）与未登记类型一律拒绝修——只补一半比不补更糟。</li>
 * </ul>
 */
class StockGapRebookTemplateTest extends PostgresIntegrationTest {

    private static final Long MAT = 881101L;
    private static final Long WH = 881102L;
    private static final LocalDate TODAY = LocalDate.now();
    private static final long BIZ_LO = 881100L;
    private static final long BIZ_HI = 881199L;
    private static final AtomicLong TX_ID = new AtomicLong(881_100_000L);

    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper lineMapper;
    @Autowired private VoucherGapService gapService;
    @Autowired private StockGapRebookService rebookService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MAT);
        jdbc.update("DELETE FROM fin_voucher_line WHERE voucher_id IN "
                + "(SELECT id FROM fin_voucher WHERE biz_id BETWEEN -? AND ?)", BIZ_HI, BIZ_HI);
        jdbc.update("DELETE FROM fin_voucher WHERE biz_id BETWEEN -? AND ?", BIZ_HI, BIZ_HI);
        seedMaterial();
        seedWarehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 生产族拆两张

    @Test
    @DisplayName("1 生产领料：MES_OUT 命中 PROD_ISSUE 模板，借 5001 贷 1405")
    void prodIssueSplitVoucher() {
        String docNo = "M132-PROD-1";
        long bizId = 881110L;
        flow("MES_OUT", "MES_ISSUE", bizId, docNo, "10", "300");

        VoucherGapRow before = row(docNo);
        assertEquals(VoucherGapService.MISSING, before.getStatus());
        assertEquals("MES_ISSUE", before.getBizType(), "台账行带的是流水侧 bizType（这正是 M131 键错位的根因）");
        assertEquals("PRODUCTION", before.getFamily());
        assertTrue(before.getRepairable(), "生产族领料应当可修");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());
        assertAmount("300", result.getRepairedAmount());

        FinVoucher voucher = rebookedVoucher(docNo, "PROD_ISSUE");
        assertNotNull(voucher, "领料凭证必须落库（模板键是族，不是 bizType）");
        assertAmounts(voucher, "5001", "1405", "300");
        assertEquals(bizId, voucher.getBizId(), "新凭证落回原单据 biz_id");
    }

    @Test
    @DisplayName("2 生产完工：MES_IN 命中 PROD_RECEIPT 模板，借 1405 贷 5001")
    void prodReceiptSplitVoucher() {
        String docNo = "M132-PROD-2";
        flow("MES_IN", "MES_WORK_ORDER", 881120L, docNo, "20", "500");

        assertTrue(row(docNo).getRepairable());
        assertEquals(1L, rebook(List.of(docNo)).getRepaired());

        FinVoucher voucher = rebookedVoucher(docNo, "PROD_RECEIPT");
        assertNotNull(voucher);
        assertAmounts(voucher, "1405", "5001", "500");
    }

    @Test
    @DisplayName("3 同一工单领料 + 完工：出两张凭证、各自科目，台账归零")
    void prodMixedCreatesTwoVouchers() {
        String docNo = "M132-PROD-3";
        long bizId = 881130L;
        flow("MES_OUT", "MES_ISSUE", bizId, docNo, "10", "300");
        flow("MES_IN", "MES_WORK_ORDER", bizId, docNo, "20", "500");

        VoucherGapRow before = row(docNo);
        assertEquals(2, before.getInvLineCount(), "台账行数是该单的流水条数（领料 + 完工两条）");
        assertAmount("200", before.getInvAmount(), "领料 −300 + 完工 +500");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(2L, result.getRepaired(), "一张单两种业务 → 两张凭证：" + result.getMessage()
                + " / " + result.getItems());
        assertAmount("800", result.getRepairedAmount(), "300 + 500");

        assertAmounts(rebookedVoucher(docNo, "PROD_ISSUE"), "5001", "1405", "300");
        assertAmounts(rebookedVoucher(docNo, "PROD_RECEIPT"), "1405", "5001", "500");

        VoucherGapResponse after = gapService.reconcile(TODAY, null, 1000);
        assertTrue(after.getRows().stream().noneMatch(r -> docNo.equals(r.getBizNo())),
                "补完缺口必须消失：" + after.getRows());
    }

    @Test
    @DisplayName("4 一段净额为 0：只出另一张，0 金额单独计数不当成已修")
    void prodZeroPartSkipped() {
        String docNo = "M132-PROD-4";
        long bizId = 881140L;
        flow("MES_OUT", "MES_ISSUE", bizId, docNo, "10", "300");
        flow("MES_IN", "MES_WORK_ORDER", bizId, docNo, "20", "0");

        StockGapRebookResult result = rebook(List.of(docNo));
        assertEquals(1L, result.getRepaired(), result.getMessage());
        assertEquals(1L, result.getSkippedZeroAmount(), "完工段净额 0，单独计数（坑 45）");
        assertEquals(0L, result.getFailed());

        assertNotNull(rebookedVoucher(docNo, "PROD_ISSUE"));
        assertNull(rebookedVoucher(docNo, "PROD_RECEIPT"), "0 金额不许写凭证");
    }

    // ---------------------------------------------------------------- 方向

    @Test
    @DisplayName("5 采购退货：借 2202 贷 1405（方向来自类型，不是金额符号）")
    void purchaseReturnDirection() {
        String docNo = "M132-PR-1";
        flow("PUR_RET", "PURCHASE_RETURN", 881150L, docNo, "5", "60");

        assertTrue(row(docNo).getRepairable());
        assertEquals(1L, rebook(List.of(docNo)).getRepaired());
        assertAmounts(rebookedVoucher(docNo, "PURCHASE_RETURN"), "2202", "1405", "60");
    }

    @Test
    @DisplayName("6 盘点盘亏：CHECK_OUT 净额为负 → 借 6602 贷 1405（固定方向会把盘亏记成盘盈）")
    void invCheckLossBySign() {
        String docNo = "M132-CHK-1";
        flow("CHECK_OUT", "INV_CHECK", 881160L, docNo, "3", "120");

        VoucherGapRow before = row(docNo);
        assertAmount("-120", before.getInvAmount());
        assertTrue(before.getRepairable());
        assertEquals(1L, rebook(List.of(docNo)).getRepaired());
        assertAmounts(rebookedVoucher(docNo, "INV_CHECK"), "6602", "1405", "120");
    }

    @Test
    @DisplayName("7 委外发料与委外退料：两张单分别借 1408 / 借 1405")
    void subconIssueAndReturn() {
        String issueDoc = "M132-SC-1";
        String returnDoc = "M132-SC-2";
        flow("SUBCON_OUT", "PURCHASE_SUBCONTRACT_ISSUE", 881170L, issueDoc, "4", "60");
        flow("SUBCON_RET", "PURCHASE_SUBCONTRACT_RETURN", 881171L, returnDoc, "2", "30");

        StockGapRebookResult result = rebook(List.of(issueDoc, returnDoc));
        assertEquals(2L, result.getRepaired(), result.getMessage() + " / " + result.getItems());

        assertAmounts(rebookedVoucher(issueDoc, "PURCHASE_SUBCONTRACT_ISSUE"), "1408", "1405", "60");
        assertAmounts(rebookedVoucher(returnDoc, "PURCHASE_SUBCONTRACT_RETURN"), "1405", "1408", "30");
    }

    // ---------------------------------------------------------------- 多行族与刻意不登记

    /**
     * M134 起销售退货/委外收货<b>已登记</b>多行模板（原先被刻意排除）。这个用例改成锁住两件事：
     * ① 两族的流水类型都能命中模板；② <b>单据查不到时不能凭空补</b>——模板在、单据不在，仍是失败而不是瞎补一张。
     */
    @Test
    @DisplayName("8 多行族已登记；单据查不到时不凭空补，成本重估仍刻意不登记")
    void docLinesFamiliesRegisteredButNeedDoc() {
        String saleRet = "M132-SR-1";
        String subconIn = "M132-SC-3";
        flow("SALE_RET", "SALES_RETURN", 881180L, saleRet, "2", "50");
        flow("SUBCON_IN", "PURCHASE_SUBCONTRACT_RECEIPT", 881181L, subconIn, "1", "80");

        assertTrue(StockGapRebookService.hasDocLines("SALES_RETURN"), "销售退货的四行口径已登记（M134）");
        assertTrue(StockGapRebookService.hasDocLines("PURCHASE_SUBCONTRACT_RECEIPT"), "委外收货三行已登记（M134）");
        assertFalse(StockGapRebookService.hasDocLines("COST_ADJUST"), "成本重估仍刻意不登记（走重估页补账）");
        assertFalse(StockGapRebookService.hasTemplate("COST_ADJUST", Set.of("COST_ADJ")), "两行模板也不该收成本重估");

        // 本用例没造单据（只有流水）：给按钮但在重记账时拒绝，不能拿流水金额硬拼一张多行凭证
        assertTrue(row(saleRet).getRepairable(), "模板登记后应给出修复入口");
        StockGapRebookResult result = rebook(List.of(saleRet, subconIn));
        assertEquals(0L, result.getRepaired(), "没有单据就不该落凭证：" + result.getItems());
        assertEquals(2L, result.getFailed());
        assertTrue(result.getItems().stream().allMatch(i -> i.getReason() != null
                && i.getReason().contains("查不到")), result.getItems().toString());
    }

    @Test
    @DisplayName("9 未覆盖的流水类型整体拒绝：一张单只补一半比不补更糟")
    void unregisteredTransTypeRejected() {
        assertTrue(StockGapRebookService.hasTemplate("PRODUCTION", Set.of("MES_IN", "MES_OUT")),
                "生产族两种类型各自成张，都登记过");
        assertTrue(StockGapRebookService.matchTemplates("PURCHASE_RECEIVE", Set.of("PUR_IN", "SALE_OUT")).isEmpty(),
                "采购入库单里混进销售出库类型 → 整体拒绝");
        assertFalse(StockGapRebookService.hasTemplate("SALES_RETURN", Set.of("SALE_RET")),
                "销售退货族刻意不登记");
        assertTrue(StockGapRebookService.matchTemplates("PRODUCTION", Set.of()).isEmpty(),
                "拿不到流水类型时不许猜");
    }

    // ---------------------------------------------------------------- 辅助

    /** 出库类流水：真机上 quantity 记<b>负数</b>，台账 {@code SIGNED_AMOUNT} 与重记账都按它判方向 */
    private static final Set<String> OUT_TYPES = Set.of("MES_OUT", "SALE_OUT", "SUBCON_OUT", "PUR_RET",
            "CHECK_OUT", "OTHER_OUT", "SALE_RET", "SERIAL_SCRAP");

    /** 直接插一条库存流水：不碰库存台账，只给对账与重记账用（入正出负，同 InventoryService 口径） */
    private void flow(String transType, String bizType, long bizId, String bizNo, String qty, String cost) {
        BigDecimal quantity = new BigDecimal(qty);
        if (OUT_TYPES.contains(transType) && quantity.signum() > 0) {
            quantity = quantity.negate();
        }
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, version, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, deleted, "
                        + "trans_time, created_time) "
                        + "VALUES (?, 1, 0, ?, ?, 'DEFAULT', ?, ?, ?, ?, ?, ?, 0, FALSE, now(), now())",
                TX_ID.incrementAndGet(), MAT, WH, transType, bizType, bizId, bizNo,
                quantity, new BigDecimal(cost));
    }

    private StockGapRebookResult rebook(List<String> docNos) {
        StockGapRebookRequest request = new StockGapRebookRequest();
        request.setAsOf(TODAY);
        request.setDocNos(docNos);
        return rebookService.rebook(request);
    }

    private VoucherGapRow row(String bizNo) {
        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        return gap.getRows().stream()
                .filter(r -> bizNo.equals(r.getBizNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("台账里没有 " + bizNo + "：" + gap.getRows()));
    }

    /** 同一张单可能有两张重记账凭证：单号相同，只能靠 biz_type 区分（biz_no 只有 32 字符，拼不下类型名） */
    private FinVoucher rebookedVoucher(String docNo, String voucherBizType) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizNo, docNo + StockGapRebookService.REBOOK_SUFFIX)
                .eq(FinVoucher::getBizType, voucherBizType)
                .last("LIMIT 1"));
    }

    private List<FinVoucherLine> refLines(FinVoucher voucher) {
        return lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .orderByAsc(FinVoucherLine::getLineNo));
    }

    private void assertAmounts(FinVoucher voucher, String debitSubject, String creditSubject, String amount) {
        assertNotNull(voucher, "重记账凭证必须落库");
        assertEquals("POSTED", voucher.getStatus());
        List<FinVoucherLine> lines = refLines(voucher);
        assertEquals(2, lines.size(), "模板只出两行：" + lines);
        assertEquals(debitSubject, lines.get(0).getSubjectCode(), "借方科目");
        assertEquals(creditSubject, lines.get(1).getSubjectCode(), "贷方科目");
        assertAmount(amount, lines.get(0).getDebitAmount(), "借方金额");
        assertAmount(amount, lines.get(1).getCreditAmount(), "贷方金额");
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private void assertAmount(String expected, BigDecimal actual, String message) {
        BigDecimal want = new BigDecimal(expected);
        assertNotNull(actual, message);
        assertEquals(0, want.compareTo(actual), (message == null ? "" : message + "：")
                + "期望 " + expected + "，实际 " + (actual == null ? "null" : actual.toPlainString()));
    }

    private void seedMaterial() {
        if (materialMapper.selectById(MAT) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(MAT);
        material.setCode("M132-MAT");
        material.setName("模板重记账测试料");
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private void seedWarehouse() {
        if (warehouseMapper.selectById(WH) != null) {
            return;
        }
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(WH);
        warehouse.setCode("M132-WH");
        warehouse.setName("模板重记账测试仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
