package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.service.CostAdjustVoucherPoster;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.CostAdjustRequest;
import com.yichen.openapi.dto.CostAdjustResponse;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiCostAdjustService;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M22-B 产成品成本重估：M22-A 存在「成本没算出来 → 按默认价入库」的降级路径，
 * 事后成本补齐时要把已入库的成品金额纠正过来。
 *
 * 口径（见 docs/finished-goods-cost-revaluation-design.md §3）：
 *   - 新单价 = 目标材料成本总额 / 原入库数量（不改数量，只改单价）；
 *   - 差额 = (新单价 − 旧单价) × 在手量，已出库部分不追溯；
 *   - 原入库流水不动，另记一条 COST_ADJ / quantity=0 / cost_amount=差额 的流水；
 *   - 差额 < 0.01 落 SKIPPED 单不动账；幂等命中不再改账。
 */
class CostAdjustTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 880501L;
    private static final Long WAREHOUSE = 880502L;
    private static final String APP_KEY = "ak_cost_adjust_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private OpenApiCostAdjustService costAdjustService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private CostAdjustVoucherPoster voucherPoster;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        jdbc.update("DELETE FROM inv_cost_adjust WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock_daily WHERE material_id = ?", MATERIAL);
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(MATERIAL);
            material.setCode("CA-TEST-MAT");
            material.setName("成本重估测试成品");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("CA-TEST-WH");
            warehouse.setName("成本重估测试仓");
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
    @DisplayName("默认价 10 入 2 件，重估到 12.6：单价 6.3、金额 12.6、差额 -7.4、COST_ADJ 流水一条")
    void revalueAllOnHand() {
        inbound("CA-IN-1", "2", new BigDecimal("10"), "WO-CA-0001");
        assertEquals(0, new BigDecimal("20").compareTo(stockAmount()), "入库后台账 20");

        CostAdjustResponse resp = adjust("CA:WO-CA-0001:12.6", "WO-CA-0001", new BigDecimal("12.6"));

        assertEquals("ADJUSTED", resp.getStatus());
        assertFalse(resp.isSkipped());
        assertNotNull(resp.getDocNo());
        assertTrue(resp.getDocNo().startsWith("CA"), "单号前缀 CA：" + resp.getDocNo());
        assertEquals(0, new BigDecimal("6.3").compareTo(resp.getNewPrice()), "新单价 = 12.6 / 2");
        assertEquals(0, new BigDecimal("-7.4").compareTo(resp.getDiffAmount()), "差额 (6.3-10)×2");
        assertEquals(0, new BigDecimal("2").compareTo(resp.getRevaluedQty()), "在手量 2");
        assertEquals(0, new BigDecimal("12.6").compareTo(stockAmount()), "台账金额被纠正到目标");
        assertEquals(0, new BigDecimal("6.3").compareTo(stockPrice()), "台账单价同步");

        // 原入库流水不动，另记一条金额调整流水
        BigDecimal inboundAmount = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND trans_type = 'MES_IN'",
                BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("20").compareTo(inboundAmount), "原入库流水金额不改写历史");
        Integer adjRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_ADJ'",
                Integer.class, MATERIAL);
        assertEquals(1, adjRows, "COST_ADJ 只记一条");
        BigDecimal adjAmount = jdbc.queryForObject(
                "SELECT cost_amount FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_ADJ'",
                BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("-7.4").compareTo(adjAmount), "调整流水记差额");
        BigDecimal adjQty = jdbc.queryForObject(
                "SELECT quantity FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_ADJ'",
                BigDecimal.class, MATERIAL);
        assertEquals(0, BigDecimal.ZERO.compareTo(adjQty), "只调金额不调数量");
    }

    @Test
    @DisplayName("同批次叠两张入库单：只调本单那 1 件，别人的成本不被拖下水（M22-C-1 真机修正）")
    void multiInboundSameBatchOnlyOwnQty() {
        // 同物料同仓同批：A 单 1 件 @20（工单 A），B 单 2 件 @10（工单 B）
        inbound("CA-IN-M1", "1", new BigDecimal("20"), "WO-CA-M1");
        inbound("CA-IN-M2", "2", new BigDecimal("10"), "WO-CA-M2");
        // 入库两次走移动平均：均价 40/3 = 13.3333，整批金额 3×13.3333 = 39.9999（四位舍入的尾差）
        assertEquals(0, new BigDecimal("39.9999").compareTo(stockAmount()), "整批 39.9999（20 + 20 摊到 3 件）");

        CostAdjustResponse resp = adjust("CA:WO-CA-M1:26", "WO-CA-M1", new BigDecimal("26"));

        // 新单价 = 26 / 1 = 26；差额 = (26 − 20) × 1 件（本单原入库量，不是整批 3 件）
        assertEquals(0, new BigDecimal("26").compareTo(resp.getNewPrice()), "新单价按本单入库量算");
        assertEquals(0, new BigDecimal("6").compareTo(resp.getDiffAmount()), "差额只算本单 1 件");
        assertEquals(0, new BigDecimal("1").compareTo(resp.getRevaluedQty()), "参与调整的数量是本单量");
        assertEquals(0, new BigDecimal("45.9999").compareTo(stockAmount()), "整批金额 39.9999 + 6，B 单那份原样保留");
        // 均价 = 46 / 3，不是被直接置成 26（那是把整批都当成 A 单的成本）
        assertEquals(0, new BigDecimal("15.3333").compareTo(stockPrice()), "均价按整批金额重算");
    }

    @Test
    @DisplayName("已出 1 件只剩 1 件在手：差额只算在手量，(6.3-10)×1 = -3.7")
    void onlyOnHandIsRevalued() {
        inbound("CA-IN-2", "2", new BigDecimal("10"), "WO-CA-0002");
        // 出库 1 件（走开放平台出库，等价于发货）
        StockWriteRequest out = new StockWriteRequest();
        out.setIdempotencyKey("CA-OUT-1");
        out.setMaterialId(MATERIAL);
        out.setWarehouseId(WAREHOUSE);
        out.setQuantity(BigDecimal.ONE);
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, out, "h-ca-out-1");
        assertEquals(0, new BigDecimal("1").compareTo(stockQty()), "在手 1 件");

        CostAdjustResponse resp = adjust("CA:WO-CA-0002:12.6", "WO-CA-0002", new BigDecimal("12.6"));

        assertEquals(0, new BigDecimal("1").compareTo(resp.getRevaluedQty()), "只在手 1 件参与重估");
        assertEquals(0, new BigDecimal("-3.7").compareTo(resp.getDiffAmount()), "差额 (6.3-10)×1");
        assertEquals(0, new BigDecimal("6.3").compareTo(stockPrice()));
        // 台账金额 = 10（剩 1 件旧价） - 3.7 = 6.3，恰等于 1 件新价
        assertEquals(0, new BigDecimal("6.3").compareTo(stockAmount()));
    }

    @Test
    @DisplayName("目标金额与已入账一致（差 < 0.01）：落 SKIPPED 单、不写流水、不改台账")
    void skipWhenSameAmount() {
        inbound("CA-IN-3", "2", new BigDecimal("10"), "WO-CA-0003");

        CostAdjustResponse resp = adjust("CA:WO-CA-0003:20", "WO-CA-0003", new BigDecimal("20"));

        assertTrue(resp.isSkipped(), "差额 0 应跳过");
        assertEquals("SKIPPED", resp.getStatus());
        assertEquals(0, new BigDecimal("20").compareTo(stockAmount()), "台账不动");
        Integer adjRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_ADJ'",
                Integer.class, MATERIAL);
        assertEquals(0, adjRows, "跳过时不写流水");
        Integer docRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_cost_adjust WHERE work_order_no = 'WO-CA-0003' AND status = 'SKIPPED'",
                Integer.class);
        assertEquals(1, docRows, "跳过也要留单，回答「为什么没改金额」");
    }

    @Test
    @DisplayName("同一幂等键重复调用：idempotent=true 且台账金额不再变化")
    void idempotentReplay() {
        inbound("CA-IN-4", "2", new BigDecimal("10"), "WO-CA-0004");
        CostAdjustResponse first = adjust("CA:WO-CA-0004:12.6", "WO-CA-0004", new BigDecimal("12.6"));
        assertEquals(0, new BigDecimal("12.6").compareTo(stockAmount()));

        CostAdjustResponse second = adjust("CA:WO-CA-0004:12.6", "WO-CA-0004", new BigDecimal("12.6"));
        assertTrue(second.isIdempotent(), "重投命中幂等");
        assertEquals(first.getDocNo(), second.getDocNo(), "回放同一张单");
        assertEquals(0, new BigDecimal("12.6").compareTo(stockAmount()), "金额不再变化");
        Integer adjRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_ADJ'",
                Integer.class, MATERIAL);
        assertEquals(1, adjRows, "不重复写调整流水");
    }

    @Test
    @DisplayName("工单无入库流水 → 10004（不能凭空造账）")
    void notFoundWhenNoInbound() {
        BusinessException noFlow = assertThrows(BusinessException.class,
                () -> adjust("CA:WO-CA-NONE:1", "WO-CA-NONE", BigDecimal.ONE));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), noFlow.getCode(), "10004：查不到入库流水不能凭空造账");
    }

    @Test
    @DisplayName("M89：工单内批次已全部出库时不再抛 30002，差额改走「已实现」（借 6401 / 贷 5002）")
    void fullyShippedGoesToRealizedInsteadOfRejected() {
        inbound("CA-IN-5", "1", new BigDecimal("10"), "WO-CA-0005");
        StockWriteRequest out = new StockWriteRequest();
        out.setIdempotencyKey("CA-OUT-5");
        out.setMaterialId(MATERIAL);
        out.setWarehouseId(WAREHOUSE);
        out.setQuantity(BigDecimal.ONE);
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, out, "h-ca-out-5");

        // 此前工单级重估遇到「在手 0」直接抛 30002 把整次重估打回（只有单批入口有已实现分支）。
        // M89 把两条入口统一：货已卖完，差额必须能进当期销售成本，而不是让重估失败。
        CostAdjustResponse resp = adjust("CA:WO-CA-0005:99", "WO-CA-0005", new BigDecimal("99"));
        assertEquals("ADJUSTED", resp.getStatus());
        assertEquals(0, new BigDecimal("1").compareTo(resp.getRealizedQty()), "全部数量算已实现");
        assertEquals(0, new BigDecimal("89").compareTo(resp.getRealizedDiffAmount()), "99 − 10");
        assertEquals(0, BigDecimal.ZERO.compareTo(stockAmount()), "台账没有金额载体，一分不动");
        Integer realizedRows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_transaction WHERE material_id = ? AND trans_type = 'COST_REALIZED'",
                Integer.class, MATERIAL);
        assertEquals(1, realizedRows, "落 COST_REALIZED，不是 COST_ADJ");
        BigDecimal cogs = jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0) FROM fin_voucher_line l"
                        + " JOIN fin_voucher v ON v.id = l.voucher_id"
                        + " WHERE v.biz_type = 'COST_ADJUST' AND l.subject_code = '6401'", BigDecimal.class);
        assertEquals(0, new BigDecimal("89").compareTo(cogs), "借 6401 89");
    }

    // ---------------------------------------------------------------- 辅助

    private void inbound(String idemKey, String qty, BigDecimal price, String externalNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price);
        request.setExternalNo(externalNo);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, request, "h-" + idemKey);
    }

    private CostAdjustResponse adjust(String idemKey, String workOrderNo, BigDecimal target) {
        CostAdjustRequest request = new CostAdjustRequest();
        request.setIdempotencyKey(idemKey);
        request.setWorkOrderNo(workOrderNo);
        request.setMaterialCostAmount(target);
        return costAdjustService.adjust(APP_KEY, request, "hash-" + idemKey);
    }

    @Test
    @DisplayName("C-3：总额走 targetAmount，分项写进单据并进备注，差额仍按总额算")
    void breakdownRecordedOnDocument() {
        inbound("CA-IN-7", "2", new BigDecimal("10"), "WO-CA-0007");

        CostAdjustRequest request = new CostAdjustRequest();
        request.setIdempotencyKey("CA:WO-CA-0007:12.6");
        request.setWorkOrderNo("WO-CA-0007");
        request.setTargetAmount(new BigDecimal("12.6"));
        request.setMaterialCostAmount(new BigDecimal("6.6"));
        request.setLaborCostAmount(new BigDecimal("4"));
        request.setOverheadCostAmount(new BigDecimal("2"));
        CostAdjustResponse resp = costAdjustService.adjust(APP_KEY, request, "hash-c3-a");

        assertEquals("ADJUSTED", resp.getStatus());
        assertEquals(0, new BigDecimal("6.3").compareTo(resp.getNewPrice()), "新单价 = 总额 12.6 / 2");
        assertEquals(0, new BigDecimal("-7.4").compareTo(resp.getDiffAmount()), "差额按总额算，与分项无关");
        assertEquals(0, new BigDecimal("12.6").compareTo(resp.getTargetAmount()), "响应回目标总额");

        // 单据留痕
        String sql = "SELECT target_amount || '|' || material_cost_amount || '|' || labor_cost_amount"
                + " || '|' || overhead_cost_amount FROM inv_cost_adjust WHERE material_id = ?";
        String cols = jdbc.queryForObject(sql, String.class, MATERIAL);
        assertEquals("12.6000|6.6000|4.0000|2.0000", cols, "四个金额列都要落库：" + cols);

        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_cost_adjust WHERE material_id = ?", String.class, MATERIAL);
        assertTrue(remark.contains("材料 6.6") && remark.contains("人工 4") && remark.contains("费用 2"),
                "备注要点名三项：" + remark);
    }

    @Test
    @DisplayName("C-3：老调用方只传 materialCostAmount 仍可用，总额退回材料金额、分项留空")
    void legacyCallerWithoutTarget() {
        inbound("CA-IN-8", "2", new BigDecimal("10"), "WO-CA-0008");

        CostAdjustResponse resp = adjust("CA:WO-CA-0008:12.6", "WO-CA-0008", new BigDecimal("12.6"));

        assertEquals("ADJUSTED", resp.getStatus());
        assertEquals(0, new BigDecimal("12.6").compareTo(resp.getTargetAmount()), "targetAmount 退回 materialCostAmount");
        assertNull(resp.getLaborCostAmount(), "没传就留空，不要补 0");
        assertNull(resp.getOverheadCostAmount());
        String remark = jdbc.queryForObject(
                "SELECT remark FROM inv_cost_adjust WHERE material_id = ?", String.class, MATERIAL);
        assertFalse(remark.contains("（材料"), "老调用方没有分项描述：" + remark);
    }

    @Test
    @DisplayName("C-3：分项之和与总额差超 0.01 直接拒绝，且不动账")
    void breakdownMismatchRejected() {
        inbound("CA-IN-9", "2", new BigDecimal("10"), "WO-CA-0009");

        CostAdjustRequest request = new CostAdjustRequest();
        request.setIdempotencyKey("CA:WO-CA-0009:12.6");
        request.setWorkOrderNo("WO-CA-0009");
        request.setTargetAmount(new BigDecimal("12.6"));
        request.setMaterialCostAmount(new BigDecimal("6"));
        request.setLaborCostAmount(new BigDecimal("4"));   // 和 10 ≠ 12.6
        BusinessException ex = assertThrows(BusinessException.class,
                () -> costAdjustService.adjust(APP_KEY, request, "hash-c3-b"));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("0.01"), "报错要说明容差：" + ex.getMessage());
        assertEquals(0, new BigDecimal("20").compareTo(stockAmount()), "校验失败不许动账");
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM inv_cost_adjust WHERE material_id = ?", Integer.class, MATERIAL);
        assertEquals(0, rows, "校验失败不落单据");
    }

    @Test
    @DisplayName("C-3：总额与分项都不传时报参数错误（不能按 0 重估把成本抹平）")
    void targetRequired() {
        inbound("CA-IN-10", "2", new BigDecimal("10"), "WO-CA-0010");

        CostAdjustRequest request = new CostAdjustRequest();
        request.setIdempotencyKey("CA:WO-CA-0010:0");
        request.setWorkOrderNo("WO-CA-0010");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> costAdjustService.adjust(APP_KEY, request, "hash-c3-c"));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertEquals(0, new BigDecimal("20").compareTo(stockAmount()));
    }

    @Test
    @DisplayName("M21-C：全部在手时凭证两行，贷 1405 / 借 5002，金额 = 在手差额")
    void voucherBookedOnStockOnly() {
        inbound("CA-IN-11", "2", new BigDecimal("10"), "WO-CA-0011");

        CostAdjustResponse resp = adjust("CA:WO-CA-0011:12.6", "WO-CA-0011", new BigDecimal("12.6"));
        assertEquals("ADJUSTED", resp.getStatus());

        assertEquals(1, voucherCount(resp.getDocNo()), "一张 CA 单一张凭证");
        List<Map<String, Object>> lines = voucherLines(resp.getDocNo());
        assertEquals(2, lines.size(), "只在手调整：1405 + 5002 两行");
        assertLine(lines, "1405", null, new BigDecimal("7.4"));
        assertLine(lines, "5002", new BigDecimal("7.4"), null);
        assertVoucherBalanced(resp.getDocNo());
    }

    @Test
    @DisplayName("M21-C：已出库 1 件时拆两段——贷 1405 3.7、贷 6401 3.7、借 5002 7.4")
    void voucherSplitsRealized() {
        inbound("CA-IN-12", "2", new BigDecimal("10"), "WO-CA-0012");
        // 出库 1 件：货已经离开库存，这部分的差额不能再回存货
        inventoryService.decrease(MATERIAL, WAREHOUSE, new BigDecimal("1"),
                "SALES_OUT", "TEST", 0L, "OUT-CA-0012");
        assertEquals(0, new BigDecimal("1").compareTo(stockQty()), "出库后在手 1 件");

        CostAdjustResponse resp = adjust("CA:WO-CA-0012:12.6", "WO-CA-0012", new BigDecimal("12.6"));
        assertEquals("ADJUSTED", resp.getStatus());
        assertEquals(0, new BigDecimal("1").compareTo(resp.getRealizedQty()), "已出库 1 件");
        assertEquals(0, new BigDecimal("-3.7").compareTo(resp.getRealizedDiffAmount()), "(6.3-10)×1");
        assertEquals(0, new BigDecimal("-3.7").compareTo(resp.getDiffAmount()), "在手差额同额");

        List<Map<String, Object>> lines = voucherLines(resp.getDocNo());
        assertEquals(3, lines.size(), "1405 + 6401 + 5002 三行");
        assertLine(lines, "1405", null, new BigDecimal("3.7"));
        assertLine(lines, "6401", null, new BigDecimal("3.7"));
        assertLine(lines, "5002", new BigDecimal("7.4"), null);
        assertVoucherBalanced(resp.getDocNo());
        assertEquals(0, new BigDecimal("6.3").compareTo(stockAmount()), "存货只按在手量调整");
    }

    @Test
    @DisplayName("M21-C：成本调高时 1405 在借方、5002 在贷方（方向不能反）")
    void voucherPositiveDiff() {
        inbound("CA-IN-13", "2", new BigDecimal("5"), "WO-CA-0013");

        CostAdjustResponse resp = adjust("CA:WO-CA-0013:12.6", "WO-CA-0013", new BigDecimal("12.6"));
        assertEquals(0, new BigDecimal("2.6").compareTo(resp.getDiffAmount()), "(6.3-5)×2");

        List<Map<String, Object>> lines = voucherLines(resp.getDocNo());
        assertLine(lines, "1405", new BigDecimal("2.6"), null);
        assertLine(lines, "5002", null, new BigDecimal("2.6"));
        assertVoucherBalanced(resp.getDocNo());
    }

    @Test
    @DisplayName("M21-C：差额 <0.01 的 SKIPPED 单不出凭证")
    void skippedNoVoucher() {
        inbound("CA-IN-14", "2", new BigDecimal("10"), "WO-CA-0014");

        CostAdjustResponse resp = adjust("CA:WO-CA-0014:20", "WO-CA-0014", new BigDecimal("20"));
        assertEquals("SKIPPED", resp.getStatus());
        assertTrue(resp.isSkipped());
        assertEquals(0, voucherCount(resp.getDocNo()), "没动账就没有凭证");
    }

    @Test
    @DisplayName("M21-C：同一张 CA 单重复记账只留一张凭证（幂等）")
    void voucherIdempotent() {
        inbound("CA-IN-15", "2", new BigDecimal("10"), "WO-CA-0015");
        CostAdjustResponse resp = adjust("CA:WO-CA-0015:12.6", "WO-CA-0015", new BigDecimal("12.6"));
        assertEquals(1, voucherCount(resp.getDocNo()));

        Long adjustId = jdbc.queryForObject(
                "SELECT id FROM inv_cost_adjust WHERE doc_no = ?", Long.class, resp.getDocNo());
        // 直接再投一次（模拟 MES 重试 / 人工重复点）
        voucherPoster.postCostAdjust(new com.yichen.common.spi.CostAdjustVoucherPort.CostAdjustVoucher(
                adjustId, resp.getDocNo(), "WO-CA-0015", java.time.LocalDate.now(),
                resp.getDiffAmount(), resp.getRealizedDiffAmount()));

        assertEquals(1, voucherCount(resp.getDocNo()), "凭证仍是 1 张");
        assertEquals(2, voucherLines(resp.getDocNo()).size(), "分录没有追加");
    }

    private int voucherCount(String docNo) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM fin_voucher WHERE biz_type = 'COST_ADJUST' AND biz_no = ?",
                Integer.class, docNo);
        return n == null ? 0 : n;
    }

    private List<Map<String, Object>> voucherLines(String docNo) {
        return jdbc.queryForList("SELECT l.subject_code, l.debit_amount, l.credit_amount"
                + " FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id"
                + " WHERE v.biz_type = 'COST_ADJUST' AND v.biz_no = ? ORDER BY l.line_no", docNo);
    }

    private void assertLine(List<Map<String, Object>> lines, String subject, BigDecimal debit, BigDecimal credit) {
        Map<String, Object> line = lines.stream()
                .filter(l -> subject.equals(l.get("subject_code"))).findFirst()
                .orElseThrow(() -> new AssertionError("缺少科目 " + subject + " 的分录：" + lines));
        BigDecimal actualDebit = (BigDecimal) line.get("debit_amount");
        BigDecimal actualCredit = (BigDecimal) line.get("credit_amount");
        assertEquals(0, (debit == null ? BigDecimal.ZERO : debit).compareTo(actualDebit),
                subject + " 借方，实际 " + actualDebit);
        assertEquals(0, (credit == null ? BigDecimal.ZERO : credit).compareTo(actualCredit),
                subject + " 贷方，实际 " + actualCredit);
    }

    private void assertVoucherBalanced(String docNo) {
        Map<String, Object> sums = jdbc.queryForMap("SELECT sum(l.debit_amount) d, sum(l.credit_amount) c"
                + " FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id"
                + " WHERE v.biz_type = 'COST_ADJUST' AND v.biz_no = ?", docNo);
        assertEquals(0, ((BigDecimal) sums.get("d")).compareTo((BigDecimal) sums.get("c")),
                "借贷必须平衡：" + sums);
    }

    private BigDecimal stockAmount() {
        return jdbc.queryForObject(
                "SELECT round(quantity * cost_price, 4) FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
    }

    private BigDecimal stockPrice() {
        return jdbc.queryForObject(
                "SELECT cost_price FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
    }

    private BigDecimal stockQty() {
        return jdbc.queryForObject(
                "SELECT quantity FROM inv_stock WHERE material_id = ? AND warehouse_id = ?",
                BigDecimal.class, MATERIAL, WAREHOUSE);
    }
}
