package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.SalesGrossMarginResponse;
import com.yichen.report.dto.SalesGrossMarginRow;
import com.yichen.report.service.SalesGrossMarginService;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.entity.SalesReturnItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesDeliveryMapper;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import com.yichen.sales.mapper.SalesReturnItemMapper;
import com.yichen.sales.mapper.SalesReturnMapper;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M140 销售毛利分析（见 docs/sales-gross-margin-design.md）。
 *
 * <p>被锁死的口径（改代码前先读设计 §3）：</p>
 * <ol>
 *   <li>收入确认点 = 已审核出库行，草稿不计（D1）；</li>
 *   <li>成本取 {@code cost_amount}，NULL 走库存流水兜底，兜底也查不到<b>按缺成本单列</b>、不当 0（D2/D6）；</li>
 *   <li>退货按原出库行对称冲减收入与成本（D3）；</li>
 *   <li>归期按 {@code delivery_date} / {@code return_date}，不是 {@code created_time}（D4）；</li>
 *   <li>业务员取 {@code fin_receivable.salesman_id}（M84 D4 报表唯一口径），<b>不 join 订单头</b>（D5）；</li>
 *   <li>毛利率分母 ≤ 0 → {@code null}（D7）；</li>
 *   <li>关键字只影响展示、不影响合计（坑 41）。</li>
 * </ol>
 */
class SalesGrossMarginTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 885501L;
    private static final Long CUSTOMER2 = 885502L;
    private static final Long MATERIAL = 885503L;
    private static final Long MATERIAL2 = 885504L;
    private static final Long WAREHOUSE = 885505L;
    /** 应收上的业务员（报表应该认这个） */
    private static final Long SALESMAN_RECEIVABLE = 9901L;
    /** 订单头上的签单人（报表故意不该认这个） */
    private static final Long SALESMAN_ORDER_HEAD = 9902L;

    @Autowired private SalesGrossMarginService service;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private SalesOrderMapper orderMapper;
    @Autowired private SalesOrderItemMapper orderItemMapper;
    @Autowired private SalesDeliveryMapper deliveryMapper;
    @Autowired private SalesDeliveryItemMapper deliveryItemMapper;
    @Autowired private SalesReturnMapper returnMapper;
    @Autowired private SalesReturnItemMapper returnItemMapper;
    @Autowired private JdbcTemplate jdbc;

    /** inv_transaction 没有默认主键，测试内自增（每例清表，所以从 1 起不会撞） */
    private long transSeq = 1L;

    private final LocalDate today = LocalDate.now();
    private LocalDate from;
    private LocalDate to;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        from = today.minusDays(30);
        to = today;
        customer(CUSTOMER, "M140-C1", "M140 毛利客户一");
        customer(CUSTOMER2, "M140-C2", "M140 毛利客户二");
        material(MATERIAL, "M140-M1", "M140 毛利物料一");
        material(MATERIAL2, "M140-M2", "M140 毛利物料二");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- ① 基本口径

    @Test
    @DisplayName("收入 1000 − 成本 600 = 毛利 400、毛利率 40.00%")
    void revenueMinusCostGivesGrossMargin() {
        delivery(1001L, CUSTOMER, today.minusDays(10), "APPROVED");
        deliveryItem(2001L, 1001L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3001L, CUSTOMER, 1001L, bd("1000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(1, resp.getRows().size());
        SalesGrossMarginRow row = resp.getRows().get(0);
        assertEquals(bd("1000.0000"), row.getRevenue());
        assertEquals(bd("600.0000"), row.getCost());
        assertEquals(bd("400.0000"), row.getGrossAmount());
        assertEquals(new BigDecimal("40.00"), row.getGrossMarginRate());
        assertEquals(0, row.getCostMissingLines());
        // 合计与维度行同源
        assertEquals(bd("400.0000"), resp.getTotalGrossAmount());
        assertEquals(new BigDecimal("40.00"), resp.getTotalGrossMarginRate());
    }

    @Test
    @DisplayName("草稿出库单不计入：收入确认点只在审核（D1）")
    void draftDeliveryNotCounted() {
        delivery(1002L, CUSTOMER, today.minusDays(9), "DRAFT");
        deliveryItem(2002L, 1002L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(0, resp.getRows().size());
        assertEquals(bd("0.0000"), resp.getTotalRevenue());
        assertEquals(0, resp.getLineCount());
    }

    // ---------------------------------------------------------------- ② 退货冲减

    @Test
    @DisplayName("退 2 件（收入 −200、成本 −120）→ 800/480/320，毛利率仍 40.00%")
    void returnOffsetsRevenueAndCost() {
        delivery(1003L, CUSTOMER, today.minusDays(10), "APPROVED");
        deliveryItem(2003L, 1003L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3003L, CUSTOMER, 1003L, bd("1000"), SALESMAN_RECEIVABLE);
        aReturn(4003L, 2003L, 1003L, CUSTOMER, today.minusDays(5), "APPROVED");
        returnItem(5003L, 4003L, 2003L, 1003L, MATERIAL, bd("2"), bd("100"), bd("120"));

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        SalesGrossMarginRow row = resp.getRows().get(0);
        assertEquals(bd("800.0000"), row.getRevenue(), "退货必须冲收入");
        assertEquals(bd("480.0000"), row.getCost(), "退货必须冲成本——只冲收入会把毛利凭空抬高");
        assertEquals(bd("320.0000"), row.getGrossAmount());
        assertEquals(new BigDecimal("40.00"), row.getGrossMarginRate());
        assertEquals(2, row.getLineCount(), "退货行也算一条（lineCount 含退货）");
    }

    @Test
    @DisplayName("草稿退货不计入：审核前毛利仍是 400")
    void draftReturnNotCounted() {
        delivery(1004L, CUSTOMER, today.minusDays(10), "APPROVED");
        deliveryItem(2004L, 1004L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3004L, CUSTOMER, 1004L, bd("1000"), SALESMAN_RECEIVABLE);
        aReturn(4004L, 2004L, 1004L, CUSTOMER, today.minusDays(5), "DRAFT");
        returnItem(5004L, 4004L, 2004L, 1004L, MATERIAL, bd("2"), bd("100"), bd("120"));

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(bd("400.0000"), resp.getTotalGrossAmount());
        assertEquals(1, resp.getLineCount());
    }

    // ---------------------------------------------------------------- ③ 成本缺失与兜底

    @Test
    @DisplayName("历史行 cost_amount 为 NULL → 按库存流水兜底出 600，且库内成本列仍为 NULL（只读）")
    void legacyNullCostFallsBackToTransaction() {
        delivery(1005L, CUSTOMER, today.minusDays(8), "APPROVED");
        deliveryItem(2005L, 1005L, MATERIAL, bd("10"), bd("100"), null, "AGREEMENT");
        receivable(3005L, CUSTOMER, 1005L, bd("1000"), SALESMAN_RECEIVABLE);
        // M44 之前的出库没有 cost_amount，但库存流水有成本
        transaction(MATERIAL, "SALE_OUT", 1005L, bd("-10"), bd("600"));

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(bd("600.0000"), resp.getRows().get(0).getCost(), "必须按流水兜底");
        assertEquals(bd("400.0000"), resp.getTotalGrossAmount());
        assertEquals(0, resp.getCostMissingLines());

        // 只读证据：报表不是退货服务，绝不能在 GET 里回写 cost_amount
        BigDecimal stored = jdbc.queryForObject(
                "SELECT cost_amount FROM sales_delivery_item WHERE id = 2005", BigDecimal.class);
        assertNull(stored, "报表兜底不得回写 cost_amount（并发刷新会互相覆盖，updated_time 会被刷脏）");
    }

    @Test
    @DisplayName("成本两段都查不到 → 计 costMissing、按 0 计成本，不伪装成 100% 毛利")
    void unknownCostCountedAsMissing() {
        delivery(1006L, CUSTOMER, today.minusDays(7), "APPROVED");
        deliveryItem(2006L, 1006L, MATERIAL, bd("10"), bd("100"), null, "AGREEMENT");
        receivable(3006L, CUSTOMER, 1006L, bd("1000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(1, resp.getCostMissingLines(), "缺成本必须单列");
        assertEquals(bd("1000.0000"), resp.getCostMissingRevenue(), "缺成本行的收入要摆出来，用户才知道哪块毛利不可信");
        // 行级也要能看出来：这一行就是缺成本那行
        assertEquals(1, resp.getRows().get(0).getCostMissingLines().intValue());
    }

    // ---------------------------------------------------------------- ④ 毛利率 null

    @Test
    @DisplayName("0 元出库（赠品）→ 毛利率 null，页面显示 —，不是 0.00%")
    void zeroPriceDeliveryHasNullRate() {
        delivery(1007L, CUSTOMER, today.minusDays(6), "APPROVED");
        deliveryItem(2007L, 1007L, MATERIAL, bd("5"), bd("0"), bd("300"), "NONE");
        // 0 元出库不生成应收（坑 60），所以没有 fin_receivable 行 → 业务员未分派
        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        SalesGrossMarginRow row = resp.getRows().get(0);
        assertNull(row.getGrossMarginRate(), "分母为 0 的比率没有定义，不能编一个 0.00%");
        assertEquals(bd("-300.0000"), row.getGrossAmount(), "0 元卖货是真实亏损，毛利额照算");
        assertEquals(1, resp.getZeroRevenueLines());
        assertNull(resp.getTotalGrossMarginRate());
        assertEquals(1, resp.getUnassignedLines(), "0 元出库没有应收 → 业务员未分派");
    }

    // ---------------------------------------------------------------- ⑤ 业务员口径

    @Test
    @DisplayName("业务员取应收快照，不认订单头：应收 A、订单头 B → 报表归 A")
    void salesmanFromReceivableNotOrderHead() {
        delivery(1008L, CUSTOMER, today.minusDays(4), "APPROVED");
        deliveryItem(2008L, 1008L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        // 订单头签单人是 B，应收快照是 A —— 报表必须归 A（M84 D4「报表唯一口径」，与账龄表一致）
        receivable(3008L, CUSTOMER, 1008L, bd("1000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "SALESMAN", null);

        assertEquals(1, resp.getRows().size());
        assertEquals(String.valueOf(SALESMAN_RECEIVABLE), resp.getRows().get(0).getDimKey());
        assertEquals(bd("400.0000"), resp.getRows().get(0).getGrossAmount());
        assertEquals(0, resp.getUnassignedLines());
    }

    @Test
    @DisplayName("业务员未分派单列：应收 salesman_id 为 NULL 时计入 unassigned，不吞掉")
    void unassignedSalesmanCounted() {
        delivery(1009L, CUSTOMER, today.minusDays(3), "APPROVED");
        deliveryItem(2009L, 1009L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3009L, CUSTOMER, 1009L, bd("1000"), null);

        SalesGrossMarginResponse resp = service.margin(from, to, "SALESMAN", null);

        assertEquals(1, resp.getUnassignedLines());
        assertEquals(bd("1000.0000"), resp.getUnassignedRevenue());
        // 未分派的行也要出现在表里（key = __NULL__），不能被静默丢弃
        assertEquals(1, resp.getRows().size());
        // 页面首列会显示「— 未分派」，不能只留一个「—」让人分不清是「没人」还是「没数据」（真机 e2e 抓到）
        assertEquals("未分派", resp.getRows().get(0).getDimName());
    }

    // ---------------------------------------------------------------- ⑥ 维度

    @Test
    @DisplayName("价格来源维度：协议价与手工价分成两行，各算各的毛利（M135 的价值兑现）")
    void priceSourceDimensionSplitsAgreementAndManual() {
        delivery(1010L, CUSTOMER, today.minusDays(9), "APPROVED");
        deliveryItem(2010L, 1010L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        deliveryItem(2011L, 1010L, MATERIAL2, bd("10"), bd("100"), bd("800"), "MANUAL");
        receivable(3010L, CUSTOMER, 1010L, bd("2000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "PRICE_SOURCE", null);

        assertEquals(2, resp.getRows().size());
        Map<String, BigDecimal> grossBySource = resp.getRows().stream()
                .collect(java.util.stream.Collectors.toMap(SalesGrossMarginRow::getDimKey,
                        SalesGrossMarginRow::getGrossAmount));
        assertEquals(bd("400.0000"), grossBySource.get("AGREEMENT"));
        assertEquals(bd("200.0000"), grossBySource.get("MANUAL"));
        // 协议价那行的名称是中文口径
        assertTrue(resp.getRows().stream().anyMatch(r -> "协议价".equals(r.getDimName())));
    }

    @Test
    @DisplayName("价格来源为 NULL（V102 之前的历史行）→ 归「未记录」，不得 NPE（真机点这个维度曾 10005）")
    void nullPriceSourceGroupedAsUnrecorded() {
        delivery(1020L, CUSTOMER, today.minusDays(5), "APPROVED");
        deliveryItem(2020L, 1020L, MATERIAL, bd("10"), bd("100"), bd("600"), null);
        receivable(3020L, CUSTOMER, 1020L, bd("1000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "PRICE_SOURCE", null);

        assertEquals(1, resp.getRows().size());
        SalesGrossMarginRow row = resp.getRows().get(0);
        assertEquals("__NULL__", row.getDimKey());
        assertEquals("未记录", row.getDimName(), "Map.of 的 get(null) 会 NPE，必须显式判空");
        assertEquals(bd("400.0000"), row.getGrossAmount());
    }

    @Test
    @DisplayName("物料维度：同客户两物料分开统计，合计等于两行之和")
    void materialDimensionAggregates() {
        delivery(1011L, CUSTOMER, today.minusDays(8), "APPROVED");
        deliveryItem(2012L, 1011L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        deliveryItem(2013L, 1011L, MATERIAL2, bd("5"), bd("200"), bd("500"), "AGREEMENT");
        receivable(3011L, CUSTOMER, 1011L, bd("2000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "MATERIAL", null);

        assertEquals(2, resp.getRows().size());
        assertEquals(bd("2000.0000"), resp.getTotalRevenue());
        assertEquals(bd("1100.0000"), resp.getTotalCost());
        assertEquals(bd("900.0000"), resp.getTotalGrossAmount());
        assertTrue(resp.getRows().stream().allMatch(r -> r.getDimCode() != null && r.getDimName() != null),
                "物料维度必须带出编码与名称（坑 58：出口字段一个都不能漏）");
    }

    @Test
    @DisplayName("客户维度：两个客户分开统计")
    void customerDimensionSplits() {
        delivery(1012L, CUSTOMER, today.minusDays(8), "APPROVED");
        deliveryItem(2014L, 1012L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3012L, CUSTOMER, 1012L, bd("1000"), SALESMAN_RECEIVABLE);
        delivery(1013L, CUSTOMER2, today.minusDays(7), "APPROVED");
        deliveryItem(2015L, 1013L, MATERIAL, bd("10"), bd("150"), bd("600"), "MANUAL");
        receivable(3013L, CUSTOMER2, 1013L, bd("1500"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(2, resp.getRows().size());
        assertEquals(bd("2500.0000"), resp.getTotalRevenue());
        assertEquals(bd("1200.0000"), resp.getTotalCost());
        assertEquals(bd("1300.0000"), resp.getTotalGrossAmount());
        // 按毛利额降序：客户 2 毛利 900 排前面
        assertEquals("M140-C2", resp.getRows().get(0).getDimCode());
    }

    // ---------------------------------------------------------------- ⑦ 日期与过滤

    @Test
    @DisplayName("归期按 delivery_date：单据创建于今天、出库日期在区间外 → 不计入（不能用 created_time）")
    void filterByDeliveryDateNotCreatedTime() {
        delivery(1014L, CUSTOMER, today.minusDays(120), "APPROVED");
        deliveryItem(2016L, 1014L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3014L, CUSTOMER, 1014L, bd("1000"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(0, resp.getLineCount(), "created_time 是今天，但出库日期在 120 天前，必须不计入");
        assertEquals(bd("0.0000"), resp.getTotalRevenue());
    }

    @Test
    @DisplayName("关键字让行与合计一起收窄（坑 64：本表不与总账对账，合计跟筛选，刻意与坑 41 相反）")
    void keywordFiltersRowsAndTotals() {
        delivery(1015L, CUSTOMER, today.minusDays(6), "APPROVED");
        deliveryItem(2017L, 1015L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3015L, CUSTOMER, 1015L, bd("1000"), SALESMAN_RECEIVABLE);
        delivery(1016L, CUSTOMER2, today.minusDays(5), "APPROVED");
        deliveryItem(2018L, 1016L, MATERIAL, bd("10"), bd("150"), bd("600"), "AGREEMENT");
        receivable(3016L, CUSTOMER2, 1016L, bd("1500"), SALESMAN_RECEIVABLE);

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", "C2");

        assertEquals(1, resp.getRows().size(), "表格只剩 C2 一行");
        assertEquals(bd("1500.0000"), resp.getTotalRevenue(), "合计跟着筛选，只剩 C2 的 1500");
        assertEquals(bd("600.0000"), resp.getTotalCost());
        assertEquals(bd("900.0000"), resp.getTotalGrossAmount());
        assertEquals(bd("60.00"), resp.getTotalGrossMarginRate());
        assertEquals(1, resp.getLineCount());
        assertEquals(2, resp.getScannedLines(), "扫描行数仍是全量，便于判断数据规模");
    }

    @Test
    @DisplayName("白名单：不认识的维度抛 10001，绝不进 SQL")
    void unsupportedDimensionRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.margin(from, to, "customer_id; DROP TABLE x", null));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("不支持的统计维度"));
    }

    @Test
    @DisplayName("开始日期晚于结束日期 → 10001")
    void fromAfterToRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.margin(to, from, "CUSTOMER", null));
        assertEquals(10001, e.getCode());
    }

    @Test
    @DisplayName("退货日期在区间外 → 退货不计入，只看出库（归期按 return_date）")
    void returnOutsideRangeNotCounted() {
        delivery(1017L, CUSTOMER, today.minusDays(10), "APPROVED");
        deliveryItem(2019L, 1017L, MATERIAL, bd("10"), bd("100"), bd("600"), "AGREEMENT");
        receivable(3017L, CUSTOMER, 1017L, bd("1000"), SALESMAN_RECEIVABLE);
        aReturn(4017L, 2019L, 1017L, CUSTOMER, today.minusDays(90), "APPROVED");
        returnItem(5017L, 4017L, 2019L, 1017L, MATERIAL, bd("2"), bd("100"), bd("120"));

        SalesGrossMarginResponse resp = service.margin(from, to, "CUSTOMER", null);

        assertEquals(bd("1000.0000"), resp.getTotalRevenue(), "90 天前的退货运单不在查询区间，不得冲减本期");
        assertEquals(bd("400.0000"), resp.getTotalGrossAmount());
    }

    // ---------------------------------------------------------------- 造数

    private void customer(Long id, String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setTenantId(1L);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        customerMapper.insert(c);
    }

    private void material(Long id, String code, String name) {
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setTenantId(1L);
        m.setCode(code);
        m.setName(name);
        m.setUnit("件");
        m.setSalePrice(bd("100"));
        materialMapper.insert(m);
    }

    /** 出库单 + 一张订单头（订单头的 salesman 故意设成另一个值，验证报表不认它） */
    private void delivery(Long deliveryId, Long customerId, LocalDate date, String status) {
        Long orderId = deliveryId + 50_000;
        SalesOrder order = new SalesOrder();
        order.setId(orderId);
        order.setTenantId(1L);
        order.setDocNo("SO-M140-" + orderId);
        order.setCustomerId(customerId);
        order.setOrderDate(date);
        order.setSalesmanId(SALESMAN_ORDER_HEAD);
        order.setStatus("APPROVED");
        order.setTotalAmount(bd("0"));
        order.setDeliveryDate(date);
        orderMapper.insert(order);

        SalesDelivery d = new SalesDelivery();
        d.setId(deliveryId);
        d.setTenantId(1L);
        d.setDocNo("SD-M140-" + deliveryId);
        d.setOrderId(orderId);
        d.setCustomerId(customerId);
        d.setWarehouseId(WAREHOUSE);
        d.setDeliveryDate(date);
        d.setStatus(status);
        d.setTotalQty(bd("0"));
        deliveryMapper.insert(d);
    }

    private void deliveryItem(Long id, Long deliveryId, Long materialId,
                              BigDecimal qty, BigDecimal price, BigDecimal cost, String priceSource) {
        SalesDelivery d = deliveryMapper.selectById(deliveryId);
        Long orderItemId = id + 60_000;
        SalesOrderItem oi = new SalesOrderItem();
        oi.setId(orderItemId);
        oi.setTenantId(1L);
        oi.setOrderId(d.getOrderId());
        oi.setMaterialId(materialId);
        oi.setQuantity(qty);
        oi.setPrice(price);
        oi.setAmount(qty.multiply(price));
        oi.setPriceSource(priceSource);
        oi.setDeliveredQty(qty);
        oi.setRowStatus("NORMAL");
        orderItemMapper.insert(oi);

        SalesDeliveryItem item = new SalesDeliveryItem();
        item.setId(id);
        item.setTenantId(1L);
        item.setDeliveryId(deliveryId);
        item.setOrderItemId(orderItemId);
        item.setMaterialId(materialId);
        item.setQuantity(qty);
        item.setPrice(price);
        item.setAmount(qty.multiply(price));
        item.setCostAmount(cost);
        item.setRowStatus("NORMAL");
        deliveryItemMapper.insert(item);
    }

    private void receivable(Long id, Long customerId, Long deliveryId, BigDecimal amount, Long salesmanId) {
        jdbc.update("INSERT INTO fin_receivable (id, tenant_id, customer_id, biz_type, biz_id, biz_no, "
                        + "amount, settled_amount, due_date, status, salesman_id) "
                        + "VALUES (?, 1, ?, 'SALES_DELIVERY', ?, ?, ?, 0, ?, 'OPEN', ?)",
                id, customerId, deliveryId, "SD-M140-" + deliveryId, amount,
                LocalDate.now().plusDays(30), salesmanId);
    }

    private void transaction(Long materialId, String transType, Long bizId, BigDecimal qty, BigDecimal cost) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, quantity, cost_amount, balance_qty) "
                        + "VALUES (?, 1, ?, ?, 'DEFAULT', ?, 'SALES_DELIVERY', ?, ?, ?, 0)",
                transSeq++, materialId, WAREHOUSE, transType, bizId, qty, cost);
    }

    private void aReturn(Long returnId, Long deliveryItemId, Long deliveryId, Long customerId,
                         LocalDate date, String status) {
        SalesReturn r = new SalesReturn();
        r.setId(returnId);
        r.setTenantId(1L);
        r.setDocNo("XT-M140-" + returnId);
        r.setCustomerId(customerId);
        r.setWarehouseId(WAREHOUSE);
        r.setDeliveryId(deliveryId);
        r.setReturnDate(date);
        r.setStatus(status);
        r.setTotalQty(bd("0"));
        r.setTotalAmount(bd("0"));
        r.setTotalCost(bd("0"));
        returnMapper.insert(r);
    }

    private void returnItem(Long id, Long returnId, Long deliveryItemId, Long deliveryId, Long materialId,
                            BigDecimal qty, BigDecimal price, BigDecimal cost) {
        SalesReturnItem item = new SalesReturnItem();
        item.setId(id);
        item.setTenantId(1L);
        item.setReturnId(returnId);
        item.setDeliveryItemId(deliveryItemId);
        item.setDeliveryId(deliveryId);
        item.setMaterialId(materialId);
        item.setQuantity(qty);
        item.setPrice(price);
        item.setAmount(qty.multiply(price));
        item.setCostAmount(cost);
        item.setUnitCost(bd("60"));
        item.setRowStatus("NORMAL");
        returnItemMapper.insert(item);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }
}
