package com.yichen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.sales.dto.PromiseAttainmentView;
import com.yichen.sales.dto.PromiseBasisRow;
import com.yichen.sales.dto.PromiseLineView;
import com.yichen.sales.service.SalesPromiseReportService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M141 销售履约分析：双基准（客户要求日 / 我方承诺日）+ 三维度聚合。
 *
 * <p>造数同样直插：本段只读，走业务链路会顺带扣库存、记账、生成应收，把失败原因搅混。
 *
 * <p>关键设计验证点：<b>同一行在两个基准下可以得出相反结论</b>——这不是矛盾，而是两个问题
 * （客户期望哪天到 / 我们答应了哪天交完）。若某天有人把 basis 忽略掉统一按承诺日算，
 * {@link #sameLineTwoBasesDisagree()} 会立刻变红。
 */
@AutoConfigureMockMvc
class SalesFulfillmentTest extends PostgresIntegrationTest {

    private static final long CUSTOMER_A = 893001L;
    private static final long CUSTOMER_B = 893002L;
    private static final long MATERIAL = 893010L;
    private static final long WAREHOUSE = 893020L;
    private static final long SALESMAN = 893030L;
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private SalesPromiseReportService reportService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    private long seq = 893100L;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------- 基准 ----------------

    @Test
    @DisplayName("客户要求日基准：最后出库日早于要求日算按期")
    void requestBasisOnTime() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        // 要求日 -5、实发 -7（早于要求日 2 天）；承诺日刻意放到区间外，
        // 这样一旦有人把 basis 忽略掉，这行会连区间都进不来，用例立刻变红
        long line = insertLine(order, TODAY.minusDays(5), TODAY.minusDays(45), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(7), "APPROVED");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals("REQUEST", view.getBasis());
        assertEquals(1, view.getClosedLines());
        assertEquals(1, view.getOnTimeLines(), "要求日 -5、实发 -7：早 2 天，按期");
        assertEquals(new BigDecimal("1.0000"), view.getAttainmentRate());
    }

    @Test
    @DisplayName("客户要求日基准：最后出库日晚于要求日算逾期，天数按要求日算")
    void requestBasisLate() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        // 要求日 -12、实发 -10（晚 2 天）
        long line = insertLine(order, TODAY.minusDays(12), TODAY.minusDays(4), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(10), "APPROVED");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals(1, view.getLateLines());
        assertEquals(new BigDecimal("2.0"), view.getAvgLateDays(), "要求日 -12、实发 -10：晚 2 天");
        assertEquals(2, view.getMaxLateDays());
    }

    @Test
    @DisplayName("同一行两个基准结论相反：要求日 -10 实发 -11 属按期；承诺日 -12 则晚 1 天")
    void sameLineTwoBasesDisagree() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        // 要求日 -10、承诺日 -12、实发 -11
        long line = insertLine(order, TODAY.minusDays(10), TODAY.minusDays(12), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(11), "APPROVED");

        PromiseAttainmentView request = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);
        PromiseAttainmentView commit = reportService.attainment(
                TODAY.minusDays(30), TODAY, "COMMIT", "NONE", null);

        assertEquals(1, request.getOnTimeLines(), "对客户要求日来说早 1 天，按期");
        assertEquals(0, request.getLateLines());
        assertEquals(1, commit.getLateLines(), "对我们自己的承诺来说晚 1 天");
        assertEquals(0, commit.getOnTimeLines());
        assertEquals(new BigDecimal("1.0"), commit.getAvgLateDays());
    }

    @Test
    @DisplayName("不传 basis 时按 COMMIT 保持既有契约（向后兼容）")
    void defaultBasisIsCommit() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        long line = insertLine(order, TODAY.minusDays(10), TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(11), "APPROVED");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals("COMMIT", view.getBasis());
        assertEquals(1, view.getOnTimeLines(), "按承诺日 -5 衡量，实发 -11 是提前");
    }

    // ---------------- 未填基准日 ----------------

    @Test
    @DisplayName("未填承诺日的行：COMMIT 基准单列计数、不进分母；REQUEST 基准正常参与")
    void missingCommitDateCountedSeparately() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        insertLine(order, TODAY.minusDays(3), null, "10", "0");
        // 草稿单同样「有要求日、无承诺日」：它还没有任何履约结论，不能算进承诺留痕缺口
        // （真机曾因此把 28 行算成 52 行，多出来的全是未提交的草稿）
        insertLine(insertOrder("DRAFT", CUSTOMER_A, null), TODAY.minusDays(3), null, "7", "0");

        PromiseAttainmentView commit = reportService.attainment(
                TODAY.minusDays(30), TODAY, "COMMIT", "NONE", null);
        PromiseAttainmentView request = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals(0, commit.getPromisedLines(), "没有承诺日就不能进承诺行数");
        assertEquals(1, commit.getMissingBasisLines(), "只算已审核订单：草稿那行不算缺口");
        assertEquals(0, commit.getClosedLines());
        assertEquals(100, commit.getMissingBasisAmount().intValueExact(), "10 件 × 10 元（草稿 7 件不计）");

        assertEquals(1, request.getPromisedLines(), "换到客户要求日基准，已审核那行有基准日");
        assertEquals(1, request.getOpenLines());
        assertEquals(0, request.getMissingBasisLines(), "要求日 100% 有值，没有缺口");
    }

    // ---------------- 未结案与清单 ----------------

    @Test
    @DisplayName("交期未到且未发完：不进分母、也不进逾期清单")
    void notDueYetNotInDenominator() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        insertLine(order, TODAY.plusDays(5), TODAY.plusDays(5), "10", "0");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY.plusDays(30), "REQUEST", "NONE", null);
        List<PromiseLineView> overdue = lines("OVERDUE", "REQUEST");

        assertEquals(0, view.getClosedLines());
        assertNull(view.getAttainmentRate(), "无可评行时是 null，不是 0");
        assertEquals(1, view.getOpenLines());
        assertEquals(0, view.getOpenOverdueLines());
        assertTrue(overdue.isEmpty(), "没到期不该出现在逾期清单");
    }

    @Test
    @DisplayName("逾期清单的逾期天数跟着基准走：要求日已过 4 天进清单，承诺日还在未来则不进")
    void overdueListUsesSelectedBasis() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        // 要求日 -4（已过）、承诺日 +10（还没到）
        insertLine(order, TODAY.minusDays(4), TODAY.plusDays(10), "10", "0");

        List<PromiseLineView> requestOverdue = lines("OVERDUE", "REQUEST");
        List<PromiseLineView> commitOverdue = lines("OVERDUE", "COMMIT");

        assertEquals(1, requestOverdue.size());
        assertEquals(4, requestOverdue.get(0).getOverdueDays(), "逾期 4 天 = 今天 − 要求日");
        assertTrue(commitOverdue.isEmpty(), "按承诺日算还没到期，不该追");
    }

    @Test
    @DisplayName("随订单关闭而终止的未发完行：单列计数，既不进分母也不进逾期清单")
    void closedOrderUnfinishedNotInList() {
        long order = insertOrder("CLOSED", CUSTOMER_A, null);
        insertLine(order, TODAY.minusDays(10), TODAY.minusDays(10), "10", "0");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals(1, view.getClosedUnfinishedLines(), "关闭后未发完的行要单列提示");
        assertEquals(0, view.getPromisedLines(), "CLOSED 不进达成率");
        assertTrue(lines("OVERDUE", "REQUEST").isEmpty(), "关闭的订单不该永远挂在逾期清单里");
    }

    @Test
    @DisplayName("草稿/已提交订单行完全不计")
    void draftAndSubmittedIgnored() {
        insertLine(insertOrder("DRAFT", CUSTOMER_A, null), TODAY.minusDays(5), TODAY.minusDays(5), "10", "0");
        insertLine(insertOrder("SUBMITTED", CUSTOMER_A, null), TODAY.minusDays(5), TODAY.minusDays(5), "10", "0");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals(0, view.getPromisedLines());
        assertEquals(0, view.getOpenOverdueLines());
        assertTrue(lines("OVERDUE", "REQUEST").isEmpty());
    }

    @Test
    @DisplayName("退货不回减 delivered_qty：发 10 退 3 仍算已结案，准时结论不变")
    void returnedQtyDoesNotReduceDelivered() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        long line = insertLine(order, TODAY.minusDays(8), TODAY.minusDays(3), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(8), "APPROVED");
        // 退货单存在，但 delivered_qty 仍是 10（坑 51：退货另立冲减量，不回减累计量）
        insertReturn(order, line, TODAY.minusDays(6), "3");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);

        assertEquals(1, view.getClosedLines(), "退过货也还是已交完");
        assertEquals(1, view.getOnTimeLines());
    }

    // ---------------- 维度 ----------------

    @Test
    @DisplayName("客户维度：各维度行之和等于总览")
    void customerDimensionSumsToTotal() {
        long o1 = insertOrder("APPROVED", CUSTOMER_A, null);
        long l1 = insertLine(o1, TODAY.minusDays(10), TODAY.minusDays(10), "10", "10");
        insertDelivery(o1, l1, TODAY.minusDays(10), "APPROVED");
        long o2 = insertOrder("APPROVED", CUSTOMER_B, null);
        long l2 = insertLine(o2, TODAY.minusDays(6), TODAY.minusDays(6), "5", "5");
        insertDelivery(o2, l2, TODAY.minusDays(2), "APPROVED");
        long o3 = insertOrder("APPROVED", CUSTOMER_B, null);
        insertLine(o3, TODAY.minusDays(4), TODAY.minusDays(4), "2", "0");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "CUSTOMER", null);

        assertEquals("CUSTOMER", view.getDimension());
        int lines = 0;
        int closed = 0;
        int onTime = 0;
        int late = 0;
        int openOverdue = 0;
        for (PromiseBasisRow row : view.getRows()) {
            lines += row.getLines();
            closed += row.getClosedLines();
            onTime += row.getOnTimeLines();
            late += row.getLateLines();
            openOverdue += row.getOpenOverdueLines();
        }
        assertEquals(view.getPromisedLines(), lines, "维度行数之和必须等于总览");
        assertEquals(view.getClosedLines(), closed);
        assertEquals(view.getOnTimeLines(), onTime);
        assertEquals(view.getLateLines(), late);
        assertEquals(view.getOpenOverdueLines(), openOverdue);
        // sales_order.customer_id 是 NOT NULL，所以这里只有两个客户、没有「未指定客户」组
        assertEquals(2, view.getRows().size());

        PromiseBasisRow aRow = view.getRows().stream()
                .filter(r -> String.valueOf(CUSTOMER_A).equals(r.getDimKey())).findFirst().orElseThrow();
        assertEquals("M141-A", aRow.getDimCode());
        assertEquals(1, aRow.getOnTimeLines());
        assertEquals(new BigDecimal("1.0000"), aRow.getAttainmentRate());

        PromiseBasisRow bRow = view.getRows().stream()
                .filter(r -> String.valueOf(CUSTOMER_B).equals(r.getDimKey())).findFirst().orElseThrow();
        assertEquals(2, bRow.getLines(), "乙客户两行：一行晚交、一行逾期未发");
        assertEquals(1, bRow.getLateLines(), "要求日 -6、实发 -2：晚 4 天");
        assertEquals(new BigDecimal("4.0"), bRow.getAvgLateDays());
        assertEquals(new BigDecimal("0.0000"), bRow.getAttainmentRate());
        assertEquals(1, bRow.getOpenOverdueLines());
    }

    @Test
    @DisplayName("物料维度聚合正常，未指定维度时 rows 为空")
    void materialDimensionAndNone() {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        long line = insertLine(order, TODAY.minusDays(5), TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(5), "APPROVED");

        PromiseAttainmentView none = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "NONE", null);
        PromiseAttainmentView material = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "MATERIAL", null);

        assertTrue(none.getRows().isEmpty(), "总览不带维度行");
        assertEquals(1, material.getRows().size());
        assertEquals("M141-MAT", material.getRows().get(0).getDimCode());
        assertEquals(1, material.getRows().get(0).getClosedLines());
    }

    @Test
    @DisplayName("业务员维度：未指派签单人单独成行并显示「未指派业务员」")
    void salesmanDimensionShowsUnassigned() {
        long o1 = insertOrder("APPROVED", CUSTOMER_A, SALESMAN);
        long l1 = insertLine(o1, TODAY.minusDays(9), TODAY.minusDays(9), "4", "4");
        insertDelivery(o1, l1, TODAY.minusDays(9), "APPROVED");
        insertLine(insertOrder("APPROVED", CUSTOMER_A, null), TODAY.minusDays(7), TODAY.minusDays(7), "3", "0");

        PromiseAttainmentView view = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "SALESMAN", null);

        assertEquals(2, view.getRows().size());
        PromiseBasisRow nullRow = view.getRows().stream()
                .filter(r -> "__NULL__".equals(r.getDimKey())).findFirst().orElseThrow();
        assertEquals("未指派业务员", nullRow.getDimName());
        PromiseBasisRow named = view.getRows().stream()
                .filter(r -> String.valueOf(SALESMAN).equals(r.getDimKey())).findFirst().orElseThrow();
        assertNotNull(named.getDimName(), "能解析出用户组件时应回填姓名");
        assertEquals(1, named.getClosedLines());
    }

    // ---------------- 关键字与参数校验 ----------------

    @Test
    @DisplayName("关键字过滤同时收窄合计（坑 258）：被滤掉的行不参与累加")
    void keywordNarrowsTotals() {
        long o1 = insertOrder("APPROVED", CUSTOMER_A, null);
        long l1 = insertLine(o1, TODAY.minusDays(10), TODAY.minusDays(10), "10", "10");
        insertDelivery(o1, l1, TODAY.minusDays(10), "APPROVED");
        long o2 = insertOrder("APPROVED", CUSTOMER_B, null);
        long l2 = insertLine(o2, TODAY.minusDays(8), TODAY.minusDays(8), "6", "6");
        insertDelivery(o2, l2, TODAY.minusDays(2), "APPROVED");

        PromiseAttainmentView all = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "CUSTOMER", null);
        PromiseAttainmentView filtered = reportService.attainment(
                TODAY.minusDays(30), TODAY, "REQUEST", "CUSTOMER", "M141-B");

        assertEquals(2, all.getPromisedLines());
        assertEquals(1, filtered.getPromisedLines(), "只留下 M141-B 客户那一行");
        assertEquals(1, filtered.getClosedLines());
        assertEquals(0, filtered.getOnTimeLines(), "该行晚交，合计里的按期数必须跟着变成 0");
        assertEquals(1, filtered.getRows().size());
    }

    @Test
    @DisplayName("非法 basis / dimension 直接 10001，不进 SQL")
    void invalidParamsRejected() {
        var basisError = assertThrows(com.yichen.common.BusinessException.class,
                () -> reportService.attainment(TODAY.minusDays(30), TODAY, "WHATEVER", "NONE", null));
        assertEquals(com.yichen.common.ErrorCode.PARAM_ERROR.getCode(), basisError.getCode());

        var dimError = assertThrows(com.yichen.common.BusinessException.class,
                () -> reportService.attainment(TODAY.minusDays(30), TODAY, "REQUEST", "REGION", null));
        assertEquals(com.yichen.common.ErrorCode.PARAM_ERROR.getCode(), dimError.getCode());
    }

    @Test
    @DisplayName("接口层：basis/dimension/keyword 透传并返回维度行")
    void controllerPassesBasisAndDimension() throws Exception {
        long order = insertOrder("APPROVED", CUSTOMER_A, null);
        long line = insertLine(order, TODAY.minusDays(5), TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(5), "APPROVED");

        String token = login();
        JsonNode body = readJson("/api/v1/sales/promises/attainment?basis=REQUEST&dimension=CUSTOMER&keyword=M141", token);

        assertEquals(0, body.get("code").asInt(), "接口应成功：" + body);
        assertEquals("REQUEST", body.get("data").get("basis").asText());
        assertEquals("CUSTOMER", body.get("data").get("dimension").asText());
        assertEquals(1, body.get("data").get("rows").size());
        assertEquals(1, body.get("data").get("closedLines").asInt());
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        insertCustomer(CUSTOMER_A, "M141-A", "M141 客户甲");
        insertCustomer(CUSTOMER_B, "M141-B", "M141 客户乙");

        BaseMaterial material = new BaseMaterial();
        material.setId(MATERIAL);
        material.setCode("M141-MAT");
        material.setName("M141 物料");
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);

        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(WAREHOUSE);
        warehouse.setCode("M141-WH");
        warehouse.setName("M141 仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }

    private void insertCustomer(long id, String code, String name) {
        BaseCustomer customer = new BaseCustomer();
        customer.setId(id);
        customer.setCode(code);
        customer.setName(name);
        customer.setStatus("ENABLED");
        customer.setDeleted(false);
        customerMapper.insert(customer);
    }

    private long insertOrder(String status, Long customerId, Long salesmanId) {
        long id = ++seq;
        jdbc.update("""
                INSERT INTO sales_order (id, tenant_id, doc_no, customer_id, salesman_id, order_date,
                    total_amount, status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, FALSE)
                """, id, "SO-M141-" + id, customerId, salesmanId, Date.valueOf(TODAY),
                new BigDecimal("100"), status);
        return id;
    }

    /**
     * 订单行：{@code deliveryDate} = 客户要求日，{@code promisedDate} = 我方承诺日（可为 null）。
     */
    private long insertLine(long orderId, LocalDate deliveryDate, LocalDate promisedDate,
                            String qty, String delivered) {
        long id = ++seq;
        jdbc.update("""
                INSERT INTO sales_order_item (id, tenant_id, order_id, material_id, quantity, price, amount,
                    delivered_qty, delivery_date, promised_date, row_status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'NORMAL', FALSE)
                """, id, orderId, MATERIAL, new BigDecimal(qty), new BigDecimal("10"),
                new BigDecimal(qty).multiply(new BigDecimal("10")), new BigDecimal(delivered),
                deliveryDate == null ? null : Date.valueOf(deliveryDate),
                promisedDate == null ? null : Date.valueOf(promisedDate));
        return id;
    }

    /** 最近一次 {@link #insertDelivery} 生成的行 id（退货夹具要用来源出库行） */
    private long lastDeliveryId;
    private long lastDeliveryItemId;

    private long insertDelivery(long orderId, long orderItemId, LocalDate deliveryDate, String status) {
        long deliveryId = ++seq;
        jdbc.update("""
                INSERT INTO sales_delivery (id, tenant_id, doc_no, order_id, customer_id, warehouse_id,
                    delivery_date, total_qty, status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, deliveryId, "SD-M141-" + deliveryId, orderId, CUSTOMER_A, WAREHOUSE,
                Date.valueOf(deliveryDate), BigDecimal.ONE, status);
        long deliveryItemId = ++seq;
        jdbc.update("""
                INSERT INTO sales_delivery_item (id, tenant_id, delivery_id, order_item_id, material_id,
                    quantity, price, amount, row_status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, 'NORMAL', FALSE)
                """, deliveryItemId, deliveryId, orderItemId, MATERIAL,
                BigDecimal.ONE, new BigDecimal("10"), new BigDecimal("10"));
        lastDeliveryId = deliveryId;
        lastDeliveryItemId = deliveryItemId;
        return deliveryId;
    }

    /**
     * 退货单：本段只验证它<b>不回减</b> {@code delivered_qty}（AGENTS 坑 51），
     * 所以只插头与行，并挂上来源出库单（{@code delivery_id} / {@code delivery_item_id} 非空约束）。
     */
    private void insertReturn(long orderId, long orderItemId, LocalDate returnDate, String qty) {
        long returnId = ++seq;
        jdbc.update("""
                INSERT INTO sales_return (id, tenant_id, doc_no, status, customer_id, warehouse_id,
                    delivery_id, delivery_doc_no, return_date, total_qty, total_amount, deleted)
                VALUES (?, 1, ?, 'APPROVED', ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, returnId, "SR-M141-" + returnId, CUSTOMER_A, WAREHOUSE,
                lastDeliveryId, "SD-M141-" + lastDeliveryId, Date.valueOf(returnDate),
                new BigDecimal(qty), new BigDecimal(qty).multiply(new BigDecimal("10")));
        jdbc.update("""
                INSERT INTO sales_return_item (id, tenant_id, return_id, delivery_item_id, delivery_id,
                    order_item_id, material_id, quantity, price, amount, row_status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'NORMAL', FALSE)
                """, ++seq, returnId, lastDeliveryItemId, lastDeliveryId, orderItemId, MATERIAL,
                new BigDecimal(qty), new BigDecimal("10"), new BigDecimal(qty).multiply(new BigDecimal("10")));
    }

    private List<PromiseLineView> lines(String status, String basis) {
        return reportService.lines(status, null, 1, 100, null, basis).getRecords();
    }

    private JsonNode readJson(String url, String token) throws Exception {
        byte[] content = mockMvc.perform(get(url).header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(content);
    }

    private String login() throws Exception {
        byte[] content = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(content).get("data").get("token").asText();
    }
}
