package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.StockAdjustBackfillService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.controller.InventoryController;
import com.yichen.inventory.dto.CheckRequest;
import com.yichen.inventory.dto.StockAdjustRequest;
import com.yichen.inventory.entity.InvCheck;
import com.yichen.inventory.service.InvCheckService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.service.InventoryCostService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M42 盘点盈亏 / 手工库存修正记账（见 docs/stock-adjust-voucher-design.md）。
 *
 * <p>八条口径被锁死：
 * <ul>
 *   <li>C1 一步进损益，不建 1901：盘盈借 1405 贷 6602，盘亏反向；</li>
 *   <li>C2 一张盘点单按<b>净额</b>只出一张凭证（盈亏相抵不各出一张）；</li>
 *   <li>C3 净额为 0 不生成凭证（不占幂等键，否则补账永远补不上）；</li>
 *   <li>C4 金额取流水 cost_amount，不重算；</li>
 *   <li>C5 手工修正幂等键是流水 id（一笔修正恰好一条流水）；</li>
 *   <li>C6 调拨与状态转移不记账（±成对自平）；</li>
 *   <li>C7 方向只由「增/减」决定，amount 恒正（防 M41 坑 44 二次翻转）；</li>
 *   <li>C8 关账抛 30004 且整单回滚。</li>
 * </ul>
 */
class StockAdjustVoucherTest extends PostgresIntegrationTest {

    private static final Long MAT_A = 882001L;
    private static final Long MAT_B = 882002L;
    private static final Long WAREHOUSE = 882003L;
    private static final List<Long> MATERIALS = List.of(MAT_A, MAT_B);

    @Autowired private InvCheckService checkService;
    @Autowired private InventoryService inventoryService;
    @Autowired private StockAdjustBackfillService backfillService;
    @Autowired private InventoryCostService costService;
    @Autowired private FinPeriodService periodService;
    @Autowired private InventoryController inventoryController;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as(1L, "inv:stock:adjust");
        for (Long id : MATERIALS) {
            jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", id);
            jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", id);
            jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", id);
        }
        jdbc.update("DELETE FROM inv_check_item");
        jdbc.update("DELETE FROM inv_check");
        material(MAT_A, "SA-MAT-A", "盘点记账物料甲");
        material(MAT_B, "SA-MAT-B", "盘点记账物料乙");
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("SA-WH");
            warehouse.setName("盘点记账测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------- 盘点差异 ----------

    @Test
    @DisplayName("盘盈：借 1405 库存商品 / 贷 6602 管理费用，金额 = 差异 × 快照单价")
    void checkGainPostsVoucher() {
        seed(MAT_A, "100", "10");
        InvCheck check = check(MAT_A, "110");
        checkService.markApproved(check.getId());

        Map<String, Object> voucher = oneVoucher("INV_CHECK");
        assertEquals(check.getDocNo(), voucher.get("biz_no"), "凭证 biz_no 用盘点单号");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "100.0000", "6602", "-100.0000"));
        assertEquals(0, new BigDecimal("110").compareTo(
                jdbc.queryForObject("SELECT quantity FROM inv_stock WHERE material_id = ?",
                        BigDecimal.class, MAT_A)), "台账修正为实盘数");
    }

    @Test
    @DisplayName("盘亏：借 6602 管理费用 / 贷 1405 库存商品")
    void checkLossPostsVoucher() {
        seed(MAT_A, "100", "10");
        InvCheck check = check(MAT_A, "90");
        checkService.markApproved(check.getId());

        Map<String, Object> voucher = oneVoucher("INV_CHECK");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("6602", "100.0000", "1405", "-100.0000"));
    }

    @Test
    @DisplayName("同一盘点单既盈又亏：按净额只出一张凭证（C2）")
    void checkMergesProfitAndLossIntoNetAmount() {
        seed(MAT_A, "100", "10");
        seed(MAT_B, "50", "10");
        InvCheck check = checkService.create(request(
                item(MAT_A, "110"),   // +10 × 10 = +100
                item(MAT_B, "46")));  // -4 × 10 = -40 → 净 60
        checkService.markApproved(check.getId());

        Map<String, Object> voucher = oneVoucher("INV_CHECK");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "60.0000", "6602", "-60.0000"), "净额一条凭证、两条分录");
        assertEquals(0, new BigDecimal("110").compareTo(qty(MAT_A)));
        assertEquals(0, new BigDecimal("46").compareTo(qty(MAT_B)));
    }

    @Test
    @DisplayName("账实相符（无差异）：不生成凭证，也不占幂等键（C3）")
    void checkWithoutDiffPostsNothing() {
        seed(MAT_A, "100", "10");
        InvCheck check = check(MAT_A, "100");
        checkService.markApproved(check.getId());

        assertEquals(0, countVouchers("INV_CHECK"), "无差异不留空凭证");
        assertEquals("APPROVED", jdbc.queryForObject(
                "SELECT status FROM inv_check WHERE id = ?", String.class, check.getId()));
    }

    @Test
    @DisplayName("同名盈亏相抵为 0：不生成凭证（净额 0 跳过）")
    void checkNetZeroSkipsVoucher() {
        seed(MAT_A, "100", "10");
        seed(MAT_B, "50", "10");
        InvCheck check = checkService.create(request(
                item(MAT_A, "110"),   // +100
                item(MAT_B, "40")));  // -100 → 净 0
        checkService.markApproved(check.getId());

        assertEquals(0, countVouchers("INV_CHECK"));
        assertEquals(0, new BigDecimal("110").compareTo(qty(MAT_A)), "台账照常修正");
    }

    @Test
    @DisplayName("期间已关账：报 30004，盘点单仍 DRAFT、流水与库存都不留痕（C8）")
    void closedPeriodRollsBackCheck() {
        seed(MAT_A, "100", "10");
        InvCheck check = check(MAT_A, "110");
        String period = periodOf(LocalDate.now());
        // M58 起关账前跑检查清单：盘点单仍是草稿，属真实例外，按放行口径关账
        periodService.close(period, "盘点记账测试关账", true, "盘点测试造数，单据本就停在草稿");
        try {
            BusinessException e = assertThrows(BusinessException.class,
                    () -> checkService.markApproved(check.getId()));
            assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
            assertEquals("DRAFT", jdbc.queryForObject(
                    "SELECT status FROM inv_check WHERE id = ?", String.class, check.getId()), "单仍草稿");
            assertEquals(0, new BigDecimal("100").compareTo(qty(MAT_A)), "库存未修正");
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'CHECK_IN'",
                    Integer.class, MAT_A), "流水零条");
            assertEquals(0, countVouchers("INV_CHECK"));
        } finally {
            periodService.reopen(period, "测试还原");
        }
    }

    // ---------- 手工库存修正 ----------

    @Test
    @DisplayName("手工修正增：借 1405 / 贷 6602，幂等键是流水 id（C5）")
    void manualIncreasePostsVoucher() {
        adjust("IN", "5", "10");
        Map<String, Object> voucher = oneVoucher("MANUAL_ADJUST");
        Long flowId = jdbc.queryForObject(
                "SELECT id FROM inv_transaction WHERE material_id = ? AND trans_type = 'OTHER_IN'",
                Long.class, MAT_A);
        assertEquals(String.valueOf(flowId), String.valueOf(voucher.get("biz_id")), "幂等键用流水 id");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "50.0000", "6602", "-50.0000"));
    }

    @Test
    @DisplayName("手工修正减：借 6602 / 贷 1405")
    void manualDecreasePostsVoucher() {
        seed(MAT_A, "100", "10");
        adjust("OUT", "3", null);
        Map<String, Object> voucher = oneVoucher("MANUAL_ADJUST");
        // 未传价 → 按结存成本 10 出库 → 30
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("6602", "30.0000", "1405", "-30.0000"));
    }

    @Test
    @DisplayName("手工修正金额为 0：库存照常动，不生成凭证")
    void manualZeroCostPostsNothing() {
        adjust("IN", "4", "0");
        assertEquals(0, countVouchers("MANUAL_ADJUST"), "0 金额不留空凭证");
        assertEquals(0, new BigDecimal("4").compareTo(qty(MAT_A)), "库存仍然变动");
    }

    // ---------- 补账 ----------

    @Test
    @DisplayName("补账：历史盘点差异补一张凭证，再跑只计 existed")
    void backfillPostsHistoricalCheck() {
        seed(MAT_A, "100", "10");
        // 绕过 markApproved 直接写流水，模拟 M42 之前的历史数据
        inventoryService.adjustQtyTx(MAT_A, WAREHOUSE, InventoryService.BATCH_DEFAULT, new BigDecimal("6"),
                new BigDecimal("10"), "CHECK_IN", "INV_CHECK", 990101L, "CK-HIST-1");
        assertEquals(0, countVouchers("INV_CHECK"));

        BackfillResult first = backfillService.backfill();
        assertEquals(1, first.getPosted(), "补账成功 1 条");
        Map<String, Object> voucher = oneVoucher("INV_CHECK");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "60.0000", "6602", "-60.0000"));

        BackfillResult second = backfillService.backfill();
        assertEquals(1, second.getExisted(), "重复补账只计 existed");
        assertEquals(0, second.getPosted());
    }

    @Test
    @DisplayName("补账：盘亏的历史流水方向不能写反（借 6602 贷 1405）")
    void backfillLossKeepsDirection() {
        seed(MAT_A, "100", "10");
        inventoryService.adjustQtyTx(MAT_A, WAREHOUSE, InventoryService.BATCH_DEFAULT, new BigDecimal("-3"),
                new BigDecimal("10"), "CHECK_OUT", "INV_CHECK", 990102L, "CK-HIST-2");

        backfillService.backfill();

        Map<String, Object> voucher = oneVoucher("INV_CHECK");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("6602", "30.0000", "1405", "-30.0000"),
                "补账走负数净额时方向仍必须正确");
    }

    @Test
    @DisplayName("补账：手工修正增/减各补一张（幂等键是各自流水 id）")
    void backfillPostsManualAdjust() {
        seed(MAT_A, "100", "10");
        inventoryService.increaseTx(MAT_A, WAREHOUSE, new BigDecimal("2"), new BigDecimal("10"),
                "OTHER_IN", "MANUAL_ADJUST", null, null);
        inventoryService.decreaseTx(MAT_A, WAREHOUSE, new BigDecimal("1"),
                "OTHER_OUT", "MANUAL_ADJUST", null, null);

        BackfillResult result = backfillService.backfill();

        assertEquals(2, result.getPosted(), "增、减各一条");
        List<Map<String, Object>> vouchers = jdbc.queryForList(
                "SELECT id FROM fin_voucher WHERE biz_type = 'MANUAL_ADJUST' AND deleted = FALSE");
        assertEquals(2, vouchers.size());
    }

    @Test
    @DisplayName("补账遇 0 金额：必须出现在结果里并计 skippedZeroAmount，不能被 SQL 静默滤掉")
    void backfillSkipsZeroAmount() {
        // 物料从没建过成本 → cost_amount 是 0
        inventoryService.increaseTx(MAT_A, WAREHOUSE, new BigDecimal("3"), BigDecimal.ZERO,
                "OTHER_IN", "MANUAL_ADJUST", null, null);

        BackfillResult result = backfillService.backfill();

        assertEquals(1, result.getTotal(), "0 金额单元也要进 total，否则计数分支是死代码");
        assertEquals(1, result.getSkippedZeroAmount());
        assertEquals(0, result.getPosted());
        assertEquals(0, countVouchers("MANUAL_ADJUST"));
    }

    // ---------- 报表口径 ----------

    @Test
    @DisplayName("估值报表：盘点与修正流水计入已记账，未进总账归 0")
    void valuationCountsAdjustAsBooked() {
        seed(MAT_A, "100", "10");                                        // PUR_IN 1000
        inventoryService.adjustQtyTx(MAT_A, WAREHOUSE, InventoryService.BATCH_DEFAULT,
                new BigDecimal("5"), new BigDecimal("10"), "CHECK_IN", "INV_CHECK", 990103L, "CK-VAL-1");
        inventoryService.increaseTx(MAT_A, WAREHOUSE, new BigDecimal("2"), new BigDecimal("10"),
                "OTHER_IN", "MANUAL_ADJUST", null, null);

        ValuationResponse valuation = costService.valuation(LocalDate.now(), WAREHOUSE, MAT_A);

        assertEquals(0, new BigDecimal("1070").compareTo(valuation.getBookedAmount()),
                "采购 1000 + 盘盈 50 + 修正 20");
        assertEquals(0, BigDecimal.ZERO.compareTo(valuation.getUnbookedAmount()), "全部已记账");
    }

    @Test
    @DisplayName("调拨与状态转移不记账：无凭证，且 ± 成对自平不影响未记账合计（C6）")
    void transferNeverPostsVoucher() {
        seed(MAT_A, "100", "10");
        inventoryService.decreaseTx(MAT_A, WAREHOUSE, new BigDecimal("4"),
                "TRANSFER_OUT", "TRANSFER", 990104L, "TF-HIST-1");
        inventoryService.increaseTx(MAT_A, WAREHOUSE, new BigDecimal("4"), new BigDecimal("10"),
                "TRANSFER_IN", "TRANSFER", 990104L, "TF-HIST-1");

        backfillService.backfill();

        assertEquals(0, countVouchers("MANUAL_ADJUST"), "调拨不在补账范围");
        assertEquals(0, countVouchers("INV_CHECK"));
        ValuationResponse valuation = costService.valuation(LocalDate.now(), WAREHOUSE, MAT_A);
        assertEquals(0, BigDecimal.ZERO.compareTo(valuation.getUnbookedAmount()),
                "调拨 ±40 相抵，未记账合计仍是 0");
    }

    // ---------- helpers ----------

    private void seed(Long materialId, String qty, String price) {
        inventoryService.increase(materialId, WAREHOUSE, (String) null, new BigDecimal(qty),
                new BigDecimal(price), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-SA-" + materialId,
                null, null);
    }

    private BigDecimal qty(Long materialId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ?",
                BigDecimal.class, materialId);
    }

    private InvCheck check(Long materialId, String realQty) {
        return checkService.create(request(item(materialId, realQty)));
    }

    private CheckRequest request(CheckRequest.Item... items) {
        CheckRequest req = new CheckRequest();
        req.setWarehouseId(WAREHOUSE);
        req.setCheckDate(LocalDate.now());
        req.setItems(new ArrayList<>(List.of(items)));
        return req;
    }

    private CheckRequest.Item item(Long materialId, String realQty) {
        CheckRequest.Item item = new CheckRequest.Item();
        item.setMaterialId(materialId);
        item.setRealQty(new BigDecimal(realQty));
        return item;
    }

    private void adjust(String direction, String qty, String price) {
        StockAdjustRequest req = new StockAdjustRequest();
        req.setMaterialId(MAT_A);
        req.setWarehouseId(WAREHOUSE);
        req.setDirection(direction);
        req.setQuantity(new BigDecimal(qty));
        req.setPrice(price == null ? null : new BigDecimal(price));
        inventoryController.adjust(req);
    }

    private void material(Long id, String code, String name) {
        if (materialMapper.selectById(id) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(id);
        material.setCode(code);
        material.setName(name);
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);
    }

    /** 手工修正接口带 @PreAuthorize，方法级安全在测试里同样生效，必须挂上权限 */
    private void as(Long userId, String permission) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new SimpleGrantedAuthority(permission))));
    }

    private Map<String, Object> oneVoucher(String bizType) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, biz_id, biz_no, biz_type FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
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

    /** 断言分录：key 是科目 code，value 是「带符号净额」（借正贷负），方向错了能一眼看出。 */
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
