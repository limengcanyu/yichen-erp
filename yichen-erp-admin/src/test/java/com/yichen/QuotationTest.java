package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.dto.OpenSalesItemView;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.sales.dto.CreditCheckResult;
import com.yichen.sales.dto.QuotationConvertRequest;
import com.yichen.sales.dto.QuotationConvertResponse;
import com.yichen.sales.dto.QuotationRequest;
import com.yichen.sales.entity.SalesQuotation;
import com.yichen.sales.entity.SalesQuotationItem;
import com.yichen.sales.service.SalesCreditService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesQuotationService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M48 销售报价单（见 docs/quotation-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 金额「先折单价、再乘数量」，报价单金额 ≡ 转单后订单金额；</li>
 *   <li>② 报价单绝不进 open-items（MES 的 MRP/ATP 全靠它）；</li>
 *   <li>③ 报价单不占信用额度（敞口不变）；</li>
 *   <li>④ 过期（valid_until &lt; today）不允许提交、不允许转单；NULL 永不判过期；</li>
 *   <li>⑤ 转单生成 <b>DRAFT</b> 订单，明细与账期全继承，只允许覆盖订单日期/备注；</li>
 *   <li>⑥ 转单只一次，CONVERTED 是终态；</li>
 *   <li>⑦ 明细去重是<b>物料级</b>（与销售订单同口径，否则转单必被订单校验拒）。</li>
 * </ul>
 */
class QuotationTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 884401L;
    private static final Long CUSTOMER_B = 884402L;
    private static final Long MATERIAL = 884404L;
    private static final Long MATERIAL_B = 884405L;

    @Autowired private SalesQuotationService quotationService;
    @Autowired private SalesOrderService orderService;
    @Autowired private SalesCreditService creditService;
    @Autowired private OpenApiQueryService openApiQueryService;

    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as();
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- 建单与金额 ----------------

    @Test
    @DisplayName("新建报价：SQ 前缀、DRAFT、合计 = 各行金额之和（口径①）")
    void createQuotation() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "0"), line(MATERIAL_B, "2", "5", "0")));

        assertTrue(q.getDocNo().startsWith("SQ"), q.getDocNo());
        assertEquals("DRAFT", q.getStatus());
        assertDecimal("40", q.getTotalAmount(), "3×10 + 2×5 = 40");

        List<SalesQuotationItem> items = items(q.getId());
        assertEquals(2, items.size());
        assertDecimal("10", items.get(0).getUnitPrice(), "无折扣时折后单价 = 原价");
        assertEquals(LocalDate.of(2026, 12, 22), items.get(0).getDeliveryDate(), "行交期空 → 兜底报价日期");
    }

    @Test
    @DisplayName("金额算法：price 10 / 折扣 33.33% / qty 3 → unitPrice 6.6670、amount 20.0010（口径①）")
    void discountAmountAlgorithm() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "33.33")));

        SalesQuotationItem item = items(q.getId()).get(0);
        assertDecimal("6.667", item.getUnitPrice(), "10 × (100-33.33) / 100 = 6.6670");
        assertDecimal("20.001", item.getAmount(), "6.6670 × 3 = 20.0010");
        assertDecimal("20.001", q.getTotalAmount(), "合计取明细金额");
    }

    @Test
    @DisplayName("折扣两端：0% 金额不缩水；100% 允许存在 0 金额行（赠送样品）")
    void discountBoundaries() {
        SalesQuotation zero = quotation(quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "2", "10", "0")));
        assertDecimal("20", zero.getTotalAmount());

        SalesQuotation full = quotation(quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "2", "10", "100")));
        assertDecimal("0", full.getTotalAmount(), "100% 折扣 = 0 金额行，允许存在（出库时的 0 售价缺陷另开单）");
        assertDecimal("0", items(full.getId()).get(0).getUnitPrice());
    }

    @Test
    @DisplayName("明细去重是物料级：同物料两行被拒（口径⑦，与销售订单同口径）")
    void duplicateMaterialRejected() {
        QuotationRequest req = quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0"), line(MATERIAL, "2", "10", "0"));
        BusinessException e = assertThrows(BusinessException.class, () -> quotationService.create(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("同一物料"), e.getMessage());
    }

    // ---------------- 状态机 ----------------

    @Test
    @DisplayName("只有 DRAFT/REJECTED 可编辑、只有 DRAFT 可删除；SUBMITTED 后两者都拒")
    void editAndDeleteGuards() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));

        quotationService.update(q.getId(), quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "2", "10", "0")));
        assertDecimal("20", quotationMapperTotal(q.getId()));

        quotationService.submit(q.getId());
        assertEquals("SUBMITTED", status(q.getId()));
        assertThrows(BusinessException.class, () -> quotationService.update(q.getId(),
                quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "3", "10", "0"))));
        assertThrows(BusinessException.class, () -> quotationService.delete(q.getId()));

        // 驳回回草稿后可编辑、可删除
        quotationService.reject(q.getId(), "价格太高");
        assertEquals("REJECTED", status(q.getId()));
        quotationService.reopen(q.getId());
        assertEquals("DRAFT", status(q.getId()));
        quotationService.delete(q.getId());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_quotation WHERE id = ? AND deleted = FALSE", Integer.class, q.getId()));
    }

    @Test
    @DisplayName("M49-B 可空字段清空生效：有效期改回长期、账期改回默认、备注清空都靠显式 set（坑 16）")
    void updateCanClearNullableFields() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", "2026-12-28",
                line(MATERIAL, "1", "10", "0")));
        QuotationRequest update = quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0"));
        update.setPaymentDays(30);
        update.setRemark("有值备注");
        quotationService.update(q.getId(), update);
        assertEquals("有值备注", jdbc.queryForObject(
                "SELECT remark FROM sales_quotation WHERE id = ?", String.class, q.getId()));

        // 三列全部改成「空」：updateById 会跳 null，只有 wrapper 显式 set 才能落地
        QuotationRequest clear = quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0"));
        clear.setPaymentDays(null);
        clear.setRemark(null);
        quotationService.update(q.getId(), clear);

        assertNull(jdbc.queryForObject("SELECT valid_until FROM sales_quotation WHERE id = ?", LocalDate.class, q.getId()),
                "有效期必须真的清成 NULL（长期有效），否则用户改了也看不出效果");
        assertNull(jdbc.queryForObject("SELECT payment_days FROM sales_quotation WHERE id = ?", Integer.class, q.getId()),
                "账期必须真的清成 NULL（回落客户账期）");
        assertNull(jdbc.queryForObject("SELECT remark FROM sales_quotation WHERE id = ?", String.class, q.getId()),
                "备注必须真的清空");
        assertFalse(quotationService.detail(q.getId()).getQuotation().getExpired(), "清成长期有效后不得再判过期");
    }

    @Test
    @DisplayName("无审批规则时：submit → SUBMITTED，approve 直接落地 APPROVED 并记审批人")
    void approveWithoutRule() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));
        quotationService.submit(q.getId());
        quotationService.approve(q.getId());

        assertEquals("APPROVED", status(q.getId()));
        assertNotNull(jdbc.queryForObject("SELECT auditor_id FROM sales_quotation WHERE id = ?", Long.class, q.getId()),
                "审批人必须落库");
    }

    @Test
    @DisplayName("驳回→回草稿：审核痕迹被清空（updateById 跳 null，必须显式 set）")
    void rejectClearsAuditTraceOnReopen() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));
        quotationService.submit(q.getId());
        quotationService.reject(q.getId(), "折扣不够");
        assertEquals("REJECTED", status(q.getId()));
        assertNotNull(jdbc.queryForObject("SELECT auditor_id FROM sales_quotation WHERE id = ?", Long.class, q.getId()));

        quotationService.reopen(q.getId());
        assertEquals("DRAFT", status(q.getId()));
        assertNull(jdbc.queryForObject("SELECT auditor_id FROM sales_quotation WHERE id = ?", Long.class, q.getId()),
                "回草稿必须清空审核人");
    }

    // ---------------- 有效期 ----------------

    @Test
    @DisplayName("过期报价不允许提交，文案点名过期日期（口径④）")
    void expiredCannotSubmit() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-01", "2026-12-10",
                line(MATERIAL, "1", "10", "0")));

        SalesQuotation loaded = quotationService.detail(q.getId()).getQuotation();
        assertTrue(loaded.getExpired(), "展示层要标已过期");
        long expectExpiredDays = java.time.temporal.ChronoUnit.DAYS
                .between(java.time.LocalDate.of(2026, 12, 10), java.time.LocalDate.now());
        assertEquals((int) expectExpiredDays, loaded.getExpiredDays(),
                "12-10 到今天 = " + expectExpiredDays + " 天（不能写死，坑 107）");

        BusinessException e = assertThrows(BusinessException.class, () -> quotationService.submit(q.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("2026-12-10"), e.getMessage());
        assertEquals("DRAFT", status(q.getId()), "被拒时状态必须不动");
    }

    @Test
    @DisplayName("有效期 NULL = 长期有效，永不判过期、照样能提交转单（口径④）")
    void nullValidityNeverExpires() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2020-01-01", null,
                line(MATERIAL, "1", "10", "0")));
        assertFalse(quotationService.detail(q.getId()).getQuotation().getExpired());

        approve(q.getId());
        QuotationConvertResponse resp = quotationService.convert(q.getId(), null);
        assertNotNull(resp.getOrderId());
    }

    // ---------------- 转单 ----------------

    @Test
    @DisplayName("转单：生成 DRAFT 订单，明细/账期/交期全继承，订单带来源报价（口径⑤）")
    void convertInheritsEverything() {
        QuotationRequest req = quotationReq(CUSTOMER, "2026-12-22", "2027-01-31",
                line(MATERIAL, "3", "10", "33.33"));
        req.setPaymentDays(45);
        SalesQuotation q = quotation(req);
        approve(q.getId());

        QuotationConvertRequest convertReq = new QuotationConvertRequest();
        convertReq.setOrderDate(LocalDate.of(2026, 12, 23));
        convertReq.setRemark("客户已确认");
        QuotationConvertResponse resp = quotationService.convert(q.getId(), convertReq);

        Long orderId = resp.getOrderId();
        assertEquals(resp.getOrderNo(), jdbc.queryForObject(
                "SELECT doc_no FROM sales_order WHERE id = ?", String.class, orderId));
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT status FROM sales_order WHERE id = ?", String.class, orderId), "转单只生成草稿，不绕过审批");
        assertEquals(CUSTOMER, jdbc.queryForObject(
                "SELECT customer_id FROM sales_order WHERE id = ?", Long.class, orderId));
        assertEquals(45, jdbc.queryForObject(
                "SELECT payment_days FROM sales_order WHERE id = ?", Integer.class, orderId), "账期继承");
        assertEquals(q.getDocNo(), jdbc.queryForObject(
                "SELECT source_quotation_no FROM sales_order WHERE id = ?", String.class, orderId));
        assertEquals(q.getId(), jdbc.queryForObject(
                "SELECT source_quotation_id FROM sales_order WHERE id = ?", Long.class, orderId));
        assertEquals(LocalDate.of(2026, 12, 23), jdbc.queryForObject(
                "SELECT order_date FROM sales_order WHERE id = ?", LocalDate.class, orderId));

        BigDecimal orderPrice = jdbc.queryForObject(
                "SELECT price FROM sales_order_item WHERE order_id = ?", BigDecimal.class, orderId);
        assertDecimal("6.667", orderPrice, "订单行单价 = 报价折后单价");
    }

    @Test
    @DisplayName("金额恒等：报价单合计 ≡ 转单后订单合计（口径①，尾差会让用户以为算错）")
    void quotationTotalEqualsOrderTotal() {
        QuotationRequest req = quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "33.33"), line(MATERIAL_B, "7", "3.333", "12.5"));
        SalesQuotation q = quotation(req);
        approve(q.getId());
        Long orderId = quotationService.convert(q.getId(), null).getOrderId();

        BigDecimal orderTotal = jdbc.queryForObject(
                "SELECT total_amount FROM sales_order WHERE id = ?", BigDecimal.class, orderId);
        assertDecimal(q.getTotalAmount().toPlainString(), orderTotal, "两边必须完全相等");
    }

    @Test
    @DisplayName("转单后 CONVERTED + 回写订单号；重复转单被拒，文案点名已转成的单（口径⑥）")
    void convertOnlyOnce() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));
        approve(q.getId());
        QuotationConvertResponse first = quotationService.convert(q.getId(), null);

        SalesQuotation after = quotationService.detail(q.getId()).getQuotation();
        assertEquals("CONVERTED", after.getStatus());
        assertEquals(first.getOrderId(), after.getConvertedOrderId());
        assertEquals(first.getOrderNo(), after.getConvertedOrderNo());
        assertNotNull(after.getConvertedTime());
        assertFalse(after.getExpired(), "已结的单不标过期");

        BusinessException e = assertThrows(BusinessException.class,
                () -> quotationService.convert(q.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains(first.getOrderNo()), e.getMessage());
    }

    @Test
    @DisplayName("过期不允许转单；未批准也不允许转单（两种拒因文案要分开）")
    void convertGuards() {
        // 未批准
        SalesQuotation draft = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));
        BusinessException e1 = assertThrows(BusinessException.class,
                () -> quotationService.convert(draft.getId(), null));
        assertTrue(e1.getMessage().contains("只有已批准"), e1.getMessage());

        // 已批准但过期：先批再改有效期是不允许的（改单要 DRAFT），所以用「批准后时间前进」不现实，
        // 这里直接改库模拟「批完放了几天才决定转单」
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "2", "10", "0")));
        approve(q.getId());
        jdbc.update("UPDATE sales_quotation SET valid_until = ? WHERE id = ?", LocalDate.now().minusDays(1), q.getId());

        BusinessException e2 = assertThrows(BusinessException.class,
                () -> quotationService.convert(q.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e2.getCode());
        assertTrue(e2.getMessage().contains("过期"), e2.getMessage());
        assertEquals("APPROVED", status(q.getId()), "被拒时状态不动");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE source_quotation_id = ?", Integer.class, q.getId()),
                "被拒时不能留下订单");
    }

    @Test
    @DisplayName("CONVERTED 不可关闭、不可编辑；CLOSED 不可转单（口径⑥）")
    void terminalStates() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "0")));
        approve(q.getId());
        quotationService.convert(q.getId(), null);

        assertThrows(BusinessException.class, () -> quotationService.close(q.getId()));
        assertThrows(BusinessException.class, () -> quotationService.update(q.getId(),
                quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "2", "10", "0"))));

        SalesQuotation closed = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL_B, "1", "10", "0")));
        approve(closed.getId());
        quotationService.close(closed.getId());
        assertEquals("CLOSED", status(closed.getId()));
        assertThrows(BusinessException.class, () -> quotationService.convert(closed.getId(), null));
        // 重复关闭的文案要单独写，不能只说「不允许」
        BusinessException again = assertThrows(BusinessException.class, () -> quotationService.close(closed.getId()));
        assertTrue(again.getMessage().contains("请勿重复操作"), again.getMessage());
    }

    // ---------------- 与其它模块的边界 ----------------

    @Test
    @DisplayName("报价单绝不进 open-items：有已批准报价时待交行只算真订单（口径②）")
    void quotationNeverAppearsInOpenItems() {
        SalesQuotation q = quotation(quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "5", "10", "0")));
        approve(q.getId());

        OpenPage<OpenSalesItemView> none = openApiQueryService.openSalesItems(1, 200, null, null);
        assertEquals(0, none.getTotal(), "只有报价没有订单时，待交行必须为 0");

        // 草稿订单也不算
        orderService.create(orderReq(CUSTOMER, "2", "10"));
        assertEquals(0, openApiQueryService.openSalesItems(1, 200, null, null).getTotal(), "草稿订单不算待交");

        // 已批准订单才算
        com.yichen.sales.entity.SalesOrder order = orderService.create(orderReq(CUSTOMER, "2", "10"));
        orderService.submit(order.getId());
        orderService.approve(order.getId());

        OpenPage<OpenSalesItemView> onlyOrder = openApiQueryService.openSalesItems(1, 200, null, null);
        assertEquals(1, onlyOrder.getTotal(), "只有已批准订单的 1 行，报价单那行不算");
        assertDecimal("2", onlyOrder.getRecords().get(0).getOpenQty(), "待交量来自订单不是报价");
    }

    @Test
    @DisplayName("报价单不占信用额度：额度 1000 的客户下 5000 的报价，敞口仍为 0（口径③）")
    void quotationDoesNotConsumeCredit() {
        customer(CUSTOMER_B, "QT-CR", "额度客户", "1000");
        SalesQuotation q = quotation(quotationReq(CUSTOMER_B, "2026-12-22", null,
                line(MATERIAL, "500", "10", "0")));
        approve(q.getId());

        CreditCheckResult r = creditService.check(CUSTOMER_B, BigDecimal.ZERO, null);
        assertDecimal("0", r.getExposure(), "报价不是合同，不占额度");
        assertDecimal("1000", r.getAvailable(), "可用额度不打折");
    }

    // ---------------- 列表筛选与入参校验 ----------------

    @Test
    @DisplayName("onlyOpen 排除已转单/已关闭，onlyExpired 只回过期未结单")
    void pageFilters() {
        SalesQuotation open = quotation(quotationReq(CUSTOMER, "2026-12-22", "2027-01-31",
                line(MATERIAL, "1", "10", "0")));
        SalesQuotation expired = quotation(quotationReq(CUSTOMER, "2026-12-01", "2026-12-05",
                line(MATERIAL_B, "1", "10", "0")));
        SalesQuotation converted = quotation(quotationReq(CUSTOMER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0")));
        approve(converted.getId());
        quotationService.convert(converted.getId(), null);

        assertEquals(3, quotationService.page(1, 20, null, null, false, false, CUSTOMER).getTotal());
        assertEquals(2, quotationService.page(1, 20, null, null, true, false, CUSTOMER).getTotal(),
                "onlyOpen 只剩 open 与 expired");
        assertEquals(1, quotationService.page(1, 20, null, null, false, true, CUSTOMER).getTotal(),
                "onlyExpired 只剩 expired");
        assertEquals(1, quotationService.page(1, 20, null, null, true, true, CUSTOMER).getTotal(),
                "两个筛选可叠加：未结且已过期");

        List<SalesQuotation> onlyExpired = quotationService.page(1, 20, null, null, true, true, CUSTOMER).getRecords();
        assertEquals(expired.getId(), onlyExpired.get(0).getId());
        assertTrue(onlyExpired.get(0).getExpired());
    }

    @Test
    @DisplayName("入参校验：有效期早于报价日 / 折扣越界 / 数量为 0 / 客户不存在 逐条拒")
    void requestValidation() {
        BusinessException e1 = assertThrows(BusinessException.class, () -> quotationService.create(
                quotationReq(CUSTOMER, "2026-12-22", "2026-12-21", line(MATERIAL, "1", "10", "0"))));
        assertTrue(e1.getMessage().contains("有效期不能早于报价日期"), e1.getMessage());

        BusinessException e2 = assertThrows(BusinessException.class, () -> quotationService.create(
                quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "10", "101"))));
        assertTrue(e2.getMessage().contains("折扣率"), e2.getMessage());

        BusinessException e3 = assertThrows(BusinessException.class, () -> quotationService.create(
                quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "0", "10", "0"))));
        assertTrue(e3.getMessage().contains("数量必须大于 0"), e3.getMessage());

        BusinessException e4 = assertThrows(BusinessException.class, () -> quotationService.create(
                quotationReq(999999L, "2026-12-22", null, line(MATERIAL, "1", "10", "0"))));
        assertTrue(e4.getMessage().contains("客户不存在"), e4.getMessage());

        // 单价负数：数量必须是正数，否则先撞「数量必须大于 0」这条（校验顺序：物料 → 数量 → 单价 → 折扣）
        BusinessException e5 = assertThrows(BusinessException.class, () -> quotationService.create(
                quotationReq(CUSTOMER, "2026-12-22", null, line(MATERIAL, "1", "-1", "0"))));
        assertTrue(e5.getMessage().contains("单价不能为负数"), e5.getMessage());
    }

    // ---------------- 造数 ----------------

    private QuotationRequest quotationReq(Long customerId, String quotationDate, String validUntil,
                                          QuotationRequest.Item... lines) {
        QuotationRequest req = new QuotationRequest();
        req.setCustomerId(customerId);
        req.setQuotationDate(LocalDate.parse(quotationDate));
        req.setValidUntil(validUntil == null ? null : LocalDate.parse(validUntil));
        req.setItems(new ArrayList<>(List.of(lines)));
        return req;
    }

    private QuotationRequest.Item line(Long materialId, String qty, String price, String discount) {
        QuotationRequest.Item item = new QuotationRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        item.setDiscountRate(new BigDecimal(discount));
        return item;
    }

    private SalesQuotation quotation(QuotationRequest req) {
        return quotationService.create(req);
    }

    /** 提交 + 审批到 APPROVED（测试库无审批规则，approve 直接落地） */
    private void approve(Long quotationId) {
        quotationService.submit(quotationId);
        quotationService.approve(quotationId);
        assertEquals("APPROVED", status(quotationId), "前置条件：报价必须已批准");
    }

    private com.yichen.sales.dto.SalesOrderRequest orderReq(Long customerId, String qty, String price) {
        com.yichen.sales.dto.SalesOrderRequest req = new com.yichen.sales.dto.SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(LocalDate.now());
        com.yichen.sales.dto.SalesOrderRequest.Item item = new com.yichen.sales.dto.SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        req.setItems(List.of(item));
        return req;
    }

    private void customer(Long id, String code, String name, String limit) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditLimit(new BigDecimal(limit));
        c.setCreditCheck("BLOCK");
        c.setCreditOverdueDays(0);
        c.setCreditDays(30);
        customerMapper.insert(c);
    }

    private void seedBaseData() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            customer(CUSTOMER, "QT-C1", "报价客户一", "0");
        }
        for (Long id : List.of(MATERIAL, MATERIAL_B)) {
            if (materialMapper.selectById(id) == null) {
                BaseMaterial m = new BaseMaterial();
                m.setId(id);
                m.setCode("QT-M-" + id);
                m.setName("报价物料" + id);
                m.setSpec("SPEC");
                m.setUnit("PCS");
                m.setStatus("ENABLED");
                m.setDeleted(false);
                m.setSafetyStock(BigDecimal.ZERO);
                materialMapper.insert(m);
            }
        }
    }

    // ---------------- 查询 ----------------

    private List<SalesQuotationItem> items(Long quotationId) {
        return quotationService.detail(quotationId).getItems();
    }

    private String status(Long quotationId) {
        return jdbc.queryForObject("SELECT status FROM sales_quotation WHERE id = ?", String.class, quotationId);
    }

    private BigDecimal quotationMapperTotal(Long quotationId) {
        return jdbc.queryForObject("SELECT total_amount FROM sales_quotation WHERE id = ?",
                BigDecimal.class, quotationId);
    }

    private void assertDecimal(String want, BigDecimal actual) {
        assertDecimal(want, actual, "金额");
    }

    private void assertDecimal(String want, BigDecimal actual, String message) {
        assertNotNull(actual, message + "：取不到值");
        assertEquals(0, new BigDecimal(want).compareTo(actual),
                message + "（期望 " + want + "，实际 " + actual.toPlainString() + "）");
    }

    private void as() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null,
                        List.of(new SimpleGrantedAuthority("sales:quotation"),
                                new SimpleGrantedAuthority("sales:quotation:edit"),
                                new SimpleGrantedAuthority("sales:quotation:submit"),
                                new SimpleGrantedAuthority("sales:quotation:audit"),
                                new SimpleGrantedAuthority("sales:quotation:convert"),
                                new SimpleGrantedAuthority("sales:quotation:close"),
                                new SimpleGrantedAuthority("sales:quotation:delete"),
                                new SimpleGrantedAuthority("sales:order"))));
    }
}
