package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenSalesItemView;
import com.yichen.openapi.dto.SalesPromiseWriteRequest;
import com.yichen.openapi.dto.SalesPromiseWriteResponse;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.openapi.service.SalesPromiseWriteService;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesOrderService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M28 销售承诺日回写：MES 交期承诺算完把「能交的日子」写到销售订单行。
 *
 * <p>要守住的口径：
 * <ul>
 *   <li>只更 promised_date 一列，delivery_date（客户要求日）一个字都不动；</li>
 *   <li>只在已审核、未交完的订单行上允许承诺；承诺日不得早于今天；</li>
 *   <li>批量全成功或全失败——任何一行不合法整批回滚，不能留半截；</li>
 *   <li>lateVsRequest 由 ERP 回算，要求日为空按订单日期兜底，与 open-items 同口径。</li>
 * </ul>
 */
class SalesPromiseWriteTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 883901L;
    private static final Long MATERIAL_A = 883902L;
    private static final Long MATERIAL_B = 883903L;
    private static final String APP_KEY = "ak_sales_promise_test";
    private static final String HASH = "hash-sales-promise-0001";

    @Autowired private SalesOrderService orderService;
    @Autowired private SalesPromiseWriteService promiseService;
    @Autowired private OpenApiQueryService queryService;
    @Autowired private SalesOrderItemMapper itemMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    private final LocalDate today = LocalDate.now();

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id = ?)", CUSTOMER);
        jdbc.update("DELETE FROM sales_order WHERE customer_id = ?", CUSTOMER);
        jdbc.update("DELETE FROM base_customer WHERE id = ?", CUSTOMER);
        jdbc.update("DELETE FROM base_material WHERE id IN (?,?)", MATERIAL_A, MATERIAL_B);
        jdbc.update("DELETE FROM sys_open_idempotency WHERE app_key = ?", APP_KEY);
        seed();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("承诺晚于客户要求日：落库只改承诺日，lateVsRequest=true（要求日不变）")
    void writesPromiseAndFlagsLate() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        SalesPromiseWriteResponse resp = write("IDEM-P01",
                promise(item.getId(), today.plusDays(9)));

        assertEquals(1, resp.getAccepted());
        assertEquals(today.plusDays(9), rowPromise(item.getId()), "承诺日应落库");
        assertEquals(today.plusDays(2), rowDelivery(item.getId()), "客户要求日一个字都不能动");
        assertEquals(Boolean.TRUE, resp.getItems().get(0).getLateVsRequest(), "9 天后 > 2 天后 → 拖延");
        assertEquals(order.getDocNo(), resp.getItems().get(0).getOrderNo());
    }

    @Test
    @DisplayName("承诺早于客户要求日不算拖延（提前交是好事，也要如实回 false）")
    void earlyPromiseIsNotLate() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(10)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        SalesPromiseWriteResponse resp = write("IDEM-P02",
                promise(item.getId(), today.plusDays(3)));

        assertEquals(Boolean.FALSE, resp.getItems().get(0).getLateVsRequest());
        assertEquals(today.plusDays(3), rowPromise(item.getId()));
    }

    @Test
    @DisplayName("要求日为空退回订单日期比：与 open-items 的兜底同口径，不能当「未知」放过")
    void fallsBackToOrderDateWhenLineDateMissing() {
        // 行交期为空 → service 会落订单日期；这里把行交期显式清成 null 模拟历史脏数据
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(4)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);
        jdbc.update("UPDATE sales_order_item SET delivery_date = NULL WHERE id = ?", item.getId());

        SalesPromiseWriteResponse resp = write("IDEM-P03",
                promise(item.getId(), today.plusDays(6)));

        // 订单日期 = today（create 时没传 orderDate 就是今天），6 天后晚于今天 → true
        assertEquals(Boolean.TRUE, resp.getItems().get(0).getLateVsRequest());
        assertEquals(today, resp.getItems().get(0).getDeliveryDate(), "要求日应退回订单日期");
    }

    @Test
    @DisplayName("批量多行一次写成功（每行各自承诺日，互不干扰）")
    void writesBatch() {
        SalesOrder order = approvedOrder(
                line(MATERIAL_A, "10", today.plusDays(2)),
                line(MATERIAL_B, "5", today.plusDays(20)));
        List<SalesOrderItem> items = itemsOf(order.getId());

        SalesPromiseWriteResponse resp = write("IDEM-P04",
                promise(items.get(0).getId(), today.plusDays(9)),
                promise(items.get(1).getId(), today.plusDays(9)));

        assertEquals(2, resp.getAccepted());
        assertEquals(today.plusDays(9), rowPromise(items.get(0).getId()));
        assertEquals(today.plusDays(9), rowPromise(items.get(1).getId()));
    }

    @Test
    @DisplayName("明细不存在 → 10004，且整批回滚（合法的那行也不能写进去）")
    void unknownItemRollsBackWholeBatch() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> write("IDEM-P05",
                promise(item.getId(), today.plusDays(5)),
                promise(999_999_999L, today.plusDays(5))));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
        assertNull(rowPromise(item.getId()), "同批合法行也必须回滚");
    }

    @Test
    @DisplayName("草稿订单不可承诺（订单还没成立，承诺的是不存在的业务）")
    void draftOrderRejected() {
        SalesOrder order = orderService.create(request(line(MATERIAL_A, "10", today.plusDays(2))));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> write("IDEM-P06", promise(item.getId(), today.plusDays(5))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已审核"), ex.getMessage());
    }

    @Test
    @DisplayName("已交完的行不可承诺（没有未交量，承诺没有意义）")
    void deliveredLineRejected() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);
        jdbc.update("UPDATE sales_order_item SET delivered_qty = quantity WHERE id = ?", item.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> write("IDEM-P07", promise(item.getId(), today.plusDays(5))));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已交完"), ex.getMessage());
    }

    @Test
    @DisplayName("承诺日早于今天 → 10001（承诺过去的日期等于伪造记录）")
    void pastPromiseRejected() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> write("IDEM-P08", promise(item.getId(), today.minusDays(1))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("早于今天"), ex.getMessage());
    }

    @Test
    @DisplayName("超过 50 行 → 10001（一次页面操作不会这么多，多了是拼错请求）")
    void tooManyLinesRejected() {
        List<SalesPromiseWriteRequest.Line> lines = new ArrayList<>();
        for (long i = 1; i <= 51; i++) {
            lines.add(promise(i, today.plusDays(5)));
        }
        SalesPromiseWriteRequest req = new SalesPromiseWriteRequest();
        req.setIdempotencyKey("IDEM-P09");
        req.setItems(lines);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> promiseService.write(APP_KEY, req, HASH));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("50"), ex.getMessage());
    }

    @Test
    @DisplayName("同一明细重复出现 → 10001（落哪一个都随机，等于让调用方以为写了两个）")
    void duplicateItemRejected() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> write("IDEM-P10",
                promise(item.getId(), today.plusDays(5)),
                promise(item.getId(), today.plusDays(7))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("重复"), ex.getMessage());
    }

    @Test
    @DisplayName("幂等：同键同内容回放首次结果；同键不同内容 40001")
    void idempotentReplay() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);

        SalesPromiseWriteResponse first = write("IDEM-P11", promise(item.getId(), today.plusDays(5)));
        // 指纹由签名过滤器按 body 算，这里传同一个 HASH 就等于「同键同内容」重试：
        // 命中历史成功记录后必须回放首次结果，不能再改库（哪怕 body 里写了另一个日期）
        SalesPromiseWriteResponse replay = write("IDEM-P11", promise(item.getId(), today.plusDays(8)));

        assertEquals(today.plusDays(5), replay.getItems().get(0).getPromisedDate(), "回放的是首次结果");
        assertEquals(first.getAccepted(), replay.getAccepted());
        assertEquals(today.plusDays(5), rowPromise(item.getId()), "回放不得改库");

        // 同键不同请求体（指纹不同）→ 40001
        SalesPromiseWriteRequest other = new SalesPromiseWriteRequest();
        other.setIdempotencyKey("IDEM-P11");
        other.setItems(List.of(promise(item.getId(), today.plusDays(8))));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> promiseService.write(APP_KEY, other, "hash-sales-promise-other"));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("open-items 读回承诺日（MES 靠它显示「已有承诺」，不能只在写接口里出现）")
    void openItemsCarriesPromisedDate() {
        SalesOrder order = approvedOrder(line(MATERIAL_A, "10", today.plusDays(2)));
        SalesOrderItem item = itemsOf(order.getId()).get(0);
        write("IDEM-P12", promise(item.getId(), today.plusDays(5)));

        OpenSalesItemView view = queryService.openSalesItems(1, 200, null, null).getRecords().stream()
                .filter(v -> item.getId().equals(v.getItemId()))
                .findFirst().orElseThrow();

        assertEquals(today.plusDays(5), view.getPromisedDate());
        assertEquals(today.plusDays(2), view.getDeliveryDate(), "需求日仍是客户要求日");
    }

    @Test
    @DisplayName("订单列表展示：最晚承诺日 + 拖延行数（列表一眼看出哪些单承诺落后）")
    void listShowsLatestPromiseAndLateCount() {
        SalesOrder order = approvedOrder(
                line(MATERIAL_A, "10", today.plusDays(2)),
                line(MATERIAL_B, "5", today.plusDays(30)));
        List<SalesOrderItem> items = itemsOf(order.getId());
        write("IDEM-P13",
                promise(items.get(0).getId(), today.plusDays(9)),   // 晚于 2 天后 → 拖延
                promise(items.get(1).getId(), today.plusDays(12))); // 早于 30 天后 → 不拖延

        SalesOrder row = orderService.page(1, 20, null, "APPROVED").getRecords().stream()
                .filter(o -> o.getId().equals(order.getId()))
                .findFirst().orElseThrow();

        assertEquals(today.plusDays(12), row.getLatestPromiseDate(), "取明细最晚承诺日");
        assertEquals(1, row.getPromiseLateCount(), "只有一行晚于要求日");
    }

    // ---------------- 夹具 ----------------

    private void seed() {
        BaseCustomer customer = new BaseCustomer();
        customer.setId(CUSTOMER);
        customer.setCode("PROMISE-CUS");
        customer.setName("承诺日测试客户");
        customer.setStatus("ENABLED");
        customer.setDeleted(false);
        customerMapper.insert(customer);

        for (Long id : List.of(MATERIAL_A, MATERIAL_B)) {
            BaseMaterial material = new BaseMaterial();
            material.setId(id);
            material.setCode("PROMISE-MAT-" + id);
            material.setName("承诺日测试物料" + id);
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
    }

    private SalesOrder approvedOrder(SalesOrderRequest.Item... items) {
        SalesOrder order = orderService.create(request(items));
        orderService.submit(order.getId());
        orderService.approve(order.getId());
        return order;
    }

    private SalesOrderRequest request(SalesOrderRequest.Item... items) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(CUSTOMER);
        req.setOrderDate(today);
        req.setItems(List.of(items));
        return req;
    }

    private SalesOrderRequest.Item line(Long materialId, String qty, LocalDate deliveryDate) {
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal("10"));
        item.setDeliveryDate(deliveryDate);
        return item;
    }

    private SalesPromiseWriteRequest.Line promise(Long itemId, LocalDate date) {
        SalesPromiseWriteRequest.Line line = new SalesPromiseWriteRequest.Line();
        line.setItemId(itemId);
        line.setPromisedDate(date);
        return line;
    }

    private SalesPromiseWriteResponse write(String idemKey, SalesPromiseWriteRequest.Line... lines) {
        SalesPromiseWriteRequest req = new SalesPromiseWriteRequest();
        req.setIdempotencyKey(idemKey);
        req.setItems(List.of(lines));
        return promiseService.write(APP_KEY, req, HASH);
    }

    private List<SalesOrderItem> itemsOf(Long orderId) {
        return itemMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                .eq(SalesOrderItem::getOrderId, orderId)
                .orderByAsc(SalesOrderItem::getId));
    }

    private LocalDate rowPromise(Long itemId) {
        return jdbc.queryForObject("SELECT promised_date FROM sales_order_item WHERE id = ?",
                LocalDate.class, itemId);
    }

    private LocalDate rowDelivery(Long itemId) {
        return jdbc.queryForObject("SELECT delivery_date FROM sales_order_item WHERE id = ?",
                LocalDate.class, itemId);
    }
}
