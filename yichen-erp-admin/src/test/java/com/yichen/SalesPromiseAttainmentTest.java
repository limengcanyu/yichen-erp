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
import com.yichen.sales.dto.PromiseLineView;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.service.SalesOrderService;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M29 销售承诺达成率与承诺日预警。
 *
 * <p>造数刻意<b>直插</b>而非走业务链路：本段只读，出库审核会顺带扣库存、记账、生成应收，
 * 与本段的计算口径无关，走一遍只会把用例的失败原因搅混。真正需要验证「出库审核累加 delivered_qty」
 * 的地方早已被 CoreBusinessFlowTest 覆盖。
 */
@AutoConfigureMockMvc
class SalesPromiseAttainmentTest extends PostgresIntegrationTest {

    private static final long CUSTOMER = 892001L;
    private static final long MATERIAL = 892002L;
    private static final long WAREHOUSE = 892003L;
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private SalesPromiseReportService reportService;
    @Autowired private SalesOrderService orderService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    private long seq = 892100L;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------- 达成率 ----------------

    @Test
    @DisplayName("承诺日当天出库算按期；提前出库同样按期")
    void onTimeLines() {
        long order = insertOrder("APPROVED");
        long line1 = insertLine(order, TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line1, TODAY.minusDays(5), "APPROVED");
        long order2 = insertOrder("APPROVED");
        long line2 = insertLine(order2, TODAY.minusDays(3), "5", "5");
        insertDelivery(order2, line2, TODAY.minusDays(3), "APPROVED"); // 承诺日当天

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(2, view.getPromisedLines());
        assertEquals(2, view.getClosedLines());
        assertEquals(2, view.getOnTimeLines());
        assertEquals(0, view.getLateLines());
        assertEquals(new BigDecimal("1.0000"), view.getAttainmentRate());
        assertNull(view.getAvgLateDays(), "无逾期时平均延迟应为 null");
        assertEquals(0, view.getMaxLateDays());
        assertEquals(0, view.getOpenLines());
        assertEquals(0, view.getNoDeliveryDateLines());
    }

    @Test
    @DisplayName("逾期完成计入 lateLines 并统计平均/最大延迟与分档")
    void lateLinesWithDays() {
        long order = insertOrder("APPROVED");
        long line = insertLine(order, TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(2), "APPROVED"); // 晚 3 天

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(1, view.getClosedLines());
        assertEquals(0, view.getOnTimeLines());
        assertEquals(1, view.getLateLines());
        assertEquals(new BigDecimal("0.0000"), view.getAttainmentRate(), "有结案但都没按期，是 0 不是 null");
        assertEquals(new BigDecimal("3.0"), view.getAvgLateDays());
        assertEquals(3, view.getMaxLateDays());
        assertEquals(1, view.getByLateBucket().get(0).getLines(), "3 天落在 1-3 档");
        assertEquals(0, view.getByLateBucket().get(1).getLines());
        assertEquals(0, view.getByLateBucket().get(2).getLines());
    }

    @Test
    @DisplayName("分批出库取最后一批的业务日期")
    void multiBatchTakesLastDelivery() {
        long order = insertOrder("APPROVED");
        long line = insertLine(order, TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(5), "APPROVED");
        insertDelivery(order, line, TODAY.minusDays(2), "APPROVED");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(1, view.getClosedLines());
        assertEquals(0, view.getOnTimeLines(), "最后一批晚 3 天，不能按第一批算按期");
        assertEquals(1, view.getLateLines());
        assertEquals(3, view.getMaxLateDays());
    }

    @Test
    @DisplayName("只有草稿出库单 = 查不到 APPROVED 出库单，单列数据异常且不进分母")
    void draftDeliveryIsAbnormal() {
        long order = insertOrder("APPROVED");
        long line = insertLine(order, TODAY.minusDays(5), "10", "10");
        insertDelivery(order, line, TODAY.minusDays(5), "DRAFT");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(1, view.getPromisedLines());
        assertEquals(0, view.getClosedLines(), "草稿出库不算结案");
        assertEquals(1, view.getNoDeliveryDateLines());
        assertNull(view.getAttainmentRate(), "分母为 0 时达成率是 null 不是 0");
    }

    @Test
    @DisplayName("未承诺的行不进统计（promised_date 为空）")
    void unpromisedLineExcluded() {
        long order = insertOrder("APPROVED");
        insertLine(order, null, "10", "10");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(0, view.getPromisedLines());
        assertEquals(0, view.getOpenLines());
        assertNull(view.getAttainmentRate());
    }

    @Test
    @DisplayName("未完成且承诺日已过：进未结案逾期，不进达成率分母")
    void openOverdueNotInRate() {
        long order = insertOrder("APPROVED");
        insertLine(order, TODAY.minusDays(2), "10", "4");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY);

        assertEquals(1, view.getPromisedLines());
        assertEquals(0, view.getClosedLines());
        assertEquals(1, view.getOpenLines());
        assertEquals(1, view.getOpenOverdueLines());
        assertEquals(0, view.getOpenDueSoonLines());
        assertNull(view.getAttainmentRate());
    }

    @Test
    @DisplayName("未完成且承诺日在 N 天内：计入临期")
    void openDueSoon() {
        long order = insertOrder("APPROVED");
        insertLine(order, TODAY.plusDays(2), "10", "0");

        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(30), TODAY.plusDays(30));

        assertEquals(1, view.getOpenLines());
        assertEquals(1, view.getOpenDueSoonLines(), "默认 3 天窗口内到期");
        assertEquals(0, view.getOpenOverdueLines());
        assertEquals(3, view.getDueSoonDays());
    }

    @Test
    @DisplayName("区间按承诺日归集：承诺在区间外就不计入，哪怕出库日在区间内")
    void rangeBucketedByPromiseDate() {
        long order = insertOrder("APPROVED");
        long line = insertLine(order, TODAY.minusDays(1), "10", "10");
        insertDelivery(order, line, TODAY, "APPROVED"); // 今天才发，晚 1 天

        PromiseAttainmentView beforeRange = reportService.attainment(TODAY.minusDays(10), TODAY.minusDays(2));
        assertEquals(0, beforeRange.getPromisedLines(), "承诺日不在区间就不能算进来");

        PromiseAttainmentView inRange = reportService.attainment(TODAY.minusDays(1), TODAY.minusDays(1));
        assertEquals(1, inRange.getPromisedLines());
        assertEquals(1, inRange.getLateLines());
        assertEquals(1, inRange.getMaxLateDays());
    }

    @Test
    @DisplayName("区间内没有承诺行时达成率为 null（不是 0）")
    void rateNullWhenNoPromisedLines() {
        PromiseAttainmentView view = reportService.attainment(TODAY.minusDays(10), TODAY);

        assertEquals(0, view.getPromisedLines());
        assertEquals(0, view.getClosedLines());
        assertNull(view.getAttainmentRate());
        assertNull(view.getAvgLateDays());
    }

    // ---------------- 清单与筛选 ----------------

    @Test
    @DisplayName("OVERDUE 清单只回已审核订单里未交完且承诺日已过的行")
    void linesOnlyOverdueOfApprovedOrders() {
        long approved = insertOrder("APPROVED");
        long overdueLine = insertLine(approved, TODAY.minusDays(1), "10", "3");

        long approved2 = insertOrder("APPROVED");
        insertLine(approved2, TODAY, "10", "0"); // 今天到期：临期，不是逾期

        long approved3 = insertOrder("APPROVED");
        long doneLine = insertLine(approved3, TODAY.minusDays(5), "10", "10");
        insertDelivery(approved3, doneLine, TODAY.minusDays(5), "APPROVED"); // 已交完：归达成率

        long draftOrder = insertOrder("DRAFT");
        insertLine(draftOrder, TODAY.minusDays(1), "10", "0"); // 草稿订单不算

        long closedOrder = insertOrder("CLOSED");
        insertLine(closedOrder, TODAY.minusDays(1), "10", "0"); // 主动关闭不算

        List<PromiseLineView> rows = reportService.lines("OVERDUE", null, 1, 20, null).getRecords();

        assertEquals(1, rows.size(), "只有 APPROVED 订单里那条未交完的逾期行");
        assertEquals(overdueLine, rows.get(0).getOrderItemId());
        assertEquals("OVERDUE", rows.get(0).getStatus());
        assertEquals(1, rows.get(0).getOverdueDays());
        assertEquals("M29 客户", rows.get(0).getCustomerName());
        assertEquals("M29-MAT", rows.get(0).getMaterialCode());
    }

    @Test
    @DisplayName("销售订单列表按承诺状态筛选；查不到时返回空页而不是退化成全量")
    void orderListFilterByPromiseStatus() {
        long overdueOrder = insertOrder("APPROVED");
        insertLine(overdueOrder, TODAY.minusDays(1), "10", "0");
        long dueSoonOrder = insertOrder("APPROVED");
        insertLine(dueSoonOrder, TODAY.plusDays(1), "10", "0");
        long plainOrder = insertOrder("APPROVED");
        insertLine(plainOrder, null, "10", "0");

        List<Long> overdueIds = orderService.page(1, 20, null, null, "OVERDUE").getRecords()
                .stream().map(SalesOrder::getId).toList();
        assertEquals(List.of(overdueOrder), overdueIds);

        List<Long> dueSoonIds = orderService.page(1, 20, null, null, "DUE_SOON").getRecords()
                .stream().map(SalesOrder::getId).toList();
        assertEquals(List.of(dueSoonOrder), dueSoonIds);

        assertTrue(orderService.page(1, 20, "SO-不存在", null, "OVERDUE").getRecords().isEmpty(),
                "关键字查不到时应是空页");
        assertEquals(3, orderService.page(1, 20, null, null, null).getRecords().size(),
                "不传承诺状态时行为不变");
    }

    @Test
    @DisplayName("订单列表回填承诺逾期行数与最大逾期天数")
    void orderListFillsOverdueSummary() {
        long order = insertOrder("APPROVED");
        insertLine(order, TODAY.minusDays(2), "10", "0");
        insertLine(order, TODAY.minusDays(5), "10", "0");
        long doneOrder = insertOrder("APPROVED");
        long doneLine = insertLine(doneOrder, TODAY.minusDays(9), "10", "10");
        insertDelivery(doneOrder, doneLine, TODAY.minusDays(9), "APPROVED");

        SalesOrder row = orderService.page(1, 20, null, null, null).getRecords().stream()
                .filter(o -> o.getId().equals(order)).findFirst().orElseThrow();
        assertEquals(2, row.getPromiseOverdueCount());
        assertEquals(5, row.getPromiseOverdueDays(), "取最大逾期天数");

        SalesOrder closedRow = orderService.page(1, 20, null, null, null).getRecords().stream()
                .filter(o -> o.getId().equals(doneOrder)).findFirst().orElseThrow();
        assertEquals(0, closedRow.getPromiseOverdueCount(), "已交完的行不算逾期");
    }

    @Test
    @DisplayName("接口需要 sales:order 权限")
    void endpointsRequireAuthority() throws Exception {
        mockMvc.perform(get("/api/v1/sales/promises/attainment"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/api/v1/sales/promises/lines"))
                .andExpect(status().is4xxClientError());

        // 带 admin token 时两个接口都能通
        String token = login();
        JsonNode attainment = request("/api/v1/sales/promises/attainment", token);
        assertEquals(0, attainment.get("code").asInt(), "带权限应成功：" + attainment);
        JsonNode lines = request("/api/v1/sales/promises/lines?status=ALL", token);
        assertEquals(0, lines.get("code").asInt(), "带权限应成功：" + lines);
    }

    @Test
    @DisplayName("V40 索引存在：按订单行聚合出库日不能退化成顺序扫描")
    void v40IndexExists() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_sales_delivery_item_order'", Integer.class);
        assertEquals(1, count);
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        BaseCustomer customer = new BaseCustomer();
        customer.setId(CUSTOMER);
        customer.setCode("M29-CUS");
        customer.setName("M29 客户");
        customer.setStatus("ENABLED");
        customer.setDeleted(false);
        customerMapper.insert(customer);

        BaseMaterial material = new BaseMaterial();
        material.setId(MATERIAL);
        material.setCode("M29-MAT");
        material.setName("M29 物料");
        material.setUnit("PCS");
        material.setStatus("ENABLED");
        material.setDeleted(false);
        materialMapper.insert(material);

        BaseWarehouse warehouse = new BaseWarehouse();
        warehouse.setId(WAREHOUSE);
        warehouse.setCode("M29-WH");
        warehouse.setName("M29 仓");
        warehouse.setStatus("ENABLED");
        warehouse.setDeleted(false);
        warehouseMapper.insert(warehouse);
    }

    private long insertOrder(String status) {
        long id = ++seq;
        jdbc.update("""
                INSERT INTO sales_order (id, tenant_id, doc_no, customer_id, order_date, total_amount, status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, FALSE)
                """, id, "SO-M29-" + id, CUSTOMER, Date.valueOf(TODAY), new BigDecimal("100"), status);
        return id;
    }

    private long insertLine(long orderId, LocalDate promised, String qty, String delivered) {
        long id = ++seq;
        jdbc.update("""
                INSERT INTO sales_order_item (id, tenant_id, order_id, material_id, quantity, price, amount,
                    delivered_qty, delivery_date, promised_date, row_status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'NORMAL', FALSE)
                """, id, orderId, MATERIAL, new BigDecimal(qty), new BigDecimal("10"),
                new BigDecimal(qty).multiply(new BigDecimal("10")), new BigDecimal(delivered),
                Date.valueOf(TODAY), promised == null ? null : Date.valueOf(promised));
        return id;
    }

    private void insertDelivery(long orderId, long orderItemId, LocalDate deliveryDate, String status) {
        long deliveryId = ++seq;
        jdbc.update("""
                INSERT INTO sales_delivery (id, tenant_id, doc_no, order_id, customer_id, warehouse_id,
                    delivery_date, total_qty, status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, deliveryId, "SD-M29-" + deliveryId, orderId, CUSTOMER, WAREHOUSE,
                Date.valueOf(deliveryDate), BigDecimal.ONE, status);
        jdbc.update("""
                INSERT INTO sales_delivery_item (id, tenant_id, delivery_id, order_item_id, material_id,
                    quantity, price, amount, row_status, deleted)
                VALUES (?, 1, ?, ?, ?, ?, ?, ?, 'NORMAL', FALSE)
                """, ++seq, deliveryId, orderItemId, MATERIAL,
                BigDecimal.ONE, new BigDecimal("10"), new BigDecimal("10"));
    }

    private JsonNode request(String url, String token) throws Exception {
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
