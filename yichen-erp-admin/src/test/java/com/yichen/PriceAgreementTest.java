package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.dto.QuotationRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.dto.SalesPriceAgreementRequest;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesPriceAgreement;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.sales.service.SalesPriceAgreementService;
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
 * M135 客户价格协议（见 docs/customer-price-agreement-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 阶梯只存下界，上界由下一档隐式封顶：99 仍落低档、100 落高档；</li>
 *   <li>② 取价链 协议 &gt; 物料参考价 &gt; 无（NONE 时价 0，不阻断开单）；</li>
 *   <li>③ 生效区间按<b>单据日期</b>判，未生效/已失效都不命中；</li>
 *   <li>④ 停用行不参与取价，但仍占唯一键（同档位重建被拒）；</li>
 *   <li>⑤ 同档位 + 生效区间相交 → 拒绝；首尾相接 → 放行（「2027 涨价」的标准写法）；</li>
 *   <li>⑥ 单据行留痕：不传价取价落 source，传价落 MANUAL 但保留协议价快照；</li>
 *   <li>⑦ 报价单取的是<b>折扣前基价</b>；</li>
 *   <li>⑧ 改协议价不影响历史单据行金额。</li>
 * </ul>
 */
class PriceAgreementTest extends PostgresIntegrationTest {

    private static final Long CUSTOMER = 885201L;
    private static final Long CUSTOMER_B = 885202L;
    /** 有参考价 20 的物料 */
    private static final Long MATERIAL = 885203L;
    /** 参考价 0 的物料 */
    private static final Long MATERIAL_FREE = 885204L;

    @Autowired private SalesPriceAgreementService agreementService;
    @Autowired private SalesOrderService orderService;
    @Autowired private SalesQuotationService quotationService;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null,
                        List.of(new SimpleGrantedAuthority("sales:price"),
                                new SimpleGrantedAuthority("sales:order"),
                                new SimpleGrantedAuthority("sales:quotation"))));
        seed();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- ① 阶梯 ----------------

    @Test
    @DisplayName("阶梯：1 件起 10 元、100 件起 9 元；数量 50 落低档")
    void lowTierHit() {
        tiers();
        PriceQuoteView q = quote(CUSTOMER, MATERIAL, "50", "2027-01-05");
        assertEquals(PriceQuoteView.AGREEMENT, q.getSource());
        assertEquals(new BigDecimal("10.0000"), q.getPrice());
        assertEquals(new BigDecimal("1.0000"), q.getMinQty());
        assertNotNull(q.getAgreementId());
    }

    @Test
    @DisplayName("阶梯：数量 100 落高档")
    void highTierHit() {
        tiers();
        PriceQuoteView q = quote(CUSTOMER, MATERIAL, "100", "2027-01-05");
        assertEquals(new BigDecimal("9.0000"), q.getPrice());
        assertEquals(new BigDecimal("100.0000"), q.getMinQty());
    }

    @Test
    @DisplayName("阶梯边界：数量 99 仍落低档（上界由下一档隐式封顶）")
    void boundaryStaysLowTier() {
        tiers();
        assertEquals(new BigDecimal("10.0000"), quote(CUSTOMER, MATERIAL, "99", "2027-01-05").getPrice());
    }

    // ---------------- ③ 生效区间 ----------------

    @Test
    @DisplayName("未生效：valid_from=2027-03-01，单据日期 2027-02-28 不命中，回落参考价 20")
    void beforeValidFromFallsBack() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2027-03-01", null);
        PriceQuoteView q = quote(CUSTOMER, MATERIAL, "5", "2027-02-28");
        assertEquals(PriceQuoteView.MATERIAL, q.getSource());
        assertEquals(new BigDecimal("20.0000"), q.getPrice());
    }

    @Test
    @DisplayName("已失效：valid_to=2026-12-31，单据日期 2027-01-05 不命中")
    void expiredFallsBack() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2026-01-01", "2026-12-31");
        assertEquals(PriceQuoteView.MATERIAL, quote(CUSTOMER, MATERIAL, "5", "2027-01-05").getSource());
        assertEquals(new BigDecimal("10.0000"), quote(CUSTOMER, MATERIAL, "5", "2026-12-31").getPrice(),
                "截止日当天仍在有效期内（含端点）");
    }

    // ---------------- ④ 停用 ----------------

    @Test
    @DisplayName("停用不参与取价，但同档位重建被拒（停用行仍占唯一键）")
    void disabledNotMatchedButKeyOccupied() {
        SalesPriceAgreement a = agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        agreementService.setStatus(a.getId(), SalesPriceAgreement.DISABLED);

        assertEquals(PriceQuoteView.MATERIAL, quote(CUSTOMER, MATERIAL, "5", "2027-01-05").getSource());

        BusinessException e = assertThrows(BusinessException.class,
                () -> agreement(CUSTOMER, MATERIAL, "1", "12", "2027-01-01", null));
        assertTrue(e.getMessage().contains("已有一条"), e.getMessage());
        assertTrue(e.getMessage().contains("DISABLED"), "文案要点出冲突行状态: " + e.getMessage());
    }

    // ---------------- ② 回落链 ----------------

    @Test
    @DisplayName("无协议 → 物料参考价（source=MATERIAL）")
    void materialFallback() {
        PriceQuoteView q = quote(CUSTOMER, MATERIAL, "5", "2027-01-05");
        assertEquals(PriceQuoteView.MATERIAL, q.getSource());
        assertEquals(new BigDecimal("20.0000"), q.getPrice());
        assertEquals(new BigDecimal("20.0000"), q.getMaterialPrice());
    }

    @Test
    @DisplayName("既无协议也无参考价 → NONE、价 0，开单不报错")
    void noneWhenNothingConfigured() {
        PriceQuoteView q = quote(CUSTOMER, MATERIAL_FREE, "5", "2027-01-05");
        assertEquals(PriceQuoteView.NONE, q.getSource());
        assertEquals(0, q.getPrice().compareTo(BigDecimal.ZERO));

        SalesOrder order = orderService.create(orderReq(CUSTOMER, MATERIAL_FREE, "2", null));
        assertEquals(PriceQuoteView.NONE, priceSourceOf(order.getId()));
        assertEquals(0, rowPriceOf(order.getId()).compareTo(BigDecimal.ZERO));
    }

    // ---------------- ⑤ 冲突校验 ----------------

    @Test
    @DisplayName("同档位 + 生效区间相交 → 拒绝（文案含档位与冲突区间）")
    void overlapSameTierRejected() {
        agreement(CUSTOMER, MATERIAL, "100", "9", "2027-01-01", null);
        BusinessException e = assertThrows(BusinessException.class,
                () -> agreement(CUSTOMER, MATERIAL, "100", "8.5", "2027-06-01", "2027-12-31"));
        assertTrue(e.getMessage().contains("100"), e.getMessage());
        assertTrue(e.getMessage().contains("2027-01-01"), e.getMessage());
    }

    @Test
    @DisplayName("首尾相接不算相交：2026 年 10 元 → 2027 年 11 元可共存")
    void adjacentPeriodAllowed() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2026-01-01", "2026-12-31");
        agreement(CUSTOMER, MATERIAL, "1", "11", "2027-01-01", null);
        assertEquals(new BigDecimal("10.0000"), quote(CUSTOMER, MATERIAL, "5", "2026-12-31").getPrice());
        assertEquals(new BigDecimal("11.0000"), quote(CUSTOMER, MATERIAL, "5", "2027-01-01").getPrice());
    }

    // ---------------- ⑥ 单据行留痕 ----------------

    @Test
    @DisplayName("订单行不传价 → 落协议价、price_source=AGREEMENT、agreement_id 有值")
    void orderWithoutPriceUsesAgreement() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        SalesOrder order = orderService.create(orderReq(CUSTOMER, MATERIAL, "5", null));

        assertEquals(new BigDecimal("10.0000"), rowPriceOf(order.getId()));
        assertEquals(PriceQuoteView.AGREEMENT, priceSourceOf(order.getId()));
        assertNotNull(agreementIdOf(order.getId()));
        assertEquals(new BigDecimal("50.0000"), order.getTotalAmount(), "合计按取到的协议价算");
    }

    @Test
    @DisplayName("订单行手填 8.5 → 保存成功、price_source=MANUAL、协议价快照 10 留着")
    void orderManualPriceKeepsSnapshot() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        SalesOrder order = orderService.create(orderReq(CUSTOMER, MATERIAL, "5", "8.5000"));

        assertEquals(new BigDecimal("8.5000"), rowPriceOf(order.getId()));
        assertEquals(PriceQuoteView.MANUAL, priceSourceOf(order.getId()));
        assertEquals(new BigDecimal("10.0000"), jdbc.queryForObject(
                "SELECT agreement_price FROM sales_order_item WHERE order_id = ?",
                BigDecimal.class, order.getId()), "手工改价也要留协议价快照，供事后追溯");
    }

    // ---------------- ⑦ 报价单基价 ----------------

    @Test
    @DisplayName("报价单不传价 → 基价取协议价，折扣仍按 unitPrice 公式折")
    void quotationWithoutPriceUsesBasePrice() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        QuotationRequest req = new QuotationRequest();
        req.setCustomerId(CUSTOMER);
        req.setQuotationDate(LocalDate.parse("2027-01-05"));
        QuotationRequest.Item item = new QuotationRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("4"));
        item.setDiscountRate(new BigDecimal("50"));
        req.setItems(new ArrayList<>(List.of(item)));

        var quotation = quotationService.create(req);
        var row = jdbc.queryForMap("SELECT price, unit_price, amount, price_source FROM sales_quotation_item "
                + "WHERE quotation_id = ?", quotation.getId());
        assertEquals(0, new BigDecimal("10.0000").compareTo((BigDecimal) row.get("price")));
        assertEquals(0, new BigDecimal("5.0000").compareTo((BigDecimal) row.get("unit_price")));
        assertEquals(0, new BigDecimal("20.0000").compareTo((BigDecimal) row.get("amount")));
        assertEquals(PriceQuoteView.AGREEMENT, row.get("price_source"));
    }

    // ---------------- ⑧ 历史不受影响 ----------------

    @Test
    @DisplayName("改协议价不影响历史单据行（金额早已物化）")
    void priceChangeDoesNotTouchHistory() {
        SalesPriceAgreement a = agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        SalesOrder order = orderService.create(orderReq(CUSTOMER, MATERIAL, "5", null));
        assertEquals(new BigDecimal("10.0000"), rowPriceOf(order.getId()));

        SalesPriceAgreementRequest change = new SalesPriceAgreementRequest();
        change.setCustomerId(CUSTOMER);
        change.setMaterialId(MATERIAL);
        change.setMinQty(new BigDecimal("1"));
        change.setPrice(new BigDecimal("12"));
        change.setValidFrom(LocalDate.parse("2027-01-01"));
        agreementService.update(a.getId(), change);

        assertEquals(new BigDecimal("10.0000"), rowPriceOf(order.getId()), "历史行金额不变");
        assertEquals(new BigDecimal("12.0000"), quote(CUSTOMER, MATERIAL, "5", "2027-01-05").getPrice());
    }

    // ---------------- 造数与读取 ----------------

    private void seed() {
        if (customerMapper.selectById(CUSTOMER) == null) {
            customer(CUSTOMER, "PA-C1", "协议客户一");
        }
        if (customerMapper.selectById(CUSTOMER_B) == null) {
            customer(CUSTOMER_B, "PA-C2", "协议客户二");
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            material(MATERIAL, "PA-M1", "协议物料一", "20");
        }
        if (materialMapper.selectById(MATERIAL_FREE) == null) {
            material(MATERIAL_FREE, "PA-M2", "协议物料无价", "0");
        }
    }

    private void customer(Long id, String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditLimit(BigDecimal.ZERO);
        c.setCreditCheck("WARN");
        c.setCreditOverdueDays(0);
        c.setCreditDays(30);
        customerMapper.insert(c);
    }

    private void material(Long id, String code, String name, String salePrice) {
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        m.setSalePrice(new BigDecimal(salePrice));
        m.setSafetyStock(BigDecimal.ZERO);
        m.setMinOrderQty(BigDecimal.ZERO);
        m.setOrderMultiple(BigDecimal.ZERO);
        m.setMinProductionQty(BigDecimal.ZERO);
        m.setProductionRounding(BigDecimal.ZERO);
        materialMapper.insert(m);
    }

    private void tiers() {
        agreement(CUSTOMER, MATERIAL, "1", "10", "2027-01-01", null);
        agreement(CUSTOMER, MATERIAL, "100", "9", "2027-01-01", null);
    }

    private SalesPriceAgreement agreement(Long customerId, Long materialId, String minQty, String price,
                                          String validFrom, String validTo) {
        SalesPriceAgreementRequest req = new SalesPriceAgreementRequest();
        req.setCustomerId(customerId);
        req.setMaterialId(materialId);
        req.setMinQty(new BigDecimal(minQty));
        req.setPrice(new BigDecimal(price));
        req.setValidFrom(validFrom == null ? null : LocalDate.parse(validFrom));
        req.setValidTo(validTo == null ? null : LocalDate.parse(validTo));
        return agreementService.create(req);
    }

    private PriceQuoteView quote(Long customerId, Long materialId, String qty, String date) {
        return agreementService.quote(customerId, materialId, new BigDecimal(qty), LocalDate.parse(date));
    }

    private SalesOrderRequest orderReq(Long customerId, Long materialId, String qty, String price) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(LocalDate.parse("2027-01-05"));
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(price == null ? null : new BigDecimal(price));
        req.setItems(List.of(item));
        return req;
    }

    private BigDecimal rowPriceOf(Long orderId) {
        return jdbc.queryForObject("SELECT price FROM sales_order_item WHERE order_id = ?",
                BigDecimal.class, orderId);
    }

    private String priceSourceOf(Long orderId) {
        return jdbc.queryForObject("SELECT price_source FROM sales_order_item WHERE order_id = ?",
                String.class, orderId);
    }

    private Long agreementIdOf(Long orderId) {
        return jdbc.queryForObject("SELECT agreement_id FROM sales_order_item WHERE order_id = ?",
                Long.class, orderId);
    }
}
