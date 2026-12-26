package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.service.check.OverheadUnallocatedCheck;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.OverheadAllocationLineView;
import com.yichen.inventory.dto.OverheadAllocationRequest;
import com.yichen.inventory.dto.OverheadAllocationView;
import com.yichen.inventory.dto.OverheadPeriodView;
import com.yichen.inventory.dto.OverheadSaveRequest;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.inventory.service.OverheadService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M59-B 制造费用归集与期末分配（设计见 {@code docs/production-cost-accounting-design.md} §3 D4–D18、§7）。
 *
 * <p>全部走真实链路：入库由开放平台写接口产生（分项才落库），归集/分配/反分配走 {@link OverheadService}，
 * 凭证断言查 {@code fin_voucher_line}，成本断言查 {@code inv_transaction} 与 {@code inv_cost_adjust}。
 */
class OverheadAllocationTest extends PostgresIntegrationTest {

    private static final String APP_KEY = "ak_overhead_test";
    private static final Long MATERIAL = 990201L;
    private static final Long WAREHOUSE = 990202L;
    private static final String PERIOD = YearMonth.now().toString();

    @Autowired private OpenApiWriteService writeService;
    @Autowired private OverheadService overheadService;
    @Autowired private InvCostAdjustService costAdjustService;
    @Autowired private OverheadUnallocatedCheck unallocatedCheck;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        warehouse();
        material();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 归集单

    @Test
    @DisplayName("保存草稿：全量替换明细，同一期间始终只有一张单")
    void saveReplacesItems() {
        OverheadPeriodView first = save(item("6602", "车间水电", "60"), item("6601", "车间管理工资", "40"));
        assertEquals(0, new BigDecimal("100").compareTo(first.getTotalAmount()));
        assertEquals(2, first.getItems().size());
        assertEquals("DRAFT", first.getStatus());

        OverheadPeriodView second = save(item("6602", "车间水电", "80"));
        assertEquals(0, new BigDecimal("80").compareTo(second.getTotalAmount()), "合计跟着明细走");
        assertEquals(1, second.getItems().size(), "全量替换，老明细不再出现");
        assertEquals(first.getId(), second.getId(), "同一期间只有一张单");
        assertEquals(1, count("SELECT count(*) FROM inv_overhead_item WHERE deleted = FALSE"), "库里只有一条有效明细");
    }

    @Test
    @DisplayName("归集明细科目必须 6 开头：拿 5101 或 1405 来归集直接拒绝")
    void nonSixSubjectRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> save(item("5101", "制造费用", "100")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("不是损益类费用科目"), e.getMessage());

        BusinessException zero = assertThrows(BusinessException.class,
                () -> save(item("6602", "车间水电", "0")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), zero.getCode());
    }

    @Test
    @DisplayName("过账：借 5101 / 贷 6602+6601，金额一致，凭证号回填")
    void postCreatesVoucher() {
        OverheadPeriodView saved = save(item("6602", "车间水电", "60"), item("6601", "车间管理工资", "40"));
        OverheadPeriodView posted = overheadService.post(saved.getId());

        assertEquals("POSTED", posted.getStatus());
        assertNotNull(posted.getVoucherNo());
        Map<String, BigDecimal> lines = voucherLines("OVERHEAD_COLLECT", posted.getId());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get("5101")), "借 5101 制造费用");
        assertEquals(0, new BigDecimal("-60").compareTo(lines.get("6602")), "贷 6602（负数表示贷方）");
        assertEquals(0, new BigDecimal("-40").compareTo(lines.get("6601")), "贷 6601");
        assertEquals(0, new BigDecimal("100").compareTo(posted.getGlBalance()), "5101 本期余额 = 100");
        assertEquals(0, BigDecimal.ZERO.compareTo(posted.getGlDiff()), "与归集单合计一致");
    }

    @Test
    @DisplayName("重复过账拒绝：只有草稿能过账")
    void postTwiceRejected() {
        OverheadPeriodView posted = overheadService.post(save(item("6602", "车间水电", "60")).getId());
        BusinessException e = assertThrows(BusinessException.class, () -> overheadService.post(posted.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
    }

    @Test
    @DisplayName("已关账期间不能维护归集单（30004）")
    void closedPeriodRejected() {
        jdbc.update("INSERT INTO fin_period (id, tenant_id, period, status, version, deleted) "
                + "VALUES (990299, 1, ?, 'CLOSED', 0, FALSE)", PERIOD);
        BusinessException e = assertThrows(BusinessException.class, () -> save(item("6602", "车间水电", "60")));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), e.getCode());
    }

    @Test
    @DisplayName("归集单被过账后不能直接改：要先红冲")
    void postedCollectCannotBeEdited() {
        OverheadPeriodView posted = overheadService.post(save(item("6602", "车间水电", "60")).getId());
        BusinessException e = assertThrows(BusinessException.class,
                () -> overheadService.save(request(item("6602", "车间水电", "80"))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());

        OverheadPeriodView reversed = overheadService.reverse(posted.getId());
        assertEquals("REVERSED", reversed.getStatus());
        assertEquals("VOID", jdbc.queryForObject("SELECT status FROM fin_voucher WHERE id = ?",
                String.class, posted.getVoucherId()), "红冲 = 冲销原凭证");
        // 红冲后可以重新编辑
        OverheadPeriodView again = save(item("6602", "车间水电", "80"));
        assertEquals("DRAFT", again.getStatus());
    }

    // ---------------------------------------------------------------- 试算

    @Test
    @DisplayName("试算按直接材料成本：25 / 75，Σ分摊 = 总额")
    void previewByMaterialCost() {
        inbound("OH-1a", "2", "10", "10", "WO-OH-1");
        inbound("OH-1b", "3", "10", "30", "WO-OH-2");
        postCollect("100");

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("40").compareTo(preview.getBaseTotal()), "基数 10 + 30");
        assertEquals(0, new BigDecimal("100").compareTo(preview.getTotalAmount()));
        assertEquals(0, new BigDecimal("25").compareTo(share(preview, "WO-OH-1")), "100 × 10/40");
        assertEquals(0, new BigDecimal("75").compareTo(share(preview, "WO-OH-2")), "100 × 30/40 = 75");
        assertEquals(0, BigDecimal.ZERO.compareTo(sumShare(preview).subtract(new BigDecimal("100"))),
                "Σ分摊 = 总额，不掉一分钱");
        assertEquals(0, count("SELECT count(*) FROM inv_overhead_allocation"), "试算不落库");
    }

    @Test
    @DisplayName("试算按完工数量：1 件 / 3 件 → 25 / 75")
    void previewByQuantity() {
        inbound("OH-2a", "1", "10", "1", "WO-OH-3");
        inbound("OH-2b", "3", "10", "3", "WO-OH-4");
        postCollect("100");

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_QTY));
        assertEquals(0, new BigDecimal("4").compareTo(preview.getBaseTotal()));
        assertEquals(0, new BigDecimal("25").compareTo(share(preview, "WO-OH-3")));
        assertEquals(0, new BigDecimal("75").compareTo(share(preview, "WO-OH-4")));
    }

    @Test
    @DisplayName("试算按报工工时：60 分 / 180 分 → 25 / 75；基数为 0 时点名提示换口径")
    void previewByLaborMinutes() {
        StockWriteRequest a = request("OH-3a", "1", "10", "1", "WO-OH-5");
        a.setLaborMinutes(60);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, a, "h-OH-3a");
        StockWriteRequest b = request("OH-3b", "1", "10", "1", "WO-OH-6");
        b.setLaborMinutes(180);
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, b, "h-OH-3b");
        postCollect("100");

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_LABOR_MINUTES));
        assertEquals(0, new BigDecimal("240").compareTo(preview.getBaseTotal()));
        assertEquals(0, new BigDecimal("25").compareTo(share(preview, "WO-OH-5")));
        assertEquals(0, new BigDecimal("75").compareTo(share(preview, "WO-OH-6")));
    }

    @Test
    @DisplayName("本期没有入库单（或基数全 0）时拒绝:不能让分摊额无处可落")
    void previewWithoutBaseRejected() {
        postCollect("100");
        BusinessException e = assertThrows(BusinessException.class,
                () -> overheadService.preview(req(OverheadService.BASE_MATERIAL)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
    }

    // ---------------------------------------------------------------- 分配

    @Test
    @DisplayName("应用分配：每条入库流水各自重估到「原目标 + 分摊」，凭证 借5002/贷5101，5101 归零")
    void applyRevaluesEveryInbound() {
        inbound("OH-4a", "2", "10", "10", "WO-OH-7");   // 20 元，材料 10
        inbound("OH-4b", "3", "10", "30", "WO-OH-8");   // 30 元，材料 30
        OverheadPeriodView collect = postCollect("100");

        OverheadAllocationView applied = overheadService.apply(req(OverheadService.BASE_MATERIAL));
        assertNotNull(applied.getId());
        assertEquals("APPLIED", applied.getStatus());
        assertNotNull(applied.getVoucherNo());
        assertEquals(2, applied.getLines().size());
        applied.getLines().forEach(l -> assertNotNull(l.getAdjustDocNo(), "每批都要落重估单"));

        // 单价 = (原目标 + 分摊) ÷ 数量
        assertEquals(0, new BigDecimal("22.5").compareTo(unitCost("WO-OH-7")), "(20 + 25) / 2");
        assertEquals(0, new BigDecimal("35").compareTo(unitCost("WO-OH-8")), "(30 + 75) / 3");

        Map<String, BigDecimal> lines = voucherLines("OVERHEAD_ALLOC", applied.getId());
        assertEquals(0, new BigDecimal("100").compareTo(lines.get("5002")), "借 5002 生产成本差异");
        assertEquals(0, new BigDecimal("-100").compareTo(lines.get("5101")), "贷 5101 制造费用");
        assertEquals(0, BigDecimal.ZERO.compareTo(overheadService.view(PERIOD).getGlBalance()), "5101 期末归零");
        // M86 起工费不再进 5001、而是贷 5002：OH-4a（材料 10 / 工费 10）+ OH-4b（材料 30 / 工费 0）
        // → 完工贷 5002 合计 10，与「借 5002 100（分配）」+「贷 5002 100（重估）」相抵后余额 −10。
        // 5002 的期末差异结转留 M87，所以这里不再断言归零（原断言写于 M86 之前）。
        assertEquals(0, new BigDecimal("-10").compareTo(subjectBalance("5002")),
                "5002 = 完工工费 10（M86 起工费落在 5002，不再被重估对冲为 0）");
        assertEquals(collect.getTotalAmount().compareTo(applied.getTotalAmount()), 0);
    }

    @Test
    @DisplayName("一期只允许一次分配：已 APPLIED 时再分拒绝，反分配之后才能再分")
    void onlyOneAppliedAllocation() {
        inbound("OH-5a", "2", "10", "10", "WO-OH-9");
        postCollect("50");
        OverheadAllocationView applied = overheadService.apply(req(OverheadService.BASE_MATERIAL));

        BusinessException e = assertThrows(BusinessException.class,
                () -> overheadService.apply(req(OverheadService.BASE_MATERIAL)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("只允许一次分配"), e.getMessage());

        overheadService.reverseAllocation(applied.getId());
        assertNotNull(overheadService.apply(req(OverheadService.BASE_MATERIAL)).getId(), "反分配后可以重新分配");
    }

    @Test
    @DisplayName("已含 MES 附加费的入库单被排除：不参与分摊，页面能看出排除了几张、多少钱")
    void mesOverheadExcluded() {
        inbound("OH-6a", "2", "10", "10", "WO-OH-10");
        StockWriteRequest withOverhead = request("OH-6b", "2", "10", "10", "WO-OH-11");
        withOverhead.setOverheadCostAmount(new BigDecimal("5"));
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND, withOverhead, "h-OH-6b");
        postCollect("100");

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_MATERIAL));
        assertEquals(1, preview.getExcludedCount());
        assertEquals(0, new BigDecimal("5").compareTo(preview.getExcludedAmount()), "排除的是 MES 已收的费用");
        assertEquals(1, preview.getLines().size(), "只剩没含附加费的那张");
        assertEquals(0, new BigDecimal("100").compareTo(preview.getLines().get(0).getShareAmount()),
                "总额全给唯一可分配的入库单");

        OverheadPeriodView view = overheadService.view(PERIOD);
        assertEquals(1, view.getExcludedCount(), "首屏也要能看到排除了几张");
        assertEquals(0, new BigDecimal("5").compareTo(view.getExcludedAmount()));
    }

    @Test
    @DisplayName("反分配：单价精确回到分配前，分配凭证被冲销，明细置 REVERSED")
    void reverseRestoresCost() {
        inbound("OH-7a", "2", "10", "10", "WO-OH-12");
        inbound("OH-7b", "3", "10", "30", "WO-OH-13");
        postCollect("100");
        OverheadAllocationView applied = overheadService.apply(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("22.5").compareTo(unitCost("WO-OH-12")));
        Long allocVoucherId = voucherId("OVERHEAD_ALLOC", applied.getId());

        OverheadAllocationView reversed = overheadService.reverseAllocation(applied.getId());
        assertEquals("REVERSED", reversed.getStatus());
        assertEquals(0, new BigDecimal("10").compareTo(unitCost("WO-OH-12")), "回到原单价 20/2");
        assertEquals(0, new BigDecimal("10").compareTo(unitCost("WO-OH-13")), "回到原单价 30/3");
        assertEquals("VOID", jdbc.queryForObject("SELECT status FROM fin_voucher WHERE id = ?",
                String.class, allocVoucherId), "分配凭证被冲销");
        assertEquals(0, count("SELECT count(*) FROM inv_overhead_allocation_line WHERE status = 'APPLIED'"),
                "明细全部 REVERSED");
        assertEquals(0, new BigDecimal("100").compareTo(overheadService.view(PERIOD).getGlBalance()),
                "5101 余额回到未分配状态");
    }

    @Test
    @DisplayName("先分配后反分配再分配：起点带上已生效差额，不会把上一轮摊的钱算漏（坑 90）")
    void reapplyAfterReverseHasCorrectBase() {
        inbound("OH-8a", "2", "10", "10", "WO-OH-14");
        postCollect("100");
        OverheadAllocationView applied = overheadService.apply(req(OverheadService.BASE_MATERIAL));
        overheadService.reverseAllocation(applied.getId());

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("20").compareTo(preview.getLines().get(0).getOldTargetAmount()),
                "回退后起点是原目标 20，不是被抬过的 120");

        overheadService.apply(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("60").compareTo(unitCost("WO-OH-14")), "(20 + 100) / 2");
    }

    @Test
    @DisplayName("分配前已有 MES 重估：起点是「入账 + 已生效差额」，分摊在它之上叠加")
    void existingCostAdjustIncludedInBase() {
        inbound("OH-9a", "2", "10", "10", "WO-OH-15");
        costAdjustService.adjustByWorkOrder("WO-OH-15", new BigDecimal("30"));
        postCollect("20");

        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("30").compareTo(preview.getLines().get(0).getOldTargetAmount()),
                "起点 = 20 入账 + 10 重估");

        overheadService.apply(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("25").compareTo(unitCost("WO-OH-15")), "(30 + 20) / 2，不是 (20+20)/2");
    }

    @Test
    @DisplayName("批次已全部发出：分摊额全进销售成本（6401），不因为「在手 0 件」把成本丢掉")
    void fullyShippedBatchGoesToCogs() {
        inbound("OH-10a", "2", "10", "10", "WO-OH-16");
        StockWriteRequest out = request("OH-10out", "2", null, null, "SO-OH-16");
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, out, "h-OH-10out");
        postCollect("50");

        OverheadAllocationView applied = overheadService.apply(req(OverheadService.BASE_MATERIAL));
        String docNo = applied.getLines().get(0).getAdjustDocNo();
        assertNotNull(docNo);
        assertEquals(0, new BigDecimal("2").compareTo(jdbc.queryForObject(
                        "SELECT realized_qty FROM inv_cost_adjust WHERE doc_no = ?", BigDecimal.class, docNo)),
                "全部数量都算已实现");
        assertEquals(0, new BigDecimal("50").compareTo(jdbc.queryForObject(
                        "SELECT realized_diff_amount FROM inv_cost_adjust WHERE doc_no = ?",
                        BigDecimal.class, docNo)),
                "差额 50 全进销售成本");
        assertTrue(subjectBalance("6401").abs().compareTo(new BigDecimal("50")) == 0,
                "6401 主营业务成本应有 50，实际 " + subjectBalance("6401"));
    }

    @Test
    @DisplayName("M89：分配前已有「只进损益」的重估（批次已发完）：起点也要含它，不能退回裸入账额")
    void realizedOnlyAdjustIncludedInBase() {
        inbound("OH-12a", "2", "10", "10", "WO-OH-18");
        StockWriteRequest out = request("OH-12out", "2", null, null, "SO-OH-18");
        writeService.write(APP_KEY, OpenApiWriteService.API_OUTBOUND, out, "h-OH-12out");
        // 全部发出后再重估 → 走 adjustFullyRealized，落 COST_REALIZED（不动台账）
        costAdjustService.adjustByWorkOrder("WO-OH-18", new BigDecimal("30"));
        assertEquals(1, count("SELECT count(*) FROM inv_transaction WHERE biz_no = 'WO-OH-18'"
                + " AND trans_type = 'COST_REALIZED'"), "已发完批次的重估落 COST_REALIZED");

        postCollect("20");
        OverheadAllocationView preview = overheadService.preview(req(OverheadService.BASE_MATERIAL));
        assertEquals(0, new BigDecimal("30").compareTo(preview.getLines().get(0).getOldTargetAmount()),
                "起点 = 20 入账 + 10 只进损益的重估；effectiveAdjustments 漏认这一类会退回 20");
    }

    @Test
    @DisplayName("关账检查项：分配前 5101 有余额报 WARN，分配后通过")
    void unallocatedCheckWarnsBeforeAndPassesAfter() {
        inbound("OH-11a", "2", "10", "10", "WO-OH-17");
        postCollect("100");
        PeriodCloseCheckResult before = check();
        assertTrue(!before.isPassed(), "5101 挂着 100 要报出来");
        assertTrue(before.getSummary().contains("未分配"), before.getSummary());
        assertEquals(0, new BigDecimal("100").compareTo(before.getAmount()));
        assertEquals(PeriodCloseCheck.Severity.WARN, unallocatedCheck.severity(), "是 WARN：允许填原因放行");

        overheadService.apply(req(OverheadService.BASE_MATERIAL));
        assertTrue(check().isPassed(), "分配后 5101 归零，检查通过");
        assertEquals(0, BigDecimal.ZERO.compareTo(overheadService.view(PERIOD).getGlDiff()),
                "分配后差额应按「账面 − 还挂在 5101 上的金额」算，仍是 0，不是 −合计");
    }

    // ---------------------------------------------------------------- 辅助

    private PeriodCloseCheckResult check() {
        YearMonth ym = YearMonth.parse(PERIOD);
        return unallocatedCheck.check(PERIOD, ym.atDay(1), ym.plusMonths(1).atDay(1));
    }

    private OverheadPeriodView save(OverheadSaveRequest.Item... items) {
        return overheadService.save(request(items));
    }

    private OverheadSaveRequest request(OverheadSaveRequest.Item... items) {
        OverheadSaveRequest req = new OverheadSaveRequest();
        req.setPeriod(PERIOD);
        req.setRemark("M59-B 测试");
        req.setItems(List.of(items));
        return req;
    }

    private OverheadSaveRequest.Item item(String code, String name, String amount) {
        OverheadSaveRequest.Item item = new OverheadSaveRequest.Item();
        item.setSubjectCode(code);
        item.setSubjectName(name);
        item.setAmount(new BigDecimal(amount));
        return item;
    }

    /** 建一张已过账的归集单（6602 全额），返回视图 */
    private OverheadPeriodView postCollect(String amount) {
        return overheadService.post(save(item("6602", "车间水电", amount)).getId());
    }

    private OverheadAllocationRequest req(String baseType) {
        OverheadAllocationRequest req = new OverheadAllocationRequest();
        req.setPeriod(PERIOD);
        req.setBaseType(baseType);
        return req;
    }

    private void inbound(String idemKey, String qty, String price, String materialCost, String workOrderNo) {
        writeService.write(APP_KEY, OpenApiWriteService.API_INBOUND,
                request(idemKey, qty, price, materialCost, workOrderNo), "h-" + idemKey);
    }

    private StockWriteRequest request(String idemKey, String qty, String price,
                                      String materialCost, String externalNo) {
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey(idemKey);
        request.setMaterialId(MATERIAL);
        request.setWarehouseId(WAREHOUSE);
        request.setQuantity(new BigDecimal(qty));
        request.setPrice(price == null ? null : new BigDecimal(price));
        request.setMaterialCostAmount(materialCost == null ? null : new BigDecimal(materialCost));
        request.setExternalNo(externalNo);
        return request;
    }

    private BigDecimal share(OverheadAllocationView view, String workOrderNo) {
        return view.getLines().stream()
                .filter(l -> workOrderNo.equals(l.getWorkOrderNo()))
                .findFirst()
                .map(OverheadAllocationLineView::getShareAmount)
                .orElseThrow(() -> new AssertionError("试算里没有工单 " + workOrderNo));
    }

    private BigDecimal sumShare(OverheadAllocationView view) {
        return view.getLines().stream()
                .map(l -> l.getShareAmount() == null ? BigDecimal.ZERO : l.getShareAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal unitCost(String workOrderNo) {
        BigDecimal amount = jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_amount), 0) FROM inv_transaction WHERE biz_no = ? "
                        + "AND trans_type IN ('MES_IN', 'COST_ADJ')", BigDecimal.class, workOrderNo);
        BigDecimal qty = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_transaction WHERE biz_no = ? AND trans_type = 'MES_IN'",
                BigDecimal.class, workOrderNo);
        return amount.divide(qty, 4, java.math.RoundingMode.HALF_UP);
    }

    /** 凭证分录：科目 → 借为正、贷为负 */
    private Map<String, BigDecimal> voucherLines(String bizType, Long bizId) {
        Map<String, BigDecimal> map = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT l.subject_code, COALESCE(l.debit_amount,0) - COALESCE(l.credit_amount,0) AS net "
                        + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.biz_type = ? AND v.biz_id = ? AND v.status = 'POSTED' ORDER BY l.line_no",
                (java.sql.ResultSet rs, int rowNum) -> {
                    map.put(rs.getString("subject_code"), rs.getBigDecimal("net"));
                    return null;
                }, bizType, bizId);
        return map;
    }

    private Long voucherId(String bizType, Long bizId) {
        return jdbc.queryForObject("SELECT id FROM fin_voucher WHERE biz_type = ? AND biz_id = ?",
                Long.class, bizType, bizId);
    }

    /** 某科目本期余额（借 − 贷，POSTED） */
    private BigDecimal subjectBalance(String code) {
        BigDecimal v = jdbc.queryForObject(
                "SELECT COALESCE(SUM(COALESCE(l.debit_amount,0) - COALESCE(l.credit_amount,0)),0) "
                        + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
                        + "WHERE v.status = 'POSTED' AND l.subject_code = ? "
                        + "AND to_char(v.voucher_date, 'YYYY-MM') = ?", BigDecimal.class, code, PERIOD);
        return v == null ? BigDecimal.ZERO : v;
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private void material() {
        if (materialMapper.selectById(MATERIAL) != null) {
            return;
        }
        BaseMaterial entity = new BaseMaterial();
        entity.setId(MATERIAL);
        entity.setCode("OH-FG");
        entity.setName("费用分配成品");
        entity.setUnit("PCS");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        materialMapper.insert(entity);
    }

    private void warehouse() {
        if (warehouseMapper.selectById(WAREHOUSE) != null) {
            return;
        }
        BaseWarehouse entity = new BaseWarehouse();
        entity.setId(WAREHOUSE);
        entity.setCode("OH-WH");
        entity.setName("费用分配仓");
        entity.setStatus("ENABLED");
        entity.setDeleted(false);
        warehouseMapper.insert(entity);
    }
}
