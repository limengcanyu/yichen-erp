package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M131 存货缺口单据重记账（{@code docs/stock-gap-rebook-design.md}）。
 *
 * <p>锁死的口径：
 * <ul>
 *   <li>{@code VOIDED} 照抄原 VOID 凭证的<b>全部行</b>（不按族重算），原作废凭证留档不动；</li>
 *   <li>{@code MISSING} 按族模板重出，未登记模板的族拒绝修（repairable=false）；</li>
 *   <li>新凭证 {@code biz_id} 取<b>负数</b>（原凭证 id / 首条流水 id），否则撞
 *       {@code uk_fin_voucher_biz}（VOID 凭证仍占着坑）；</li>
 *   <li>幂等靠 {@code biz_no + "-REBOOK"}，复跑是 SKIPPED 不是再记一笔；</li>
 *   <li>D1 守卫：带业务载体的凭证不许裸冲销。</li>
 * </ul>
 */
class StockGapRebookTest extends PostgresIntegrationTest {

    private static final Long MAT = 880801L;
    private static final Long WH = 880802L;
    private static final LocalDate TODAY = LocalDate.now();
    private static final String BIZ_LO = "880800";
    private static final String BIZ_HI = "880899";

    @Autowired private InventoryService inventoryService;
    @Autowired private FinanceService financeService;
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
        // 本类造的凭证 biz_id 落在 880800..880899（重记账用负 id，取绝对值同段）
        jdbc.update("DELETE FROM fin_voucher_line WHERE voucher_id IN "
                + "(SELECT id FROM fin_voucher WHERE biz_id BETWEEN -" + BIZ_HI + " AND " + BIZ_HI + ")");
        jdbc.update("DELETE FROM fin_voucher WHERE biz_id BETWEEN -" + BIZ_HI + " AND " + BIZ_HI);
        seedMaterial();
        seedWarehouse();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- D2 重记账

    @Test
    @DisplayName("1 作废凭证照抄全部行：三行凭证补回三行、合计与原凭证一致，原作废凭证留档，复跑幂等")
    void voidedRebookCopiesOriginalLines() {
        long bizId = 880810L;
        // 两笔流水凑成一张采购入库单（100 + 20 = 120）
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", bizId, "M131-RK-1");
        inventoryService.increase(MAT, WH, new BigDecimal("2"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", bizId, "M131-RK-1");
        // 凭证三行：借 1405 100 / 借 1405 20 / 贷 2202 120 —— 两条借行拆开，模板重出只会给一条
        FinVoucher original = financeService.post(req("PURCHASE_RECEIVE", bizId, "M131-RK-1", TODAY, List.of(
                line("借：存货-A", "1405", "100", null),
                line("借：存货-B", "1405", "20", null),
                line("贷：应付", "2202", null, "120"))));
        jdbc.update("UPDATE fin_voucher SET status = 'VOID' WHERE id = ?", original.getId());

        VoucherGapRow before = row("M131-RK-1");
        assertEquals(VoucherGapService.VOIDED, before.getStatus());
        assertTrue(before.getRepairable(), "作废类带单号有金额，应当可修");
        assertNull(before.getRebookedVoucherNo(), "还没修过");

        StockGapRebookResult result = rebook(request(List.of("M131-RK-1")));
        assertEquals(1L, result.getRepaired(), "应新建一张凭证：" + result.getMessage() + " / " + result.getItems());
        assertEquals(0L, result.getFailed());
        assertAmount("120", result.getRepairedAmount());

        FinVoucher rebooked = voucherMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizNo, "M131-RK-1" + StockGapRebookService.REBOOK_SUFFIX)
                        .last("LIMIT 1"));
        assertNotNull(rebooked, "重记账凭证必须落库");
        assertEquals(bizId, rebooked.getBizId(), "新凭证落回原单据 biz_id，台账才认得出这张单");
        assertEquals("POSTED", rebooked.getStatus());
        assertEquals(original.getVoucherDate(), rebooked.getVoucherDate(), "日期照抄，不许落到今天");

        List<FinVoucherLine> lines = lineMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucherLine>()
                        .eq(FinVoucherLine::getVoucherId, rebooked.getId())
                        .orderByAsc(FinVoucherLine::getLineNo));
        assertEquals(3, lines.size(), "照抄全部行，不是按族模板出两行：" + lines);
        assertAmount("100", lines.get(0).getDebitAmount());
        assertAmount("20", lines.get(1).getDebitAmount());
        assertAmount("120", lines.get(2).getCreditAmount());
        assertEquals("1405", lines.get(0).getSubjectCode());
        assertEquals("2202", lines.get(2).getSubjectCode());

        // 原作废凭证仍在（作废是审计事实，不能抹），只是 biz_id 被腾到负数段当墓碑
        FinVoucher stillVoid = voucherMapper.selectById(original.getId());
        assertEquals("VOID", stillVoid.getStatus());
        assertNotNull(stillVoid.getDocNo(), "原凭证号必须留着，审计要能追");
        assertEquals(original.getId() == null ? 0L : -Math.abs(bizId), stillVoid.getBizId(),
                "原作废凭证的 biz_id 必须转负，腾出唯一索引的坑");
        assertEquals("M131-RK-1-VOID", stillVoid.getBizNo(), "墓碑单号带 -VOID 后缀");

        // 台账归零，且这行不再出现在缺口里
        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertTrue(gap.getRows().stream().noneMatch(r -> "M131-RK-1".equals(r.getBizNo())),
                "重记账后该单不该再是缺口：" + gap.getRows());
        assertAmount("0", gap.getGapAmount());
        assertTrue(gap.isReconciled());

        // 复跑幂等：不再出凭证
        StockGapRebookResult again = rebook(request(List.of("M131-RK-1")));
        assertEquals(0L, again.getRepaired());
        assertEquals(1L, again.getSkipped(), again.getMessage());
        assertAmount("0", again.getRepairedAmount());
    }

    @Test
    @DisplayName("2 缺凭证的采购入库按族模板重出：借 1405 / 贷 2202，日期取业务发生日，台账归零")
    void missingPurchaseReceiveUsesTemplate() {
        long bizId = 880820L;
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", bizId, "M131-RK-2");

        VoucherGapRow before = row("M131-RK-2");
        assertEquals(VoucherGapService.MISSING, before.getStatus());
        assertTrue(before.getRepairable());
        assertAmount("-100", before.getDiff());

        StockGapRebookResult result = rebook(request(List.of("M131-RK-2")));
        assertEquals(1L, result.getRepaired(), result.getMessage());
        assertAmount("100", result.getRepairedAmount());

        FinVoucher created = voucherMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizNo, "M131-RK-2" + StockGapRebookService.REBOOK_SUFFIX)
                        .last("LIMIT 1"));
        assertNotNull(created);
        assertEquals(bizId, created.getBizId(), "缺凭证的单没有坑位冲突，直接用原单据 biz_id");
        List<FinVoucherLine> lines = linesOf(created.getId());
        assertEquals(2, lines.size());
        assertAmount("100", lines.get(0).getDebitAmount());
        assertEquals("1405", lines.get(0).getSubjectCode());
        assertAmount("100", lines.get(1).getCreditAmount());
        assertEquals("2202", lines.get(1).getSubjectCode());

        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertAmount("0", gap.getGapAmount());
        assertTrue(gap.isReconciled(), "补完账，单据清单与估值表必须互相证明");
        assertAmount("0", gap.getBookedVariance());
    }

    @Test
    @DisplayName("3 缺凭证的销售出库按族模板重出：借 6401 / 贷 1405，成本方向不能翻")
    void missingSalesDeliveryUsesTemplate() {
        long inBiz = 880830L;
        long outBiz = 880831L;
        // 先建仓存成本：入库 10 × 10 = 100，并给它一张凭证（不然它自己也是缺口）
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", inBiz, "M131-RK-3");
        financeService.post(req("PURCHASE_RECEIVE", inBiz, "M131-RK-3", TODAY,
                List.of(line("借：存货", "1405", "100", null), line("贷：应付", "2202", null, "100"))));
        // 出库成本 100，故意不出凭证
        inventoryService.decrease(MAT, WH, new BigDecimal("10"), "SALE_OUT", "SALES_DELIVERY", outBiz, "M131-SD-3");

        VoucherGapRow before = row("M131-SD-3");
        assertEquals(VoucherGapService.MISSING, before.getStatus());
        assertAmount("100", before.getDiff(), "库存 −100、总账 0 → 差额 +100");

        StockGapRebookResult result = rebook(request(List.of("M131-SD-3")));
        assertEquals(1L, result.getRepaired(), result.getMessage());

        FinVoucher created = voucherMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizNo, "M131-SD-3" + StockGapRebookService.REBOOK_SUFFIX)
                        .last("LIMIT 1"));
        List<FinVoucherLine> lines = linesOf(created.getId());
        assertEquals("6401", lines.get(0).getSubjectCode(), "出库成本进主营业务成本借方");
        assertAmount("100", lines.get(0).getDebitAmount(), "金额取流水绝对值，方向由模板定（坑 44）");
        assertEquals("1405", lines.get(1).getSubjectCode());

        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertAmount("0", gap.getGapAmount());
        assertTrue(gap.isReconciled());
    }

    @Test
    @DisplayName("4 盘点族在 M132 已登记（净额符号定方向）：盘盈借 1405 贷 6602，补完台账归零")
    void invCheckIsRepairableBySign() {
        long bizId = 880840L;
        inventoryService.increase(MAT, WH, new BigDecimal("3"), new BigDecimal("10"),
                "CHECK_IN", "INV_CHECK", bizId, "M131-CHK-1");

        VoucherGapRow before = row("M131-CHK-1");
        assertEquals(VoucherGapService.MISSING, before.getStatus());
        assertTrue(before.getRepairable(), "M132 起盘点族有模板（设计 §4），按钮应当亮");

        StockGapRebookResult result = rebook(request(List.of("M131-CHK-1")));
        assertEquals(1L, result.getRepaired(), result.getMessage() + " / " + result.getItems());
        assertEquals(0L, result.getFailed());

        FinVoucher rebooked = voucherMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizNo, "M131-CHK-1" + StockGapRebookService.REBOOK_SUFFIX)
                        .last("LIMIT 1"));
        assertNotNull(rebooked, "登记了模板就该出凭证");
        List<FinVoucherLine> lines = linesOf(rebooked.getId());
        assertEquals(2, lines.size(), "净额一张两行：" + lines);
        assertEquals("1405", lines.get(0).getSubjectCode(), "盘盈：借存货");
        assertEquals("6602", lines.get(1).getSubjectCode(), "盘盈：贷待处理财产损溢");
        assertAmount("30", lines.get(0).getDebitAmount());

        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertTrue(gap.getRows().stream().noneMatch(r -> "M131-CHK-1".equals(r.getBizNo())),
                "补完缺口必须消失：" + gap.getRows());
    }

    @Test
    @DisplayName("5 金额为 0 的流水根本不进缺口：重记账不会把它算成补过一张")
    void zeroAmountFlowNeverEntersGap() {
        inventoryService.increase(MAT, WH, new BigDecimal("5"), BigDecimal.ZERO,
                "PUR_IN", "PURCHASE_RECEIVE", 880850L, "M131-RK-5");

        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertTrue(gap.getRows().stream().noneMatch(r -> "M131-RK-5".equals(r.getBizNo())),
                "inv=0 且 gl=0 不该进缺口：" + gap.getRows());
        // 台账对「有流水但金额 0 且无凭证」的组直接跳过（报了只是噪声，坑 45/60），连 MATCHED 都不算
        assertEquals(0L, gap.getDocCount(), "0 金额流水不参与对账");

        StockGapRebookResult result = rebook(request(List.of("M131-RK-5")));
        assertEquals(0L, result.getRepaired());
        assertEquals(0L, result.getSkippedZeroAmount(), "它连缺口都不是，不该被算进来");
        assertAmount("0", result.getRepairedAmount());
    }

    @Test
    @DisplayName("6 点名不可修的单：金额不一致 / 台账里没有这张单，各自如实回原因，不出凭证")
    void pointedDocsReportedHonestly() {
        // 金额不一致：流水 100、凭证 90
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", 880860L, "M131-RK-6");
        financeService.post(req("PURCHASE_RECEIVE", 880860L, "M131-RK-6", TODAY,
                List.of(line("借：存货", "1405", "90", null), line("贷：应付", "2202", null, "90"))));

        StockGapRebookResult result = rebook(request(List.of("M131-RK-6", "M131-NOT-EXIST")));
        assertEquals(0L, result.getRepaired());
        assertEquals(2L, result.getSkipped());
        assertEquals(0L, result.getFailed());
        assertEquals(2L, result.getRequested());
        String mismatch = result.getItems().get(0).getReason();
        assertTrue(mismatch.contains("金额不一致"), "要点名状态：" + mismatch);
        String unknown = result.getItems().get(1).getReason();
        assertTrue(unknown.contains("没有这张单"), "点错单号也要如实说：" + unknown);
    }

    // ---------------------------------------------------------------- D1 守卫

    @Test
    @DisplayName("7 D1 守卫：带业务载体的凭证不许裸冲销（30002），凭证仍 POSTED")
    void guardBlocksVoidOfCarrierVoucher() {
        long bizId = 880870L;
        inventoryService.increase(MAT, WH, new BigDecimal("10"), new BigDecimal("10"),
                "PUR_IN", "PURCHASE_RECEIVE", bizId, "M131-RK-7");
        FinVoucher voucher = financeService.post(req("PURCHASE_RECEIVE", bizId, "M131-RK-7", TODAY,
                List.of(line("借：存货", "1405", "100", null), line("贷：应付", "2202", null, "100"))));

        BusinessException error = assertThrows(BusinessException.class,
                () -> financeService.voidVoucher(voucher.getId()));
        assertEquals(30002, error.getCode(), "要用单据状态错误码，不是系统错误");
        assertTrue(error.getMessage().contains("采购入库"), "报错要点名是哪个业务族：" + error.getMessage());
        assertTrue(error.getMessage().contains("作废"), "要指路到单据侧走作废/反做：" + error.getMessage());
        assertEquals("POSTED", voucherMapper.selectById(voucher.getId()).getStatus(),
                "守卫必须在改状态之前拦住");
        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        assertTrue(gap.getRows().isEmpty(), "拦截后台账仍一致，不该出现缺口：" + gap.getRows());
        assertEquals(1L, gap.getMatchedCount());
        assertAmount("0", gap.getGapAmount());
    }

    // ---------------------------------------------------------------- 辅助

    private StockGapRebookResult rebook(StockGapRebookRequest request) {
        return rebookService.rebook(request);
    }

    private StockGapRebookRequest request(List<String> docNos) {
        StockGapRebookRequest request = new StockGapRebookRequest();
        request.setAsOf(TODAY);
        request.setDocNos(docNos);
        return request;
    }

    private VoucherGapRow row(String bizNo) {
        VoucherGapResponse gap = gapService.reconcile(TODAY, null, 1000);
        return gap.getRows().stream()
                .filter(r -> bizNo.equals(r.getBizNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("台账里没有 " + bizNo + "：" + gap.getRows()));
    }

    private List<FinVoucherLine> linesOf(Long voucherId) {
        return lineMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucherId)
                .orderByAsc(FinVoucherLine::getLineNo));
    }

    private VoucherPostRequest req(String bizType, Long bizId, String bizNo, LocalDate date,
                                   List<VoucherPostRequest.Line> lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizId);
        req.setBizNo(bizNo);
        req.setVoucherDate(date);
        req.setRemark("M131 缺口重记账测试凭证");
        req.setLines(lines);
        return req;
    }

    private VoucherPostRequest.Line line(String summary, String subject, String debit, String credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subject);
        if (debit != null) {
            line.setDebitAmount(new BigDecimal(debit));
        }
        if (credit != null) {
            line.setCreditAmount(new BigDecimal(credit));
        }
        return line;
    }

    private void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private void assertAmount(String expected, BigDecimal actual, String message) {
        BigDecimal want = new BigDecimal(expected);
        assertNotNull(actual, message);
        assertEquals(0, want.compareTo(actual), (message == null ? "" : message + "：")
                + "期望 " + expected + "，实际 " + actual.toPlainString());
    }

    private void seedMaterial() {
        if (materialMapper.selectById(MAT) != null) {
            return;
        }
        BaseMaterial material = new BaseMaterial();
        material.setId(MAT);
        material.setCode("M131-MAT");
        material.setName("缺口重记账测试料");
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
        warehouse.setCode("M131-WH");
        warehouse.setName("缺口重记账测试仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }
}
