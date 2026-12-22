package com.yichen;

import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.CashFlowIndirectRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.SubjectChange;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.service.CashFlowService;
import com.yichen.finance.service.FinanceService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M52 现金流量表间接法（净利润调节表，设计见 docs/cash-flow-indirect-design.md）。
 *
 * <p>核心口径 D1：{@code 经营活动净额 = 净利润 + Σ(经营类、非现金、非损益科目的 贷−借)}，
 * 由「凭证借贷恒等 + 净利润定义 + 投资筹资净额与对方科目反号」推出，不倒挤。
 * <p>三组取数：营运资本取全部凭证（赊销 + 收款都要算）、长期资产取无现金凭证、其余科目取无现金凭证。
 */
class CashFlowIndirectTest extends PostgresIntegrationTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = LocalDate.of(2026, 12, 31);
    private static final AtomicLong BIZ_ID = new AtomicLong(990000L);

    /** fin_account 是 KEEP 表，跨测试类不清，插一次就一直在 */
    private static final long ACC_1601_ID = 901L;
    private static final long ACC_1602_ID = 902L;

    @Autowired private CashFlowService cashFlowService;
    @Autowired private FinanceService financeService;
    @Autowired private FinAccountMapper accountMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        ensureAccount(ACC_1601_ID, "1601", "固定资产", "ASSET");
        ensureAccount(ACC_1602_ID, "1602", "累计折旧", "ASSET");
    }

    // ------------------------------------------------------------ 1 空账套

    @Test
    @DisplayName("空账套：8 行固定结构、全 0、与直接法自洽")
    void emptyLedger() {
        CashFlowIndirect v = indirect();

        assertEquals(8, v.getRows().size());
        assertEquals("NET_PROFIT", v.getRows().get(0).getKey());
        assertEquals("OPERATING_NET", v.getRows().get(7).getKey());
        assertTrue(v.getRows().get(7).getSubtotal());
        for (CashFlowIndirectRow r : v.getRows()) {
            assertEquals(0, BigDecimal.ZERO.compareTo(r.getAmount()), r.getKey());
        }
        assertEquals(0, BigDecimal.ZERO.compareTo(v.getOperatingNet()));
        assertEquals(0, BigDecimal.ZERO.compareTo(v.getDirectOperatingNet()));
        assertEquals(0, BigDecimal.ZERO.compareTo(v.getDiff()));
        assertTrue(v.getReconciled());
        assertTrue(v.getOtherDetail().isEmpty());
    }

    // ------------------------------------------------------------ 2 纯现销

    @Test
    @DisplayName("纯现销：净利润 = 经营净额，调节项全 0")
    void cashSale() {
        post(TO, "M52_TEST", dr("1002", "1000"), cr("6001", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("1000", v.getNetProfit());
        assertAmount("1000", row(v, "OPERATING_NET"));
        assertAmount("0", row(v, "AR"));
        assertAmount("0", row(v, "INVENTORY"));
        assertEquals(0, new BigDecimal("1000").compareTo(v.getDirectOperatingNet()));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 3 赊销未收款

    @Test
    @DisplayName("赊销未收款：净利润 1000，应收调节 −1000，经营净额 0")
    void creditSaleNoCash() {
        post(TO, "M52_TEST", dr("1122", "1000"), cr("6001", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("1000", v.getNetProfit());
        assertAmount("-1000", row(v, "AR"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertAmount("0", v.getDirectOperatingNet());
        assertTrue(v.getReconciled(), "赊销不动现金，间接法必须也给出 0");
    }

    // ------------------------------------------------------------ 4 赊销 + 收款

    @Test
    @DisplayName("赊销 + 期后收款：应收净变动 0，经营净额回到净利润")
    void creditSaleThenCollect() {
        post(TO.minusDays(1), "M52_TEST", dr("1122", "1000"), cr("6001", "1000"));
        post(TO, "M52_TEST", dr("1002", "1000"), cr("1122", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("1000", v.getNetProfit());
        assertAmount("0", row(v, "AR"));
        assertAmount("1000", row(v, "OPERATING_NET"));
        assertEquals(0, new BigDecimal("1000").compareTo(v.getDirectOperatingNet()));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 5 采购入库未付款

    @Test
    @DisplayName("采购入库未付款：存货 −1000、应付 +1000，两行抵消")
    void purchaseOnCredit() {
        post(TO, "M52_TEST", dr("1405", "1000"), cr("2202", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("0", v.getNetProfit());
        assertAmount("-1000", row(v, "INVENTORY"));
        assertAmount("1000", row(v, "AP"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 6 现购入库

    @Test
    @DisplayName("现购入库：存货 −1000，经营净额 −1000")
    void purchaseWithCash() {
        post(TO, "M52_TEST", dr("1405", "1000"), cr("1002", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("0", v.getNetProfit());
        assertAmount("-1000", row(v, "INVENTORY"));
        assertAmount("-1000", row(v, "OPERATING_NET"));
        assertEquals(0, new BigDecimal("-1000").compareTo(v.getDirectOperatingNet()));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 7 计提折旧

    @Test
    @DisplayName("计提折旧：净利润 −975，折旧行 +975，经营净额 0")
    void depreciationAccrual() {
        post(TO, "M52_TEST", dr("6602", "975"), cr("1602", "975"));

        CashFlowIndirect v = indirect();

        assertAmount("-975", v.getNetProfit());
        assertAmount("975", row(v, "DEPRECIATION"));
        assertAmount("0", row(v, "DISPOSAL"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertAmount("0", v.getDirectOperatingNet());
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 8 报废固定资产（无现金）

    @Test
    @DisplayName("报废固定资产：净损失 11525 加回，经营净额 0")
    void scrapFixedAsset() {
        // 原值 12000、已提折旧 475、净损失 11525
        post(TO, "M52_TEST",
                dr("6711", "11525"), dr("1602", "475"), cr("1601", "12000"));

        CashFlowIndirect v = indirect();

        assertAmount("-11525", v.getNetProfit());
        assertAmount("0", row(v, "DEPRECIATION"), "报废不是计提，折旧行应为 0");
        assertAmount("11525", row(v, "DISPOSAL"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 9 赊购设备（已知局限，锁定行为）

    @Test
    @DisplayName("赊购设备：处置行为 0（不能用 1601 净借方），设备款混应付账款时如实暴露 diff")
    void buyEquipmentOnCredit() {
        // 借 1601 / 贷 2202：无现金，但设备款进了应付账款（经营活动清单里）
        post(TO, "M52_TEST", dr("1601", "1000"), cr("2202", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("0", v.getNetProfit());
        assertAmount("0", row(v, "DISPOSAL"), "赊购不是处置，处置行必须为 0（用 1601 净借方会算成 −1000）");
        assertAmount("1000", row(v, "AP"));
        // 已知局限（design §7 Q5）：应付账款未区分货款与设备款，diff 如实暴露而不是静默抹平
        assertAmount("1000", row(v, "OPERATING_NET"));
        assertAmount("0", v.getDirectOperatingNet());
        assertAmount("1000", v.getDiff());
        assertFalse(v.getReconciled());
    }

    // ------------------------------------------------------------ 10 现金购建

    @Test
    @DisplayName("现金购建固定资产：投资活动 −1000，经营净额不受影响，与直接法自洽")
    void buyEquipmentWithCash() {
        post(TO, "M52_TEST", dr("1601", "1000"), cr("1002", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("0", v.getNetProfit());
        assertAmount("0", row(v, "DISPOSAL"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertEquals(0, BigDecimal.ZERO.compareTo(v.getDirectOperatingNet()));
        assertTrue(v.getReconciled());
        // 直接法侧要能认出这是投资活动
        assertAmount("-1000", section("INVESTING").getNet());
    }

    // ------------------------------------------------------------ 11 排除结转凭证

    @Test
    @DisplayName("结转损益凭证不参与：净利润仍是业务真实损益，不被清零")
    void periodClosingExcluded() {
        post(TO.minusDays(1), "M52_TEST", dr("1002", "1000"), cr("6001", "1000"));
        // 结转：借 6001 / 贷 4103，若参与计算净利润会变 0
        post(TO, FinanceService.BIZ_TYPE_PERIOD_CLOSING, dr("6001", "1000"), cr("4103", "1000"));

        CashFlowIndirect v = indirect();

        assertAmount("1000", v.getNetProfit());
        assertAmount("1000", row(v, "OPERATING_NET"));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 12 排除期初凭证

    @Test
    @DisplayName("期初凭证不参与：建账灌余额不是本期业务，调节项全 0")
    void openingVoucherExcluded() {
        post(FROM, FinanceService.BIZ_TYPE_OPENING,
                dr("1002", "5000"), dr("1405", "3000"),
                cr("4001", "5000"), cr("2202", "3000"));

        CashFlowIndirect v = indirect();

        assertAmount("0", v.getNetProfit());
        assertAmount("0", row(v, "INVENTORY"));
        assertAmount("0", row(v, "AP"));
        assertAmount("0", row(v, "OPERATING_NET"));
        assertTrue(v.getReconciled());
    }

    // ------------------------------------------------------------ 辅助

    private CashFlowIndirect indirect() {
        CashFlowView view = cashFlowService.report(FROM, TO);
        CashFlowIndirect v = view.getIndirect();
        assertNotNull(v, "report() 必须同时返回间接法");
        return v;
    }

    private CashFlowSection section(String category) {
        return cashFlowService.report(FROM, TO).getSections().stream()
                .filter(s -> category.equals(s.getCategory())).findFirst()
                .orElseThrow(() -> new AssertionError("缺少节 " + category));
    }

    private static BigDecimal row(CashFlowIndirect v, String key) {
        return v.getRows().stream()
                .filter(r -> key.equals(r.getKey()))
                .map(CashFlowIndirectRow::getAmount)
                .findFirst()
                .orElseThrow(() -> new AssertionError("报表缺少行 " + key));
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertAmount(expected, actual, null);
    }

    private static void assertAmount(String expected, BigDecimal actual, String message) {
        String prefix = message == null ? "" : message + "：";
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                prefix + "期望 " + expected + "，实际 " + actual);
    }

    /** 只造一次（fin_account 是 KEEP 表） */
    private void ensureAccount(long id, String code, String name, String category) {
        boolean exists = accountMapper.selectList(null).stream()
                .anyMatch(a -> code.equals(a.getCode()));
        if (exists) return;
        FinAccount acc = new FinAccount();
        acc.setId(id);
        acc.setTenantId(1L);
        acc.setCode(code);
        acc.setName(name);
        acc.setCategory(category);
        acc.setIsCash(false);
        acc.setCashFlowCategory("INVESTING");
        acc.setCashFlowItem("购建固定资产、无形资产和其他长期资产支付的现金");
        accountMapper.insert(acc);
    }

    private record Line(String code, BigDecimal debit, BigDecimal credit) {
    }

    private static Line dr(String code, String amount) {
        return new Line(code, new BigDecimal(amount), null);
    }

    private static Line cr(String code, String amount) {
        return new Line(code, null, new BigDecimal(amount));
    }

    private void post(LocalDate date, String bizType, Line... lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setVoucherDate(date);
        List<VoucherPostRequest.Line> reqLines = new ArrayList<>();
        for (Line line : lines) {
            VoucherPostRequest.Line l = new VoucherPostRequest.Line();
            l.setSubjectCode(line.code());
            l.setDebitAmount(line.debit());
            l.setCreditAmount(line.credit());
            l.setSummary("间接法测试");
            reqLines.add(l);
        }
        req.setLines(reqLines);
        financeService.post(req);
    }
}
