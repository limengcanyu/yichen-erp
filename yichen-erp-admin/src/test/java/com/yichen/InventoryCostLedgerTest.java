package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.CostLedgerLine;
import com.yichen.report.dto.CostLedgerResponse;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.dto.ValuationRow;
import com.yichen.report.service.InventoryCostService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M40 存货成本明细账与结存估值（docs/inventory-cost-ledger-design.md）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>金额方向靠 quantity 符号（正入负出、数量 0 按差额原符号），不按 trans_type 白名单；</li>
 *   <li>结存自己累加，不读 inv_transaction.balance_qty（该列三种语义）；</li>
 *   <li>对账三元：variance = 1405 余额 − 期初 1405 − 流水回放金额；</li>
 *   <li>成本重估行的 unitCost 是 null 不是 0；</li>
 *   <li>asOf 估值与明细账共用流水回放，全发完的批次不出现在估值表。</li>
 * </ul>
 */
class InventoryCostLedgerTest extends PostgresIntegrationTest {

    private static final Long MAT = 880601L;
    private static final Long MAT2 = 880603L;
    private static final Long WH1 = 880602L;
    private static final Long WH2 = 880604L;

    @Autowired private InventoryCostService costService;
    @Autowired private InventoryService inventoryService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private FinanceService financeService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        seedMaterial(MAT, "CL-MAT-A", "明细账测试料");
        seedMaterial(MAT2, "CL-MAT-B", "估值测试料");
        seedWarehouse(WH1, "CL-WH-1", "一号仓");
        seedWarehouse(WH2, "CL-WH-2", "二号仓");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 成本明细账

    @Test
    @DisplayName("无流水：期初与期末全 0、账页为空、台账对比 0")
    void emptyLedgerReturnsZeros() {
        CostLedgerResponse resp = costService.costLedger(MAT, null, null, null, null);

        assertEquals("CL-MAT-A", resp.getMaterialCode());
        assertEquals("明细账测试料", resp.getMaterialName());
        assertEquals(0, resp.getOpeningQty().signum());
        assertEquals(0, resp.getClosingQty().signum());
        assertEquals(0, resp.getClosingAmount().signum());
        assertTrue(resp.getLines().isEmpty());
        assertEquals(0, resp.getQtyDiff().signum());
        assertEquals(0, resp.getAmountDiff().signum());
    }

    @Test
    @DisplayName("入 100×10 再出 30：两行账页、出库单价取移动加权、期末 70/700 与台账一致")
    void ledgerShowsInThenOut() {
        inbound("RK-CL-1", MAT, WH1, "100", "10", "PUR_IN");
        outbound("SD-CL-1", MAT, WH1, "30", "SALE_OUT");

        CostLedgerResponse resp = costService.costLedger(MAT, null, null, null, null);

        assertEquals(2, resp.getLines().size());
        CostLedgerLine in = resp.getLines().get(0);
        assertEquals("IN", in.getDirection());
        assertEquals("采购入库", in.getTransTypeName());
        assertAmount("100", in.getQuantity());
        assertAmount("10", in.getUnitCost());
        assertAmount("1000", in.getCostAmount());
        assertAmount("100", in.getBalanceQty());
        assertAmount("1000", in.getBalanceAmount());

        CostLedgerLine out = resp.getLines().get(1);
        assertEquals("OUT", out.getDirection());
        assertEquals("销售出库", out.getTransTypeName());
        assertAmount("-30", out.getQuantity());
        assertAmount("10", out.getUnitCost());
        assertAmount("-300", out.getCostAmount());
        assertAmount("70", out.getBalanceQty());
        assertAmount("700", out.getBalanceAmount());
        assertAmount("10", out.getBalanceUnitCost());

        assertAmount("70", resp.getClosingQty());
        assertAmount("700", resp.getClosingAmount());
        assertAmount("70", resp.getStockQty());
        assertAmount("700", resp.getStockAmount());
        assertEquals(0, resp.getQtyDiff().signum());
        assertEquals(0, resp.getAmountDiff().signum());
    }

    @Test
    @DisplayName("区间外的流水进期初：from 之前的 100 件只出现在期初，不出现在明细行")
    void openingComesFromEarlierTransactions() {
        inbound("RK-CL-OLD", MAT, WH1, "100", "10", "PUR_IN");
        // 把第一笔推到 60 天前，让默认区间看不到它
        jdbc.update("UPDATE inv_transaction SET trans_time = ? WHERE biz_no = ?",
                Timestamp.valueOf(LocalDateTime.now().minusDays(60)), "RK-CL-OLD");
        inbound("RK-CL-NEW", MAT, WH1, "10", "10", "PUR_IN");

        CostLedgerResponse resp = costService.costLedger(MAT, null, null,
                LocalDate.now().minusDays(30), LocalDate.now());

        assertAmount("100", resp.getOpeningQty());
        assertAmount("1000", resp.getOpeningAmount());
        assertEquals(1, resp.getLines().size());
        assertEquals("RK-CL-NEW", resp.getLines().get(0).getBizNo());
        assertAmount("110", resp.getClosingQty());
        assertAmount("1100", resp.getClosingAmount());
    }

    @Test
    @DisplayName("两次不同价入库后出库：单价取移动加权 12，不是最后一笔 14")
    void weightedAverageAcrossTwoInbounds() {
        inbound("RK-CL-A", MAT, WH1, "100", "10", "PUR_IN");
        inbound("RK-CL-B", MAT, WH1, "100", "14", "PUR_IN");
        outbound("SD-CL-W", MAT, WH1, "100", "SALE_OUT");

        CostLedgerResponse resp = costService.costLedger(MAT, null, null, null, null);

        CostLedgerLine out = resp.getLines().get(2);
        assertAmount("12", out.getUnitCost());
        assertAmount("-1200", out.getCostAmount());
        assertAmount("100", out.getBalanceQty());
        assertAmount("1200", out.getBalanceAmount());
        assertAmount("12", out.getBalanceUnitCost());
    }

    @Test
    @DisplayName("成本重估行：数量 0、方向 ADJUST、单价 null、金额 +200，结存数量不变金额变 1200")
    void costAdjustRowHasNoQuantityAndNoUnitCost() {
        inbound("RK-CL-C", MAT, WH1, "100", "10", "PUR_IN");
        inventoryService.adjustCost(MAT, WH1, null, new BigDecimal("100"),
                new BigDecimal("10"), new BigDecimal("12"), "COST_ADJ", "COST_ADJ",
                9001L, "CA-CL-1", "成本重估");

        CostLedgerResponse resp = costService.costLedger(MAT, null, null, null, null);

        assertEquals(2, resp.getLines().size());
        CostLedgerLine adjust = resp.getLines().get(1);
        assertEquals("ADJUST", adjust.getDirection());
        assertEquals("成本重估", adjust.getTransTypeName());
        assertAmount("0", adjust.getQuantity());
        assertNull(adjust.getUnitCost(), "数量为 0 时单价必须是 null，不能是 0");
        assertAmount("200", adjust.getCostAmount());
        assertAmount("100", adjust.getBalanceQty());
        assertAmount("1200", adjust.getBalanceAmount());
        assertAmount("12", adjust.getBalanceUnitCost());

        assertAmount("100", resp.getClosingQty());
        assertAmount("1200", resp.getClosingAmount());
        // 台账 costPrice 也被重估成 12，所以对账差应当为 0
        assertAmount("1200", resp.getStockAmount());
        assertEquals(0, resp.getAmountDiff().signum());
    }

    @Test
    @DisplayName("仓间调拨一对 ± 流水：合并账页金额不变，按仓库查只看到该仓")
    void transferPairKeepsAmount() {
        inbound("RK-CL-T", MAT, WH1, "100", "10", "PUR_IN");
        // 调拨 = 转出 + 转入，两条流水（InventoryService 不提供组合方法，由 InvTransferService 拼）
        outbound("TF-CL-1", MAT, WH1, "40", "INV_TRANSFER");
        inbound("TF-CL-2", MAT, WH2, "40", "10", "INV_TRANSFER");

        CostLedgerResponse merged = costService.costLedger(MAT, null, null, null, null);
        assertEquals(3, merged.getLines().size());
        assertAmount("100", merged.getClosingQty());
        assertAmount("1000", merged.getClosingAmount());
        assertEquals(0, merged.getAmountDiff().signum(), "调拨一进一出，金额净额不变");

        CostLedgerResponse wh2 = costService.costLedger(MAT, WH2, null, null, null);
        assertEquals(1, wh2.getLines().size());
        assertEquals("TF-CL-2", wh2.getLines().get(0).getBizNo());
        assertAmount("40", wh2.getClosingQty());
        assertAmount("400", wh2.getClosingAmount());
        assertAmount("400", wh2.getStockAmount());
        assertEquals(0, wh2.getAmountDiff().signum());
    }

    @Test
    @DisplayName("物料不存在报 10004，开始日晚于结束日报 10001")
    void ledgerRejectsBadArguments() {
        BusinessException notFound = assertThrows(BusinessException.class,
                () -> costService.costLedger(987654321L, null, null, null, null));
        assertEquals(10004, notFound.getCode());

        BusinessException badRange = assertThrows(BusinessException.class,
                () -> costService.costLedger(MAT, null, null, LocalDate.now(), LocalDate.now().minusDays(1)));
        assertEquals(10001, badRange.getCode());
    }

    // ------------------------------------------------------------------ 结存估值

    @Test
    @DisplayName("入库 + 1405 记账凭证：估值合计 = 1405 余额，variance 0、balanced true")
    void valuationReconcilesWithGl() {
        inbound("RK-CL-V", MAT2, WH1, "100", "10", "PUR_IN");
        // 模拟采购入库审核时的自动记账：借 1405 / 贷 1002
        voucher("TEST_LEDGER", 4001L, "CL-V-1", "1000");

        ValuationResponse resp = costService.valuation(null, null, null);

        assertEquals(1, resp.getRows().size());
        ValuationRow row = resp.getRows().get(0);
        assertAmount("100", row.getQty());
        assertAmount("0", row.getQcQty());
        assertAmount("0", row.getBlockedQty());
        assertAmount("100", row.getTotalQty());
        assertAmount("10", row.getUnitCost());
        assertAmount("1000", row.getAmount());

        assertAmount("100", resp.getTotalQty());
        assertAmount("1000", resp.getTotalAmount());
        assertAmount("1000", resp.getGlAmount());
        assertAmount("0", resp.getOpeningGlAmount());
        assertAmount("0", resp.getVariance());
        assertTrue(resp.isBalanced());
    }

    @Test
    @DisplayName("录过期初 1405 后仍平：variance 要把期初 1405 减掉（三元恒等式）")
    void valuationIncludesOpeningVoucher() {
        // 期初余额：借 1405 500 / 贷 4001 500（M34 的 biz_type=OPENING、biz_id=0）
        voucher("OPENING", 0L, "期初-2026-01", "500");
        inbound("RK-CL-O", MAT2, WH1, "100", "10", "PUR_IN");
        // 模拟采购入库审核时的自动记账：借 1405 / 贷 1002
        voucher("TEST_LEDGER", 4002L, "CL-O-1", "1000");

        ValuationResponse resp = costService.valuation(null, null, null);

        assertAmount("1000", resp.getTotalAmount());
        assertAmount("1500", resp.getGlAmount());
        assertAmount("500", resp.getOpeningGlAmount());
        assertAmount("0", resp.getVariance(), "只算 gl − total 会得到 500，必须再把期初 1405 减掉");
        assertTrue(resp.isBalanced());
    }

    @Test
    @DisplayName("调拨入库本来就不记账：单列「不记账（中性）」桶，真正差异仍为 0")
    void valuationSeparatesUnbookedProduction() {
        inbound("RK-CL-M", MAT2, WH1, "100", "10", "PUR_IN");
        voucher("TEST_LEDGER", 4003L, "CL-M-1", "1000");
        // 调拨入库：有库存与流水，但没有（也不该有）1405 凭证。
        // M42 之后盘点（CHECK_IN）与手工修正（OTHER_IN）都已记账，非白名单只剩调拨与状态转移——
        // 它们成对 ±、合计恒 0，M56 起归入「不记账（中性）」桶
        inventoryService.increase(MAT2, WH1, (String) null, new BigDecimal("50"), new BigDecimal("8"),
                "TRANSFER_IN", "TRANSFER", 9101L, "TF-CL-1", null, null);

        ValuationResponse resp = costService.valuation(null, null, null);

        assertAmount("150", resp.getTotalQty());
        assertAmount("1400", resp.getTotalAmount(), "1000（采购）+ 400（完工）");
        assertAmount("1000", resp.getBookedAmount(), "只有采购入库进了总账");
        // M56：调拨一对腿成对 ±、合计恒 0，属于「不记账」而不是「应记未记」，
        // 若仍算漏账，财务每次打开估值页都要重新判断一笔结构性假缺口
        assertAmount("400", resp.getNeutralAmount(), "调拨入库 50×8 落进中性桶");
        assertAmount("0", resp.getUnbookedAmount(), "调拨不该被报成漏账");
        assertAmount("0", resp.getBookedVariance(), "已记账业务与 1405 完全对上");
        assertTrue(resp.isBalanced(), "未记账业务不该被算成「不平」");
        assertAmount("-400", resp.getVariance(), "全口径差异等于未记账业务金额");
    }

    @Test
    @DisplayName("已发完的批次不进表格，但其中只有出库凭证的金额仍计入汇总（调拨腿进中性桶）")
    void zeroQtyBatchStaysOutOfRowsButInTotals() {
        // 调拨入库 50@8：非白名单，不进总账
        // （M41 后 MES_IN、M42 后 CHECK_IN / OTHER_IN 都已进白名单，这里只能用调拨）
        inventoryService.increase(MAT2, WH1, (String) null, new BigDecimal("50"), new BigDecimal("8"),
                "TRANSFER_IN", "TRANSFER", 9200L, "TF-CL-Z", null, null);
        // 重估到 10：白名单 +100
        inventoryService.adjustCost(MAT2, WH1, null, new BigDecimal("50"),
                new BigDecimal("8"), new BigDecimal("10"), "COST_ADJ", "COST_ADJ", 9201L, "CA-CL-Z", "重估");
        // 全部出库：白名单 −500
        inventoryService.decrease(MAT2, WH1, null, new BigDecimal("50"),
                "SALE_OUT", "SALES_DELIVERY", 9202L, "SD-CL-Z");

        ValuationResponse resp = costService.valuation(null, null, null);

        assertEquals(0, resp.getLineCount(), "批次已发完，不进表格");
        assertAmount("0", resp.getTotalQty());
        assertAmount("0", resp.getTotalAmount(), "入库 400 + 重估 100 − 出库 500");
        assertAmount("-400", resp.getBookedAmount(), "重估 +100 与出库 −500 都是已记账业务");
        assertAmount("400", resp.getNeutralAmount(), "调拨入库 50×8 落进中性桶（M56）");
        assertAmount("0", resp.getUnbookedAmount(), "调拨不算漏账（M56）");
        assertAmount("400", resp.getBookedVariance(), "总账是空的，已记账净额 −400，差 400");
        assertFalse(resp.isBalanced());
    }

    @Test
    @DisplayName("asOf 早于任何流水：行数为 0、合计 0，不读实时台账")
    void valuationAsOfBeforeAnyMovementIsEmpty() {
        inbound("RK-CL-AOF", MAT2, WH1, "100", "10", "PUR_IN");

        ValuationResponse past = costService.valuation(LocalDate.now().minusDays(10), null, null);
        assertTrue(past.getRows().isEmpty());
        assertAmount("0", past.getTotalAmount());

        ValuationResponse today = costService.valuation(null, null, null);
        assertEquals(1, today.getRows().size());
        assertAmount("1000", today.getTotalAmount());
    }

    @Test
    @DisplayName("全部发完的批次不出现在估值表（HAVING total_qty <> 0）")
    void valuationExcludesFullyIssuedBatch() {
        inbound("RK-CL-F", MAT2, WH1, "10", "10", "PUR_IN");
        outbound("SD-CL-F", MAT2, WH1, "10", "SALE_OUT");

        ValuationResponse resp = costService.valuation(null, null, null);

        assertTrue(resp.getRows().isEmpty(), "台账行还在但数量为 0，估值表不该列出来");
        assertAmount("0", resp.getTotalAmount());
    }

    @Test
    @DisplayName("估值按仓库过滤，且明细账与估值对同一物料同一仓库口径一致")
    void valuationFiltersByWarehouse() {
        inbound("RK-CL-W1", MAT2, WH1, "100", "10", "PUR_IN");
        inbound("RK-CL-W2", MAT2, WH2, "50", "20", "PUR_IN");

        ValuationResponse all = costService.valuation(null, null, MAT2);
        assertEquals(2, all.getRows().size());
        assertAmount("150", all.getTotalQty());
        assertAmount("2000", all.getTotalAmount());

        ValuationResponse wh2 = costService.valuation(null, WH2, MAT2);
        assertEquals(1, wh2.getRows().size());
        assertAmount("50", wh2.getRows().get(0).getTotalQty());
        assertAmount("20", wh2.getRows().get(0).getUnitCost());
        assertAmount("1000", wh2.getTotalAmount());

        CostLedgerResponse ledger = costService.costLedger(MAT2, WH2, null, null, null);
        assertAmount(wh2.getRows().get(0).getTotalQty().toPlainString(), ledger.getClosingQty());
        assertAmount(wh2.getRows().get(0).getAmount().toPlainString(), ledger.getClosingAmount());
    }

    // ------------------------------------------------------------------ helpers

    private void seedMaterial(Long id, String code, String name) {
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    private void seedWarehouse(Long id, String code, String name) {
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(id);
        warehouse.setCode(code);
        warehouse.setName(name);
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }

    private void inbound(String bizNo, Long materialId, Long warehouseId, String qty, String price, String transType) {
        inventoryService.increase(materialId, warehouseId, (String) null, new BigDecimal(qty), new BigDecimal(price),
                transType, "TEST_IN", 1L, bizNo, null, null);
    }

    private void outbound(String bizNo, Long materialId, Long warehouseId, String qty, String transType) {
        inventoryService.decrease(materialId, warehouseId, (String) null, new BigDecimal(qty),
                transType, "TEST_OUT", 1L, bizNo);
    }

    /** 造一张两行凭证：借 subjectCode / 贷 1002（期初用 4001 当对方科目） */
    private void voucher(String bizType, Long bizId, String bizNo, String amount) {
        String credit = "OPENING".equals(bizType) ? "4001" : "1002";
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizId);
        req.setBizNo(bizNo);
        req.setVoucherDate(LocalDate.now());
        req.setRemark("M40 测试凭证");
        req.setLines(List.of(
                line("借：库存商品", "1405", new BigDecimal(amount), null),
                line("贷：对方科目", credit, null, new BigDecimal(amount))));
        financeService.post(req);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private static void assertAmount(String expected, BigDecimal actual, String message) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + "：") + "期望 " + expected + " 实际 " + actual.toPlainString());
    }
}
