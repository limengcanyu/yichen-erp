package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.ProductionBackfillService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M41 生产领料 / 完工入库记账（见 docs/production-cost-voucher-design.md）。
 *
 * <p>核心口径：
 * <ul>
 *   <li>方向只看库存增减：入库借 1405 贷 5001，出库借 5001 贷 1405；退料走入库方向；</li>
 *   <li>金额直接取流水 cost_amount，不重算（C4）；</li>
 *   <li>幂等键是 MES 记录 id，不是流水 id（C3）；</li>
 *   <li>金额 0 不记凭证但库存照常动（C5）；关账整单回滚（C6/C7）。</li>
 * </ul>
 */
class ProductionVoucherTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 881001L;
    private static final Long WAREHOUSE = 881002L;
    private static final String APP_KEY = "ak_prod_voucher_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private FinPeriodService periodService;
    @Autowired private ProductionBackfillService backfillService;
    @Autowired private InventoryCostService costService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("PV-MAT");
            material.setName("生产记账测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("PV-WH");
            warehouse.setName("生产记账测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("完工入库：借 1405 库存商品 / 贷 5001 生产成本")
    void inboundPostsReceiptVoucher() {
        StockWriteResponse resp = inbound("PV-IN-1", "10", "5", null, "PV-IN-1");
        assertEquals(0, new BigDecimal("50").compareTo(resp.getCostAmount()));

        Map<String, Object> voucher = oneVoucher("PROD_RECEIPT");
        assertEquals("PV-IN-1", voucher.get("biz_no"), "凭证 biz_no 用外部单号");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "50.0000", "5001", "-50.0000"));
    }

    @Test
    @DisplayName("领料出库：借 5001 生产成本 / 贷 1405 库存商品")
    void outboundPostsIssueVoucher() {
        // 先建结存：采购入库 100@10，凭证走既有采购链路，与本次断言无关
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("100"),
                new BigDecimal("10"), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-PUR-1",
                (QualityTag) null, (String) null);

        StockWriteResponse resp = outbound("PV-OUT-1", "4");
        assertEquals(0, new BigDecimal("40").compareTo(resp.getCostAmount()), "出库按结存成本 10×4");

        Map<String, Object> voucher = oneVoucher("PROD_ISSUE");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("5001", "40.0000", "1405", "-40.0000"));
    }

    @Test
    @DisplayName("退料走入库方向：bizType 是 PROD_RETURN，借 1405 贷 5001")
    void returnUsesInboundDirection() {
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("100"),
                new BigDecimal("10"), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-PUR-RET",
                (QualityTag) null, (String) null);

        StockWriteRequest req = request("PV-RET-1", "2", null, "PV-RET-1");
        req.setSourceBizNo("MES-ISSUE-ORIGINAL");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-pv-ret-1");

        Map<String, Object> voucher = oneVoucher("PROD_RETURN");
        // 原出库单查不到单价 → 退回结存成本 10 → 20
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "20.0000", "5001", "-20.0000"));
    }

    @Test
    @DisplayName("同一幂等键重复推送：只生成一张凭证")
    void repeatWriteDoesNotDuplicateVoucher() {
        inbound("PV-IN-2", "3", "7", null, "PV-IN-2");
        inbound("PV-IN-2", "3", "7", null, "PV-IN-2");
        assertEquals(1, countVouchers("PROD_RECEIPT"), "幂等键命中不重复记账");
    }

    @Test
    @DisplayName("金额为 0：不生成凭证，但库存照常变动")
    void zeroCostSkipsVoucherButMovesStock() {
        StockWriteResponse resp = inbound("PV-ZERO-1", "5", "0", null, "PV-ZERO-1");
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getCostAmount()));
        assertEquals(0, countVouchers("PROD_RECEIPT"), "0 金额不留空凭证");
        BigDecimal onHand = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity),0) FROM inv_stock WHERE material_id = ?",
                BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("5").compareTo(onHand), "库存仍然入库 5");
    }

    @Test
    @DisplayName("期间已关账：报 30004 且库存、凭证都不留痕")
    void closedPeriodRejectsAndRollsBack() {
        String period = periodOf(LocalDate.now());
        periodService.close(period, "生产记账测试关账");
        try {
            BusinessException e = assertThrows(BusinessException.class,
                    () -> inbound("PV-CLOSED-1", "2", "9", null, "PV-CLOSED-1"));
            assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
            assertEquals(0, countVouchers("PROD_RECEIPT"), "记账失败不留凭证");
            BigDecimal onHand = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(quantity),0) FROM inv_stock WHERE material_id = ?",
                    BigDecimal.class, MATERIAL);
            assertEquals(0, BigDecimal.ZERO.compareTo(onHand), "整单回滚，库存不动");
        } finally {
            periodService.reopen(period, "测试还原");
        }
    }

    @Test
    @DisplayName("科目口径：5001 是生产成本、5002 是生产成本差异")
    void accountsRenamedForProduction() {
        String name5001 = jdbc.queryForObject(
                "SELECT name FROM fin_account WHERE code = '5001'", String.class);
        assertEquals("生产成本", name5001, "5001 必须正名为生产成本");
        String name5002 = jdbc.queryForObject(
                "SELECT name FROM fin_account WHERE code = '5002'", String.class);
        assertEquals("生产成本差异", name5002, "成本重估差额挪到 5002");
    }

    @Test
    @DisplayName("5001 余额 = 领料成本 − 完工成本（在制品口径）")
    void productionBalanceIsIssueMinusReceipt() {
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("100"),
                new BigDecimal("10"), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-PUR-2",
                (QualityTag) null, (String) null);
        // 领料 10 件 × 结存 10 = 100 → 借 5001
        outbound("PV-BAL-OUT", "10");
        // 完工 10 件 × 12 = 120 → 贷 5001
        inbound("PV-BAL-IN", "10", "12", null, "PV-BAL-IN");

        BigDecimal balance = jdbc.queryForObject("""
                SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
                FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id
                WHERE l.subject_code = '5001' AND v.deleted = FALSE
                """, BigDecimal.class);
        assertEquals(0, new BigDecimal("-20").compareTo(balance),
                "完工成本比领料高 20，5001 留 20 贷方（人工费用尚未从计提端进账）");
    }

    @Test
    @DisplayName("估值报表：MES 流水计入已记账，不再出现在未记账里")
    void valuationCountsMesAsBooked() {
        inbound("PV-VAL-1", "6", "8", null, "PV-VAL-1");
        ValuationResponse valuation = costService.valuation(LocalDate.now(), WAREHOUSE, MATERIAL);
        assertEquals(0, new BigDecimal("48").compareTo(valuation.getBookedAmount()),
                "完工入库 48 计入已记账");
        assertEquals(0, BigDecimal.ZERO.compareTo(valuation.getUnbookedAmount()),
                "不再计入未记账");
    }

    @Test
    @DisplayName("历史补账：无凭证的 MES 流水补一张；再跑一次只计 existed")
    void backfillPostsHistoricalFlows() {
        // 绕过 openapi 直接写流水，模拟 M41 之前的历史数据（只动库存、没有凭证）
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("4"),
                new BigDecimal("25"), "MES_IN", "MES_WORK_ORDER", 990001L, "WO-HIST-1",
                (QualityTag) null, (String) null);
        assertEquals(0, countVouchers("PROD_RECEIPT"));

        BackfillResult first = backfillService.backfill();
        assertEquals(1, first.getPosted(), "补账成功 1 条");
        Map<String, Object> voucher = oneVoucher("PROD_RECEIPT");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "100.0000", "5001", "-100.0000"));

        BackfillResult second = backfillService.backfill();
        assertEquals(1, second.getExisted(), "重复补账只计 existed");
        assertEquals(0, second.getPosted());
    }

    @Test
    @DisplayName("补账领料出库：方向必须与线上一致（借 5001 贷 1405），不能因带符号金额写反")
    void backfillIssueKeepsDirection() {
        // 先建结存：采购入库 100@10
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("100"),
                new BigDecimal("10"), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-PUR-BF",
                (QualityTag) null, (String) null);
        // 绕过 openapi 直接领料出库，模拟 M41 之前的历史数据：流水净额是负数
        inventoryService.decrease(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("7"),
                "MES_OUT", "MES_ISSUE", 990003L, "MES-ISSUE-HIST");
        assertEquals(0, countVouchers("PROD_ISSUE"));

        backfillService.backfill();

        Map<String, Object> voucher = oneVoucher("PROD_ISSUE");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("5001", "70.0000", "1405", "-70.0000"),
                "补账走负数净额时，方向仍必须是「借 5001 贷 1405」");
    }

    @Test
    @DisplayName("补账遇金额为 0 的流水：单独计 skippedZeroAmount，不算 posted、不留凭证")
    void backfillSkipsZeroAmountFlows() {
        // 物料从没建过成本：流水的 cost_amount 是 0，补账没有分录可写
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("3"),
                BigDecimal.ZERO, "MES_IN", "MES_WORK_ORDER", 990002L, "WO-ZERO-1",
                (QualityTag) null, (String) null);

        BackfillResult result = backfillService.backfill();
        assertEquals(1, result.getSkippedZeroAmount(), "0 金额单独计数");
        assertEquals(0, result.getPosted(), "不能算成补账成功");
        assertEquals(0, countVouchers("PROD_RECEIPT"), "0 金额不留空凭证");
    }

    // ---------- helpers ----------

    private StockWriteResponse inbound(String idemKey, String qty, String price,
                                       BigDecimal materialCostAmount, String externalNo) {
        return writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request(idemKey, qty, price, materialCostAmount, externalNo), "h-in-" + idemKey + "-" + qty);
    }

    private StockWriteResponse outbound(String idemKey, String qty) {
        return writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request(idemKey, qty, null, null, idemKey), "h-out-" + idemKey);
    }

    private StockWriteRequest request(String idemKey, String qty, String price,
                                      String externalNo) {
        return request(idemKey, qty, price, null, externalNo);
    }

    private StockWriteRequest request(String idemKey, String qty, String price,
                                      BigDecimal materialCostAmount, String externalNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price == null ? null : new BigDecimal(price));
        request.setMaterialCostAmount(materialCostAmount);
        request.setExternalNo(externalNo == null ? idemKey : externalNo);
        return request;
    }

    private Map<String, Object> oneVoucher(String bizType) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, biz_no, biz_type FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
                bizType);
        assertEquals(1, rows.size(), bizType + " 应恰好一张凭证");
        return rows.get(0);
    }

    private int countVouchers(String bizType) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
                Integer.class, bizType);
        return n == null ? 0 : n;
    }

    /**
     * 断言分录：key 是科目 code，value 是「带符号净额」（借正贷负）。
     * 用净额而不是分别断言借贷，是为了让「方向错了」一眼可见。
     */
    private void assertLines(long voucherId, Map<String, String> expected) {
        assertLines(voucherId, expected, "科目净额（借正贷负）");
    }

    private void assertLines(long voucherId, Map<String, String> expected, String message) {
        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line WHERE voucher_id = ?",
                voucherId);
        assertEquals(expected.size(), lines.size(), "分录条数");
        for (Map<String, Object> line : lines) {
            String code = (String) line.get("subject_code");
            BigDecimal signed = ((BigDecimal) line.get("debit_amount"))
                    .subtract((BigDecimal) line.get("credit_amount"));
            String want = expected.get(code);
            assertNotNull(want, "出现意外科目 " + code);
            assertEquals(0, new BigDecimal(want).compareTo(signed), message + "：" + code + " 净额应为 " + want);
        }
    }

    private static String periodOf(LocalDate date) {
        return date.getYear() + "-" + String.format("%02d", date.getMonthValue());
    }
}
