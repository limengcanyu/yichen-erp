package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.OpeningPeriod;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.StockOpeningRequest;
import com.yichen.inventory.dto.StockOpeningView;
import com.yichen.inventory.service.InventoryService;
import com.yichen.inventory.service.StockOpeningService;
import com.yichen.report.dto.CostLedgerResponse;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M54 库存期初单（见 docs/stock-opening-design.md）。
 *
 * <p>十二条口径里可测的部分被锁死：
 * <ul>
 *   <li>D1 不建表：期初 = 一批 {@code OPENING_IN} 流水，库存由台账累加；</li>
 *   <li>D2 期初单<b>不出凭证</b>，且 {@code OPENING_IN} 不在 {@code BOOKED_TRANS_TYPES} 白名单；</li>
 *   <li>D3 对账只看总额：{@code Σ期初单金额} vs 期初凭证 1403+1405 借方净额；</li>
 *   <li>D4 期初日 = 启用期间首日 − 1；</li>
 *   <li>D5 单价为空回退 {@code purchase_price}；</li>
 *   <li>D7 期初日之后已有业务则拒绝重建；</li>
 *   <li>D8 明细唯一键 = 物料 + 仓库 + 批次；</li>
 *   <li>D9 存货科目集合 {1403,1405}；</li>
 *   <li>D12 期初日单独补一条日结快照。</li>
 * </ul>
 */
class StockOpeningTest extends PostgresIntegrationTest {

    private static final Long MAT_A = 883001L;
    private static final Long MAT_B = 883002L;
    private static final Long WAREHOUSE = 883003L;
    private static final Long WAREHOUSE_2 = 883004L;
    private static final List<Long> MATERIALS = List.of(MAT_A, MAT_B);

    /** 启用期间：期初日 = 该月首日 − 1 天 */
    private static final String PERIOD = "2026-12";
    private static final LocalDate OPENING_DATE = OpeningPeriod.openingDate(PERIOD);
    private static final AtomicLong BIZ_ID = new AtomicLong(883_100L);

    @Autowired private StockOpeningService openingService;
    @Autowired private InventoryService inventoryService;
    @Autowired private InventoryCostService costService;
    @Autowired private FinanceService financeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        for (Long id : MATERIALS) {
            jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", id);
            jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", id);
            jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", id);
        }
        material(MAT_A, "SO-MAT-A", "期初物料甲", null);
        material(MAT_B, "SO-MAT-B", "期初物料乙", null);
        warehouse(WAREHOUSE, "SO-WH");
        warehouse(WAREHOUSE_2, "SO-WH-2");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 落库

    @Test
    @DisplayName("批量 3 行落库：3 条 OPENING_IN 流水、台账按行累加、期初日回填")
    void saveCreatesOpeningFlows() {
        StockOpeningView view = openingService.save(request(
                line(MAT_A, WAREHOUSE, "B1", "100", "10"),
                line(MAT_B, WAREHOUSE, null, "50", "20"),
                line(MAT_A, WAREHOUSE, "B2", "10", "12")));

        assertTrue(view.isExists());
        assertEquals(PERIOD, view.getPeriod());
        assertEquals(OPENING_DATE, view.getOpeningDate());
        assertEquals(3, view.getLineCount());
        assertAmount("160", view.getTotalQty());
        assertAmount("2120", view.getTotalAmount());

        List<Map<String, Object>> flows = openingFlows();
        assertEquals(3, flows.size(), "三行明细 → 三条流水");
        for (Map<String, Object> flow : flows) {
            assertEquals(StockOpeningService.TRANS_TYPE, flow.get("trans_type"));
            assertEquals(StockOpeningService.BIZ_TYPE, flow.get("biz_type"));
            assertEquals("期初-2026-12", flow.get("biz_no"));
            assertEquals(OPENING_DATE.atStartOfDay(),
                    ((java.sql.Timestamp) flow.get("trans_time")).toLocalDateTime(),
                    "期初流水的业务时间必须校正到期初日，否则成本明细账按 created_time 看不出期初");
        }

        // 台账：同物料两批次各自一行，单价照录入
        assertAmount("100", stockQty(MAT_A, "B1"));
        assertAmount("10", stockQty(MAT_A, "B2"));
        assertAmount("50", stockQty(MAT_B, "DEFAULT"));
        assertAmount("10", stockPrice(MAT_A, "B1"));
        assertAmount("12", stockPrice(MAT_A, "B2"));
    }

    @Test
    @DisplayName("D2：期初单不出任何凭证（STOCK_OPENING 与 OPENING 都应为 0 张）")
    void openingPostsNoVoucher() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));

        assertEquals(0, countVouchers(StockOpeningService.BIZ_TYPE), "期初单本身不记账");
        assertEquals(0, countVouchers(FinanceService.BIZ_TYPE_OPENING), "期初凭证由用户单独录入，不由期初单生成");
    }

    @Test
    @DisplayName("D5：单价为空回退物料的采购价")
    void priceFallsBackToPurchasePrice() {
        material(MAT_A, "SO-MAT-A", "期初物料甲", new BigDecimal("8"));

        StockOpeningView view = openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", null)));

        assertAmount("800", view.getTotalAmount());
        assertAmount("8", view.getLines().get(0).getPrice());
        assertAmount("8", stockPrice(MAT_A, "DEFAULT"));
        assertAmount("800", jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND deleted = FALSE",
                BigDecimal.class, MAT_A));
    }

    @Test
    @DisplayName("D5 退化：单价与采购价都为空 → 按 0 计，不报错（期初允许 0 成本，如赠品/盘底不明）")
    void priceFallsBackToZero() {
        StockOpeningView view = openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", null)));
        assertAmount("0", view.getTotalAmount());
        assertAmount("100", stockQty(MAT_A, "DEFAULT"));
    }

    // ---------------------------------------------------------------- 校验

    @Test
    @DisplayName("D8：同物料同仓同批次出现两次 → 10001，且整单不落库")
    void duplicateLineRejected() {
        BusinessException ex = assertThrows(BusinessException.class, () -> openingService.save(request(
                line(MAT_A, WAREHOUSE, "B1", "10", "1"),
                line(MAT_A, WAREHOUSE, "B1", "20", "1"))));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("多行"), ex.getMessage());
        assertEquals(0, openingFlows().size(), "校验失败必须整单不落库");
        assertAmount("0", qty(MAT_A));
    }

    @Test
    @DisplayName("数量 ≤ 0 / 单价为负 / 未选物料 → 10001，文案点名行号")
    void invalidLineRejected() {
        BusinessException zero = assertThrows(BusinessException.class,
                () -> openingService.save(request(line(MAT_A, WAREHOUSE, null, "0", "10"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), zero.getCode());

        BusinessException negative = assertThrows(BusinessException.class,
                () -> openingService.save(request(line(MAT_A, WAREHOUSE, null, "-5", "10"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), negative.getCode());

        BusinessException noPrice = assertThrows(BusinessException.class,
                () -> openingService.save(request(line(MAT_A, WAREHOUSE, null, "10", "-1"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), noPrice.getCode());

        StockOpeningRequest.Line noMaterial = line(null, WAREHOUSE, null, "10", "1");
        BusinessException noMat = assertThrows(BusinessException.class,
                () -> openingService.save(request(noMaterial)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), noMat.getCode());
        assertTrue(noMat.getMessage().contains("物料"), noMat.getMessage());
    }

    @Test
    @DisplayName("批次超长（> 64）→ 10001")
    void batchTooLongRejected() {
        String tooLong = "B".repeat(65);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> openingService.save(request(line(MAT_A, WAREHOUSE, tooLong, "10", "1"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ---------------------------------------------------------------- 重建

    @Test
    @DisplayName("D7：期初日之后已有其他业务 → 30002 拒绝重建，旧期初原样保留")
    void rebuildRejectedWhenLaterBusiness() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        // 期初日之后发生了真实业务（trans_time 是 now）
        inventoryService.increase(MAT_A, WAREHOUSE, (String) null, new BigDecimal("30"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 1L, "SO-SEED-1", null, null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> openingService.save(request(line(MAT_A, WAREHOUSE, null, "200", "10"))));

        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("1"), "文案要点名后续业务笔数：" + ex.getMessage());
        StockOpeningView keep = openingService.view();
        assertEquals(1, keep.getLineCount(), "拒绝重建时旧期初不能被删");
        assertAmount("100", keep.getLines().get(0).getQuantity());
        assertAmount("130", qty(MAT_A), "台账保持 期初 100 + 业务 30");
    }

    @Test
    @DisplayName("D7 粒度：别的物料在期初日之后有业务，不影响本物料期初重建（真机 laterTxCount 曾数成全库 219）")
    void otherMaterialBusinessDoesNotBlockRebuild() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        // 另一个物料当天入库：全库统计会把它算进去，按物料限定则不该算
        inventoryService.increase(MAT_B, WAREHOUSE, (String) null, new BigDecimal("30"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 1L, "SO-OTHER-1", null, null);

        assertEquals(0, openingService.view().getLaterTxCount(), "期初视图只认期初涉及的物料");

        StockOpeningView view = openingService.save(request(line(MAT_A, WAREHOUSE, null, "80", "10")));

        assertEquals(1, view.getLineCount());
        assertAmount("80", qty(MAT_A), "本物料按新期初重建");
        assertAmount("30", qty(MAT_B), "别的物料业务不受影响");
    }

    @Test
    @DisplayName("D1：期初日之后无业务 → 允许重建，旧流水逻辑删除、台账按新值重算")
    void rebuildReplacesOld() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        StockOpeningView view = openingService.save(request(line(MAT_A, WAREHOUSE, null, "60", "10")));

        assertEquals(1, view.getLineCount());
        assertAmount("60", view.getTotalQty());
        assertAmount("60", qty(MAT_A), "台账必须是新值，不能被旧期初叠加");
        assertEquals(1, openingFlows().size(), "有效期初流水只剩 1 条");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND deleted = TRUE",
                Integer.class, MAT_A), "旧流水保留痕迹（逻辑删除）");
    }

    // ---------------------------------------------------------------- 对账

    @Test
    @DisplayName("D3：期初单金额 = 期初凭证 1405 借方 → difference 为 0")
    void differenceZeroWhenGlMatches() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        openingVoucher(dr("1405", "1000"), cr("4001", "1000"));

        StockOpeningView view = openingService.view();
        assertAmount("1000", view.getGlStockAmount());
        assertAmount("0", view.getDifference());
    }

    @Test
    @DisplayName("D3：期初凭证少记 → difference 报出来（只提示，不阻止保存）")
    void differenceReported() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        openingVoucher(dr("1405", "600"), cr("4001", "600"));

        assertAmount("400", openingService.view().getDifference());
    }

    @Test
    @DisplayName("D9：1403 原材料也进对账 —— 期初全是原材料时估值表不再「莫名不平」")
    void subject1403CountsInReconciliation() {
        // 期初单 4000，全部落 1403（原材料），1405 一分不借
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "400", "10")));
        openingVoucher(dr("1403", "4000"), cr("4001", "4000"));

        ValuationResponse v = costService.valuation(OPENING_DATE.plusMonths(2), null, null);

        assertAmount("4000", v.getGlAmount(), "glBalance 必须把 1403 算进存货");
        assertAmount("4000", v.getOpeningGlAmount(), "期初扣减同样认 1403");
        assertAmount("4000", v.getOpeningInvAmount());
        assertAmount("0", v.getUnbookedAmount(), "期初不是未记账业务");
        assertAmount("0", v.getBookedVariance());
        assertTrue(v.isBalanced());
    }

    @Test
    @DisplayName("D2：OPENING_IN 不进 bookedAmount，否则与期初凭证双计")
    void openingNotInBookedAmount() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));
        openingVoucher(dr("1405", "1000"), cr("4001", "1000"));

        ValuationResponse v = costService.valuation(OPENING_DATE.plusMonths(2), null, null);

        assertAmount("1000", v.getTotalAmount(), "结存金额含期初");
        assertAmount("0", v.getBookedAmount(), "期初不算「已记账业务」");
        assertAmount("1000", v.getOpeningInvAmount(), "期初单独成列");
        assertAmount("0", v.getVariance(), "全口径也要平：期初两侧互相抵消");
        assertAmount("0", v.getBookedVariance());
    }

    // ---------------------------------------------------------------- 报表与快照

    @Test
    @DisplayName("成本明细账：期初显示为「期初入库」，不是原始码 OPENING_IN")
    void costLedgerShowsOpening() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));

        CostLedgerResponse ledger = costService.costLedger(MAT_A, WAREHOUSE, null,
                OPENING_DATE.minusDays(10), OPENING_DATE.plusDays(10));

        assertAmount("0", ledger.getOpeningQty(), "期初日之前没有结存");
        assertEquals(1, ledger.getLines().size());
        assertEquals("期初入库", ledger.getLines().get(0).getTransTypeName(),
                "缺中文名会让用户看到 OPENING_IN（坑 39）");
        assertAmount("100", ledger.getLines().get(0).getQuantity());
        assertAmount("100", ledger.getClosingQty());
        assertAmount("1000", ledger.getClosingAmount());
    }

    @Test
    @DisplayName("D12：期初日单独补一条日结快照（capture(now) 写不到历史日期）")
    void dailySnapshotAtOpeningDate() {
        openingService.save(request(line(MAT_A, WAREHOUSE, null, "100", "10")));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT quantity, stock_value FROM inv_stock_daily WHERE material_id = ? AND stat_date = ?",
                MAT_A, OPENING_DATE);
        assertAmount("100", new BigDecimal(row.get("quantity").toString()));
        assertAmount("1000", new BigDecimal(row.get("stock_value").toString()));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_stock_daily WHERE material_id = ? AND stat_date <> ?",
                Integer.class, MAT_A, OPENING_DATE),
                "capture(now) 那一条应被期初日的校正覆盖掉，不留今天这一行干扰后续回放");
    }

    // ---------------------------------------------------------------- 辅助

    private StockOpeningRequest request(StockOpeningRequest.Line... lines) {
        StockOpeningRequest req = new StockOpeningRequest();
        req.setPeriod(PERIOD);
        req.setLines(new ArrayList<>(List.of(lines)));
        return req;
    }

    private StockOpeningRequest.Line line(Long materialId, Long warehouseId, String batchNo,
                                          String qty, String price) {
        StockOpeningRequest.Line l = new StockOpeningRequest.Line();
        l.setMaterialId(materialId);
        l.setWarehouseId(warehouseId);
        l.setBatchNo(batchNo);
        l.setQuantity(qty == null ? null : new BigDecimal(qty));
        l.setPrice(price == null ? null : new BigDecimal(price));
        return l;
    }

    private List<Map<String, Object>> openingFlows() {
        return jdbc.queryForList(
                "SELECT trans_type, biz_type, biz_no, trans_time, cost_amount FROM inv_transaction "
                        + "WHERE biz_type = ? AND deleted = FALSE ORDER BY id",
                StockOpeningService.BIZ_TYPE);
    }

    private BigDecimal qty(Long materialId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND deleted = FALSE",
                BigDecimal.class, materialId);
    }

    private BigDecimal stockQty(Long materialId, String batchNo) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock "
                        + "WHERE material_id = ? AND batch_no = ? AND deleted = FALSE",
                BigDecimal.class, materialId, batchNo);
    }

    private BigDecimal stockPrice(Long materialId, String batchNo) {
        return jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND batch_no = ? AND deleted = FALSE",
                BigDecimal.class, materialId, batchNo);
    }

    private int countVouchers(String bizType) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
                Integer.class, bizType);
    }

    private void openingVoucher(Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(FinanceService.BIZ_TYPE_OPENING);
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(OPENING_DATE);
        List<VoucherPostRequest.Line> reqLines = new ArrayList<>();
        for (Line line : lines) {
            VoucherPostRequest.Line l = new VoucherPostRequest.Line();
            l.setSubjectCode(line.code());
            l.setDebitAmount(line.debit());
            l.setCreditAmount(line.credit());
            l.setSummary("库存期初测试");
            reqLines.add(l);
        }
        req.setLines(reqLines);
        financeService.post(req);
    }

    private static Line dr(String code, String amount) {
        return new Line(code, new BigDecimal(amount), BigDecimal.ZERO);
    }

    private static Line cr(String code, String amount) {
        return new Line(code, BigDecimal.ZERO, new BigDecimal(amount));
    }

    private record Line(String code, BigDecimal debit, BigDecimal credit) {
    }

    private void material(Long id, String code, String name, BigDecimal purchasePrice) {
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setPurchasePrice(purchasePrice);
        material.setDeleted(false);
        if (materialMapper.selectById(id) == null) {
            materialMapper.insert(material);
        } else {
            materialMapper.updateById(material);
        }
    }

    private void warehouse(Long id, String code) {
        if (warehouseMapper.selectById(id) != null) {
            return;
        }
        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(id);
        warehouse.setCode(code);
        warehouse.setName(code + " 测试仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private static void assertAmount(String expected, BigDecimal actual, String message) {
        assertNotNull(actual, message);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                (message == null ? "" : message + "：") + "期望 " + expected + "，实际 " + actual.toPlainString());
    }

    /** 期初流水按 trans_time 排序时，期初日必须早于任何业务流水（D7 的前提） */
    @SuppressWarnings("unused")
    private static LocalDateTime openingTime() {
        return OPENING_DATE.atStartOfDay();
    }
}
