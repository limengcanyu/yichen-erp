package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ProductionSplitFixView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.ProductionBackfillService;
import com.yichen.finance.service.ProductionSplitFixService;
import com.yichen.finance.service.ProductionVoucherPoster;
import com.yichen.common.spi.ProductionVoucherPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.report.dto.ProductionCostAccountView;
import com.yichen.report.dto.ProductionCostSummaryView;
import com.yichen.report.service.ProductionCostSummaryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M86 完工成本分项结转（见 {@code docs/receipt-cost-split-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>完工带材料分项时贷方拆两段：5001 材料 + 5002 工费，两段之和 = 借 1405 的总额（T1–T4）；</li>
 *   <li>领料与退料不拆（T5/T6）；红冲方向整体翻转（T7）；拆行不改 1405 与存货合计（T8）；</li>
 *   <li>两个记账入口（实时推送 / 历史补账）必须产出同一种凭证（T9/T19）；</li>
 *   <li>历史 5001 贷方余额用一张可反做的订正凭证搬到 5002（T10–T14）；</li>
 *   <li>报表应记口径随拆行同步，且<b>订正前后差额逐分不变</b>（T17 —— 违反就是把「修账」变成「报错」）。</li>
 * </ul>
 */
class ReceiptCostSplitTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 882001L;
    private static final Long WAREHOUSE = 882002L;
    private static final String APP_KEY = "ak_receipt_split_test";

    @Autowired private OpenApiWriteService writeService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private ProductionVoucherPoster poster;
    @Autowired private ProductionSplitFixService splitFixService;
    @Autowired private ProductionBackfillService backfillService;
    @Autowired private ProductionCostSummaryService summaryService;
    @Autowired private FinanceService financeService;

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
            material.setCode("RCS-MAT");
            material.setName("完工分项测试物料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WAREHOUSE);
            warehouse.setCode("RCS-WH");
            warehouse.setName("完工分项测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------ T1–T4 拆行形态

    @Test
    @DisplayName("T1 有材料分项：贷 5001 材料 3.20 + 贷 5002 工费 9.60，借 1405 12.80")
    void receiptSplitsIntoMaterialAndFee() {
        StockWriteResponse resp = inbound("RCS-IN-1", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-1");
        assertEquals(0, new BigDecimal("12.8").compareTo(resp.getCostAmount()));

        assertLines("PROD_RECEIPT", Map.of(
                "1405", "12.8000",
                "5001", "-3.2000",
                "5002", "-9.6000"));
    }

    @Test
    @DisplayName("T2 5001 余额 = 材料在制（领料 100 − 完工材料 60 = 40，不出贷方余额）")
    void productionBalanceKeepsOnlyMaterial() {
        seedStock("100", "10");
        outbound("RCS-OUT-1", "10");   // 领料 100 → 借 5001
        inbound("RCS-IN-2", "6", "10", new BigDecimal("60"), "WO-RCS-2"); // 完工 60、材料 60

        assertEquals(0, new BigDecimal("40").compareTo(balanceOf("5001")),
                "5001 只承担材料，余额应为材料在制 40");
    }

    @Test
    @DisplayName("T3 无材料分项：不拆，整额贷 5001（历史 65 笔走这条路径）")
    void receiptWithoutMaterialStaysTwoLines() {
        inbound("RCS-IN-3", "1", "100", null, "WO-RCS-3");

        assertLines("PROD_RECEIPT", Map.of("1405", "100.0000", "5001", "-100.0000"));
    }

    @Test
    @DisplayName("T4 材料分项 > 完工总额：截到总额、工费段为 0，不产生 0 金额分录")
    void materialGreaterThanAmountIsClamped() {
        // 真机 WO202612240004 那种偏斜数据：material 200 / 成本 100
        inbound("RCS-IN-4", "1", "100", new BigDecimal("200"), "WO-RCS-4");

        assertLines("PROD_RECEIPT", Map.of("1405", "100.0000", "5001", "-100.0000"),
                "材料额超过总额时按总额算材料，5001 不能被借成负数");
    }

    // ------------------------------------------------------------ T5–T6 不拆的两类

    @Test
    @DisplayName("T5 退料不拆：PROD_RETURN 只有两行")
    void returnIsNotSplit() {
        seedStock("100", "10");
        StockWriteRequest req = request("RCS-RET-1", "2", null, "RCS-RET-1");
        req.setSourceBizNo("MES-ISSUE-ORIGINAL");
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, req, "h-rcs-ret-1");

        Map<String, Object> voucher = oneVoucher("PROD_RETURN");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("1405", "20.0000", "5001", "-20.0000"), "退料本金只有材料");
    }

    @Test
    @DisplayName("T6 领料不拆：PROD_ISSUE 只有两行")
    void issueIsNotSplit() {
        seedStock("100", "10");
        outbound("RCS-OUT-6", "4");

        Map<String, Object> voucher = oneVoucher("PROD_ISSUE");
        assertLines(((Number) voucher.get("id")).longValue(),
                Map.of("5001", "40.0000", "1405", "-40.0000"));
    }

    // ------------------------------------------------------------ T7–T9 边界

    @Test
    @DisplayName("T7 红冲（金额为负）：两段方向整体翻转，借 5001/5002、贷 1405")
    void negativeReceiptFlipsBothSegments() {
        poster.postProduction(new ProductionVoucherPort.ProductionVoucher(
                "PROD_RECEIPT", 8_820_901L, "WO-RCS-RED", null, LocalDate.now(),
                new BigDecimal("-12.8"), new BigDecimal("3.2"), true, "完工入库"));

        assertLines("PROD_RECEIPT", Map.of(
                "1405", "-12.8000",
                "5001", "3.2000",
                "5002", "9.6000"),
                "红冲把两个贷方段一起翻成借方，不能只翻材料段");
    }

    @Test
    @DisplayName("T8 拆行不改 1405：入库金额与库存结存成本一致")
    void splitDoesNotChangeStockAmount() {
        inbound("RCS-IN-8A", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-8A");
        inbound("RCS-IN-8B", "1", "100", null, "WO-RCS-8B");

        assertEquals(0, new BigDecimal("12.8").compareTo(lineSignedOf("PROD_RECEIPT", "1405", "WO-RCS-8A")),
                "拆行的完工：借 1405 = 入库成本");
        assertEquals(0, new BigDecimal("100").compareTo(lineSignedOf("PROD_RECEIPT", "1405", "WO-RCS-8B")),
                "不拆的完工：借 1405 = 入库成本");
    }

    @Test
    @DisplayName("T9 幂等：同一 MES 记录重复推送只一张凭证（拆行不改幂等键）")
    void repeatPushDoesNotDuplicate() {
        inbound("RCS-IN-9", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-9");
        inbound("RCS-IN-9", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-9");

        assertEquals(1, countVouchers("PROD_RECEIPT"), "biz_id 幂等键未变");
    }

    // ------------------------------------------------------------ T10–T14 订正

    @Test
    @DisplayName("T10 订正：5001 贷方余额抹平到 0、5002 增加同额、凭证类型 PROD_SPLIT_FIX")
    void fixMovesCreditBalanceToVariance() {
        // 领料 40、无分项完工 60 → 5001 = −20
        seedStock("100", "10");
        outbound("RCS-OUT-10", "4");
        inbound("RCS-IN-10", "1", "60", null, "WO-RCS-10");
        assertEquals(0, new BigDecimal("-20").compareTo(balanceOf("5001")));

        ProductionSplitFixView view = splitFixService.fix(period());

        assertEquals(0, new BigDecimal("20").compareTo(view.getFixAmount()), "订正额 = |5001 余额|");
        assertEquals(0, new BigDecimal("-20").compareTo(view.getBalance5001()));
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf("5001")), "5001 归零");
        assertEquals(0, new BigDecimal("-20").compareTo(balanceOf("5002")), "5002 增加同额（贷方）");
        assertEquals("PROD_SPLIT_FIX", jdbc.queryForObject(
                "SELECT biz_type FROM fin_voucher WHERE id = ?", String.class, view.getVoucherId()));
        assertEquals(view.getPeriod(), jdbc.queryForObject(
                "SELECT biz_no FROM fin_voucher WHERE id = ?", String.class, view.getVoucherId()));
        assertFalse(view.isAlreadyFixed(), "首次订正不算重算");
    }

    @Test
    @DisplayName("T11 5001 为正（材料在制）时拒绝订正：30002，且不生成凭证")
    void fixRejectsPositiveBalance() {
        seedStock("100", "10");
        outbound("RCS-OUT-11", "10");   // 领料 100，无完工 → 5001 = +100
        inbound("RCS-IN-11", "1", "20", null, "WO-RCS-11");

        BusinessException e = assertThrows(BusinessException.class, () -> splitFixService.fix(period()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("无需订正"), "文案要让用户知道不用做：" + e.getMessage());
        assertEquals(0, countVouchers("PROD_SPLIT_FIX"));
    }

    @Test
    @DisplayName("T12 订正排除历史期末结转：PERIOD_CLOSING 的借方不参与余额计算")
    void fixExcludesPeriodClosing() {
        seedStock("100", "10");
        outbound("RCS-OUT-12", "4");
        inbound("RCS-IN-12", "1", "60", null, "WO-RCS-12");   // 5001 = −20
        // 造一条历史误结转：借 5001 50 / 贷 5002 50（M51 之前 5 开头被结转过的形态）
        postManual("PERIOD_CLOSING", "5001", "5002", new BigDecimal("50"));
        assertEquals(0, new BigDecimal("30").compareTo(balanceOfRaw("5001")), "含结转的原始余额是 +30");

        ProductionSplitFixView view = splitFixService.fix(period());

        assertEquals(0, new BigDecimal("-20").compareTo(view.getBalance5001()),
                "订正只看材料口径的余额（排除结转），否则会被误判成「有在制」");
        assertEquals(0, new BigDecimal("20").compareTo(view.getFixAmount()));
    }

    @Test
    @DisplayName("T13 重跑 = 按当前余额重算：凭证不增、alreadyFixed=true")
    void fixRerunRecomputes() {
        seedStock("100", "10");
        outbound("RCS-OUT-13", "4");
        inbound("RCS-IN-13", "1", "60", null, "WO-RCS-13");
        splitFixService.fix(period());

        // 再来一笔无分项完工 10：材料口径的余额变 −30（订正凭证被排除，所以是累计差），重算应订正 30
        inbound("RCS-IN-13B", "1", "10", null, "WO-RCS-13B");
        ProductionSplitFixView second = splitFixService.fix(period());

        assertTrue(second.isAlreadyFixed(), "第二次是重算");
        assertEquals(0, new BigDecimal("30").compareTo(second.getFixAmount()),
                "重算订正的是累计余额（含上一次那 20），不是增量");
        assertEquals(1, countVouchers("PROD_SPLIT_FIX"), "一期一张：旧的逻辑删除、只留一张");
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf("5001")), "重算后 5001 仍归零");
    }

    @Test
    @DisplayName("T14 反做：逻辑删除后 5001/5002 恢复订正前余额")
    void rollbackRestoresBalances() {
        seedStock("100", "10");
        outbound("RCS-OUT-14", "4");
        inbound("RCS-IN-14", "1", "60", null, "WO-RCS-14");
        splitFixService.fix(period());
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf("5001")));

        ProductionSplitFixView view = splitFixService.rollback(period());

        assertEquals(0, new BigDecimal("-20").compareTo(balanceOf("5001")), "5001 回到 −20");
        assertEquals(0, BigDecimal.ZERO.compareTo(balanceOf("5002")), "5002 归零");
        assertEquals(0, new BigDecimal("-20").compareTo(view.getBalance5001()), "返回的视图是撤销后的余额");
        assertEquals(0, countVouchers("PROD_SPLIT_FIX"), "凭证逻辑删除，列表不再显示");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = 'PROD_SPLIT_FIX' AND deleted = TRUE",
                Integer.class), "留痕：删了但还在库里");
    }

    // ------------------------------------------------------------ T15–T19 口径一致性

    @Test
    @DisplayName("T15 两个出口一致：流水 material_cost_amount = 凭证贷 5001")
    void materialCostMatchesVoucher() {
        inbound("RCS-IN-15", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-15");

        BigDecimal stamp = jdbc.queryForObject("""
                SELECT material_cost_amount FROM inv_transaction
                WHERE material_id = ? AND trans_type = 'MES_IN' AND deleted = FALSE
                """, BigDecimal.class, MATERIAL);
        assertEquals(0, new BigDecimal("3.2").compareTo(stamp), "分项落库");
        assertEquals(0, stamp.compareTo(
                lineSignedOf("PROD_RECEIPT", "5001", "WO-RCS-15").abs()),
                "记账用的材料额必须与落库的分项相等（坑 156 同族：两个出口不能各算一份）");
    }

    @Test
    @DisplayName("T16 完整链路：领料 → 无分项完工 → 订正 → 有分项完工，5001 只剩材料在制")
    void fullChainKeepsOnlyMaterial() {
        seedStock("100", "10");
        outbound("RCS-OUT-16", "4");                                  // 领料 40
        inbound("RCS-IN-16A", "1", "60", null, "WO-RCS-16A");          // 历史形态：整额 60 贷 5001
        splitFixService.fix(period());                                 // 5001 归零
        inbound("RCS-IN-16B", "1", "12.8", new BigDecimal("3.2"), "WO-RCS-16B");

        assertEquals(0, new BigDecimal("-3.2").compareTo(balanceOf("5001")),
                "订正后再完工：5001 只承担材料，贷方余额 3.2");
        assertEquals(0, new BigDecimal("-29.6").compareTo(balanceOf("5002")),
                "5002 = 订正 20 + 这笔工费 9.6");
    }

    @Test
    @DisplayName("T17 订正前后报表差额逐分不变（否则订正会把平账变爆红）")
    void fixDoesNotChangeReportDiff() {
        seedStock("100", "10");
        outbound("RCS-OUT-17", "4");
        inbound("RCS-IN-17", "1", "60", null, "WO-RCS-17");
        // 造顺差：领料流水 40 但凭证多记 16.6（模拟重估改写流水、凭证按旧值记账）
        postManual("MANUAL_ADJUST", "5002", "5001", new BigDecimal("16.6"));

        ProductionCostSummaryView before = summaryService.summary(period());
        BigDecimal diff5001Before = account(before, "5001").getDiff();
        BigDecimal diff5002Before = account(before, "5002").getDiff();

        ProductionSplitFixView fix = splitFixService.fix(period());

        ProductionCostSummaryView after = summaryService.summary(period());
        ProductionCostAccountView row5001 = account(after, "5001");
        assertEquals(0, diff5001Before.compareTo(row5001.getDiff()),
                "5001 差额必须逐分不变；变了解就是订正污染了诊断结论");
        assertEquals(0, diff5002Before.compareTo(account(after, "5002").getDiff()),
                "5002 差额同理");
        assertEquals(0, fix.getFixAmount().compareTo(row5001.getAdjustAmount()),
                "「已订正」列要等于订正额（5001 行是正数）");
        assertEquals(0, fix.getFixAmount().negate().compareTo(account(after, "5002").getAdjustAmount()),
                "5002 行的已订正是负数（贷方），取绝对值会让两个科目各差一倍");
    }

    @Test
    @DisplayName("T18 无分项完工的应记按整额算材料：5001 应记 = 领料 − 完工总额")
    void unsplitReceiptCountsAsMaterial() {
        seedStock("100", "10");
        outbound("RCS-OUT-18", "4");
        inbound("RCS-IN-18", "1", "60", null, "WO-RCS-18");

        ProductionCostSummaryView view = summaryService.summary(period());

        assertEquals(0, new BigDecimal("-20").compareTo(account(view, "5001").getShouldAmount()),
                "无分项 → 整额当材料，应记 = 40 − 60 = −20");
        assertEquals(0, BigDecimal.ZERO.compareTo(account(view, "5001").getDiff()),
                "应记与实记一致，不报差额");
        assertEquals(0, new BigDecimal("60").compareTo(view.getPeriodFlow().getReceiptMaterialAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(view.getPeriodFlow().getReceiptFeeAmount()));
    }

    @Test
    @DisplayName("T19 补账路径也拆行：两个入口不能产出两种凭证")
    void backfillAlsoSplits() {
        // 绕过 openapi 直接写流水（模拟历史数据只有流水、没有凭证），带材料分项
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal("2"),
                new BigDecimal("6.4"), "MES_IN", "MES_WORK_ORDER", 8_820_902L, "WO-RCS-19",
                (QualityTag) null, (String) null);
        jdbc.update("UPDATE inv_transaction SET material_cost_amount = 3.2 WHERE biz_id = ?", 8_820_902L);
        assertEquals(0, countVouchers("PROD_RECEIPT"));

        backfillService.backfill();

        assertLines("PROD_RECEIPT", Map.of(
                "1405", "12.8000",
                "5001", "-3.2000",
                "5002", "-9.6000"),
                "补账必须与实时推送同口径，否则老数据补出来的凭证永远不拆");
    }

    // ------------------------------------------------------------ helpers

    private void seedStock(String qty, String price) {
        inventoryService.increase(MATERIAL, WAREHOUSE, (String) null, new BigDecimal(qty),
                new BigDecimal(price), "PUR_IN", "PURCHASE_RECEIVE", 1L, "SEED-RCS-" + qty,
                (QualityTag) null, (String) null);
    }

    private StockWriteResponse inbound(String idemKey, String qty, String price,
                                       BigDecimal materialCostAmount, String externalNo) {
        return writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request(idemKey, qty, price, materialCostAmount, externalNo), "h-in-" + idemKey);
    }

    private StockWriteResponse outbound(String idemKey, String qty) {
        return writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND,
                request(idemKey, qty, null, null, idemKey), "h-out-" + idemKey);
    }

    private StockWriteRequest request(String idemKey, String qty, String price, String externalNo) {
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

    /** 手工凭证：借 debitCode / 贷 creditCode，用来模拟历史结转与流水改写 */
    private void postManual(String bizType, String debitCode, String creditCode, BigDecimal amount) {
        List<VoucherPostRequest.Line> lines = new ArrayList<>(2);
        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode(debitCode);
        debit.setSummary("RCS 测试手工凭证");
        debit.setDebitAmount(amount);
        debit.setCreditAmount(BigDecimal.ZERO);
        lines.add(debit);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode(creditCode);
        credit.setSummary("RCS 测试手工凭证");
        credit.setDebitAmount(BigDecimal.ZERO);
        credit.setCreditAmount(amount);
        lines.add(credit);

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(System.nanoTime());
        req.setBizNo("RCS-MANUAL-" + System.nanoTime());
        req.setVoucherDate(LocalDate.now());
        req.setRemark("M86 测试用手工凭证");
        req.setLines(lines);
        financeService.post(req);
    }

    private Map<String, Object> oneVoucher(String bizType) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, biz_no FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE", bizType);
        assertEquals(1, rows.size(), bizType + " 应恰好一张凭证");
        return rows.get(0);
    }

    private int countVouchers(String bizType) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = ? AND deleted = FALSE",
                Integer.class, bizType);
        return n == null ? 0 : n;
    }

    private void assertLines(String bizType, Map<String, String> expected) {
        assertLines(bizType, expected, "科目净额（借正贷负）");
    }

    private void assertLines(String bizType, Map<String, String> expected, String message) {
        Map<String, Object> voucher = oneVoucher(bizType);
        assertLines(((Number) voucher.get("id")).longValue(), expected, message);
    }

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
            assertEquals(0, new BigDecimal(want).compareTo(signed),
                    message + "：" + code + " 净额应为 " + want + "，实际 " + signed);
        }
    }

    /** 某凭证里某科目的带符号净额（借正贷负），按外部单号定位凭证 */
    private BigDecimal lineSignedOf(String bizType, String subjectCode, String bizNo) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
                FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id
                WHERE v.biz_type = ? AND v.biz_no = ? AND v.deleted = FALSE AND l.subject_code = ?
                """, BigDecimal.class, bizType, bizNo, subjectCode);
    }

    /** 科目余额（借 − 贷），与报表同口径：排除期末结转 */
    private BigDecimal balanceOf(String code) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
                FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id
                WHERE v.deleted = FALSE AND v.status = 'POSTED' AND l.subject_code = ?
                  AND v.biz_type NOT IN ('PERIOD_CLOSING')
                """, BigDecimal.class, code);
    }

    /** 不排除任何凭证类型的原始余额（T12 用来看「含结转」的数） */
    private BigDecimal balanceOfRaw(String code) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(l.debit_amount - l.credit_amount), 0)
                FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id
                WHERE v.deleted = FALSE AND l.subject_code = ?
                """, BigDecimal.class, code);
    }

    private ProductionCostAccountView account(ProductionCostSummaryView view, String code) {
        return view.getAccounts().stream()
                .filter(a -> code.equals(a.getSubjectCode()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("报表缺少科目 " + code));
    }

    private static String period() {
        LocalDate today = LocalDate.now();
        return today.getYear() + "-" + String.format("%02d", today.getMonthValue());
    }
}
